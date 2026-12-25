package com.tesmaps.net

/** How the browser streams from the phone. The web client reads it from [CONFIG_PATH] before each connection. */
enum class TransportMode(val id: String, val label: String, val linkName: String) {
    WEBTRANSPORT("wt", "UDP (WebTransport)", "udp"),
    WEBSOCKET("ws", "TCP (wss)", "tcp");

    fun configJson(): ByteArray = """{"transport":"$id"}""".toByteArray()

    companion object {
        const val CONFIG_PATH = "transport.json"
        fun fromId(id: String?): TransportMode = entries.firstOrNull { it.id == id } ?: WEBTRANSPORT
    }
}
