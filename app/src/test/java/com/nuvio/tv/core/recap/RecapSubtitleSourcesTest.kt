package com.nuvio.tv.core.recap

import java.io.File
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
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
    fun `lines are read in the order asked for and come back in that of the track`() = runBlocking {
        val cues = longEpisode().take(40)
        val reader = MatroskaSubtitleTextReader(source(RecapTestVideo.build(cues)))
        assertTrue(reader.open())
        val asked = ArrayList<Int>()
        val told = ArrayList<Int>()
        val order = object : MatroskaSubtitleTextReader.Order {
            // Every third line first, then whatever is left.
            override fun next(isLeft: (Int) -> Boolean): Int? = (0 until 40 step 3).firstOrNull(isLeft)?.also { asked.add(it) }

            override fun onRead(index: Int, line: RecapCue?) {
                assertEquals(cues[index].text, line?.text)
                told.add(index)
            }
        }

        val lines = reader.readLines(reader.tracks[0], 0L, Long.MAX_VALUE, parallel = 4, order = order)

        assertEquals(cues.map { it.text }, lines.map { it.text })
        assertEquals((0 until 40 step 3).toList(), asked)
        assertEquals((0 until 40).toList(), told.sorted())
        assertEquals(cues.map { it.startMs }, reader.timesOfLines(reader.tracks[0], 0L, Long.MAX_VALUE).map { it.first })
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

    @Test
    fun `everything about an episode goes with its words`() {
        val directory = folder.newFolder("store")
        val store = RecapSubtitleStore(directory, maxFiles = 1)
        fun text(seed: Long) = RecapTestEpisode().apply { sayAll(RecapTestScript(seed).sentences(60)) }.text().of(RecapVideoMark(1_000_000, 7))
        val word = ViewerWord(wanted = listOf(100L..200L))

        store.save("tt0000001", 1, 1, text(1))
        store.saveFound("tt0000001", 1, 1, RecapFoundParts(emptyList(), 0, 60, OpeningHabits.OTHERS.version))
        store.saveSeen("tt0000001", 1, 1, RecapVideoMark(1_000_000, 7), SeenEdges(emptyList(), emptyMap(), emptySet()))
        store.saveWord("tt0000001", 1, 1, word)
        assertEquals(word, store.loadWord("tt0000001", 1, 1))
        assertNull(store.loadWord("tt0000001", 1, 2))
        directory.walk().filter { it.isFile }.forEach { it.setLastModified(1_000) }
        store.save("tt0000001", 1, 2, text(2))

        assertEquals(1, directory.walk().count { it.isFile })
        assertNotNull(store.load("tt0000001", 1, 2))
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
        val saved = checkNotNull(store.load("tt0000001", 1, 5))
        assertEquals(RecapEpisodeText.from(sampleCues).of(checkNotNull(saved.video)).encode(), saved.encode())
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

        val done = engine.run(
            RecapSkipEngine.Request("tt0000001", 1, 5, video = null, durationMs = { sampleCues.last().endMs + 30_000 })
        ) { updates.add(it) }

        assertTrue(done)
        assertEquals(RecapSkipEngine.TextSource.DOWNLOAD, updates.single().source)
    }

    @Test
    fun `a short clip in place of the episode is not taken for it`() = runBlocking {
        val store = RecapSubtitleStore(folder.newFolder("store"))
        val engine = RecapSkipEngine(store) { _, _, episode -> if (episode == 5) sampleCues else null }
        for (clip in listOf(ByteRangeSource { _, _ -> null }, null)) {
            val done = engine.run(RecapSkipEngine.Request("tt0000001", 1, 5, clip, durationMs = { 30_000 }), ::assertNothingIsFound)

            assertFalse("to be tried again", done)
            assertNull(store.load("tt0000001", 1, 5))
            assertNull("it says nothing about the episode", store.hadRecaps("tt0000001"))
        }
    }

    @Test
    fun `the opening is known before a slow download arrives`() = runBlocking {
        val script = RecapTestScript(33)
        val before = RecapTestEpisode().apply { sayAll(script.sentences(300), pauseAfterMs = 1_500) }.cues
        val episode = RecapTestEpisode().apply {
            say("Previously on the show", pauseAfterMs = 700)
            montage(before.filterIndexed { index, _ -> index % 12 == 5 }.take(20).map { it.text })
            silence(9_000)
            sayAll(script.sentences(400), pauseAfterMs = 1_500)
        }.cues
        val engine = RecapSkipEngine(RecapSubtitleStore(folder.newFolder("store")), downloadPatienceMs = 2_000) { _, _, number ->
            if (number == 5) kotlinx.coroutines.delay(30_000)
            if (number == 4) before else null
        }
        val startedAt = System.nanoTime()
        var firstMs = 0L
        val updates = ArrayList<RecapSkipEngine.Update>()

        engine.run(RecapSkipEngine.Request("tt0000001", 1, 5, source(RecapTestVideo.build(episode)))) {
            if (it.segments.isNotEmpty() && firstMs == 0L) firstMs = (System.nanoTime() - startedAt) / 1_000_000
            updates.add(it)
        }

        assertTrue("known after $firstMs ms", firstMs in 1..1_900)
        val recap = updates.first { it.segments.isNotEmpty() }.segments.single()
        assertEquals(RecapSegmentKind.RECAP, recap.kind)
        assertEquals(0L, recap.startMs)
        assertEquals(recap, updates.last().segments.first())
    }

    @Test
    fun `the recap is told first, compared with an earlier episode`() = runBlocking {
        val script = RecapTestScript(33)
        val before = RecapTestEpisode().apply { sayAll(script.sentences(300), pauseAfterMs = 1_500) }.cues
        val lines = RecapTestEpisode().apply {
            say("Previously on the show", pauseAfterMs = 700)
            montage(before.filterIndexed { index, _ -> index % 12 == 5 }.take(20).map { it.text })
            silence(9_000)
            sayAll(script.sentences(400), pauseAfterMs = 1_500)
        }.cues
        // Whoever goes back to an episode that was not opened yet has its words already, from comparing a later one with them.
        for (isSaved in listOf(false, true)) {
            val store = RecapSubtitleStore(folder.newFolder())
            if (isSaved) store.save("tt0000001", 1, 5, RecapEpisodeText.from(lines))
            val engine = RecapSkipEngine(store) { _, _, episode ->
                when (episode) {
                    5 -> lines
                    4 -> before.also { delay(300) }
                    else -> null
                }
            }
            val updates = ArrayList<RecapSkipEngine.Update>()

            engine.run(RecapSkipEngine.Request("tt0000001", 1, 5, source(RecapTestVideo.build(lines)))) { updates.add(it) }

            assertFalse("the previews are still searched for", updates.first().complete)
            assertEquals(1, updates.first().earlierEpisodes)
            assertEquals(RecapSegmentKind.RECAP, updates.first().segments.single().kind)
            assertTrue(updates.last().complete)
            assertEquals(updates.first().segments.single(), updates.last().segments.first())
        }
    }

    @Test
    fun `the other episodes of a season tell how long its recaps are`() = runBlocking {
        val script = RecapTestScript(35)
        val episode = RecapTestEpisode()
        episode.say("Previously on the show")
        val first = episode.montage(script.sentences(40)).last()
        episode.silence(20_000)
        val second = episode.montage(script.sentences(16)).last()
        episode.silence(20_000)
        episode.sayAll(script.sentences(300), pauseAfterMs = 1_500)
        val video = RecapTestVideo.build(episode.cues)

        /** Where the recap ends when those of three other episodes, of the season and show given, are that long. */
        suspend fun lastWordMs(othersEndMs: Long, showId: String, season: Int): Long {
            val store = RecapSubtitleStore(folder.newFolder())
            val recap = RecapSegment(
                startMs = 0L, endMs = othersEndMs + 5_000, kind = RecapSegmentKind.RECAP, matchedLines = 30, judgedLines = 32,
                talk = RecapSegment.Talk(0L, 1_000L, othersEndMs, othersEndMs + 20_000),
            )
            // One that was on after this episode counts as well.
            for (other in listOf(1, 2, 8)) store.saveFound(showId, season, other, RecapFoundParts(listOf(recap), 1, 500, OpeningHabits.OTHERS.version))
            val updates = ArrayList<RecapSkipEngine.Update>()
            RecapSkipEngine(store) { _, _, _ -> null }
                .run(RecapSkipEngine.Request("tt0000001", 4, 5, source(video))) { updates.add(it) }
            assertEquals("told right the first time", updates.first().segments.first().talk, updates.last().segments.first().talk)
            return updates.last().segments.first().talk!!.lastWordMs
        }

        assertEquals(first.endMs, lastWordMs(first.endMs, "tt0000001", season = 4))
        assertEquals(second.endMs, lastWordMs(second.endMs, "tt0000001", season = 4))
        assertEquals("another season", first.endMs, lastWordMs(second.endMs, "tt0000001", season = 3))
        assertEquals("another show", first.endMs, lastWordMs(second.endMs, "tt0000002", season = 4))
    }

    /** Opens with a trailer behind its [firstLines]. Some of what is said in it is said again later on, and all of it was said in the episode [before]. */
    private class WithTrailer(firstLines: List<String> = emptyList()) {
        private val script = RecapTestScript(65)
        private val scenes = script.sentences(400)
        private val trailer = List(64) { if (it % 5 == 4) scenes[40 + it * 5] else script.sentence() }
        val before = RecapTestEpisode().apply { sayAll(script.sentences(100) + trailer + script.sentences(100), pauseAfterMs = 1_500) }.cues
        val lines = RecapTestEpisode().apply {
            montage(firstLines + trailer)
            silence(14_000)
            sayAll(scenes, pauseAfterMs = 1_500)
        }.cues
        val lastWordMs = lines[firstLines.size + 63].endMs

        fun request(
            season: Int,
            episode: Int,
            video: ByteRangeSource,
            title: String? = null,
            isPlaying: Boolean = true,
            onLikelyEnd: (Long) -> Unit = {},
        ) = RecapSkipEngine.Request(
            "tt0000001", season, episode, video, fileName = "Show.S03E01.mkv", showName = RecapTestScript.MEASURED_NAME, episodeTitle = title,
            durationMs = { RecapTestVideo.lengthMs(lines) }, isPlaying = isPlaying, onLikelyEnd = onLikelyEnd,
        )
    }

    @Test
    fun `a trailer that a season opens with is shown, whatever is known of it from before`() = runBlocking {
        val episode = WithTrailer()
        val name = RecapTestScript.MEASURED_NAME
        for (season in listOf(1, 3)) for (isSlow in listOf(true, false)) for (isCardKnown in listOf(true, false)) {
            val directory = folder.newFolder()
            val store = RecapSubtitleStore(directory)
            val engine = RecapSkipEngine(store) { _, _, _ -> null }
            val video = server(isSlow)(source(RecapTestVideo.build(episode.lines)))
            val request = episode.request(season, 1, video, onLikelyEnd = { fail("the player goes to $it") })
            val mark = RecapVideoMark(RecapTestVideo.lengthMs(episode.lines), RecapVideoMark.hashOf(request.fileName))
            if (isCardKnown) store.saveSeen("tt0000001", season, 1, mark, SeenEdges(emptyList(), emptyMap(), emptySet(), behindCardMs = 150_000))
            assertNull(engine.known("tt0000001", season, 1, name))
            assertFalse(engine.canOpenWithRecap("tt0000001", season, 1, name))
            val updates = ArrayList<RecapSkipEngine.Update>()

            assertTrue(engine.run(request) { updates += it })

            assertTrue(updates.last().complete)
            for (update in updates) assertEquals(emptyList<Pair<Long, Long>>() to false, update.planned() to update.isCardAwaited)
            // An update of the app finds the parts again, without the video.
            for (isUpdated in listOf(false, true)) {
                if (isUpdated) directory.walk().filter { it.extension == "parts" }.toList().also { assertEquals(1, it.size) }.forEach { it.delete() }
                assertTrue(engine.isReady("tt0000001", season, 1, name))
                assertEquals(emptyList<Pair<Long, Long>>(), engine.known("tt0000001", season, 1, name)?.planned())
            }
        }
    }

    @Test
    fun `a trailer that a reunion opens with is shown as well, whether its title or its first lines tell that it is one`() = runBlocking {
        val name = RecapTestScript.MEASURED_NAME
        val yesOrNo = listOf(true, false)
        for (isNamed in yesOrNo) for (isTold in yesOrNo) for (isAnnounced in yesOrNo) for (isSlow in yesOrNo) {
            val what = "$isNamed $isTold $isAnnounced $isSlow"
            // Without a word about it, it looks like a recap: its lines were said in the episode before as well.
            val episode = WithTrailer(
                listOf(if (isAnnounced) "Previously on the show" else "Good evening to all of you", if (isTold) "Welcome to the tell all" else "Welcome"),
            )
            val directory = folder.newFolder()
            val engine = RecapSkipEngine(RecapSubtitleStore(directory)) { _, _, number -> episode.before.takeIf { number == 13 } }
            val updates = ArrayList<RecapSkipEngine.Update>()
            fun request() = episode.request(
                3, 14, server(isSlow)(source(RecapTestVideo.build(episode.lines))), title = if (isNamed) "Tell All, Part 1" else "A Day at the Beach",
                onLikelyEnd = { if (isNamed) fail("the player goes to $it") },
            )

            assertTrue(engine.run(request()) { updates += it })

            val hasRecap = isAnnounced || !isNamed && !isTold
            assertTrue(what, updates.last().complete)
            if (!hasRecap) for (update in updates) assertEquals(what, emptyList<Pair<Long, Long>>() to false, update.planned() to update.isCardAwaited)
            val planned = updates.last().planned()
            assertEquals(what, listOf(episode.lastWordMs).filter { hasRecap }, updates.last().segments.map { it.talk!!.lastWordMs })
            // It is the same the next time. After an update of the app its words are all there is to go by.
            for (isUpdated in if (isTold || !isNamed) yesOrNo.reversed() else listOf(false)) {
                if (isUpdated) directory.walk().filter { it.extension == "parts" }.toList().also { assertEquals(1, it.size) }.forEach { it.delete() }
                engine.isReady("tt0000001", 3, 14, name)
                assertEquals(what, planned, engine.known("tt0000001", 3, 14, name)!!.planned())
                engine.run(request()) { assertEquals(what, planned, it.planned()) }
            }
        }
    }

    @Test
    fun `nobody waits for a recap once the first lines have shown that there is none`() = runBlocking {
        for ((title, secondLine) in listOf("Tell All" to "Welcome", "A Day at the Beach" to "Welcome to the tell all")) for (isSlow in listOf(true, false)) {
            val episode = WithTrailer(listOf("Good evening to all of you", secondLine))
            val firstLines = episode.lines.take(6).map { it.text }
            val video = source(RecapTestVideo.build(episode.lines))
            val isTold = CompletableDeferred<Unit>()
            val updates = ArrayList<RecapSkipEngine.Update>()
            // Nothing but a line is asked for in such small pieces. All but the first ones have to wait, and so does the episode before.
            val server = ByteRangeSource { start, length ->
                val bytes = video.read(start, length)
                if (length < 4_096 && bytes != null && firstLines.none { it in bytes.decodeToString() }) withTimeoutOrNull(5_000) { isTold.await() }
                bytes
            }
            val engine = RecapSkipEngine(RecapSubtitleStore(folder.newFolder())) { _, _, number ->
                withTimeoutOrNull(5_000) { isTold.await() }
                episode.before.takeIf { number == 13 }
            }

            engine.run(episode.request(3, 14, server(isSlow)(server), title)) { updates += it; isTold.complete(Unit) }

            val first = updates.first()
            assertTrue("$title: ${first.text.lineCount} lines", first.text.lineCount in 2..6)
            for (update in updates) assertEquals(emptyList<Pair<Long, Long>>() to false, update.planned() to update.isCardAwaited)
            assertTrue(updates.last().complete)
        }
    }

    @Test
    fun `a reunion and a season that are read ahead open with their trailer`() = runBlocking {
        val episode = WithTrailer()
        val firstNewMs = (episode.lastWordMs + 6_300) * 24 / 1_001 * 1_001 / 24
        val pictures = List(24 * 170) { index ->
            val timeMs = index * 1_001L / 24
            val bytes = when {
                index % 48 == 0 -> 9_000
                timeMs < episode.lastWordMs + 1_000 -> 2_000 + index % 7 * 100
                timeMs < firstNewMs -> 300 + index % 5 * 10
                timeMs == firstNewMs -> 8_000
                else -> 2_000 + index % 7 * 100
            }
            RecapTestVideo.Picture(timeMs, bytes, isKey = index % 48 == 0)
        }
        val video = source(RecapTestVideo.build(episode.lines, pictures = pictures))
        for ((number, title, planned) in listOf(Triple(14, "A Day at the Beach", listOf(0L to firstNewMs)), Triple(14, "Tell All", emptyList()), Triple(1, "A Day at the Beach", emptyList()))) {
            val engine = RecapSkipEngine(RecapSubtitleStore(folder.newFolder())) { _, _, it -> episode.before.takeIf { _ -> it == 13 } }

            engine.run(episode.request(3, number, video, title = title, isPlaying = false)) {}

            assertTrue(engine.isReady("tt0000001", 3, number, RecapTestScript.MEASURED_NAME))
            assertEquals("E$number, $title", planned, engine.known("tt0000001", 3, number, RecapTestScript.MEASURED_NAME)?.planned())
        }
    }

    @Test
    fun `a recap that nobody knew of is known once the viewer has gone past it`() = runBlocking {
        val script = RecapTestScript(36)
        val episode = RecapTestEpisode()
        val recap = episode.montage(script.sentences(38))
        episode.silence(9_000)
        val scenes = episode.sayAll(script.sentences(300), pauseAfterMs = 1_500)
        val video = RecapTestVideo.build(episode.cues)
        val store = RecapSubtitleStore(folder.newFolder("store"))
        val engine = RecapSkipEngine(store) { _, _, _ -> null }
        val updates = ArrayList<RecapSkipEngine.Update>()
        val lengthMs = RecapTestVideo.lengthMs(episode.cues)
        val request = RecapSkipEngine.Request("tt0000001", 1, 5, source(video), fileName = "Show.S01E05.mkv", durationMs = { lengthMs })
        engine.run(request) { updates.add(it) }
        assertTrue(updates.last().complete)
        assertEquals(emptyList<RecapSegment>(), updates.last().segments)
        assertTrue(updates.last().canMissRecap)

        store.saveWord("tt0000001", 1, 5, ViewerWord(WentOn(scenes.first().startMs + 5_000, wentBack = false)))
        val found = engine.findAgain("tt0000001", 1, 5, showName = null)!!

        assertEquals(updates.last().text.lineCount, found.lineCount)
        assertEquals(recap.last().endMs, found.segments.single().talk!!.lastWordMs)
        // The next time it is there from the start.
        updates.clear()
        engine.run(request) { updates.add(it) }
        assertEquals(List(updates.size) { found.segments }, updates.map { it.segments })

        // The episode before would have told of a recap.
        store.save("tt0000001", 1, 4, RecapTestEpisode().apply { sayAll(script.sentences(300)) }.text())
        assertEquals(emptyList<RecapSegment>(), engine.findAgain("tt0000001", 1, 5, showName = null)!!.segments)
    }

    @Test
    fun `what the viewer tells counts for words that are still being read`() = runBlocking {
        val script = RecapTestScript(37)
        val episode = RecapTestEpisode()
        val recap = episode.montage(script.sentences(38))
        episode.silence(9_000)
        val scenes = episode.sayAll(script.sentences(400), pauseAfterMs = 1_500)
        val store = RecapSubtitleStore(folder.newFolder("store"))
        val updates = ArrayList<RecapSkipEngine.Update>()

        RecapSkipEngine(store) { _, _, _ -> null }.run(RecapSkipEngine.Request("tt0000001", 1, 5, source(RecapTestVideo.build(episode.cues)))) {
            if (updates.isEmpty()) store.saveWord("tt0000001", 1, 5, ViewerWord(WentOn(scenes.first().startMs + 5_000, wentBack = false)))
            updates.add(it)
        }

        assertFalse(updates.first().complete)
        assertEquals(emptyList<RecapSegment>(), updates.first().segments)
        assertEquals(recap.last().endMs, updates.last().segments.single().talk!!.lastWordMs)
    }

    @Test
    fun `a slow server only has to tell a few lines before the recap is known`() = runBlocking {
        val script = RecapTestScript(34)
        val before = RecapTestEpisode().apply { sayAll(script.sentences(300), pauseAfterMs = 1_500) }
        val lines = RecapTestEpisode().apply {
            say("Previously on the show", pauseAfterMs = 700)
            montage(before.cues.filterIndexed { index, _ -> index % 6 == 5 }.take(45).map { it.text })
            silence(14_000)
            sayAll(script.sentences(400), pauseAfterMs = 1_500)
        }.cues
        val store = RecapSubtitleStore(folder.newFolder("store"))
        store.save("tt0000001", 1, 4, before.text())
        val video = SlowUntilKnown(source(RecapTestVideo.build(lines)))
        val engine = RecapSkipEngine(store) { _, _, _ -> null }
        val updates = ArrayList<RecapSkipEngine.Update>()

        engine.run(RecapSkipEngine.Request("tt0000001", 1, 5, video)) {
            video.isKnown()
            updates.add(it)
        }

        val firstLines = lines.count { it.startMs < 4 * 60_000L }
        assertTrue("${video.answersUntilKnown} answers for $firstLines lines", video.answersUntilKnown * 2 < firstLines)
        assertEquals(RecapSegmentKind.RECAP, updates.first().segments.single().kind)
        assertEquals(1, updates.first().earlierEpisodes)
        assertTrue(updates.last().complete)
        assertEquals(updates.last().segments.first().talk, updates.first().segments.single().talk)
        assertEquals(updates.last().segments.first().endMs, updates.first().segments.single().endMs)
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

        // The video's subtitles cannot be read as text here (as with picture subtitles), but their
        // timing is known, and it shows the download belongs to a different cut.
        engine.run(
            RecapSkipEngine.Request(
                "tt0000001", 1, 5, video = null,
                otherTrackTimelines = { listOf(LongArray(ownTrack.size) { ownTrack[it].startMs }) },
            ),
            ::assertNothingIsFound,
        )

        assertNull("times that belong to another cut are of no use", store.load("tt0000001", 1, 5))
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
    fun `a slow server gets as long as the player has to wait for it`() = runBlocking {
        val video = source(resource("sample-subtitles.mkv"))
        val slow = ByteRangeSource { start, length ->
            if (start == 0L) delay(600)
            video.read(start, length)
        }
        val engine = RecapSkipEngine(RecapSubtitleStore(folder.newFolder("store")), openPatienceMs = 200) { _, _, _ -> null }
        val updates = ArrayList<RecapSkipEngine.Update>()
        var isOnScreen = false
        launch {
            delay(700)
            isOnScreen = true
        }

        engine.run(RecapSkipEngine.Request("tt0000001", 1, 5, slow, isOnScreen = { isOnScreen })) { updates.add(it) }

        assertEquals(RecapSkipEngine.TextSource.VIDEO_TRACK, updates.last().source)
    }

    @Test
    fun `an episode that is read ahead gets more time`() = runBlocking {
        val video = source(resource("sample-subtitles.mkv"))
        val slow = ByteRangeSource { start, length ->
            if (start == 0L) delay(600)
            video.read(start, length)
        }
        val store = RecapSubtitleStore(folder.newFolder("store"))
        val engine = RecapSkipEngine(store, openPatienceMs = 200) { _, _, _ -> null }

        assertTrue(engine.run(RecapSkipEngine.Request("tt0000001", 1, 5, slow, isPlaying = false)) {})

        assertEquals(sampleCues.size, store.load("tt0000001", 1, 5)?.lineCount)
    }

    @Test
    fun `a server that does not answer is not waited for once the video plays`() = runBlocking {
        val silent = ByteRangeSource { _, _ -> delay(30_000).let { null } }
        val engine = RecapSkipEngine(RecapSubtitleStore(folder.newFolder("store")), openPatienceMs = 200) { _, _, episode ->
            if (episode == 5) sampleCues else null
        }
        val updates = ArrayList<RecapSkipEngine.Update>()
        val startedAt = System.nanoTime()

        engine.run(
            RecapSkipEngine.Request("tt0000001", 1, 5, silent, durationMs = { sampleCues.last().endMs + 30_000 })
        ) { updates.add(it) }

        assertEquals(RecapSkipEngine.TextSource.DOWNLOAD, updates.last().source)
        assertTrue((System.nanoTime() - startedAt) / 1_000_000 < 5_000)
    }

    @Test
    fun `the log is told which subtitles were found`() = runBlocking {
        val notes = ArrayList<String>()
        val engine = RecapSkipEngine(RecapSubtitleStore(folder.newFolder("store"))) { _, _, _ -> null }

        engine.run(
            RecapSkipEngine.Request("tt0000001", 1, 5, source(resource("sample-subtitles.mkv")), note = { notes.add(it) })
        ) {}
        engine.run(RecapSkipEngine.Request("tt0000001", 1, 6, video = null, note = { notes.add(it) }), ::assertNothingIsFound)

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

        val firstWords = cues.count { it.startMs < 4 * 60_000L }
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
    fun `the parts of an episode opened again are known before anything is read`() = runBlocking {
        val episode = episodeWithPreviews()
        val video = RecapTestVideo.build(episode.cues)
        val lengthMs = RecapTestVideo.lengthMs(episode.cues)
        val store = RecapSubtitleStore(folder.newFolder("store"))
        val engine = RecapSkipEngine(store) { _, _, _ -> null }
        val first = ArrayList<RecapSkipEngine.Update>()
        engine.run(RecapSkipEngine.Request("tt0000001", 1, 5, source(video), fileName = "Show.S01E05.mkv")) { first.add(it) }
        val seen = SeenEdges(listOf(BlackScreen(100_000, 102_000)), emptyMap(), emptySet())
        store.saveSeen("tt0000001", 1, 5, RecapVideoMark(lengthMs + 1, RecapVideoMark.hashOf("Show.S01E05.mkv")), seen)

        // Before the player knows anything about the video but its name.
        val reads = IntArray(1)
        var opened = false
        val updates = ArrayList<RecapSkipEngine.Update>()
        val done = engine.run(
            RecapSkipEngine.Request(
                "tt0000001", 1, 5, source(video, reads), fileName = "show.s01e05.mkv",
                durationMs = { if (opened) lengthMs else 0L }, isOnScreen = { opened },
            )
        ) {
            if (updates.isEmpty()) assertFalse(opened)
            opened = true
            updates.add(it)
        }

        assertTrue(done)
        assertEquals(0, reads[0])
        assertEquals(episode.previews.size, updates.first().segments.size)
        assertEquals(listOf(false, true), updates.map { it.complete })
        for (update in updates) {
            assertEquals(first.last().segments, update.segments)
            assertEquals(100_000L, update.seenBefore?.blacks?.single()?.fromMs)
        }
        assertNull(first.last().seenBefore)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `saved parts stay for as long as the player waits for its video`() {
        val episode = episodeWithPreviews()
        val video = RecapTestVideo.build(episode.cues)
        val engine = RecapSkipEngine(RecapSubtitleStore(folder.newFolder("store"))) { _, _, _ -> null }
        val reads = IntArray(1)
        val updates = ArrayList<RecapSkipEngine.Update>()
        runBlocking {
            engine.run(RecapSkipEngine.Request("tt0000001", 1, 5, source(video), fileName = "Show.S01E05.mkv")) {}
        }

        // Some add-ons need most of a minute before they send anything.
        val openedAfterMs = 53_000L
        runTest {
            engine.run(
                RecapSkipEngine.Request(
                    "tt0000001", 1, 5, source(video, reads), fileName = "Show.S01E05.mkv",
                    durationMs = { if (currentTime > openedAfterMs) RecapTestVideo.lengthMs(episode.cues) else 0L },
                    isOnScreen = { currentTime > openedAfterMs },
                )
            ) { updates.add(it) }
        }

        assertEquals(0, reads[0])
        assertEquals(listOf(false, true), updates.map { it.complete })
        for (update in updates) assertEquals(episode.previews.size, update.segments.size)
    }

    @Test
    fun `saved parts wait for the length of a video with another name`() = runBlocking {
        val episode = episodeWithPreviews()
        val video = RecapTestVideo.build(episode.cues)
        val engine = RecapSkipEngine(RecapSubtitleStore(folder.newFolder("store"))) { _, _, _ -> null }
        engine.run(RecapSkipEngine.Request("tt0000001", 1, 5, source(video), fileName = "Show.S01E05.mkv")) {}

        val sameMs = RecapTestVideo.lengthMs(episode.cues)
        for ((fileName, lengthMs) in listOf("Second.mkv" to sameMs, "Third.mkv" to sameMs + 1_000)) {
            val reads = IntArray(1)
            var looks = 0
            val updates = ArrayList<RecapSkipEngine.Update>()
            engine.run(
                RecapSkipEngine.Request(
                    "tt0000001", 1, 5, source(video, reads), fileName = fileName,
                    durationMs = { if (++looks > 3) lengthMs else 0L },
                )
            ) { updates.add(it) }

            assertTrue("after $looks looks", looks > 3)
            // Only the index, in case the length does not fit, and none of the words.
            assertTrue("${reads[0]} reads", reads[0] <= 4)
            assertEquals(RecapSkipEngine.TextSource.SAVED, updates.last().source)
            assertEquals(episode.previews.size, updates.first().segments.size)
        }
    }

    @Test
    fun `another file of the same length is known by its name the second time`() = runBlocking {
        val episode = episodeWithPreviews()
        val video = RecapTestVideo.build(episode.cues)
        val lengthMs = RecapTestVideo.lengthMs(episode.cues)
        val store = RecapSubtitleStore(folder.newFolder("store"))
        val engine = RecapSkipEngine(store) { _, _, _ -> null }
        engine.run(RecapSkipEngine.Request("tt0000001", 1, 5, source(video), fileName = "First.mkv")) {}
        val seen = SeenEdges(listOf(BlackScreen(100_000, 102_000)), emptyMap(), emptySet())
        store.saveSeen("tt0000001", 1, 5, RecapVideoMark(lengthMs, RecapVideoMark.hashOf("First.mkv")), seen)

        val promises = ArrayList<Pair<Long, Int>>()
        val looksBeforeTold = List(2) {
            var looks = 0
            var before = -1
            engine.run(
                RecapSkipEngine.Request(
                    "tt0000001", 1, 5, source(video), fileName = "Second.mkv",
                    durationMs = { if (++looks > 3) lengthMs else 0L },
                    onKnownForLength = { length, known ->
                        assertEquals(0, looks)
                        promises.add(length to known.segments.size)
                    },
                )
            ) { update ->
                if (before < 0) before = looks
                assertEquals(episode.previews.size, update.segments.size)
                // What the pictures of the first file showed goes for this one too.
                assertEquals(100_000L, update.seenBefore?.blacks?.single()?.fromMs)
            }
            before
        }

        assertTrue("after ${looksBeforeTold[0]} looks", looksBeforeTold[0] > 3)
        assertEquals(0, looksBeforeTold[1])
        // The first time it is told right away for which length the parts are known.
        assertEquals(episode.previews.size, promises.single().second)
        assertEquals(lengthMs.toDouble(), promises.single().first.toDouble(), 1.0)
    }

    @Test
    fun `parts known by the name are taken back when it is another video`() = runBlocking {
        val episode = episodeWithPreviews()
        val moved = episode.cues.map { it.copy(startMs = it.startMs + 21_700, endMs = it.endMs + 21_700) }
        for (title in listOf("A Day at the Beach", "The Reunion")) {
            val store = RecapSubtitleStore(folder.newFolder())
            val engine = RecapSkipEngine(store) { _, _, _ -> null }
            fun request(cues: List<RecapCue>) = RecapSkipEngine.Request(
                "tt0000001", 1, 5, source(RecapTestVideo.build(cues)), fileName = "episode.mkv", episodeTitle = title,
                durationMs = { RecapTestVideo.lengthMs(cues) },
            )
            engine.run(request(episode.cues)) {}
            val video = checkNotNull(store.load("tt0000001", 1, 5)?.video)
            store.saveSeen("tt0000001", 1, 5, video, SeenEdges(listOf(BlackScreen(100_000, 102_000)), emptyMap(), emptySet()))

            val updates = ArrayList<RecapSkipEngine.Update>()
            engine.run(request(moved)) { updates.add(it) }

            assertEquals(episode.previews.size, updates[0].segments.size)
            assertNotNull(updates[0].seenBefore)
            assertTrue(updates[1].segments.isEmpty())
            // It can still have a recap that nobody knows of.
            assertEquals(title != "The Reunion", updates[1].canMissRecap)
            assertTrue(updates.drop(1).all { it.seenBefore == null })
            assertEquals(RecapSkipEngine.TextSource.VIDEO_TRACK, updates.last().source)
            assertEquals(updates[0].segments.map { it.startMs + 21_700 }, updates.last().segments.map { it.startMs })
        }
    }

    @Test
    fun `a link that leads to another video than the player's changes nothing`() = runBlocking {
        val episode = episodeWithPreviews()
        val store = RecapSubtitleStore(folder.newFolder("store"))
        // The player can take longer to open its video than this search.
        for (looksBefore in listOf(0, 12)) {
            var looks = 0
            val updates = ArrayList<RecapSkipEngine.Update>()
            val done = RecapSkipEngine(store) { _, _, _ -> episode.cues }.run(
                RecapSkipEngine.Request(
                    "tt0000001", 1, 5, source(RecapTestVideo.build(episode.cues)), fileName = "Show.S01E05.mkv",
                    durationMs = { if (++looks > looksBefore) RecapTestVideo.lengthMs(episode.cues) + 240_000 else 0L },
                    isOnScreen = { false },
                )
            ) { updates.add(it) }

            assertFalse(done)
            assertTrue(updates.isEmpty())
            assertNull(store.load("tt0000001", 1, 5))
        }
    }

    @Test
    fun `an episode read ahead is known at once when it is played`() = runBlocking {
        val episode = episodeWithPreviews()
        val video = RecapTestVideo.build(episode.cues)
        val engine = RecapSkipEngine(RecapSubtitleStore(folder.newFolder("store"))) { _, _, _ -> null }
        var readWithoutRoom = 0
        var hasRoom = false
        val ahead = ByteRangeSource { start, length ->
            if (!hasRoom) readWithoutRoom++
            source(video).read(start, length)
        }
        val early = ArrayList<RecapSkipEngine.Update>()

        val done = engine.run(
            RecapSkipEngine.Request(
                "tt0000001", 1, 6, ahead, fileName = "Show.S01E06.mkv", isPlaying = false,
                playbackFirst = PlaybackFirst { hasRoom.also { hasRoom = true } },
            )
        ) { early.add(it) }
        val reads = IntArray(1)
        val updates = ArrayList<RecapSkipEngine.Update>()
        engine.run(
            RecapSkipEngine.Request(
                "tt0000001", 1, 6, source(video, reads), fileName = "Show.S01E06.mkv",
                durationMs = { RecapTestVideo.lengthMs(episode.cues) },
            )
        ) { updates.add(it) }

        assertTrue(done)
        assertTrue("nothing is reported about an episode that is not playing", early.isEmpty())
        assertTrue("$readWithoutRoom reads while the player needed the connection", readWithoutRoom < 10)
        assertEquals("nothing is read from the video that is playing", 0, reads[0])
        assertEquals(listOf(false, true), updates.map { it.complete })
        for (update in updates) assertEquals(episode.previews.size, update.segments.size)
    }

    @Test
    fun `an episode read ahead opens with the first picture after its recap`() = runBlocking {
        val script = RecapTestScript(33)
        val before = RecapTestEpisode().apply { sayAll(script.sentences(300), pauseAfterMs = 1_500) }.cues
        val lines = RecapTestEpisode().apply {
            say("Previously on the show", pauseAfterMs = 700)
            montage(before.filterIndexed { index, _ -> index % 12 == 5 }.take(20).map { it.text })
            silence(9_000)
            sayAll(script.sentences(400), pauseAfterMs = 1_500)
        }.cues
        val lastWordMs = lines[20].endMs
        // The title card stands still, and the scene behind it does not.
        val firstNewMs = (lastWordMs + 6_300) * 24 / 1_001 * 1_001 / 24
        val pictures = List(24 * 120) { index ->
            val timeMs = index * 1_001L / 24
            val bytes = when {
                index % 48 == 0 -> 9_000
                timeMs < lastWordMs + 1_000 -> 2_000 + index % 7 * 100
                timeMs < firstNewMs -> 300 + index % 5 * 10
                timeMs == firstNewMs -> 8_000
                else -> 2_000 + index % 7 * 100
            }
            RecapTestVideo.Picture(timeMs, bytes, isKey = index % 48 == 0)
        }
        val video = RecapTestVideo.build(lines, pictures = pictures)
        val store = RecapSubtitleStore(folder.newFolder("store"))
        val engine = RecapSkipEngine(store) { _, _, number -> if (number == 4) before else null }
        suspend fun readAhead(name: String, bytes: ByteArray, reads: IntArray = IntArray(1)) = engine.run(
            RecapSkipEngine.Request("tt0000001", 1, 5, source(bytes, reads), fileName = name, isPlaying = false)
        ) { throw AssertionError("nothing is reported about an episode that is not playing") }
        suspend fun opensAt(name: String): Long {
            var openedAtMs = -1L
            engine.run(
                RecapSkipEngine.Request(
                    "tt0000001", 1, 5, source(video), fileName = name, durationMs = { RecapTestVideo.lengthMs(lines) },
                )
            ) { update ->
                if (openedAtMs < 0L) openedAtMs = PartPlanner(seenBefore = update.seenBefore)
                    .plan(update.segments, { null }, VideoPictureLog(), positionMs = 0L).first().endMs
            }
            return openedAtMs
        }

        assertFalse(engine.isReady("tt0000001", 1, 5))
        assertNull(engine.known("tt0000001", 1, 5, null))
        assertTrue(readAhead("Show.S01E05.mkv", video))
        assertTrue(engine.isReady("tt0000001", 1, 5))
        assertEquals(firstNewMs, opensAt("Show.S01E05.mkv"))
        val known = engine.known("tt0000001", 1, 5, null)!!
        val start = PartPlanner(seenBefore = known.seenBefore).plan(known.segments, { null }, VideoPictureLog(), positionMs = 0L).first()
        assertEquals("known before it is opened", firstNewMs, start.endMs)

        // Another release with the same words has the same pictures.
        assertEquals(firstNewMs, opensAt("Show.S01E05.Other.mkv"))

        // Words that were read by an earlier version still have to be looked at.
        val text = checkNotNull(store.load("tt0000001", 1, 5))
        folder.root.walk().filter { it.extension == "parts" || it.extension == "edges" }.forEach { it.delete() }
        assertFalse(engine.isReady("tt0000001", 1, 5))
        assertNotNull("its parts are known from now on", store.loadFound("tt0000001", 1, 5, text, OpeningHabits.OTHERS))
        assertTrue(readAhead("Show.S01E05.Other.mkv", video))
        assertTrue(engine.isReady("tt0000001", 1, 5))
        assertEquals(firstNewMs, opensAt("Show.S01E05.Other.mkv"))
    }

    @Test
    fun `an episode read ahead is looked at even if its file has no subtitles`() = runBlocking {
        val script = RecapTestScript(33)
        val before = RecapTestEpisode().apply { sayAll(script.sentences(300), pauseAfterMs = 1_500) }.cues
        val lines = RecapTestEpisode().apply {
            say("Previously on the show", pauseAfterMs = 700)
            montage(before.filterIndexed { index, _ -> index % 12 == 5 }.take(20).map { it.text })
            silence(9_000)
            sayAll(script.sentences(400), pauseAfterMs = 1_500)
        }.cues
        val firstNewMs = (lines[20].endMs + 6_300) * 24 / 1_001 * 1_001 / 24
        val pictures = List(24 * 120) { index ->
            val timeMs = index * 1_001L / 24
            RecapTestVideo.Picture(timeMs, if (index % 48 == 0) 9_000 else if (timeMs == firstNewMs) 8_000 else 2_000, isKey = index % 48 == 0)
        }
        suspend fun endOfRecap(lengthMs: Long): Long? {
            val store = RecapSubtitleStore(folder.newFolder())
            val engine = RecapSkipEngine(store) { _, _, number -> if (number == 4) before else if (number == 5) lines else null }
            val video = RecapTestVideo.build(pictures = pictures, lengthMs = lengthMs)
            engine.run(RecapSkipEngine.Request("tt0000001", 1, 5, source(video), fileName = "Show.S01E05.mkv", isPlaying = false)) {}
            val text = store.load("tt0000001", 1, 5) ?: return null
            return store.loadSeen("tt0000001", 1, 5, text.video!!)?.ends?.values?.single()
        }

        assertEquals(firstNewMs, endOfRecap(lengthMs = RecapTestVideo.lengthMs(lines)))
        // Those words belong to a longer video than this one.
        assertNull(endOfRecap(lengthMs = RecapTestVideo.lengthMs(lines) / 2))
    }

    /** What the video of an episode shows, with a title card before the first new scene. */
    private class CardFilm(
        cardMs: Long,
        firstNewMs: Long,
        /** Key pictures are six seconds apart, and none shows the card. */
        isWide: Boolean,
        card: TitleCard = TitleCard.KNOWN.first(),
        /** The index of the file has only every second key picture. */
        isIndexThin: Boolean = false,
    ) {
        private val keysApart = if (isWide) 144 else 48
        private val firstKey = if (isWide) (firstNewMs * 24 / 1_001 - 80).toInt() % keysApart else 0
        val pictures = List(24 * 260) { index ->
            val timeMs = index * 1_001L / 24
            val isKey = index % keysApart == firstKey
            val bytes = when {
                isKey -> 9_000
                timeMs in cardMs until firstNewMs -> 300 + index % 5 * 10
                timeMs == firstNewMs -> 8_000
                else -> 2_000 + index % 7 * 100
            }
            RecapTestVideo.Picture(timeMs, bytes, isKey, isListed = !isIndexThin || index / keysApart % 2 == 0)
        }
        private val film = LookFilm().apply {
            scene(untilMs = cardMs, place = 1)
            // Its letters take a while to get to their places.
            if (isWide) scene(untilMs = firstNewMs - 2_700, place = 3)
            card(untilMs = firstNewMs, card)
            scene(untilMs = 260_000, place = 2)
        }

        /** The key pictures that were looked at, in that order, and those behind which all was. */
        val lookedAt = ArrayList<Long>()
        val lookedCloserFrom = ArrayList<Long>()

        fun looksOf(keys: Map<Long, ByteArray>): List<PictureLook> {
            lookedAt += keys.keys
            return film.looks(keys.keys.min()..keys.keys.max()).filter { it.timeMs in keys }
        }

        fun lookThrough(group: List<MatroskaSubtitleTextReader.StoredPicture>, onLook: (PictureLook) -> Boolean) {
            assertTrue(group[0].isKey && group.drop(1).none { it.isKey })
            val times = group.map { it.timeMs }
            lookedCloserFrom += times[0]
            film.looks(times.first()..times.last()).filter { it.timeMs in times }.takeWhile(onLook)
        }
    }

    /** An episode with a title card in it, whose file has no subtitles unless there are [words]. */
    private inner class Silent(
        val cardMs: Long,
        lengthMs: Long? = null,
        isWide: Boolean = false,
        isIndexThin: Boolean = false,
        words: List<RecapCue>? = null,
    ) {
        val firstNewMs = (cardMs + 5_300) * 24 / 1_001 * 1_001 / 24
        val film = CardFilm(cardMs, firstNewMs, isWide, isIndexThin = isIndexThin)
        private val file = RecapTestVideo.build(*listOfNotNull(words).toTypedArray(), pictures = film.pictures, lengthMs = lengthMs ?: 2_600_000)
        val source: ByteRangeSource get() = source(file)
        var isWaitedFor = false

        fun request(
            episode: Int = 5,
            positionMs: Long = 0,
            isExpected: Boolean = false,
            cards: TitleCards = TitleCards(if (isExpected) listOf(TitleCards.Seen(1, 3, TitleCard.KNOWN.first())) else emptyList(), season = 1, episode),
            server: (video: ByteRangeSource) -> ByteRangeSource = { it },
            title: String? = null,
            beforeReading: suspend () -> Unit = {},
            beforeLooks: suspend () -> Unit = {},
            onLookingCloser: () -> Unit = {},
        ) = RecapSkipEngine.Request(
            "tt0000001", 1, episode, source(file).let { file -> server(ByteRangeSource { start, length -> beforeReading(); file.read(start, length) }) },
            fileName = "Show.S01E0$episode.mkv", episodeTitle = title, positionMs = { positionMs },
            onReadingBeginning = { isWaitedFor = true },
            cards = cards,
            looksOf = { _, keys -> beforeLooks(); film.looksOf(keys) },
            lookThrough = { _, group, onLook -> onLookingCloser(); film.lookThrough(group, onLook) },
        )
    }

    @Test
    fun `without any words the title card tells of the recap`() = runBlocking {
        for (cardMs in listOf(60_000L, 118_000L, 201_000L)) for (isExpected in listOf(true, false)) for (isSlow in listOf(false, true)) {
            val episode = Silent(cardMs)
            val updates = ArrayList<RecapSkipEngine.Update>()
            val engine = RecapSkipEngine(RecapSubtitleStore(folder.newFolder())) { _, _, _ -> null }

            // It is worth trying again to get the words.
            assertFalse(engine.run(episode.request(isExpected = isExpected, server = server(isSlow))) { updates += it })

            val update = updates.last()
            assertEquals(RecapSkipEngine.TextSource.NONE, update.source)
            assertEquals(episode.firstNewMs, update.seenBefore?.behindCardMs)
            // Where none has to come, the start does not wait until the last picture has been looked at.
            val early = updates.dropLast(1).filter { it.cardSeenMs == null }
            assertTrue("${early.size} updates before", early.size <= if (isExpected) 0 else 1)
            early.forEach(::assertNothingIsFound)
            val planned = PartPlanner(seenBefore = update.seenBefore)
                .plan(update.segments, update.previewEndingAt, VideoPictureLog(), positionMs = 0, canMissRecap = update.canMissRecap)
            assertEquals(listOf(0L to episode.firstNewMs), planned.map { it.startMs to it.endMs })
            // It is looked for where most recaps end first, and the start waits for it only where one has to come.
            val usualEndMs = OpeningHabits.OTHERS.usualMs.toLong()
            assertTrue("$cardMs: ${episode.film.lookedAt.first()}", episode.film.lookedAt.first() in usualEndMs - 15_000..usualEndMs + 15_000)
            assertEquals(isExpected, episode.isWaitedFor)
        }
        for (request in listOf(Silent(118_000).request(episode = 1), Silent(118_000).request(positionMs = 100_000))) {
            RecapSkipEngine(RecapSubtitleStore(folder.newFolder())) { _, _, _ -> null }.run(request, ::assertNothingIsFound)
        }
    }

    @Test
    fun `the title card of a reunion without any words can stand behind a trailer`() = runBlocking {
        for (title in listOf("A Day at the Beach", "Tell All, Part 1")) for (isExpected in listOf(true, false)) for (isSlow in listOf(false, true)) {
            val episode = Silent(118_000)
            val store = RecapSubtitleStore(folder.newFolder())
            val engine = RecapSkipEngine(store) { _, _, _ -> null }
            val planned = listOf(0L to episode.firstNewMs).filter { title != "Tell All, Part 1" }
            suspend fun assertPlanned() {
                val updates = ArrayList<RecapSkipEngine.Update>()
                engine.run(episode.request(isExpected = isExpected, server = server(isSlow), title = title)) { updates += it }
                assertEquals(title, planned, updates.last().planned())
                if (planned.isEmpty()) for (update in updates) assertEquals(title, planned, update.planned())
            }

            assertPlanned()

            assertEquals(title, planned, engine.known("tt0000001", 1, 5, showName = null)?.planned().orEmpty())
            // Nobody has to look for it there, and wait for that.
            assertEquals(title, planned.isEmpty(), episode.film.lookedAt.isEmpty())
            // It is the same when the words are asked for again, and with a card that was kept by an older version.
            assertPlanned()
            store.saveSeen("tt0000001", 1, 5, RecapVideoMark(2_600_000, RecapVideoMark.hashOf("Show.S01E05.mkv")), SeenEdges(emptyList(), emptyMap(), emptySet(), behindCardMs = episode.firstNewMs))
            assertPlanned()
        }
    }

    private fun assertNothingIsFound(update: RecapSkipEngine.Update) {
        assertEquals(RecapSkipEngine.TextSource.NONE, update.source)
        assertEquals(emptyList<RecapSegment>(), update.segments)
        assertNull(update.seenBefore?.behindCardMs)
        assertFalse("nothing is left to wait for", update.isCardAwaited)
    }

    @Test
    fun `an episode whose recap nothing can tell of does not have the viewer wait for that`() = runBlocking {
        val told = CompletableDeferred<Unit>()
        val engine = RecapSkipEngine(RecapSubtitleStore(folder.newFolder())) { _, _, number ->
            // The words of earlier episodes are of no use without those of this one.
            if (number < 5) told.await()
            null
        }
        val episode = Silent(cardMs = 118_000)

        val done = engine.run(episode.request(cards = TitleCards(season = 1, episode = 5, known = emptyList()))) {
            assertNothingIsFound(it)
            assertTrue("once", told.complete(Unit))
        }

        assertFalse(done)
        assertTrue(told.isCompleted)
        assertTrue("no card is known, so none is looked for", episode.film.lookedAt.isEmpty())
    }

    @Test
    fun `pictures that show no title card are not looked at again in the next attempt`() = runBlocking {
        val episode = Silent(cardMs = 118_000)
        val cards = TitleCards(season = 1, episode = 5, known = listOf(TitleCard.KNOWN.last()))
        val engine = RecapSkipEngine(RecapSubtitleStore(folder.newFolder())) { _, _, _ -> null }

        engine.run(episode.request(cards = cards), ::assertNothingIsFound)
        val lookedAt = episode.film.lookedAt.toList()
        engine.run(episode.request(cards = cards), ::assertNothingIsFound)

        assertTrue("${lookedAt.size} pictures", lookedAt.size > 20)
        assertEquals(lookedAt, episode.film.lookedAt.toList())
    }

    @Test
    fun `without any words the title card is told as soon as it is seen, whatever is known of the episode before`() = runBlocking {
        val before = RecapTestEpisode().apply { sayAll(RecapTestScript(32).sentences(300), pauseAfterMs = 1_500) }.cues
        for (isBeforeKnown in listOf(true, false)) {
            val episode = Silent(cardMs = 118_000)
            val engine = RecapSkipEngine(RecapSubtitleStore(folder.newFolder())) { _, _, number -> before.takeIf { number == 4 && isBeforeKnown } }
            val isCardTold = CompletableDeferred<Unit>()
            val updates = ArrayList<RecapSkipEngine.Update>()
            val request = episode.request(isExpected = true, server = server(isSlow = true), beforeLooks = {
                // The first picture behind it is still looked for then.
                if (episode.film.lookedAt.any { it in episode.cardMs until episode.firstNewMs }) withTimeoutOrNull(5_000) { isCardTold.await() }
            })

            engine.run(request) { updates += it; if (it.cardSeenMs != null) isCardTold.complete(Unit) }

            assertTrue(updates.first().isCardAwaited)
            assertTrue(updates.first().planned().single().second in episode.cardMs until episode.firstNewMs)
            assertEquals(listOf(0L to episode.firstNewMs), updates.last().planned())
        }
    }

    @Test
    fun `a title card that was found without any words is not looked for again`() = runBlocking {
        for (isBetweenKeyPictures in listOf(false, true)) {
            val episode = Silent(cardMs = 118_000, isWide = isBetweenKeyPictures)
            val engine = RecapSkipEngine(RecapSubtitleStore(folder.newFolder())) { _, _, _ -> null }
            engine.run(episode.request(isExpected = true)) {}
            val lookedAt = episode.film.lookedAt.size
            val updates = ArrayList<RecapSkipEngine.Update>()

            engine.run(episode.request(isExpected = true)) { updates += it }

            assertEquals(episode.firstNewMs, updates.single().seenBefore?.behindCardMs)
            assertTrue(lookedAt > 0)
            assertEquals(lookedAt, episode.film.lookedAt.size)
        }
    }

    @Test
    fun `the start waits for a recap only where one of the episodes before had one`() = runBlocking {
        val store = RecapSubtitleStore(folder.newFolder("store"))
        val words = HashMap<Int, List<RecapCue>>()
        val engine = RecapSkipEngine(store) { _, _, number -> words[number] }
        suspend fun canOpenWithRecap() = engine.canOpenWithRecap("tt0000001", 1, 12, "The Show")
        suspend fun open(episode: Int, hasCard: Boolean = false) {
            val known = if (hasCard) TitleCard.KNOWN.first() else TitleCard.KNOWN.last()
            engine.run(Silent(cardMs = 118_000).request(episode, cards = TitleCards(season = 1, episode = episode, known = listOf(known)))) {}
        }
        assertTrue("nothing is known about the show yet", canOpenWithRecap())

        open(episode = 1)
        assertTrue("the first episode of a season tells nothing about the others", canOpenWithRecap())
        open(episode = 2)
        assertFalse(canOpenWithRecap())
        open(episode = 3, hasCard = true)
        assertTrue("one was found all the same", canOpenWithRecap())
        for (episode in 4..10) open(episode)
        assertTrue(canOpenWithRecap())
        open(episode = 11)
        assertFalse("that was long ago", canOpenWithRecap())
    }

    @Test
    fun `where all episodes have a recap the start waits for it, but not in the first one of a season`() = runBlocking {
        val engine = RecapSkipEngine(RecapSubtitleStore(folder.newFolder("store"))) { _, _, _ -> null }
        for (name in listOf(RecapTestScript.MEASURED_NAME, "The Show")) {
            for ((season, episode) in listOf(1 to 2, 3 to 14, 0 to 1)) assertTrue(engine.canOpenWithRecap("tt0000001", season, episode, name))
            for (season in listOf(1, 3)) assertFalse(engine.canOpenWithRecap("tt0000001", season, 1, name))
        }
    }

    @Test
    fun `of a stream that cannot be read in pieces it counts once the player has its length`() = runBlocking {
        val store = RecapSubtitleStore(folder.newFolder("store"))
        val engine = RecapSkipEngine(store) { _, _, _ -> null }
        var lengthMs = 0L
        launch {
            delay(200)
            lengthMs = 2_600_000
        }

        engine.run(
            RecapSkipEngine.Request("tt0000001", 1, 5, video = null, durationMs = { lengthMs }, isOnScreen = { lengthMs > 0 }),
            ::assertNothingIsFound,
        )

        assertEquals(false, store.hadRecaps("tt0000001"))
    }

    @Test
    fun `words without a recap tell that there is none, if they can be compared with the episode before`() = runBlocking {
        val script = RecapTestScript(61)
        val first = RecapTestEpisode().apply { sayAll(script.sentences(300)) }.cues
        val withoutRecap = RecapTestEpisode().apply { sayAll(script.sentences(300)) }.cues
        val withRecap = RecapTestEpisode().apply {
            say("Previously on the show")
            montage(withoutRecap.subList(40, 70).map { it.text })
            silence(9_000)
            sayAll(script.sentences(300))
        }.cues
        for (isEpisodeBeforeKnown in listOf(true, false)) {
            val store = RecapSubtitleStore(folder.newFolder())
            val words = mapOf(2 to withoutRecap, 3 to withRecap) + if (isEpisodeBeforeKnown) mapOf(1 to first) else emptyMap()
            val engine = RecapSkipEngine(store) { _, _, number -> words[number] }

            assertTrue(engine.run(RecapSkipEngine.Request("tt0000001", 1, 2, video = null)) {})
            assertEquals(if (isEpisodeBeforeKnown) false else null, store.hadRecaps("tt0000001"))
            assertTrue(engine.run(RecapSkipEngine.Request("tt0000001", 1, 3, video = null, isPlaying = false)) {})
            assertEquals("known before it is opened", true, store.hadRecaps("tt0000001"))
        }
    }

    @Test
    fun `what nobody waits for leaves the connection to the player`() = runBlocking {
        val cues = longEpisode()
        for (isAwaited in listOf(true, false)) {
            val waits = java.util.concurrent.atomic.AtomicInteger()
            val file = source(RecapTestVideo.build(cues))
            val request = RecapSkipEngine.Request(
                "tt0000001", 1, 5, file, isAwaited = isAwaited, isOnScreen = { true },
                playbackFirst = PlaybackFirst { waits.incrementAndGet(); true },
            )
            var waitsBeforeWords = -1

            RecapSkipEngine(RecapSubtitleStore(folder.newFolder())) { _, _, _ -> null }.run(request) {
                if (waitsBeforeWords < 0) waitsBeforeWords = waits.get()
            }

            assertEquals(isAwaited, waitsBeforeWords == 0)
        }
    }

    @Test
    fun `the title card can be in a key picture that the index of the file does not have`() = runBlocking {
        for (cardMs in listOf(116_000L, 118_000L)) {
            val episode = Silent(cardMs, isIndexThin = true)
            val updates = ArrayList<RecapSkipEngine.Update>()

            RecapSkipEngine(RecapSubtitleStore(folder.newFolder())) { _, _, _ -> null }.run(episode.request()) { updates += it }

            assertEquals(episode.firstNewMs, updates.single().seenBefore?.behindCardMs)
        }
    }

    @Test
    fun `words that arrive while a title card is looked for are used as well`() = runBlocking {
        val script = RecapTestScript(33)
        val before = RecapTestEpisode().apply { sayAll(script.sentences(300), pauseAfterMs = 1_500) }.cues
        val lines = RecapTestEpisode().apply {
            say("Previously on the show", pauseAfterMs = 700)
            montage(before.filterIndexed { index, _ -> index % 12 == 5 }.take(20).map { it.text })
            silence(9_000)
            sayAll(script.sentences(400), pauseAfterMs = 1_500)
        }.cues
        for (isCardFirst in listOf(true, false)) {
            val episode = Silent(cardMs = lines[20].endMs + 2_000, lengthMs = RecapTestVideo.lengthMs(lines))
            val updates = ArrayList<RecapSkipEngine.Update>()
            val haveCard = CompletableDeferred<Unit>()
            val haveWords = CompletableDeferred<Unit>()
            val engine = RecapSkipEngine(RecapSubtitleStore(folder.newFolder())) { _, _, number ->
                if (number == 5 && isCardFirst) haveCard.await()
                if (number == 4) before else if (number == 5) lines else null
            }

            assertTrue(
                engine.run(episode.request(beforeLooks = { if (!isCardFirst) haveWords.await() })) {
                    updates += it
                    (if (it.source == RecapSkipEngine.TextSource.NONE) haveCard else haveWords).complete(Unit)
                }
            )

            assertEquals(isCardFirst, updates.first().source == RecapSkipEngine.TextSource.NONE)
            assertEquals(RecapSkipEngine.TextSource.DOWNLOAD, updates.last().source)
            assertEquals(RecapSegmentKind.RECAP, updates.last().segments.first().kind)
            // What the card has shown is still known when the words come, and it is told again after them.
            assertEquals(episode.firstNewMs, updates.last().seenBefore?.behindCardMs)
        }
    }

    @Test
    fun `a title card tells of a recap that the words do not show`() = runBlocking {
        val script = RecapTestScript(33)
        val before = RecapTestEpisode().apply { sayAll(script.sentences(300), pauseAfterMs = 1_500) }.cues
        val yesOrNo = listOf(true, false)
        for (isReunion in yesOrNo) for (isInPause in yesOrNo) for (isExpected in yesOrNo) for (isEpisodeBeforeKnown in yesOrNo) for (isSlow in yesOrNo) {
            // Nothing of it is said again, neither in this episode nor in the one before.
            val lines = RecapTestEpisode().apply {
                say(if (isReunion) "Welcome to the tell all" else "Welcome", pauseAfterMs = 1_500)
                sayAll(script.sentences(32), pauseAfterMs = 1_500)
                if (isInPause) silence(9_000)
                sayAll(script.sentences(400), pauseAfterMs = 1_500)
            }.cues
            val episode = Silent(cardMs = lines[32].endMs + 2_000, lengthMs = RecapTestVideo.lengthMs(lines))
            val updates = ArrayList<RecapSkipEngine.Update>()
            val haveWords = CompletableDeferred<Unit>()
            val engine = RecapSkipEngine(RecapSubtitleStore(folder.newFolder())) { _, _, number ->
                if (number == 5) lines.also { haveWords.complete(Unit) } else if (number == 4 && isEpisodeBeforeKnown) before else null
            }

            assertTrue(engine.run(episode.request(isExpected = isExpected, server = server(isSlow), beforeReading = haveWords::await)) { updates += it })

            // The words are right when they had something to go by. A card between words is only looked for when it has to come.
            val isFound = !isReunion && !isEpisodeBeforeKnown && (isInPause || isExpected)
            val what = "$isReunion $isInPause $isExpected $isEpisodeBeforeKnown $isSlow"
            assertEquals(what, if (isFound) listOf(0L to episode.firstNewMs) else emptyList(), updates.last().planned())
            assertFalse(what, updates.last().isCardAwaited)
            // The start waits for what is found soon, so that nobody gets to see the recap before that.
            if (isFound && isInPause) for (update in updates) assertTrue(what, update.isCardAwaited || update.planned().isNotEmpty())
        }
    }

    @Test
    fun `a title card is kept for the next time unless the words tell that there is no recap`() = runBlocking {
        val script = RecapTestScript(38)
        val before = RecapTestEpisode().apply { sayAll(script.sentences(300), pauseAfterMs = 1_500) }.cues
        for (isEpisodeBeforeKnown in listOf(true, false)) for (isReunion in listOf(true, false)) for (isSlow in listOf(true, false)) {
            val lines = RecapTestEpisode().apply {
                say(if (isReunion) "Welcome to the tell all" else "Welcome", pauseAfterMs = 1_500)
                sayAll(script.sentences(32), pauseAfterMs = 1_500)
                silence(9_000)
                sayAll(script.sentences(400), pauseAfterMs = 1_500)
            }.cues
            val episode = Silent(cardMs = lines[32].endMs + 2_000, lengthMs = RecapTestVideo.lengthMs(lines), words = lines)
            val store = RecapSubtitleStore(folder.newFolder())
            val engine = RecapSkipEngine(store) { _, _, number -> before.takeIf { number == 4 && isEpisodeBeforeKnown } }
            val updates = ArrayList<RecapSkipEngine.Update>()
            var firstAskedAt: Long? = null
            val request = episode.request(isExpected = true, server = { video ->
                object : ByteRangeSource {
                    override fun isSlowToAnswer() = isSlow

                    override suspend fun read(start: Long, length: Int): ByteArray? {
                        // Nothing but a line is asked for in such small pieces. All of them wait until the card has been found.
                        if (length < 4_096) {
                            val now = System.nanoTime() / 1_000_000
                            delay((firstAskedAt ?: now.also { firstAskedAt = it }) + 500 - now)
                        }
                        return video.read(start, length)
                    }
                }
            })

            assertTrue(engine.run(request) { updates += it })

            val what = "$isEpisodeBeforeKnown $isReunion $isSlow"
            val isOfRecap = !isEpisodeBeforeKnown && !isReunion
            assertEquals(what, listOf(0L to episode.firstNewMs).filter { isOfRecap }, updates.last().planned())
            assertEquals(what, episode.firstNewMs.takeIf { isOfRecap }, store.loadCard("tt0000001", 1, 5)?.second?.behindCardMs)
            assertEquals(what, updates.last().planned(), engine.known("tt0000001", 1, 5, showName = null)!!.planned())
        }
    }

    @Test
    fun `words that show no recap do not end the wait for a title card`() = runBlocking {
        val script = RecapTestScript(33)
        for (isExpected in listOf(true, false)) for (guesses in listOf(0, 8, 24)) for (isSlow in listOf(false, true)) {
            val lines = RecapTestEpisode().apply {
                sayAll(script.sentences(15), pauseAfterMs = 1_500)
                silence(9_000)
                sayAll(script.sentences(400), pauseAfterMs = 1_500)
            }.cues
            val episode = Silent(cardMs = lines[14].endMs + 2_000, lengthMs = RecapTestVideo.lengthMs(lines))
            val updates = ArrayList<RecapSkipEngine.Update>()
            val haveGuessed = CompletableDeferred<Unit>()
            val isTold = CompletableDeferred<Unit>()
            val engine = RecapSkipEngine(RecapSubtitleStore(folder.newFolder())) { _, _, number ->
                if (number == 5) lines.also { haveGuessed.await() } else null
            }

            // They arrive when some pictures were looked at already, where other recaps end.
            val request = episode.request(isExpected = isExpected, server = server(isSlow), beforeLooks = {
                if (episode.film.lookedAt.size >= guesses) {
                    haveGuessed.complete(Unit)
                    isTold.await()
                }
            })
            assertTrue(engine.run(request) { updates += it; isTold.complete(Unit) })

            assertTrue("$guesses", updates.first().isCardAwaited && updates.first().planned().isEmpty())
            assertEquals(listOf(0L to episode.firstNewMs), updates.last().planned())
            assertFalse(updates.last().isCardAwaited)
        }
    }

    private fun RecapSkipEngine.Update.planned(): List<Pair<Long, Long>> = PartPlanner(seenBefore = seenBefore)
        .plan(segments, previewEndingAt, VideoPictureLog(), positionMs = 0, canMissRecap = canMissRecap, cardSeenMs = cardSeenMs)
        .map { it.startMs to it.endMs }

    /** An episode with words of its own and a title card behind its recap, some of which cannot be told from new scenes. */
    private inner class WithCard(
        unknownLines: Int,
        isInPause: Boolean = true,
        /** Key pictures are six seconds apart, and none shows the card. */
        isWide: Boolean = false,
        /** Nobody talks for a while where the words have the end of the recap, too. */
        hasOtherPause: Boolean = false,
        card: TitleCard = TitleCard.KNOWN.first(),
    ) {
        private val script = RecapTestScript(33)
        val before = RecapTestEpisode().apply { sayAll(script.sentences(300), pauseAfterMs = 1_500) }.cues
        private val lines = RecapTestEpisode().apply {
            say("Previously on the show", pauseAfterMs = 700)
            montage(before.filterIndexed { index, _ -> index % 12 == 5 }.take(20).map { it.text })
            silence(if (hasOtherPause) 9_000 else 3_000)
            if (unknownLines > 0) sayAll(script.sentences(unknownLines), pauseAfterMs = 1_500)
            if (isInPause) silence(9_000)
            sayAll(script.sentences(400), pauseAfterMs = 1_500)
        }.cues
        val lastWordMs = lines[20 + unknownLines].endMs
        val cardMs = lastWordMs + 2_000
        val firstNewMs = (lastWordMs + 7_300) * 24 / 1_001 * 1_001 / 24
        val film = CardFilm(cardMs, firstNewMs, isWide, card)
        private val file = RecapTestVideo.build(lines, pictures = film.pictures)
        val notes = ArrayList<String>()

        fun request(
            isPlaying: Boolean,
            isExpected: Boolean,
            fileName: String = "Show.S01E05.mkv",
            showName: String? = null,
            server: (video: ByteRangeSource) -> ByteRangeSource = { it },
            onLikelyEnd: (Long) -> Unit = {},
            beforeReading: suspend () -> Unit = {},
            beforeLooks: suspend () -> Unit = {},
            beforeLookingCloser: suspend () -> Unit = {},
        ) = RecapSkipEngine.Request(
            "tt0000001", 1, 5, source(file).let { file -> server(ByteRangeSource { start, length -> beforeReading(); file.read(start, length) }) },
            fileName = fileName, showName = showName, durationMs = { RecapTestVideo.lengthMs(lines) }, isPlaying = isPlaying,
            onLikelyEnd = onLikelyEnd,
            cards = TitleCards(if (isExpected) listOf(TitleCards.Seen(1, 3, TitleCard.KNOWN.first())) else emptyList(), season = 1, episode = 5),
            looksOf = { _, keys -> beforeLooks(); film.looksOf(keys) },
            lookThrough = { _, group, onLook -> beforeLookingCloser(); film.lookThrough(group, onLook) },
            note = notes::add,
        )
    }

    @Test
    fun `an episode read ahead opens behind its title card, wherever the words have the end of the recap`() = runBlocking {
        // Scenes of episodes that nobody knows look new, in the recap as well.
        for (unknown in listOf(0, 12)) for (isInPause in listOf(true, false)) for (isExpected in listOf(true, false)) {
            val episode = WithCard(unknown, isInPause)
            val store = RecapSubtitleStore(folder.newFolder())
            val engine = RecapSkipEngine(store) { _, _, number -> if (number == 4) episode.before else null }
            val request = episode.request(isPlaying = false, isExpected)

            engine.run(request) {}

            assertTrue(engine.isReady("tt0000001", 1, 5))
            val video = store.load("tt0000001", 1, 5)!!.video!!
            val found = store.loadSeen("tt0000001", 1, 5, video)!!.behindCardMs
            // Without a reason to expect a card, it is not looked for where somebody talks.
            val isFound = isInPause || isExpected
            assertEquals("${episode.notes}", if (isFound) episode.firstNewMs else null, found)
            if (found != null) assertTrue(TitleCard.KNOWN.first().isIn(request.cards.ofThisEpisode!!.card))
        }
    }

    @Test
    fun `an episode opens behind its title card before all of its words have been read ahead`() = runBlocking {
        val episode = WithCard(unknownLines = 0)
        val store = RecapSubtitleStore(folder.newFolder())
        val engine = RecapSkipEngine(store) { _, _, number -> if (number == 4) episode.before else null }
        fun card() = store.loadCard("tt0000001", 1, 5)?.second?.behindCardMs

        // The viewer goes on to it as soon as that is known.
        val ahead = launch { engine.run(episode.request(isPlaying = false, isExpected = true, beforeReading = { if (card() != null) awaitCancellation() })) {} }
        while (card() == null) delay(5)
        ahead.cancelAndJoin()

        assertNull("not all of its words were read", store.load("tt0000001", 1, 5))
        assertFalse(engine.isReady("tt0000001", 1, 5))
        assertEquals(listOf(0L to episode.firstNewMs), engine.known("tt0000001", 1, 5, null)?.planned())
        val updates = ArrayList<RecapSkipEngine.Update>()
        val isTold = CompletableDeferred<Unit>()
        val done = engine.run(episode.request(isPlaying = true, isExpected = true, beforeReading = { isTold.await() })) {
            updates += it
            isTold.complete(Unit)
        }

        assertTrue(done)
        for (update in updates) assertEquals(listOf(0L to episode.firstNewMs), update.planned())
        assertFalse("the start waits for nothing", updates.first().isCardAwaited)
        assertTrue(updates.last().complete && updates.last().segments.isNotEmpty())
        assertTrue(engine.isReady("tt0000001", 1, 5))
    }

    @Test
    fun `a title card seen in another video of the same name is taken back, and one of another name does not count`() = runBlocking {
        val episode = WithCard(unknownLines = 0)
        for (isSameName in listOf(true, false)) {
            val store = RecapSubtitleStore(folder.newFolder())
            val engine = RecapSkipEngine(store) { _, _, number -> if (number == 4) episode.before else null }
            val other = RecapVideoMark(lengthMs = 1_234_000, RecapVideoMark.hashOf(if (isSameName) "Show.S01E05.mkv" else "Show.S01E05.Other.mkv"))
            store.saveSeen("tt0000001", 1, 5, other, SeenEdges(emptyList(), emptyMap(), emptySet(), behindCardMs = 99_000))
            val planned = ArrayList<List<Pair<Long, Long>>>()

            assertTrue(engine.run(episode.request(isPlaying = true, isExpected = true)) { planned += it.planned() })

            assertEquals(isSameName, listOf(0L to 99_000L) == planned.first())
            if (isSameName) assertEquals(emptyList<Pair<Long, Long>>(), planned[1])
            assertEquals(listOf(0L to episode.firstNewMs), planned.last())
        }
    }

    @Test
    fun `an episode opens behind its title card, wherever the words have the end of the recap`() = runBlocking {
        for (unknown in listOf(0, 12)) for (isInPause in listOf(true, false)) for (isExpected in listOf(true, false)) for (isSlow in listOf(false, true)) {
            val episode = WithCard(unknown, isInPause)
            val store = RecapSubtitleStore(folder.newFolder())
            val engine = RecapSkipEngine(store) { _, _, number -> if (number == 4) episode.before else null }
            val updates = ArrayList<RecapSkipEngine.Update>()

            assertTrue(engine.run(episode.request(isPlaying = true, isExpected, server = server(isSlow))) { updates += it })

            val what = "$unknown $isInPause $isExpected ${episode.notes}"
            val isFound = isInPause || isExpected
            assertEquals(what, if (isFound) episode.firstNewMs else null, updates.last().seenBefore?.behindCardMs)
            assertEquals(what, isFound, updates.last().planned().first() == 0L to episode.firstNewMs)
            assertFalse(what, updates.last().isCardAwaited)
            if (isInPause) {
                // The words are told at once, and that the card can still tell better.
                for (update in updates) assertTrue(what, update.isCardAwaited || update.seenBefore?.behindCardMs == episode.firstNewMs)
                assertTrue("$what: ${episode.film.lookedAt}", episode.film.lookedAt.size <= 9)
            }
            // It is known when the episode is opened the next time.
            if (isFound) assertEquals(episode.firstNewMs, store.loadSeen("tt0000001", 1, 5, store.load("tt0000001", 1, 5)!!.video!!)?.behindCardMs)
        }
    }

    /** What is done differently where a server takes its time to answer has to lead to the same. */
    private fun server(isSlow: Boolean) = { video: ByteRangeSource ->
        object : ByteRangeSource {
            override fun isSlowToAnswer(): Boolean = isSlow

            override suspend fun read(start: Long, length: Int): ByteArray? = video.read(start, length)
        }
    }

    /**
     * A server that takes its time to answer until it is told that enough is known, and counts how many answers that took.
     * Those take long enough for a slow computer to be done with the ones before. What it is asked for right then does not count.
     */
    private class SlowUntilKnown(private val video: ByteRangeSource) : ByteRangeSource {
        private val questions = java.util.concurrent.atomic.AtomicInteger()
        private val answers = java.util.concurrent.atomic.AtomicInteger()
        @Volatile private var isKnown = false

        var answersUntilKnown = 0
            private set

        fun isKnown() {
            if (!isKnown) answersUntilKnown = answers.get()
            isKnown = true
        }

        override suspend fun read(start: Long, length: Int): ByteArray? {
            // The first ones are about the index.
            if (questions.incrementAndGet() > 3 && !isKnown) delay(500)
            answers.incrementAndGet()
            return video.read(start, length)
        }
    }

    /** A server that takes its time to answer. It has done so for all that it was asked for by the time that nobody asks for more. */
    private class SlowServer(private val video: ByteRangeSource) : ByteRangeSource {
        private val waiting = ArrayList<CompletableDeferred<Unit>>()

        /** How often it has answered. */
        var answers = 0
            private set

        override fun isSlowToAnswer(): Boolean = true

        override suspend fun read(start: Long, length: Int): ByteArray? {
            CompletableDeferred<Unit>().also(waiting::add).await()
            return video.read(start, length)
        }

        suspend fun answer() {
            while (true) {
                val asked = waiting.size
                delay(200)
                if (asked == 0 || waiting.size > asked) continue
                answers++
                val all = ArrayList(waiting)
                waiting.clear()
                for (one in all) one.complete(Unit)
            }
        }
    }

    @Test
    fun `it takes two answers of a slow server to know where a recap ends`() = runBlocking {
        val episode = WithCard(unknownLines = 0)
        val engine = RecapSkipEngine(RecapSubtitleStore(folder.newFolder())) { _, _, number -> if (number == 4) episode.before else null }
        val answersUntil = LinkedHashMap<String, Int>()
        val ends = LinkedHashSet<Long>()
        val isEndKnown = CompletableDeferred<Unit>()
        lateinit var server: SlowServer
        fun isKnown(what: String) {
            answersUntil.putIfAbsent(what, server.answers)
        }

        val request = episode.request(
            isPlaying = true, isExpected = true, showName = RecapTestScript.MEASURED_NAME,
            server = { video -> SlowServer(video).also { server = it } },
            onLikelyEnd = { ends += it; isKnown("the likeliest end") },
        )
        val search = launch {
            engine.run(request) { update ->
                ends += update.planned().first().second
                if (update.cardSeenMs != null) isKnown("the card")
                if (update.seenBefore?.behindCardMs != null) isKnown("the end").also { isEndKnown.complete(Unit) }
            }
        }
        val answering = launch { server.answer() }
        isEndKnown.await()
        search.cancelAndJoin()
        answering.cancelAndJoin()

        val index = answersUntil.getValue("the likeliest end")
        assertEquals(mapOf("the likeliest end" to index, "the card" to index + 1, "the end" to index + 2), answersUntil)
        // Each of these is a better place to begin at than the one before.
        assertEquals(ends.sorted(), ends.toList())
        assertEquals(episode.lastWordMs, ends.first())
        assertEquals(episode.firstNewMs, ends.last())
    }

    @Test
    fun `where the title card stands is told while its end is still looked for, unless the words show that there is no recap`() = runBlocking {
        val script = RecapTestScript(34)
        for ((firstLine, isEpisodeBeforeKnown, hasRecap) in listOf(
            Triple("Previously on the show", true, true), Triple("Welcome", true, false), Triple("Welcome", false, true), Triple("Welcome to the tell all", false, false),
        )) for (isSlow in listOf(true, false)) {
            val before = RecapTestEpisode().apply { sayAll(script.sentences(300), pauseAfterMs = 1_500) }.cues
            // Nothing of it is said in the episode before.
            val lines = RecapTestEpisode().apply {
                say(firstLine, pauseAfterMs = 700)
                sayAll(script.sentences(33), pauseAfterMs = 1_500)
                silence(9_000)
                sayAll(script.sentences(400), pauseAfterMs = 1_500)
            }.cues
            val episode = Silent(cardMs = lines[33].endMs + 2_000, lengthMs = RecapTestVideo.lengthMs(lines), words = lines)
            val engine = RecapSkipEngine(RecapSubtitleStore(folder.newFolder())) { _, _, number -> before.takeIf { number == 4 && isEpisodeBeforeKnown } }
            val firstLines = lines.take(6).map { it.text }
            val isCardTold = CompletableDeferred<Unit>()
            val updates = ArrayList<RecapSkipEngine.Update>()

            val request = episode.request(isExpected = true, server = { video ->
                object : ByteRangeSource {
                    override fun isSlowToAnswer() = isSlow

                    override suspend fun read(start: Long, length: Int): ByteArray? {
                        val bytes = video.read(start, length)
                        // Nothing but a line is asked for in such small pieces. All but the first ones have to wait.
                        if (length < 4_096 && bytes != null && firstLines.none { it in bytes.decodeToString() }) {
                            withTimeoutOrNull(if (hasRecap && isSlow) 10_000 else 300) { isCardTold.await() } ?: isCardTold.complete(Unit)
                        }
                        return bytes
                    }
                }
            })
            engine.run(request) { updates += it; if (it.cardSeenMs != null) isCardTold.complete(Unit) }

            val what = "$firstLine $isEpisodeBeforeKnown $isSlow"
            // On a quick server the end is known a moment later.
            assertEquals(what, isSlow, updates.any { it.cardSeenMs != null })
            if (hasRecap && isSlow) {
                val first = updates.first()
                assertEquals(what, RecapSkipEngine.TextSource.NONE, first.source)
                assertTrue(what, first.isCardAwaited && first.planned().single().second in episode.cardMs until episode.firstNewMs)
            }
            if (!hasRecap) for (update in updates) assertEquals(what, emptyList<Pair<Long, Long>>(), update.planned())
            // It ends up the same on every server.
            assertEquals(what, listOf(0L to episode.firstNewMs).filter { hasRecap }, updates.last().planned())
        }
    }

    @Test
    fun `a title card between two key pictures is found as well`() = runBlocking {
        for (unknown in listOf(0, 12)) for (isExpected in listOf(true, false)) for (isPlaying in listOf(true, false)) for (isSlow in listOf(false, true)) {
            val episode = WithCard(unknown, isWide = true)
            val store = RecapSubtitleStore(folder.newFolder())
            val engine = RecapSkipEngine(store) { _, _, number -> if (number == 4) episode.before else null }
            val updates = ArrayList<RecapSkipEngine.Update>()

            assertTrue(engine.run(episode.request(isPlaying, isExpected, server = server(isSlow))) { updates += it })

            val what = "$unknown $isExpected $isPlaying ${episode.notes}"
            assertEquals(what, episode.firstNewMs, store.loadSeen("tt0000001", 1, 5, store.load("tt0000001", 1, 5)!!.video!!)?.behindCardMs)
            if (isPlaying) assertEquals(what, 0L to episode.firstNewMs, updates.last().planned().first())
            // Of those next to each other, the one that takes the least to store comes first.
            assertEquals(what, 1, episode.film.lookedCloserFrom.size)
        }
    }

    @Test
    fun `the closer look goes first to where little is stored, not to where the words have the end of the recap`() = runBlocking {
        for (isPlaying in listOf(true, false)) {
            val episode = WithCard(unknownLines = 12, isWide = true, hasOtherPause = true)
            val store = RecapSubtitleStore(folder.newFolder())
            val engine = RecapSkipEngine(store) { _, _, number -> if (number == 4) episode.before else null }

            engine.run(episode.request(isPlaying, isExpected = true)) {}

            val what = "$isPlaying ${episode.notes}"
            assertEquals(what, episode.firstNewMs, store.loadSeen("tt0000001", 1, 5, store.load("tt0000001", 1, 5)!!.video!!)?.behindCardMs)
            // The start of an episode waits only for the likeliest place.
            if (!isPlaying) assertEquals(what, 1, episode.film.lookedCloserFrom.size)
        }
    }

    @Test
    fun `without any words a title card between two key pictures is found where little is stored`() = runBlocking {
        for (cardMs in listOf(60_000L, 118_000L, 201_000L)) for (isExpected in listOf(true, false)) {
            val episode = Silent(cardMs, isWide = true)
            val updates = ArrayList<RecapSkipEngine.Update>()
            RecapSkipEngine(RecapSubtitleStore(folder.newFolder())) { _, _, _ -> null }.run(episode.request(isExpected = isExpected)) { updates += it }

            // Without a reason to expect a card, that would be too much work.
            assertEquals(if (isExpected) episode.firstNewMs else null, updates.single().seenBefore?.behindCardMs)
            assertEquals(if (isExpected) 1 else 0, episode.film.lookedCloserFrom.size)
        }
    }

    @Test
    fun `a title card that nobody knows is learned although no key picture shows it`() = runBlocking {
        val newCard = Random(5).let { random -> TitleCard(IntArray(72) { 60 + random.nextInt(120) }) }
        for (isPlaying in listOf(true, false)) {
            val episode = WithCard(unknownLines = 0, isWide = true, card = newCard)
            val engine = RecapSkipEngine(RecapSubtitleStore(folder.newFolder())) { _, _, number -> if (number == 4) episode.before else null }
            val request = episode.request(isPlaying, isExpected = false)

            assertTrue(engine.run(request) { assertNull(it.seenBefore?.behindCardMs) })

            assertTrue("$isPlaying ${episode.notes}", request.cards.ofThisEpisode?.let { newCard.isIn(it.card) } == true)
        }
    }

    @Test
    fun `a TV that is too slow for a closer look is not asked again`() = runBlocking {
        val episode = Silent(cardMs = 118_000, isWide = true)
        var asked = 0
        val request = episode.request(isExpected = true, onLookingCloser = { asked++; error("too slow") })

        RecapSkipEngine(RecapSubtitleStore(folder.newFolder())) { _, _, _ -> null }.run(request) { assertNull(it.seenBefore?.behindCardMs) }

        assertEquals(1, asked)
    }

    @Test
    fun `the start does not wait for a closer look when the words have a recap`() = runBlocking {
        for (isExpected in listOf(true, false)) {
            val episode = WithCard(unknownLines = 0, isWide = true)
            val engine = RecapSkipEngine(RecapSubtitleStore(folder.newFolder())) { _, _, number -> if (number == 4) episode.before else null }
            val updates = ArrayList<RecapSkipEngine.Update>()
            val isStarted = CompletableDeferred<Unit>()

            val request = episode.request(isPlaying = true, isExpected, beforeLookingCloser = isStarted::await)
            assertTrue(engine.run(request) {
                updates += it
                if (!it.isCardAwaited && it.planned().isNotEmpty()) isStarted.complete(Unit)
            })

            assertEquals(0L to episode.firstNewMs, updates.last().planned().first())
            // It does so where the pictures show that the words are wrong and the card has to be somewhere.
            assertEquals(isExpected, updates.any { it.isLookingCloser })
            assertFalse(updates.last().isLookingCloser)
        }
    }

    @Test
    fun `pictures that nothing can look at are not searched any further`() = runBlocking {
        val episode = Silent(cardMs = 120_000)
        val asked = ArrayList<Int>()
        val request = RecapSkipEngine.Request(
            "tt0000001", 1, 5, episode.source, fileName = "Show.S01E05.mkv",
            cards = TitleCards(listOf(TitleCards.Seen(1, 3, TitleCard.KNOWN.first())), season = 1, episode = 5),
            looksOf = { _, keys -> emptyList<PictureLook>().also { asked += keys.size } },
        )

        val store = RecapSubtitleStore(folder.newFolder())
        assertFalse(RecapSkipEngine(store) { _, _, _ -> null }.run(request, ::assertNothingIsFound))

        assertEquals(listOf(4), asked)
        assertNull("nothing was seen, so there can be a recap", store.hadRecaps("tt0000001"))
    }

    @Test
    fun `after an update the parts of the episodes used last are found again`() = runBlocking {
        val video = RecapTestVideo.build(episodeWithPreviews().cues)
        val store = RecapSubtitleStore(folder.newFolder("store"))
        val engine = RecapSkipEngine(store) { _, _, _ -> null }
        for (episode in listOf(5, 6)) engine.run(RecapSkipEngine.Request("tt0000001", 1, episode, source(video), showName = "The Show")) {}
        val saved = folder.root.walk().filter { it.isFile }.toList()
        saved.filter { it.name.startsWith("s1e6.") }.forEach { it.setLastModified(it.lastModified() - 60_000) }
        fun foundIn(episode: Int): String? {
            val text = checkNotNull(store.load("tt0000001", 1, episode, isPlayed = false))
            return store.loadFound("tt0000001", 1, episode, text, OpeningHabits.OTHERS)?.encode()
        }
        val found = listOf(5, 6).map { checkNotNull(foundIn(it)) }

        // As an update does that finds more in the same words.
        saved.filter { it.extension == "parts" }.forEach { it.writeText("recap-parts-1" + it.readText().dropWhile { c -> c != '\t' }) }
        assertNull(foundIn(5))
        engine.renewParts()

        assertEquals(found, listOf(5, 6).map { foundIn(it) })
        assertEquals("looking after them does not count as using them", listOf(5, 6), store.lastUsed(limit = 8).map { it.third })
    }

    @Test
    fun `the parts are found by what the recaps of the show are like, which goes by its name`() = runBlocking {
        val store = RecapSubtitleStore(folder.newFolder("store"))
        val engine = RecapSkipEngine(store) { _, _, _ -> null }
        val text = RecapEpisodeText.from(episodeWithPreviews().cues)
        store.save("tt0000001", 1, 5, text)

        // As long as nobody has told the name, it would be a guess.
        engine.renewParts()
        assertNull(store.loadFound("tt0000001", 1, 5, text, OpeningHabits.OTHERS))

        engine.isReady("tt0000001", 1, 5, "The Show")
        assertNotNull(store.loadFound("tt0000001", 1, 5, text, OpeningHabits.OTHERS))
        assertNull("those of other shows do not count", store.loadFound("tt0000001", 1, 5, text, OpeningHabits.MEASURED))
        assertEquals(emptyMap<Int, RecapFoundParts>(), store.loadFoundInSeason("tt0000001", 1, OpeningHabits.MEASURED))
        assertEquals("The Show", store.loadName("tt0000001"))
        assertEquals(listOf(5), store.loadFoundInSeason("tt0000001", 1, OpeningHabits.OTHERS).keys.toList())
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
