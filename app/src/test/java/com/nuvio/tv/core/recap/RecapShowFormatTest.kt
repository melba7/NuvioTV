package com.nuvio.tv.core.recap

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecapShowFormatTest {

    @Test
    fun `reality genres are recognised however the catalog spells them`() {
        assertTrue(RecapShowFormat.isRealityShow(listOf("Reality-TV", "Romance")))
        assertTrue(RecapShowFormat.isRealityShow(listOf("Documentary", "Reality-TV")))
        assertTrue(RecapShowFormat.isRealityShow(listOf("Reality")))
        assertTrue(RecapShowFormat.isRealityShow(listOf("reality tv")))
        assertTrue(RecapShowFormat.isRealityShow(listOf("T\u00E9l\u00E9r\u00E9alit\u00E9")))
        assertTrue(RecapShowFormat.isRealityShow(listOf("Telerrealidad")))
    }

    @Test
    fun `scripted genres are not reality shows`() {
        assertFalse(RecapShowFormat.isRealityShow(listOf("Drama", "Sci-Fi", "Western")))
        assertFalse(RecapShowFormat.isRealityShow(listOf("Comedy", "Romance")))
        assertFalse(RecapShowFormat.isRealityShow(listOf("Documentary")))
        assertFalse(RecapShowFormat.isRealityShow(emptyList()))
    }

    @Test
    fun `known genres decide even when the show was seen as a reality show before`() {
        assertTrue(RecapShowFormat.appliesTo(listOf("Reality-TV"), seenAsRealityShowBefore = false))
        assertFalse(RecapShowFormat.appliesTo(listOf("Drama"), seenAsRealityShowBefore = true))
    }

    @Test
    fun `without genres only a show seen as a reality show before is searched`() {
        assertTrue(RecapShowFormat.appliesTo(emptyList(), seenAsRealityShowBefore = true))
        assertFalse(RecapShowFormat.appliesTo(emptyList(), seenAsRealityShowBefore = false))
    }
}
