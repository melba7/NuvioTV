package com.nuvio.tv.core.recap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickOpeningTest {

    private fun QuickOpening.begin(cues: List<RecapCue>) = begin(cues.map { it.startMs..it.endMs })

    /** Reads one line after the other, in the order asked for, until the end is clear. Returns how many that took. */
    private fun QuickOpening.readUntilClear(cues: List<RecapCue>): Int {
        val left = cues.indices.toMutableSet()
        while (opening == null && left.isNotEmpty()) {
            val index = next { it in left } ?: left.first()
            left.remove(index)
            onRead(index, cues[index])
        }
        return cues.size - left.size
    }

    private fun recapOf(cues: List<RecapCue>, vararg earlier: RecapTestEpisode): RecapSegment? =
        RecapDetector.detect(RecapEpisodeText.from(cues), earlier.map { it.text() }).firstOrNull { it.kind == RecapSegmentKind.RECAP }

    @Test
    fun `the end of a recap is clear long before all of its lines have been read`() {
        val script = RecapTestScript(51)
        val earlier = RecapTestEpisode().apply { sayAll(script.sentences(300)) }
        val current = RecapTestEpisode()
        current.say("Previously on the show")
        current.montage((40..62).map { earlier.cues[it].text })
        // The scenes of a recap are apart as well.
        current.silence(9_000)
        val last = current.montage((200..222).map { earlier.cues[it].text }).last()
        current.silence(12_000)
        current.sayAll(script.sentences(40))
        val quick = QuickOpening().apply {
            compareWith(earlier.text())
            begin(current.cues)
        }

        val reads = quick.readUntilClear(current.cues)

        assertTrue("$reads of ${current.cues.size} lines read", reads <= 20)
        assertEquals(last.endMs, quick.opening!!.talk!!.lastWordMs)
        assertEquals(recapOf(current.cues, earlier)!!.talk, quick.opening!!.talk)
    }

    @Test
    fun `sounds over the title card do not hide the pause`() {
        val script = RecapTestScript(52)
        val earlier = RecapTestEpisode().apply { sayAll(script.sentences(300)) }
        val current = RecapTestEpisode()
        current.say("Previously on the show")
        val last = current.montage((40..90).map { earlier.cues[it].text }).last()
        current.silence(4_000)
        current.say("[dramatic music]", pauseAfterMs = 4_000)
        current.say("[crowd cheering]", pauseAfterMs = 5_000)
        current.sayAll(script.sentences(40))
        val quick = QuickOpening().apply {
            compareWith(earlier.text())
            begin(current.cues)
        }

        val reads = quick.readUntilClear(current.cues)

        assertTrue("$reads of ${current.cues.size} lines read", reads <= 25)
        assertEquals(last.endMs, quick.opening!!.talk!!.lastWordMs)
        assertEquals(recapOf(current.cues, earlier)!!.talk, quick.opening!!.talk)
    }

    @Test
    fun `a recap that nobody announces is told by what is said in it`() {
        val script = RecapTestScript(53)
        val earlier = RecapTestEpisode().apply { sayAll(script.sentences(300)) }
        val current = RecapTestEpisode()
        val last = current.montage((40..90).map { earlier.cues[it].text }).last()
        current.silence(12_000)
        current.sayAll(script.sentences(40))
        val quick = QuickOpening().apply {
            compareWith(earlier.text())
            begin(current.cues)
        }

        val reads = quick.readUntilClear(current.cues)

        assertTrue("$reads of ${current.cues.size} lines read", reads <= 30)
        assertEquals(last.endMs, quick.opening!!.talk!!.lastWordMs)
    }

    @Test
    fun `an episode that begins with a scene has no recap`() {
        val script = RecapTestScript(54)
        val earlier = RecapTestEpisode().apply { sayAll(script.sentences(300)) }
        val current = RecapTestEpisode()
        current.sayAll(script.sentences(30))
        current.silence(12_000)
        current.sayAll(script.sentences(40))
        val quick = QuickOpening().apply {
            compareWith(earlier.text())
            begin(current.cues)
        }

        assertEquals("all lines are read", current.cues.size, quick.readUntilClear(current.cues))
        assertNull(quick.opening)
    }

    @Test
    fun `without earlier episodes only a clear title card tells`() {
        val script = RecapTestScript(55)
        fun episode(secondPauseMs: Long) = RecapTestEpisode().apply {
            say("Previously on the show")
            montage(script.sentences(42))
            silence(16_000)
            montage(script.sentences(8))
            silence(secondPauseMs)
            sayAll(script.sentences(40))
        }.cues
        val twoPauses = QuickOpening().apply { begin(episode(16_000)) }
        val onePause = QuickOpening().apply { begin(episode(500)) }

        twoPauses.readUntilClear(episode(16_000))
        val reads = onePause.readUntilClear(episode(500))

        assertNull(twoPauses.opening)
        assertNotNull(onePause.opening)
        assertTrue("$reads lines read", reads <= 10)
    }

    @Test
    fun `an earlier episode that arrives late still settles it`() {
        val script = RecapTestScript(56)
        val earlier = RecapTestEpisode().apply { sayAll(script.sentences(300)) }
        val current = RecapTestEpisode()
        current.say("Previously on the show")
        current.montage((40..80).map { earlier.cues[it].text })
        current.silence(16_000)
        val last = current.montage((200..208).map { earlier.cues[it].text }).last()
        current.silence(16_000)
        current.sayAll(script.sentences(40))
        val quick = QuickOpening().apply { begin(current.cues) }
        quick.readUntilClear(current.cues)
        assertNull("two pauses are about as likely", quick.opening)

        quick.compareWith(earlier.text())

        assertEquals(last.endMs, quick.opening!!.talk!!.lastWordMs)
    }
}
