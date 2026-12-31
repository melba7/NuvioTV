package com.nuvio.tv.core.recap

/**
 * What the first episode of a season opens with: mostly a trailer of all of it, for two or three minutes, or a preview of the
 * episode itself. Other than the previews before the breaks, this is there for the viewer to see. So nothing of it is skipped,
 * unless it says that it is a recap, and the start waits for nothing.
 */
internal object SeasonOpening {
    /**
     * It is over by then, and the previews that are skipped come later. In 67 first episodes of 28 shows it took 3:08 at the
     * most, and no preview before a break began earlier than 6:58. One of them has a recap instead, and says so.
     */
    const val OVER_MS = 300_000L

    /** A special is not the first episode of anything. */
    fun isIn(season: Int, episode: Int): Boolean = episode == 1 && season > 0

    /** From when on there can be previews to skip in an episode. */
    fun previewsFromMs(season: Int, episode: Int): Long = if (isIn(season, episode)) OVER_MS else 0L
}
