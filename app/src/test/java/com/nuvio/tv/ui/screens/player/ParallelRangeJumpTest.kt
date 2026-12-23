package com.nuvio.tv.ui.screens.player

import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.upstream.Allocation
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** Jumps to places that are being loaded already, or are about to be. */
class ParallelRangeJumpTest {

    private val file = Random(3).nextBytes(5 * CHUNK)
    private val server = MockWebServer()

    /** Where in the file each answer began. */
    private val asked = ConcurrentLinkedQueue<Int>()
    private val buffersInUse = AtomicInteger()
    private val allocateBefore = ParallelRangeDataSource.allocateChunk
    private val freeBefore = ParallelRangeDataSource.freeChunk

    @Before
    fun setUp() {
        mockkStatic(Uri::class, SystemClock::class)
        every { Uri.parse(any()) } answers { uriOf(firstArg()) }
        every { SystemClock.elapsedRealtime() } answers { System.nanoTime() / 1_000_000L }
        every { SystemClock.uptimeMillis() } answers { System.nanoTime() / 1_000_000L }
        ParallelRangeDataSource.allocateChunk = { size -> Allocation(ByteBuffer.allocate(size), 0).also { buffersInUse.incrementAndGet() } }
        ParallelRangeDataSource.freeChunk = { buffersInUse.decrementAndGet() }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val (from, to) = request.getHeader("Range")!!.removePrefix("bytes=").split("-").map { it.toInt() }
                val last = minOf(to, file.size - 1)
                asked += from
                return MockResponse().setResponseCode(206)
                    .setHeader("Accept-Ranges", "bytes")
                    .setHeader("Content-Range", "bytes $from-$last/${file.size}")
                    .setBody(Buffer().write(file, from, last - from + 1))
                    // All chunks but the first one take 8 seconds.
                    .apply { if (from >= CHUNK && from % CHUNK == 0) throttleBody(CHUNK / 80L, 100, TimeUnit.MILLISECONDS) }
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        releaseAll()
        ParallelRangeDataSource.allocateChunk = allocateBefore
        ParallelRangeDataSource.freeChunk = freeBefore
        server.shutdown()
        unmockkStatic(Uri::class, SystemClock::class)
    }

    /** Ends what is still being loaded. Everything that was given up has to return its memory. */
    private fun releaseAll() {
        ParallelRangeDataSource.releaseRetainedSession()
        val sinceNs = System.nanoTime()
        do {
            ParallelRangeDataSource.drainIdleBuffers(CHUNK.toLong())
            Thread.sleep(10)
        } while (buffersInUse.get() > 0 && System.nanoTime() - sinceNs < 5_000_000_000L)
        assertEquals(0, buffersInUse.get())
    }

    private fun uriOf(url: String): Uri = mockk(relaxed = true) {
        every { this@mockk.toString() } returns url
        every { host } returns "127.0.0.1"
        every { path } returns "/file"
        every { getQueryParameter(any()) } returns null
    }

    private val fileUri by lazy { uriOf(server.url("/file").toString()) }

    private fun source(isNative: Boolean) =
        ParallelRangeDataSource(OkHttpDataSource.Factory(OkHttpClient()), parallelConnections = 2, chunkSize = CHUNK.toLong(), useNativeMemory = isNative)

    /** Reads [length] bytes from [position] on, as the player does after a jump. Returns how long that took. */
    private fun ParallelRangeDataSource.readAt(position: Int, length: Int): Long {
        val sinceNs = System.nanoTime()
        open(DataSpec.Builder().setUri(fileUri).setPosition(position.toLong()).build())
        val bytes = ByteArray(length)
        var count = 0
        while (count < length) {
            val read = read(bytes, count, length - count)
            assertTrue("$count of $length bytes", read != C.RESULT_END_OF_INPUT)
            count += read
        }
        close()
        assertArrayEquals(file.copyOfRange(position, position + length), bytes)
        return (System.nanoTime() - sinceNs) / 1_000_000
    }

    @Test
    fun `a jump far into a chunk that is on its way does not wait for it`() {
        for (isNative in listOf(false, true)) {
            asked.clear()
            val source = source(isNative)
            source.readAt(0, CHUNK + 1)
            val position = CHUNK * 2 - 200_000

            val tookMs = source.readAt(position, 200_000)

            assertEquals("$asked", 1, asked.count { it == position })
            assertTrue("$tookMs ms", tookMs < 2_000)
            // The rest of it is brought by that request, and what comes behind it as before.
            assertEquals("$asked", 1, asked.count { it == CHUNK })
            source.readAt(CHUNK * 2 - 1_000, 2_000)
            releaseAll()
        }
    }

    @Test
    fun `a jump to a place that is about to be there waits for it`() {
        val source = source(isNative = false)
        source.readAt(0, CHUNK + 1)

        source.readAt(CHUNK + 300_000, 1_000)

        assertEquals("$asked", 0, asked.count { it == CHUNK + 300_000 })
    }

    private companion object {
        const val CHUNK = 4 * 1024 * 1024
    }
}
