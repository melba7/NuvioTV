package com.nuvio.tv.core.recap

/**
 * What the viewer has told about an episode by going somewhere else with the remote. They know best which
 * parts they want to see, so it is kept with the episode, and what it says about the show is used for the
 * other episodes as well.
 */
internal data class ViewerWord(
    /** Where they went on watching, when that was not where the app has the end of the recap. */
    val wentOn: WentOn? = null,
    /** What they went back for. It is not skipped again in this episode. */
    val wanted: List<LongRange> = emptyList(),
    /** What they went past by hand. When the words are in doubt about a preview there, it is one. */
    val passed: List<LongRange> = emptyList(),
) {
    /**
     * This and what the [move] tells, or null when it is not about the parts of the episode. [found] is what
     * the words have, [hasRecap] is true when the app has skipped one at the beginning, and [stoppedAtMs] is
     * where the viewer had stopped the last time.
     */
    fun with(move: ViewerMoves.Move, found: List<RecapSegment>, hasRecap: Boolean, stoppedAtMs: Long = 0L): ViewerWord? {
        val part = move.skipped
        if (move.toMs < move.fromMs) {
            if (part == null || (move.toMs < part.startMs && !move.isInsisted)) return null
            val leftMs = part.endMs - move.toMs
            val isInsideRecap = part.kind == RecapSegmentKind.RECAP && move.toMs - part.startMs > BEGINNING_MS
            return when {
                isInsideRecap && leftMs >= SHORTEST_STEP_MS -> copy(wentOn = WentOn(move.toMs, wentBack = true))
                !isInsideRecap && leftMs >= ENOUGH_TO_SEE_MS -> copy(wanted = wanted + listOf(part.startMs..part.endMs))
                else -> null
            }
        }
        val movedMs = move.toMs - move.fromMs
        // What they have seen before, they go past for no other reason.
        if (movedMs < ENOUGH_TO_SEE_MS || move.toMs <= stoppedAtMs + USUAL_STEP_MS) return null
        if (move.fromMs < RECAP_IS_OVER_MS && move.toMs <= RECAP_IS_OVER_MS + LONGEST_OVERSHOOT_MS) {
            // Whoever has just told that its end is not right, and goes on from there soon, tells more about that.
            val isCorrection = wentOn != null && move.fromMs - wentOn.atMs in 0..SOON_MS
            val isAboutRecap = part?.kind == RecapSegmentKind.RECAP || !hasRecap || isCorrection
            return if (isAboutRecap) copy(wentOn = WentOn(move.toMs, wentBack = false)) else null
        }
        val past = move.fromMs..move.toMs
        return if (movedMs <= LONGEST_PREVIEW_MS && found.any { isDoubtful(it) && it.isPassedIn(past) }) copy(passed = passed + listOf(past)) else null
    }

    /** True when the viewer has been back for this part, so that it is not to be skipped again. */
    fun isWanted(part: PlannedPart): Boolean = wanted.any { part.startMs < it.last && it.first < part.endMs }

    /**
     * The parts that were [found] in the words. Previews that these are in doubt about count when the viewer
     * went past them, and [all] of them when they were right about others of this show.
     */
    fun confirm(found: List<RecapSegment>, all: Boolean): List<RecapSegment> {
        if (!all && passed.isEmpty()) return found
        return found.map { part -> if (isDoubtful(part) && (all || passed.any { part.isPassedIn(it) })) part.copy(isCertain = true) else part }
    }

    private fun isDoubtful(part: RecapSegment): Boolean = !part.isCertain && part.kind == RecapSegmentKind.PREVIEW

    /** It takes people a while to see that it is one, and the steps of the remote do not end where it does. */
    private fun RecapSegment.isPassedIn(past: LongRange): Boolean =
        startMs > past.first - LONGEST_REACTION_MS && endMs > past.first && startMs < past.last && endMs < past.last + SHORTEST_STEP_MS

    fun encode(): String = buildString {
        append(HEADER).append('\n')
        wentOn?.let { append(if (it.wentBack) BACK else AHEAD).append('\t').append(it.atMs).append('\n') }
        for (part in wanted) append(WANTED).append('\t').append(part.first).append('\t').append(part.last).append('\n')
        for (part in passed) append(PASSED).append('\t').append(part.first).append('\t').append(part.last).append('\n')
    }

    companion object {
        private const val HEADER = "recap-viewer-1"
        private const val AHEAD = "ahead"
        private const val BACK = "back"
        private const val WANTED = "wanted"
        private const val PASSED = "passed"

        /** No recap has been seen to go on for longer than this. */
        private const val RECAP_IS_OVER_MS = 200_000L
        private const val LONGEST_OVERSHOOT_MS = 80_000L
        private const val LONGEST_PREVIEW_MS = 120_000L

        /** Who goes to its first seconds wants to see all of it. */
        private const val BEGINNING_MS = 5_000L
        private const val SHORTEST_STEP_MS = 3_000L
        private const val USUAL_STEP_MS = 10_000L
        private const val ENOUGH_TO_SEE_MS = 8_000L
        private const val LONGEST_REACTION_MS = 20_000L
        private const val SOON_MS = 15_000L

        fun decode(encoded: String): ViewerWord? {
            val rows = encoded.split('\n').filter { it.isNotEmpty() }.map { it.split('\t') }
            if (rows.firstOrNull() != listOf(HEADER)) return null
            var word = ViewerWord()
            for (row in rows.drop(1)) {
                val times = row.drop(1).map { it.toLongOrNull() ?: return null }
                word = when {
                    row[0] == AHEAD && times.size == 1 -> word.copy(wentOn = WentOn(times[0], wentBack = false))
                    row[0] == BACK && times.size == 1 -> word.copy(wentOn = WentOn(times[0], wentBack = true))
                    row[0] == WANTED && times.size == 2 -> word.copy(wanted = word.wanted + listOf(times[0]..times[1]))
                    row[0] == PASSED && times.size == 2 -> word.copy(passed = word.passed + listOf(times[0]..times[1]))
                    else -> return null
                }
            }
            return word
        }
    }
}
