/**
 * Tesmaps AudioWorkletProcessor (Phase 0)
 *
 * - Media stream (streamId=1): 48 kHz stereo (or mono) Int16 PCM -> pre-allocated stereo ring buffer
 * - Speech / System streams (streamId=2,3): 16 kHz mono (3x linear upsample to 48 kHz, or arbitrary ratio)
 * - 50 ms jitter prebuffer per stream, bounded max latency (~240 ms)
 * - Smooth -12 dB ducking on Media when Speech is active or DUCK flag (0x01) is set
 * - Soft-fade underrun decay (64 samples) + soft-fade attack to eliminate audible clicks/pops
 */

const STREAM_MEDIA = 1;
const STREAM_SPEECH = 2;
const STREAM_SYSTEM = 3;

const FLAG_DUCK = 0x01;
const FLAG_END = 0x02;
const FLAG_STEREO = 0x04;

const DUCK_GAIN = 0.251188643150958; // 10^(-12 / 20) = -12 dB
const INV_INT16 = 1 / 32768;

class StereoRingBuffer {
  constructor(capacityFrames, prebufferFrames, maxFrames) {
    this.capacity = capacityFrames;
    this.prebufferFrames = prebufferFrames;
    this.maxFrames = maxFrames;
    this.left = new Float32Array(capacityFrames);
    this.right = new Float32Array(capacityFrames);
    this.readIdx = 0;
    this.writeIdx = 0;
    this.count = 0;
    this.playing = false;
    this.eofSeen = false;
    this.underruns = 0;
    this.lastL = 0;
    this.lastR = 0;
    this.fadeOutRemaining = 0;
    this.fadeInRemaining = 0;
    this.lastInputL = 0;
    this.lastInputR = 0;
  }

  reset() {
    this.readIdx = 0;
    this.writeIdx = 0;
    this.count = 0;
    this.playing = false;
    this.eofSeen = false;
    this.lastL = 0;
    this.lastR = 0;
    this.fadeOutRemaining = 0;
    this.fadeInRemaining = 0;
    this.lastInputL = 0;
    this.lastInputR = 0;
  }

  pushInt16(int16Samples, srcSampleRate, dstSampleRate, isStereo, isEnd) {
    const channels = isStereo ? 2 : 1;
    const srcFrames = Math.floor(int16Samples.length / channels);
    if (srcFrames > 0) {
      if (srcSampleRate === dstSampleRate || srcSampleRate <= 0) {
        for (let i = 0; i < srcFrames; i++) {
          const l = int16Samples[i * channels] * INV_INT16;
          const r = isStereo ? int16Samples[i * channels + 1] * INV_INT16 : l;
          this.writeFrame(l, r);
          this.lastInputL = l;
          this.lastInputR = r;
        }
      } else {
        // Exact 3x upsample for 16 kHz -> 48 kHz (and general linear interpolation for any ratio)
        const ratio = dstSampleRate / srcSampleRate;
        const outFrames = Math.max(1, Math.round(srcFrames * ratio));
        for (let o = 0; o < outFrames; o++) {
          const srcPos = (o + 0.5) / ratio - 0.5;
          const idx0 = Math.floor(srcPos);
          const frac = srcPos - idx0;
          const idx1 = Math.min(srcFrames - 1, idx0 + 1);

          let l0;
          let r0;
          if (idx0 < 0) {
            l0 = this.lastInputL;
            r0 = this.lastInputR;
          } else {
            l0 = int16Samples[idx0 * channels] * INV_INT16;
            r0 = isStereo ? int16Samples[idx0 * channels + 1] * INV_INT16 : l0;
          }
          const l1 = int16Samples[idx1 * channels] * INV_INT16;
          const r1 = isStereo ? int16Samples[idx1 * channels + 1] * INV_INT16 : l1;
          this.writeFrame(l0 + (l1 - l0) * frac, r0 + (r1 - r0) * frac);
        }
        const lastIdx = (srcFrames - 1) * channels;
        this.lastInputL = int16Samples[lastIdx] * INV_INT16;
        this.lastInputR = isStereo ? int16Samples[lastIdx + 1] * INV_INT16 : this.lastInputL;
      }
    }

    // Bound latency if buffer grows past maxFrames
    if (this.count > this.maxFrames) {
      const drop = this.count - this.prebufferFrames;
      this.readIdx = (this.readIdx + drop) % this.capacity;
      this.count -= drop;
    }

    if (isEnd) {
      this.eofSeen = true;
      if (!this.playing && this.count > 0) {
        this.playing = true;
        this.fadeInRemaining = 64;
      }
    } else {
      this.eofSeen = false;
      if (!this.playing && this.count >= this.prebufferFrames) {
        this.playing = true;
        this.fadeInRemaining = 64;
      }
    }
  }

