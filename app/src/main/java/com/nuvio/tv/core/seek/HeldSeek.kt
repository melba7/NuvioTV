package com.nuvio.tv.core.seek

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max

/**
 * How far a key goes in the video that is held down. It begins slowly enough to follow the pictures and gets faster all
 * the time, without steps, until a long hold goes through the video in some ten seconds. How often the remote repeats
 * the key makes no difference.
 */
internal object HeldSeek {
    /** What one press goes, before the key is held. */
    const val PRESS_MS = 10_000L

    fun distanceMs(heldMs: Long, durationMs: Long): Long {
        val seconds = (heldMs - BEGINS_AFTER_MS).coerceAtLeast(0L) / 1_000.0
        val fastest = max(durationMs / 1_000.0 / THROUGH_IN_SECONDS, LEAST_FASTEST)
        val growth = ln(2.0) / DOUBLES_IN_SECONDS
        val fastestAfter = ln(fastest / FIRST_SPEED) / growth
        val growing = seconds.coerceAtMost(fastestAfter)
        val distance = FIRST_SPEED / growth * (exp(growth * growing) - 1) + fastest * (seconds - growing)
        return (distance * 1_000).toLong()
    }

    /** That is when a remote begins to repeat a key. */
    private const val BEGINS_AFTER_MS = 400L

    /** In seconds of the video for every second. */
    private const val FIRST_SPEED = 40.0
    private const val LEAST_FASTEST = 240.0
    private const val DOUBLES_IN_SECONDS = 0.9
    private const val THROUGH_IN_SECONDS = 8.0
}
