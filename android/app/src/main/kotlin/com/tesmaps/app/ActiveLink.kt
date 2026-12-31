package com.tesmaps.app

import com.tesmaps.net.TransportMode
import com.tesmaps.net.WebTransportBridge
import java.util.concurrent.atomic.AtomicReference

/**
 * The link that the car uses now, and the frames on it. It can differ from the selected mode during a switch: then the
 * old link still exists for a while and must not count for the new one.
 */
class ActiveLink(private val credits: () -> VideoCredits) {
    private val current = AtomicReference<TransportMode?>(null)

    val mode: TransportMode? get() = current.get()

    fun connect(link: TransportMode) {
        current.set(link)
        credits().onLinkChanged()
    }

    /** Returns false if another link has taken over, so that this end changes nothing. */
    fun disconnect(link: TransportMode): Boolean {
        if (!current.compareAndSet(link, null)) return false
        credits().onLinkChanged()
        return true
    }

    fun clear() = current.set(null)

    /** Sends a frame of [producer] with [transmit]. Returns false if the network did not take it. */
    fun send(producer: VideoProducer, transmit: (TransportMode) -> Boolean): Boolean {
        credits().onSending(producer)
        val sent = mode?.let(transmit) ?: false
        if (!sent) credits().onRefused(producer)
        return sent
    }

    fun onDelivered(link: TransportMode, frames: Int) {
        if (mode == link) credits().onDelivered(frames)
    }

    /** Returns true if [link] is in use and lost its delivery reports, see [VideoCredits.onCarAlive]. */
    fun onCarAlive(link: TransportMode): Boolean = mode == link && credits().onCarAlive()
}

/** Keeps [active] up to date with what the server of one [link] says, and passes on only what concerns the car. */
abstract class LinkListener(
    private val link: TransportMode,
    private val active: ActiveLink,
    private val log: (String) -> Unit,
) : WebTransportBridge.NativeCallback {
    protected abstract fun onCarConnected(remoteAddr: String)
    protected abstract fun onCarGone(reason: String)
    protected open fun onDeliveryUpdated() {}

    final override fun onClientConnected(remoteAddr: String) {
        log("Tesla client connected over ${link.id}: $remoteAddr")
        active.connect(link)
        onCarConnected(remoteAddr)
    }

    final override fun onClientDisconnected(reason: String) {
        log("Tesla client disconnected from ${link.id}: $reason")
        // After a transport switch, the old link times out while the new one is already streaming.
        if (active.disconnect(link)) onCarGone(reason)
    }

    final override fun onVideoDelivered(frames: Int) {
        active.onDelivered(link, frames)
        onDeliveryUpdated()
    }
}
