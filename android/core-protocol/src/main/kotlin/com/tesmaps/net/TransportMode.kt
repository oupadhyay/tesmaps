package com.tesmaps.net

/** How the browser streams from the phone. The web client reads it from [CONFIG_PATH] before each connection. */
enum class TransportMode(val id: String, val label: String, val linkName: String) {
    WEBTRANSPORT("wt", "UDP (WebTransport)", "udp"),
    WEBSOCKET("ws", "TCP (wss)", "tcp");

    /**
     * [pageBuild] lets a page that was open since before an update of the app reload itself.
     * [flags] are the experimental behavior flags enabled for the page (matching `PageFlag` in `web/src/net/mode.ts`).
     * [session] changes on every phone server restart so a car browser that previously fell back to TCP retries UDP.
     */
    fun configJson(
        pageBuild: String?,
        flags: List<String> = emptyList(),
        session: String? = null,
    ): ByteArray {
        val page = if (pageBuild == null) "" else ""","page":"$pageBuild""""
        val turnedOn = if (flags.isEmpty()) "" else flags.joinToString(",", ""","flags":[""", "]") { "\"$it\"" }
        val sess = if (session.isNullOrBlank()) "" else ""","session":"$session""""
        return """{"transport":"$id"$page$turnedOn$sess}""".toByteArray()
    }

    companion object {
        const val CONFIG_PATH = "transport.json"
        private val BUILT_FILE = Regex("assets/(index-[\\w-]+\\.(?:js|css))")

        /**
         * The version of a built page: the names of its script and style, which contain a hash of their content.
         * Must match `pageBuild` in web/src/net/update.ts.
         */
        fun pageBuild(indexHtml: String): String? =
            BUILT_FILE.findAll(indexHtml).map { it.groupValues[1] }.toSortedSet().joinToString(" ").ifEmpty { null }

        fun fromId(id: String?): TransportMode = entries.firstOrNull { it.id == id } ?: WEBTRANSPORT
    }
}
