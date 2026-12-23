package com.nuvio.tv.core.recap

import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTimedValue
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

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                synchronized(asked) { asked.add(request.path.orEmpty()) }
                return when {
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

    private fun source(knownAddress: (() -> String?)?) =
        OkHttpByteRangeSource(OkHttpClient(), server.url("/link").toString(), emptyMap(), knownAddress = knownAddress)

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
}
