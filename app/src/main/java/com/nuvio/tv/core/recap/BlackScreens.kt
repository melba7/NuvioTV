package com.nuvio.tv.core.recap

import com.nuvio.tv.core.recap.VideoPictureLog.Picture
import kotlin.math.max
import kotlin.math.min

/** The screen is black, for about two seconds as a rule, as it is where a break was on television. */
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
        val usual = usualBytes(pictures)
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

    /**
     * Some releases have nothing left of the black but a blink of a few pictures. This finds those in
     * [pictures] that end between two times. They say something only where a break is expected.
     */
    fun findBlinks(pictures: List<Picture>, fromMs: Long, untilMs: Long): List<BlackScreen> {
        if (pictures.size < MIN_PICTURES) return emptyList()
        val usual = usualBytes(pictures)
        val limit = max(usual / BLACK_SHARE, MIN_BLINK_BYTES)
        val darkLimit = max(usual / DARK_SHARE, limit)
        val found = ArrayList<BlackScreen>()
        var i = 1
        while (i < pictures.size) {
            if (pictures[i].bytes > limit || pictures[i - 1].bytes > limit) {
                i++
                continue
            }
            val blackMs = pictures[i - 1].timeMs
            // Not all of its pictures take so little, and the new scene need not begin with a large one.
            while (i < pictures.size && pictures[i].bytes <= darkLimit) i++
            if (i == pictures.size) break
            val sceneMs = pictures[i].timeMs
            val isWhole = sceneMs - pictures[i - 1].timeMs <= HOLE_MS && sceneMs - blackMs <= LONGEST_BLINK_MS
            val isFollowed = (i until min(pictures.size, i + FIRST_PICTURES)).any { pictures[it].bytes >= usual * BRIGHT_SHARE }
            if (isWhole && isFollowed && sceneMs in fromMs..untilMs) found.add(BlackScreen(blackMs, sceneMs))
        }
        return found
    }

    private fun usualBytes(pictures: List<Picture>): Int = pictures.map { it.bytes }.sorted()[pictures.size / 2]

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

    /** Two pictures of a blink take no more than this, while those of a shot that stands still take 400 to 900. */
    private const val MIN_BLINK_BYTES = 200
    private const val DARK_SHARE = 3
    private const val LONGEST_BLINK_MS = 1_300L

    /** How soon a new scene shows a picture of twice the usual size, as nothing like it came before. */
    private const val FIRST_PICTURES = 8
    private const val BRIGHT_SHARE = 2
}
