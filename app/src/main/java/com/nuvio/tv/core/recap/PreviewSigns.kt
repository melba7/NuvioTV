package com.nuvio.tv.core.recap

/** The signs that the previews of a show can begin with: those the app comes with, and those it has learned. */
internal class PreviewSigns(learned: List<PreviewSign> = emptyList(), private val note: (String) -> Unit = {}) {
    /** Those that were learned from previews of this show, the latest first. */
    var learned: List<PreviewSign> = learned
        private set

    private val learner = SignLearner()

    private val all: Sequence<PreviewSign> get() = learned.asSequence() + PreviewSign.KNOWN

    /**
     * Which of the pictures [near] is the first of a shot that a sign comes up with, or null when none
     * is. [cuts] are the first pictures of all shots.
     */
    fun firstWithOne(near: List<PictureLook>, cuts: List<Int>): Int? = all.firstNotNullOfOrNull { it.firstWith(near, cuts) }

    /**
     * When the preview can have begun that picture number [i] of the [looks] is from, or null when there is no sign
     * in it.
     */
    fun startSeenIn(looks: List<PictureLook>, i: Int): LongRange? = all.firstNotNullOfOrNull { it.startSeenIn(looks, i) }

    /**
     * Told of a preview that starts at [startMs] and has none of the known signs. [looks] are of all the
     * pictures around that, and of some before them.
     */
    fun learnFrom(looks: List<PictureLook>, startMs: Long) {
        val sign = learner.learnFrom(looks, startMs) ?: return
        note("learned the sign of these previews: ${sign.encode()}")
        learned = (listOf(sign) + learned).take(MAX_LEARNED)
    }

    private companion object {
        /** Every season can have another one. */
        const val MAX_LEARNED = 4
    }
}
