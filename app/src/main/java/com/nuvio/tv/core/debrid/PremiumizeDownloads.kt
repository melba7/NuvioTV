package com.nuvio.tv.core.debrid

import com.nuvio.tv.core.torrent.DefaultTorrentTrackers
import com.nuvio.tv.core.torrent.buildMagnetUri
import com.nuvio.tv.data.local.DebridSettingsDataStore
import com.nuvio.tv.data.remote.api.PremiumizeApi
import com.nuvio.tv.data.remote.dto.PremiumizeTransferDto
import com.nuvio.tv.domain.model.StreamClientResolve
import java.net.URLDecoder
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import retrofit2.Response

/** A file of a torrent at Premiumize, as add-ons name it in their links: .../premiumize/.../(info hash)/(name of the file). */
data class PremiumizeFile(val infoHash: String, val name: String?, val trackers: List<String> = emptyList()) {
    internal val source: String get() = buildMagnetUri(infoHash, trackers)

    /** With places to ask who shares it, as a torrent that only has its hash can take long to begin. */
    internal val sourceToDownload: String get() = buildMagnetUri(infoHash, trackers + DefaultTorrentTrackers)

    companion object {
        private val HASH = Regex("[0-9a-fA-F]{40}")

        /** Null when the [link] is another one, or does not say which file it leads to. */
        fun behind(link: String): PremiumizeFile? {
            val parts = link.substringBefore('?').substringBefore('#').substringAfter("://", "").split('/').drop(1)
            if (parts.none { it.equals(DebridProviders.PREMIUMIZE_ID, ignoreCase = true) }) return null
            val at = parts.indexOfLast(HASH::matches)
            if (at < 0) return null
            return PremiumizeFile(parts[at].lowercase(), parts.last().takeIf { at < parts.lastIndex && it.isNotBlank() }?.let(::decoded))
        }

        private fun decoded(part: String): String = try {
            URLDecoder.decode(part.replace("+", "%2B"), "UTF-8")
        } catch (_: IllegalArgumentException) {
            part
        }
    }
}

/**
 * Tells what Premiumize does to get a video that it does not have yet, and has it do so. An add-on's link only leads to a clip
 * that asks to wait, whether anything is on its way or not.
 */
@Singleton
class PremiumizeDownloads @Inject constructor(
    private val settings: DebridSettingsDataStore,
    private val api: PremiumizeApi,
    private val localDebridService: LocalDebridService,
    private val fileSelector: PremiumizeDirectDownloadFileSelector,
) {
    enum class Stage { READY, DOWNLOADING, FAILED, UNKNOWN }

    /** The [message] is Premiumize's own. */
    data class State(val stage: Stage, val percent: Int = 0, val message: String = "")

    suspend fun isConnected(): Boolean = account() != null

    /** Those of these torrents that it can play at once, null when it does not say. */
    suspend fun readyOnes(infoHashes: List<String>): Set<String>? =
        account()?.let { localDebridService.checkCached(it, infoHashes) }?.keys

    /** A link of its own to a [file] that it has. */
    suspend fun linkTo(file: PremiumizeFile, season: Int?, episode: Int?): String? {
        val content = ask { api.directDownload(it, file.source) }.body?.content.orEmpty()
        val wanted = StreamClientResolve(
            type = null, infoHash = file.infoHash, fileIdx = null, magnetUri = null, sources = null, torrentName = null, filename = file.name,
            mediaType = null, mediaId = null, mediaOnlyId = null, title = null, season = season, episode = episode, service = null,
            serviceIndex = null, serviceExtension = null, isCached = null,
        )
        val selected = fileSelector.selectFile(content, wanted, season, episode)
            ?: if (episode == null) fileSelector.selectFile(content, wanted.copy(filename = null), null, null) else null
        return selected?.link?.takeIf { it.isNotBlank() }
    }

    fun download(file: PremiumizeFile): Download = Download(file)

    inner class Download internal constructor(private val file: PremiumizeFile) {
        private var id: String? = null
        private var isAskedFor = false

        /** Where it stands. The first time it is asked for when it is not on its way. */
        suspend fun look(): State {
            if (readyOnes(listOf(file.infoHash))?.contains(file.infoHash) == true) return State(Stage.READY)
            val answer = ask(api::listTransfers)
            val transfers = answer.body?.transfers ?: return State(Stage.UNKNOWN, message = answer.failure ?: answer.body?.message.orEmpty())
            val states = transfers.filter(::isOfFile).map(::stateOf)
            states.firstOrNull { it.stage == Stage.READY }?.let { return it }
            states.firstOrNull { it.stage == Stage.DOWNLOADING }?.let { return it }
            // That it could not be had this morning does not mean that it cannot be had now.
            if (!isAskedFor) return askFor()
            return states.firstOrNull() ?: State(Stage.UNKNOWN, message = "not in its list")
        }

        private suspend fun askFor(): State {
            val answer = ask { api.createTransfer(it, file.sourceToDownload) }
            val created = answer.body ?: return State(Stage.UNKNOWN, message = answer.failure.orEmpty())
            isAskedFor = true
            id = created.id
            val message = created.message.orEmpty()
            val isRefused = created.status.equals("error", ignoreCase = true) && !message.contains("already", ignoreCase = true)
            return State(if (isRefused) Stage.FAILED else Stage.DOWNLOADING, message = message)
        }

        private fun isOfFile(transfer: PremiumizeTransferDto): Boolean =
            transfer.id != null && transfer.id == id || transfer.src?.contains(file.infoHash, ignoreCase = true) == true ||
                file.name != null && transfer.name != null && withoutEnding(transfer.name).equals(withoutEnding(file.name), ignoreCase = true)

        private fun stateOf(transfer: PremiumizeTransferDto): State {
            val stage = when (transfer.status?.lowercase()) {
                "finished", "seeding" -> Stage.READY
                "error", "timeout", "banned", "deleted" -> Stage.FAILED
                else -> Stage.DOWNLOADING
            }
            return State(stage, ((transfer.progress ?: 0.0) * 100).roundToInt().coerceIn(0, 100), transfer.message.orEmpty())
        }
    }

    private class Answer<T>(val body: T?, val failure: String?)

    private suspend fun account(): DebridServiceCredential? =
        settings.settings.first().premiumizeApiKey.trim().takeIf { it.isNotEmpty() }?.let { DebridServiceCredential(DebridProviders.Premiumize, it) }

    private suspend fun <T> ask(question: suspend (authorization: String) -> Response<T>): Answer<T> {
        val account = account() ?: return Answer(null, "not connected")
        return try {
            val response = question("Bearer ${account.apiKey}")
            if (response.isSuccessful) Answer(response.body(), null) else Answer(null, "HTTP ${response.code()}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Answer(null, e.javaClass.simpleName)
        }
    }

    /** What stands behind the last dot of a torrent's name can belong to the name. */
    private fun withoutEnding(name: String): String = name.replace(VIDEO_ENDING, "")

    private companion object {
        val VIDEO_ENDING = Regex("\\.(?:mkv|mp4|m4v|avi|mov|wmv|webm|ts|m2ts|mpg|mpeg)$", RegexOption.IGNORE_CASE)
    }
}
