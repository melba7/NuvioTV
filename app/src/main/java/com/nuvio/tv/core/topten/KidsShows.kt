package com.nuvio.tv.core.topten

import java.util.Locale

/** Tells children's shows apart; the combined Top 10 leaves them out. */
internal object KidsShows {
    private val KIDS_RATINGS = setOf("TV-Y", "TV-Y7", "TV-Y7-FV")
    private val OLDER_RATINGS = setOf("TV-PG", "TV-14", "TV-MA")
    private val KIDS_GENRES = setOf("kids", "children")

    /** The ones that chart most, known without looking anything up. */
    private val KNOWN = listOf(
        "bluey", "cocomelon", "gabbys dollhouse", "mickey mouse", "mickeys", "ms rachel",
        "paw patrol", "peppa pig", "spongebob squarepants"
    )

    fun isKnown(name: String): Boolean {
        val title = titleKey(name)
        return KNOWN.any { title == it || title.startsWith("$it ") }
    }

    /**
     * The US age rating decides where it is clear. A family show for all ages, such as a fantasy
     * series rated TV-PG, is not a children's show, and neither is a cartoon for adults.
     */
    fun isKidsShow(genres: List<String>, ageRating: String?): Boolean {
        val rating = ageRating?.trim()?.uppercase(Locale.ROOT)
        if (rating in KIDS_RATINGS) return true
        if (rating in OLDER_RATINGS) return false
        val names = genres.map { it.trim().lowercase(Locale.ROOT) }
        return names.any { it in KIDS_GENRES } || ("animation" in names && "family" in names)
    }
}
