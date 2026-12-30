package com.tesmaps.app

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.tesmaps.net.AnnexBHelper
import com.tesmaps.net.WireFormat
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Hardware H.264 Baseline Profile synthetic test pattern encoder (`MediaCodec` `video/avc`).
 *
 * Renders a crisp 60 fps Tesla-native dark calibration pattern (moving bar, 60-tick phase strip,
 * frame counter, timestamp, and live touch reticle) onto an input [Surface], extracts raw Annex-B
 * NALUs, caches SPS/PPS, guarantees SPS+PPS are prepended to every IDR frame, and honors
 * `idr_request` immediately via [MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME].
 */
class SyntheticH264Encoder(
    private val preset: VideoPreset,
    private val onEncodedWireFrame: WireFrameSink,
    private val onError: (String) -> Unit,
) : VideoSource {
    data class TouchOverlayPoint(
        val xNorm: Int,
        val yNorm: Int,
        val actionLabel: String,
        val updatedAtElapsedMs: Long,
    )

    private val running = AtomicBoolean(false)
    private val idrFlashFrames = AtomicInteger(0)
    private val seqCounter = AtomicInteger(0)
    private val lastTouch = AtomicReference<TouchOverlayPoint?>(null)
    private val codecLock = Any()

    @Volatile
    private var codec: MediaCodec? = null

    @Volatile
    private var inputSurface: Surface? = null

    @Volatile
    private var cachedSpsPps: ByteArray? = null

    private var renderThread: Thread? = null
    private var drainThread: Thread? = null

    override fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return true
        return try {
            val encoder = configureEncoder(preset)
            val surface = encoder.createInputSurface()
            encoder.start()
            synchronized(codecLock) {
                codec = encoder
                inputSurface = surface
            }

            drainThread = Thread(::drainLoop, "tesmaps-h264-drain").apply {
                priority = Thread.MAX_PRIORITY - 1
                start()
            }
            renderThread = Thread(::renderLoop, "tesmaps-h264-render").apply {
                priority = Thread.MAX_PRIORITY - 1
                start()
            }
            Log.i(TAG, "Started SyntheticH264Encoder ${preset.width}x${preset.height}@${preset.fps}fps")
            true
        } catch (t: Throwable) {
            running.set(false)
            val msg = "SyntheticH264Encoder start failed: ${t.javaClass.simpleName}: ${t.message}"
            Log.e(TAG, msg, t)
            releaseCodecResources()
            onError(msg)
            false
        }
    }

    override fun requestIdr() {
        synchronized(codecLock) {
            val c = codec ?: return
            if (!running.get()) return
            try {
                val params = Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                }
                c.setParameters(params)
                idrFlashFrames.set(8)
            } catch (t: Throwable) {
                Log.w(TAG, "requestIdr failed: ${t.message}")
            }
        }
    }

    override fun onTouch(event: WireFormat.TouchEvent) {
        val primary = event.pointers.getOrNull(event.actionIndex) ?: event.pointers.first()
        updateTouchOverlay(primary.xNorm, primary.yNorm, event.actionLabel)
    }

    private fun updateTouchOverlay(xNorm: Int, yNorm: Int, actionLabel: String) {
        lastTouch.set(
            TouchOverlayPoint(
                xNorm = xNorm,
                yNorm = yNorm,
                actionLabel = actionLabel,
                updatedAtElapsedMs = SystemClock.elapsedRealtime(),
            )
        )
    }

    override fun stop() {
        if (!running.compareAndSet(true, false)) return
        renderThread?.interrupt()
        drainThread?.interrupt()
        try {
            renderThread?.join(1_000L)
        } catch (_: InterruptedException) {
        }
        try {
            drainThread?.join(1_000L)
        } catch (_: InterruptedException) {
        }
        renderThread = null
        drainThread = null
        releaseCodecResources()
    }

    private fun configureEncoder(p: VideoPreset): MediaCodec {
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val baseFormat = buildVideoFormat(p, includeProfile = true)
        try {
            encoder.configure(baseFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (t: Throwable) {
            Log.w(TAG, "Baseline profile configure rejected (${t.message}); retrying without explicit profile")
            encoder.reset()
            val fallbackFormat = buildVideoFormat(p, includeProfile = false)
            encoder.configure(fallbackFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        return encoder
    }

    private fun buildVideoFormat(p: VideoPreset, includeProfile: Boolean): MediaFormat {
        return MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, p.width, p.height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
            )
            setInteger(MediaFormat.KEY_BIT_RATE, p.bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, p.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL_SEC)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            setInteger(MediaFormat.KEY_PRIORITY, 0) // Realtime priority
            if (includeProfile) {
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                val level = if (p.width >= 1920) {
                    MediaCodecInfo.CodecProfileLevel.AVCLevel42
                } else {
                    MediaCodecInfo.CodecProfileLevel.AVCLevel32
                }
                setInteger(MediaFormat.KEY_LEVEL, level)
            }
        }
    }

    private fun renderLoop() {
        val width = preset.width
        val height = preset.height
        val framePeriodNs = 1_000_000_000L / preset.fps.coerceAtLeast(1)

        val bgPaint = Paint().apply { color = Color.rgb(10, 10, 10) }
        val gridPaint = Paint().apply {
            color = Color.rgb(32, 32, 36)
            strokeWidth = 1f
        }
        val barPaint = Paint().apply {
            color = Color.rgb(62, 106, 225) // Tesla blue #3E6AE1
            isAntiAlias = true
        }
        val leadEdgePaint = Paint().apply {
            color = Color.rgb(244, 244, 246)
            strokeWidth = 6f
        }
        val tickActivePaint = Paint().apply { color = Color.rgb(34, 197, 94) }
        val tickInactivePaint = Paint().apply { color = Color.rgb(38, 38, 42) }
        val idrBorderPaint = Paint().apply {
            color = Color.rgb(34, 197, 94)
            style = Paint.Style.STROKE
            strokeWidth = 10f
        }
        val touchPaint = Paint().apply {
            color = Color.rgb(245, 158, 11)
            style = Paint.Style.STROKE
            strokeWidth = 4f
            isAntiAlias = true
        }
        val titlePaint = Paint().apply {
            color = Color.rgb(244, 244, 246)
            typeface = Typeface.MONOSPACE
            textSize = height * 0.085f
            isAntiAlias = true
        }
        val subPaint = Paint().apply {
            color = Color.rgb(156, 163, 175)
            typeface = Typeface.MONOSPACE
            textSize = height * 0.036f
            isAntiAlias = true
        }

        val startMonoMs = SystemClock.elapsedRealtime()
        var nextFrameNs = System.nanoTime()
        var frameCount = 0L

        while (running.get()) {
            val surface = inputSurface ?: break
            var canvas: Canvas? = null
            try {
                canvas = try {
                    surface.lockHardwareCanvas()
                } catch (_: Throwable) {
                    surface.lockCanvas(null)
                }
                if (canvas != null) {
                    drawTestFrame(
                        canvas = canvas,
                        width = width,
                        height = height,
                        frameCount = frameCount,
                        elapsedMs = SystemClock.elapsedRealtime() - startMonoMs,
                        bgPaint = bgPaint,
                        gridPaint = gridPaint,
                        barPaint = barPaint,
                        leadEdgePaint = leadEdgePaint,
                        tickActivePaint = tickActivePaint,
                        tickInactivePaint = tickInactivePaint,
                        idrBorderPaint = idrBorderPaint,
                        touchPaint = touchPaint,
                        titlePaint = titlePaint,
                        subPaint = subPaint,
                    )
                }
            } catch (t: Throwable) {
                if (running.get()) {
                    Log.w(TAG, "Render frame error: ${t.message}")
                }
            } finally {
                if (canvas != null) {
                    try {
                        surface.unlockCanvasAndPost(canvas)
                    } catch (_: Throwable) {
                    }
                }
            }

            frameCount++
            nextFrameNs += framePeriodNs
            val sleepNs = nextFrameNs - System.nanoTime()
            if (sleepNs > 1_000_000L) {
                try {
                    Thread.sleep(sleepNs / 1_000_000L, (sleepNs % 1_000_000L).toInt())
                } catch (_: InterruptedException) {
                    break
                }
            } else if (sleepNs < -framePeriodNs * 4) {
                // Re-sync clock if OS stalled rendering
                nextFrameNs = System.nanoTime()
            }
        }
    }

    private fun drawTestFrame(
        canvas: Canvas,
        width: Int,
        height: Int,
        frameCount: Long,
        elapsedMs: Long,
        bgPaint: Paint,
        gridPaint: Paint,
        barPaint: Paint,
        leadEdgePaint: Paint,
        tickActivePaint: Paint,
        tickInactivePaint: Paint,
        idrBorderPaint: Paint,
        touchPaint: Paint,
        titlePaint: Paint,
        subPaint: Paint,
    ) {
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        // Subtle calibration grid
        val step = (width / 16).coerceAtLeast(64)
        var gx = step
        while (gx < width) {
            canvas.drawLine(gx.toFloat(), 0f, gx.toFloat(), h, gridPaint)
            gx += step
        }
        var gy = step
        while (gy < height) {
            canvas.drawLine(0f, gy.toFloat(), w, gy.toFloat(), gridPaint)
            gy += step
        }

        // Smooth 60 fps horizontal sweeping bar (1 full sweep every 2 seconds = 120 frames)
        val barWidth = w * 0.14f
        val phase = (frameCount % 120L).toFloat() / 120f
        val barX = phase * (w - barWidth)
        val barTop = h * 0.56f
        val barBottom = h * 0.72f
        canvas.drawRect(barX, barTop, barX + barWidth, barBottom, barPaint)
        canvas.drawLine(barX + barWidth, barTop, barX + barWidth, barBottom, leadEdgePaint)

        // 60-tick per-frame phase cadence strip at bottom
        val tickCount = 60
        val marginX = w * 0.05f
        val stripWidth = w - marginX * 2f
        val tickSlot = stripWidth / tickCount
        val tickTop = h * 0.84f
        val tickBottom = h * 0.90f
        val activeTick = (frameCount % tickCount).toInt()
        for (t in 0 until tickCount) {
            val x0 = marginX + t * tickSlot + 2f
            val x1 = x0 + tickSlot - 4f
            canvas.drawRect(
                x0,
                tickTop,
                x1,
                tickBottom,
                if (t == activeTick) tickActivePaint else tickInactivePaint,
            )
        }

        // Frame counter & monotonic timestamp
        val sec = elapsedMs / 1000L
        val ms = elapsedMs % 1000L
        val mins = (sec / 60L) % 60L
        val hrs = sec / 3600L
        val clockStr = String.format(Locale.US, "%02d:%02d:%02d.%03d", hrs, mins, sec % 60L, ms)
        val frameStr = String.format(Locale.US, "FRAME #%06d", frameCount)

        canvas.drawText(frameStr, marginX, h * 0.24f, titlePaint)
        canvas.drawText(
            "TESMAPS PHASE 0  |  ${width}x${height} @ ${preset.fps}fps  |  T+$clockStr",
            marginX,
            h * 0.34f,
            subPaint,
        )
        canvas.drawText(
            "WALL ${System.currentTimeMillis()} ms  |  BASELINE ANNEX-B",
            marginX,
            h * 0.42f,
            subPaint,
        )

        // Flash green border briefly when IDR was generated
        if (idrFlashFrames.get() > 0) {
            idrFlashFrames.decrementAndGet()
            canvas.drawRect(5f, 5f, w - 5f, h - 5f, idrBorderPaint)
        }

        // Draw live touch reticle from Tesla browser (persists 1.5s after last touch)
        val touch = lastTouch.get()
        if (touch != null && SystemClock.elapsedRealtime() - touch.updatedAtElapsedMs < 1_500L) {
            val tx = (touch.xNorm.coerceIn(0, 65535) / 65535f) * w
            val ty = (touch.yNorm.coerceIn(0, 65535) / 65535f) * h
            canvas.drawCircle(tx, ty, h * 0.045f, touchPaint)
            canvas.drawLine(tx - 40f, ty, tx + 40f, ty, touchPaint)
            canvas.drawLine(tx, ty - 40f, tx, ty + 40f, touchPaint)
            canvas.drawText(
                "${touch.actionLabel} (${touch.xNorm}, ${touch.yNorm})",
                (tx + 24f).coerceAtMost(w * 0.72f),
                (ty - 24f).coerceAtLeast(h * 0.08f),
                subPaint,
            )
        }
    }

    private fun drainLoop() {
        val bufferInfo = MediaCodec.BufferInfo()
        while (running.get()) {
            val encoder = codec ?: break
            val outputIndex = try {
                encoder.dequeueOutputBuffer(bufferInfo, 10_000L)
            } catch (t: Throwable) {
                if (running.get()) {
                    Log.e(TAG, "dequeueOutputBuffer failed: ${t.message}")
                    onError("Encoder output error: ${t.message}")
                }
                break
            }

            when {
                outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    cacheSpsPpsFromFormat(encoder.outputFormat)
                }
                outputIndex >= 0 -> {
                    try {
                        val outBuf = encoder.getOutputBuffer(outputIndex)
                        if (outBuf != null && bufferInfo.size > 0) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            val raw = ByteArray(bufferInfo.size)
                            outBuf.get(raw)

                            val isCodecConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            if (isCodecConfig) {
                                cachedSpsPps = AnnexBHelper.extractSpsPps(raw) ?: raw
                            } else {
                                // Also refresh cached SPS/PPS if encoder emits them inline
                                if (AnnexBHelper.containsSpsAndPps(raw)) {
                                    AnnexBHelper.extractSpsPps(raw)?.let { cachedSpsPps = it }
                                }
                                val isKeyframe =
                                    (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0 ||
                                        AnnexBHelper.containsIdr(raw)

                                val payload = if (isKeyframe) {
                                    idrFlashFrames.set(4)
                                    AnnexBHelper.ensureSpsPpsPrepended(raw, cachedSpsPps)
                                } else {
                                    raw
                                }

                                val seq = seqCounter.getAndIncrement() and 0xFFFF
                                val tsUs = if (bufferInfo.presentationTimeUs > 0L) {
                                    bufferInfo.presentationTimeUs
                                } else {
                                    SystemClock.elapsedRealtimeNanos() / 1_000L
                                }
                                val flags = if (isKeyframe) WireFormat.FLAG_VIDEO_KEYFRAME else 0
                                val wireFrame = WireFormat.encodeVideoFrame(
                                    flags = flags,
                                    seq = seq,
                                    timestampUs = tsUs,
                                    width = preset.width,
                                    height = preset.height,
                                    payload = payload,
                                )
                                onEncodedWireFrame(wireFrame, isKeyframe, NEVER_WAITS)
                            }
                        }
                    } finally {
                        try {
                            encoder.releaseOutputBuffer(outputIndex, false)
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
        }
    }

    private fun cacheSpsPpsFromFormat(format: MediaFormat) {
        val csd0 = format.getByteBuffer("csd-0")
        val csd1 = format.getByteBuffer("csd-1")
        if (csd0 == null && csd1 == null) return
        val b0 = csd0?.let { buf ->
            val dup = buf.duplicate()
            ByteArray(dup.remaining()).also { dup.get(it) }
        } ?: ByteArray(0)
        val b1 = csd1?.let { buf ->
            val dup = buf.duplicate()
            ByteArray(dup.remaining()).also { dup.get(it) }
        } ?: ByteArray(0)
        if (b0.isNotEmpty() || b1.isNotEmpty()) {
            cachedSpsPps = b0 + b1
        }
    }

    private fun releaseCodecResources() {
        synchronized(codecLock) {
            val c = codec
            codec = null
            if (c != null) {
                try {
                    c.stop()
                } catch (_: Throwable) {
                }
                try {
                    c.release()
                } catch (_: Throwable) {
                }
            }
            val s = inputSurface
            inputSurface = null
            if (s != null) {
                try {
                    s.release()
                } catch (_: Throwable) {
                }
            }
        }
    }

    companion object {
        /** The pattern keeps its own pace, also while the car does not take it. */
        private val NEVER_WAITS = VideoProducer {}
        private const val TAG = "SyntheticH264Encoder"
        private const val I_FRAME_INTERVAL_SEC = 2
    }
}
