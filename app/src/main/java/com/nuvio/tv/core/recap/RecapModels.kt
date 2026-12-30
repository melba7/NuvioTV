package com.nuvio.tv.core.recap

import kotlin.math.max
import kotlin.math.min

/** One subtitle line with its on-screen time, as read from a subtitle file or track. */
data class RecapCue(
    val startMs: Long,
    val endMs: Long,
    val text: String,
)

enum class RecapSegmentKind {
    /** "Previously on ..." montage at the start of an episode. */
    RECAP,

    /** What some episodes start with instead: bits of the whole season, or of the reunion that this is. */
    TRAILER,

    /** "Coming up" montage before a break: bits of scenes that come later in the episode. */
    PREVIEW;

    /** The episode opens with it, and its title and its first new scene come right behind. */
    val isOpening: Boolean get() = this != PREVIEW
}

/** A stretch of the episode that only shows what the viewer has seen or is about to see. */
data class RecapSegment(
    val startMs: Long,
    val endMs: Long,
    val kind: RecapSegmentKind,
    /** Lines in the segment that were found in another place. */
    val matchedLines: Int,
    /** Lines in the segment that were compared. */
    val judgedLines: Int,
    /** False when the words only suggest it, so the pictures have to confirm it. */
    val isCertain: Boolean = true,
    /** The talk around it. The exact cuts are somewhere in the pauses. */
    val talk: Talk? = null,
    /** The pauses it can start in, when the words leave that open. */
    val starts: List<Start> = emptyList(),
) {
    /** The pauses in which the pictures have to show where it starts. Only previews need that. */
    internal val pauses: List<Start>?
        get() = when {
            kind != RecapSegmentKind.PREVIEW || talk == null -> null
            starts.isEmpty() -> listOf(Start(talk.beforeEndMs, talk.firstWordMs, 0f))
            else -> starts
        }

    /** The part can start in the pause from [beforeEndMs] to [firstWordMs]. */
    data class Start(
        val beforeEndMs: Long,
        val firstWordMs: Long,
        /** How well that fits the words, as a natural logarithm. */
        val fit: Float,
    ) {
        /** Where most start: the scene before it ends with a moment without talk, and so does the preview begin. */
        internal val usualMs: Long
            get() = min(firstWordMs, max(beforeEndMs + min(SCENE_TAIL_MS, (firstWordMs - beforeEndMs) * 7 / 10), firstWordMs - LEAD_MS))

        private companion object {
            const val SCENE_TAIL_MS = 1_500L
            const val LEAD_MS = 4_000L
        }
    }

    data class Talk(
        /** End of the last words before the segment, or 0. */
        val beforeEndMs: Long,
        val firstWordMs: Long,
        /** End of the last words in the segment. */
        val lastWordMs: Long,
        /** Start of the first words after it. */
        val nextMs: Long,
    )
}
