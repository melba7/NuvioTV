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
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.random.Random

/** Jumps to places that are being loaded already, or are about to be, or that were kept from before. */
class ParallelRangeJumpTest {

    private val file = Random(3).nextBytes(5 * CHUNK)
    private val server = MockWebServer()

    /** Where in the file each answer began. */
    private val asked = ConcurrentLinkedQueue<Int>()

    /** Which address was asked for each of them. */
    private val askedPaths = ConcurrentLinkedQueue<String>()
    private val buffersInUse = AtomicInteger()

    /** How long the server takes for each answer. */
    @Volatile
    private var answerMs = 0L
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
                askedPaths += request.path!!
                return MockResponse().setResponseCode(206)
                    .setHeader("Accept-Ranges", "bytes")
                    .setHeader("Content-Range", "bytes $from-$last/${file.size}")
                    .setBody(Buffer().write(file, from, last - from + 1))
                    .setHeadersDelay(answerMs, TimeUnit.MILLISECONDS)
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
        KeptWindows.letGo("$fileUri")
        AwaitedAddress.forget()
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

    private fun source(isNative: Boolean, client: OkHttpClient = OkHttpClient()) =
        ParallelRangeDataSource(OkHttpDataSource.Factory(BreakableRequests(client)), parallelConnections = 2, chunkSize = CHUNK.toLong(), useNativeMemory = isNative)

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

