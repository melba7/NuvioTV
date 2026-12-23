package com.nuvio.tv.core.recap

/**
 * What the picture sizes look like around the parts that are skipped, and where the video stands
 * still or is black. Only times and sizes, for checking by eye.
 */
internal object VideoPictureReport {
    fun write(
        log: VideoPictureLog,
        keyPictures: List<MatroskaSubtitleTextReader.KeyPicture>,
        found: List<RecapSegment>,
        planned: List<PlannedPart>,
    ): String {
        val out = StringBuilder()
        val all = log.between(0L, Long.MAX_VALUE)
        writeIndex(out, keyPictures)
        writeQuietStretches(out, all)
        for (part in planned) writeEdges(out, "planned ${part.kind}", all, part.startMs, part.endMs)
        for (part in found) {
            if (planned.any { it.startMs < part.endMs && part.startMs < it.endMs }) continue
            writeEdges(out, "not planned ${part.kind}", all, part.startMs, part.endMs)
        }
        return out.toString()
    }

    private fun writeEdges(out: StringBuilder, title: String, all: List<VideoPictureLog.Picture>, startMs: Long, endMs: Long) {
        writePictures(out, "$title from ${clock(startMs)}", all, startMs - 14_000L, startMs + 7_000L)
        writePictures(out, "$title until ${clock(endMs)}", all, endMs - 12_000L, endMs + 9_000L)
    }

    private fun writeIndex(out: StringBuilder, keys: List<MatroskaSubtitleTextReader.KeyPicture>) {
        out.append("index: ").append(keys.size).append(" key pictures\n")
        if (keys.size < 10) return
        val gaps = LongArray(keys.size - 1) { keys[it + 1].timeMs - keys[it].timeMs }
        val rates = LongArray(keys.size - 1) { (keys[it + 1].position - keys[it].position) / gaps[it].coerceAtLeast(1L) }
        fun LongArray.at(percent: Int): Long = sortedArray()[(size - 1) * percent / 100]
        out.append("gap ms p1 p10 p50 p90 p99: ").append(listOf(1, 10, 50, 90, 99).map { gaps.at(it) }).append('\n')
        out.append("bytes per ms p1 p10 p50 p90 p99: ").append(listOf(1, 10, 50, 90, 99).map { rates.at(it) }).append('\n')
        val usual = rates.at(50)
        for (i in gaps.indices) if (rates[i] * 100 < usual * LOW_RATE_PERCENT) {
            out.append("low ").append(clock(keys[i].timeMs)).append('-').append(clock(keys[i + 1].timeMs))
                .append(' ').append(rates[i]).append(" bytes per ms\n")
        }
        out.append("keys")
        for (i in gaps.indices) out.append(' ').append(keys[i].timeMs).append(':').append(rates[i])
        out.append("\n\n")
    }

    private fun writeQuietStretches(out: StringBuilder, all: List<VideoPictureLog.Picture>) {
        if (all.size < 100) return
        val usual = all.map { it.bytes }.sorted()[all.size / 2]
        out.append("pictures: ").append(all.size).append(" from ").append(clock(all.first().timeMs)).append(" to ")
            .append(clock(all.last().timeMs)).append(", median ").append(usual).append(" bytes\n")
        var i = 0
        while (i < all.size) {
            if (all[i].bytes * 100L > usual * QUIET_PERCENT) {
                i++
                continue
            }
            var end = i
            while (end + 1 < all.size && all[end + 1].bytes * 100L <= usual * QUIET_PERCENT &&
                all[end + 1].timeMs - all[end].timeMs < BREAK_MS
            ) end++
            val run = all.subList(i, end + 1)
            if (run.size >= MIN_RUN) {
                val next = all.getOrNull(end + 1)
                out.append("quiet ").append(clock(run.first().timeMs)).append('-').append(clock(next?.timeMs ?: run.last().timeMs))
                    .append(' ').append(run.size).append(" pictures, mean ").append(run.sumOf { it.bytes.toLong() } / run.size)
                    .append(", largest ").append(run.maxOf { it.bytes })
                    .append(", before ").append(all.getOrNull(i - 1)?.bytes ?: -1)
                    .append(", after ").append(next?.bytes ?: -1)
                    .append(", keys ").append(run.filter { it.isKey }.map { clock(it.timeMs) })
                    .append('\n')
            }
            i = end + 1
        }
        for (blink in BlackScreens.findBlinks(all, 0L, Long.MAX_VALUE)) {
            out.append("blink ").append(clock(blink.fromMs)).append('-').append(clock(blink.untilMs)).append('\n')
        }
        out.append('\n')
    }

    private fun writePictures(out: StringBuilder, title: String, all: List<VideoPictureLog.Picture>, fromMs: Long, untilMs: Long) {
        val shown = all.filter { it.timeMs in fromMs until untilMs }
        out.append(title).append(": ").append(shown.size).append(" pictures")
        for ((i, picture) in shown.withIndex()) {
            if (i % PER_ROW == 0) out.append('\n').append(clock(picture.timeMs))
            out.append(' ')
            if (picture.isKey) out.append('K')
            if (picture.bytes < 10_000) out.append(picture.bytes) else out.append(picture.bytes / 1000).append('k')
        }
        out.append("\n\n")
    }

    private fun clock(ms: Long): String =
        "${ms / 60_000}:${(ms / 1_000 % 60).toString().padStart(2, '0')}.${(ms % 1_000).toString().padStart(3, '0')}"

    private const val LOW_RATE_PERCENT = 45
    private const val QUIET_PERCENT = 12
    private const val MIN_RUN = 6
    private const val BREAK_MS = 500L
    private const val PER_ROW = 24
}
