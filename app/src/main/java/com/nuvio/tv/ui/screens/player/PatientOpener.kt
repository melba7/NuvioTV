package com.nuvio.tv.ui.screens.player

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Helps the player with a link that is slow to answer. An add-on can need most of a minute to find a video, while the
 * player gives up each request after 15 seconds and asks again, and the add-on may then have to start over. So the
 * player's first request may wait for longer. In case that one got lost, this asks the link again after a while. What
 * it gets then is kept for the player, whose own request is given up: it tries again at once and finds the video.
 */
internal class PatientOpener(
    private val client: OkHttpClient,
    private val link: String,
    private val headers: Map<String, String>,
    private val slowAfterMs: Long = SLOW_AFTER_MS,
) : Call.Factory {
    private val linkUrl = link.toHttpUrlOrNull()?.toString()
    private val unanswered = ConcurrentLinkedQueue<Call>()

    @Volatile
    private var isOpened = false

    /** Makes the player's requests, and keeps those to the link in mind until the video is open. */
    override fun newCall(request: Request): Call {
        if (isOpened || request.url.toString() != linkUrl) return client.newCall(request)
        val caller = if (unanswered.isEmpty()) client.waitingFor(FIRST_PATIENCE_SECONDS) else client
        return caller.newCall(request).also(unanswered::add)
    }

    /** To be told as soon as the player has opened the video. */
    fun noteOpened() {
        isOpened = true
        unanswered.clear()
    }

    suspend fun helpWhenSlow(): Unit = coroutineScope {
        val helpers = this
        for (request in 1..MORE_REQUESTS) {
            delay(slowAfterMs)
            if (isOpened) break
            launch {
                val askedAtMs = SystemClock.uptimeMillis()
                val head = LinkHead.read(client, link, headers)
                val tookMs = SystemClock.uptimeMillis() - askedAtMs
                Log.i(TAG, "SLOW_LINK: request $request more ${if (head == null) "found no video" else "found the video"} after $tookMs ms")
                if (head == null || isOpened) return@launch
                head.keepFor(link)
                unanswered.forEach { it.cancel() }
                helpers.cancel()
            }
        }
    }

    private companion object {
        const val TAG = "PlayerMediaSource"

        /** Links that answer at all mostly do so sooner. */
        const val SLOW_AFTER_MS = 9_000L
        const val MORE_REQUESTS = 2
        const val FIRST_PATIENCE_SECONDS = 40L
    }
}

private fun OkHttpClient.waitingFor(seconds: Long): OkHttpClient = newBuilder().readTimeout(seconds, TimeUnit.SECONDS).build()

/** The beginning of a video, and where the link to it has led. */
internal class LinkHead(val servedFrom: String, val totalBytes: Long, val bytes: ByteArray) {

    /** Has the player open the video from this when it is given the [link] within the next minutes. */
    fun keepFor(link: String) {
        PrefetchWindowStore.putHead(
            ParallelRangeDataSource.BootstrapCacheEntry(
                requestUri = Uri.parse(link),
                startPosition = 0L,
                resolvedUri = Uri.parse(servedFrom),
                openLength = totalBytes,
                totalFileLength = totalBytes,
                bootstrapData = bytes,
                bootstrapSize = bytes.size,
                createdAtUptimeMs = SystemClock.uptimeMillis(),
            )
        )
    }

    companion object {
        private const val LENGTH = 256 * 1024
        private const val PATIENCE_SECONDS = 60L

        /** Add-ons answer with a short clip when they cannot play a video, for example because it is still on its way. */
        private const val MIN_VIDEO_BYTES = 30L * 1024 * 1024
        private val CONTENT_RANGE = Regex("bytes 0-(\\d+)/(\\d+)")

        /** Asks the [link], and waits for longer than the player does. Null when it does not lead to a video. */
        suspend fun read(client: OkHttpClient, link: String, headers: Map<String, String>): LinkHead? {
            val request = try {
                Request.Builder().url(link).header("User-Agent", PlayerMediaSourceFactory.DEFAULT_USER_AGENT).apply {
                    headers.forEach { (name, value) -> header(name, value) }
                    header("Range", "bytes=0-${LENGTH - 1}")
                    header("Accept-Encoding", "identity")
                }.build()
            } catch (_: IllegalArgumentException) {
                return null
            }
            return suspendCancellableCoroutine { continuation ->
                val call = client.waitingFor(PATIENCE_SECONDS).newCall(request)
                call.timeout().timeout(PATIENCE_SECONDS, TimeUnit.SECONDS)
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) = finish(null)

                    override fun onResponse(call: Call, response: Response) = finish(
                        try {
                            response.use(::headOf)
                        } catch (_: Throwable) {
                            // This runs on a network thread, where anything thrown would close the app.
                            null
                        }
                    )

                    private fun finish(head: LinkHead?) {
                        if (continuation.isActive) continuation.resume(head)
                    }
                })
            }
        }

        private fun headOf(response: Response): LinkHead? {
            if (response.code != 206) return null
            val (last, total) = CONTENT_RANGE.find(response.header("Content-Range").orEmpty())?.destructured ?: return null
            val totalBytes = total.toLong()
            if (totalBytes < MIN_VIDEO_BYTES || last.toLong() != LENGTH - 1L) return null
            val bytes = response.body.bytes()
            return if (bytes.size == LENGTH) LinkHead(response.request.url.toString(), totalBytes, bytes) else null
        }
    }
}
