package com.nuvio.tv.core.recap

import java.text.Normalizer

/**
 * Turns subtitle text into a comparable form: no markup, no sound descriptions, no speaker
 * labels, lower case, words only. Two transcriptions of the same spoken line should normalize
 * to the same words even when punctuation, casing or line breaks differ.
 */
internal object RecapText {
    private val MARKUP = Regex("<[^>]*>|\\{[^}]*\\}")
    private val BRACKETED = Regex("\\[[^\\]]*\\]|\\([^)]*\\)")
    private val STRAY_CLOSING_BRACKET = Regex("[^\\[\\]\\-\\n]{0,25}\\]")
    private val STRAY_OPENING_BRACKET = Regex("\\[[^\\]\\n]{0,25}$", RegexOption.MULTILINE)
    private val SPEAKER_LABEL = Regex(
        "(^|[-\u2013\u2014]\\s*)[A-Za-z][A-Za-z.'\u2019]*(\\s[A-Za-z][A-Za-z.'\u2019]*)?\\s?:\\s",
        RegexOption.MULTILINE,
    )
    private val COMBINING_MARKS = Regex("\\p{M}+")

    /** No character before this one is made of a letter and a mark. */
    private const val FIRST_WITH_MARKS = '\u00C0'
    private const val APOSTROPHES = "'\u2019\u2018`"
    private const val CLOSING_QUOTES = "\"'\u201D\u2019\u266A\u266B"

    /** A time that ended up in the text by a mistake in the file. */
    private val STRAY_TIME = Regex("\\b\\d{1,2}:\\d{2}:\\d{2}[.,]\\d{3}\\b")
    private val MUSIC = charArrayOf('\u266A', '\u266B', '\u266C', '\u2669')

    /**
     * What is left of a music note in files that lost it on the way: "??? words ???", "# words #",
     * a pilcrow, the unknown-character sign, or the note's bytes read in the wrong alphabet.
     */
    private const val LOST_NOTE = "\\?{2,}|#+|\u00B6+|\uFFFD+|\u00E2\u2122[\u00AA\u00AB]"
    private const val SIGNS_OF_LYRICS = "?#*\u00B6\uFFFD\u2122"
    private val LYRICS = Regex(
        "^[\\s\\-]*(?:$LOST_NOTE)\\s|\\s(?:$LOST_NOTE)\\s*$|^[\\s\\-]*\\*\\s.*\\s\\*\\s*$",
        RegexOption.MULTILINE,
    )

    private val BOILERPLATE = listOf(
        "captions by",
        "captions paid for",
        "captioning by",
        "captioned by",
        "subtitles by",
        "subtitle by",
        "opensubtitles",
        "www ",
        "http",
        "synced and corrected",
        "sync and corrections",
        "downloaded from",
        "support us and become",
        "advertise your product",
    )

    /** Spoken fillers that one transcriber writes down and another leaves out. */
    private val FILLERS = hashSetOf(
        "uh", "uhh", "um", "umm", "uhm", "er", "erm", "ah", "ahh", "oh", "ohh", "hm", "hmm",
        "mm", "mmm", "huh", "eh",
    )

    /** Spellings that different transcribers use for the same spoken words. */
    private val SPELLINGS = hashMapOf(
        "gonna" to listOf("going", "to"),
        "wanna" to listOf("want", "to"),
        "gotta" to listOf("got", "to"),
        "kinda" to listOf("kind", "of"),
        "sorta" to listOf("sort", "of"),
        "outta" to listOf("out", "of"),
        "lemme" to listOf("let", "me"),
        "gimme" to listOf("give", "me"),
        "dunno" to listOf("dont", "know"),
        "cause" to listOf("because"),
        "cuz" to listOf("because"),
        "cos" to listOf("because"),
        "til" to listOf("until"),
        "till" to listOf("until"),
        "ok" to listOf("okay"),
        "yeah" to listOf("yes"),
        "yep" to listOf("yes"),
        "yup" to listOf("yes"),
        "ya" to listOf("you"),
        "alright" to listOf("all", "right"),
        "im" to listOf("i", "am"),
        "ive" to listOf("i", "have"),
        "youre" to listOf("you", "are"),
        "theyre" to listOf("they", "are"),
        "cant" to listOf("can", "not"),
        "cannot" to listOf("can", "not"),
        "wont" to listOf("will", "not"),
        "dont" to listOf("do", "not"),
        "doesnt" to listOf("does", "not"),
        "didnt" to listOf("did", "not"),
        "isnt" to listOf("is", "not"),
        "wasnt" to listOf("was", "not"),
        "its" to listOf("it", "is"),
        "thats" to listOf("that", "is"),
    )

