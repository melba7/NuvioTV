package com.nuvio.tv.core.recap

/**
 * What the pictures of an episode have shown about the edges of its parts. It is kept, so that the
 * next time it is there from the start, before any of those pictures have been loaded.
 */
internal class SeenEdges(
    val blacks: Collection<BlackScreen>,
    /** Where parts start, by the talk they were found in. */
    val starts: Map<RecapSegment.Talk, Long>,
    /** What the words took for a preview and turned out to be a scene. */
    val scenes: Set<RecapSegment.Talk>,
    /** Where parts end that do not end in black. */
    val ends: Map<RecapSegment.Talk, Long> = emptyMap(),
) {
    /** [video] is the one the pictures are of. */
    fun encode(video: RecapVideoMark): String = buildString {
        append(HEADER).append('\t').append(video.lengthMs).append('\t').append(video.nameHash).append('\n')
        for (black in blacks) row(BLACK, black.fromMs, black.untilMs)
        for ((talk, startMs) in starts) row(START, talk.beforeEndMs, talk.firstWordMs, talk.lastWordMs, talk.nextMs, startMs)
        for ((talk, endMs) in ends) row(END, talk.beforeEndMs, talk.firstWordMs, talk.lastWordMs, talk.nextMs, endMs)
        for (talk in scenes) row(SCENE, talk.beforeEndMs, talk.firstWordMs, talk.lastWordMs, talk.nextMs)
    }

    private fun StringBuilder.row(what: String, vararg times: Long) {
        append(what)
        for (time in times) append('\t').append(time)
        append('\n')
    }

    companion object {
        /** Goes up whenever the pictures are read in another way than before. */
        private const val HEADER = "recap-edges-4"

        /** The one before was right about the starts of previews that end in a black screen, and only about those. */
        private const val HEADER_BEFORE = "recap-edges-3"
        private const val BLACK = "black"
        private const val START = "start"
        private const val END = "end"
        private const val SCENE = "scene"

        /**
         * Null when [encoded] is not about [video]. A file of the same length that goes by another
         * name shows the same pictures at the same times.
         */
        fun decode(encoded: String, video: RecapVideoMark): SeenEdges? {
            val rows = encoded.split('\n').filter { it.isNotEmpty() }.map { it.split('\t') }
            val head = rows.firstOrNull()?.takeIf { it.size == 3 && (it[0] == HEADER || it[0] == HEADER_BEFORE) } ?: return null
            if (!video.hasLength(head[1].toLongOrNull() ?: return null)) return null
            val blacks = ArrayList<BlackScreen>()
            val starts = HashMap<RecapSegment.Talk, Long>()
            val ends = HashMap<RecapSegment.Talk, Long>()
            val scenes = HashSet<RecapSegment.Talk>()
            for (row in rows.drop(1)) {
                val times = row.drop(1).map { it.toLongOrNull() ?: return null }
                when {
                    row[0] == BLACK && times.size == 2 -> blacks.add(BlackScreen(times[0], times[1]))
                    row[0] == START && times.size == 5 -> starts[talk(times)] = times[4]
                    row[0] == END && times.size == 5 -> ends[talk(times)] = times[4]
                    row[0] == SCENE && times.size == 4 -> scenes.add(talk(times))
                    else -> return null
                }
            }
            if (head[0] == HEADER_BEFORE && blacks.isEmpty()) starts.clear()
            return SeenEdges(blacks, starts, scenes, ends)
        }

        private fun talk(times: List<Long>) = RecapSegment.Talk(times[0], times[1], times[2], times[3])
    }
}
