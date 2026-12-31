package com.nuvio.tv.core.links

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkRankingTest {
    private fun link(title: String, seeds: Int?, hash: Char, site: String = "a") =
        FoundLink(title, site, seeds = seeds, torrent = Torrent(hash.toString().repeat(40)))

    private fun ranked(words: String, links: List<FoundLink>, ready: String = "") = LinkRanking(SearchWords(words)).run {
        add(links)
        addReady(ready.map { it.toString().repeat(40) })
        best(100).map { it.title }
    }

    @Test
    fun `accents, dots, capitals and apostrophes make no difference`() {
        val words = SearchWords("  the  baker's   café ")
        assertEquals("the baker's café", words.text)
        assertEquals(1f, words.shareIn("The.Bakers.Cafe.2026.1080p"))
        assertEquals(0f, words.shareIn("Something else"))
        assertEquals(1f, SearchWords("ночь").shareIn("Ночь 2026"))
    }

    @Test
    fun `those with every word come first, then the ready ones, then the most shared`() {
        val links = listOf(
            link("Harbor Night part", 900, '1'), link("Harbor Night Special few", 2, '2'), link("Harbor Night Special many", 50, '3'),
            link("Harbor Night Special ready", 1, '4'),
        )
        assertEquals(
            listOf("Harbor Night Special ready", "Harbor Night Special many", "Harbor Night Special few", "Harbor Night part"),
            ranked("harbor night special", links, ready = "41"),
        )
    }

    @Test
    fun `what a site shows because it found nothing is left out`() {
        assertEquals(emptyList<String>(), ranked("harbor night special", listOf(link("New today", 5000, '1'), link("Night shift", 1, '2'))))
        assertFalse(LinkRanking(SearchWords("harbor")).add(listOf(link("New today", 5, '1'))))
    }

    @Test
    fun `the same torrent on two sites is one link, with the higher number of seeds`() {
        val ranking = LinkRanking(SearchWords("harbor"))
        assertTrue(ranking.add(listOf(link("Harbor", null, '1', "a"))))
        assertTrue(ranking.add(listOf(link("Harbor", 7, '1', "b"))))
        assertFalse(ranking.add(listOf(link("Harbor", 3, '1', "c"))))
        assertEquals(listOf("b"), ranking.best(10).map { it.site })
    }
}
