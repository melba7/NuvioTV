package com.nuvio.tv.core.recap

import kotlin.math.abs
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TitleCardTest {
    private val nothing: (Long) -> RecapSegment? = { null }

    /** One that nobody knows yet. */
    private val newCard = Random(5).let { random -> TitleCard(IntArray(72) { 60 + random.nextInt(120) }) }

    /** An episode with its recap, a title card and the first new scenes. */
    private inner class Opening(card: TitleCard?, recapUntilMs: Long = 120_000, seed: Int = 0) {
        private val film = SizeFilm()
        private val seen = LookFilm()
        val log = film.log
        val looks = PictureLooks()

        /** The first picture of the first new scene. */
        val newSceneMs: Long

        init {
            var place = seed * 100
            while (film.nextMs < recapUntilMs) {
                film.shot(until = minOf(recapUntilMs, film.nextMs + 2_300))
                seen.shot(film.nextMs, place = ++place, camera = 1)
            }
            film.card(until = recapUntilMs + 4_500)
            if (card != null) seen.card(film.nextMs, card) else seen.shot(film.nextMs, place = ++place, camera = 1)
            newSceneMs = film.scene(until = 240_000)
            seen.scene(untilMs = 240_000, place = ++place)
            seen.looks(everythingIn = 0L..0L).forEach { looks.add(it) }
        }

        fun endOf(lastWordMs: Long, nextMs: Long, cards: TitleCards = TitleCards()): Long =
            PartPlanner(cards = cards).plan(listOf(recap(lastWordMs, nextMs)), nothing, log, positionMs = lastWordMs, looks).single().endMs
    }

    private fun recap(lastWordMs: Long, nextMs: Long) = RecapSegment(
        startMs = 0, endMs = minOf(lastWordMs + 5_000, nextMs), RecapSegmentKind.RECAP, matchedLines = 9, judgedLines = 10,
        talk = RecapSegment.Talk(0, 1_500, lastWordMs, nextMs),
    )

    @Test
    fun `a title card tells where a recap ends whatever the words say`() {
        for (card in TitleCard.KNOWN) {
            val opening = Opening(card)
            assertEquals(opening.newSceneMs, opening.endOf(lastWordMs = 118_000, nextMs = 130_000))
            // The next words belong to the recap as well, or to the second new scene.
            assertEquals(opening.newSceneMs, opening.endOf(lastWordMs = 70_000, nextMs = 73_000))
            assertEquals(opening.newSceneMs, opening.endOf(lastWordMs = 150_000, nextMs = 152_000))
        }
        val without = Opening(card = null)
        assertTrue(without.endOf(lastWordMs = 70_000, nextMs = 73_000) < 74_000)
    }

    @Test
    fun `a card that nobody knows is learned from two episodes`() {
        var seen = emptyList<TitleCards.Seen>()
        for (episode in 3..5) {
            val opening = Opening(newCard, recapUntilMs = 100_000L + episode * 5_000, seed = episode)
            val cards = TitleCards(seen, season = 2, episode)
            val endOfWords = opening.newSceneMs - 40_000
            val isKnown = opening.endOf(endOfWords - 5_000, endOfWords, cards) == opening.newSceneMs
            assertEquals(episode == 5, isKnown)
            // Where the words are right the card stands right before the end that the sizes show.
            assertEquals(opening.newSceneMs, opening.endOf(opening.newSceneMs - 6_500, opening.newSceneMs + 5_000, cards))
            // Kept until the next episode.
            seen = TitleCards.added(seen, TitleCards.Seen.decode(cards.ofThisEpisode!!.encode())!!)
            assertEquals(episode - 2, seen.size)
        }
        assertTrue(TitleCards(seen, season = 2, episode = 6).isOneExpected)
        assertFalse(TitleCards(seen, season = 3, episode = 1).isOneExpected)
        // The same episode once more tells nothing new.
        assertEquals(3, TitleCards.added(seen, seen.last()).size)
        val once = TitleCards(seen.take(1), season = 2, episode = 6)
        assertFalse(Opening(newCard).looks.between(122_000, 124_000).any { once.isOneIn(it) })
        assertFalse(once.isOneExpected)
    }

    @Test
    fun `what is different in every episode is no title card`() {
        var seen = emptyList<TitleCards.Seen>()
        for (episode in 3..9) {
            val opening = Opening(card = null, seed = episode)
            val cards = TitleCards(seen, season = 2, episode)
            assertTrue(opening.endOf(lastWordMs = 70_000, nextMs = 73_000, cards) < 74_000)
            opening.endOf(lastWordMs = 118_000, nextMs = 130_000, cards)
            seen = TitleCards.added(seen, cards.ofThisEpisode!!)
        }
        assertEquals(7, seen.size)
    }

    @Test
    fun `a black screen is no title card`() {
        val cards = TitleCards(season = 1, episode = 2)
        cards.learnFrom(PictureLook(120_000, ByteArray(PictureLook.FIELDS) { if (it < PictureLook.BRIGHTNESS_FIELDS) 17 else 127 }))
        assertNull(cards.ofThisEpisode)
    }

    @Test
    fun `a card that does not move at all is learned too, although its pictures are as small as black ones`() {
        val film = SizeFilm()
        film.scene(until = 120_000)
        film.black(lengthMs = 4_500)
        val newSceneMs = film.scene(until = 160_000)
        val seen = LookFilm()
        seen.scene(untilMs = 120_000, place = 1)
        seen.card(newSceneMs, newCard)
        seen.scene(untilMs = 160_000, place = 2)
        val looks = PictureLooks()
        seen.looks(everythingIn = 0L..0L).forEach { looks.add(it) }
        val cards = TitleCards(season = 2, episode = 3)
        val planner = PartPlanner(cards = cards)
        val part = listOf(recap(lastWordMs = 118_000, nextMs = 150_000))

        assertEquals(newSceneMs, planner.plan(part, nothing, film.log, positionMs = 118_000, looks).single().endMs)

        assertTrue(planner.isEndSettled(part, looks))
        assertTrue(newCard.isIn(cards.ofThisEpisode!!.card))
    }

    @Test
    fun `behind the title card there is no recap any more, even if the words did not tell of one`() {
        val opening = Opening(TitleCard.KNOWN.first())
        fun plan(canMissRecap: Boolean) =
            PartPlanner().plan(emptyList(), nothing, opening.log, positionMs = 80_000, opening.looks, canMissRecap)

        assertEquals(listOf(0L to opening.newSceneMs), plan(canMissRecap = true).map { it.startMs to it.endMs })
        // Compared with the episode before, the words are sure that everything is new.
        assertTrue(plan(canMissRecap = false).isEmpty())
    }

    @Test
    fun `the end is known once something else was seen behind the card, and stays known`() {
        val opening = Opening(TitleCard.KNOWN.first())
        val part = recap(lastWordMs = 100_000, nextMs = 103_000)
        val looks = PictureLooks()
        val all = opening.looks.between(0, 240_000)
        val planner = PartPlanner()
        fun endMs() = planner.plan(listOf(part), nothing, opening.log, positionMs = 100_000, looks).single().endMs

        all.filter { it.timeMs < opening.newSceneMs }.forEach { looks.add(it) }
        assertTrue(endMs() < 104_000)
        assertNull(planner.seen.behindCardMs)
        val before = planner.seenCount
        all.first { it.timeMs >= opening.newSceneMs }.let { looks.add(it) }
        assertEquals(opening.newSceneMs, endMs())
        assertTrue(planner.seenCount > before)

        val video = RecapVideoMark(2_600_000, RecapVideoMark.hashOf("Episode.mkv"))
        val again = PartPlanner(seenBefore = SeenEdges.decode(planner.seen.encode(video), video))
        assertEquals(opening.newSceneMs, again.plan(listOf(part), nothing, VideoPictureLog(), positionMs = 0).single().endMs)
    }

    @Test
    fun `where the recap ends is settled once its card has been seen, or would have been`() {
        fun upTo(looks: PictureLooks, untilMs: Long) = PictureLooks().also { some -> looks.between(0, untilMs).forEach { some.add(it) } }

        // Nothing is said in the last 12 seconds of the recap, so its shots end where the card could.
        val opening = Opening(TitleCard.KNOWN.first())
        val part = listOf(recap(lastWordMs = 108_000, nextMs = 150_000))
        val planner = PartPlanner()
        fun endMs(looks: PictureLooks?) = planner.plan(part, nothing, opening.log, positionMs = 108_000, looks).single().endMs
        val someLooks = upTo(opening.looks, 116_000)
        assertTrue(endMs(someLooks) < 120_000)
        assertFalse(planner.isEndSettled(part, someLooks))
        assertEquals(opening.newSceneMs, endMs(opening.looks))
        assertTrue(planner.isEndSettled(part, opening.looks))

        // The sizes know the end of one that is new, too. But that no other card comes shows only later.
        val ofNewSeason = Opening(newCard)
        val lastWordMs = ofNewSeason.newSceneMs - 6_500
        val itsPart = listOf(recap(lastWordMs, nextMs = 150_000))
        // One that the other episodes of the season had is still to come if it was not there.
        val expected = TitleCards(listOf(TitleCards.Seen(2, 3, TitleCard.KNOWN.first())), season = 2, episode = 5)
        for (cards in listOf(TitleCards(season = 2, episode = 5), expected)) {
            val itsPlanner = PartPlanner(cards = cards)
            for ((untilMs, isSettled) in listOf(lastWordMs + 10_000 to false, lastWordMs + 23_000 to !cards.isOneExpected)) {
                val looks = upTo(ofNewSeason.looks, untilMs)
                assertEquals(ofNewSeason.newSceneMs, itsPlanner.plan(itsPart, nothing, ofNewSeason.log, positionMs = lastWordMs, looks).single().endMs)
                assertEquals(isSettled, itsPlanner.isEndSettled(itsPart, looks))
            }
            // Where nobody looks at the pictures there is nothing to wait for.
            assertTrue(itsPlanner.isEndSettled(itsPart, looks = null))
            assertFalse(itsPlanner.isEndSettled(emptyList(), looks = null))
            // Nor when all of that was seen the last time.
            assertTrue(PartPlanner(seenBefore = itsPlanner.seen, cards = cards).isEndSettled(itsPart, PictureLooks()))
        }
        assertFalse(PartPlanner().isEndSettled(itsPart, looks = null))

        // Key pictures can be so far apart that none of them would show it.
        val itsPlanner = PartPlanner(cards = expected)
        val looks = upTo(ofNewSeason.looks, lastWordMs + 23_000)
        itsPlanner.plan(itsPart, nothing, ofNewSeason.log, positionMs = lastWordMs, looks)
        for ((beforeEndMs, isSettled) in listOf(1_000 to false, 3_000 to true, -500 to true)) {
            val keyPictures = listOf(MatroskaSubtitleTextReader.KeyPicture(ofNewSeason.newSceneMs - beforeEndMs, 0))
            assertEquals(isSettled, itsPlanner.isEndSettled(itsPart, looks, keyPictures))
        }
    }

    @Test
    fun `something that shines over the card for a moment is not its end`() {
        val film = SizeFilm()
        film.scene(until = 118_000)
        film.card(until = 122_500)
        val newSceneMs = film.scene(until = 140_000)
        val seen = LookFilm()
        seen.scene(untilMs = 118_000, place = 1)
        seen.card(untilMs = 121_000, TitleCard.KNOWN.first())
        seen.shot(untilMs = 121_150, place = 3, camera = 1)
        seen.card(newSceneMs, TitleCard.KNOWN.first())
        seen.scene(untilMs = 140_000, place = 2)
        val looks = PictureLooks()
        seen.looks(everythingIn = 117_000L..124_000L).forEach { looks.add(it) }

        val behindMs = BehindTitleCard(null, TitleCards()).find(looks, film.log)!!

        assertTrue("$behindMs, not $newSceneMs", abs(behindMs - newSceneMs) <= 1)
    }

    @Test
    fun `a picture that nobody has looked at yet can show the card as well`() {
        val film = SizeFilm()
        film.scene(until = 118_000)
        film.card(until = 124_800)
        val newSceneMs = film.scene(until = 150_000)
        val seen = LookFilm()
        seen.scene(untilMs = 118_000, place = 1)
        seen.card(newSceneMs, TitleCard.KNOWN.first())
        seen.scene(untilMs = 150_000, place = 2)
        val looks = PictureLooks()
        // The viewer had stopped at 138 seconds, so playback began there and then went back.
        val all = seen.looks(everythingIn = 0L..0L)
        val behind = BehindTitleCard(null, TitleCards())
        for (look in all.filter { it.timeMs > 138_000 } + all.filter { it.timeMs < 138_000 }) {
            looks.add(look)
            val behindMs = behind.find(looks, film.log)
            if (look.timeMs in newSceneMs..138_000) assertEquals(newSceneMs, behindMs) else assertNull(behindMs)
        }
    }

    @Test
    fun `the first new picture can come right behind the last one that was looked at`() {
        // The key pictures come every 2.002 seconds, so the card goes on for another one, two or more pictures.
        for (cardUntilMs in listOf(122_165L, 122_210L, 122_250L, 122_300L, 122_500L, 123_900L, 124_090L)) {
            val film = SizeFilm()
            film.scene(until = 118_000)
            film.card(until = cardUntilMs)
            val newSceneMs = film.scene(until = 140_000)
            val seen = LookFilm()
            seen.scene(untilMs = 118_000, place = 1)
            seen.card(newSceneMs, TitleCard.KNOWN.first())
            seen.scene(untilMs = 140_000, place = 2)
            val looks = PictureLooks()
            seen.looks(everythingIn = 0L..0L).forEach { looks.add(it) }

            val behindMs = BehindTitleCard(null, TitleCards()).find(looks, film.log)!!

            assertTrue("$behindMs, not $newSceneMs", abs(behindMs - newSceneMs) <= 1)
        }
    }
}
