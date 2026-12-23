package com.nuvio.tv.core.recap

/**
 * Minimal reader for the text subtitle formats add-ons and containers deliver: SubRip (.srt),
 * WebVTT and SSA/ASS. It only needs each line's time and words, so styling is ignored.
 */
object SubtitleCueTextParser {
    private val TIMING = Regex(
        "(?:(\\d{1,3}):)?(\\d{1,2}):(\\d{2})[,.](\\d{1,3})\\s*-->\\s*(?:(\\d{1,3}):)?(\\d{1,2}):(\\d{2})[,.](\\d{1,3})"
    )
    private val ASS_TIME = Regex("(\\d+):(\\d{2}):(\\d{2})[.,](\\d{1,3})")

    fun parse(content: String): List<RecapCue> {
        val text = content.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
        val cues = if (looksLikeAss(text)) parseAss(text) else parseSrtOrVtt(text)
        return cues.filter { it.endMs > it.startMs && it.startMs >= 0 }.sortedBy { it.startMs }
    }

    private fun looksLikeAss(text: String): Boolean =
        text.contains("[Script Info]", ignoreCase = true) ||
            (text.contains("\nDialogue:") && text.contains("Format:"))

    private fun parseSrtOrVtt(text: String): List<RecapCue> {
        val out = ArrayList<RecapCue>()
        val lines = text.split('\n')
        var i = 0
        while (i < lines.size) {
            val match = timing(lines[i])
            if (match == null) {
                i++
                continue
            }
            val g = match.groupValues
            val start = toMs(g[1], g[2], g[3], g[4])
            val end = toMs(g[5], g[6], g[7], g[8])
            i++
            val body = StringBuilder()
            while (i < lines.size && lines[i].isNotBlank()) {
                // A timing line right after text means the blank separator is missing.
                if (timing(lines[i]) != null) break
                if (body.isNotEmpty()) body.append('\n')
                body.append(lines[i])
                i++
            }
            out.add(RecapCue(start, end, body.toString()))
        }
        return out
    }

    /** Searching for the pattern takes long, and most lines of a file are no timing lines. */
    private fun timing(line: String): MatchResult? = if (line.contains("-->")) TIMING.find(line) else null

    private fun parseAss(text: String): List<RecapCue> {
        val out = ArrayList<RecapCue>()
        var textFieldIndex = 9
        var startIndex = 1
        var endIndex = 2
        var inEvents = false
        for (line in text.split('\n')) {
            val trimmed = line.trim()
            if (trimmed.startsWith("[")) {
                inEvents = trimmed.equals("[Events]", ignoreCase = true)
                continue
            }
            if (!inEvents) continue
            if (trimmed.startsWith("Format:", ignoreCase = true)) {
                val fields = trimmed.substringAfter(':').split(',').map { it.trim().lowercase() }
                fields.indexOf("text").takeIf { it >= 0 }?.let { textFieldIndex = it }
                fields.indexOf("start").takeIf { it >= 0 }?.let { startIndex = it }
                fields.indexOf("end").takeIf { it >= 0 }?.let { endIndex = it }
                continue
            }
            if (!trimmed.startsWith("Dialogue:", ignoreCase = true)) continue
            val parts = trimmed.substringAfter(':').split(",", limit = textFieldIndex + 1)
            if (parts.size <= textFieldIndex) continue
            val start = assTime(parts[startIndex]) ?: continue
            val end = assTime(parts[endIndex]) ?: continue
            out.add(RecapCue(start, end, parts[textFieldIndex]))
        }
        return out
    }

    private fun assTime(value: String): Long? {
        val g = ASS_TIME.find(value.trim())?.groupValues ?: return null
        return toMs(g[1], g[2], g[3], g[4])
    }

    private fun toMs(hours: String, minutes: String, seconds: String, fraction: String): Long {
        val h = hours.toLongOrNull() ?: 0L
        val m = minutes.toLongOrNull() ?: 0L
        val s = seconds.toLongOrNull() ?: 0L
        val f = when (fraction.length) {
            1 -> (fraction.toLongOrNull() ?: 0L) * 100
            2 -> (fraction.toLongOrNull() ?: 0L) * 10
            else -> fraction.take(3).toLongOrNull() ?: 0L
        }
        return ((h * 60 + m) * 60 + s) * 1000 + f
    }
}
