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

    /** "Coming up" montage inside an episode: lines that are spoken again later in the episode. */
    PREVIEW,

    /** Lines replayed after they were already heard earlier in the same episode. */
    REPLAY,
}

/** A stretch of the episode that only repeats material the viewer has seen or is about to see. */
data class RecapSegment(
    val startMs: Long,
    val endMs: Long,
    val kind: RecapSegmentKind,
    /** Subtitle lines in the segment that were matched to another place. */
    val matchedLines: Int,
    /** Subtitle lines in the segment that were long enough to be judged. */
    val judgedLines: Int,
)
