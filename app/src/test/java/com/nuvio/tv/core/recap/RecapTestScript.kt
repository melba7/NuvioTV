package com.nuvio.tv.core.recap

import java.util.Random

/** Builds made-up episodes: every sentence is random, so nothing repeats unless a test says so. */
internal class RecapTestScript(seed: Long) {
    private val random = Random(seed)
    private val words: List<String> = List(600) {
        buildString {
            repeat(2 + random.nextInt(2)) {
                append("bcdfghjklmnprstvw"[random.nextInt(17)])
                append("aeiou"[random.nextInt(5)])
            }
        }
    }

    fun sentence(): String =
        (0 until 5 + random.nextInt(5)).joinToString(" ") { words[random.nextInt(words.size)] }

    fun sentences(count: Int): List<String> = List(count) { sentence() }

    companion object {
        /** Made up, but it counts as the name of a show that [OpeningHabits.MEASURED] is for ... */
        const val MEASURED_NAME = "Known Ikocsm"

        /** ... and this one as well, and for a show that opens each of its seasons with a trailer. */
        const val NAME_WITH_TRAILERS = "Known Ikocsm Venik Ropom"
    }
}

/** Lays sentences out on a timeline the way subtitles are. */
internal class RecapTestEpisode {
    val cues = ArrayList<RecapCue>()
    private var clockMs = 1_000L

    /** Adds one subtitle line and returns it. */
    fun say(text: String, pauseAfterMs: Long = 700): RecapCue {
        val cue = RecapCue(clockMs, clockMs + 2_000, text)
        cues.add(cue)
        clockMs += 2_000 + pauseAfterMs
        return cue
    }

    fun sayAll(texts: List<String>, pauseAfterMs: Long = 700): List<RecapCue> = texts.map { say(it, pauseAfterMs) }

    /** A montage: lines back to back with almost no pause. */
    fun montage(texts: List<String>): List<RecapCue> = sayAll(texts, pauseAfterMs = 150)

    fun silence(ms: Long) {
        clockMs += ms
    }

    fun text(): RecapEpisodeText = RecapEpisodeText.from(cues)
}
