package com.nuvio.tv.core.recap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecapDetectorTest {

    /**
     * Compares with the [earlier] episodes, of which the last one was on right before this one. The parts have to be
     * the same whatever recaps of the show are usually like, unless the [hints] tell that.
     */
    private fun detect(
        current: RecapTestEpisode,
        vararg earlier: RecapTestEpisode,
        hints: OpeningHints? = null,
    ): List<RecapSegment> {
        val found = (hints?.let(::listOf) ?: ALL_HABITS.map { OpeningHints(habits = it) }).map {
            RecapDetector.search(
                current.text(),
                earlier.mapIndexed { index, episode -> EarlierEpisode(episode.text(), earlier.size - index) },
                hints = it,
            ).segments
        }
        assertEquals("not the same with other habits", 1, found.map { parts -> parts.map { it.kind to it.talk } }.distinct().size)
        return found.first()
    }

    @Test
    fun `opening recap built from two earlier episodes is found and ends before new material`() {
        val script = RecapTestScript(1)
        val first = RecapTestEpisode().apply { sayAll(script.sentences(300)) }
        val second = RecapTestEpisode().apply { sayAll(script.sentences(300)) }

        val third = RecapTestEpisode()
        third.say("Previously on the show")
        val fromSecond = listOf(100, 101, 102, 180, 181, 250, 251, 252).map { second.cues[it].text }
        val fromFirst = listOf(40, 41, 42, 200, 201, 202).map { first.cues[it].text }
        val recapLines = third.montage(fromFirst + fromSecond)
        third.silence(6_000)
        val newLines = third.sayAll(script.sentences(300))

        val segments = detect(third, first, second)
        val recap = segments.single { it.kind == RecapSegmentKind.RECAP }

        assertEquals(0L, recap.startMs)
        assertTrue("ends after the last recap line", recap.endMs >= recapLines.last().endMs)
        assertTrue("ends before the first new line", recap.endMs <= newLines.first().startMs)
        assertEquals(listOf(RecapSegmentKind.RECAP), segments.map { it.kind })
    }

    @Test
    fun `recap is still found when the earlier lines were transcribed slightly differently`() {
        val script = RecapTestScript(2)
        val earlierLines = script.sentences(300)
        val earlier = RecapTestEpisode().apply { sayAll(earlierLines) }

        val current = RecapTestEpisode()
        current.say("Previously on the show")
        // Drop one word from every recap line, as a second transcriber might.
        val recapLines = current.montage((120..135).map { earlierLines[it].split(" ").drop(1).joinToString(" ") })
        current.silence(5_000)
        val newLines = current.sayAll(script.sentences(200))

        val recap = detect(current, earlier)
            .single { it.kind == RecapSegmentKind.RECAP }
        assertTrue(recap.endMs >= recapLines.last().endMs)
        assertTrue(recap.endMs <= newLines.first().startMs)
    }

    @Test
    fun `an announced recap is found without earlier episodes when the title card shows its end`() {
        val script = RecapTestScript(3)
        val current = RecapTestEpisode()
        current.say("Previously on the show")
        val recapLines = current.montage(script.sentences(40))
        current.silence(20_000)
        val newLines = current.sayAll(script.sentences(200))

        val recap = detect(current).single()

        assertEquals(RecapSegmentKind.RECAP, recap.kind)
        assertEquals(0L, recap.startMs)
        assertTrue(recap.endMs >= recapLines.last().endMs)
        assertTrue(recap.endMs <= newLines.first().startMs)
    }

    @Test
    fun `without earlier episodes a pause ends the recap only where one of the show can be over`() {
        val script = RecapTestScript(3)
        val current = RecapTestEpisode()
        current.say("Previously on the show")
        val last = current.montage(script.sentences(12)).last()
        current.silence(6_000)
        current.sayAll(script.sentences(200))

        // Some shows have long recaps with such pauses in them, others hardly ever have either.
        assertTrue(detect(current, hints = OpeningHints(habits = OpeningHabits.MEASURED)).isEmpty())
        assertEquals(last.endMs, detect(current, hints = OpeningHints(habits = OpeningHabits.OTHERS)).single().talk!!.lastWordMs)
    }

    @Test
    fun `a long pause in the middle of the recap does not end it`() {
        val script = RecapTestScript(36)
        val earlier = RecapTestEpisode().apply { sayAll(script.sentences(300)) }
        val current = RecapTestEpisode()
        current.say("Previously on the show")
        current.montage((40..64).map { earlier.cues[it].text })
        current.silence(24_000)
        val lastClip = current.montage((200..208).map { earlier.cues[it].text })
        current.silence(20_000)
        val newLines = current.sayAll(script.sentences(200))

        val recap = detect(current, earlier).single()

        assertTrue(recap.endMs >= lastClip.last().endMs)
        assertTrue(recap.endMs <= newLines.first().startMs)
    }

    @Test
    fun `lines missing from an episode some time back do not end the recap`() {
        val script = RecapTestScript(37)
        val fourBack = RecapTestEpisode().apply { sayAll(script.sentences(300)) }
        val current = RecapTestEpisode()
        current.say("Previously on the show")
        // The recap goes back that far once. Its other scenes are of episodes that are not known.
        current.montage((40..44).map { fourBack.cues[it].text } + script.sentences(8))
        current.silence(16_000)
        val last = current.montage(script.sentences(26)).last()
        current.silence(20_000)
        val newLines = current.sayAll(script.sentences(200))

        val hints = OpeningHints(habits = OpeningHabits.MEASURED)
        val found = RecapDetector.search(current.text(), listOf(EarlierEpisode(fourBack.text(), 4)), hints = hints).segments.single()

        assertTrue("ends at ${found.endMs}, after the last line at ${last.endMs}", found.endMs >= last.endMs)
        assertTrue(found.endMs <= newLines.first().startMs)
    }

    @Test
    fun `phrases that are said in every episode do not make a short recap long`() {
        val script = RecapTestScript(42)
        val phrases = script.sentences(8)
        val earlier = RecapTestEpisode().apply { for (phrase in phrases) { sayAll(script.sentences(30)); say(phrase) } }
        val current = RecapTestEpisode()
        current.say("Previously on the show")
        val last = current.montage((60..72).map { earlier.cues[it].text }).last()
        current.silence(10_000)
        val newLines = phrases.flatMap { phrase -> current.sayAll(script.sentences(4)) + current.say(phrase) }
        current.silence(8_000)
        current.sayAll(script.sentences(200))

        val found = detect(current, earlier).first()

        assertEquals(last.endMs, found.talk!!.lastWordMs)
        assertTrue(found.endMs <= newLines.first().startMs)
    }

    @Test
    fun `the length of the recaps in other episodes tells two pauses apart`() {
        val script = RecapTestScript(38)
        val current = RecapTestEpisode()
        current.say("Previously on the show")
        val first = current.montage(script.sentences(24)).last()
        current.silence(20_000)
        val second = current.montage(script.sentences(24)).last()
        current.silence(20_000)
        current.sayAll(script.sentences(200))
        for (habits in ALL_HABITS) {
            fun endIn(seasonOf: RecapCue): Long {
                val lengths = List(3) { RecapLength.Known(seasonOf.endMs - current.cues.first().startMs, isSure = true) }
                return detect(current, hints = OpeningHints(lengths = lengths, habits = habits)).single().talk!!.lastWordMs
            }

            assertEquals(first.endMs, endIn(first))
            assertEquals(second.endMs, endIn(second))
        }
    }

    @Test
    fun `of two ends that are about as likely the earlier one is taken`() {
        val script = RecapTestScript(39)
        val current = RecapTestEpisode()
        current.say("Previously on the show")
        val first = current.montage(script.sentences(34)).last()
        current.silence(20_000)
        current.montage(script.sentences(9))
        current.silence(20_000)
        current.sayAll(script.sentences(200))

        assertEquals(first.endMs, detect(current).single().talk!!.lastWordMs)
    }

    @Test
    fun `the name of the show in the first line announces a recap`() {
        val script = RecapTestScript(40)
        fun episode(firstLine: String) = RecapTestEpisode().apply {
            say(firstLine)
            montage(script.sentences(40))
            silence(20_000)
            sayAll(script.sentences(200))
        }
        val hints = OpeningHints(showName = "The Long Way: Caf\u00E9 Edition", habits = OpeningHabits.MEASURED)

        assertEquals(RecapSegmentKind.RECAP, detect(episode("..The Long Way..."), hints = hints).single().kind)
        assertEquals(RecapSegmentKind.RECAP, detect(episode("CAFE EDITION"), hints = hints).single().kind)
        assertTrue("without the name", detect(episode("..The Long Way...")).isEmpty())
        assertTrue("a single word", detect(episode("Way"), hints = hints).isEmpty())
        assertTrue("more than the name", detect(episode("This is the long way"), hints = hints).isEmpty())
    }

    @Test
    fun `a recap that nobody announces and that starts at once is told by its first lines`() {
        val script = RecapTestScript(41)
        val earlier = RecapTestEpisode().apply { sayAll(script.sentences(300)) }
        val current = RecapTestEpisode()
        // Half of the lines come from an episode that is not known.
        val last = current.montage((40..80).flatMap { listOf(earlier.cues[it].text, script.sentence()) }).last()
        current.silence(20_000)
        current.sayAll(script.sentences(200))

        assertEquals(last.endMs, detect(current, earlier).single().talk!!.lastWordMs)
    }

    @Test
    fun `an episode that goes on with the last scene of the one before it is not cut`() {
        val script = RecapTestScript(43)
        val earlier = RecapTestEpisode().apply { sayAll(script.sentences(300)) }
        val current = RecapTestEpisode()
        current.sayAll((286..299).map { earlier.cues[it].text })
        current.sayAll(script.sentences(14))
        // The first long pause comes when the scene has gone on for a while.
        current.silence(9_000)
        current.sayAll(script.sentences(200))

        assertTrue(detect(current, earlier, hints = OpeningHints()).isEmpty())
    }

    @Test
    fun `an old scene that is over before the new ones begin is a recap whether it is announced or not`() {
        val script = RecapTestScript(44)
        val earlier = RecapTestEpisode().apply { sayAll(script.sentences(300)) }
        for (announcement in listOf("Previously on the show", "Last time at the lodge", null)) {
            val current = RecapTestEpisode()
            announcement?.let(current::say)
            val last = current.montage((270..285).map { earlier.cues[it].text }).last()
            current.silence(4_000)
            current.sayAll(script.sentences(14))
            // The title comes only now.
            current.silence(20_000)
            current.sayAll(script.sentences(200))

            assertEquals("$announcement", last.endMs, detect(current, earlier, hints = OpeningHints()).single().talk!!.lastWordMs)
        }
    }

    @Test
    fun `new scenes that begin without a pause are not skipped with the recap`() {
        val script = RecapTestScript(45)
        val earlier = RecapTestEpisode().apply { sayAll(script.sentences(300)) }
        val current = RecapTestEpisode()
        current.say("Previously on the show")
        val clips = listOf(40..49, 120..129).map { lines -> current.montage(lines.map { earlier.cues[it].text }).also { current.silence(3_500) } }
        current.montage((200..203).map { earlier.cues[it].text })
        val firstNew = current.sayAll(script.sentences(25)).first()
        current.silence(20_000)
        current.sayAll(script.sentences(200))

        val found = detect(current, earlier, hints = OpeningHints()).firstOrNull()

        // What is left of the recap is a few seconds. Those of the new scene would be missed.
        assertEquals(clips.last().last().endMs, found?.talk?.lastWordMs)
        assertTrue(found!!.endMs <= firstNew.startMs)
    }

    @Test
    fun `what is said at the beginning of every episode is no recap`() {
        val script = RecapTestScript(46)
        val rules = script.sentences(16)
        val earlier = Array(3) { RecapTestEpisode().apply { montage(rules); silence(5_000); sayAll(script.sentences(200)) } }
        val current = RecapTestEpisode()
        current.montage(rules)
        current.silence(5_000)
        current.sayAll(script.sentences(200))

        assertTrue(detect(current, *earlier, hints = OpeningHints()).isEmpty())
    }

    @Test
    fun `a recap that nobody announces is told by all of it where its first scenes are not known`() {
        val script = RecapTestScript(48)
        val earlier = RecapTestEpisode().apply { sayAll(script.sentences(300)) }
        val current = RecapTestEpisode()
        // It begins with scenes from further back than the episodes that are known.
        current.montage(script.sentences(22))
        val last = current.montage((40..64).map { earlier.cues[it].text }).last()
        current.silence(14_000)
        current.sayAll(script.sentences(200))

        val recap = detect(current, earlier, hints = OpeningHints(habits = OpeningHabits.MEASURED)).single()

        assertEquals(0L, recap.startMs)
        assertEquals(last.endMs, recap.talk!!.lastWordMs)
        // That is a lot to skip in a show that was not measured.
        assertTrue(detect(current, earlier, hints = OpeningHints(habits = OpeningHabits.OTHERS)).isEmpty())
    }

    @Test
    fun `a title far behind an old scene does not make a recap of the new ones in between`() {
        val script = RecapTestScript(49)
        val earlier = RecapTestEpisode().apply { sayAll(script.sentences(300)) }
        val current = RecapTestEpisode()
        // The end of the episode before is shown again, and the talk goes on.
        current.sayAll((286..289).map { earlier.cues[it].text }, pauseAfterMs = 5_000)
        current.sayAll(script.sentences(40))
        current.silence(14_000)
        current.sayAll(script.sentences(200))

        assertTrue(detect(current, earlier).isEmpty())
    }

    @Test
    fun `a recap ends at the caption credit whatever is said again behind it`() {
        val script = RecapTestScript(50)
        val earlier = RecapTestEpisode().apply { sayAll(script.sentences(300)) }
        for (credit in listOf("Captions by the captioners", "dramatic music continues")) {
            val current = RecapTestEpisode()
            current.say("Previously on the show")
            val last = current.montage((40..80).map { earlier.cues[it].text }).last()
            current.silence(2_000)
            current.say(credit)
            current.silence(4_000)
            // The first new scene begins with the end of an old one.
            val again = current.montage((290..296).map { earlier.cues[it].text }).last()
            current.silence(14_000)
            current.sayAll(script.sentences(200))

            val recap = detect(current, earlier, hints = OpeningHints(habits = OpeningHabits.MEASURED)).single()

            assertEquals(if (credit.startsWith("Captions")) last.endMs else again.endMs, recap.talk!!.lastWordMs)
        }
    }

    @Test
    fun `a viewer who goes past the beginning tells of a recap that nobody announces`() {
        val script = RecapTestScript(47)
        val current = RecapTestEpisode()
        val last = current.montage(script.sentences(30)).last()
        current.silence(8_000)
        current.sayAll(script.sentences(200))
        val wentOn = WentOn(last.endMs + 9_000, wentBack = false)

        for (habits in ALL_HABITS) {
            assertTrue(detect(current, hints = OpeningHints(habits = habits)).isEmpty())
            assertEquals(last.endMs, detect(current, hints = OpeningHints(wentOn = wentOn, habits = habits)).single().talk!!.lastWordMs)
        }
    }

    @Test
    fun `an episode that does not start with a recap keeps its opening`() {
        val script = RecapTestScript(4)
        val earlier = RecapTestEpisode().apply { sayAll(script.sentences(300)) }
        val current = RecapTestEpisode().apply { sayAll(script.sentences(300)) }

        assertTrue(detect(current, earlier).isEmpty())
    }

    @Test
    fun `preview before a break is found and the real scenes are left alone`() {
        val script = RecapTestScript(5)
        val sceneTwo = script.sentences(60)
        val sceneThree = script.sentences(60)

        val episode = RecapTestEpisode()
        val sceneOne = episode.sayAll(script.sentences(150))
        episode.silence(2_000)
        val preview = episode.montage(sceneTwo.subList(10, 13) + sceneThree.subList(30, 33))
        episode.silence(4_000)
        val afterBreak = episode.sayAll(script.sentences(20))
        val realTwo = episode.sayAll(sceneTwo)
        episode.sayAll(script.sentences(40))
        val realThree = episode.sayAll(sceneThree)
        episode.sayAll(script.sentences(40))

        val segments = detect(episode)
        val found = segments.single()

        assertEquals(RecapSegmentKind.PREVIEW, found.kind)
        assertTrue("starts after the scene before it", found.startMs >= sceneOne.last().endMs)
        assertTrue("covers the first preview line", found.startMs <= preview.first().startMs)
        assertTrue("covers the last preview line", found.endMs >= preview.last().endMs)
        assertTrue("stops before the next act", found.endMs <= afterBreak.first().startMs)
        for (line in realTwo + realThree) {
            assertTrue("real scene is untouched", line.endMs <= found.startMs || line.startMs >= found.endMs)
        }
    }

    @Test
    fun `scene that is quoted again later is never skipped`() {
        val script = RecapTestScript(6)
        val episode = RecapTestEpisode()
        episode.sayAll(script.sentences(80))
        // A real scene: the lines that get quoted later are mixed with lines said only once.
        val quoted = script.sentences(4)
        val scene = ArrayList<RecapCue>()
        for (line in quoted) {
            scene.add(episode.say(line, pauseAfterMs = 1_500))
            scene.addAll(episode.sayAll(script.sentences(2), pauseAfterMs = 1_500))
        }
        episode.sayAll(script.sentences(120))
        episode.silence(3_000)
        episode.montage(quoted)
        episode.silence(3_000)
        episode.sayAll(script.sentences(80))

        for (segment in detect(episode)) {
            for (line in scene) {
                assertTrue("real scene is untouched", line.endMs <= segment.startMs || line.startMs >= segment.endMs)
            }
        }
    }

    @Test
    fun `a preview is covered up to clips that are worded differently or have no words`() {
        val script = RecapTestScript(31)
        val sceneTwo = script.sentences(60)
        val sceneThree = script.sentences(60)
        val episode = RecapTestEpisode()
        episode.sayAll(script.sentences(120))
        episode.silence(6_000)
        // The first clip is cut from a longer sentence, and a foreign line follows the last one.
        val start = episode.say(sceneTwo[9].split(" ").dropLast(2).joinToString(" ") + " whatever", pauseAfterMs = 150)
        episode.montage(sceneTwo.subList(10, 14) + sceneThree.subList(30, 32))
        val end = episode.say("[speaking Spanish]")
        episode.silence(7_000)
        val next = episode.say(script.sentence())
        episode.sayAll(script.sentences(40))
        episode.sayAll(sceneTwo)
        episode.sayAll(sceneThree.subList(0, 32))
        episode.say("[speaking Spanish]")
        episode.sayAll(sceneThree.subList(32, 60))

        val found = detect(episode).single()

        assertEquals(RecapSegmentKind.PREVIEW, found.kind)
        assertTrue("covers the first clip", found.startMs <= start.startMs)
        assertTrue("covers the line without words", found.endMs >= end.endMs)
        assertTrue("stops before the next scene", found.endMs <= next.startMs)
    }

    @Test
    fun `a new scene that follows a preview without a pause is kept`() {
        val script = RecapTestScript(32)
        val scene = script.sentences(60)
        val episode = RecapTestEpisode()
        episode.sayAll(script.sentences(120))
        episode.silence(4_000)
        episode.montage(scene.subList(10, 15) + "${scene[15]}.")
        val next = episode.sayAll(script.sentences(60)).first()
        episode.sayAll(scene)

        val found = detect(episode).single()

        assertTrue(found.endMs <= next.startMs)
    }

    @Test
    fun `a preview with only two lines is found when pauses set it apart`() {
        val script = RecapTestScript(33)
        val scene = script.sentences(60)
        val episode = RecapTestEpisode()
        episode.sayAll(script.sentences(120))
        episode.silence(6_000)
        val preview = episode.montage(scene.subList(20, 22))
        episode.silence(14_000)
        val next = episode.sayAll(script.sentences(40)).first()
        episode.sayAll(scene)

        val found = detect(episode).single()

        assertEquals(RecapSegmentKind.PREVIEW, found.kind)
        assertTrue(found.startMs <= preview.first().startMs)
        assertTrue(found.endMs >= preview.last().endMs)
        assertTrue(found.endMs <= next.startMs)
    }

    @Test
    fun `two repeated lines in the middle of a talk are not a preview`() {
        val script = RecapTestScript(34)
        val scene = script.sentences(60)
        val episode = RecapTestEpisode()
        episode.sayAll(script.sentences(80))
        episode.sayAll(scene.subList(20, 22))
        episode.sayAll(script.sentences(40))
        episode.sayAll(scene)

        assertTrue(detect(episode).isEmpty())
    }

    @Test
    fun `one preview alone has to be announced or confirmed where they are not known to come before every break`() {
        for ((announcement, isAnnounced) in listOf(null to false, "Coming up on 30 seconds" to false, "Coming up" to true)) {
            val script = RecapTestScript(48)
            val scene = script.sentences(60)
            val episode = RecapTestEpisode()
            episode.sayAll(script.sentences(200))
            episode.silence(6_000)
            announcement?.let(episode::say)
            val last = episode.montage(scene.subList(10, 14)).last()
            episode.silence(9_000)
            episode.sayAll(script.sentences(40))
            episode.sayAll(scene)

            for (habits in ALL_HABITS) {
                val found = detect(episode, hints = OpeningHints(habits = habits)).single()
                assertEquals(last.endMs, found.talk!!.lastWordMs)
                assertEquals("$announcement", isAnnounced || !habits.isCareful, found.isCertain)
            }
        }
    }

    @Test
    fun `what is said time and again is a ceremony`() {
        val script = RecapTestScript(49)
        val vote = script.sentences(8)
        val episode = RecapTestEpisode()
        val votes = List(6) {
            episode.sayAll(script.sentences(200))
            episode.silence(6_000)
            episode.montage(vote).last().also { episode.silence(9_000) }
        }

        val found = RecapDetector.search(episode.text(), emptyList(), hints = OpeningHints())

        // The last ones are not said again that often.
        val held = votes.dropLast(3)
        assertTrue(found.segments.none { part -> held.any { it.startMs in part.startMs..part.endMs } })
        for (last in held) assertNull(found.previewEndingAt(last.endMs + 4_000))
    }

    @Test
    fun `before a black screen a single line that comes again is only enough in a show that is known for previews`() {
        for (comingAgain in listOf(1, 3)) {
            val script = RecapTestScript(50)
            val scene = script.sentences(60)
            val episode = RecapTestEpisode()
            episode.sayAll(script.sentences(200))
            episode.silence(3_000)
            val last = episode.montage(script.sentences(3) + scene.subList(10, 10 + comingAgain)).last()
            episode.silence(5_000)
            episode.sayAll(script.sentences(40))
            episode.sayAll(scene)

            for (habits in ALL_HABITS) {
                val found = RecapDetector.search(episode.text(), emptyList(), hints = OpeningHints(habits = habits)).previewEndingAt(last.endMs + 2_000)
                assertEquals(last.endMs.takeIf { comingAgain > 1 || !habits.isCareful }, found?.talk?.lastWordMs)
            }
        }
    }

    @Test
    fun `a scene that was in the teaser at the start is kept`() {
        val script = RecapTestScript(35)
        val scene = script.sentences(8)
        val episode = RecapTestEpisode()
        // The teaser shows four lines of the scene; two others come back near the end.
        episode.montage(scene.subList(0, 4))
        episode.silence(5_000)
        episode.sayAll(script.sentences(80))
        episode.silence(4_000)
        val original = episode.montage(scene)
        episode.silence(4_000)
        episode.sayAll(script.sentences(80))
        episode.sayAll(scene.subList(6, 8))
        episode.sayAll(script.sentences(20))

        val found = detect(episode)

        assertTrue(found.none { it.startMs < original.last().endMs && it.endMs > original.first().startMs })
    }

    @Test
    fun `everyday phrases that happen to repeat are not treated as previews`() {
        val script = RecapTestScript(7)
        val episode = RecapTestEpisode()
        repeat(12) {
            episode.sayAll(script.sentences(25))
            episode.say("oh my god")
            episode.say("i do not know what to do")
        }
        assertTrue(detect(episode).isEmpty())
    }

    /** Opens with a trailer behind its [firstLines]. Every fifth line in it is said again in one of the scenes to come. */
    private class WithTrailer(seed: Long, vararg firstLines: String) {
        private val script = RecapTestScript(seed)
        private val scenes = script.sentences(400)
        private val trailer = List(64) { if (it % 5 == 4) scenes[40 + it * 5] else script.sentence() }
        val episode = RecapTestEpisode()
        val last: RecapCue

        /** Some episode in which all of that trailer was said as well. */
        val before = RecapTestEpisode().apply { sayAll(script.sentences(100) + trailer + script.sentences(100)) }

        init {
            last = episode.montage(firstLines.toList() + trailer).last()
            episode.silence(16_000)
            episode.sayAll(scenes)
        }
    }

    @Test
    fun `nothing of a trailer that an episode opens with is found, whatever there is to go by`() {
        for (name in listOf(RecapTestScript.MEASURED_NAME, "The Show", null)) for (episodesBack in listOf(1, EarlierEpisode.OF_EARLIER_SEASON)) {
            // The narrator can begin it with the name of the show, like a recap.
            val opening = WithTrailer(seed = 63, *listOfNotNull(name).toTypedArray())
            // The viewer can have gone past it.
            val wentOn = WentOn(opening.last.endMs + 9_000, wentBack = false)
            for (needsAnnouncement in listOf(true, false)) {
                val found = RecapDetector.search(
                    opening.episode.text(),
                    listOf(EarlierEpisode(opening.before.text(), episodesBack)),
                    hints = OpeningHints(name, wentOn = wentOn, needsAnnouncement = needsAnnouncement),
                )
                assertEquals("$name", listOf(RecapSegmentKind.RECAP).filterNot { needsAnnouncement }, found.segments.map { it.kind })
                assertFalse(found.canMissRecap)
            }
        }
    }

    @Test
    fun `an episode that needs to announce its recap has one only where it does`() {
        for (name in listOf(RecapTestScript.MEASURED_NAME, "The Show")) for (firstLine in listOf("Previously on the show", name)) {
            val opening = WithTrailer(seed = 64, firstLine)

            val found = detect(opening.episode, hints = OpeningHints(name, needsAnnouncement = true))

            val expected = listOf(RecapSegmentKind.RECAP to opening.last.endMs).filter { firstLine != name }
            assertEquals("$firstLine, in $name", expected, found.map { it.kind to it.talk!!.lastWordMs })
        }
    }

    @Test
    fun `an episode that says that it is a reunion has a recap only where it announces one`() {
        for (habits in ALL_HABITS) for ((firstLines, hasRecap) in listOf(
            arrayOf("Good evening") to true,
            arrayOf("Tonight, on the first part of the tell all") to false,
            arrayOf("One", "Two", "Three", "Four", "Five", "It is time for the Tell-All") to false,
            arrayOf("Previously on the tell all") to true,
            arrayOf("Welcome to the tell all", "Previously on the show") to true,
            // This is said of other reunions, too.
            arrayOf("It was a family reunion") to true,
            arrayOf("She could tell", "All of us could") to true,
        )) {
            val opening = WithTrailer(seed = 61, *firstLines)
            for (isBeforeKnown in listOf(true, false)) {
                val before = if (isBeforeKnown) listOf(EarlierEpisode(opening.before.text(), 1)) else emptyList()
                val found = RecapDetector.search(opening.episode.text(), before, hints = OpeningHints(habits = habits))

                val what = "${firstLines.toList()} $isBeforeKnown"
                val isAnnounced = firstLines.any { it.startsWith("Previously") }
                val expected = listOf(opening.last.endMs).filter { hasRecap && (isBeforeKnown || isAnnounced) }
                assertEquals(what, expected, found.segments.map { it.talk!!.lastWordMs })
                // Without the episode before, the words of a recap that nothing announces look like any other.
                assertEquals(what, hasRecap && expected.isEmpty(), found.canMissRecap)
            }
        }
    }

    @Test
    fun `a recap that is announced can be missing whatever episodes are known`() {
        for (habits in ALL_HABITS) for (firstLine in listOf("Previously on the show", "Good morning to all of you")) for (episodesBack in listOf(1, 2)) {
            // Nobody stops talking for long enough to tell where it ends.
            val script = RecapTestScript(67)
            val episode = RecapTestEpisode().apply { sayAll(listOf(firstLine) + script.sentences(400)) }
            val before = RecapTestEpisode().apply { sayAll(script.sentences(400)) }

            val found = RecapDetector.search(episode.text(), listOf(EarlierEpisode(before.text(), episodesBack)), hints = OpeningHints(habits = habits))

            assertEquals(emptyList<RecapSegment>(), found.segments)
            assertEquals(firstLine.startsWith("Previously") || episodesBack > 1, found.canMissRecap)
        }
    }

    @Test
    fun `there are no previews in the first five minutes`() {
        val script = RecapTestScript(66)
        val scene = script.sentences(60)
        val episode = RecapTestEpisode()
        fun preview(from: Int): RecapCue {
            episode.silence(6_000)
            return episode.montage(scene.subList(from, from + 8)).last().also { episode.silence(9_000) }
        }
        episode.sayAll(script.sentences(80))
        val early = preview(from = 10)
        episode.sayAll(script.sentences(40))
        val late = preview(from = 30)
        episode.sayAll(script.sentences(40))
        episode.sayAll(scene)
        assertTrue(early.endMs < SeasonOpening.OVER_MS && late.startMs > SeasonOpening.OVER_MS)

        for (habits in ALL_HABITS) for (needsAnnouncement in listOf(true, false)) {
            val found = RecapDetector.search(episode.text(), emptyList(), hints = OpeningHints(habits = habits, needsAnnouncement = needsAnnouncement))

            assertEquals(listOf(late.endMs), found.segments.map { it.talk!!.lastWordMs })
            // A black screen changes nothing about that.
            assertNull(found.previewEndingAt(early.endMs + 2_000))
            assertEquals(late.endMs, found.previewEndingAt(late.endMs + 2_000)?.talk?.lastWordMs)
        }
    }

    @Test
    fun `sound descriptions and speaker labels do not count as words`() {
        assertTrue(RecapText.words("[dramatic music]").isEmpty())
        assertTrue(RecapText.words("\u266A la la la \u266A").isEmpty())
        assertEquals(listOf("i", "am", "going", "to", "be", "late"), RecapText.words("ANNA: I'm gonna be late!"))
        assertEquals(listOf("you", "are", "here"), RecapText.words("<i>Uh, you're here.</i>"))
        assertTrue(RecapText.marksUnheardSpeech("[speaking Spanish]"))
        assertTrue(!RecapText.marksUnheardSpeech("[door slams]"))
    }

    @Test
    fun `episode text survives being saved and loaded`() {
        val script = RecapTestScript(8)
        val episode = RecapTestEpisode().apply {
            sayAll(script.sentences(30))
            say("[applause]")
            say("Captions by someone")
        }
        val original = episode.text()
        val restored = RecapEpisodeText.decode(original.encode())

        assertNotNull(restored)
        assertEquals(original.lineCount, restored!!.lineCount)
        assertEquals(original.encode(), restored.encode())
        assertNull(RecapEpisodeText.decode("something else"))
    }

    private companion object {
        val ALL_HABITS = listOf(OpeningHabits.MEASURED, OpeningHabits.OTHERS)
    }
}
