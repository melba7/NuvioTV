package com.nuvio.tv.ui.screens.links

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.MainDispatcherRule
import com.nuvio.tv.core.cloud.CloudLibraryFile
import com.nuvio.tv.core.cloud.CloudLibraryItem
import com.nuvio.tv.core.cloud.CloudLibraryItemType
import com.nuvio.tv.core.cloud.CloudLibraryPlaybackInfo
import com.nuvio.tv.core.cloud.PremiumizeCloudLibraryProviderApi
import com.nuvio.tv.core.debrid.PremiumizeDownloads
import com.nuvio.tv.core.links.FoundLink
import com.nuvio.tv.core.links.Jackett
import com.nuvio.tv.core.links.LinkSearchStep
import com.nuvio.tv.core.links.SearchServer
import com.nuvio.tv.core.links.SearchServerException
import com.nuvio.tv.core.links.SearchServerFinder
import com.nuvio.tv.core.links.SearchServerStore
import com.nuvio.tv.core.links.Torrent
import com.nuvio.tv.data.local.DebridSettingsDataStore
import com.nuvio.tv.domain.model.DebridSettings
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LinkSearchViewModelTest {
    @get:Rule val main = MainDispatcherRule(UnconfinedTestDispatcher())

    private val torrent = Torrent.ofHash("a".repeat(40))!!
    private val link = FoundLink("Some film 1080p", "a site", seeds = 5, torrent = torrent)
    private val old = SearchServer(SearchServer.addressOf("10.0.0.5")!!, "key")
    private val moved = SearchServer(SearchServer.addressOf("10.0.0.9")!!, "key")

    private val jackett = mockk<Jackett> { coEvery { torrentOf(link) } returns torrent }
    private val finder = mockk<SearchServerFinder> { coEvery { find() } returns null }
    private val store = mockk<SearchServerStore>(relaxUnitFun = true) { every { load() } returns old }
    private val downloads = mockk<PremiumizeDownloads> {
        coEvery { readyOnes(any()) } answers { firstArg<List<String>>().toSet() }
        coEvery { isConnected() } returns true
    }
    private val premiumize = mockk<PremiumizeCloudLibraryProviderApi>()
    private val settings = mockk<DebridSettingsDataStore> { every { settings } returns flowOf(DebridSettings(premiumizeApiKey = "own")) }

    private val models = mutableListOf<LinkSearchViewModel>()

    /** What a model still does would otherwise go on without a main thread, and fail in the test after this one. */
    @After
    fun end() = runBlocking { models.forEach { it.viewModelScope.coroutineContext.job.cancelAndJoin() } }

    private fun model(words: String = "some film") =
        LinkSearchViewModel(
            SavedStateHandle(mapOf("query" to words)), jackett, finder, store, downloads, premiumize, settings,
            mockk { every { create(any()) } returns "token" },
        ).also(models::add)

    private fun LinkSearchViewModel.waitFor(what: (LinkSearchUiState) -> Boolean): LinkSearchUiState =
        runBlocking { withTimeout(10_000) { state.first(what) } }

    private fun answering(vararg links: FoundLink) = flowOf(LinkSearchStep(emptyList(), 1, 0, 0), LinkSearchStep(links.toList(), 1, 1, 0))
    private fun silent() = flow<LinkSearchStep> { throw SearchServerException(SearchServerException.Kind.NO_ANSWER) }

    @Test
    fun `a server that has got another address is found again by its key`() {
        every { jackett.search(old, any()) } returns silent()
        every { jackett.search(moved, any()) } returns answering(link)
        coEvery { finder.find() } returns moved
        val state = model().waitFor { !it.isSearching && it.links.isNotEmpty() }
        assertEquals(setOf(torrent.infoHash), state.ready)
        assertNull(state.problem)
        verify { store.save(moved) }
    }

    @Test
    fun `the server of somebody else does not take its place`() {
        every { jackett.search(old, any()) } returns silent()
        coEvery { finder.find() } returns SearchServer(moved.address, "another key")
        val state = model().waitFor { !it.isSearching && it.problem != null }
        assertEquals(LinkSearchUiState.Problem.SERVER_SILENT, state.problem)
        verify(exactly = 0) { store.save(any()) }
    }

    @Test
    fun `the same words again while they are still being searched for begin anew`() {
        val begun = MutableStateFlow(0)
        fun endless() = flow { begun.value++; emit(LinkSearchStep(emptyList(), 2, 1, 0)); awaitCancellation() }
        every { jackett.search(old, any()) } returnsMany listOf(endless(), endless(), answering(link))
        val model = model()
        model.waitFor { it.answered == 1 }
        model.search("some film")
        runBlocking { withTimeout(10_000) { begun.first { it == 2 } }; delay(100) }
        assertTrue("it says that it is still at it", model.state.value.isSearching)
        model.search("some film")
        assertEquals(listOf(link), model.waitFor { !it.isSearching && it.links.isNotEmpty() }.links)
    }

    @Test
    fun `without words the server is looked for already`() {
        every { store.load() } returns null
        coEvery { finder.find() } returns moved
        val state = model(words = "").waitFor { it.serverAddress != null && !it.isLookingForServer }
        assertNull(state.problem)
        verify(exactly = 0) { jackett.search(any(), any()) }
    }

    @Test
    fun `a film plays without a question, episodes are offered`() {
        every { jackett.search(old, any()) } returns answering(link)
        val model = model()
        model.waitFor { !it.isSearching && it.ready.isNotEmpty() }
        coEvery { premiumize.torrentItem("own", torrent.infoHash, link.title) } returns item(5_000L to "film.mkv", 100L to "extra.mkv")
        model.open(link)
        assertEquals("film.mkv", played(model).filename)
        assertNull(model.state.value.opening)

        val episodes = item(1_000L to "one.mkv", 1_100L to "two.mkv")
        coEvery { premiumize.torrentItem("own", torrent.infoHash, link.title) } returns episodes
        model.open(link)
        assertEquals(LinkSearchUiState.Opening.Choosing(link, episodes), model.waitFor { it.opening is LinkSearchUiState.Opening.Choosing }.opening)
        model.play(episodes, episodes.files[1])
        assertEquals("two.mkv", played(model).filename)
        coVerify(exactly = 0) { downloads.download(any()) }
    }

    @Test
    fun `it says when Premiumize is not connected`() {
        every { jackett.search(old, any()) } returns answering(link)
        coEvery { downloads.isConnected() } returns false
        val model = model()
        model.open(link)
        assertEquals(LinkSearchUiState.Opening.Failed(link, LinkSearchUiState.Reason.NOT_CONNECTED), model.waitFor { it.opening is LinkSearchUiState.Opening.Failed }.opening)
    }

    private fun played(model: LinkSearchViewModel): CloudLibraryPlaybackInfo = runBlocking { withTimeout(10_000) { model.playbacks.first() } }

    private fun item(vararg files: Pair<Long, String>) = CloudLibraryItem(
        providerId = "premiumize", providerName = "Premiumize", id = torrent.infoHash, type = CloudLibraryItemType.Torrent, name = link.title,
        files = files.map { (size, name) -> CloudLibraryFile(id = name, name = name, sizeBytes = size, playbackUrl = "https://cdn.invalid/$name") },
    )
}
