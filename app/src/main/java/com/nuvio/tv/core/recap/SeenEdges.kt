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
    /** Where parts end, by the talk they were found in. Previews that end in black are not among them. */
    val ends: Map<RecapSegment.Talk, Long> = emptyMap(),
    /** Where previews start by their sign, and whether that is sure. */
    val signed: Map<Long, Boolean> = emptyMap(),
    /** The first picture behind the title card that tells the end of the recap. */
    val behindCardMs: Long? = null,
    /** True when that card has been looked for among the pictures at the end of the recap. */
    val isCardLookedFor: Boolean = false,
) {
    /** True when nothing more can be found out about where the recap with this [talk] ends. */
    fun isEndSureOf(talk: RecapSegment.Talk): Boolean = behindCardMs != null || isCardLookedFor && talk in ends

    /** [video] is the one the pictures are of. */
    fun encode(video: RecapVideoMark): String = buildString {
        append(HEADER).append('\t').append(video.lengthMs).append('\t').append(video.nameHash).append('\n')
        for (black in blacks) row(BLACK, black.fromMs, black.untilMs)
        for ((talk, startMs) in starts) row(START, talk.beforeEndMs, talk.firstWordMs, talk.lastWordMs, talk.nextMs, startMs)
        for ((talk, endMs) in ends) row(END, talk.beforeEndMs, talk.firstWordMs, talk.lastWordMs, talk.nextMs, endMs)
        for (talk in scenes) row(SCENE, talk.beforeEndMs, talk.firstWordMs, talk.lastWordMs, talk.nextMs)
        for ((startMs, isSure) in signed) row(SIGN, startMs, if (isSure) 1L else 0L)
        if (behindCardMs != null) row(CARD, behindCardMs) else if (isCardLookedFor) row(CARD)
    }

    private fun StringBuilder.row(what: String, vararg times: Long) {
        append(what)
        for (time in times) append('\t').append(time)
        append('\n')
    }

    companion object {
        /** Goes up whenever the pictures are read in another way than before. */
        private const val HEADER = "recap-edges-6"

        /**
         * Earlier versions were right about everything but the starts. The first ones did not know the signs, and the
         * last one could settle on a start before it had seen all the pictures there.
         */
        private val EARLIER_HEADERS = setOf("recap-edges-3", "recap-edges-4", "recap-edges-5")
        private const val BLACK = "black"
        private const val START = "start"
        private const val END = "end"
        private const val SCENE = "scene"
        private const val SIGN = "sign"
        private const val CARD = "card"

        /** The video that [encoded] is about. */
        fun videoIn(encoded: String): RecapVideoMark? {
            val head = encoded.substringBefore('\n').split('\t')
            return RecapVideoMark(head.getOrNull(1)?.toLongOrNull() ?: return null, head.getOrNull(2)?.toIntOrNull() ?: return null)
        }

        /**
         * Null when [encoded] is not about [video]. A file of the same length that goes by another
         * name shows the same pictures at the same times.
         */
        fun decode(encoded: String, video: RecapVideoMark): SeenEdges? {
            val rows = encoded.split('\n').filter { it.isNotEmpty() }.map { it.split('\t') }
            val head = rows.firstOrNull()?.takeIf { it.size == 3 && (it[0] == HEADER || it[0] in EARLIER_HEADERS) } ?: return null
            if (!video.hasLength(head[1].toLongOrNull() ?: return null)) return null
            val blacks = ArrayList<BlackScreen>()
            val starts = HashMap<RecapSegment.Talk, Long>()
            val ends = HashMap<RecapSegment.Talk, Long>()
            val scenes = HashSet<RecapSegment.Talk>()
            val signed = HashMap<Long, Boolean>()
            var behindCardMs: Long? = null
            var isCardLookedFor = false
            for (row in rows.drop(1)) {
                val times = row.drop(1).map { it.toLongOrNull() ?: return null }
                when {
                    row[0] == BLACK && times.size == 2 -> blacks.add(BlackScreen(times[0], times[1]))
                    row[0] == START && times.size == 5 -> starts[talk(times)] = times[4]
                    row[0] == END && times.size == 5 -> ends[talk(times)] = times[4]
                    row[0] == SCENE && times.size == 4 -> scenes.add(talk(times))
                    row[0] == SIGN && times.size in 1..2 -> signed[times[0]] = times.getOrNull(1) == 1L
                    row[0] == CARD && times.size <= 1 -> {
                        behindCardMs = times.firstOrNull()
                        isCardLookedFor = true
                    }
                    else -> return null
                }
            }
            if (head[0] != HEADER) {
                starts.clear()
                signed.keys.forEach { signed[it] = false }
            }
            return SeenEdges(blacks, starts, scenes, ends, signed, behindCardMs, isCardLookedFor)
        }

        private fun talk(times: List<Long>) = RecapSegment.Talk(times[0], times[1], times[2], times[3])
    }
}
