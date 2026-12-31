package com.nuvio.tv.core.recap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickOpeningTest {

    private fun QuickOpening.begin(cues: List<RecapCue>) = begin(cues.map { it.startMs..it.endMs })

    /** Reads one line after the other, in the order asked for, until the end is clear. Returns how many that took. */
    private fun QuickOpening.readUntilClear(cues: List<RecapCue>, left: MutableSet<Int> = cues.indices.toMutableSet()): Int {
        while (opening == null && left.isNotEmpty()) {
            val index = next { it in left } ?: left.first()
            left.remove(index)
            onRead(index, cues[index])
        }
        return cues.size - left.size
    }

    private fun recapOf(cues: List<RecapCue>, vararg earlier: RecapTestEpisode, hints: OpeningHints): RecapSegment? =
        RecapDetector.search(RecapEpisodeText.from(cues), earlier.map { EarlierEpisode(it.text(), 1) }, hints = hints).segments
            .firstOrNull { it.kind == RecapSegmentKind.RECAP }

    /** Whatever recaps of the show are usually like. */
    private fun withAllHabits(test: (OpeningHints) -> Unit) {
        for (habits in listOf(OpeningHabits.MEASURED, OpeningHabits.OTHERS)) test(OpeningHints(habits = habits))
    }

    @Test
    fun `the end of a recap is clear long before all of its lines have been read`() = withAllHabits { hints ->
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
        val quick = QuickOpening(hints).apply {
            compareWith(EarlierEpisode(earlier.text(), 1))
            begin(current.cues)
        }

        val reads = quick.readUntilClear(current.cues)

        assertTrue("$reads of ${current.cues.size} lines read", reads <= 20)
        assertEquals(last.endMs, quick.opening!!.talk!!.lastWordMs)
        assertEquals(recapOf(current.cues, earlier, hints = hints)!!.talk, quick.opening!!.talk)
    }

    @Test
    fun `sounds over the title card do not hide the pause`() = withAllHabits { hints ->
        val script = RecapTestScript(52)
        val earlier = RecapTestEpisode().apply { sayAll(script.sentences(300)) }
        val current = RecapTestEpisode()
        current.say("Previously on the show")
        val last = current.montage((40..90).map { earlier.cues[it].text }).last()
        current.silence(4_000)
        current.say("[dramatic music]", pauseAfterMs = 4_000)
        current.say("[crowd cheering]", pauseAfterMs = 5_000)
        current.sayAll(script.sentences(40))
        val quick = QuickOpening(hints).apply {
            compareWith(EarlierEpisode(earlier.text(), 1))
            begin(current.cues)
        }

        val reads = quick.readUntilClear(current.cues)

        assertTrue("$reads of ${current.cues.size} lines read", reads <= 25)
        assertEquals(last.endMs, quick.opening!!.talk!!.lastWordMs)
        assertEquals(recapOf(current.cues, earlier, hints = hints)!!.talk, quick.opening!!.talk)
    }

    @Test
    fun `a recap that nobody announces is told by what is said in it`() = withAllHabits { hints ->
        val script = RecapTestScript(53)
        val earlier = RecapTestEpisode().apply { sayAll(script.sentences(300)) }
        val current = RecapTestEpisode()
        val last = current.montage((40..90).map { earlier.cues[it].text }).last()
        current.silence(12_000)
        current.sayAll(script.sentences(40))
        val quick = QuickOpening(hints).apply {
            compareWith(EarlierEpisode(earlier.text(), 1))
            begin(current.cues)
        }

        val reads = quick.readUntilClear(current.cues)

        assertTrue("$reads of ${current.cues.size} lines read", reads <= 30)
        assertEquals(last.endMs, quick.opening!!.talk!!.lastWordMs)
    }

    @Test
    fun `a line that can be the caption credit by its times is read first, and settles the end`() {
        val script = RecapTestScript(59)
        val earlier = RecapTestEpisode().apply { sayAll(script.sentences(300)) }
        val current = RecapTestEpisode()
        current.say("Previously on the show")
        val last = current.montage((40..80).map { earlier.cues[it].text }).last()
        val creditMs = last.endMs + 4_000
        current.cues += RecapCue(creditMs, creditMs + 3_000, "Captions by the captioners")
        current.cues += RecapCue(creditMs + 3_000, creditMs + 6_000, "Captions paid for by the show")
        current.silence(16_000)
        // Old words and a longer pause speak for a later end.
        current.montage((290..296).map { earlier.cues[it].text })
        current.silence(20_000)
        current.sayAll(script.sentences(40))
        val hints = OpeningHints(habits = OpeningHabits.MEASURED)
        val quick = QuickOpening(hints).apply {
            compareWith(EarlierEpisode(earlier.text(), 1))
            begin(current.cues)
        }

        assertTrue("silence, as far as is known", quick.spokenTimes.none { creditMs in it })
        val reads = quick.readUntilClear(current.cues)

        assertTrue("$reads of ${current.cues.size} lines read", reads <= 9)
        assertEquals(last.endMs, quick.opening!!.talk!!.lastWordMs)
        assertEquals(recapOf(current.cues, earlier, hints = hints)!!.talk, quick.opening!!.talk)
    }

    @Test
    fun `an earlier end that is a little less likely is looked into before the later one is taken`() {
        val script = RecapTestScript(60)
        val earlier = RecapTestEpisode().apply { sayAll(script.sentences(300)) }
        val current = RecapTestEpisode()
        current.say("Previously on the show")
        // Its first scenes are of an episode that is not known, so its first words tell little.
        current.montage(script.sentences(10))
        val last = current.montage((40..65).map { earlier.cues[it].text }).last()
        current.silence(14_000)
        current.sayAll(script.sentences(16))
        current.silence(26_000)
        current.sayAll(script.sentences(40))
        val hints = OpeningHints(habits = OpeningHabits.MEASURED)
        val quick = QuickOpening(hints).apply {
            compareWith(EarlierEpisode(earlier.text(), 1))
            begin(current.cues)
        }

        quick.readUntilClear(current.cues)

        assertEquals(last.endMs, quick.opening!!.talk!!.lastWordMs)
    }

    @Test
    fun `the first lines tell whether a recap is announced`() = withAllHabits { hints ->
        for (isAnnounced in listOf(true, false)) {
            val current = RecapTestEpisode()
            if (isAnnounced) current.say("Previously on the show")
            current.sayAll(RecapTestScript(58).sentences(40))
            fun quick() = QuickOpening(hints).apply { begin(current.cues) }

            val inTurn = quick()
            assertNull(inTurn.isAnnounced)
            inTurn.onRead(0, current.cues[0])
            // It can still come in the second or the third one.
            assertEquals(if (isAnnounced) true else null, inTurn.isAnnounced)

            val lastFirst = quick()
            for (index in 5 downTo 1) lastFirst.onRead(index, current.cues[index])
            assertNull(lastFirst.isAnnounced)
            lastFirst.onRead(0, current.cues[0])
            assertEquals(isAnnounced, lastFirst.isAnnounced)
        }
    }

    @Test
    fun `an episode that begins with a scene has no recap`() = withAllHabits { hints ->
        val script = RecapTestScript(54)
        val earlier = RecapTestEpisode().apply { sayAll(script.sentences(300)) }
        val current = RecapTestEpisode()
        current.sayAll(script.sentences(30))
        current.silence(12_000)
        current.sayAll(script.sentences(40))
        val quick = QuickOpening(hints).apply {
            compareWith(EarlierEpisode(earlier.text(), 1))
            begin(current.cues)
        }

        assertEquals("all lines are read", current.cues.size, quick.readUntilClear(current.cues))
        assertNull(quick.opening)
    }

    @Test
    fun `an episode that needs to announce its recap has nothing more to tell once its first lines do not`() = withAllHabits { hints ->
        val script = RecapTestScript(61)
        val opening = script.sentences(64)
        val earlier = RecapTestEpisode().apply { sayAll(opening) }
        for (isAnnounced in listOf(true, false)) {
            val current = RecapTestEpisode()
            if (isAnnounced) current.say("Previously on the show")
            val last = current.montage(opening).last()
            current.silence(16_000)
            current.sayAll(script.sentences(40))
            val quick = QuickOpening(OpeningHints(habits = hints.habits, needsAnnouncement = true)).apply {
                compareWith(EarlierEpisode(earlier.text(), EarlierEpisode.OF_EARLIER_SEASON))
                begin(current.cues)
            }
            for (index in 0..2) quick.onRead(index, current.cues[index])

            assertEquals(isAnnounced, quick.isAnnounced)
            assertEquals(false.takeUnless { isAnnounced }, quick.canBeUnannounced)
            assertEquals(isAnnounced, quick.next { true } != null)
            quick.readUntilClear(current.cues)
            assertEquals(last.endMs.takeIf { isAnnounced }, quick.opening?.talk?.lastWordMs)
        }
    }

    @Test
    fun `a recap that nothing announces is only told once the first lines have shown that this is no reunion`() = withAllHabits { hints ->
        val script = RecapTestScript(62)
        val opening = script.sentences(64)
        val earlier = RecapTestEpisode().apply { sayAll(opening) }
        for (tellsAt in listOf(null, 0, 2, 5)) {
            val current = RecapTestEpisode()
            val last = current.montage(opening.mapIndexed { index, line -> if (index == tellsAt) "Welcome to the tell all" else line }).last()
            current.silence(16_000)
            current.sayAll(script.sentences(40))
            val quick = QuickOpening(hints).apply {
                compareWith(EarlierEpisode(earlier.text(), 1))
                begin(current.cues)
            }
            // The line that tells it is the last one to be read.
            val lastRead = tellsAt ?: 5
            for (index in current.cues.indices.filter { it != lastRead }) quick.onRead(index, current.cues[index])
            assertNull("$tellsAt", quick.opening)
            assertNull("$tellsAt", quick.canBeUnannounced)

            assertEquals(lastRead, quick.next { it == lastRead })
            quick.onRead(lastRead, current.cues[lastRead])

            assertEquals(tellsAt == null, quick.canBeUnannounced)
            assertEquals(last.endMs.takeIf { tellsAt == null }, quick.opening?.talk?.lastWordMs)
            assertNull(quick.next { true })
        }
    }

    @Test
    fun `without earlier episodes the pauses alone have to tell`() = withAllHabits { hints ->
        val script = RecapTestScript(55)
        val sentences = script.sentences(90)
        for (secondPauseMs in listOf(500L, 16_000L)) {
            val current = RecapTestEpisode()
            current.say("Previously on the show")
            val last = current.montage(sentences.take(42)).last()
            current.silence(16_000)
            current.montage(sentences.subList(42, 50))
            current.silence(secondPauseMs)
            current.sayAll(sentences.drop(50))
            val quick = QuickOpening(hints).apply { begin(current.cues) }

            val reads = quick.readUntilClear(current.cues)

            assertTrue("$reads lines read", reads <= 15)
            assertEquals("the earlier one of two", last.endMs, quick.opening!!.talk!!.lastWordMs)
            assertEquals(recapOf(current.cues, hints = hints)!!.talk, quick.opening!!.talk)
        }
    }

    @Test
    fun `nothing is said to be the end of a recap when no pause looks like it`() {
        val script = RecapTestScript(57)
        val current = RecapTestEpisode()
        current.say("Previously on the show")
        current.montage(script.sentences(12))
        current.silence(6_000)
        current.sayAll(script.sentences(80))
        val quick = QuickOpening(OpeningHints(habits = OpeningHabits.MEASURED)).apply { begin(current.cues) }

        quick.readUntilClear(current.cues)

        assertNull(quick.opening)
    }

    @Test
    fun `an earlier episode that arrives late still settles it`() = withAllHabits { hints ->
        val script = RecapTestScript(56)
        val earlier = RecapTestEpisode().apply { sayAll(script.sentences(300)) }
        val current = RecapTestEpisode()
        current.say("Previously on the show")
        current.montage((40..80).map { earlier.cues[it].text })
        current.silence(16_000)
        val last = current.montage((200..208).map { earlier.cues[it].text }).last()
        current.silence(16_000)
        current.sayAll(script.sentences(40))
        val quick = QuickOpening(hints).apply { begin(current.cues) }
        val left = current.cues.indices.toMutableSet()
        quick.readUntilClear(current.cues, left)
        assertTrue("two pauses are about as likely", quick.opening!!.talk!!.lastWordMs < last.endMs)

        quick.compareWith(EarlierEpisode(earlier.text(), 1))

        assertNull("the words tell more, and have to be read first", quick.opening)
        val reads = quick.readUntilClear(current.cues, left)
        assertEquals(last.endMs, quick.opening!!.talk!!.lastWordMs)
        assertTrue("$reads of ${current.cues.size} lines read", reads <= 25)
    }
}
