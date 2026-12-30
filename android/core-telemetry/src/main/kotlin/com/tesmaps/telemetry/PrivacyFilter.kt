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
    fun clean(line: JsonObject): JsonObject {
        val raw = secrets()
        val singleSecret: String?
        val multiSecrets: List<String>?
        when (raw.size) {
            0 -> {
                singleSecret = null
                multiSecrets = null
            }
            1 -> {
                singleSecret = raw[0].takeIf { it.isNotBlank() }
                multiSecrets = null
            }
            else -> {
                singleSecret = null
                var allNonBlank = true
                for (i in 0 until raw.size) {
                    if (raw[i].isBlank()) {
                        allNonBlank = false
                        break
                    }
                }
                multiSecrets = if (allNonBlank) raw else raw.filter { it.isNotBlank() }
            }
        }
        val firstLo: Char
        val firstHi: Char
        if (singleSecret != null && isPureAscii(singleSecret)) {
            val c = singleSecret[0]
            firstLo = if (c in 'A'..'Z') (c.code or 0x20).toChar() else c
            firstHi = if (c in 'a'..'z') (c.code and 0xDF).toChar() else c
        } else {
            firstLo = '\u0000'
            firstHi = '\u0000'
        }
        return cleanObject(line, singleSecret, firstLo, firstHi, multiSecrets)
    }

    private fun cleanObject(
        source: JsonObject,
        singleSecret: String?,
        firstLo: Char,
        firstHi: Char,
        multiSecrets: List<String>?,
    ): JsonObject {
        var index = 0
        for (entry in source.entries) {
            val key = entry.key
            val value = entry.value
            if (isPrivateKey(key)) {
                return rebuildObject(source, index, singleSecret, firstLo, firstHi, multiSecrets)
            }
            val cleaned: JsonElement = when (value) {
                is JsonPrimitive -> {
                    if (!value.isString) value
                    else {
                        val text = value.content
                        val out = if (multiSecrets == null) {
                            cleanTextSingleSecret(key, text, singleSecret, firstLo, firstHi)
                        } else {
                            cleanTextMultiSecrets(key, text, multiSecrets)
                        }
                        if (out === text) value else JsonPrimitive(out)
                    }
                }
                is JsonObject -> cleanObject(value, singleSecret, firstLo, firstHi, multiSecrets)
                is JsonArray -> cleanArray(key, value, singleSecret, firstLo, firstHi, multiSecrets)
            }
            if (cleaned !== value) {
                return rebuildObject(source, index, singleSecret, firstLo, firstHi, multiSecrets, cleaned)
            }
            index++
        }
        return source
    }

    /** Cold path: only reached when at least one key is private or one value was redacted. */
    private fun rebuildObject(
        source: JsonObject,
        dirtyIndex: Int,
        singleSecret: String?,
        firstLo: Char,
        firstHi: Char,
        multiSecrets: List<String>?,
        alreadyCleanedAtDirty: JsonElement? = null,
    ): JsonObject {
        val map = LinkedHashMap<String, JsonElement>(source.size)
        var i = 0
        for (entry in source.entries) {
            val key = entry.key
            val value = entry.value
            if (i < dirtyIndex) {
                map[key] = value
            } else if (i == dirtyIndex) {
                if (alreadyCleanedAtDirty != null) map[key] = alreadyCleanedAtDirty
            } else if (!isPrivateKey(key)) {
                map[key] = when (value) {
                    is JsonPrimitive -> {
                        if (!value.isString) value
                        else {
                            val text = value.content
                            val out = if (multiSecrets == null) {
                                cleanTextSingleSecret(key, text, singleSecret, firstLo, firstHi)
                            } else {
                                cleanTextMultiSecrets(key, text, multiSecrets)
                            }
                            if (out === text) value else JsonPrimitive(out)
                        }
                    }
                    is JsonObject -> cleanObject(value, singleSecret, firstLo, firstHi, multiSecrets)
                    is JsonArray -> cleanArray(key, value, singleSecret, firstLo, firstHi, multiSecrets)
                }
            }
            i++
        }
        return JsonObject(map)
    }

    private fun cleanArray(
        key: String,
        source: JsonArray,
        singleSecret: String?,
        firstLo: Char,
        firstHi: Char,
        multiSecrets: List<String>?,
    ): JsonArray {
        var rebuilt: ArrayList<JsonElement>? = null
        for (i in 0 until source.size) {
            val elem = source[i]
            val cleaned: JsonElement = when (elem) {
                is JsonPrimitive -> {
                    if (!elem.isString) elem
                    else {
                        val text = elem.content
                        val out = if (multiSecrets == null) {
                            cleanTextSingleSecret(key, text, singleSecret, firstLo, firstHi)
                        } else {
                            cleanTextMultiSecrets(key, text, multiSecrets)
                        }
                        if (out === text) elem else JsonPrimitive(out)
                    }
                }
                is JsonObject -> cleanObject(elem, singleSecret, firstLo, firstHi, multiSecrets)
                is JsonArray -> cleanArray(key, elem, singleSecret, firstLo, firstHi, multiSecrets)
            }
            if (rebuilt == null) {
                if (cleaned !== elem) {
                    val list = ArrayList<JsonElement>(source.size)
                    for (j in 0 until i) list.add(source[j])
                    list.add(cleaned)
                    rebuilt = list
                }
            } else {
                rebuilt.add(cleaned)
            }
        }
        return if (rebuilt == null) source else JsonArray(rebuilt)
    }

    /** Lean, JIT-inlineable single-pass scanner for the common 0- or 1-secret path. */
    private fun cleanTextSingleSecret(
        key: String,
        text: String,
        singleSecret: String?,
        firstLo: Char,
        firstHi: Char,
    ): String {
        val len = text.length
        val maxSecretIdx = if (singleSecret != null && len >= singleSecret.length) {
            if (firstLo == '\u0000') {
                return redactAddresses(key, text.replace(singleSecret, "[code]", ignoreCase = true))
            }
            len - singleSecret.length
        } else {
            -1
        }
        var dots = 0
        var colons = 0
        var hasDoubleColon = false
        var prevColon = false
        var secretHit = false
        var orBits = 0
        var i = 0
        while (i < len) {
            val c = text[i]
            orBits = orBits or c.code
            if (c == '.') {
                dots++
                prevColon = false
            } else if (c == ':') {
                colons++
                if (prevColon) hasDoubleColon = true
                prevColon = true
            } else {
                prevColon = false
            }
            if (i <= maxSecretIdx && (c == firstLo || c == firstHi)) {
                secretHit = true
            }
            i++
        }
        // Any non-ASCII char may Unicode case-fold to ASCII (e.g. \u212A->K, \u017F->s, \u0130->I).
        val unicodeSecretFallback = maxSecretIdx >= 0 && (orBits and 0x7F.inv()) != 0
        if (!secretHit && !unicodeSecretFallback && dots < 3 && colons < 5 && !hasDoubleColon) return text
        return cleanTextSlow(
            key,
            text,
            if (secretHit || unicodeSecretFallback) singleSecret else null,
            dots,
            colons,
            hasDoubleColon,
            unicodeFallback = unicodeSecretFallback,
        )
    }

    private fun cleanTextSlow(
        key: String,
        text: String,
        secret: String?,
        dots: Int,
        colons: Int,
        hasDoubleColon: Boolean,
        unicodeFallback: Boolean = false,
    ): String {
        var out = text
        if (secret != null && (unicodeFallback || containsIgnoreCase(out, secret))) {
            val replaced = out.replace(secret, "[code]", ignoreCase = true)
            if (replaced !== out) {
                return redactAddresses(key, replaced)
            }
        }
        if (dots < 3 && colons < 5 && !hasDoubleColon) return out
        if (key == "userAgent") return out
        if (dots >= 3 && hasAtLeastFourDigits(out)) out = IPV4_REGEX.replace(out, "[address]")
        if (colons >= 5) out = MAC_REGEX.replace(out, "[address]")
        if (colons >= 7) out = IPV6_FULL_REGEX.replace(out, "[address]")
        if (hasDoubleColon && out.indexOf("::") >= 0) out = IPV6_COMPRESSED_REGEX.replace(out, "[address]")
        return out
    }

    private fun cleanTextMultiSecrets(
        key: String,
        text: String,
        multiSecrets: List<String>,
    ): String {
        var out = text
        val asciiText = isPureAscii(out)
        for (i in 0 until multiSecrets.size) {
            val secret = multiSecrets[i]
            if (out.length >= secret.length) {
                if (!asciiText || !isPureAscii(secret)) {
                    out = out.replace(secret, "[code]", ignoreCase = true)
                } else if (containsIgnoreCase(out, secret)) {
                    out = out.replace(secret, "[code]", ignoreCase = true)
                }
            }
        }
        return redactAddresses(key, out)
    }

    private fun redactAddresses(key: String, text: String): String {
        // A browser version such as Chrome/155.0.0.0 looks like an address.
        if (key == "userAgent") return text
        val len = text.length
        if (len < 2) return text
        var dots = 0
        var colons = 0
        var hasDoubleColon = false
        var prevColon = false
        for (i in 0 until len) {
            val c = text[i]
            if (c == '.') {
                dots++
                prevColon = false
            } else if (c == ':') {
                colons++
                if (prevColon) hasDoubleColon = true
                prevColon = true
            } else {
                prevColon = false
            }
        }
        if (dots < 3 && colons < 5 && !hasDoubleColon) return text
        var out = text
        if (dots >= 3 && hasAtLeastFourDigits(out)) out = IPV4_REGEX.replace(out, "[address]")
        if (colons >= 5) out = MAC_REGEX.replace(out, "[address]")
        if (colons >= 7) out = IPV6_FULL_REGEX.replace(out, "[address]")
        if (hasDoubleColon && out.indexOf("::") >= 0) out = IPV6_COMPRESSED_REGEX.replace(out, "[address]")
        return out
    }

    private companion object {
        fun isPrivateKey(key: String): Boolean = when (key) {
            "lastTouchXNorm", "lastTouchYNorm", "lastTouchAction",
            "linkDetail", "virtualIp", "host", "url",
            "deviceName", "routedDevice", "ssid", "bssid",
            "secret", "code", "auth",
            "browserTelemetry",
            -> true
            else -> false
        }

        fun isPureAscii(s: String): Boolean {
            var orBits = 0
            for (i in 0 until s.length) orBits = orBits or s[i].code
            return (orBits and 0x7F.inv()) == 0
        }

        fun hasAtLeastFourDigits(s: String): Boolean {
            var digits = 0
            for (i in 0 until s.length) {
                if (s[i] in '0'..'9' && ++digits >= 4) return true
            }
            return false
        }

        fun containsIgnoreCase(haystack: String, needle: String): Boolean {
            val nLen = needle.length
            val maxStart = haystack.length - nLen
            if (maxStart < 0) return false
            if (nLen == 0) return true
            val first = needle[0]
            if (first.code >= 128) return haystack.indexOf(needle, 0, ignoreCase = true) >= 0
            val firstLo = if (first in 'A'..'Z') (first.code or 0x20).toChar() else first
            val firstHi = if (first in 'a'..'z') (first.code and 0xDF).toChar() else first
            var i = 0
            while (i <= maxStart) {
                val c = haystack[i]
                if (c == firstLo || c == firstHi) {
                    if (haystack.regionMatches(i, needle, 0, nLen, ignoreCase = true)) return true
                }
                i++
            }
            return false
        }

        const val HEX = "[0-9a-fA-F]"
        val IPV4_REGEX = Regex("(?:::[fF]{4}:)?(?<![\\d.])(?:\\d{1,3}\\.){3}\\d{1,3}(?!\\d|\\.\\d)")
        val MAC_REGEX = Regex("(?<![\\w:])(?:$HEX{2}:){5}$HEX{2}(?![\\w:])")
        val IPV6_FULL_REGEX = Regex("(?<![\\w:])(?:$HEX{1,4}:){7}$HEX{1,4}(?![\\w:])")
        val IPV6_COMPRESSED_REGEX = Regex("(?<![\\w:])(?:$HEX{1,4}(?::$HEX{1,4})*)?::(?:$HEX{1,4}(?::$HEX{1,4})*)?(?![\\w:])")
    }
}
