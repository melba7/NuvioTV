package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.domain.model.Stream
import kotlin.math.abs

/** How add-ons mark a stream that would first have to be fetched for the viewer. */
private val NOT_READY = Regex("uncached|download|\u23F3|\u2B07", RegexOption.IGNORE_CASE)

/** The streams that no add-on has marked as one that would first have to be fetched. */
internal fun List<Stream>.withoutMarkedAsNotReady(): List<Stream> =
    filterNot { NOT_READY.containsMatchIn("${it.name} ${it.title} ${it.description}") }

/** Finds what can be played instead of a stream that turns out not to be ready. */
internal object OtherCopies {
    /** What is known of the stream that the viewer chose. */
    class Chosen(val url: String, val infoHash: String?, name: String?, description: String?, fileName: String?) {
        val text = "$name $description $fileName"

        fun isSameAs(stream: Stream): Boolean =
            stream.getStreamUrl() == url || infoHash != null && stream.getEffectiveInfoHash().equals(infoHash, ignoreCase = true)
    }

    /**
     * Those of the [streams] that are most like the [chosen] one, the best first: of the same resolution, or else of the next
     * lower one, and close to it in the list, as add-ons sort that by quality. None in a language that it does not have.
     */
    fun of(chosen: Chosen, streams: List<Stream>): List<Stream> {
        val chosenAt = streams.indexOfFirst(chosen::isSameAs).coerceAtLeast(0)
        val height = heightIn(chosen.text)
        val ready = streams.withoutMarkedAsNotReady().ifEmpty { streams }.toSet()
        return streams.withIndex()
            .filter { (_, it) -> it in ready && it.canBeAsked() && !chosen.isSameAs(it) && !isWorse(textOf(it), chosen.text) }
            .distinctBy { it.value.sourceFallbackKey() }
            .sortedWith(compareBy({ stepsFrom(height, heightIn(textOf(it.value))) }, { abs(it.index - chosenAt) }))
            .take(MOST)
            .map { it.value }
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
        val flags = FLAG.findAll(other).mapTo(HashSet()) { it.value }
        if (flags.isNotEmpty()) {
            val wanted = FLAG.findAll(chosen).mapTo(HashSet()) { it.value }.ifEmpty { ENGLISH_FLAGS }
            return flags.none { it in wanted }
        }
        if (SEVERAL_LANGUAGES.containsMatchIn(other)) return false
        val known = LANGUAGE.findAll(chosen).mapTo(HashSet()) { it.value.lowercase() }
        return LANGUAGE.findAll(other).any { it.value.lowercase() !in known }
    }

    /** Asking each of them has the debrid service look for it, too. */
    private const val MOST = 6

    private val HEIGHTS = listOf("2160p", "1440p", "1080[pi]", "720p", "576[pi]|540p|480[pi]|360p").map(::word)
    private val HEIGHT_NAMES = listOf("4k|uhd", "2k", "fhd|full ?hd", "hd", "sd").map(::word)
    private val FROM_CINEMA = word("cam|camrip|hdcam|hdts|telesync|telecine|hdtc|screener|dvdscr")
    private val FLAG = Regex("[\\x{1F1E6}-\\x{1F1FF}]{2}")
    private val ENGLISH_FLAGS = setOf("\uD83C\uDDEC\uD83C\uDDE7", "\uD83C\uDDFA\uD83C\uDDF8")
    private val SEVERAL_LANGUAGES = word("multi|dual|eng|english")
    private val LANGUAGE = word(
        "ita|italian|french|truefrench|vff|vostfr|german|deutsch|spanish|castellano|latino|portuguese|dublado|hindi|tamil|telugu|" +
            "russian|rus|ukrainian|polish|pldub|turkish|korean|japanese|chinese|arabic|dutch|swedish|danish|norwegian|czech|hungarian"
    )

    private fun word(oneOf: String) = Regex("(?<![a-z0-9])(?:$oneOf)(?![a-z0-9])", RegexOption.IGNORE_CASE)
}
