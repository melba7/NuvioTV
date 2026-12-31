package com.nuvio.tv.core.links

import java.text.Normalizer
import java.util.Locale

/** A link that a site of the search server has for some words. */
data class FoundLink(
    val title: String,
    val site: String,
    val sizeBytes: Long = 0,
    /** Null when the site does not say how many share it. */
    val seeds: Int? = null,
    val publishedAtMs: Long = 0,
    /** Null until the file of the torrent was read, as some sites only name that. */
    val torrent: Torrent? = null,
    /** Where the search server hands out the file of the torrent, or the way to a magnet. */
    val fileUrl: String? = null,
) {
    val key: String get() = torrent?.infoHash ?: fileUrl.orEmpty()
}

/** The words of a search, as titles of links are spelled: without accents, dots and capitals. */
class SearchWords(typed: String) {
    val text: String = typed.trim().replace(SPACES, " ")
    private val words = plain(text).split(' ').filter { it.isNotEmpty() }.distinct()

    /** How many of the words the [title] has, from 0 to 1. */
    fun shareIn(title: String): Float {
        if (words.isEmpty()) return 1f
        val plain = plain(title)
        return words.count { it in plain }.toFloat() / words.size
    }

    private companion object {
        val SPACES = Regex("\\s+")
        val ACCENTS = Regex("\\p{M}+")
        val APOSTROPHES = Regex("['’`]")
        val OTHERS = Regex("[^\\p{L}\\p{N}]+")

        fun plain(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFD)
            .replace(ACCENTS, "").replace(APOSTROPHES, "").lowercase(Locale.ROOT).replace(OTHERS, " ").trim()
    }
}

/**
 * The links of one search, the best first: those with every word, among them those that can be played at once, then the ones that most
 * people share. Some sites answer with whatever is new when they find nothing, so a title needs at least half of the words.
 */
class LinkRanking(private val words: SearchWords) {
    private class Entry(val link: FoundLink, val share: Float)

    private val entries = LinkedHashMap<String, Entry>()
    private val readyHashes = HashSet<String>()

    val ready: Set<String> get() = readyHashes.toSet()

    /** Whether there was a link that has to do with the words. The same torrent on several sites is one link. */
    fun add(links: List<FoundLink>): Boolean {
        var hasNew = false
        links.forEach { link ->
            val before = entries[link.key]
            if (before != null && (link.seeds ?: -1) <= (before.link.seeds ?: -1)) return@forEach
            val share = words.shareIn(link.title)
            if (share < 0.5f) return@forEach
            entries[link.key] = Entry(link, share)
            hasNew = true
        }
        return hasNew
    }

    fun addReady(infoHashes: Collection<String>) {
        readyHashes += infoHashes
    }

    fun infoHashes(): List<String> = entries.values.mapNotNull { it.link.torrent?.infoHash }.distinct()

    fun best(most: Int): List<FoundLink> = entries.values.sortedWith(
        compareByDescending<Entry> { it.share }
            .thenByDescending { it.link.torrent?.infoHash in readyHashes }
            .thenByDescending { it.link.seeds ?: 0 }
            .thenBy { it.link.title },
    ).take(most).map { it.link }
}
