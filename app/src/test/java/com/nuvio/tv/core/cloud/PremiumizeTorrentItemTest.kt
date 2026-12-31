package com.nuvio.tv.core.cloud

import com.nuvio.tv.data.remote.dto.PremiumizeDirectDownloadFileDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PremiumizeTorrentItemTest {
    private fun file(path: String, size: Long = 1_000_000_000, link: String? = "https://cdn.invalid/$path") = PremiumizeDirectDownloadFileDto(path, size, link)

    private fun names(vararg files: PremiumizeDirectDownloadFileDto) = premiumizeTorrentItem(files.toList(), "abc", "A show").files.map { it.name }

    @Test
    fun `the videos are in the order of their numbers, without the other files`() {
        assertEquals(
            listOf("Show E2.mkv", "Show E9.mkv", "show E10.mkv"),
            names(file("Show/show E10.mkv"), file("Show/Show E9.mkv"), file("Show/read me.txt"), file("Show/Show E2.mkv"), file("Show/E1.mkv", link = null)),
        )
    }

    @Test
    fun `a sample only counts when there is nothing else`() {
        assertEquals(listOf("Film.mkv"), names(file("Film/Film.mkv"), file("Film/Sample/film-sample.mkv", 30_000_000)))
        assertEquals(listOf("film-sample.mkv"), names(file("Film/film-sample.mkv", 30_000_000)))
        assertEquals(listOf("The Sample.mkv"), names(file("The Sample.mkv")))
    }

    @Test
    fun `the player can go on to the next video of the same link`() {
        val item = premiumizeTorrentItem(listOf(file("S/E1.mkv"), file("S/E2.mkv")), "abc", "A show")
        assertTrue(item.isFoundByWords)
        assertFalse(item.copy(type = CloudLibraryItemType.File).isFoundByWords)
        assertEquals("S/E2.mkv", CloudLibraryPlaybackContext.create(item, item.files.first())?.nextFile?.id)
        assertEquals("premiumize:Torrent:abc", item.stableKey)
    }
}
