package com.nuvio.tv.core.recap

import com.nuvio.tv.core.recap.VideoPictureLog.Picture
import kotlin.math.max

/** The screen is black for about two seconds, as it is where a break was on television. */
internal class BlackScreen(
    val fromMs: Long,
    /** The first picture after it. */
    val untilMs: Long,
)

/**
 * Finds black screens in the sizes of the pictures: a black picture takes next to nothing to store,
 * some 70 bytes where the pictures of a scene take 40,000. They are known as soon as the player has
 * loaded them, well before they are shown.
 */
internal object BlackScreens {

    /** The ones in [pictures], which are in the order they are shown. */
    fun find(pictures: List<Picture>): List<BlackScreen> {
        if (pictures.size < MIN_PICTURES) return emptyList()
        val usual = pictures.map { it.bytes }.sorted()[pictures.size / 2]
        val limit = max(usual / BLACK_SHARE, MIN_BLACK_BYTES)
        val keyLimit = max(usual / BLACK_KEY_SHARE, MIN_BLACK_KEY_BYTES)
        val found = ArrayList<BlackScreen>()
        var from = -1
        for (i in pictures.indices) {
            val picture = pictures[i]
            val isBlack = picture.bytes <= if (picture.isKey) keyLimit else limit
            val followsOn = i > 0 && picture.timeMs - pictures[i - 1].timeMs <= HOLE_MS
            if (from >= 0 && (!isBlack || !followsOn)) {
                // Its beginning, its end and a moment after it must be there to see.
                if (followsOn && from > 0 && picture.timeMs - pictures[from].timeMs in MIN_MS..MAX_MS &&
                    pictures.last().timeMs >= picture.timeMs + AFTER_MS
                ) {
                    found.add(BlackScreen(pictures[from].timeMs, picture.timeMs))
                }
                from = -1
            }
            if (isBlack && from < 0) from = i
        }
        return found
    }

    /** More than this between two pictures means that some in between have not been loaded. */
    const val HOLE_MS = 400L
    private const val MIN_PICTURES = 48
    private const val BLACK_SHARE = 60
    private const val MIN_BLACK_BYTES = 300
    private const val BLACK_KEY_SHARE = 8
    private const val MIN_BLACK_KEY_BYTES = 4_000
    private const val MIN_MS = 1_200L
    private const val MAX_MS = 6_000L
    private const val AFTER_MS = 800L
}
