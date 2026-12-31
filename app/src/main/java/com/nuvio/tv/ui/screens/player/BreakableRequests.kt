package com.nuvio.tv.ui.screens.player

import okhttp3.Call
import okhttp3.Request
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Remembers which requests a download makes, so that another thread can break them off.
 *
 * What brings the video may only be closed by the thread that reads from it. When another one closes it in the middle
 * of a read, either its connection is never let go of, or it goes to the next request with some of the old answer in it.
 */
internal class BreakableRequests(private val calls: Call.Factory) : Call.Factory {
    override fun newCall(request: Request): Call = calls.newCall(request).also { ofThisThread.get()?.add(it) }

    class Download {
        private val calls = ConcurrentLinkedQueue<Call>()

        @Volatile
        private var isBrokenOff = false

        fun add(call: Call) {
            calls += call
            if (isBrokenOff) call.cancel()
        }

        /** Whoever waits for an answer or reads from one gets an IOException. May be called by any thread, at any time. */
        fun breakOff() {
            isBrokenOff = true
            calls.forEach { it.cancel() }
        }

        /** The requests that this thread makes in [block] belong to this download. */
        fun <T> asking(block: () -> T): T {
            ofThisThread.set(this)
            try {
                return block()
            } finally {
                ofThisThread.remove()
            }
        }
    }

    private companion object {
        val ofThisThread = ThreadLocal<Download?>()
    }
}
