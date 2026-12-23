package com.nuvio.tv.core.recap

import kotlin.random.Random

/** Picture sizes as they are in a real episode: 24 pictures a second and a key picture every two seconds. */
internal class SizeFilm {
    val log = VideoPictureLog()
    var keyEvery = 48
    private val random = Random(7)
    private var count = 0

    /** Pictures of the group that is being put together. They are stored once it is complete. */
    private val group = ArrayList<Triple<Long, Int, Boolean>>()
    val nextMs: Long get() = count * 1_001_000L / 24_000L

    /** Shots of a few seconds each. Returns the time of the first picture. */
    fun scene(until: Long, share: Double = 1.0): Long {
        val firstMs = nextMs
        while (nextMs < until) shot(until = minOf(until, nextMs + random.nextLong(2_000, 5_000)), share)
        return firstMs
    }

    /** One shot. Its first picture takes much more to store than those before it. */
    fun shot(until: Long, share: Double = 1.0): Long {
        val firstMs = nextMs
        while (nextMs < until) {
            val bytes = when {
                count % keyEvery == 0 -> random.nextInt(150_000, 340_000)
                nextMs == firstMs -> random.nextInt(170_000, 230_000)
                group.size == 3 -> random.nextInt(50_000, 90_000)
                else -> random.nextInt(12_000, 45_000)
            }
            add((bytes * share).toInt(), isLast = nextMs == firstMs)
        }
        return firstMs
    }

    /** A title card, on which next to nothing moves. */
    fun card(until: Long): Long {
        val firstMs = nextMs
        while (nextMs < until) {
            val bytes = when {
                count % keyEvery == 0 -> random.nextInt(260_000, 280_000)
                nextMs == firstMs -> random.nextInt(170_000, 230_000)
                group.size == 3 -> random.nextInt(38_000, 58_000)
                else -> random.nextInt(7_000, 23_000)
            }
            add(bytes, isLast = nextMs == firstMs)
        }
        return firstMs
    }

    fun black(lengthMs: Long): Long {
        val firstMs = nextMs
        while (nextMs < firstMs + lengthMs) {
            add(if (nextMs == firstMs) 3_812 else if (count % keyEvery == 0) 427 else random.nextInt(69, 86), isLast = nextMs == firstMs)
        }
        return firstMs
    }

    private fun add(bytes: Int, isLast: Boolean) {
        val isKey = count % keyEvery == 0
        if (isKey) store()
        group.add(Triple(nextMs, bytes, isKey))
        count++
        if (isKey || isLast || group.size == 4) store()
    }

    private fun store() {
        group.lastOrNull()?.let { (timeMs, bytes, isKey) -> log.add(timeMs, bytes, isKey) }
        for ((timeMs, bytes, isKey) in group.dropLast(1)) log.add(timeMs, bytes, isKey)
        group.clear()
    }
}
