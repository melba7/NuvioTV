package com.nuvio.tv.core.recap

/** One subtitle line with its on-screen time, as read from a subtitle file or track. */
data class RecapCue(
    val startMs: Long,
    val endMs: Long,
    val text: String,
)

enum class RecapSegmentKind {
    /** "Previously on ..." montage at the start of an episode. */
    RECAP,

    /** "Coming up" montage before a break: bits of scenes that come later in the episode. */
    PREVIEW,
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
) {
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
