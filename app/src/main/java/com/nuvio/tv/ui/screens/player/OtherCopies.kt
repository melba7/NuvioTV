package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.core.debrid.PremiumizeFile
import com.nuvio.tv.domain.model.Stream
import kotlin.math.abs

/** How add-ons mark a stream that would first have to be fetched for the viewer. */
private val NOT_READY = Regex("uncached|download|\u23F3|\u2B07", RegexOption.IGNORE_CASE)

private const val READY = '\u26A1'

private fun Stream.words() = "$name $title $description"

/** The streams that no add-on has marked as one that would first have to be fetched. */
internal fun List<Stream>.withoutMarkedAsNotReady(): List<Stream> = filterNot { NOT_READY.containsMatchIn(it.words()) }

/** Some add-ons only mark those that are ready, so one without that mark is not when others of the same add-on have it. */
internal fun List<Stream>.thatLookReady(): List<Stream> {
    val markReadyOnes = filter { READY in it.words() }.mapTo(HashSet()) { it.addonName }
    return withoutMarkedAsNotReady().filter { it.addonName !in markReadyOnes || READY in it.words() }
}

/** Finds what can be played instead of a stream that turns out not to be ready. */
internal object OtherCopies {
    /** What is known of the stream that the viewer chose. */
    class Chosen(val url: String, val infoHash: String?, name: String?, description: String?, fileName: String?) {
        val text = "$name $description $fileName"

        fun isSameAs(stream: Stream): Boolean {
            val link = stream.getStreamUrl()
            val hash = stream.getEffectiveInfoHash() ?: link?.let { PremiumizeFile.behind(it)?.infoHash }
            return link == url || infoHash != null && hash.equals(infoHash, ignoreCase = true)
        }
    }

    /**
     * Those of the [streams] that are most like the [chosen] one, the best first: of the same resolution, or else of the next
     * lower one, and close to it in the list, as add-ons sort that by quality. None in a language that it does not have. Those
     * with subtitles in another language come after the others. Those that are marked as not ready come last, and of these the
     * ones that nobody shares, as a debrid service cannot get them either.
     */
    fun of(chosen: Chosen, streams: List<Stream>): List<Stream> {
        val chosenAt = streams.indexOfFirst(chosen::isSameAs).coerceAtLeast(0)
        val text = wordsOf(chosen, streams)
        val height = heightIn(text)
        val unmarked = streams.thatLookReady().toSet()
        return streams.withIndex()
            .filter { (_, it) -> reasonAgainst(it, chosen, text) == null }
            .distinctBy { it.value.sourceFallbackKey() }
            .sortedWith(
                compareBy(
                    { it.value !in unmarked },
                    { sharersIn(textOf(it.value)) == 0 },
                    { ONLY_SUBTITLES.containsMatchIn(textOf(it.value)) },
                    { stepsFrom(height, heightIn(textOf(it.value))) },
                    // The more people share it, the sooner it is there.
                    { if (it.value in unmarked) 0 else -(sharersIn(textOf(it.value)) ?: 0) },
                    { abs(it.index - chosenAt) },
                )
            )
            .map { it.value }
    }

    /** For the diary: why the others of the [streams] are none. */
    fun whyNot(chosen: Chosen, streams: List<Stream>): String {
        val text = wordsOf(chosen, streams)
        return streams.mapNotNull { reasonAgainst(it, chosen, text) }.groupingBy { it }.eachCount().entries.joinToString { "${it.value} ${it.key}" }.ifEmpty { "all" }
    }

    /** What the player was told of the chosen one can lack the words that tell its language, which the list has. */
    private fun wordsOf(chosen: Chosen, streams: List<Stream>): String =
        "${chosen.text} ${streams.firstOrNull(chosen::isSameAs)?.let(::textOf).orEmpty()}"

    private fun reasonAgainst(stream: Stream, chosen: Chosen, text: String): String? = when {
        chosen.isSameAs(stream) -> "the same"
        !stream.canBeAsked() -> "without a link"
        isWorse(textOf(stream), text) -> "in another language or from a cinema"
        else -> null
    }

