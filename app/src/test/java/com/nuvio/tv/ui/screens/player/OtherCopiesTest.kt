package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamBehaviorHints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OtherCopiesTest {
    private fun stream(name: String, link: String? = "https://addon.example/$name", infoHash: String? = null, page: String? = null, fileName: String? = null) = Stream(
        name = name, title = null, description = null, url = link, ytId = null, infoHash = infoHash, fileIdx = null, externalUrl = page,
        behaviorHints = fileName?.let { StreamBehaviorHints(notWebReady = null, bingeGroup = null, countryWhitelist = null, proxyHeaders = null, filename = it) },
        addonName = "Addon", addonLogo = null,
    )

    private fun chosen(stream: Stream) =
        OtherCopies.Chosen(stream.url!!, stream.infoHash, stream.name, stream.description, stream.behaviorHints?.filename)

    private fun others(chosen: Stream, vararg streams: Stream) = OtherCopies.of(chosen(chosen), streams.toList()).map { it.name }

    @Test
    fun `the same resolution comes first, then the next lower ones, and higher ones last`() {
        val chosen = stream("B 1080p")
        val all = arrayOf(stream("A 2160p"), chosen, stream("C 720p"), stream("D"), stream("E 1080p WEB"), stream("F 480p"))
        assertEquals(listOf("E 1080p WEB", "C 720p", "F 480p", "D", "A 2160p"), others(chosen, *all))
    }

    @Test
    fun `of two that are alike the nearer one in the list comes first`() {
        val chosen = stream("D 1080p")
        assertEquals(
            listOf("C 1080p", "E 1080p", "B 1080p", "A 1080p"),
            others(chosen, stream("A 1080p"), stream("B 1080p"), stream("C 1080p"), chosen, stream("E 1080p")),
        )
    }

    @Test
    fun `a number says more of the resolution than a word`() {
        val chosen = stream("A 1080p HD")
        assertEquals(listOf("C FHD", "B UHD 720p"), others(chosen, chosen, stream("B UHD 720p"), stream("C FHD")))
    }

    @Test
    fun `the chosen one is not taken for another copy`() {
        val chosen = stream("A 1080p", infoHash = "ABC")
        val again = stream("B 1080p", infoHash = "abc")
        assertTrue(others(chosen, chosen, again, chosen.copy(name = "Same link")).isEmpty())
    }

    @Test
    fun `what the player cannot ask is left out`() {
        val chosen = stream("A 1080p")
        val page = stream("B 1080p", link = null, page = "https://page.example")
        val torrent = stream("C 1080p", link = null, infoHash = "abc")
        assertTrue(others(chosen, chosen, page, torrent).isEmpty())
    }

    @Test
    fun `those that are marked as not ready are left out, unless all are`() {
        val chosen = stream("A 1080p")
        assertEquals(listOf("C 720p"), others(chosen, chosen, stream("B 1080p uncached"), stream("C 720p"), stream("D 1080p \u23F3")))
        val marked = stream("A 1080p uncached")
        assertEquals(listOf("B 1080p uncached"), others(marked, marked, stream("B 1080p uncached")))
    }

    @Test
    fun `another language is left out`() {
        val chosen = stream("A 1080p")
        val french = stream("B 1080p FRENCH")
        val german = stream("C 1080p \uD83C\uDDE9\uD83C\uDDEA")
        val both = stream("D 1080p \uD83C\uDDEC\uD83C\uDDE7 \uD83C\uDDE9\uD83C\uDDEA")
        val several = stream("E 1080p MULTI FRENCH")
        assertEquals(listOf("D 1080p \uD83C\uDDEC\uD83C\uDDE7 \uD83C\uDDE9\uD83C\uDDEA", "E 1080p MULTI FRENCH"), others(chosen, chosen, french, german, both, several))
        val chosenFrench = stream("Z 1080p FRENCH")
        assertEquals(listOf("B 1080p FRENCH"), others(chosenFrench, chosenFrench, french))
    }

    @Test
    fun `a recording from the cinema is only taken for another one`() {
        val chosen = stream("A 1080p", fileName = "Film.2026.1080p.WEB.mkv")
        val cinema = stream("B 1080p", fileName = "Film.2026.1080p.HDCAM.mkv")
        assertTrue(others(chosen, chosen, cinema).isEmpty())
        val chosenCinema = stream("C 1080p", fileName = "Film.2026.1080p.CAM.mkv")
        assertEquals(listOf("B 1080p"), others(chosenCinema, chosenCinema, cinema))
    }

    @Test
    fun `no more than six are asked`() {
        val chosen = stream("A 1080p")
        assertEquals(6, others(chosen, chosen, *Array(20) { stream("B$it 1080p") }).size)
    }

    @Test
    fun `the note stays away from the controls and from the list of sources`() {
        val waiting = PlayerUiState(notReady = NotReady.WAITING, showControls = false, showLoadingOverlay = false)
        assertTrue(waiting.isNotReadyNoteShown)
        assertFalse(waiting.copy(showControls = true).isNotReadyNoteShown)
        assertTrue(waiting.copy(showControls = true, showLoadingOverlay = true).isNotReadyNoteShown)
        assertFalse(waiting.copy(showSourcesPanel = true, showLoadingOverlay = true).isNotReadyNoteShown)
        assertFalse(waiting.copy(notReady = null).isNotReadyNoteShown)
    }
}
