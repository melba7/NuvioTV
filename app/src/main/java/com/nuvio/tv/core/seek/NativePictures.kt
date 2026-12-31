package com.nuvio.tv.core.seek

/** The part that is written in C, see native/seekpictures. A decoder is only to be used by one thread at a time. */
internal object NativePictures {
    /** False when the FFmpeg that the app ships is not there or not the version this was made for. */
    val isLoaded: Boolean by lazy {
        try {
            // In the order in which they need each other. The second player loads the first three as well.
            for (name in listOf("avutil", "swresample", "avcodec", "seekpictures")) System.loadLibrary(name)
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    /** 0 when there is no such decoder here. Its [threads] work together on one picture, if it is stored in a way that lets them. */
    external fun open(decoder: String, setUp: ByteArray?, width: Int, height: Int, threads: Int): Long

    /**
     * The key picture in the first [length] bytes of [stored], made to fit into [mostWide] times [mostHigh] points: its
     * width, its height, and then its colours. Null when it cannot be decoded.
     */
    external fun make(handle: Long, stored: ByteArray, length: Int, mostWide: Int, mostHigh: Int): IntArray?

    external fun close(handle: Long)
}
