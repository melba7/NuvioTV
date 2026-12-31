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
    fun `those that are marked as not ready come last`() {
        val chosen = stream("A 1080p")
        assertEquals(
            listOf("C 720p", "B 1080p uncached", "D 1080p \u23F3"),
            others(chosen, chosen, stream("B 1080p uncached"), stream("C 720p"), stream("D 1080p \u23F3")),
        )
        val marked = stream("A 1080p uncached")
        assertEquals(listOf("B 1080p uncached"), others(marked, marked, stream("B 1080p uncached")))
    }

    @Test
    fun `an add-on that marks those that are ready says that the others are not`() {
        val chosen = stream("A 1080p")
        val (ready, not) = stream("[PM] \u26A1 B 480p") to stream("[PM] C 1080p")
        assertEquals(listOf("C of another one 720p", ready.name, not.name), others(chosen, chosen, not, ready, stream("C of another one 720p").copy(addonName = "Other")))
        assertEquals("without any such mark nothing is known", listOf(chosen, not), listOf(chosen, not).withoutMarkedAsNotReady())
    }

    @Test
    fun `of those that are not ready the one that most people share comes first`() {
        val chosen = stream("A 1080p \u23F3")
        assertEquals(
            listOf("C 1080p \u23F3 \uD83D\uDC64 16", "B 1080p \u23F3 \uD83D\uDC64 1", "D 720p \u23F3 \uD83D\uDC64 90", "E 1080p \u23F3 \uD83D\uDC64 0"),
            others(
                chosen, chosen, stream("E 1080p \u23F3 \uD83D\uDC64 0"), stream("B 1080p \u23F3 \uD83D\uDC64 1"), stream("C 1080p \u23F3 \uD83D\uDC64 16"),
                stream("D 720p \u23F3 \uD83D\uDC64 90"), stream("F 1080p"),
            ).filter { it != "F 1080p" },
        )
    }

    /** The player is not told of the title, which is where some add-ons say it. */
    @Test
    fun `the language of the chosen one is also read in the list`() {
        val chosen = stream("A 1080p").copy(title = "\uD83C\uDDEB\uD83C\uDDF7")
        val other = stream("B 1080p").copy(title = "\uD83C\uDDEB\uD83C\uDDF7")
        assertEquals(listOf("B 1080p"), others(chosen, chosen, other))
        assertEquals("not when it is not there", emptyList<String>(), others(chosen, other))
    }

    @Test
    fun `one that only has subtitles in another language comes after those without`() {
        val chosen = stream("A 1080p")
        assertEquals(
            listOf("D 720p", "B 1080p VOSTFR \uD83C\uDDEB\uD83C\uDDF7"),
            others(chosen, chosen, stream("B 1080p VOSTFR \uD83C\uDDEB\uD83C\uDDF7"), stream("C 1080p TRUEFRENCH \uD83C\uDDEB\uD83C\uDDF7"), stream("D 720p")),
        )
    }

    @Test
    fun `the same torrent is known by its link`() {
        val hash = "7db44b3713094e622246b715de410bb9b6d91230"
        val chosen = stream("A 1080p", link = "https://addon.example/premiumize/key/$hash/a.mkv")
        val again = stream("B 1080p", link = "https://addon.example/premiumize/key/$hash/b.mkv")
        val other = stream("C 1080p", link = "https://addon.example/premiumize/key/${hash.reversed()}/a.mkv")
        val known = OtherCopies.Chosen(chosen.url!!, hash, chosen.name, null, null)
        assertEquals(listOf("C 1080p"), OtherCopies.of(known, listOf(chosen, again, other)).map { it.name })
    }

    @Test
    fun `the diary tells why the others are none`() {
        val chosen = stream("A 1080p")
        val streams = listOf(chosen, stream("B 1080p FRENCH"), stream("C 1080p", link = null, page = "https://page.example"), stream("D 1080p GERMAN"))
        assertEquals("1 the same, 2 in another language or from a cinema, 1 without a link", OtherCopies.whyNot(chosen(chosen), streams))
        assertEquals("all", OtherCopies.whyNot(chosen(chosen), listOf(stream("E 1080p"))))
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
    fun `those that nobody shares come after the others`() {
        val chosen = stream("A 1080p")
        val none = arrayOf("B 1080p \uD83D\uDC64 0 \uD83D\uDCBE 4 GB", "C 1080p Seeders: 0", "D 1080p 0 seeds").map { stream(it) }.toTypedArray()
        val some = arrayOf("E 720p \uD83D\uDC64 10", "F 720p \uD83D\uDC65 3", "G 720p 20 seeders", "H 720p").map { stream(it) }.toTypedArray()
        assertEquals((some + none).map { it.name }, others(chosen, chosen, *none, *some))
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
