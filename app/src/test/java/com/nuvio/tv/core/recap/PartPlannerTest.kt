package com.nuvio.tv.core.recap

import kotlin.math.abs
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PartPlannerTest {
    private val film = Film()
    private var planner = PartPlanner()
    private val looks = PictureLooks()

    @Test
    fun `the words give the edges until the pictures are there`() {
        val part = preview(beforeEndMs = 60_000, firstWordMs = 66_000, lastWordMs = 90_000, nextMs = 104_000)

        assertEquals(listOf(PlannedPart(part.kind, part.startMs, part.endMs, false, false)), plan(listOf(part)))
        film.scene(until = 58_000)
        assertEquals(part.startMs, plan(listOf(part)).single().startMs)
        assertFalse(plan(listOf(part)).single().canBeLeftOut)
    }

    @Test
    fun `a preview starts at the hard cut and goes on at the first new picture after the black`() {
        film.scene(until = 58_000)
        film.shot(until = 62_000)
        val start = film.shot(until = 65_600)
        film.scene(until = 92_300)
        film.black(2_045)
        val newScene = film.scene(until = 130_000)
        val part = preview(beforeEndMs = 58_000, firstWordMs = 63_500, lastWordMs = 90_000, nextMs = 104_000)

        val planned = plan(listOf(part)).single()

        // The pictures that are stored together with the first one of the preview go as well.
        assertTrue("starts at ${planned.startMs}, not $start", planned.startMs in start - 170..start)
        assertEquals(newScene, planned.endMs)
        assertTrue(planned.canBeLeftOut)
        assertTrue(planned.endsInBlack)
    }

    /** With the sizes of the pictures at real previews, and the times at which they were seen to start. */
    @Test
    fun `finds where real previews start`() {
        assertStartsAt(7_216, REAL_START_2, beforeEndMs = 600, firstWordMs = 9_600)
        // The scene before this one ends with a shot of its own, from 4.25 s on.
        assertStartsAt(7_174, REAL_START_3, beforeEndMs = 2_600, firstWordMs = 7_400)
        assertStartsAt(6_340, REAL_START_4, beforeEndMs = 2_500, firstWordMs = 7_400)
    }

    @Test
    fun `of two cuts close together the first one counts`() {
        film.scene(until = 58_000)
        film.shot(until = 65_600)
        val start = film.shot(until = 65_940)
        film.shot(until = 92_300)
        val part = preview(beforeEndMs = 58_000, firstWordMs = 66_900, lastWordMs = 90_000, nextMs = 104_000)

        val startMs = plan(listOf(part)).single().startMs

        assertTrue("starts at $startMs, not $start", startMs in start - 170..start)
    }

    @Test
    fun `starts with the second shot of a preview when nobody talks in its first one`() {
        // The sizes do not tell that from a scene that ends in silence. It starts at 4.76 s.
        assertStartsAt(8_008, REAL_START_1, beforeEndMs = 0, firstWordMs = 9_400)
    }

    @Test
    fun `what the pictures look like tells better where a preview starts than their sizes`() {
        film.scene(until = 58_000)
        val start = film.shot(until = 62_000)
        film.shot(until = 65_600)
        film.scene(until = 92_300)
        film.black(2_045)
        film.scene(until = 130_000)
        val seen = LookFilm()
        seen.scene(untilMs = 58_000, place = 1)
        seen.shot(untilMs = 62_000, place = 3, camera = 1)
        seen.preview(untilMs = 92_300, place = 3)
        val part = preview(beforeEndMs = 57_000, firstWordMs = 63_500, lastWordMs = 90_000, nextMs = 104_000)

        // As long as not all of them have been looked at, the sizes have to do.
        looks.add(seen, everythingIn = 53_000L..60_000L)
        assertTrue(plan(listOf(part), positionMs = 20_000).single().startMs > start + 1_000)
        assertEquals(listOf(56_000L..64_500L), planner.stretchesToSee(listOf(part)))
        looks.add(seen, everythingIn = 53_000L..67_500L)
        val startMs = plan(listOf(part), positionMs = 20_000).single().startMs
        assertTrue("starts at $startMs, not $start", startMs in start - 170..start)
        assertEquals(1, planner.seen.starts.size)
        assertTrue(planner.stretchesToSee(listOf(part)).isEmpty())
    }

    @Test
    fun `a guess holds until the pictures have been looked at, however late that is`() {
        film.scene(until = 58_000)
        val start = film.shot(until = 62_000)
        film.shot(until = 65_600)
        film.scene(until = 130_000)
        val seen = LookFilm()
        seen.scene(untilMs = 58_000, place = 1)
        seen.shot(untilMs = 62_000, place = 3, camera = 1)
        seen.preview(untilMs = 92_300, place = 3)
        val part = preview(beforeEndMs = 57_000, firstWordMs = 63_500, lastWordMs = 90_000, nextMs = 104_000)

        looks.add(seen, everythingIn = 0L..0L)
        val guess = plan(listOf(part), positionMs = 55_000)
        assertTrue(guess.single().startMs > start + 1_000)
        assertEquals(guess, plan(listOf(part), positionMs = 56_000))
        // The next time it is looked for again.
        assertTrue(planner.seen.starts.isEmpty())
        looks.add(seen, everythingIn = 53_000L..67_500L)
        val startMs = plan(listOf(part), positionMs = 57_000).single().startMs
        assertTrue("starts at $startMs, not $start", startMs in start - 170..start)
    }

    @Test
    fun `a start is judged when the whole preview has been looked at, or at the last moment`() {
        film.scene(until = 58_000)
        val start = film.shot(until = 62_000)
        film.shot(until = 65_600)
        film.scene(until = 130_000)
        val seen = LookFilm()
        seen.scene(untilMs = 58_000, place = 1)
        seen.shot(untilMs = 62_000, place = 3, camera = 1)
        seen.preview(untilMs = 92_300, place = 3)
        val part = preview(beforeEndMs = 57_000, firstWordMs = 63_500, lastWordMs = 90_000, nextMs = 104_000)

        val all = seen.looks(everythingIn = 53_000L..67_500L)
        all.filter { it.timeMs < 74_000 }.forEach { looks.add(it) }
        assertTrue(plan(listOf(part), positionMs = 20_000).single().startMs > start + 1_000)
        val atLast = plan(listOf(part), positionMs = 49_000)
        assertTrue(atLast.single().startMs in start - 170..start)
        assertTrue(planner.seen.starts.isEmpty())
        all.filter { it.timeMs >= 74_000 }.forEach { looks.add(it) }
        assertEquals(atLast, plan(listOf(part), positionMs = 50_000))
        assertEquals(1, planner.seen.starts.size)
    }

    @Test
    fun `the edges stay when the player has moved on`() {
        film.scene(until = 92_300)
        film.black(2_045)
        film.scene(until = 400_000)
        val part = preview(beforeEndMs = 60_000, firstWordMs = 64_800, lastWordMs = 90_000, nextMs = 104_000)

        val before = plan(listOf(part), positionMs = 45_000).single()
        val after = plan(listOf(part), positionMs = 390_000).single()

        assertTrue(before.endsInBlack)
        assertEquals(before.copy(canBeLeftOut = false), after.copy(canBeLeftOut = false))
    }

    @Test
    fun `a part the words only suggest is skipped when the screen goes black after it`() {
        val part = preview(beforeEndMs = 60_000, firstWordMs = 66_000, lastWordMs = 90_000, nextMs = 104_000, isCertain = false)

        film.scene(until = 92_300)
        assertTrue(plan(listOf(part)).isEmpty())
        film.black(2_045)
        film.scene(until = 130_000)
        assertTrue(plan(listOf(part)).single().endsInBlack)
    }

    @Test
    fun `a part the words only suggest is a scene when nothing goes black`() {
        val part = preview(beforeEndMs = 60_000, firstWordMs = 66_000, lastWordMs = 90_000, nextMs = 104_000, isCertain = false)
        film.scene(until = 200_000)

        assertTrue(plan(listOf(part)).isEmpty())
    }

    @Test
    fun `where all previews end in black a part that does not is a scene`() {
        film.scene(until = 24_000)
        val blackMs = film.black(2_045)
        val first = preview(blackMs - 15_000, blackMs - 14_000, blackMs - 2_000, blackMs + 9_000)
        val part = preview(beforeEndMs = 60_000, firstWordMs = 66_000, lastWordMs = 90_000, nextMs = 104_000)
        val recap = part.copy(kind = RecapSegmentKind.RECAP)

        film.scene(until = 100_000)
        planner = PartPlanner(previewsEndInBlack = true)
        assertEquals(2, plan(listOf(first, part)).size)
        film.scene(until = 200_000)
        assertEquals(listOf(true), plan(listOf(first, part)).map { it.endsInBlack })
        // Still so when those pictures are out of sight.
        assertEquals(1, plan(listOf(first, part), positionMs = 190_000).size)
        assertEquals(2, plan(listOf(first, recap)).size)

        // One is not enough for a show that is not known yet.
        planner = PartPlanner()
        assertEquals(2, plan(listOf(first, part)).size)
    }

    @Test
    fun `a release without black screens still has its previews`() {
        film.scene(until = 200_000)
        planner = PartPlanner(previewsEndInBlack = true)
        val part = preview(beforeEndMs = 60_000, firstWordMs = 66_000, lastWordMs = 90_000, nextMs = 104_000)

        assertEquals(listOf(false), plan(listOf(part)).map { it.endsInBlack })
    }

    @Test
    fun `what the pictures showed is known the next time`() {
        val previews = ArrayList<RecapSegment>()
        repeat(3) {
            film.scene(until = film.nextMs + 60_000)
            val blackMs = film.black(2_045)
            previews += preview(blackMs - 25_000, blackMs - 20_000, blackMs - 2_000, blackMs + 9_000)
        }
        val scene = preview(film.nextMs + 20_000, film.nextMs + 25_000, film.nextMs + 45_000, film.nextMs + 55_000)
        film.scene(until = film.nextMs + 80_000)
        plan(previews + scene, positionMs = 30_000)
        val seenBefore = plan(previews + scene, positionMs = film.nextMs - 90_000)
        val video = RecapVideoMark(4_000_000, RecapVideoMark.hashOf("Episode.mkv"))
        val kept = planner.seen.encode(video)

        planner = PartPlanner(seenBefore = SeenEdges.decode(kept, video))
        val planned = planner.plan(previews + scene, NOTHING, VideoPictureLog(), positionMs = 0)

        assertEquals(3, planned.size)
        assertEquals(seenBefore.map { it.copy(canBeLeftOut = false) }, planned)
        assertEquals(kept.lines().toSet(), planner.seen.encode(video).lines().toSet())
        assertNull(SeenEdges.decode(kept, video.copy(lengthMs = 4_020_000)))
        assertNotNull(SeenEdges.decode(kept, video.copy(nameHash = 1)))
    }

    @Test
    fun `learns from an episode that its previews end in black`() {
        val previews = ArrayList<RecapSegment>()
        repeat(3) {
            film.scene(until = film.nextMs + 60_000)
            val blackMs = film.black(2_045)
            previews += preview(blackMs - 25_000, blackMs - 20_000, blackMs - 2_000, blackMs + 9_000)
        }
        val scene = preview(film.nextMs + 20_000, film.nextMs + 25_000, film.nextMs + 45_000, film.nextMs + 55_000)
        film.scene(until = film.nextMs + 80_000)

        plan(previews.take(2) + scene, positionMs = 30_000)
        assertEquals(2, planner.seenToEndInBlack)
        val planned = plan(previews + scene, positionMs = film.nextMs - 90_000)
        assertEquals(3, planner.seenToEndInBlack)
        assertEquals(3, planned.size)
    }

    @Test
    fun `where the screen goes black without a known preview the words are looked at again, once`() {
        film.scene(until = 92_300)
        film.black(2_045)
        val newScene = film.scene(until = 130_000)
        val missed = preview(beforeEndMs = 60_000, firstWordMs = 66_000, lastWordMs = 90_000, nextMs = 104_000)
        val asked = ArrayList<Long>()
        val search = { blackMs: Long -> asked.add(blackMs); missed }

        repeat(3) { assertEquals(newScene, plan(emptyList(), search).single().endMs) }

        assertEquals(1, asked.size)
        assertTrue("asked at $asked", abs(asked.single() - 92_300) < 60)
    }

    @Test
    fun `a preview that was found in part is made whole`() {
        film.scene(until = 92_300)
        film.black(2_045)
        val newScene = film.scene(until = 130_000)
        val partly = preview(beforeEndMs = 60_000, firstWordMs = 66_000, lastWordMs = 78_000, nextMs = 80_000)
        val whole = preview(beforeEndMs = 60_000, firstWordMs = 66_000, lastWordMs = 90_000, nextMs = 104_000)

        val planned = plan(listOf(partly), { whole }).single()

        assertEquals(newScene, planned.endMs)
        assertTrue(planned.startMs in 60_000..66_000)
    }

    @Test
    fun `a dark scene, a short fade and a long black are not breaks`() {
        film.scene(until = 60_000)
        film.black(500)
        film.scene(until = 80_000, share = 0.1)
        film.scene(until = 90_000)
        film.black(9_000)
        film.scene(until = 130_000)

        assertTrue(BlackScreens.find(film.log.between(0, 200_000)).isEmpty())
    }

    @Test
    fun `a black screen counts once everything up to its end has been loaded`() {
        film.scene(until = 92_300)
        film.black(2_045)
        assertTrue(BlackScreens.find(film.log.between(0, 200_000)).isEmpty())
        film.scene(until = 94_600)
        assertTrue(BlackScreens.find(film.log.between(0, 200_000)).isEmpty())
        film.scene(until = 99_000)
        assertEquals(1, BlackScreens.find(film.log.between(0, 200_000)).size)
    }

    @Test
    fun `where key pictures are put at every cut they show the cuts`() {
        val log = VideoPictureLog()
        val random = Random(3)
        val shotsMs = listOf(0L, 3_000L, 5_000L, 9_500L, 18_000L, 22_000L, 30_000L)
        for (i in 0 until 24 * 45) {
            val timeMs = i * 1_001_000L / 24_000L
            val isCut = shotsMs.any { timeMs - it in 0L until 42L }
            // An ordinary one when nothing has been cut for ten seconds.
            val isKey = isCut || timeMs - 40_000 in 0L until 42L
            log.add(timeMs, if (isKey) 90_000 else random.nextInt(5_000, 40_000), isKey)
        }

        val cuts = HardCuts.find(log.between(0, 60_000), 2_000, 44_000).filter { it.strength >= 2f }

        assertEquals(shotsMs.drop(1), cuts.map { it.timeMs / 100 * 100 })
    }

    private fun assertStartsAt(expectedMs: Long, sizes: String, beforeEndMs: Long, firstWordMs: Long) {
        val real = VideoPictureLog()
        storedOrder(sizes.trim().split(Regex("\\s+"))).forEach { (index, size) ->
            val number = size.removePrefix("K")
            val bytes = if (number.endsWith("k")) number.dropLast(1).toInt() * 1_000 else number.toInt()
            real.add(index * 1_001_000L / 24_000L, bytes, isKey = number != size)
        }
        val part = preview(beforeEndMs, firstWordMs, firstWordMs + 20_000, firstWordMs + 30_000)
        val startMs = PartPlanner().plan(listOf(part), NOTHING, real, positionMs = 0).single().startMs
        // The pictures that are stored together with the first one go as well.
        assertTrue("starts at $startMs, not $expectedMs", startMs in expectedMs - 170..expectedMs)
    }

    /** Pictures between two larger ones are stored behind the second of them. */
    private fun storedOrder(sizes: List<String>): List<Pair<Int, String>> {
        val out = ArrayList<Pair<Int, String>>()
        for (group in sizes.withIndex().chunked(4)) {
            val pairs = group.map { it.index to it.value }
            out.add(pairs.last())
            out.addAll(pairs.dropLast(1))
        }
        return out
    }

    private fun plan(
        parts: List<RecapSegment>,
        previewEndingAt: (Long) -> RecapSegment? = NOTHING,
        positionMs: Long = 45_000,
    ) = planner.plan(parts, previewEndingAt, film.log, positionMs, looks.takeIf { it.count > 0 })

    private fun PictureLooks.add(seen: LookFilm, everythingIn: LongRange) = seen.looks(everythingIn).forEach { add(it) }

    private fun preview(beforeEndMs: Long, firstWordMs: Long, lastWordMs: Long, nextMs: Long, isCertain: Boolean = true) =
        RecapSegment(
            startMs = firstWordMs - 1_500,
            endMs = lastWordMs + 6_000,
            kind = RecapSegmentKind.PREVIEW,
            matchedLines = 5,
            judgedLines = 6,
            isCertain = isCertain,
            talk = RecapSegment.Talk(beforeEndMs, firstWordMs, lastWordMs, nextMs),
        )

    /** Picture sizes as they are in a real episode: 24 pictures a second and a key picture every two seconds. */
    private class Film {
        val log = VideoPictureLog()
        private val random = Random(7)
        private var count = 0

        /** Pictures of the group that is being put together. They are stored once it is complete. */
        private val group = ArrayList<Triple<Long, Int, Boolean>>()
        val nextMs: Long get() = count * 1_001_000L / 24_000L

        /** Shots of a few seconds each. Returns the time of the first picture. */
        fun scene(until: Long, share: Double = 1.0): Long {
            val firstMs = nextMs
            while (nextMs < until) shot(until = minOf(until, nextMs + random.nextLong(2_000, 5_000)), share)
            return firstMs
        }

        /** One shot. Its first picture takes much more to store than those before it. */
        fun shot(until: Long, share: Double = 1.0): Long {
            val firstMs = nextMs
            while (nextMs < until) {
                val bytes = when {
                    count % 48 == 0 -> random.nextInt(150_000, 340_000)
                    nextMs == firstMs -> random.nextInt(170_000, 230_000)
                    group.size == 3 -> random.nextInt(50_000, 90_000)
                    else -> random.nextInt(12_000, 45_000)
                }
                add((bytes * share).toInt(), isLast = nextMs == firstMs)
            }
            return firstMs
        }

        fun black(lengthMs: Long): Long {
            val firstMs = nextMs
            while (nextMs < firstMs + lengthMs) {
                add(if (nextMs == firstMs) 3_812 else if (count % 48 == 0) 427 else random.nextInt(69, 86), isLast = nextMs == firstMs)
            }
            return firstMs
        }

        private fun add(bytes: Int, isLast: Boolean) {
            val isKey = count % 48 == 0
            if (isKey) store()
            group.add(Triple(nextMs, bytes, isKey))
            count++
            if (isKey || isLast || group.size == 4) store()
        }

        private fun store() {
            group.lastOrNull()?.let { (timeMs, bytes, isKey) -> log.add(timeMs, bytes, isKey) }
            for ((timeMs, bytes, isKey) in group.dropLast(1)) log.add(timeMs, bytes, isKey)
            group.clear()
        }
    }

    private companion object {
        val NOTHING: (Long) -> RecapSegment? = { null }

        const val REAL_START_1 = """
            71k 29k 43k 29k 75k 29k 40k 28k 70k 29k 40k 29k 69k 27k 42k 28k 76k 33k 45k 33k 67k 34k 49k 38k
            74k 36k 48k 35k 78k 33k 46k 36k 61k 91k 45k 41k 77k K112k 55k 40k 89k 40k 51k 37k 78k 38k 51k 39k
            78k 41k 50k 35k 87k 38k 50k 37k 79k 39k 53k 39k 81k 40k 49k 33k 86k 40k 51k 36k 77k 36k 46k 36k
            78k 39k 48k 32k 84k 33k 46k 34k 71k 34k 48k 36k 71k K119k 42k 30k 84k 30k 39k 30k 69k 31k 42k 32k
            65k 33k 43k 29k 80k 33k 47k 35k 72k 40k 36k 68k 40k 53k 42k 73k 124k 36k 202k 98k 41k 149k 57k 45k
            164k 45k 60k 38k 175k 34k 24k 125k 18k 16k 153k 15k 91k K342k 17k 30k 28k 95k 19k 50k 20k 80k 29k 33k
            19k 96k 21k 52k 38k 105k 16k 21k 18k 57k 18k 24k 19k 53k 21k 29k 21k 54k 22k 31k 24k 56k 22k 33k
            23k 51k 23k 17k 62k 27k 27k 20k 50k 21k 26k 19k 50k K130k 22k 22k 60k 20k 25k 21k 48k 21k 30k 38k
            150k 34k 41k 31k 94k 35k 44k 33k 74k 36k 58k 39k 77k 38k 43k 34k 125k 35k 33k 99k 31k 40k 35k 67k
            39k 50k 37k 70k 43k 49k 50k 82k 44k 52k 45k 78k 58k K172k 47k 56k 125k 32k 43k 33k 83k 25k 42k 28k
        """

        const val REAL_START_2 = """
            34k 76k 31k 36k 82k 31k 38k 35k 70k 29k 42k 31k 69k 34k 30k 51k 28k 32k 25k 53k 28k 43k K143k 28k
            30k 76k 31k 37k 32k 53k 27k 36k 26k 58k 28k 29k 25k 57k 27k 30k 34k 196k 25k 35k 25k 75k 28k 36k
            28k 75k 28k 26k 71k 28k 27k 79k 33k 56k 41k 98k 43k 68k 39k 117k 31k 42k 26k 97k 22k 52k K225k 20k
            21k 87k 16k 21k 45k 205k 29k 43k 30k 91k 33k 38k 31k 104k 38k 47k 38k 66k 43k 66k 69k 58k 64k 49k
            84k 43k 48k 37k 99k 38k 34k 88k 35k 43k 46k 69k 40k 65k 36k 131k 23k 29k 27k 66k 28k 47k K136k 25k
            25k 76k 26k 33k 28k 45k 26k 31k 26k 41k 26k 30k 26k 47k 26k 27k 49k 26k 26k 47k 26k 30k 29k 47k
            25k 33k 26k 45k 26k 31k 27k 48k 26k 30k 29k 43k 28k 34k 28k 44k 29k 37k 29k 79k 29k 44k K150k 25k
            28k 61k 13k 20k 57k 152k 32k 52k 31k 124k 32k 43k 27k 122k 20k 53k 35k 102k 75k 67k 114k 42k 58k 33k
            114k 43k 30k 87k 42k 103k 24k 45k 24k 89k 56k 43k 120k 45k 48k 36k 135k 49k 67k 44k 119k 109k K193k 60k
            75k 55k 143k 59k 72k 59k 123k 34k 39k 29k 69k 34k 31k 77k 44k 38k 79k 49k 32k 152k 18k 23k 18k 113k
            21k 62k 35k 128k 46k 54k 38k 93k 37k 48k 36k 70k 23k 44k 24k 46k 30k 96k 29k 40k 23k 85k K194k 48k
        """

        const val REAL_START_3 = """
            17k 28k 19k 53k 21k 27k 22k 59k 22k 29k 23k 57k 23k 22k 43k 22k 23k 44k 23k 28k 21k 38k 16k 32k
            18k 121k 17k 18k 13k 59k 14k 27k 20k 62k 22k 43k 26k 79k 61k 37k 94k 42k 29k 89k K232k 32k 44k 37k
            79k 29k 49k 28k 69k 30k 33k 24k 79k 21k 27k 24k 80k 21k 31k 20k 106k 139k 48k 69k 55k 110k 67k 60k
            100k 69k 55k 108k 61k 81k 43k 86k 52k 47k 92k 57k 60k 124k 60k 76k 63k 110k 60k 96k K190k 61k 66k 61k
            101k 57k 75k 40k 61k 34k 146k 38k 75k 38k 87k 41k 53k 35k 98k 27k 37k 32k 61k 25k 41k 23k 83k 28k
            27k 26k 65k 16k 20k 22k 46k 18k 35k 21k 47k 25k 28k 19k 74k 17k 24k 20k 55k 35k K187k 25k 32k 29k
            74k 22k 44k 23k 66k 34k 42k 41k 88k 30k 45k 43k 75k 25k 41k 26k 75k 37k 39k 29k 73k 25k 32k 27k
            61k 27k 40k 18k 116k 24k 31k 23k 83k 23k 34k 26k 92k 57k 62k 39k 86k 54k 39k 72k K223k 37k 49k 51k
            112k 34k 63k 35k 88k 55k 53k 42k 122k 41k 54k 56k 80k 31k 66k 35k 92k 47k 53k 51k 107k 36k 47k 40k
            87k 33k 64k 33k 75k 51k 36k 72k 61k 40k 22k 192k 17k 16k 59k 17k 12k 66k 15k 55k K209k 20k 35k 24k
        """

        const val REAL_START_4 = """
            60k 63k 103k 28k 46k 26k 99k 45k 33k 79k K183k 36k 23k 145k 21k 19k 59k 15k 24k 13k 48k 17k 32k 16k
            60k 18k 30k 17k 75k 23k 19k 77k 19k 16k 57k 17k 14k 69k 12k 25k 15k 47k 14k 33k 15k 49k 24k 32k
            21k 72k 21k 17k 53k 22k 22k 70k 25k 43k K180k 23k 20k 65k 21k 18k 54k 20k 19k 57k 22k 20k 69k 20k
            19k 55k 22k 20k 53k 8464 13k 13k 166k 11k 18k 11k 69k 22k 26k 16k 82k 18k 17k 77k 18k 17k 78k 19k
            17k 71k 17k 38k 27k 79k 21k 43k 22k 72k K244k 20k 18k 91k 20k 32k 22k 77k 20k 40k 21k 70k 24k 29k
            19k 86k 18k 27k 23k 67k 19k 41k 19k 88k 26k 33k 24k 91k 24k 33k 21k 78k 18k 35k 18k 64k 22k 32k
            20k 79k 21k 21k 71k 15k 20k 55k 172k 96k K294k 52k 44k 140k 39k 66k 56k 108k 39k 66k 37k 102k 52k 108k
            39k 71k 41k 118k 50k 58k 40k 124k 41k 57k 50k 118k 38k 69k 39k 119k 52k 63k 45k 150k 35k 65k 55k 139k
            42k 72k 42k 121k 54k 58k 44k 134k 40k 84k K251k 36k 34k 114k 38k 52k 43k 101k 38k 66k 36k 101k 49k 54k
            39k 119k 34k 61k 47k 93k 36k 84k 47k 181k 13k 18k 12k 54k 12k 17k 14k 47k 13k 20k 13k 46k 12k 16k
            12k 43k 12k 12k 41k 9082 9041 33k 8772 25k K220k 12k 11k 47k 10k 14k 10k 38k 7241 14k 7337 29k 8356 10k
        """
    }
}
