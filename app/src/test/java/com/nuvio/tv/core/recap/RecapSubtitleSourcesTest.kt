package com.nuvio.tv.core.recap

import java.io.File
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecapSubtitleSourcesTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun resource(name: String): ByteArray =
        checkNotNull(javaClass.getResourceAsStream("/recap/$name")) { "missing test file $name" }.use { it.readBytes() }

    private fun source(bytes: ByteArray, counter: IntArray = IntArray(1)) = ByteRangeSource { start, length ->
        counter[0]++
        if (start >= bytes.size) null else bytes.copyOfRange(start.toInt(), minOf(bytes.size.toLong(), start + length).toInt())
    }

    private val sampleCues: List<RecapCue> by lazy {
        SubtitleCueTextParser.parse(resource("sample-subtitles.srt").toString(Charsets.UTF_8))
    }

    // --- subtitle file formats ---------------------------------------------------------------

    @Test
    fun `reads SubRip with a byte order mark and Windows line ends`() {
        val cues = SubtitleCueTextParser.parse(
            "\uFEFF1\r\n00:00:01,000 --> 00:00:02,500\r\nFirst line\r\nsecond half\r\n\r\n2\r\n00:01:00,250 --> 00:01:02,000\r\nNext\r\n"
        )
        assertEquals(2, cues.size)
        assertEquals(RecapCue(1_000, 2_500, "First line\nsecond half"), cues[0])
        assertEquals(60_250L, cues[1].startMs)
    }

    @Test
    fun `reads WebVTT without an hours field`() {
        val cues = SubtitleCueTextParser.parse("WEBVTT\n\n00:05.000 --> 00:07.500 align:start\nHello there\n\n01:02:03.004 --> 01:02:05.000\nLater\n")
        assertEquals(listOf(5_000L, 3_723_004L), cues.map { it.startMs })
        assertEquals("Hello there", cues[0].text)
    }

    @Test
    fun `reads SSA dialogue lines`() {
        val cues = SubtitleCueTextParser.parse(
            "[Script Info]\nTitle: x\n\n[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n" +
                "Dialogue: 0,0:00:03.50,0:00:05.00,Default,,0,0,0,,{\\i1}Well, hello{\\i0}\\Nthere\n"
        )
        assertEquals(1, cues.size)
        assertEquals(3_500L, cues[0].startMs)
        assertEquals(listOf("well", "hello", "there"), RecapText.words(cues[0].text))
    }

    // --- subtitle track inside the video -----------------------------------------------------

    @Test
    fun `reads the full English track out of a Matroska file and ignores the forced track`() = runBlocking {
        val requests = IntArray(1)
        val reader = MatroskaSubtitleTextReader(source(resource("sample-subtitles.mkv"), requests))

        assertTrue(reader.open())
        assertEquals(2, reader.tracks.size)
        val track = MatroskaSubtitleTextReader.chooseTrack(reader.tracks)
        assertNotNull(track)
        assertFalse(track!!.forced)
        assertEquals(sampleCues.size, track.lineCount)
        assertTrue(reader.canRead(track))
        assertEquals(sampleCues.map { it.startMs }, track.startsMs().toList())

        val lines = reader.readLines(track, 0, Long.MAX_VALUE)
        assertEquals(sampleCues.map { it.startMs to RecapText.words(it.text) }, lines.map { it.startMs to RecapText.words(it.text) })
        assertEquals(sampleCues.map { it.endMs }, lines.map { it.endMs })
        // One read per line plus a few for the file's header and index.
        assertTrue(requests[0] <= sampleCues.size + 4)
    }

    @Test
    fun `reads only the requested stretch of the track`() = runBlocking {
        val reader = MatroskaSubtitleTextReader(source(resource("sample-subtitles.mkv")))
        assertTrue(reader.open())
        val track = MatroskaSubtitleTextReader.chooseTrack(reader.tracks)!!
        val lines = reader.readLines(track, 20_000, 40_000)
        assertEquals(sampleCues.filter { it.startMs in 20_000 until 40_000 }.map { it.startMs }, lines.map { it.startMs })
    }

    @Test
    fun `a file that is not Matroska is refused`() = runBlocking {
        assertFalse(MatroskaSubtitleTextReader(source(ByteArray(4096) { 7 })).open())
        assertFalse(MatroskaSubtitleTextReader(source(ByteArray(0))).open())
    }

    // --- moving a downloaded file onto the video's timing --------------------------------------

    private fun longEpisode(): List<RecapCue> {
        val script = RecapTestScript(11)
        val episode = RecapTestEpisode()
        val random = java.util.Random(5)
        repeat(900) { episode.say(script.sentence(), pauseAfterMs = 300L + random.nextInt(2_500)) }
        return episode.cues
    }

    @Test
    fun `a file that runs late is moved back onto the track`() {
        val track = longEpisode()
        val late = track.map { it.copy(startMs = it.startMs + 37_400, endMs = it.endMs + 37_400) }
        val result = SubtitleTimingTransfer.retime(late, LongArray(track.size) { track[it].startMs })

        assertNotNull(result)
        assertTrue(result!!.uniform)
        assertEquals(track.map { it.startMs }, result.cues.map { it.startMs })
    }

    @Test
    fun `a file for another cut is fitted stretch by stretch`() {
        val track = longEpisode()
        val otherCut = track.map {
            val shift = when {
                it.startMs < 15 * 60_000 -> 0L
                it.startMs < 40 * 60_000 -> 22_000L
                else -> 61_500L
            }
            it.copy(startMs = it.startMs + shift, endMs = it.endMs + shift)
        }
        val result = SubtitleTimingTransfer.retime(otherCut, LongArray(track.size) { track[it].startMs })

        assertNotNull(result)
        assertFalse(result!!.uniform)
        val trueStartOf = track.associate { it.text to it.startMs }
        val wrong = result.cues.count { trueStartOf[it.text] != it.startMs }
        assertTrue("most lines are placed", result.cues.size >= track.size * 0.95)
        assertTrue("almost none are misplaced ($wrong)", wrong <= track.size / 100)
    }

    @Test
    fun `a file for something else entirely is rejected`() {
        val track = longEpisode()
        val script = RecapTestScript(12)
        val random = java.util.Random(9)
        val other = RecapTestEpisode().apply {
            repeat(900) { say(script.sentence(), pauseAfterMs = 300L + random.nextInt(2_500)) }
        }
        assertNull(SubtitleTimingTransfer.retime(other.cues, LongArray(track.size) { track[it].startMs }))
    }

    // --- saved episodes -----------------------------------------------------------------------

    @Test
    fun `saved episodes come back nearest first and only the earlier ones`() {
        val script = RecapTestScript(13)
        val store = RecapSubtitleStore(folder.newFolder("store"))
        fun text() = RecapTestEpisode().apply { sayAll(script.sentences(60)) }.text()
        store.save("tt0000001", 1, 9, text())
        store.save("tt0000001", 2, 1, text())
        store.save("tt0000001", 2, 2, text())
        store.save("tt0000001", 2, 4, text())
        store.save("tt0000002", 2, 1, text())

        val earlier = store.loadEarlier("tt0000001", 2, 3, limit = 5)
        assertEquals(listOf(2 to 2, 2 to 1, 1 to 9), earlier.map { it.season to it.episode })
        assertNotNull(store.load("tt0000001", 2, 4))
        assertNull(store.load("tt0000001", 3, 1))
    }

    @Test
    fun `a partial read does not replace a complete one`() {
        val script = RecapTestScript(14)
        val store = RecapSubtitleStore(folder.newFolder("store"))
        val lines = script.sentences(200)
        val complete = RecapTestEpisode().apply { sayAll(lines) }.text()
        val partial = RecapTestEpisode().apply { sayAll(lines.take(80)) }.text()

        store.save("tt0000001", 1, 1, complete)
        store.save("tt0000001", 1, 1, partial)
        assertEquals(complete.lineCount, store.load("tt0000001", 1, 1)!!.lineCount)
    }

    // --- the whole flow -------------------------------------------------------------------------

    @Test
    fun `download that runs late is used with the video's own timing`() = runBlocking {
        val store = RecapSubtitleStore(folder.newFolder("store"))
        val late = sampleCues.map { it.copy(startMs = it.startMs + 9_000, endMs = it.endMs + 9_000) }
        val engine = RecapSkipEngine(store) { _, _, episode -> if (episode == 5) late else null }
        val updates = ArrayList<RecapSkipEngine.Update>()

        engine.run(RecapSkipEngine.Request("tt0000001", 1, 5, source(resource("sample-subtitles.mkv")))) { updates.add(it) }

        assertEquals(RecapSkipEngine.TextSource.DOWNLOAD_ON_VIDEO_TIMING, updates.last().source)
        assertTrue(updates.last().complete)
        val saved = store.load("tt0000001", 1, 5)
        assertNotNull(saved)
        assertEquals(RecapEpisodeText.from(sampleCues).encode(), saved!!.encode())
    }

    @Test
    fun `without any download the video's own track is read`() = runBlocking {
        val store = RecapSubtitleStore(folder.newFolder("store"))
        val engine = RecapSkipEngine(store) { _, _, _ -> null }
        val updates = ArrayList<RecapSkipEngine.Update>()

        engine.run(RecapSkipEngine.Request("tt0000001", 1, 5, source(resource("sample-subtitles.mkv")))) { updates.add(it) }

        assertEquals(RecapSkipEngine.TextSource.VIDEO_TRACK, updates.last().source)
        assertTrue(updates.last().complete)
        assertNotNull(store.load("tt0000001", 1, 5))
    }

    @Test
    fun `a stream that cannot be read in pieces falls back to the download`() = runBlocking {
        val store = RecapSubtitleStore(File(folder.root, "store"))
        val engine = RecapSkipEngine(store) { _, _, episode -> if (episode == 5) sampleCues else null }
        val updates = ArrayList<RecapSkipEngine.Update>()

        engine.run(RecapSkipEngine.Request("tt0000001", 1, 5, video = null)) { updates.add(it) }

        assertEquals(RecapSkipEngine.TextSource.DOWNLOAD, updates.single().source)
    }

    @Test
    fun `a download that does not fit the video's own subtitle timing is not used`() = runBlocking {
        val store = RecapSubtitleStore(folder.newFolder("store"))
        val script = RecapTestScript(12)
        val random = java.util.Random(9)
        val otherCut = RecapTestEpisode().apply {
            repeat(900) { say(script.sentence(), pauseAfterMs = 300L + random.nextInt(2_500)) }
        }
        val engine = RecapSkipEngine(store) { _, _, episode -> if (episode == 5) otherCut.cues else null }
        val ownTrack = longEpisode()
        val updates = ArrayList<RecapSkipEngine.Update>()

        // The video's subtitles cannot be read as text here (as with picture subtitles), but their
        // timing is known, and it shows the download belongs to a different cut.
        engine.run(
            RecapSkipEngine.Request(
                "tt0000001", 1, 5, video = null,
                otherTrackTimelines = { listOf(LongArray(ownTrack.size) { ownTrack[it].startMs }) },
            )
        ) { updates.add(it) }

        assertTrue("nothing is skipped on times that belong to another cut", updates.isEmpty())
        assertNull(store.load("tt0000001", 1, 5))
    }

    @Test
    fun `a slow download does not hold up the video's own subtitles`() = runBlocking {
        val store = RecapSubtitleStore(folder.newFolder("store"))
        val engine = RecapSkipEngine(store, downloadPatienceMs = 50) { _, _, episode ->
            if (episode == 5) {
                kotlinx.coroutines.delay(30_000)
                sampleCues
            } else {
                null
            }
        }
        val updates = ArrayList<RecapSkipEngine.Update>()
        val startedAt = System.nanoTime()

        engine.run(RecapSkipEngine.Request("tt0000001", 1, 5, source(resource("sample-subtitles.mkv")))) { updates.add(it) }

        val tookMs = (System.nanoTime() - startedAt) / 1_000_000
        assertEquals(RecapSkipEngine.TextSource.VIDEO_TRACK, updates.last().source)
        assertTrue(updates.last().complete)
        assertTrue("did not wait for the download ($tookMs ms)", tookMs < 10_000)
    }

    @Test
    fun `the log is told which subtitles were found`() = runBlocking {
        val notes = ArrayList<String>()
        val engine = RecapSkipEngine(RecapSubtitleStore(folder.newFolder("store"))) { _, _, _ -> null }

        engine.run(
            RecapSkipEngine.Request("tt0000001", 1, 5, source(resource("sample-subtitles.mkv")), note = { notes.add(it) })
        ) {}
        engine.run(RecapSkipEngine.Request("tt0000001", 1, 6, video = null, note = { notes.add(it) })) {
            throw AssertionError("nothing to report without subtitles")
        }

        notes.removeAll { !it.startsWith("own subtitles: ") }
        assertEquals(3, notes.size)
        assertTrue(notes[0], notes[0].startsWith("own subtitles: track ") && notes[0].endsWith("downloaded lines: 0"))
        assertTrue(notes[1], notes[1].startsWith("own subtitles: read ${sampleCues.size} lines"))
        assertTrue(notes[2], notes[2].startsWith("own subtitles: none"))
    }

    // --- an episode opened in the middle ----------------------------------------------------------

    private class EpisodeWithPreviews(val cues: List<RecapCue>, val previews: List<List<RecapCue>>)

    /** Eight acts of about nine minutes; each ends with a preview of the next two. */
    private fun episodeWithPreviews(): EpisodeWithPreviews {
        val script = RecapTestScript(21)
        val acts = List(8) { script.sentences(130) }
        val episode = RecapTestEpisode()
        val previews = ArrayList<List<RecapCue>>()
        for ((index, act) in acts.withIndex()) {
            episode.sayAll(act, pauseAfterMs = 2_000)
            if (index < 6) {
                episode.silence(4_000)
                previews.add(episode.montage(acts[index + 1].subList(20, 24) + acts[index + 2].subList(100, 104)))
                episode.silence(8_000)
            }
        }
        return EpisodeWithPreviews(episode.cues, previews)
    }

    private fun covers(segment: RecapSegment, preview: List<RecapCue>) =
        segment.startMs <= preview.first().startMs && segment.endMs >= preview.last().endMs

    @Test
    fun `what comes after the viewer's position is read first and a preview is never reported in part`() = runBlocking {
        val episode = episodeWithPreviews()
        val position = episode.previews[2].first().startMs - 90_000
        val engine = RecapSkipEngine(RecapSubtitleStore(folder.newFolder("store"))) { _, _, _ -> null }
        val updates = ArrayList<RecapSkipEngine.Update>()

        engine.run(
            RecapSkipEngine.Request(
                "tt0000001", 1, 5, source(RecapTestVideo.build(episode.cues)), positionMs = { position },
            )
        ) { updates.add(it) }

        for (update in updates) {
            for (segment in update.segments) {
                assertTrue(
                    "${segment.startMs}-${segment.endMs} is a whole preview",
                    episode.previews.any { covers(segment, it) },
                )
            }
        }
        val firstWithResult = updates.first { it.segments.isNotEmpty() }
        assertFalse("known before the whole episode was read", firstWithResult.complete)
        assertTrue("starts with the next preview", covers(firstWithResult.segments.first(), episode.previews[2]))
        assertTrue(updates.last().complete)
        assertEquals(episode.previews.size, updates.last().segments.size)
    }

    @Test
    fun `only the first words are read while the player needs the connection`() = runBlocking {
        val cues = longEpisode()
        val bytes = RecapTestVideo.build(cues)
        var checks = 0
        var hasRoom = false
        var readWithoutRoom = 0
        val video = ByteRangeSource { start, length ->
            if (!hasRoom) readWithoutRoom++
            if (start >= bytes.size) null else bytes.copyOfRange(start.toInt(), minOf(bytes.size.toLong(), start + length).toInt())
        }
        val engine = RecapSkipEngine(RecapSubtitleStore(folder.newFolder("store"))) { _, _, _ -> null }
        val updates = ArrayList<RecapSkipEngine.Update>()

        engine.run(
            RecapSkipEngine.Request(
                "tt0000001", 1, 5, video,
                playbackFirst = PlaybackFirst { checks++; hasRoom = checks > 3; hasRoom },
            )
        ) { updates.add(it) }

        val firstWords = cues.count { it.startMs < 5 * 60_000L }
        assertTrue("$readWithoutRoom reads, $firstWords first lines", readWithoutRoom in firstWords..firstWords + 5)
        assertTrue(cues.size > firstWords * 2)
        assertTrue(updates.last().complete)
        assertEquals(cues.size, updates.last().text.lineCount)
    }

    @Test
    fun `reading goes on slowly when the player never has room`() = runBlocking {
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val gate = PlaybackFirst(longestWaitMs = 500) { false }

        withTimeoutOrNull(1_800) {
            repeat(6) { launch { gate.await(); reads.incrementAndGet() } }
        }

        assertTrue("${reads.get()} reads let through", reads.get() in 1..3)
    }

    @Test
    fun `an episode opened again uses the saved words at once`() = runBlocking {
        val episode = episodeWithPreviews()
        val video = RecapTestVideo.build(episode.cues)
        val store = RecapSubtitleStore(folder.newFolder("store"))
        val engine = RecapSkipEngine(store) { _, _, _ -> null }
        engine.run(RecapSkipEngine.Request("tt0000001", 1, 5, source(video))) {}

        val reads = IntArray(1)
        val updates = ArrayList<RecapSkipEngine.Update>()
        engine.run(RecapSkipEngine.Request("tt0000001", 1, 5, source(video, reads))) { updates.add(it) }

        assertEquals(RecapSkipEngine.TextSource.SAVED, updates.single().source)
        assertEquals(episode.previews.size, updates.single().segments.size)
        assertTrue("only the index was read (${reads[0]} reads)", reads[0] < 10)
    }

    @Test
    fun `saved words from another cut are not used again`() = runBlocking {
        val episode = episodeWithPreviews()
        val store = RecapSubtitleStore(folder.newFolder("store"))
        val engine = RecapSkipEngine(store) { _, _, _ -> null }
        engine.run(RecapSkipEngine.Request("tt0000001", 1, 5, source(RecapTestVideo.build(episode.cues)))) {}

        fun moved(cues: List<RecapCue>) = cues.map { cue ->
            val shift = if (cue.startMs > 20 * 60_000) 21_700L else 0L
            cue.copy(startMs = cue.startMs + shift, endMs = cue.endMs + shift)
        }
        val otherCut = moved(episode.cues)
        val updates = ArrayList<RecapSkipEngine.Update>()
        engine.run(RecapSkipEngine.Request("tt0000001", 1, 5, source(RecapTestVideo.build(otherCut)))) { updates.add(it) }

        assertEquals(RecapSkipEngine.TextSource.VIDEO_TRACK, updates.last().source)
        for (preview in episode.previews) {
            assertTrue(updates.last().segments.any { covers(it, moved(preview)) })
        }
    }

    @Test
    fun `the subtitle track the viewer has on is the one that is read`() = runBlocking {
        val cues = longEpisode()
        val late = cues.map { it.copy(startMs = it.startMs + 12_345, endMs = it.endMs + 12_345) }
        val engine = RecapSkipEngine(RecapSubtitleStore(folder.newFolder("store"))) { _, _, _ -> null }
        val updates = ArrayList<RecapSkipEngine.Update>()

        engine.run(
            RecapSkipEngine.Request(
                "tt0000001", 1, 5, source(RecapTestVideo.build(cues, late)), shownTrackNumber = { 2L },
            )
        ) { updates.add(it) }

        assertEquals(late.first().startMs, updates.last().text.lines.first().startMs)
    }
}
