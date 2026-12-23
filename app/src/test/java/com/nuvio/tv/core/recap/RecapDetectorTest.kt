package com.nuvio.tv.core.recap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecapDetectorTest {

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

        val segments = RecapDetector.detect(third.text(), listOf(first.text(), second.text()))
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

        val recap = RecapDetector.detect(current.text(), listOf(earlier.text()))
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

        val recap = RecapDetector.detect(current.text(), emptyList()).single()

        assertEquals(RecapSegmentKind.RECAP, recap.kind)
        assertEquals(0L, recap.startMs)
        assertTrue(recap.endMs >= recapLines.last().endMs)
        assertTrue(recap.endMs <= newLines.first().startMs)
    }

    @Test
    fun `no recap is reported without earlier episodes when nothing shows its end`() {
        val script = RecapTestScript(3)
        val current = RecapTestEpisode()
        current.say("Previously on the show")
        current.montage(script.sentences(12))
        current.silence(6_000)
        current.sayAll(script.sentences(200))

        assertTrue(RecapDetector.detect(current.text(), emptyList()).isEmpty())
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

        val recap = RecapDetector.detect(current.text(), listOf(earlier.text())).single()

        assertTrue(recap.endMs >= lastClip.last().endMs)
        assertTrue(recap.endMs <= newLines.first().startMs)
    }

    @Test
    fun `an episode that does not start with a recap keeps its opening`() {
        val script = RecapTestScript(4)
        val earlier = RecapTestEpisode().apply { sayAll(script.sentences(300)) }
        val current = RecapTestEpisode().apply { sayAll(script.sentences(300)) }

        assertTrue(RecapDetector.detect(current.text(), listOf(earlier.text())).isEmpty())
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

        val segments = RecapDetector.detect(episode.text(), emptyList())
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

        for (segment in RecapDetector.detect(episode.text(), emptyList())) {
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
        episode.sayAll(script.sentences(80))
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

        val found = RecapDetector.detect(episode.text(), emptyList()).single()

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
        episode.sayAll(script.sentences(80))
        episode.silence(4_000)
        episode.montage(scene.subList(10, 15) + "${scene[15]}.")
        val next = episode.sayAll(script.sentences(60)).first()
        episode.sayAll(scene)

        val found = RecapDetector.detect(episode.text(), emptyList()).single()

        assertTrue(found.endMs <= next.startMs)
    }

    @Test
    fun `a preview with only two lines is found when pauses set it apart`() {
        val script = RecapTestScript(33)
        val scene = script.sentences(60)
        val episode = RecapTestEpisode()
        episode.sayAll(script.sentences(80))
        episode.silence(6_000)
        val preview = episode.montage(scene.subList(20, 22))
        episode.silence(14_000)
        val next = episode.sayAll(script.sentences(40)).first()
        episode.sayAll(scene)

        val found = RecapDetector.detect(episode.text(), emptyList()).single()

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

        assertTrue(RecapDetector.detect(episode.text(), emptyList()).isEmpty())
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

        val found = RecapDetector.detect(episode.text(), emptyList())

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
        assertTrue(RecapDetector.detect(episode.text(), emptyList()).isEmpty())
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
}
