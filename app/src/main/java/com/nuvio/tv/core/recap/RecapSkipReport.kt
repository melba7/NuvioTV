package com.nuvio.tv.core.recap

/** The lines of an episode with a mark at the ones that are skipped, for checking by eye. */
internal object RecapSkipReport {
    fun write(text: RecapEpisodeText, segments: List<RecapSegment>, source: String, earlierEpisodes: Int): String {
        val out = StringBuilder()
        out.append("source ").append(source).append(", earlier episodes ").append(earlierEpisodes).append('\n')
        for (segment in segments) {
            out.append(segment.kind).append(' ').append(clock(segment.startMs)).append('-').append(clock(segment.endMs))
                .append(" lines ").append(segment.matchedLines).append('/').append(segment.judgedLines).append('\n')
        }
        out.append('\n')
        for (line in text.lines) {
            val skipped = segments.any { line.startMs < it.endMs && line.endMs > it.startMs }
            out.append(if (skipped) "* " else "  ").append(clock(line.startMs)).append('-').append(clock(line.endMs)).append(' ')
            when (line.kind) {
                RecapEpisodeText.LineKind.SPEECH -> out.append(RecapText.join(line.words))
                RecapEpisodeText.LineKind.UNHEARD_SPEECH -> out.append("[speech without words]")
                RecapEpisodeText.LineKind.SOUND -> out.append("[sound]")
                RecapEpisodeText.LineKind.CREDIT -> out.append("[credit]")
            }
            out.append('\n')
        }
        return out.toString()
    }

    private fun clock(ms: Long): String {
        val tenths = ms / 100
        return "${tenths / 600}:${(tenths / 10 % 60).toString().padStart(2, '0')}.${tenths % 10}"
    }
}
