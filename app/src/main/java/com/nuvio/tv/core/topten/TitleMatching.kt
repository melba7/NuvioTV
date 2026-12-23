package com.nuvio.tv.core.topten

import java.text.Normalizer
import java.util.Locale

private val MARKS = Regex("\\p{M}+")
private val APOSTROPHES = Regex("['’‘`]")
private val NOT_LETTERS_OR_DIGITS = Regex("[^\\p{L}\\p{N}]+")

/** A title without case, accents and punctuation, to compare titles of different sources. */
internal fun titleKey(title: String): String =
    Normalizer.normalize(title, Normalizer.Form.NFD)
        .replace(MARKS, "")
        .lowercase(Locale.ROOT)
        .replace(APOSTROPHES, "")
        .replace("&", " and ")
        .replace(NOT_LETTERS_OR_DIGITS, " ")
        .trim()

/**
 * The value for [title], also when one source writes a longer title: "The Grinch" is "Dr. Seuss'
 * The Grinch" elsewhere. A shared part of fewer than [minPartialWords] words would match too much.
 */
internal fun <T : Any> findTitle(values: Map<String, T>, title: String, minPartialWords: Int = 2): T? {
    if (title.isEmpty()) return null
    values[title]?.let { return it }
    return values.entries.firstOrNull { (other, _) ->
        val shorter = if (title.length < other.length) title else other
        val longer = if (title.length < other.length) other else title
        shorter.count { it == ' ' } >= minPartialWords - 1 &&
            (longer.startsWith("$shorter ") || longer.endsWith(" $shorter"))
    }?.value
}