    private val UNHEARD_SPEECH = Regex(
        "[\\[(][^\\])]*\\b(speak|speaks|speaking|spoken|foreign|translat\\w*|conversation|in [a-z]+)\\b[^\\])]*[\\])]",
        RegexOption.IGNORE_CASE,
    )
    private val SONG = Regex("\\b(music|musical|song|songs|sing|sings|singing|lyrics|chant\\w*|anthem|hum\\w*|melody|tune)\\b", RegexOption.IGNORE_CASE)

    /** True for a caption such as "[speaking Spanish]": people are talking but no words are given. */
    fun marksUnheardSpeech(raw: String): Boolean =
        // "[upbeat foreign music playing]" and "[singing in French]" are no talk.
        UNHEARD_SPEECH.findAll(raw).any { !SONG.containsMatchIn(it.value) }

    /** A subtitle that stops in the middle of a sentence, which goes on in the next one. */
    fun isUnfinished(raw: String): Boolean {
        val end = withoutMarkup(raw).trimEnd { it.isWhitespace() || it in CLOSING_QUOTES }.lastOrNull() ?: return false
        return end.isLetterOrDigit() || end == ','
    }

    /** Words of a subtitle line in the form used for matching (see class comment). */
    fun words(raw: String): List<String> {
        val plain = tokens(raw)
        if (plain.isEmpty()) return plain
        val out = ArrayList<String>(plain.size + 2)
        for (word in plain) {
            if (word in FILLERS) continue
            val mapped = SPELLINGS[word]
            if (mapped != null) out.addAll(mapped) else out.add(word)
        }
        return out
    }

    /**
     * Searching for a pattern takes a TV long, and an episode has more than a thousand lines, so
     * each one is only searched for where the characters it cannot do without are there.
     */
    fun tokens(raw: String): List<String> {
        if (raw.isEmpty()) return emptyList()
        if (raw.indexOfAny(MUSIC) >= 0) return emptyList()
        var text = raw
        if ('\\' in text) text = text.replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ")
        text = withoutMarkup(text)
        // Song words repeat by design; they must never be taken for a scene shown twice.
        if (text.any { it in SIGNS_OF_LYRICS } && LYRICS.containsMatchIn(text)) return emptyList()
        if (':' in text) text = STRAY_TIME.replace(text, " ")
        if ('[' in text || '(' in text) text = BRACKETED.replace(text, " ")
        if (']' in text) text = STRAY_CLOSING_BRACKET.replace(text, " ")
        if ('[' in text) text = STRAY_OPENING_BRACKET.replace(text, " ")
        if (':' in text) text = SPEAKER_LABEL.replace(text) { match -> match.groupValues[1] }
        if (text.any { it >= FIRST_WITH_MARKS }) {
            text = COMBINING_MARKS.replace(Normalizer.normalize(text, Normalizer.Form.NFD), "")
        }
        return plainWords(text.lowercase())
    }

    private fun withoutMarkup(text: String): String =
        if ('<' in text || '{' in text) MARKUP.replace(text, "") else text

    /** Anything but the letters a to z and digits divides words, except for an apostrophe. */
    private fun plainWords(text: String): List<String> {
        val out = ArrayList<String>()
        val word = StringBuilder()
        for (char in text) {
            when {
                char in 'a'..'z' || char in '0'..'9' -> word.append(char)
                char in APOSTROPHES || word.isEmpty() -> Unit
                else -> {
                    out.add(word.toString())
                    word.setLength(0)
                }
            }
        }
        if (word.isNotEmpty()) out.add(word.toString())
        return out
    }

    fun isBoilerplate(normalized: String): Boolean =
        BOILERPLATE.any { normalized.contains(it) }

    fun join(words: List<String>): String = words.joinToString(" ")

    /** The caption credit broadcasters show over the title card, right after the recap. */
    fun isCaptionCredit(normalized: String): Boolean =
        normalized.startsWith("captions by") ||
            normalized.startsWith("captions paid for") ||
            normalized.startsWith("captioning by") ||
            normalized.startsWith("captioned by")
}
