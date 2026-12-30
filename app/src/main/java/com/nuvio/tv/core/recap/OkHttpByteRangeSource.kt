package com.nuvio.tv.core.recap

import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Reads small pieces of the video being played over HTTP. It gives up for good after repeated
 * failures or once it has asked often enough, so it can never get in the way of playback.
 */
class OkHttpByteRangeSource(
    client: OkHttpClient,
    private val url: String,
    private val headers: Map<String, String>,
    private val maxRequests: Int = DEFAULT_MAX_REQUESTS,
    /** Where the link led somebody else who has opened it, if anybody has. Null when nobody else opens it. */
    private val knownAddress: (() -> String?)? = null,
    /** True while somebody else is about to open the link, or waits for its answer. */
    private val isBeingOpened: () -> Boolean = { false },
    private val isServerSlow: () -> Boolean = { false },
) : ByteRangeSource {
    override fun isSlowToAnswer(): Boolean = isServerSlow()

    // A queue of its own: in the player's queue these reads would wait for the video, and the video for them.
    private val queue = Dispatcher().apply {
        maxRequests = MAX_AT_ONCE
        maxRequestsPerHost = MAX_AT_ONCE
    }
    private val client = client.newBuilder()
        .dispatcher(queue)
        .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()
    private val requests = AtomicInteger()
    private val failuresInARow = AtomicInteger()

    @Volatile
    private var closed = false

    /** Where the link led after redirects; asking there directly halves the work per read. */
    @Volatile
    private var resolvedUrl: String? = null

    /** An address that led nowhere, for example because it has expired. */
    @Volatile
    private var badAddress: String? = null

    /** False once a server did not cope with [MORE_AT_ONCE]. */
    @Volatile
    private var mayAskMore = true

    override suspend fun read(start: Long, length: Int): ByteArray? {
        if (length <= 0 || start < 0) return null
        for (attempt in 0 until ATTEMPTS) {
            // A busy server refuses for a moment; waiting a little is kinder than asking on.
            if (attempt > 0) delay(RETRY_DELAY_MS shl (attempt - 1))
            if (closed) return null
            allowAtOnce(if (mayAskMore && isSlowToAnswer()) MORE_AT_ONCE else MAX_AT_ONCE)
            val bytes = readOnce(start, length, isLastTry = attempt == ATTEMPTS - 1)
            if (bytes != null && bytes !== REFUSED) {
                failuresInARow.set(0)
                return bytes
            }
            mayAskMore = false
        }
        if (failuresInARow.incrementAndGet() >= MAX_FAILURES_IN_A_ROW) closed = true
        return null
    }

    private fun allowAtOnce(requests: Int) {
        if (queue.maxRequests == requests) return
        queue.maxRequests = requests
        queue.maxRequestsPerHost = requests
    }

    private suspend fun readOnce(start: Long, length: Int, isLastTry: Boolean): ByteArray? {
        val direct = resolvedUrl ?: addressFoundByOthers()
        if (direct != null) {
            val bytes = readFrom(direct, start, length)
            // A server that has too much to do is still the right one.
            if (bytes != null && (bytes !== REFUSED || !isLastTry)) return bytes
            // The direct address may have expired; go back to the original link.
            badAddress = direct
            resolvedUrl = null
            if (closed) return null
        }
        return readFromLink(start, length)
    }

    private fun addressFoundByOthers(): String? = knownAddress?.invoke()?.takeIf { it != badAddress }

    /**
     * A server that is slow to answer is not to be asked twice at the same moment, so whoever opens the link already goes
     * first. After that a link can still leave one request without an answer while it answers the next one at once.
     */
    private suspend fun readFromLink(start: Long, length: Int): ByteArray? {
        if (knownAddress == null) return readFrom(url, start, length)
        withTimeoutOrNull(OTHERS_PATIENCE_MS) {
            while (isBeingOpened() && knownAddress.invoke() == null) delay(LOOK_EVERY_MS)
        }
        addressFoundByOthers()?.let { return readFrom(it, start, length) }
        return coroutineScope {
            val answer = async { readFrom(url, start, length) }
            val address = async {
                var found = addressFoundByOthers()
                while (found == null) {
                    delay(LOOK_EVERY_MS)
                    found = addressFoundByOthers()
                }
                // The answer can be on its way as well by now.
                delay(ANSWER_PATIENCE_MS)
                found
            }
            select {
                answer.onAwait { it }
                address.onAwait {
                    answer.cancel()
                    readFrom(it, start, length)
                }
            }.also { address.cancel() }
        }
    }

    private suspend fun readFrom(address: String, start: Long, length: Int): ByteArray? {
        if (requests.incrementAndGet() > maxRequests) {
            closed = true
            return null
        }
        val builder = Request.Builder()
            .url(address)
            .header("Range", "bytes=$start-${start + length - 1}")
            .header("Accept-Encoding", "identity")
        for ((name, value) in headers) {
            if (SKIPPED_HEADERS.none { it.equals(name, ignoreCase = true) }) builder.header(name, value)
        }
        val request = try {
            builder.build()
        } catch (_: IllegalArgumentException) {
            closed = true
            return null
        }
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resume(null)
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        response.use { answer ->
                            readBody(answer, start, length)?.also {
                                val finalUrl = answer.request.url.toString()
                                if (finalUrl != address) resolvedUrl = finalUrl
                            }
                        }
                    } catch (_: Throwable) {
                        // This runs on a network thread, where anything thrown, even running
                        // out of memory on a large read, would close the app.
                        null
                    }
                    if (continuation.isActive) continuation.resume(result)
                }
            })
        }
    }

    /** Null when the server does not give what was asked for, and [REFUSED] when it has too much to do for that right now. */
    private fun readBody(response: Response, start: Long, length: Int): ByteArray? {
        when (response.code) {
            206 -> Unit
            429, 503 -> return REFUSED
            // A server that ignores the range sends the whole file; only its beginning is usable.
            200 -> if (start != 0L) {
                closed = true
                return null
            }
            else -> return null
        }
        val input = response.body?.byteStream() ?: return null
        val buffer = ByteArray(length)
        var filled = 0
        while (filled < length) {
            val count = input.read(buffer, filled, length - filled)
            if (count < 0) break
            filled += count
        }
        if (filled == 0) return null
        return if (filled == length) buffer else buffer.copyOf(filled)
    }

    private companion object {
        val REFUSED = ByteArray(0)

        const val DEFAULT_MAX_REQUESTS = 4_000
        const val MAX_FAILURES_IN_A_ROW = 6
        const val ATTEMPTS = 3
        const val MAX_AT_ONCE = 10

        /** So that all it mostly takes to know where a recap ends comes with the first answers. */
        const val MORE_AT_ONCE = 16
        const val RETRY_DELAY_MS = 500L
        const val CALL_TIMEOUT_SECONDS = 12L
        const val LOOK_EVERY_MS = 100L
        const val ANSWER_PATIENCE_MS = 500L
        const val OTHERS_PATIENCE_MS = 90_000L
        val SKIPPED_HEADERS = listOf("Range", "Accept-Encoding", "Content-Length", "Host")
    }
}