    /** Only a link tells whether there is a video behind it. */
    private fun Stream.canBeAsked(): Boolean =
        !isExternal() && !isUsenet() && serverTarget == null && youTubeIdToResolve() == null && (getStreamUrl() != null || isDirectDebrid())

    private fun textOf(stream: Stream): String =
        "${stream.name} ${stream.title} ${stream.description} ${stream.behaviorHints?.filename}"

    /** The place of its resolution in [HEIGHTS], null when the [text] does not tell. A number says more than a word like "UHD". */
    private fun heightIn(text: String): Int? = listOf(HEIGHTS, HEIGHT_NAMES)
        .firstNotNullOfOrNull { names -> names.indexOfFirst { it.containsMatchIn(text) }.takeIf { it >= 0 } }

    private fun stepsFrom(chosen: Int?, other: Int?): Int = when {
        chosen == null -> 0
        other == null -> HEIGHTS.size
        // More than the viewer asked for can be more than the connection or the TV can do.
        other < chosen -> HEIGHTS.size + chosen - other
        else -> other - chosen
    }

    private fun isWorse(other: String, chosen: String): Boolean {
        if (FROM_CINEMA.containsMatchIn(other) && !FROM_CINEMA.containsMatchIn(chosen)) return true
        // It is spoken as it was made, whatever flag it has.
        if (ONLY_SUBTITLES.containsMatchIn(other)) return false
        val flags = FLAG.findAll(other).mapTo(HashSet()) { it.value }
        if (flags.isNotEmpty()) {
            val wanted = FLAG.findAll(chosen).mapTo(HashSet()) { it.value }.ifEmpty { ENGLISH_FLAGS }
            return flags.none { it in wanted }
        }
        if (SEVERAL_LANGUAGES.containsMatchIn(other)) return false
        val known = LANGUAGE.findAll(chosen).mapTo(HashSet()) { it.value.lowercase() }
        return LANGUAGE.findAll(other).any { it.value.lowercase() !in known }
    }

    /** Null when the [text] does not tell how many people share the file. */
    private fun sharersIn(text: String): Int? = SHARERS.find(text)?.let { (it.groupValues[1] + it.groupValues[2]).toIntOrNull() }

    private val SHARERS = Regex("(?:\uD83D\uDC64|\uD83D\uDC65|\uD83C\uDF31|(?<![a-z])seed(?:er)?s?\\s*[:=])\\s*(\\d{1,6})|(?<!\\d)(\\d{1,6})\\s*seed(?:er)?s?(?![a-z])", RegexOption.IGNORE_CASE)
    private val HEIGHTS = listOf("2160p", "1440p", "1080[pi]", "720p", "576[pi]|540p|480[pi]|360p").map(::word)
    private val HEIGHT_NAMES = listOf("4k|uhd", "2k", "fhd|full ?hd", "hd", "sd").map(::word)
    private val FROM_CINEMA = word("cam|camrip|hdcam|hdts|telesync|telecine|hdtc|screener|dvdscr")
    private val ONLY_SUBTITLES = word("vostfr|subfrench|vost|vose|legendado")
    private val FLAG = Regex("[\\x{1F1E6}-\\x{1F1FF}]{2}")
    private val ENGLISH_FLAGS = setOf("\uD83C\uDDEC\uD83C\uDDE7", "\uD83C\uDDFA\uD83C\uDDF8")
    private val SEVERAL_LANGUAGES = word("multi|dual|eng|english")
    private val LANGUAGE = word(
        "ita|italian|french|truefrench|vff|german|deutsch|spanish|castellano|latino|portuguese|dublado|hindi|tamil|telugu|" +
            "russian|rus|ukrainian|polish|pldub|turkish|korean|japanese|chinese|arabic|dutch|swedish|danish|norwegian|czech|hungarian"
    )

    private fun word(oneOf: String) = Regex("(?<![a-z0-9])(?:$oneOf)(?![a-z0-9])", RegexOption.IGNORE_CASE)
}
