package com.nuvio.tv.core.recap

/**
 * The subtitle lines of one episode, cleaned up and ready for matching. It can be written to a
 * compact text form so an episode watched today can be matched against tomorrow's recap.
 */
class RecapEpisodeText internal constructor(
    internal val lines: List<Line>,
    /** False for text saved by an earlier version, which told less about each line. */
    internal val isCurrentFormat: Boolean = true,
    /** The video these are the times of, if that is known. */
    internal val video: RecapVideoMark? = null,
) {

    internal enum class LineKind(val code: Char) {
        /** Spoken words. */
        SPEECH('s'),

        /** People are talking but the caption gives no words, for example "[speaking Spanish]". */
        UNHEARD_SPEECH('u'),

        /** Music, sound descriptions and anything else without words. */
        SOUND('n'),

        /** Caption credits and subtitle site adverts. */
        CREDIT('c'),
    }

    internal class Line(
        val startMs: Long,
        val endMs: Long,
        val words: List<String>,
        val kind: LineKind,
        /** The sentence goes on in the next line. */
        val isUnfinished: Boolean = false,
    ) {
        val isSpoken: Boolean get() = kind == LineKind.SPEECH || kind == LineKind.UNHEARD_SPEECH
    }

    val lineCount: Int get() = lines.size

    val spokenLineCount: Int get() = lines.count { it.kind == LineKind.SPEECH }

    /** When somebody talks. */
    internal val spokenTimes: List<LongRange> get() = lines.filter { it.isSpoken }.map { it.startMs..it.endMs }

    /** Time of the last subtitle line; detection can only vouch for the episode up to here. */
    val coveredUntilMs: Long get() = lines.lastOrNull()?.endMs ?: 0L

    internal fun of(video: RecapVideoMark): RecapEpisodeText = RecapEpisodeText(lines, isCurrentFormat, video)

    fun encode(): String {
        val out = StringBuilder(lines.size * 48)
        out.append(FORMAT_HEADER)
        if (video != null) out.append('\t').append(video.lengthMs).append('\t').append(video.nameHash)
        out.append('\n')
        for (line in lines) {
            out.append(line.startMs).append('\t')
                .append(line.endMs).append('\t')
                .append(if (line.isUnfinished) line.kind.code.uppercaseChar() else line.kind.code).append('\t')
                .append(RecapText.join(line.words)).append('\n')
        }
        return out.toString()
    }

    companion object {
        private const val FORMAT_HEADER = "recap-lines-v2"
        private const val FIRST_FORMAT_HEADER = "recap-lines-v1"

        fun from(cues: List<RecapCue>): RecapEpisodeText {
            val lines = ArrayList<Line>(cues.size)
            for (cue in cues.sortedBy { it.startMs }) {
                if (cue.endMs <= cue.startMs) continue
                val words = RecapText.words(cue.text)
                val joined = RecapText.join(words)
                val kind = when {
                    words.isEmpty() ->
                        if (RecapText.marksUnheardSpeech(cue.text)) LineKind.UNHEARD_SPEECH else LineKind.SOUND
                    RecapText.isBoilerplate(joined) -> LineKind.CREDIT
                    else -> LineKind.SPEECH
                }
                val previous = lines.lastOrNull()
                // Some files repeat a line in two overlapping cues; keep one.
                if (previous != null && previous.kind == kind && previous.words == words &&
                    cue.startMs - previous.endMs < 1_000 && words.isNotEmpty()
                ) {
                    lines[lines.size - 1] =
                        Line(previous.startMs, maxOf(previous.endMs, cue.endMs), words, kind, previous.isUnfinished)
                    continue
                }
                val isSpeech = kind == LineKind.SPEECH
                lines.add(
                    Line(cue.startMs, cue.endMs, if (isSpeech) words else emptyList(), kind, isSpeech && RecapText.isUnfinished(cue.text))
                )
            }
            return RecapEpisodeText(lines)
        }

        fun decode(encoded: String): RecapEpisodeText? {
            val rows = encoded.split('\n')
            val head = rows.first().split('\t')
            val isCurrentFormat = head[0] == FORMAT_HEADER
            if (!isCurrentFormat && head[0] != FIRST_FORMAT_HEADER) return null
            val lines = ArrayList<Line>(rows.size)
            for (index in 1 until rows.size) {
                val row = rows[index]
                if (row.isEmpty()) continue
                val parts = row.split('\t')
                if (parts.size < 4) return null
                val start = parts[0].toLongOrNull() ?: return null
                val end = parts[1].toLongOrNull() ?: return null
                val code = parts[2].singleOrNull() ?: return null
                val kind = LineKind.entries.firstOrNull { it.code == code.lowercaseChar() } ?: return null
                val words = if (parts[3].isEmpty()) emptyList() else parts[3].split(' ')
                lines.add(Line(start, end, words, kind, isUnfinished = code.isUpperCase()))
            }
            val lengthMs = head.getOrNull(1)?.toLongOrNull()
            val nameHash = head.getOrNull(2)?.toIntOrNull()
            val video = if (lengthMs != null && nameHash != null) RecapVideoMark(lengthMs, nameHash) else null
            return RecapEpisodeText(lines, isCurrentFormat, video)
        }
    }
}
