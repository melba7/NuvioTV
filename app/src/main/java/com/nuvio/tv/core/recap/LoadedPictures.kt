package com.nuvio.tv.core.recap

import com.nuvio.tv.core.recap.VideoPictureLog.Picture
import kotlin.math.min

/** True when none of the pictures between two times is missing. They are in the order they are shown. */
internal fun List<Picture>.areLoaded(fromMs: Long, untilMs: Long): Boolean {
    val first = indexOfLast { it.timeMs <= fromMs }
    val last = indexOfFirst { it.timeMs >= untilMs }
    if (first < 0 || last < 0) return false
    for (i in first + 1..last) if (this[i].timeMs - this[i - 1].timeMs > BlackScreens.HOLE_MS) return false
    return true
}

/** From when to when all pictures around [timeMs] are known, or null when that one is not. */
internal fun List<Picture>.loadedAround(timeMs: Long): LongRange? {
    val at = indexOfLast { it.timeMs <= timeMs }
    if (at < 0 || timeMs - this[at].timeMs > BlackScreens.HOLE_MS) return null
    var first = at
    while (first > 0 && this[first].timeMs - this[first - 1].timeMs <= BlackScreens.HOLE_MS) first--
    var last = at
    while (last < lastIndex && this[last + 1].timeMs - this[last].timeMs <= BlackScreens.HOLE_MS) last++
    return this[first].timeMs..this[last].timeMs
}

/**
 * Pictures are not stored in the order they are shown, and lean on ones that are shown later. This
 * gives the first picture that is lost when nothing is decoded from the one at [timeMs] on.
 */
internal fun List<Picture>.lastWholeGroup(timeMs: Long): Long {
    val near = filter { it.timeMs in timeMs - GROUP_MS..timeMs + GROUP_MS }
    val order = near.filter { it.timeMs >= timeMs }.minOfOrNull { it.order } ?: return timeMs
    return min(timeMs, near.filter { it.order >= order }.minOf { it.timeMs })
}

private const val GROUP_MS = 700L
