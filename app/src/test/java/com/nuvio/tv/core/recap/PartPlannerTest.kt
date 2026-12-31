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
    private val film = SizeFilm()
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
        assertEquals(listOf(56_000L..65_500L), planner.stretchesToSee(listOf(part)))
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
        assertTrue(plan(listOf(part), positionMs = 49_000).single().startMs > start + 1_000)
        val atLast = plan(listOf(part), positionMs = 50_000)
        assertTrue(atLast.single().startMs in start - 170..start)
        assertTrue(planner.seen.starts.isEmpty())
        all.filter { it.timeMs >= 74_000 }.forEach { looks.add(it) }
        assertEquals(atLast, plan(listOf(part), positionMs = 51_000))
        assertEquals(1, planner.seen.starts.size)
    }

    @Test
    fun `a start is settled although key pictures are far apart`() {
        film.keyEvery = 240
        film.scene(until = 58_000)
        val start = film.shot(until = 62_000)
        film.scene(until = 130_000)
        val seen = LookFilm()
        seen.scene(untilMs = 58_000, place = 1)
        seen.shot(untilMs = 62_000, place = 3, camera = 1)
        seen.preview(untilMs = 92_300, place = 3)
        val part = preview(beforeEndMs = 57_000, firstWordMs = 63_500, lastWordMs = 79_000, nextMs = 104_000)

        // Nothing but the pictures around the start and one of ten seconds later is looked at.
        val all = seen.looks(everythingIn = 53_000L..65_600L).filter { it.timeMs <= 65_600 }
        all.forEach { looks.add(it) }
        assertTrue(plan(listOf(part), positionMs = 20_000).single().startMs > start + 1_000)
        looks.add(seen.looks(everythingIn = 70_000L..70_100L).first { it.timeMs >= 70_070 })
        val startMs = plan(listOf(part), positionMs = 20_000).single().startMs

        assertTrue("starts at $startMs, not $start", startMs in start - 170..start)
        assertEquals(1, planner.seen.starts.size)
    }

    @Test
    fun `all but the starts that an earlier version saw is taken over`() {
        val video = RecapVideoMark(4_000_000, RecapVideoMark.hashOf("Episode.mkv"))
        val talk = RecapSegment.Talk(57_000, 63_500, 90_000, 104_000)
        val signed = mapOf(162_000L to true, 262_000L to false)
        val seen = SeenEdges(listOf(BlackScreen(91_000, 93_000)), mapOf(talk to 62_000L), setOf(talk), mapOf(talk to 93_000L), signed).encode(video)

        assertEquals(mapOf(talk to 62_000L), SeenEdges.decode(seen, video)!!.starts)
        assertEquals(signed, SeenEdges.decode(seen, video)!!.signed)
        for (earlier in 3..5) {
            val decoded = SeenEdges.decode(seen.replace("recap-edges-6", "recap-edges-$earlier"), video)!!
            assertTrue(decoded.starts.isEmpty())
            // These are about right, and are looked at once more.
            assertEquals(mapOf(162_000L to false, 262_000L to false), decoded.signed)
            assertEquals(93_000L, decoded.blacks.single().untilMs)
            assertEquals(mapOf(talk to 93_000L), decoded.ends)
            assertEquals(setOf(talk), decoded.scenes)
        }
        assertNull(SeenEdges.decode(seen.replace("recap-edges-6", "recap-edges-2"), video))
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
    fun `a part the words only suggest is skipped when it begins with a sign`() {
        film.scene(until = 64_000)
        film.shot(until = 66_000)
        film.scene(until = 200_000)
        val part = preview(beforeEndMs = 60_000, firstWordMs = 66_000, lastWordMs = 90_000, nextMs = 104_000, isCertain = false)
        val seen = LookFilm()
        seen.scene(untilMs = 64_000, place = 1)
        looks.add(seen, everythingIn = 0L..0L)
        assertTrue(plan(listOf(part)).isEmpty())

        seen.sign(isLater = true)
        seen.preview(untilMs = 100_000, place = 2)
        looks.add(seen, everythingIn = 0L..0L)

        val planned = plan(listOf(part)).single()
        assertTrue(planned.hasSign)
        assertEquals(part.endMs, planned.endMs)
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
    fun `without a black screen a preview of a show that nobody has measured ends with the shot of its last word`() {
        film.scene(until = 58_000)
        film.shot(until = 90_400)
        val next = film.shot(until = 93_000)
        film.scene(until = 130_000)
        val part = preview(beforeEndMs = 58_000, firstWordMs = 58_600, lastWordMs = 90_000, nextMs = 104_000)

        // Up to three seconds of the next scene would be missed.
        assertEquals(part.endMs, plan(listOf(part)).single().endMs)
        planner = PartPlanner(isCareful = true)
        val planned = plan(listOf(part)).single()

        assertEquals(next, planned.endMs)
        assertFalse(planned.endsInBlack)
        // Still so when those pictures are out of sight.
        assertEquals(next, plan(listOf(part), positionMs = 390_000).single().endMs)

        film.black(2_045)
        val newScene = film.scene(until = 160_000)
        val ending = preview(beforeEndMs = 100_000, firstWordMs = 108_000, lastWordMs = 128_000, nextMs = 140_000)
        assertEquals(newScene, plan(listOf(ending), positionMs = 100_000).single().endMs)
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
    fun `a sign tells of a preview that the words miss`() {
        val start = signedPreview()

        val planned = plan(emptyList()).single()

        assertTrue("starts at ${planned.startMs}, not $start", planned.startMs in start - 170..start)
        assertTrue(planned.canBeLeftOut)
        assertTrue(planned.endsInBlack)
        // Known the next time, before anything is loaded.
        val video = RecapVideoMark(4_000_000, RecapVideoMark.hashOf("Episode.mkv"))
        planner = PartPlanner(seenBefore = SeenEdges.decode(planner.seen.encode(video), video))
        assertEquals(listOf(planned.copy(canBeLeftOut = false)), planner.plan(emptyList(), NOTHING, VideoPictureLog(), positionMs = 0))
    }

    @Test
    fun `a sign in what a season opens with tells of no preview`() {
        val start = signedPreview()
        val video = RecapVideoMark(4_000_000, RecapVideoMark.hashOf("Episode.mkv"))
        for ((previewsFromMs, count) in listOf(0L to 1, start - 1_000 to 1, start + 1_000 to 0, SeasonOpening.OVER_MS to 0)) {
            planner = PartPlanner(previewsFromMs = previewsFromMs)
            assertEquals(count, plan(emptyList()).size)

            planner = PartPlanner(seenBefore = SeenEdges.decode(planner.seen.encode(video), video), previewsFromMs = previewsFromMs)
            assertEquals(count, planner.plan(emptyList(), NOTHING, VideoPictureLog(), positionMs = 0).size)
            assertEquals(listOf(previewsFromMs..Long.MAX_VALUE), planner.stretchesForSigns(emptyList()))
        }
    }

    @Test
    fun `a sign tells where a preview starts whose first words the search has missed`() {
        val start = signedPreview()
        val part = preview(beforeEndMs = 78_000, firstWordMs = 80_000, lastWordMs = 90_000, nextMs = 104_000)

        val planned = plan(listOf(part)).single()

        assertTrue("starts at ${planned.startMs}, not $start", planned.startMs in start - 170..start)
        assertTrue(planned.endsInBlack)
    }

    @Test
    fun `a sign is nothing to skip by as long as no black screen follows`() {
        film.scene(until = 58_000)
        film.shot(until = 60_000)
        film.scene(until = 260_000)
        val seen = LookFilm()
        seen.scene(untilMs = 60_000, place = 1)
        seen.sign(isLater = true)
        seen.preview(untilMs = 92_300, place = 2)
        looks.add(seen, everythingIn = 0L..0L)

        assertTrue(plan(emptyList()).isEmpty())
        assertEquals(1, planner.seen.signed.size)
        film.black(2_045)
        film.scene(until = 280_000)
        assertTrue(plan(emptyList(), positionMs = 200_000).isEmpty())
    }

    @Test
    fun `before a black screen that nothing explains a sign is searched for`() {
        film.scene(until = 200_000)
        film.black(2_045)
        film.scene(until = 540_000)
        val start = film.shot(until = 542_000)
        film.scene(until = 570_000)
        film.black(2_045)
        film.scene(until = 590_000)
        film.black(2_045)
        film.scene(until = 640_000)

        fun searchedAt(positionMs: Long, previewEndingAt: (Long) -> RecapSegment? = NOTHING): List<LongRange> {
            plan(emptyList(), previewEndingAt, positionMs)
            return planner.stretchesToSearch
        }

        // There are no previews that early.
        assertTrue(searchedAt(150_000).isEmpty())
        val searched = searchedAt(510_000)
        val (first, second) = planner.seen.blacks.toList().takeLast(2)
        val beforeSecond = first.untilMs..second.fromMs - 3_000
        assertEquals(listOf(first.fromMs - 52_000..first.fromMs - 3_000, beforeSecond), searched)
        // What the player has not got to yet is more urgent.
        assertEquals(listOf(530_000..first.fromMs - 3_000, beforeSecond, first.fromMs - 52_000..530_000), searchedAt(530_000))

        // The words explain it.
        val part = preview(beforeEndMs = 538_000, firstWordMs = 542_000, lastWordMs = 565_000, nextMs = 575_000)
        assertEquals(listOf(beforeSecond), searchedAt(510_000) { if (it == first.fromMs) part else null })
        // And so does a sign, once it has been found.
        val seen = LookFilm()
        seen.scene(untilMs = start, place = 1)
        seen.sign()
        seen.preview(untilMs = 570_000, place = 2)
        looks.add(seen, everythingIn = 536_000L..544_000L)
        val planned = plan(emptyList(), positionMs = 510_000).single()
        assertTrue("starts at ${planned.startMs}, not $start", planned.startMs in start - 170..start)
        assertEquals(listOf(beforeSecond), planner.stretchesToSearch)
    }

    @Test
    fun `signs are looked for where no preview is known, and before the first words of those that are`() {
        val part = preview(beforeEndMs = 600_000, firstWordMs = 606_000, lastWordMs = 630_000, nextMs = 644_000)
        val unsure = preview(beforeEndMs = 1_200_000, firstWordMs = 1_206_000, lastWordMs = 1_230_000, nextMs = 1_244_000, isCertain = false)

        assertEquals(
            listOf(0L..part.startMs - 180_000, 566_000L..606_000L, part.endMs + 180_000..Long.MAX_VALUE),
            planner.stretchesForSigns(listOf(part, unsure)),
        )
        assertEquals(listOf(0L..Long.MAX_VALUE), planner.stretchesForSigns(emptyList()))
    }

    @Test
    fun `one picture with a sign tells the start, and those around it make sure of it`() {
        for (isLater in listOf(true, false)) {
            val film = SizeFilm()
            film.scene(until = 58_000)
            film.shot(until = 61_000)
            val start = film.shot(until = 61_550)
            film.shot(until = 63_500)
            film.scene(until = 92_300)
            film.black(2_045)
            film.scene(until = 130_000)
            val seen = LookFilm()
            seen.scene(untilMs = start, place = 1)
            seen.sign(isLater)
            seen.shot(untilMs = 61_550, place = 3, camera = 1)
            seen.preview(untilMs = 92_300, place = 2)
            val part = preview(beforeEndMs = 78_000, firstWordMs = 80_000, lastWordMs = 90_000, nextMs = 104_000)
            val planner = PartPlanner()
            val looks = PictureLooks()
            fun startMs() = planner.plan(listOf(part), NOTHING, film.log, positionMs = 20_000, looks).single().startMs

            assertEquals(listOf(StartFinder.stretchToSee(part.pauses!!)), planner.stretchesToSee(listOf(part)))
            looks.add(seen, everythingIn = 0L..0L)
            val told = startMs()
            assertTrue("starts at $told, not $start", abs(told - start) < 2_500)
            assertEquals(mapOf(told to false), planner.seen.signed)
            val count = planner.seenCount
            val around = planner.stretchesToSee(listOf(part)).single()
            assertTrue("$around", start - 500 in around && start + 1_100 in around && around.last - around.first < 6_000)

            looks.add(seen, everythingIn = around)
            val sure = startMs()
            assertTrue("starts at $sure, not $start", sure in start - 170..start)
            assertTrue(planner.stretchesToSee(listOf(part)).isEmpty())
            assertEquals(mapOf(sure to true), planner.seen.signed)
            assertTrue(planner.seenCount > count)
        }
    }

    @Test
    fun `a start is not settled as long as the last pictures before it are still to be looked at`() {
        val start = signedPreview()
        val part = preview(beforeEndMs = 78_000, firstWordMs = 80_000, lastWordMs = 90_000, nextMs = 104_000)
        startMs(planner, part)
        val (before, behind) = signedLooks.looks(everythingIn = planner.stretchesToSee(listOf(part)).single()).partition { it.timeMs < start }

        // Those with the sign tell more, so they come first.
        looks.addAll(behind)
        val inTurn = LooksInTurn(looks, lastMs = before.last().timeMs)
        for (look in before) {
            inTurn.add(look)
            startMs(planner, part)
            assertEquals("with the picture at ${look.timeMs}", listOf(false), planner.seen.signed.values.toList())
        }
        inTurn.finish()

        val sure = startMs(planner, part)
        assertTrue("starts at $sure, not $start", sure in start - 90..start)
        assertEquals(mapOf(sure to true), planner.seen.signed)
    }

    @Test
    fun `where a sign comes up among pictures that are known the preview starts right before that`() {
        film.scene(until = 57_000)
        film.card(until = 60_650)
        // No cut is clearer than the one behind pictures that hardly move.
        val clearest = film.shot(until = 61_200)
        val start = film.shot(until = 63_500)
        film.scene(until = 92_300)
        film.black(2_045)
        film.scene(until = 130_000)
        signedLooks.scene(untilMs = start, place = 1)
        signedLooks.sign()
        signedLooks.preview(untilMs = 92_300, place = 2)
        val part = preview(beforeEndMs = 78_000, firstWordMs = 80_000, lastWordMs = 90_000, nextMs = 104_000)

        looks.add(signedLooks, everythingIn = 0L..0L)
        val guessed = startMs(planner, part)
        assertTrue("starts at $guessed, not $clearest", guessed in clearest - 170..clearest)

        looks.add(signedLooks, everythingIn = start - 500..start + 1_000)
        val told = startMs(planner, part)
        assertTrue("starts at $told, not $start", told in start - 170..start)
        assertEquals(mapOf(told to false), planner.seen.signed)

        // Once it has been there for half a second, nobody has to know what comes behind that.
        looks.add(signedLooks, everythingIn = start - 1_300..start - 500)
        val sure = startMs(planner, part)
        assertTrue("starts at $sure, not $start", sure in start - 90..start)
        assertEquals(mapOf(sure to true), planner.seen.signed)
        assertTrue(planner.stretchesAtSigns.isEmpty())
    }

    @Test
    fun `where the start itself can be is looked at first`() {
        val start = signedPreview()
        val part = preview(beforeEndMs = 78_000, firstWordMs = 80_000, lastWordMs = 90_000, nextMs = 104_000)
        assertTrue(planner.stretchesAtSigns.isEmpty())
        startMs(planner, part)

        val (within, around) = planner.stretchesAtSigns
        assertEquals(listOf(around), planner.stretchesToSee(listOf(part)))
        assertTrue("$within in $around", start in within && within.first > around.first && within.last < around.last)
    }

    @Test
    fun `a start that is known from before is kept until the sign is sure`() {
        val start = signedPreview()
        val part = preview(beforeEndMs = 78_000, firstWordMs = 80_000, lastWordMs = 90_000, nextMs = 104_000)
        fun planner(knownMs: Long) = PartPlanner(seenBefore = SeenEdges(emptyList(), mapOf(part.talk!! to knownMs), emptySet()))

        // A picture late, as it can have been without the sign.
        var planner = planner(start + 42)
        assertEquals(start + 42, startMs(planner, part))
        val around = planner.stretchesToSee(listOf(part)).single()
        looks.add(signedLooks, everythingIn = around)
        val sure = startMs(planner, part)
        assertTrue("starts at $sure, not $start", sure in start - 170..start)
        assertTrue(planner.stretchesToSee(listOf(part)).isEmpty())

        // It was in the wrong place.
        planner = planner(start - 9_000)
        assertTrue(startMs(planner, part) in start - 170..start)
    }

    private fun startMs(planner: PartPlanner, part: RecapSegment) =
        planner.plan(listOf(part), NOTHING, film.log, positionMs = 20_000, looks).single().startMs

    @Test
    fun `where a known start is all pictures are looked at once more, as a sign can show there`() {
        val part = preview(beforeEndMs = 78_000, firstWordMs = 80_000, lastWordMs = 90_000, nextMs = 104_000)
        planner = PartPlanner(seenBefore = SeenEdges(emptyList(), mapOf(part.talk!! to 61_000L), emptySet()))

        val around = planner.stretchesToSee(listOf(part)).single()

        assertTrue("$around", 60_500 in around && 62_500 in around && around.last - around.first < 4_000)
    }

    @Test
    fun `the sign of a show is learned from two previews and tells where the third starts`() {
        val seen = LookFilm()
        val signs = PreviewSigns()
        val planner = PartPlanner(signs = signs)
        val starts = ArrayList<Long>()
        val parts = ArrayList<RecapSegment>()
        for (i in 0..2) {
            val fromMs = 200_000L * i
            film.scene(until = fromMs + 98_000)
            seen.scene(untilMs = film.nextMs, place = 1)
            starts += film.shot(until = fromMs + 102_000)
            seen.newSign()
            // The last one begins with the place where the scene was.
            seen.shot(untilMs = film.nextMs, place = if (i == 2) 1 else 10 + i, camera = 1)
            film.scene(until = fromMs + 130_000)
            seen.preview(untilMs = film.nextMs, place = 10 + i)
            film.black(2_045)
            seen.shot(untilMs = film.nextMs, place = 20, camera = 1)
            parts += preview(fromMs + 97_000, fromMs + 103_500, fromMs + 128_000, fromMs + 140_000)
        }
        film.scene(until = 600_000)
        seen.scene(untilMs = film.nextMs, place = 1)
        fun startMs(i: Int) = planner.plan(listOf(parts[i]), NOTHING, film.log, positionMs = starts[i] - 40_000, looks).last().startMs

        looks.add(seen, everythingIn = 0L..0L)
        for (i in 0..1) {
            assertTrue(signs.learned.isEmpty())
            looks.add(seen, everythingIn = planner.stretchesToSee(listOf(parts[i])).single())
            assertTrue("starts at ${startMs(i)}, not ${starts[i]}", startMs(i) in starts[i] - 170..starts[i])
        }
        assertEquals(1, signs.learned.size)
        // Without the sign it is not found.
        val all = looksOf(seen, everythingIn = StartFinder.stretchToSee(parts[2].pauses!!))
        val without = PartPlanner().plan(listOf(parts[2]), NOTHING, film.log, positionMs = starts[2] - 40_000, all).last().startMs
        assertTrue("starts at $without", without > starts[2] + 1_000)
        startMs(2)
        val around = planner.stretchesToSee(listOf(parts[2])).single()
        assertTrue("$around", around.last - around.first < 7_000)
        looks.add(seen, everythingIn = around)
        assertTrue("starts at ${startMs(2)}, not ${starts[2]}", startMs(2) in starts[2] - 170..starts[2])
    }

    private fun looksOf(seen: LookFilm, everythingIn: LongRange) = PictureLooks().apply { add(seen, everythingIn) }

    /** A preview of half a minute, of which only a picture every two seconds has been looked at. Returns its start. */
    private fun signedPreview(): Long {
        film.scene(until = 58_000)
        film.shot(until = 61_000)
        val start = film.shot(until = 63_500)
        film.scene(until = 92_300)
        film.black(2_045)
        film.scene(until = 130_000)
        signedLooks.scene(untilMs = start, place = 1)
        signedLooks.sign(isLater = true)
        signedLooks.preview(untilMs = 92_300, place = 2)
        looks.add(signedLooks, everythingIn = 0L..0L)
        return start
    }

    private val signedLooks = LookFilm()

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

    /** With the sizes of the pictures at the end of a real preview, and the time at which the new scene was seen to start. */
    @Test
    fun `a blink of black is enough behind a preview that the words are sure of`() {
        val fromMs = 20_000L
        val pictures = realPictures(REAL_BLINK_1, fromMs, pictureUs = 33_367)
        val part = preview(0, 12_000, fromMs - 416, fromMs + 25_600)

        val planned = PartPlanner().plan(listOf(part), NOTHING, pictures, positionMs = fromMs).single()

        assertEquals(fromMs + 11_711, planned.endMs)
        assertTrue(planned.endsInBlack)
        assertTrue(PartPlanner().plan(listOf(part.copy(isCertain = false)), NOTHING, pictures, positionMs = fromMs).isEmpty())
        // Somebody talks before it, so it belongs to something else.
        val ended = preview(0, 12_000, fromMs - 416, fromMs + 9_000)
        assertEquals(ended.endMs, PartPlanner().plan(listOf(ended), NOTHING, pictures, positionMs = fromMs).single().endMs)
    }

    /** The pictures between a preview and the next scene, in five more places. */
    @Test
    fun `not all pictures of a blink are equally small, and the new scene can begin with small ones`() {
        val fromMs = 20_000L
        val part = preview(0, 12_000, fromMs - 416, fromMs + 25_600)
        val sizes = REAL_BLINK_1.trim().split(Regex("\\s+"))
        val at = sizes.windowed(3).indexOf(listOf("646", "92", "92"))
        for ((black, scene) in listOf(
            "625 107 98 1156" to "25k 41k 29k 40k 56k",
            "650 99 99 820 107" to "93k",
            "626 123 123" to "45k 13k 83k",
            "627 119 119 123 122 136 124" to "7453 28k 7199 107k",
            "628 99 99 789" to "6766 13k 7704 9449 13k 2492 18k 11k",
        )) {
            val row = (sizes.take(at) + black.split(" ") + scene.split(" ") + sizes.drop(at + 6)).joinToString(" ")
            val pictures = realPictures(row, fromMs, pictureUs = 33_367)

            val planned = PartPlanner().plan(listOf(part), NOTHING, pictures, positionMs = fromMs).single()

            assertEquals(black, fromMs + (at + black.split(" ").size) * 33_367L / 1_000L, planned.endMs)
        }
    }

    @Test
    fun `a blink of black is known the next time`() {
        film.scene(until = 95_000)
        film.black(170)
        val newScene = film.scene(until = 130_000)
        val part = preview(beforeEndMs = 60_000, firstWordMs = 66_000, lastWordMs = 90_000, nextMs = 104_000)
        assertEquals(newScene, plan(listOf(part)).single().endMs)
        assertTrue(BlackScreens.find(film.log.between(0, 200_000)).isEmpty())

        val video = RecapVideoMark(4_000_000, RecapVideoMark.hashOf("Episode.mkv"))
        val seenBefore = SeenEdges.decode(planner.seen.encode(video), video)

        assertEquals(newScene, PartPlanner(seenBefore = seenBefore).plan(listOf(part), NOTHING, VideoPictureLog(), 0).single().endMs)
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

    @Test
    fun `after a jump the shot behind the longest one that is known begins with a key picture like the others`() {
        /** Shots with these numbers of pictures. Returns which of their first pictures are found. */
        fun found(vararg lengths: Int): List<Int> {
            val firsts = lengths.runningFold(0, Int::plus)
            val log = VideoPictureLog()
            val random = Random(3)
            for (i in 0 until firsts.last()) {
                log.add(i * 1_001L / 24, if (i in firsts) 90_000 else random.nextInt(5_000, 40_000), isKey = i in firsts)
            }
            val cuts = HardCuts.find(log.between(0, 60_000), 0, 60_000).filter { it.strength >= 2f }
            return cuts.map { cut -> firsts.indexOfFirst { it * 1_001L / 24 == cut.timeMs } }
        }

        assertEquals(listOf(1, 2, 3, 4, 5, 6), found(50, 75, 45, 110, 180, 65, 100))
        // So many pictures are what a video allows at most, so there can be a new one in the middle of a shot.
        assertEquals(listOf(1, 2, 3, 4, 6), found(50, 75, 45, 110, 192, 65, 100))
        assertEquals(listOf(1, 2, 3, 4, 6), found(50, 75, 45, 110, 250, 65, 100))
        assertEquals(listOf(1, 2, 4, 6), found(50, 75, 180, 110, 180, 65, 100))
    }

    /** With the sizes of the pictures at the start of a real preview, which begins with a key picture. */
    @Test
    fun `a preview starts with the key picture at its cut and not with the large one behind that`() {
        val log = VideoPictureLog()
        val before = "21k 6125 9770 6429 15k 9110"
        val behind = "K307k 7099 12k 7073 90k 6523 12k 6408 88k 7000 12k 6900"
        // More such cuts, a few seconds apart, and an ordinary key picture ten seconds after the last one.
        val shots = listOf(72, 102, 66, 90, 84, 78, 252, 66).joinToString(" ") { shot -> behind + " $before".repeat((shot - 12) / 6) }
        for ((index, size) in storedOrder(shots.split(" "))) {
            val number = size.removePrefix("K")
            val bytes = if (number.endsWith("k")) number.dropLast(1).toInt() * 1_000 else number.toInt()
            log.add(index * 1_001L / 24, bytes, isKey = number != size)
        }
        val keys = log.between(0, 60_000).filter { it.isKey }.map { it.timeMs }
        assertEquals(8, keys.size)

        for (key in keys.subList(1, 7)) {
            val cuts = HardCuts.find(log.between(0, 60_000), key - 250, key + 250)
            assertEquals(key, cuts.maxBy { it.strength }.timeMs)
            assertTrue("${cuts.map { it.strength }}", cuts.single().strength >= 2f)
        }
        val part = preview(beforeEndMs = keys[2] - 2_000, firstWordMs = keys[2] + 1_100, lastWordMs = keys[2] + 20_000, nextMs = keys[2] + 30_000)
        val startMs = PartPlanner().plan(listOf(part), NOTHING, log, positionMs = 0).single().startMs
        assertTrue("starts at $startMs, not ${keys[2]}", startMs in keys[2] - 170..keys[2])
    }

    @Test
    fun `as long as the pictures have not told where a preview starts no scene is at risk`() {
        film.scene(until = 75_500)
        val start = film.shot(until = 79_000)
        film.scene(until = 130_000)
        val seen = LookFilm()
        seen.scene(untilMs = start, place = 1)
        seen.preview(untilMs = 105_000, place = 3)
        // The words fit a bit better when it starts well before that.
        val starts = listOf(RecapSegment.Start(38_000, 40_000, 12f), RecapSegment.Start(74_000, 77_500, 10f))
        val part = preview(beforeEndMs = 38_000, firstWordMs = 40_000, lastWordMs = 104_000, nextMs = 120_000).copy(starts = starts)

        looks.add(seen, everythingIn = 0L..0L)
        assertTrue(plan(listOf(part), positionMs = 0).single().startMs >= 74_000)
        looks.add(seen, everythingIn = StartFinder.stretchToSee(starts))
        val startMs = plan(listOf(part), positionMs = 0).single().startMs
        assertTrue("starts at $startMs, not $start", startMs in start - 170..start)

        // Without anybody who looks at the pictures, the words are all there is to go by.
        assertTrue(PartPlanner().plan(listOf(part), NOTHING, film.log, positionMs = 0).single().startMs < 40_000)
    }

    @Test
    fun `the pictures tell the start of a preview in which only one thing is said`() {
        film.scene(until = 58_000)
        val start = film.shot(until = 62_000)
        film.shot(until = 65_600)
        film.scene(until = 130_000)
        val seen = LookFilm()
        seen.scene(untilMs = 58_000, place = 1)
        seen.shot(untilMs = 62_000, place = 3, camera = 1)
        seen.preview(untilMs = 92_300, place = 3)
        val part = preview(beforeEndMs = 57_000, firstWordMs = 63_500, lastWordMs = 64_600, nextMs = 104_000)

        looks.add(seen, everythingIn = StartFinder.stretchToSee(part.pauses!!))

        val startMs = plan(listOf(part), positionMs = 20_000).single().startMs
        assertTrue("starts at $startMs, not $start", startMs in start - 170..start)
        assertEquals(1, planner.seen.starts.size)
    }

    /** With the sizes of the pictures at the end of real recaps, and the times at which a new scene was seen to start. */
    @Test
    fun `finds where real recaps end`() {
        assertEndsAt(8_675, REAL_END_1, lastWordMs = 3_160, nextMs = 11_060)
        // Opened at the end that the words give, so that little is known of what comes before it.
        assertEndsAt(1_168, REAL_END_2, lastWordMs = -4_136, nextMs = 15_564)
        // Some cuts of this recap are clear as well, and the last words come long before its end. The
        // last two rows are made up.
        assertEndsAt(12_179, REAL_END_3, lastWordMs = -211, nextMs = 63_755, pictureUs = 33_367)
    }

    @Test
    fun `a recap that shows no title card ends at its first clear cut`() {
        film.shot(until = 100_000, share = 0.3)
        val start = film.shot(until = 104_000)
        film.shot(until = 106_000, share = 0.2)
        film.shot(until = 107_500)
        film.shot(until = 130_000, share = 0.1)
        // Behind a trailer comes the same as behind a recap.
        for (kind in listOf(RecapSegmentKind.RECAP, RecapSegmentKind.TRAILER)) {
            val recap = preview(beforeEndMs = 0, firstWordMs = 2_000, lastWordMs = 97_000, nextMs = 125_000).copy(kind = kind)
            planner = PartPlanner()

            assertEquals(kind to start, plan(listOf(recap), positionMs = 95_000).single().let { it.kind to it.endMs })
        }
    }

    @Test
    fun `a recap goes on to its title card at least while the first picture behind that is still looked for`() {
        // The words have its end at a wrong place, and take the rest of it for a preview.
        val recap = preview(beforeEndMs = 0, firstWordMs = 2_000, lastWordMs = 50_000, nextMs = 60_000).copy(kind = RecapSegmentKind.RECAP)
        val rest = preview(beforeEndMs = 60_000, firstWordMs = 70_000, lastWordMs = 85_000, nextMs = 95_000)
        val later = preview(beforeEndMs = 600_000, firstWordMs = 603_000, lastWordMs = 625_000, nextMs = 640_000)
        val trailer = recap.copy(kind = RecapSegmentKind.TRAILER)
        fun planned(parts: List<RecapSegment>, canMissRecap: Boolean, cardSeenMs: Long?, seen: SeenEdges? = null) = PartPlanner(seenBefore = seen)
            .plan(parts, NOTHING, VideoPictureLog(), positionMs = 0, canMissRecap = canMissRecap, cardSeenMs = cardSeenMs)

        val words = listOf(recap, rest, later)
        assertEquals(words.map { it.startMs to it.endMs }, planned(words, canMissRecap = false, cardSeenMs = null).map { it.startMs to it.endMs })
        assertEquals(listOf(recap.startMs to 99_000L, later.startMs to later.endMs), planned(words, false, 99_000).map { it.startMs to it.endMs })
        assertEquals(RecapSegmentKind.TRAILER to 99_000L, planned(listOf(trailer, rest), false, 99_000).single().let { it.kind to it.endMs })
        // More of it is still to come, so nothing is made of this but the place to begin at.
        assertFalse(planned(words, false, 99_000).first().canBeLeftOut)
        // Without any words the card tells of the recap by itself, but not when they show that there is none.
        assertEquals(listOf(0L to 99_000L), planned(emptyList(), canMissRecap = true, cardSeenMs = 99_000).map { it.startMs to it.endMs })
        assertEquals(emptyList<PlannedPart>(), planned(emptyList(), canMissRecap = false, cardSeenMs = 99_000))
        // Once that picture is known, it counts.
        val seen = SeenEdges(emptyList(), emptyMap(), emptySet(), behindCardMs = 103_000)
        assertEquals(recap.startMs to 103_000L, planned(words, false, 99_000, seen).first().let { it.startMs to it.endMs })
    }

    private fun assertEndsAt(expectedMs: Long, sizes: String, lastWordMs: Long, nextMs: Long, pictureUs: Long = 41_708) {
        val fromMs = 20_000L
        val part = preview(0, 2_000, fromMs + lastWordMs, fromMs + nextMs).copy(kind = RecapSegmentKind.RECAP)
        val pictures = realPictures(sizes, fromMs, pictureUs)
        val endMs = PartPlanner().plan(listOf(part), NOTHING, pictures, positionMs = fromMs).single().endMs
        assertTrue("ends at ${endMs - fromMs}, not $expectedMs", abs(endMs - fromMs - expectedMs) <= 1)
    }

    private fun realPictures(sizes: String, fromMs: Long, pictureUs: Long): VideoPictureLog {
        val real = VideoPictureLog()
        storedOrder(sizes.trim().split(Regex("\\s+"))).forEach { (index, size) ->
            val number = size.removePrefix("K")
            val bytes = if (number.endsWith("k")) number.dropLast(1).toInt() * 1_000 else number.toInt()
            real.add(fromMs + index * pictureUs / 1_000L, bytes, isKey = number != size)
        }
        return real
    }

    private fun assertStartsAt(expectedMs: Long, sizes: String, beforeEndMs: Long, firstWordMs: Long) {
        val real = realPictures(sizes, fromMs = 0, pictureUs = 41_708)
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

    private companion object {
        val NOTHING: (Long) -> RecapSegment? = { null }

        const val REAL_END_1 = """
            K162k 44k 40k 41k 82k 30k 48k 27k 61k 40k 37k 60k 38k 28k 61k 36k 42k 38k 62k 130k 29k 43k 25k 62k
            39k 34k 64k 57k 41k 84k 77k 42k 90k 45k 43k 25k 125k 22k 20k 101k 27k 21k 90k 21k 84k 25k 86k 32k
            K254k 23k 22k 106k 23k 21k 85k 21k 50k 25k 123k 17k 26k 14k 78k 16k 18k 13k 61k 9381 12k 10k 40k 9509
            15k 9571 44k 14k 20k 14k 70k 23k 34k 27k 45k 115k 39k 83k 41k 42k 57k 47k 55k 93k 24k 24k 59k 54k
            K197k 37k 43k 43k 102k 42k 37k 58k 20k 26k 18k 52k 20k 10k 39k 65k 68k 82k 75k 88k 92k 95k 105k 117k
            103k 106k 104k 73k 44k 107k 38k 29k 16k 116k 11k 17k 15k 53k 14k 39k 27k 85k 47k 92k 54k 108k 44k 97k
            K266k 32k 104k 36k 22k 20k 115k 10k 9917 75k 13k 14k 10k 68k 7497 23k 11k 51k 11k 17k 10k 55k 11k 16k
            13k 49k 11k 33k 11k 57k 18k 18k 14k 56k 7220 20k 13k 43k 9701 23k 10k 47k 9251 18k 11k 54k 11k 38k
            K279k 6990 12k 10k 43k 8105 17k 8883 43k 10k 16k 10k 57k 7821 20k 10k 382k 10k 30k 7584 126k 11k 16k 8508
            133k 7967 15k 10k 93k 8993 35k 8815 81k 10k 26k 31k 139k 24k 21k 58k 24k 20k 57k 26k 20k 89k 18k 53k
            K224k 24k 34k 24k 69k 30k 26k 53k 21k 119k 14k 10k 45k 11k 12k 77k 22k 20k 62k 22k 14k 64k 16k 15k
            59k 15k 14k 61k 18k 25k 68k 16k 16k 62k 19k 67k 31k 34k 22k 87k 23k 21k 80k 21k 19k 70k 22k 41k
        """

        const val REAL_END_2 = """
            K265k 7778 10k 41k 6379 11k 6820 28k 5319 10k 5250 25k 7131 5378 28k 7933 7249 29k 7344 7270 38k 9053 15k 8910
            39k 34k 53k 13k 320k 11k 42k 11k 133k 17k 106k 20k 59k 13k 142k 15k 97k 25k 17k 119k 14k 54k 14k 130k
            K482k 11k 20k 18k 122k 22k 16k 103k 13k 45k 12k 109k 12k 99k 14k 59k 11k 140k 12k 46k 21k 44k 48k 74k
            78k 71k 15k 162k 17k 20k 78k 6982 4935 64k 4229 5244 39k 8659 77k 85k 85k 20k 194k 16k 14k 74k 10k 34k
            K245k 8764 7364 44k 7513 11k 7803 58k 8884 22k 10k 44k 7733 14k 9108 240k 6296 110k 9327 114k 6081 14k 5895 81k
            8484 5779 71k 6354 84k 7506 99k 6737 65k 6787 58k 9101 6491 76k 11k 7830 67k 7637 14k 7449 81k 10k 6998 98k
        """

        const val REAL_END_3 = """
            K25k 1899 1580 3419 1775 9820 1566 4229 11k 36k 4766 4846 10k 861 22k 4313 4716 9005 926 17k 4231 4872 6762 1746
            20k 4441 5054 6398 1533 20k 4630 4936 6188 1553 19k 5138 5995 8702 2463 21k 6143 7652 9575 1703 22k 5127 5865 5887
            1132 21k 4716 4592 7100 2175 17k 3849 12k 47k 393 5737 9406 5825 31k 1765 5613 8825 4960 25k 1934 5932 10k 6103
            29k 1408 7540 14k 8298 26k 4421 10k 13k 7345 28k 2951 9774 14k 7135 26k 3934 9977 12k 7862 24k 4645 10k 12k
            7695 21k 5342 11k 13k 6413 27k 3216 9890 10k 5542 28k 3101 5630 6184 2911 17k 1527 4445 7226 168k 856 892 2219
            766 20k 1293 1191 3896 1115 25k 750 770 2435 1073 76k 853 918 1703 747 31k 829 878 1805 792 29k 1095 1267
            3555 2375 32k 2530 2695 6108 3002 34k 4740 5127 9156 4177 40k 3826 3892 8344 4590 32k 301 9346 15k 73k 13k 1518
            43k 14k 45k 9527 2334 26k 8595 39k 14k 13k 1526 43k K113k 1332 1221 2832 1466 23k 1393 1233 5672 4266 43k 4719
            2629 10k 3089 60k 2019 2223 15k 10k 54k 25k 1324 46k 23k 22k 7342 1360 2491 10k 5720 6700 8601 9527 8327 7132
            21k 699 552 1322 831 12k 1963 2138 3278 2049 12k 526 2787 5038 10k 43k 3925 3396 4987 3902 16k 5409 5053 6831
            3043 17k 1979 2063 3476 924 16k 1367 1298 2776 1210 11k 1607 1675 3091 1192 16k 1166 1070 3180 2868 16k 4599 4656
            7327 2603 23k 2283 2279 3481 1691 17k 1697 1775 2853 1331 15k 1383 1366 2867 1325 15k 1792 1720 3216 1195 14k 1564
            1521 3142 1593 14k 1666 1725 3236 1315 15k 1716 1663 3419 1708 15k 1921 1957 3425 1963 16k 2004 1968 3481 1506 16k
            2123 2019 3446 1598 16k 1613 1644 3276 1519 16k 1791 1803 3493 1664 17k 2074 1954 3929 1990 16k 1909 1754 3683 1465
            16k 1880 1925 3587 1589 15k 2041 2130 3797 1618 17k 1745 1849 3433 1699 16k 2098 2014 3862 1612 13k 867 2681 6327
            K45k 2163 5727 1099 8233 175k 1123 649 1998 714 35k 1072 562 1433 555 25k 920 316 2326 788 99k 1527 607 2283
            877 32k
            21k 1450 1390 2210 980 24k 1220 1160 2380 1040 27k 1510 1290 2440 1120 22k 1380 1250 2190 1010 K132k 1640 1420 2530
            1180 23k 1290 1310 2260 1090 25k 1470 1330 2350 1060 21k 1240 1190 2280 1130 24k 1360 1270 2400 1080 22k 1410 1230
        """

        const val REAL_BLINK_1 = """
            16k 863 894 1291 486 6189 2128 39k 6901 7252 14k 5388 19k 6059 6968 14k 5239 18k 5269 5778 12k 5195 23k 4999
            6034 9782 4482 20k 3637 5562 9143 3653 20k 3610 4591 8252 3887 20k 3967 4515 8345 3444 26k 3255 3829 15k 3410 52k
            3233 3583 7445 3512 30k 5193 5173 9967 3948 29k 5650 6371 11k 5168 30k 7568 8487 15k 3817 39k 3678 5215 7911 2148
            30k 2556 3000 6688 2341 31k 2653 2743 6654 2060 27k 1612 10k 3214 15k K58k 818 5025 1539 8423 60k 1044 1111 1875
            1050 13k 1321 1485 2790 1291 27k 1776 2486 7078 2356 34k 1858 2041 3161 1374 20k 1936 2744 10k 3771 23k 3985 6108
            11k 4023 29k 2800 3718 8633 3730 25k 3269 4920 9218 3329 21k 776 8946 17k 75k 2801 1466 11k 5520 22k 2254 961
            7685 1488 22k 2795 1593 7752 5220 36k 3200 1764 5163 3233 35k 2658 1494 5162 2334 40k 2336 2051 5946 2450 37k 2118
            1929 3979 1782 35k 2297 1654 5208 1764 40k 2018 1437 5149 4565 36k 2171 1930 3962 1541 38k 1367 825 2998 2175 35k
            1558 1182 3181 1749 24k 1975 10k 802 15k 24k 7615 2056 12k 6221 14k 4734 3221 12k 4703 31k 3277 2676 6724 3334
            34k 3205 2120 5610 1875 40k 1707 1579 3595 1710 20k 2236 1929 3615 2715 20k 2155 1746 4248 2926 23k 1673 1842 4680
            2364 21k 2168 2063 3752 1993 22k 1737 1326 2960 1332 22k 1434 1028 4309 2011 17k 1904 1723 3371 1867 16k 2026 4430
            14k 71k 7782 K91k 4208 4221 8023 4633 25k 7123 8282 10k 4190 30k 5581 7505 13k 5932 48k 6414 6877 11k 5816 45k
            6045 6009 9983 5680 39k 6406 6659 9976 5114 38k 6431 6572 10k 6146 40k 6303 6492 10k 4957 39k 5744 6194 8763 3942
            40k 4206 4293 8006 3943 36k 5195 5211 9546 5181 34k 5746 5996 10k 5220 39k 6098 6548 11k 4961 44k 4514 4449 7745
            3163 35k 3484 3736 8454 3548 35k 381 4616 12k 646 92 92 542 137 81k 43k 48k 62k 43k 58k 23k 21k 19k
            24k 99k 1858 1894 3053 1976 21k 1746 1910 4899 2903 15k 102k 183 1472 3325 2041 24k 799 1490 5029 3684 49k 871
            1857 4669 4115 59k 735 3496 10k 7425 65k 951 6547 16k 13k 1719 1709 6521 2840 21k 6464 7694 1206 345 98k 432
            430 644 385 43k 374 356 437 321 3980 211 727 255 1734 150k 732 741 1085 771 25k 660 755 2054 627 36k
            768 872 2966 883 43k 874
        """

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
