package com.nuvio.tv.ui.screens.links

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.core.cloud.CloudLibraryFile
import com.nuvio.tv.core.cloud.CloudLibraryItem
import com.nuvio.tv.core.cloud.CloudLibraryPlaybackContext
import com.nuvio.tv.core.cloud.CloudLibraryPlaybackInfo
import com.nuvio.tv.core.cloud.CloudLibraryPlaybackSessionStore
import com.nuvio.tv.core.cloud.PremiumizeCloudLibraryProviderApi
import com.nuvio.tv.core.debrid.PremiumizeDownloads
import com.nuvio.tv.core.debrid.PremiumizeFile
import com.nuvio.tv.core.links.FoundLink
import com.nuvio.tv.core.links.Jackett
import com.nuvio.tv.core.links.LinkRanking
import com.nuvio.tv.core.links.SearchServer
import com.nuvio.tv.core.links.SearchServerException
import com.nuvio.tv.core.links.SearchServerFinder
import com.nuvio.tv.core.links.SearchServerStore
import com.nuvio.tv.core.links.SearchWords
import com.nuvio.tv.core.links.Torrent
import com.nuvio.tv.data.local.DebridSettingsDataStore
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class LinkSearchUiState(
    /** The words that were searched for last. */
    val words: String = "",
    val links: List<FoundLink> = emptyList(),
    /** The info hashes of those that play at once. */
    val ready: Set<String> = emptySet(),
    val isSearching: Boolean = false,
    val sites: Int = 0,
    val answered: Int = 0,
    val failed: Int = 0,
    /** Whether the home network is being searched for the server. */
    val isLookingForServer: Boolean = false,
    val serverAddress: String? = null,
    val problem: Problem? = null,
    val opening: Opening? = null,
) {
    enum class Problem { NO_SERVER, SERVER_SILENT, NEEDS_KEY, NOT_A_SERVER, NO_SITES }

    /** What happens with the link that was chosen. */
    sealed interface Opening {
        val link: FoundLink

        data class Asking(override val link: FoundLink) : Opening
        data class Downloading(override val link: FoundLink, val percent: Int, val isStuck: Boolean) : Opening
        data class Choosing(override val link: FoundLink, val item: CloudLibraryItem) : Opening
        data class Failed(override val link: FoundLink, val reason: Reason, val message: String = "") : Opening
    }

    enum class Reason { NOT_CONNECTED, NO_TORRENT, NO_VIDEO, REFUSED }
}

