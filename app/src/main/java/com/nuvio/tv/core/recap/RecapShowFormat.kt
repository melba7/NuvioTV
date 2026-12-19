package com.nuvio.tv.core.recap

/**
 * Says which shows the skipping is meant for. Reality shows open with a recap and replay scenes
 * around every break. Scripted shows repeat lines on purpose (flashbacks, time loops, a story told
 * twice), and skipping those would cut real scenes, so they are left alone.
 */
object RecapShowFormat {
    /** How catalogs spell the reality genre: "Reality-TV", "Reality", "Téléréalité", "Telerrealidad". */
    private val REALITY_MARKS = listOf("realit", "r\u00E9alit", "telerrealidad")

    /** True when the show's genres, as its catalog lists them, mark it as a reality show. */
    fun isRealityShow(genres: List<String>): Boolean =
        genres.any { genre -> REALITY_MARKS.any { genre.contains(it, ignoreCase = true) } }

    /**
     * Whether to look for recaps and previews in a show. Its genres decide when they are known.
     * While they are not (the catalog has not answered yet, or gave none), a show that was seen
     * as a reality show before is still treated as one.
     */
    fun appliesTo(genres: List<String>, seenAsRealityShowBefore: Boolean): Boolean =
        if (genres.isEmpty()) seenAsRealityShowBefore else isRealityShow(genres)
}
