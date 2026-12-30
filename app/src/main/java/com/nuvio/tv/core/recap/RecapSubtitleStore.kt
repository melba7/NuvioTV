package com.nuvio.tv.core.recap

import java.io.File
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Keeps the subtitle text of episodes that were played, so the recap at the start of the next
 * episode can be matched against them even when no subtitle file can be downloaded for it.
 */
class RecapSubtitleStore(
    private val directory: File,
    private val maxFiles: Int = DEFAULT_MAX_FILES,
) {
    class Stored(val season: Int, val episode: Int, val text: RecapEpisodeText)

    @Synchronized
    fun save(showId: String, season: Int, episode: Int, text: RecapEpisodeText) {
        if (text.spokenLineCount < MIN_LINES_TO_KEEP) return
        try {
            val file = fileFor(showId, season, episode)
            val existing = if (file.exists()) read(file) else null
            // A partial read must not replace a complete one.
            if (existing != null && text.spokenLineCount < existing.spokenLineCount * 0.9) return
            file.parentFile?.mkdirs()
            val temporary = File(file.parentFile, file.name + ".tmp")
            GZIPOutputStream(temporary.outputStream()).use { it.write(text.encode().toByteArray(Charsets.UTF_8)) }
            if (!temporary.renameTo(file)) {
                file.delete()
                temporary.renameTo(file)
            }
            prune()
        } catch (_: Exception) {
            // The store is a convenience; playback never depends on it.
        }
    }

    /** The saved words of an episode. [isPlayed] marks it as the one used last. */
    @Synchronized
    fun load(showId: String, season: Int, episode: Int, isPlayed: Boolean = true): RecapEpisodeText? {
        val file = fileFor(showId, season, episode)
        if (!file.exists()) return null
        return read(file)?.also { if (isPlayed) file.setLastModified(System.currentTimeMillis()) }
    }

    /** Keeps what was found in the words of an episode, next to those words. */
    @Synchronized
    internal fun saveFound(showId: String, season: Int, episode: Int, found: RecapFoundParts) {
        try {
            showDirectory(showId).mkdirs()
            foundFileFor(showId, season, episode).writeText(found.encode())
        } catch (_: Exception) {
            // It is worked out again the next time.
        }
    }

    /** What was found in [text], the saved words of an episode, or null when that is not known, or was found with other [habits]. */
    @Synchronized
    internal fun loadFound(showId: String, season: Int, episode: Int, text: RecapEpisodeText, habits: OpeningHabits): RecapFoundParts? = try {
        foundFileFor(showId, season, episode).takeIf { it.exists() }
            ?.let { RecapFoundParts.decode(it.readText()) }
            ?.takeIf { it.lineCount == text.lineCount && it.habits == habits.version }
    } catch (_: Exception) {
        null
    }

    /** What was found with these [habits] in the episodes of a season, by their number. */
    @Synchronized
    internal fun loadFoundInSeason(showId: String, season: Int, habits: OpeningHabits): Map<Int, RecapFoundParts> =
        showDirectory(showId).listFiles().orEmpty().mapNotNull { file ->
            val (_, episode) = parseName(file.name, FOUND_SUFFIX)?.takeIf { it.first == season } ?: return@mapNotNull null
            val found = try {
                RecapFoundParts.decode(file.readText())
            } catch (_: Exception) {
                null
            }
            found?.takeIf { it.habits == habits.version }?.let { episode to it }
        }.toMap()

    /** Keeps what the pictures of [video] have shown about the parts of an episode. */
    @Synchronized
    internal fun saveSeen(showId: String, season: Int, episode: Int, video: RecapVideoMark, seen: SeenEdges) {
        try {
            showDirectory(showId).mkdirs()
            seenFileFor(showId, season, episode).writeText(seen.encode(video))
        } catch (_: Exception) {
            // The pictures show it again the next time.
        }
        if (seen.behindCardMs != null) saveOpening(showId, season, episode, hasRecap = true)
    }

    /** What the pictures of [video] have shown before, if it was played before. */
    @Synchronized
    internal fun loadSeen(showId: String, season: Int, episode: Int, video: RecapVideoMark): SeenEdges? = try {
        seenFileFor(showId, season, episode).takeIf { it.exists() }?.let { SeenEdges.decode(it.readText(), video) }
    } catch (_: Exception) {
        null
    }

    /** The video in which the title card of an episode was found, and what its pictures have shown, if it was found in one. */
    @Synchronized
    internal fun loadCard(showId: String, season: Int, episode: Int): Pair<RecapVideoMark, SeenEdges>? = try {
        seenFileFor(showId, season, episode).takeIf { it.exists() }?.readText()?.let { encoded ->
            val video = SeenEdges.videoIn(encoded)
            val seen = video?.let { SeenEdges.decode(encoded, it) }?.takeIf { it.behindCardMs != null }
            if (seen == null) null else video to seen
        }
    } catch (_: Exception) {
        null
    }

    /** Keeps what the viewer has told about an episode. */
    @Synchronized
    internal fun saveWord(showId: String, season: Int, episode: Int, word: ViewerWord) {
        try {
            showDirectory(showId).mkdirs()
            wordFileFor(showId, season, episode).writeText(word.encode())
        } catch (_: Exception) {
            // Then it is as if they had not said it.
        }
    }

    @Synchronized
    internal fun loadWord(showId: String, season: Int, episode: Int): ViewerWord? = try {
        wordFileFor(showId, season, episode).takeIf { it.exists() }?.let { ViewerWord.decode(it.readText()) }
    } catch (_: Exception) {
        null
    }

    /** Keeps whether an episode opens with a recap, once that can be told. */
    @Synchronized
    fun saveOpening(showId: String, season: Int, episode: Int, hasRecap: Boolean) {
        val row = "$season $episode "
        val before = loadOpenings(showId)
        val now = (listOf(row + if (hasRecap) WITH_RECAP else WITHOUT_RECAP) + before.filterNot { it.startsWith(row) }).take(MAX_OPENINGS)
        if (now == before) return
        try {
            showDirectory(showId).mkdirs()
            openingsFileFor(showId).writeText(now.joinToString("\n"))
        } catch (_: Exception) {
            // The next episode tells it as well.
        }
    }

    /** True when any of the episodes of a show that were opened last had a recap, false when none had, and null when that is not known of one. */
    @Synchronized
    fun hadRecaps(showId: String): Boolean? = loadOpenings(showId).takeIf { it.isNotEmpty() }?.any { it.endsWith(WITH_RECAP) }

    private fun loadOpenings(showId: String): List<String> = try {
        openingsFileFor(showId).takeIf { it.exists() }?.readLines().orEmpty()
    } catch (_: Exception) {
        emptyList()
    }

    /** Keeps the name of a show. What its recaps are like goes by it. */
    @Synchronized
    fun saveName(showId: String, name: String) {
        if (name == loadName(showId)) return
        try {
            showDirectory(showId).mkdirs()
            nameFileFor(showId).writeText(name)
        } catch (_: Exception) {
            // It is given again the next time.
        }
    }

    @Synchronized
    fun loadName(showId: String): String? = try {
        nameFileFor(showId).takeIf { it.exists() }?.readText()
    } catch (_: Exception) {
        null
    }

    /** Episodes of the show that come before the given one, nearest first. */
    @Synchronized
    fun loadEarlier(showId: String, season: Int, episode: Int, limit: Int): List<Stored> {
        val files = showDirectory(showId).listFiles() ?: return emptyList()
        return files
            .mapNotNull { file -> parseName(file.name)?.let { Triple(it.first, it.second, file) } }
            .filter { (s, e, _) -> s < season || (s == season && e < episode) }
            .sortedWith(compareByDescending<Triple<Int, Int, File>> { it.first }.thenByDescending { it.second })
            .take(limit)
            .mapNotNull { (s, e, file) -> read(file)?.let { Stored(s, e, it) } }
    }

    /** The episodes whose words were used last, by show, season and number, latest first. */
    @Synchronized
    fun lastUsed(limit: Int): List<Triple<String, Int, Int>> =
        directory.listFiles().orEmpty().flatMap { show ->
            show.listFiles().orEmpty().mapNotNull { file ->
                parseName(file.name)?.let { (season, episode) -> Triple(show.name, season, episode) to file.lastModified() }
            }
        }.sortedByDescending { it.second }.take(limit).map { it.first }

    private fun read(file: File): RecapEpisodeText? = try {
        GZIPInputStream(file.inputStream()).use { RecapEpisodeText.decode(it.readBytes().toString(Charsets.UTF_8)) }
    } catch (_: Exception) {
        null
    }

    private fun prune() {
        val all = directory.listFiles()?.flatMap { it.listFiles()?.toList().orEmpty() }?.filter { it.name.endsWith(SUFFIX) } ?: return
        if (all.size <= maxFiles) return
        all.sortedBy { it.lastModified() }.take(all.size - maxFiles).forEach {
            it.delete()
            for (suffix in listOf(FOUND_SUFFIX, SEEN_SUFFIX, WORD_SUFFIX)) File(it.parentFile, it.name.removeSuffix(SUFFIX) + suffix).delete()
        }
    }

    private fun showDirectory(showId: String): File =
        File(directory, showId.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80).ifEmpty { "_" })

    private fun fileFor(showId: String, season: Int, episode: Int): File =
        File(showDirectory(showId), "s${season}e$episode$SUFFIX")

    private fun foundFileFor(showId: String, season: Int, episode: Int): File =
        File(showDirectory(showId), "s${season}e$episode$FOUND_SUFFIX")

    private fun seenFileFor(showId: String, season: Int, episode: Int): File =
        File(showDirectory(showId), "s${season}e$episode$SEEN_SUFFIX")

    private fun nameFileFor(showId: String): File = File(showDirectory(showId), NAME_FILE)

    private fun openingsFileFor(showId: String): File = File(showDirectory(showId), OPENINGS_FILE)

    private fun wordFileFor(showId: String, season: Int, episode: Int): File =
        File(showDirectory(showId), "s${season}e$episode$WORD_SUFFIX")

    /** The season and the episode that a file is about, if its name ends with [suffix]. */
    private fun parseName(name: String, suffix: String = SUFFIX): Pair<Int, Int>? {
        val match = NAME.matchEntire(name.takeIf { it.endsWith(suffix) }?.removeSuffix(suffix) ?: return null) ?: return null
        return (match.groupValues[1].toIntOrNull() ?: return null) to (match.groupValues[2].toIntOrNull() ?: return null)
    }

    private companion object {
        const val DEFAULT_MAX_FILES = 400
        const val MIN_LINES_TO_KEEP = 40
        const val SUFFIX = ".lines.gz"
        const val FOUND_SUFFIX = ".parts"
        const val SEEN_SUFFIX = ".edges"
        const val WORD_SUFFIX = ".viewer"
        const val NAME_FILE = "name"
        const val OPENINGS_FILE = "openings"
        const val MAX_OPENINGS = 8
        const val WITH_RECAP = "recap"
        const val WITHOUT_RECAP = "none"
        val NAME = Regex("s(\\d+)e(\\d+)")
    }
}
