package com.nuvio.tv.core.topten

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KidsShowsTest {
    @Test
    fun `children's ratings and genres are recognised`() {
        assertTrue(KidsShows.isKidsShow(listOf("Animation"), "TV-Y"))
        assertTrue(KidsShows.isKidsShow(emptyList(), "tv-y7"))
        assertTrue(KidsShows.isKidsShow(listOf("Animation", "Kids"), null))
        assertTrue(KidsShows.isKidsShow(listOf("Animation", "Comedy", "Family"), "TV-G"))
    }

    @Test
    fun `cartoons for adults and family shows stay`() {
        assertFalse(KidsShows.isKidsShow(listOf("Animation", "Comedy"), "TV-MA"))
        assertFalse(KidsShows.isKidsShow(listOf("Animation", "Comedy"), null))
        assertFalse(KidsShows.isKidsShow(listOf("Adventure", "Family", "Fantasy"), "TV-PG"))
        assertFalse(KidsShows.isKidsShow(listOf("Family", "Reality"), "TV-G"))
        assertFalse(KidsShows.isKidsShow(emptyList(), null))
    }

    @Test
    fun `the usual ones are known by name`() {
        listOf("Bluey", "Ms. Rachel", "SpongeBob SquarePants", "Mickey's Christmas Tales")
            .forEach { assertTrue(it, KidsShows.isKnown(it)) }
        listOf("South Park", "Family Guy", "Mickey 17").forEach { assertFalse(it, KidsShows.isKnown(it)) }
    }
}
