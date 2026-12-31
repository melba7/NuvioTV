package com.nuvio.tv.core.links

import java.net.URLDecoder
import java.security.MessageDigest

/** What a debrid service needs to know of a torrent. The [infoHash] is in small hexadecimal digits. */
data class Torrent(val infoHash: String, val trackers: List<String> = emptyList()) {
    companion object {
        private val HEX = Regex("[0-9a-fA-F]{40}")
        private val BASE32 = Regex("[A-Za-z2-7]{32}")
        private const val DIGITS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

        fun ofHash(hash: String?): Torrent? = hash?.trim()?.let(::hexOf)?.let { Torrent(it) }

        fun ofMagnet(magnet: String?): Torrent? {
            if (magnet == null || !magnet.startsWith("magnet:", ignoreCase = true)) return null
            val parts = magnet.substringAfter('?', "").split('&').map { it.substringBefore('=').lowercase() to decoded(it.substringAfter('=', "")) }
            val hash = parts.firstNotNullOfOrNull { (name, value) ->
                value.takeIf { name.substringBefore('.') == "xt" && it.startsWith("urn:btih:", ignoreCase = true) }?.let { hexOf(it.substring(9)) }
            } ?: return null
            return Torrent(hash, parts.filter { (name, value) -> name.substringBefore('.') == "tr" && value.isNotBlank() }.map { it.second }.distinct())
        }

        /** Null when these [bytes] are not the file of a torrent. */
        fun ofFile(bytes: ByteArray): Torrent? = try {
            val reader = Bencode(bytes)
            var info: IntRange? = null
            val trackers = LinkedHashSet<String>()
            reader.dictionary { key ->
                val from = reader.at
                when (key) {
                    "announce" -> trackers += reader.text()
                    "announce-list" -> reader.list { reader.list { trackers += reader.text() } }
                    else -> reader.skip()
                }
                if (key == "info") info = from until reader.at
            }
            info?.let { range ->
                val hash = MessageDigest.getInstance("SHA-1").run {
                    update(bytes, range.first, range.last - range.first + 1)
                    digest()
                }
                Torrent(hash.joinToString("") { "%02x".format(it) }, trackers.filter { it.isNotBlank() })
            }
        } catch (_: IllegalArgumentException) {
            null
        }

        private fun hexOf(hash: String): String? = when {
            HEX.matches(hash) -> hash.lowercase()
            BASE32.matches(hash) -> hash.uppercase().map { DIGITS.indexOf(it).toString(2).padStart(5, '0') }.joinToString("")
                .chunked(4).joinToString("") { it.toInt(2).toString(16) }
            else -> null
        }

        private fun decoded(part: String): String = try {
            URLDecoder.decode(part.replace("+", "%2B"), "UTF-8")
        } catch (_: IllegalArgumentException) {
            part
        }
    }
}

/** Reads the format of torrent files. Whatever does not fit it ends in an [IllegalArgumentException]. */
private class Bencode(private val bytes: ByteArray) {
    var at = 0
        private set

    fun dictionary(value: (key: String) -> Unit) {
        expect('d')
        while (next() != 'e') value(text())
        at++
    }

    fun list(item: () -> Unit) {
        expect('l')
        while (next() != 'e') item()
        at++
    }

    fun text(): String {
        val length = number(':')
        require(length in 0..(bytes.size - at).toLong()) { "text beyond the end" }
        return String(bytes, at, length.toInt(), Charsets.UTF_8).also { at += length.toInt() }
    }

    fun skip() {
        var open = 0
        do {
            when (next()) {
                'd', 'l' -> { at++; open++ }
                'e' -> { at++; open-- }
                'i' -> { at++; number('e') }
                else -> {
                    val length = number(':')
                    require(length in 0..(bytes.size - at).toLong()) { "text beyond the end" }
                    at += length.toInt()
                }
            }
        } while (open > 0)
        require(open == 0) { "an end too many" }
    }

    private fun next(): Char {
        require(at < bytes.size) { "ends too early" }
        return bytes[at].toInt().toChar()
    }

    private fun expect(kind: Char) {
        require(next() == kind) { "not a $kind" }
        at++
    }

    private fun number(end: Char): Long {
        val from = at
        while (next() != end) {
            require(at - from < 20) { "too long a number" }
            at++
        }
        return requireNotNull(String(bytes, from, at++ - from, Charsets.US_ASCII).toLongOrNull()) { "not a number" }
    }
}