@HiltViewModel
class LinkSearchViewModel @Inject constructor(
    savedState: SavedStateHandle,
    private val jackett: Jackett,
    private val finder: SearchServerFinder,
    private val store: SearchServerStore,
    private val downloads: PremiumizeDownloads,
    private val premiumize: PremiumizeCloudLibraryProviderApi,
    private val debridSettings: DebridSettingsDataStore,
    private val sessions: CloudLibraryPlaybackSessionStore,
) : ViewModel() {
    private var server: SearchServer? = store.load()
    private val _state = MutableStateFlow(LinkSearchUiState(serverAddress = server?.shownAddress))
    val state: StateFlow<LinkSearchUiState> = _state

    private val _playbacks = Channel<CloudLibraryPlaybackInfo>(Channel.CONFLATED)
    val playbacks = _playbacks.receiveAsFlow()

    private var searchJob: Job? = null
    private var openJob: Job? = null

    init {
        search(savedState.get<String>("query").orEmpty())
        // The server is looked for as soon as the screen opens, not only when the words are typed.
        if (server == null && searchJob == null) findServer()
    }

    fun search(typed: String) {
        val words = SearchWords(typed)
        if (words.text.length < 2) return
        insteadOfSearch {
            _state.update { LinkSearchUiState(words = words.text, isSearching = true, serverAddress = it.serverAddress) }
            try {
                val known = server ?: lookForServer() ?: return@insteadOfSearch
                try {
                    collect(known, words)
                } catch (e: SearchServerException) {
                    // Its address or key can have changed since.
                    val moved = if (e.kind == SearchServerException.Kind.NO_SITES) null else foundAgain(known, e.kind)
                    if (moved == null) return@insteadOfSearch show(e.kind)
                    use(moved)
                    collect(moved, words)
                }
            } catch (e: SearchServerException) {
                show(e.kind)
            } finally {
                _state.update { it.copy(isSearching = false) }
            }
        }
    }

    /** Ends what is being searched for, and only then begins with [next], so that the end of the one does not look like the end of the other. */
    private fun insteadOfSearch(next: suspend () -> Unit) {
        val before = searchJob
        before?.cancel()
        searchJob = viewModelScope.launch {
            before?.join()
            next()
        }
    }

    private suspend fun collect(server: SearchServer, words: SearchWords) = withContext(Dispatchers.Default.limitedParallelism(1)) {
        val ranking = LinkRanking(words)
        val asked = HashSet<String>()
        val news = Channel<Unit>(Channel.CONFLATED)
        fun showLinks() = _state.update { it.copy(links = ranking.best(MOST_LINKS), ready = ranking.ready) }
        // Many sites answer at about the same time: the list changes once for all of them, and what they found is asked for together.
        val listing = launch {
            for (new in news) {
                showLinks()
                val unknown = ranking.infoHashes().filter { it !in asked }.take(MOST_CHECKS - asked.size)
                asked += unknown
                unknown.chunked(100).forEach { ranking.addReady(downloads.readyOnes(it).orEmpty()) }
                if (unknown.isNotEmpty()) showLinks()
                delay(500)
            }
        }
        jackett.search(server, words.text).collect { step ->
            if (ranking.add(step.links)) news.trySend(Unit)
            _state.update { it.copy(sites = step.sites, answered = step.answered, failed = step.failed, problem = null) }
        }
        news.close()
        listing.join()
    }

    /** Looks on the home network for the server, for the button that asks for it. */
    fun findServer() {
        val words = _state.value.words
        insteadOfSearch {
            _state.update { it.copy(problem = null) }
            if (lookForServer() != null && words.isNotEmpty()) search(words)
        }
    }

    fun setServer(address: String, key: String) {
        val url = SearchServer.addressOf(address) ?: return _state.update { it.copy(problem = LinkSearchUiState.Problem.NOT_A_SERVER) }
        val words = _state.value.words
        insteadOfSearch {
            val typedKey = key.trim()
            use(if (typedKey.isEmpty()) jackett.meet(url) ?: SearchServer(url, "") else SearchServer(url, typedKey))
            _state.update { it.copy(problem = null) }
            if (words.isNotEmpty()) search(words)
        }
    }

    private suspend fun lookForServer(): SearchServer? {
        _state.update { it.copy(isLookingForServer = true) }
        try {
            val found = finder.find()
            if (found == null) {
                _state.update { it.copy(problem = LinkSearchUiState.Problem.NO_SERVER) }
                return null
            }
            use(found)
            if (found.apiKey.isEmpty()) {
                _state.update { it.copy(problem = LinkSearchUiState.Problem.NEEDS_KEY) }
                return null
            }
            return found
        } finally {
            _state.update { it.copy(isLookingForServer = false) }
        }
    }

    /** The same server at the address, or with the key, that it has now. Null when there is none. */
    private suspend fun foundAgain(known: SearchServer, kind: SearchServerException.Kind): SearchServer? = when (kind) {
        SearchServerException.Kind.NO_ANSWER -> {
            _state.update { it.copy(isLookingForServer = true) }
            try {
                finder.find()?.takeIf { it.apiKey.isNotEmpty() && it.apiKey == known.apiKey && it != known }
            } finally {
                _state.update { it.copy(isLookingForServer = false) }
            }
        }
        else -> jackett.meet(known.address)?.takeIf { it.apiKey.isNotEmpty() && it.apiKey != known.apiKey }
    }

    private fun use(server: SearchServer) {
        this.server = server
        store.save(server)
        _state.update { it.copy(serverAddress = server.shownAddress) }
    }

    private fun show(kind: SearchServerException.Kind) = _state.update {
        it.copy(
            problem = when (kind) {
                SearchServerException.Kind.NO_ANSWER -> LinkSearchUiState.Problem.SERVER_SILENT
                SearchServerException.Kind.WRONG_KEY -> LinkSearchUiState.Problem.NEEDS_KEY
                SearchServerException.Kind.OTHER_ANSWER -> LinkSearchUiState.Problem.NOT_A_SERVER
                SearchServerException.Kind.NO_SITES -> LinkSearchUiState.Problem.NO_SITES
            },
        )
    }

    /** Plays the [link]. What Premiumize does not have yet it downloads first, and then it plays by itself. */
    fun open(link: FoundLink) {
        openJob?.cancel()
        openJob = viewModelScope.launch {
            show(LinkSearchUiState.Opening.Asking(link))
            if (!downloads.isConnected()) return@launch fail(link, LinkSearchUiState.Reason.NOT_CONNECTED)
            val torrent = jackett.torrentOf(link) ?: return@launch fail(link, LinkSearchUiState.Reason.NO_TORRENT)
            if (torrent.infoHash in _state.value.ready) videosOf(link, torrent)?.let { return@launch offer(link, it) }
            waitFor(link, torrent)
        }
    }

    private suspend fun waitFor(link: FoundLink, torrent: Torrent) {
        val download = downloads.download(PremiumizeFile(torrent.infoHash, name = null, trackers = torrent.trackers))
        var unknown = 0
        var looks = 0
        while (true) {
            val state = download.look()
            when (state.stage) {
                PremiumizeDownloads.Stage.READY ->
                    return videosOf(link, torrent)?.let { offer(link, it) } ?: fail(link, LinkSearchUiState.Reason.NO_VIDEO)
                PremiumizeDownloads.Stage.FAILED -> return fail(link, LinkSearchUiState.Reason.REFUSED, state.message)
                PremiumizeDownloads.Stage.UNKNOWN -> if (++unknown == 4) return fail(link, LinkSearchUiState.Reason.REFUSED, state.message)
                PremiumizeDownloads.Stage.DOWNLOADING -> {
                    unknown = 0
                    show(LinkSearchUiState.Opening.Downloading(link, state.percent, isStuck = state.percent == 0 && looks >= STUCK_AFTER_LOOKS))
                }
            }
            delay(if (++looks < 12) 5_000 else 10_000)
        }
    }

    private suspend fun videosOf(link: FoundLink, torrent: Torrent): CloudLibraryItem? =
        premiumize.torrentItem(debridSettings.settings.first().premiumizeApiKey.trim(), torrent.infoHash, link.title)

    private fun offer(link: FoundLink, item: CloudLibraryItem) {
        val biggest = item.files.maxBy { it.sizeBytes ?: 0 }
        // A film with a few short extras is that film; several videos of about the same size are episodes.
        val isOneVideo = item.files.all { it === biggest || (it.sizeBytes ?: 0) * 5 < (biggest.sizeBytes ?: 0) }
        if (isOneVideo) play(item.copy(files = listOf(biggest)), biggest) else show(LinkSearchUiState.Opening.Choosing(link, item))
    }

    fun play(item: CloudLibraryItem, file: CloudLibraryFile) {
        val context = CloudLibraryPlaybackContext.create(item, file) ?: return
        val info = CloudLibraryPlaybackInfo(
            item = item, file = file, url = file.playbackUrl.orEmpty(), filename = file.name, videoSizeBytes = file.sizeBytes,
            sessionToken = sessions.create(context), sequenceIndex = context.currentIndex,
        )
        _state.update { it.copy(opening = null) }
        _playbacks.trySend(info)
    }

    /** A download that has begun goes on at Premiumize. */
    fun closeOpening() {
        openJob?.cancel()
        _state.update { it.copy(opening = null) }
    }

    private fun show(opening: LinkSearchUiState.Opening) = _state.update { it.copy(opening = opening) }

    private fun fail(link: FoundLink, reason: LinkSearchUiState.Reason, message: String = "") =
        show(LinkSearchUiState.Opening.Failed(link, reason, message))

    private val SearchServer.shownAddress: String get() = address.toString().trimEnd('/')

    private companion object {
        const val MOST_LINKS = 200
        const val MOST_CHECKS = 1000

        /** After about a minute without a single percent. */
        const val STUCK_AFTER_LOOKS = 11
    }
}