  writeFrame(l, r) {
    if (this.count === this.capacity) {
      this.readIdx = (this.readIdx + 1) % this.capacity;
      this.count--;
    }
    this.left[this.writeIdx] = l;
    this.right[this.writeIdx] = r;
    this.writeIdx = (this.writeIdx + 1) % this.capacity;
    this.count++;
  }

  /**
   * Read 1 stereo frame with soft-fade attack/underrun. Writes `[l, r]` into `outPair`.
   * Returns true if stream produced non-silent active audio.
   */
  readFrame(outPair) {
    if (this.playing && this.count > 0) {
      let l = this.left[this.readIdx];
      let r = this.right[this.readIdx];
      this.readIdx = (this.readIdx + 1) % this.capacity;
      this.count--;

      if (this.fadeInRemaining > 0) {
        const gain = (65 - this.fadeInRemaining) / 64;
        l *= gain;
        r *= gain;
        this.fadeInRemaining--;
      }

      this.lastL = l;
      this.lastR = r;
      outPair[0] = l;
      outPair[1] = r;
      return true;
    }

    if (this.playing && this.count === 0) {
      this.playing = false;
      if (!this.eofSeen) {
        this.underruns++;
      }
      this.eofSeen = false;
      this.fadeOutRemaining = 64;
    }

    if (this.fadeOutRemaining > 0) {
      const gain = (this.fadeOutRemaining - 1) / 64;
      outPair[0] = this.lastL * gain;
      outPair[1] = this.lastR * gain;
      this.fadeOutRemaining--;
      if (this.fadeOutRemaining === 0) {
        this.lastL = 0;
        this.lastR = 0;
      }
      return true;
    }

    outPair[0] = 0;
    outPair[1] = 0;
    return false;
  }
}