    /** What the player is told about where the video is served from. */
    private fun ParallelRangeDataSource.addressAt(position: Int): String {
        open(DataSpec.Builder().setUri(fileUri).setPosition(position.toLong()).build())
        return uri.toString().also { close() }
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

    @Test
    fun `a jump to shortly before the end of a chunk asks for the next one at the same time`() {
        val source = source(isNative = false)
        source.readAt(0, 1_000)
        answerMs = 2_000L

        val tookMs = source.readAt(CHUNK * 3 - 1_000, 2_000)

        assertTrue("$tookMs ms", tookMs in 2_000..3_500)
        answerMs = 0L
    }

    private fun keep(from: Int, until: Int) = KeptWindow(from.toLong(), file.copyOfRange(from, until))

    @Test
    fun `a video opens from what was kept of it, and asks for what is behind that at once`() {
        val index = file.size - 50_000
        val start = CHUNK * 2 - 300_000
        // Kept in several pieces, which end in the middle of the third chunk.
        val end = CHUNK * 2 + 700_000
        for (isNative in listOf(false, true)) {
            asked.clear()
            KeptWindows.keep("$fileUri", listOf(keep(index, file.size), keep(start, start + 400_000), keep(start + 400_000, end)))
            val source = source(isNative)
            source.readAt(0, 1_000)

            source.readAt(index, 50_000)
            source.readAt(start + 1_000, end - start - 1_000)
            // The first chunk goes on being loaded, and the one behind the kept part is loaded ahead.
            assertEquals("no request for what is there", emptyList<Int>(), asked.filter { it / CHUNK !in listOf(0, 3) })
            val tookMs = source.readAt(start + 1_000, end - start + 200_000)

            assertEquals("$asked", listOf(end), asked.filter { it / CHUNK !in listOf(0, 3) })
            assertTrue("$tookMs ms", tookMs < 2_000)
            releaseAll()
        }
    }

    @Test
    fun `what is behind a kept part is taken from its chunk when that is loaded`() {
        val source = source(isNative = false)
        source.readAt(0, CHUNK + 1)
        source.readAt(CHUNK + 1, CHUNK - 1)
        asked.clear()
        KeptWindows.keep("$fileUri", listOf(keep(CHUNK + 1_000, CHUNK + 500_000)))

        source.readAt(CHUNK + 1_000, 900_000)

        assertEquals("$asked", 0, asked.count { it / CHUNK == 1 })
    }

    /** Has the player open the file with these [windows] of it, while its link is still being asked. */
    private fun keepOnDevice(vararg windows: KeptWindow) {
        AwaitedAddress.ask("$fileUri")
        KeptWindows.keep("$fileUri", windows.toList())
        val beginning = windows.first().bytes
        PrefetchWindowStore.putHead(
            ParallelRangeDataSource.BootstrapCacheEntry(
                requestUri = fileUri, startPosition = 0L, resolvedUri = null, openLength = file.size.toLong(), totalFileLength = file.size.toLong(),
                bootstrapData = beginning, bootstrapSize = beginning.size, createdAtUptimeMs = SystemClock.uptimeMillis(),
            )
        )
    }

    @Test
    fun `a video plays from the device while its link is being asked, and goes on where that leads`() {
        val index = file.size - 50_000
        val start = CHUNK * 2 - 300_000
        val end = CHUNK * 2 + 700_000
        for (isNative in listOf(false, true)) {
            asked.clear()
            askedPaths.clear()
            keepOnDevice(keep(0, 200_000), keep(index, file.size), keep(start, end))
            val source = source(isNative)

            source.readAt(0, 100_000)
            source.readAt(index, 50_000)
            source.readAt(start, end - start)
            assertEquals("nobody is asked for what is there", emptyList<Int>(), asked.toList())
            assertEquals("$fileUri", source.addressAt(start))

            // The link answers half a second after the player has got to the end of what is there.
            val served = server.url("/served").toString()
            val answer = thread { Thread.sleep(500); AwaitedAddress.answer("$fileUri", served) }
            val tookMs = source.readAt(end - 1_000, 200_000)

            assertTrue("$tookMs ms", tookMs in 450..2_000)
            assertEquals("$asked", 1, asked.count { it == end })
            assertEquals("only where the link leads", setOf("/served"), askedPaths.toSet())
            assertEquals("whoever opens it from now on knows", served, source.addressAt(end))
            answer.join()
            AwaitedAddress.forget()
            releaseAll()
        }
    }

    @Test
    fun `a jump takes the player away from waiting for the link`() {
        keepOnDevice(keep(0, 200_000), keep(CHUNK, CHUNK + 400_000))
        val source = source(isNative = false)
        source.readAt(0, 1_000)
        source.open(DataSpec.Builder().setUri(fileUri).setPosition(199_000L).build())
        var failure: Throwable? = null
        val loader = thread {
            val bytes = ByteArray(10_000)
            failure = runCatching { while (true) source.read(bytes, 0, bytes.size) }.exceptionOrNull()
        }
        Thread.sleep(500)
        assertTrue(loader.isAlive)

        // The player does this when the viewer goes somewhere else.
        loader.interrupt()
        loader.join(2_000)

        assertTrue("$failure", failure is IOException)
        source.close()
        source.readAt(CHUNK, 400_000)
        assertEquals(emptyList<Int>(), asked.toList())
    }

    @Test
    fun `a jump ends a load at once that the server has yet to answer`() {
        for (isNative in listOf(false, true)) {
            asked.clear()
            answerMs = 0L
            val source = source(isNative)
            source.readAt(0, 1_000)
            answerMs = 2_000L
            val position = CHUNK * 2 + 10_000
            var failure: Throwable? = null
            val loader = thread { failure = runCatching { source.readAt(position, 1_000) }.exceptionOrNull() }
            Thread.sleep(500)
            assertTrue(loader.isAlive)

            loader.interrupt()
            loader.join(500)

            assertFalse("it goes on with what nobody wants any more", loader.isAlive)
            assertTrue("$failure", failure is IOException)
            assertEquals("$asked", 1, asked.count { it / CHUNK == 2 })
            source.close()
            answerMs = 0L
            releaseAll()
        }
    }

    @Test
    fun `the video stops where its link turns out to lead nowhere`() {
        keepOnDevice(keep(0, 200_000))
        val source = source(isNative = false)
        val failure = CompletableFuture.supplyAsync { runCatching { source.readAt(0, 300_000) }.exceptionOrNull() }
        Thread.sleep(300)
        assertFalse(failure.isDone)

        AwaitedAddress.forget()

        // From then on the link is used as it is, as if nothing had been there.
        assertNull("${failure.get(5, TimeUnit.SECONDS)}", failure.get())
        assertEquals(setOf("/file"), askedPaths.toSet())
    }

    @Test
    fun `what is loaded is there for whoever stores it, also when the player is closed`() {
        for (isNative in listOf(false, true)) {
            source(isNative).readAt(0, CHUNK - 1_000)
            assertNull("another video", ParallelRangeDataSource.holdLoaded(uriOf("http://another")))

            val loaded = ParallelRangeDataSource.holdLoaded(fileUri)!!
            ParallelRangeDataSource.letGoOfLoadedChunks()
            ParallelRangeDataSource.releaseRetainedSession()

            assertArrayEquals(file.copyOfRange(1_234, 501_234), loaded.read(1_234L, 500_000))
            assertArrayEquals(file.copyOfRange(CHUNK - 10, CHUNK), loaded.read(CHUNK - 10L, 10))
            assertNull("the next chunk is not there", loaded.read(CHUNK - 10L, 11))
            assertNull(loaded.read(CHUNK * 3L, 10))
            assertTrue(buffersInUse.get() > 0)
            loaded.close()
            releaseAll()
            assertNull("nothing is played", ParallelRangeDataSource.holdLoaded(fileUri))
        }
    }

    /** What okio does when another thread closes a connection just as a read from it begins. */
    @Test
    fun `an answer that is closed just as it is read does not take the app along`() {
        val uncaught = ConcurrentLinkedQueue<Throwable>()
        val handlerBefore = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> uncaught += error }
        try {
            for (failsAtReading in listOf(true, false)) {
                val toFail = AtomicInteger(1)
                val client = OkHttpClient.Builder().addInterceptor { chain ->
                    val answer = chain.proceed(chain.request())
                    val isSecondChunk = chain.request().header("Range").orEmpty().startsWith("bytes=$CHUNK-")
                    if (!isSecondChunk || toFail.getAndDecrement() <= 0) return@addInterceptor answer
                    val body = answer.body!!
                    val failing = object : ForwardingSource(body.source()) {
                        override fun read(sink: Buffer, byteCount: Long): Long =
                            if (failsAtReading) throw AssertionError("read") else super.read(sink, byteCount)

                        override fun close() {
                            super.close()
                            throw AssertionError("close")
                        }
                    }
                    answer.newBuilder().body(failing.buffer().asResponseBody(body.contentType(), body.contentLength())).build()
                }.build()

                val reading = CompletableFuture.runAsync { source(isNative = false, client).readAt(0, CHUNK + 1_000) }
                reading.get(20, TimeUnit.SECONDS)

                assertTrue("it was not tried", toFail.get() <= 0)
                releaseAll()
            }
            assertEquals("$uncaught", 0, uncaught.size)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(handlerBefore)
        }
    }

    private companion object {
        const val CHUNK = 4 * 1024 * 1024
    }
}
