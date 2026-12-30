package com.nuvio.tv.core.recap

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTimedValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OkHttpByteRangeSourceTest {
    private val file = ByteArray(100_000) { (it * 31 + 7).toByte() }
    private val server = MockWebServer()
    private val asked = ArrayList<String>()

    @Volatile
    private var doesLinkAnswer = true

    /** How many of the next requests for the file are refused, as there is too much to do. */
    private val refusals = AtomicInteger()

    /** What it is asked for is answered once this has come down. */
    @Volatile
    private var mayAnswer = CountDownLatch(0)

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                synchronized(asked) { asked.add(request.path.orEmpty()) }
                mayAnswer.await(10, TimeUnit.SECONDS)
                return when {
                    request.path == "/gone" -> MockResponse().setResponseCode(403)
                    request.path == "/file" && refusals.getAndUpdate { maxOf(it - 1, 0) } > 0 -> MockResponse().setResponseCode(503)
                    request.path != "/link" -> piece(request.getHeader("Range").orEmpty())
                    doesLinkAnswer -> MockResponse().setResponseCode(302).setHeader("Location", "/file")
                    else -> MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                }
            }
        }
        server.start()
    }

    @After
    fun tearDown() = server.shutdown()

    private fun piece(range: String): MockResponse {
        val (from, to) = range.removePrefix("bytes=").split("-").map { it.toInt() }
        return MockResponse().setResponseCode(206).setBody(Buffer().write(file, from, to - from + 1))
    }

    private fun source(isBeingOpened: () -> Boolean = { false }, isServerSlow: () -> Boolean = { false }, knownAddress: (() -> String?)?) =
        OkHttpByteRangeSource(
            OkHttpClient(), server.url("/link").toString(), emptyMap(),
            knownAddress = knownAddress, isBeingOpened = isBeingOpened, isServerSlow = isServerSlow,
        )

    /** How many requests this source makes before the first one is answered. */
    private suspend fun OkHttpByteRangeSource.asksAtOnce(): Int = coroutineScope {
        val answers = CountDownLatch(1).also { mayAnswer = it }
        fun count() = synchronized(asked) { asked.size }
        val before = count()
        val reads = List(40) { index -> async(Dispatchers.IO) { read(index * 100L, 100) } }
        var made = 0
        while (true) {
            delay(500)
            if (count() - before == made) break
            made = count() - before
        }
        answers.countDown()
        for ((index, bytes) in reads.awaitAll().withIndex()) assertArrayEquals(file.copyOfRange(index * 100, index * 100 + 100), bytes)
        made
    }

    @Test
    fun `asks the link once, and after that where it leads`() = runBlocking {
        val source = source { null }

        assertArrayEquals(file.copyOfRange(10, 30), source.read(10, 20))
        assertArrayEquals(file.copyOfRange(500, 900), source.read(500, 400))
        assertEquals(listOf("/link", "/file", "/file"), asked)
    }

    @Test
    fun `reads where the player was led when the link does not answer`() = runBlocking {
        doesLinkAnswer = false
        val startedAt = System.nanoTime()
        val source = source { if (System.nanoTime() - startedAt > 300_000_000L) server.url("/file").toString() else null }

        val (bytes, took) = measureTimedValue { source.read(10, 20) }

        assertArrayEquals(file.copyOfRange(10, 30), bytes)
        assertTrue("took $took", took < 5.seconds)
        assertEquals(listOf("/link", "/file"), asked)
    }

    @Test
    fun `leaves the link to the player while that waits for its answer`() = runBlocking {
        val startedAt = System.nanoTime()
        fun isPast(ms: Long) = System.nanoTime() - startedAt > ms * 1_000_000
        val source = source(isBeingOpened = { !isPast(500) }) { if (isPast(400)) server.url("/file").toString() else null }

        assertArrayEquals(file.copyOfRange(10, 30), source.read(10, 20))
        assertTrue(isPast(400))
        assertEquals(listOf("/file"), asked)
    }

    @Test
    fun `asks the link itself once the player no longer waits for it`() = runBlocking {
        val startedAt = System.nanoTime()
        val source = source(isBeingOpened = { System.nanoTime() - startedAt < 400_000_000L }) { null }

        assertArrayEquals(file.copyOfRange(10, 30), source.read(10, 20))
        assertEquals(listOf("/link", "/file"), asked)
    }

    @Test
    fun `goes back to the link when the player's address does not work here`() = runBlocking {
        val source = source(isBeingOpened = { true }) { server.url("/gone").toString() }

        assertArrayEquals(file.copyOfRange(10, 30), source.read(10, 20))
        assertEquals(listOf("/gone", "/link", "/file"), asked)
    }

    @Test
    fun `a server that is slow to answer is asked for more at once`() = runBlocking {
        for (isSlow in listOf(false, true)) {
            val source = source(isServerSlow = { isSlow }) { server.url("/file").toString() }

            assertEquals(isSlow, source.isSlowToAnswer())
            assertEquals(if (isSlow) 16 else 10, source.asksAtOnce())
        }
    }

    @Test
    fun `a slow server that has too much to do is asked for less from then on`() = runBlocking {
        val source = source(isServerSlow = { true }) { server.url("/file").toString() }
        refusals.set(1)

        assertArrayEquals(file.copyOfRange(10, 30), source.read(10, 20))
        assertEquals("the address is the right one", listOf("/file", "/file"), asked)
        assertEquals(10, source.asksAtOnce())
    }

    @Test
    fun `a server that keeps refusing is asked by the link once more`() = runBlocking {
        val source = source { server.url("/file").toString() }
        refusals.set(3)

        assertArrayEquals(file.copyOfRange(10, 30), source.read(10, 20))
        assertEquals(listOf("/file", "/file", "/file", "/link", "/file"), asked)
    }
}
