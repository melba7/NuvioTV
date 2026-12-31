package com.nuvio.tv.core.recap

/**
 * A reunion, which many shows end a season with. It can open with a trailer of itself, for two or three minutes. That is there for
 * the viewer to see, like the one of a season, see [SeasonOpening]. By its words it can be taken for a recap: some of what is said in
 * it was said in the episode before as well. So a reunion only has a recap when it says so.
 *
 * Of 16 reunions at hand 6 have one, and all of those say so. The others open with such a trailer.
 */
internal object Reunion {
    private val NAMES = Regex("""(?<!\p{L})(tell[^\p{L}\p{N}]*all|reunion)s?(?!\p{L})""", RegexOption.IGNORE_CASE)
    private val SAID = listOf("tell", "all")

    /** Whether the [title] of an episode tells that it is one. */
    fun isNamedIn(title: String?): Boolean = title != null && NAMES.containsMatchIn(title)

    /** Whether a line with these [words] does. All of those 16 have one among their first 6 lines. Scenes and recaps speak of other reunions. */
    fun isToldIn(words: List<String>): Boolean = words.windowed(SAID.size).any { it == SAID }
}
