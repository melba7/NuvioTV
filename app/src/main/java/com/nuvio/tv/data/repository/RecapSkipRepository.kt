package com.nuvio.tv.data.repository

import android.content.Context
import android.util.Log
import android.util.LruCache
import com.nuvio.tv.core.recap.RecapCue
import com.nuvio.tv.core.recap.RecapFoundParts
import com.nuvio.tv.core.recap.RecapSkipEngine
import com.nuvio.tv.core.recap.RecapSkipReport
import com.nuvio.tv.core.recap.RecapSubtitleDownloads
import com.nuvio.tv.core.recap.RecapSubtitleStore
import com.nuvio.tv.core.recap.RecapVideoMark
import com.nuvio.tv.core.recap.SeenEdges
import com.nuvio.tv.core.recap.SkipDiary
import com.nuvio.tv.core.recap.SubtitleCueTextParser
import com.nuvio.tv.core.recap.ViewerWord
import com.nuvio.tv.data.remote.api.AddonApi
import com.nuvio.tv.domain.repository.SubtitleRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Finds recaps and previews in the episode being played from subtitle text, and supplies the
 * subtitle files that needs.
 */
@Singleton
class RecapSkipRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val subtitleRepository: SubtitleRepository,
    private val addonApi: AddonApi,
    okHttpClient: OkHttpClient,
) {
    private val httpClient = okHttpClient.newBuilder()
        .callTimeout(FILE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()
    private val store by lazy { RecapSubtitleStore(File(context.filesDir, "recap_subtitles")) }
    private val engine by lazy { RecapSkipEngine(store, downloads = RecapSubtitleDownloads(::fetchSubtitleFile)) }
    private val recentFiles = LruCache<String, List<RecapCue>>(RECENT_FILES)
    private val recentMisses = LruCache<String, Long>(RECENT_MISSES)

    /** True when an episode can be opened right behind its recap. */
    suspend fun isReady(showId: String, season: Int, episode: Int, showName: String?): Boolean =
        engine.isReady(showId, season, episode, showName)

    /** What an episode that has yet to be opened will begin with, or null as long as its words are not known. */
    internal suspend fun known(showId: String, season: Int, episode: Int, showName: String?): RecapSkipEngine.Update? =
        engine.known(showId, season, episode, showName)

    /** False when the start of an episode does not have to wait for a recap, as none is to be expected. */
    suspend fun canOpenWithRecap(showId: String, season: Int, episode: Int, showName: String?): Boolean =
        engine.canOpenWithRecap(showId, season, episode, showName)

    /** To be called when the app starts, as an update of it can find other parts than before. */
    suspend fun renewParts() {
        try {
            engine.renewParts()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Parts not renewed: ${error.javaClass.simpleName}")
        }
    }

    /** Keeps what the pictures of [video] have shown about the parts of an episode, for the next time. */
    internal suspend fun saveSeen(showId: String, season: Int, episode: Int, video: RecapVideoMark, seen: SeenEdges) {
        withContext(Dispatchers.IO) { store.saveSeen(showId, season, episode, video, seen) }
    }

    /** What the viewer told about an episode when they watched it before. */
    internal suspend fun wordAbout(showId: String, season: Int, episode: Int): ViewerWord =
        withContext(Dispatchers.IO) { store.loadWord(showId, season, episode) } ?: ViewerWord()

    internal suspend fun saveWord(showId: String, season: Int, episode: Int, word: ViewerWord) {
        withContext(Dispatchers.IO) { store.saveWord(showId, season, episode, word) }
    }

    /** The parts of an episode with that in mind, or null as long as its words are not known. */
    internal suspend fun findAgain(showId: String, season: Int, episode: Int, showName: String?): RecapFoundParts? =
        engine.findAgain(showId, season, episode, showName)

    /** Returns false when the words could not be read to the end, so it is worth trying again. */
    suspend fun detect(request: RecapSkipEngine.Request, emit: suspend (RecapSkipEngine.Update) -> Unit): Boolean =
        // Reading and comparing subtitle text is real work; keep it off the thread that draws the screen.
        withContext(Dispatchers.Default) {
            engine.run(request) { update ->
                emit(update)
                if (update.complete) writeReport(request, update)
            }
        }

    /**
     * Leaves what was found in the app's own folder on shared storage, where a computer connected
     * to the device can read it to check the times against the picture.
     */
    private suspend fun writeReport(request: RecapSkipEngine.Request, update: RecapSkipEngine.Update) {
        withContext(Dispatchers.IO) {
            try {
                val directory = context.getExternalFilesDir("recap-skip") ?: return@withContext
                File(directory, "${reportName(request.showId, request.season, request.episode)}.txt").writeText(
                    RecapSkipReport.write(update.text, update.segments, update.source.name, update.earlierEpisodes)
                )
                directory.listFiles().orEmpty().sortedByDescending { it.lastModified() }
                    .drop(MAX_REPORTS).forEach { it.delete() }
            } catch (_: Exception) {
                // Only a help for checking; nothing depends on it.
            }
        }
    }

    fun writePictureReport(showId: String, season: Int, episode: Int, report: String) {
        try {
            val directory = context.getExternalFilesDir("recap-skip") ?: return
            File(directory, "${reportName(showId, season, episode)}-pictures.txt").writeText(report)
        } catch (_: Exception) {
            // Only a help for checking; nothing depends on it.
        }
    }

    /**
     * Adds what pictures look like, in numbers, to the file with the ones before. These files are
     * large, so there are only those of the episodes played last.
     */
    fun addLooks(showId: String, season: Int, episode: Int, rows: String) {
        try {
            val directory = context.getExternalFilesDir("recap-skip") ?: return
            val file = File(directory, reportName(showId, season, episode) + LOOKS_SUFFIX)
            directory.listFiles().orEmpty().filter { it.name.endsWith(LOOKS_SUFFIX) && it != file }
                .sortedByDescending { it.lastModified() }.drop(MAX_LOOKS_FILES - 1).forEach { it.delete() }
            if (file.length() > MAX_LOOKS_BYTES) file.delete()
            file.appendText(rows)
        } catch (_: Exception) {
            // Only a help for checking; nothing depends on it.
        }
    }

    /** Two shows can have the same episode number. */
    private fun reportName(showId: String, season: Int, episode: Int): String = "$showId-S${season}E$episode"

    private class Candidate(val url: String, val headers: Map<String, String>)

    private suspend fun fetchSubtitleFile(showId: String, season: Int, episode: Int): List<RecapCue>? =
        withContext(Dispatchers.IO) {
            val videoId = "$showId:$season:$episode"
            recentFiles.get(videoId)?.let { return@withContext it }
            val missedAt = recentMisses.get(videoId)
            if (missedAt != null && System.currentTimeMillis() - missedAt < MISS_MEMORY_MS) return@withContext null

            // The public subtitle index first: it needs no account and has no download allowance,
            // so the feature works the same whichever add-ons are installed.
            var cues = firstUsable(publicIndexCandidates(videoId))
            if (cues == null) cues = firstUsable(installedAddonCandidates(showId, videoId))
            if (cues == null) {
                recentMisses.put(videoId, System.currentTimeMillis())
            } else {
                recentFiles.put(videoId, cues)
            }
            cues
        }

    private suspend fun publicIndexCandidates(videoId: String): List<Candidate> {
        if (!videoId.startsWith("tt")) return emptyList()
        val url = "$PUBLIC_INDEX/subtitles/series/${videoId.replace(":", "%3A")}.json"
        return quietly {
            withTimeoutOrNull(INDEX_TIMEOUT_MS) { addonApi.getSubtitles(url) }
                ?.takeIf { it.isSuccessful }
                ?.body()?.subtitles
                ?.filter { isEnglish(it.lang ?: it.language) && !it.url.isNullOrBlank() }
                ?.map { Candidate(it.url!!, it.headers.orEmpty()) }
        }.orEmpty()
    }

    private suspend fun installedAddonCandidates(showId: String, videoId: String): List<Candidate> =
        quietly {
            withTimeoutOrNull(ADDONS_TIMEOUT_MS) {
                subtitleRepository.getSubtitles(type = "series", id = showId, videoId = videoId)
            }
                ?.filter { isEnglish(it.lang) && it.url.startsWith("http", ignoreCase = true) }
                ?.map { Candidate(it.url, it.headers.orEmpty()) }
        }.orEmpty()

    private suspend fun firstUsable(candidates: List<Candidate>): List<RecapCue>? {
        for (candidate in candidates.distinctBy { it.url }.take(MAX_FILES_TRIED)) {
            val text = quietly { download(candidate) } ?: continue
            val cues = SubtitleCueTextParser.parse(text)
            if (cues.size >= MIN_USABLE_LINES) return cues
        }
        return null
    }

    private fun download(candidate: Candidate): String? {
        val builder = Request.Builder().url(candidate.url)
        for ((name, value) in candidate.headers) builder.header(name, value)
        httpClient.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) return null
            val input = response.body?.byteStream() ?: return null
            val buffer = ByteArray(MAX_FILE_BYTES + 1)
            var filled = 0
            while (filled < buffer.size) {
                val count = input.read(buffer, filled, buffer.size - filled)
                if (count < 0) break
                filled += count
            }
            if (filled == 0 || filled > MAX_FILE_BYTES) return null
            // Archives and other binary answers are of no use here.
            if (filled > 2 && buffer[0] == 'P'.code.toByte() && buffer[1] == 'K'.code.toByte()) return null
            return decode(buffer, filled)
        }
    }

    private fun decode(bytes: ByteArray, length: Int): String = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes, 0, length))
            .toString()
    } catch (_: CharacterCodingException) {
        String(bytes, 0, length, Charsets.ISO_8859_1)
    }

    private fun isEnglish(language: String?): Boolean {
        val code = language?.trim()?.lowercase() ?: return false
        return code == "en" || code == "eng" || code == "english" || code.startsWith("en-") || code.startsWith("en_")
    }

    private suspend fun <T> quietly(block: suspend () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        SkipDiary.note("Subtitle lookup failed: ${error.javaClass.simpleName}")
        null
    }

    private companion object {
        const val MAX_REPORTS = 48
        const val TAG = "RecapSkip"
        const val PUBLIC_INDEX = "https://opensubtitles-v3.strem.io"
        const val INDEX_TIMEOUT_MS = 10_000L
        const val ADDONS_TIMEOUT_MS = 15_000L
        const val FILE_TIMEOUT_SECONDS = 15L
        const val MAX_FILE_BYTES = 3 * 1024 * 1024
        const val MAX_FILES_TRIED = 3
        const val MIN_USABLE_LINES = 100
        const val RECENT_FILES = 8
        const val RECENT_MISSES = 64
        const val LOOKS_SUFFIX = "-looks.txt"
        const val MAX_LOOKS_BYTES = 16L * 1024 * 1024
        const val MAX_LOOKS_FILES = 3
        const val MISS_MEMORY_MS = 10 * 60_000L
    }
}
