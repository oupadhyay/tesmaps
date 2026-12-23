package com.tesmaps.net

/** How the browser streams from the phone. The web client reads it from [CONFIG_PATH] before each connection. */
enum class TransportMode(val id: String, val label: String) {
    WEBTRANSPORT("wt", "UDP (WebTransport)"),
    WEBSOCKET("ws", "TCP (wss)");

    fun configJson(): ByteArray = """{"transport":"$id"}""".toByteArray()

    companion object {
        const val CONFIG_PATH = "transport.json"
        fun fromId(id: String?): TransportMode = entries.firstOrNull { it.id == id } ?: WEBTRANSPORT
    }
}
