package com.tesmaps.telemetry

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The last step before a line is written to disk, so that a careless event cannot store private data: no pairing code,
 * IP or hardware addresses, device or network names, or touch positions.
 */
class PrivacyFilter(private val secrets: () -> List<String> = { emptyList() }) {
    fun clean(line: JsonObject): JsonObject = cleanObject(line, secrets().filter { it.isNotBlank() })

    /** Returns [source] itself if nothing in it had to change, which is so for almost every line. */
    private fun cleanObject(source: JsonObject, secrets: List<String>): JsonObject {
        var changed: MutableMap<String, JsonElement>? = null
        for ((key, value) in source) {
            if (key in PRIVATE_KEYS) {
                changed = (changed ?: LinkedHashMap(source)).also { it.remove(key) }
                continue
            }
            val clean = cleanElement(key, value, secrets)
            if (clean !== value) changed = (changed ?: LinkedHashMap(source)).also { it[key] = clean }
        }
        return changed?.let(::JsonObject) ?: source
    }

    private fun cleanElement(key: String, value: JsonElement, secrets: List<String>): JsonElement = when (value) {
        is JsonObject -> cleanObject(value, secrets)
        is JsonArray -> JsonArray(value.map { cleanElement(key, it, secrets) })
        is JsonPrimitive -> {
            val clean = if (value.isString) cleanText(key, value.content, secrets) else value.content
            if (clean == value.content) value else JsonPrimitive(clean)
        }
    }

    private fun cleanText(key: String, text: String, secrets: List<String>): String {
        var out = text
        for (secret in secrets) if (out.contains(secret, ignoreCase = true)) out = out.replace(secret, "[code]", ignoreCase = true)
        // A browser version such as Chrome/155.0.0.0 looks like an address.
        if (key == "userAgent") return out
        // Every address has a dot or a colon. Most texts have neither, and the patterns are slow.
        if ('.' !in out && ':' !in out) return out
        for (pattern in ADDRESSES) out = pattern.replace(out, "[address]")
        return out
    }

    private companion object {
        val PRIVATE_KEYS = setOf(
            "lastTouchXNorm", "lastTouchYNorm", "lastTouchAction", // touch positions, in files of older versions
            "linkDetail", "virtualIp", "host", "url", // addresses
            "deviceName", "routedDevice", "ssid", "bssid", // names that people give their devices and networks
            "secret", "code", "auth",
            "browserTelemetry", // a second copy of the event line
        )
        const val HEX = "[0-9a-fA-F]"
        val ADDRESSES = listOf(
            Regex("(?:::[fF]{4}:)?(?<![\\d.])(?:\\d{1,3}\\.){3}\\d{1,3}(?!\\d|\\.\\d)"),
            Regex("(?<![\\w:])(?:$HEX{2}:){5}$HEX{2}(?![\\w:])"),
            Regex("(?<![\\w:])(?:$HEX{1,4}:){7}$HEX{1,4}(?![\\w:])"),
            Regex("(?<![\\w:])(?:$HEX{1,4}(?::$HEX{1,4})*)?::(?:$HEX{1,4}(?::$HEX{1,4})*)?(?![\\w:])"),
        )
    }
}
