package com.nuvio.tv.ui.screens.player

import android.net.Uri
import android.os.SystemClock
import com.nuvio.tv.core.recap.SkipDiary
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Helps the player with a link that is slow to answer. An add-on can need most of a minute to find a video, while the
 * player gives up each request after 15 seconds and asks again, and the add-on may then have to start over. So the
 * player's first request may wait for longer. In case that one got lost, this asks the link again after a while. What
 * it gets then is kept for the player, whose own request is given up: it tries again at once and finds the video.
 *
 * The server that the link leads to can be slow to answer as well. After the beginning of the video, the player asks it for
 * the index at the end of the file, so that is asked for at the same time.
 */
internal class PatientOpener(
    private val client: OkHttpClient,
    private val link: String,
    private val headers: Map<String, String>,
    private val slowAfterMs: Long = SLOW_AFTER_MS,
) : Call.Factory {
    private val address = link.toHttpUrlOrNull()
    private val unanswered = ConcurrentLinkedQueue<Call>()

    private val isEndAskedFor = AtomicBoolean()

    @Volatile
    private var isOpened = false

    /** The first requests to the server that has the video tell how long it takes to answer. */
    private val timing = client.newBuilder().addInterceptor { timed(it, System.nanoTime()) }.build()
    private val answers = AtomicInteger()

    /** Makes the player's requests, and keeps those to the link in mind until the video is open. */
    override fun newCall(request: Request): Call {
        if (isOpened || request.url != address) return (if (answers.get() < TIMED_ANSWERS) timing else client).newCall(request)
        KeptWindows.expect(link)
        val caller = if (unanswered.isEmpty()) forLink().waitingFor(FIRST_PATIENCE_SECONDS) else forLink()
        return caller.newCall(request).also(unanswered::add)
    }

    private fun forLink(): OkHttpClient = client.newBuilder().addNetworkInterceptor(WayToVideo()).build()

    private fun timed(chain: Interceptor.Chain, sinceNs: Long): Response = chain.proceed(chain.request()).also {
        answers.incrementAndGet()
        AnswerTimes.note(link, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sinceNs))
    }

    /** Sees where the link leads a request, and has the end of the video asked for as soon as that is known. */
    private inner class WayToVideo : Interceptor {
        private var ledOnAtNs = 0L

        override fun intercept(chain: Interceptor.Chain): Response {
            if (chain.request().url.host != address?.host) return timed(chain, ledOnAtNs)
            val answer = chain.proceed(chain.request())
            ledOnAtNs = System.nanoTime()
            val next = answer.header("Location")?.takeIf { answer.isRedirect }?.let(answer.request.url::resolve)
            // The add-on may still be looking for the video, and nothing else is asked of it in that time.
            if (next != null && next.host != address?.host) askForEnd(chain.call().request().newBuilder().url(next).removeHeader("Authorization").build())
            return answer
        }
    }

    /** Asks for the end of the file that this [request] asks for the beginning of. */
    private fun askForEnd(request: Request) {
        if (request.header("Range") == null || !isEndAskedFor.compareAndSet(false, true)) return
        val asking = CompletableFuture<Unit>()
        KeptWindows.expectEnd(link, asking)
        val forEnd = request.newBuilder().header("Range", "bytes=-${KeptWindows.END_BYTES}").header("Accept-Encoding", "identity").build()
        client.newCall(forEnd).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                asking.complete(Unit)
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use(::endOf)?.let { KeptWindows.add(link, it) }
                } catch (_: Throwable) {
                    // This runs on a network thread, where anything thrown would close the app. The player asks by itself then.
                } finally {
                    asking.complete(Unit)
                }
            }
        })
    }

    /** Null when the server does not know how to send the end of a file, and sends all of it, for example. */
    private fun endOf(response: Response): KeptWindow? {
        if (response.code != 206) return null
        val (first, last, total) = CONTENT_RANGE.find(response.header("Content-Range").orEmpty())?.destructured ?: return null
        if (last.toLong() != total.toLong() - 1 || last.toLong() - first.toLong() >= KeptWindows.END_BYTES) return null
        val bytes = response.body.bytes()
        return if (first.toLong() + bytes.size == total.toLong()) KeptWindow(first.toLong(), bytes, isEnd = true) else null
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
                val head = LinkHead.read(forLink(), link, headers)
                val tookMs = SystemClock.uptimeMillis() - askedAtMs
                SkipDiary.note("slow link: request $request more ${if (head == null) "found no video" else "found the video"} after $tookMs ms")
                if (head == null || isOpened) return@launch
                head.keepFor(link)
                unanswered.forEach { it.cancel() }
                helpers.cancel()
            }
        }
    }

    private companion object {
        /** Links that answer at all mostly do so sooner. */
        const val SLOW_AFTER_MS = 9_000L
        const val MORE_REQUESTS = 2
        const val FIRST_PATIENCE_SECONDS = 40L
        const val TIMED_ANSWERS = 3
        val CONTENT_RANGE = Regex("bytes (\\d+)-(\\d+)/(\\d+)")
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
        const val MIN_VIDEO_BYTES = 30L * 1024 * 1024
        private val CONTENT_RANGE = Regex("bytes 0-(\\d+)/(\\d+)")

        /**
         * Asks the [link], and waits for longer than the player does. Null when it does not lead to a video, and then [onOther]
         * is told what came instead, on any thread.
         */
        suspend fun read(client: OkHttpClient, link: String, headers: Map<String, String>, onOther: (String) -> Unit = {}): LinkHead? {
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
                    override fun onFailure(call: Call, e: IOException) {
                        if (continuation.isActive) onOther("no answer, ${e.javaClass.simpleName}")
                        finish(null)
                    }

                    override fun onResponse(call: Call, response: Response) = finish(
                        try {
                            response.use(::headOf) ?: null.also {
                                onOther("HTTP ${response.code}, ${response.header("Content-Range")?.substringAfterLast('/') ?: response.header("Content-Length")} bytes")
                            }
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
