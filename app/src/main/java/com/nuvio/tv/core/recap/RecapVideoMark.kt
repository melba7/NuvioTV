package com.nuvio.tv.core.recap

import kotlin.math.abs

/** Enough to know a video again before anything of it has been read. */
internal data class RecapVideoMark(val lengthMs: Long, val nameHash: Int) {
    fun hasName(fileName: String?): Boolean = nameHash != 0 && nameHash == hashOf(fileName)

    /** Releases of an episode differ in length, unless the times in them are the same as well. */
    fun hasLength(otherMs: Long): Boolean = lengthMs > 0L && abs(otherMs - lengthMs) <= SAME_LENGTH_MS

    /** The sound can go on for a moment longer in one release. The times are the same then, but for a few pictures. */
    fun hasNearlyLength(otherMs: Long): Boolean = lengthMs > 0L && abs(otherMs - lengthMs) <= NEARLY_SAME_LENGTH_MS

    companion object {
        private const val SAME_LENGTH_MS = 40L
        private const val NEARLY_SAME_LENGTH_MS = 300L

        /** 0 when there is no name. */
        fun hashOf(fileName: String?): Int = fileName?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.hashCode() ?: 0
    }
}
