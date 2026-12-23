package com.nuvio.tv.core.recap

import kotlin.math.abs

/** Enough to know a video again before anything of it has been read. */
internal data class RecapVideoMark(val lengthMs: Long, val nameHash: Int) {
    fun hasName(fileName: String?): Boolean = nameHash != 0 && nameHash == hashOf(fileName)

    /** Releases of an episode differ in length, unless the times in them are the same as well. */
    fun hasLength(otherMs: Long): Boolean = lengthMs > 0L && abs(otherMs - lengthMs) <= SAME_LENGTH_MS

    companion object {
        private const val SAME_LENGTH_MS = 40L

        /** 0 when there is no name. */
        fun hashOf(fileName: String?): Int = fileName?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.hashCode() ?: 0
    }
}