class TesmapsAudioProcessor extends AudioWorkletProcessor {
  constructor() {
    super();
    const sr = sampleRate || 48000;
    const capacity = Math.round(sr * 0.5); // 500 ms ring buffer
    const prebuffer = Math.round(sr * 0.05); // 50 ms jitter buffer
    const maxLatency = Math.round(sr * 0.24); // 240 ms cap

    this.sampleRateHz = sr;
    this.media = new StereoRingBuffer(capacity, prebuffer, maxLatency);
    this.speech = new StereoRingBuffer(capacity, prebuffer, maxLatency);
    this.mediaPair = new Float32Array(2);
    this.speechPair = new Float32Array(2);

    this.duckGain = 1.0;
    this.duckHoldFrames = 0;
    this.duckFlagActive = false;
    this.duckAttackStep = (1.0 - DUCK_GAIN) / Math.max(1, Math.round(sr * 0.03)); // 30 ms attack
    this.duckReleaseStep = (1.0 - DUCK_GAIN) / Math.max(1, Math.round(sr * 0.16)); // 160 ms release

    this.quantaSinceStats = 0;
    this.statsIntervalQuanta = Math.max(1, Math.round((sr / 128) * 0.5));

    this.port.onmessage = (event) => {
      const msg = event.data;
      if (!msg || typeof msg !== "object") return;
      if (msg.type === "reset") {
        this.media.reset();
        this.speech.reset();
        this.duckGain = 1.0;
        this.duckHoldFrames = 0;
        this.duckFlagActive = false;
        return;
      }
      if (
        msg.type === "pcm" &&
        msg.pcm &&
        ArrayBuffer.isView(msg.pcm) &&
        msg.pcm.BYTES_PER_ELEMENT === 2
      ) {
        const flags = msg.flags | 0;
        const isStereo = (flags & FLAG_STEREO) !== 0;
        const isDuck = (flags & FLAG_DUCK) !== 0;
        const isEnd = (flags & FLAG_END) !== 0;
        const srcSr = msg.sampleRate || (msg.streamId === STREAM_SPEECH ? 16000 : 48000);

        if (isDuck) {
          this.duckFlagActive = true;
          this.duckHoldFrames = Math.round(this.sampleRateHz * 0.2);
        } else if (isEnd && (msg.streamId === STREAM_SPEECH || msg.streamId === STREAM_SYSTEM)) {
          this.duckFlagActive = false;
        }

        if (msg.streamId === STREAM_MEDIA) {
          this.media.pushInt16(msg.pcm, srcSr, this.sampleRateHz, isStereo, isEnd);
        } else if (msg.streamId === STREAM_SPEECH || msg.streamId === STREAM_SYSTEM) {
          this.speech.pushInt16(msg.pcm, srcSr, this.sampleRateHz, isStereo, isEnd);
          if (msg.streamId === STREAM_SPEECH) {
            this.duckHoldFrames = Math.round(this.sampleRateHz * 0.18);
          }
        }
      }
    };
  }

  process(_inputs, outputs) {
    const out = outputs[0];
    if (!out || out.length === 0) return true;
    const outL = out[0];
    const outR = out.length > 1 ? out[1] : null;
    const frames = outL.length;

    const mPair = this.mediaPair;
    const sPair = this.speechPair;

    for (let i = 0; i < frames; i++) {
      const mediaActive = this.media.readFrame(mPair);
      const speechActive = this.speech.readFrame(sPair);

      const shouldDuck = speechActive || this.duckFlagActive || this.duckHoldFrames > 0;
      if (speechActive) {
        this.duckHoldFrames = Math.round(this.sampleRateHz * 0.15);
      } else if (this.duckHoldFrames > 0) {
        this.duckHoldFrames--;
        if (this.duckHoldFrames === 0) {
          this.duckFlagActive = false;
        }
      }

      if (shouldDuck) {
        this.duckGain = Math.max(DUCK_GAIN, this.duckGain - this.duckAttackStep);
      } else {
        this.duckGain = Math.min(1.0, this.duckGain + this.duckReleaseStep);
      }

      let l = (mediaActive ? mPair[0] * this.duckGain : 0) + (speechActive ? sPair[0] : 0);
      let r = (mediaActive ? mPair[1] * this.duckGain : 0) + (speechActive ? sPair[1] : 0);

      // Soft clip protection
      if (l > 1) l = 1;
      else if (l < -1) l = -1;
      if (r > 1) r = 1;
      else if (r < -1) r = -1;

      outL[i] = l;
      if (outR) outR[i] = r;
    }

    this.quantaSinceStats++;
    if (this.quantaSinceStats >= this.statsIntervalQuanta) {
      this.quantaSinceStats = 0;
      const msPerFrame = 1000 / this.sampleRateHz;
      this.port.postMessage({
        type: "stats",
        mediaBufferedMs: Math.round(this.media.count * msPerFrame),
        speechBufferedMs: Math.round(this.speech.count * msPerFrame),
        underruns: this.media.underruns + this.speech.underruns,
        ducking: this.duckGain < 0.99,
        mediaActive: this.media.playing,
        speechActive: this.speech.playing
      });
    }

    return true;
  }
}

registerProcessor("tesmaps-audio-processor", TesmapsAudioProcessor);
