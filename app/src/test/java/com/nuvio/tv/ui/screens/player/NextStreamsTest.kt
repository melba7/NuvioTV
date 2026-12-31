package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamBehaviorHints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NextStreamsTest {
    private fun stream(name: String, group: String? = null, fileName: String? = null) = Stream(
        name = name, title = null, description = null, url = "https://addon.example/$name", ytId = null, infoHash = null, fileIdx = null, externalUrl = null,
        behaviorHints = StreamBehaviorHints(notWebReady = null, bingeGroup = group, countryWhitelist = null, proxyHeaders = null, filename = fileName),
        addonName = "Addon", addonLogo = null,
    )

    private val first = stream("\u26A1 A 1080p", "1080p", "Show.S01E02.1080p-ONE.mkv")
    private val plain = stream("B 1080p", "1080p", "Show.S01E02.1080p-TWO.mkv")

    private fun among(vararg streams: Stream, group: String? = "1080p", fileName: String? = "Show.S01E02.1080p-TWO.mkv") =
        NextStreams.among(streams.toList(), group, fileName)

    @Test
    fun `what plays next is asked for although only others are marked as ready`() {
        assertEquals(plain.name, among(first, plain).same?.name)
        assertEquals("of another group", plain.name, among(first, plain, group = "720p").same?.name)
        assertEquals("the first of the group, as the player has it", plain.name, among(plain, first, fileName = "Show.S01E02.1080p-SIX.mkv").same?.name)
    }

    @Test
    fun `the words are only read in others that are ready`() {
        val next = among(plain, first, stream("C 1080p uncached"), group = null, fileName = null)
        assertNull(next.same)
        assertEquals(listOf(first.name), next.others.map { it.name })
        assertEquals("without any mark nothing is known", listOf(plain.name), among(plain, stream("C 1080p \u23F3")).others.map { it.name })
    }

    @Test
    fun `one that is marked as not ready is only taken when all of them are`() {
        val marked = plain.copy(name = "B 1080p uncached")
        assertEquals(first.name, among(marked, first).same?.name)
        assertEquals(marked.name, among(marked).same?.name)
        assertEquals(emptyList<String>(), among(marked).others.map { it.name })
    }
}
