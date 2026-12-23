package com.nuvio.tv.ui.screens.player

import android.net.Uri
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime
import kotlin.time.measureTimedValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PatientOpenerTest {
    private val server = MockWebServer()
    private val client = OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val uris = ConcurrentHashMap<String, Uri>()
    private val asked = ArrayList<String>()

    @Volatile
    private var videoBytes = 40L * 1024 * 1024

    /** What the link answers to the first, the second ... request. After these it leads to the video at once. */
    private val answers = ArrayDeque<() -> MockResponse>()

    private fun byteAt(position: Long): Byte = (position * 31 + position / 1000).toByte()
    private fun piece(from: Long, length: Int) = ByteArray(length) { byteAt(from + it) }
    private fun leadToVideo() = MockResponse().setResponseCode(302).setHeader("Location", "/video")
    private fun noAnswer() = MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
    private fun timesAsked(path: String) = synchronized(asked) { asked.count { it == path } }

    @Before
    fun setUp() {
        mockkStatic(Uri::class)
        every { Uri.parse(any()) } answers {
            val url = firstArg<String>()
            uris.getOrPut(url) {
                mockk(relaxed = true) {
                    every { this@mockk.toString() } returns url
                    every { getQueryParameter(any()) } returns null
                }
            }
        }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                synchronized(asked) { asked.add(path) }
                if (path == "/link") return (synchronized(answers) { answers.removeFirstOrNull() } ?: ::leadToVideo)()
                val (from, to) = request.getHeader("Range").orEmpty().removePrefix("bytes=").split("-")
                val last = minOf(to.toLongOrNull() ?: Long.MAX_VALUE, videoBytes - 1, from.toLong() + 1024 * 1024 - 1)
                return MockResponse().setResponseCode(206)
                    .setHeader("Accept-Ranges", "bytes")
                    .setHeader("Content-Range", "bytes $from-$last/$videoBytes")
                    .setBody(Buffer().write(piece(from.toLong(), (last - from.toLong() + 1).toInt())))
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        scope.cancel()
        ParallelRangeDataSource.releaseRetainedSession()
        PrefetchWindowStore.consumeHead(DataSpec(Uri.parse(link)))
        server.shutdown()
        unmockkStatic(Uri::class)
    }

    private val link by lazy { server.url("/link").toString() }

    /** The player's way to the video, as the media source factory puts it together. */
    private fun sources(opener: PatientOpener, help: Job?): DataSource.Factory = RedirectReportingDataSource.Factory(
        ParallelRangeDataSource.Factory(OkHttpDataSource.Factory(opener), parallelConnections = 2, chunkSize = 1024L * 1024),
        link,
        onOpened = {
            opener.noteOpened()
            help?.cancel()
        },
    ) {}

    private fun DataSource.read(length: Int): ByteArray {
        val bytes = ByteArray(length)
        var filled = 0
        while (filled < length) {
            val count = read(bytes, filled, length - filled)
            if (count < 0) break
            filled += count
        }
        return bytes.copyOf(filled)
    }

    @Test
    fun `the video opens from the second answer when the first one does not come`() {
        answers.add(::noAnswer)
        val opener = PatientOpener(client, link, emptyMap(), slowAfterMs = 300)
        val help = scope.launch { opener.helpWhenSlow() }
        val source = sources(opener, help).createDataSource()
        val spec = DataSpec(Uri.parse(link))

        val waited = measureTime { assertThrows(HttpDataSource.HttpDataSourceException::class.java) { source.open(spec) } }
        assertTrue("gave up after $waited", waited < 3.seconds)
        // This is what the player does right after that.
        val (length, took) = measureTimedValue { source.open(spec) }

        assertEquals(videoBytes, length)
        assertTrue("took $took", took < 1.seconds)
        assertEquals(2, timesAsked("/link"))
        assertArrayEquals(piece(0, 600_000), source.read(600_000))
        assertEquals("only the address it led to is asked from then on", 2, timesAsked("/link"))
        source.close()
    }

    @Test
    fun `the link is asked a third time when the second request gets lost as well`() {
        repeat(2) { answers.add(::noAnswer) }
        val opener = PatientOpener(client, link, emptyMap(), slowAfterMs = 300)
        val help = scope.launch { opener.helpWhenSlow() }
        val source = sources(opener, help).createDataSource()
        val spec = DataSpec(Uri.parse(link))

        val waited = measureTime { assertThrows(HttpDataSource.HttpDataSourceException::class.java) { source.open(spec) } }
        assertTrue("gave up after $waited", waited < 3.seconds)
        assertEquals(videoBytes, source.open(spec))
        runBlocking { help.join() }

        assertEquals(3, timesAsked("/link"))
        assertArrayEquals(piece(0, 1000), source.read(1000))
        source.close()
    }

    @Test
    fun `a link that answers in time is asked once`() {
        answers.add { leadToVideo().setHeadersDelay(200, TimeUnit.MILLISECONDS) }
        val opener = PatientOpener(client, link, emptyMap(), slowAfterMs = 600)
        val help = scope.launch { opener.helpWhenSlow() }
        val source = sources(opener, help).createDataSource()

        assertEquals(videoBytes, source.open(DataSpec(Uri.parse(link))))
        runBlocking { help.join() }

        assertTrue(help.isCancelled)
        assertArrayEquals(piece(0, 1000), source.read(1000))
        assertEquals(1, timesAsked("/link"))
        assertNull(PrefetchWindowStore.peekHead(Uri.parse(link)))
        source.close()
    }

    @Test
    fun `the first request may take longer than others`() {
        answers.add { leadToVideo().setHeadersDelay(900, TimeUnit.MILLISECONDS) }
        val hasty = client.newBuilder().readTimeout(400, TimeUnit.MILLISECONDS).build()
        val source = sources(PatientOpener(hasty, link, emptyMap()), help = null).createDataSource()

        assertEquals(videoBytes, source.open(DataSpec(Uri.parse(link))))
        assertArrayEquals(piece(0, 1000), source.read(1000))
        assertEquals(1, timesAsked("/link"))
        source.close()
    }

    @Test
    fun `the player's own answer counts when it comes first`() {
        answers.add { leadToVideo().setHeadersDelay(800, TimeUnit.MILLISECONDS) }
        answers.add(::noAnswer)
        val opener = PatientOpener(client, link, emptyMap(), slowAfterMs = 500)
        val help = scope.launch { opener.helpWhenSlow() }
        val source = sources(opener, help).createDataSource()

        assertEquals(videoBytes, source.open(DataSpec(Uri.parse(link))))
        runBlocking { help.join() }

        assertEquals(2, timesAsked("/link"))
        assertArrayEquals(piece(0, 1000), source.read(1000))
        assertNull(PrefetchWindowStore.peekHead(Uri.parse(link)))
        source.close()
    }

    @Test
    fun `an answer that is no video leaves the player's request alone`() {
        for (other in listOf({ MockResponse().setResponseCode(500) }, { MockResponse().setResponseCode(200).setBody("no") })) {
            answers.add { leadToVideo().setHeadersDelay(900, TimeUnit.MILLISECONDS) }
            repeat(2) { answers.add(other) }
            val opener = PatientOpener(client, link, emptyMap(), slowAfterMs = 300)
            val help = scope.launch { opener.helpWhenSlow() }
            val source = sources(opener, help).createDataSource()

            assertEquals(videoBytes, source.open(DataSpec(Uri.parse(link))))
            assertArrayEquals(piece(0, 1000), source.read(1000))
            source.close()
            ParallelRangeDataSource.releaseRetainedSession()
        }
        assertEquals(6, timesAsked("/link"))
    }

    @Test
    fun `a clip that an add-on answers with instead is not kept`() = runBlocking {
        videoBytes = 3L * 1024 * 1024

        assertNull(LinkHead.read(client, link, emptyMap()))
    }

    @Test
    fun `the next episode opens without asking its link`() = runBlocking {
        val head = LinkHead.read(client, link, mapOf("X-Key" to "1"))
        assertNotNull(head)
        assertEquals(server.url("/video").toString(), head?.servedFrom)
        head?.keepFor(link)
        assertEquals("1", server.takeRequest().getHeader("X-Key"))

        val source = sources(PatientOpener(client, link, emptyMap()), help = null).createDataSource()
        assertEquals(videoBytes, source.open(DataSpec(Uri.parse(link))))
        assertEquals(server.url("/video").toString(), source.uri.toString())
        assertArrayEquals(piece(0, 1_500_000), source.read(1_500_000))
        assertEquals(1, timesAsked("/link"))
        source.close()
    }

    @Test
    fun `other places of the video are read from where the link led as well`() = runBlocking {
        LinkHead.read(client, link, emptyMap())?.keepFor(link)
        val factory = sources(PatientOpener(client, link, emptyMap()), help = null)
        fun readAt(position: Long, length: Int): ByteArray {
            val source = factory.createDataSource()
            val spec = DataSpec.Builder().setUri(Uri.parse(link)).setPosition(position).build()
            assertEquals(videoBytes - position, source.open(spec))
            return source.read(length).also { source.close() }
        }

        // The beginning, the index at the end, and then the place where the viewer was.
        assertArrayEquals(piece(0, 200_000), readAt(0, 200_000))
        assertArrayEquals(piece(videoBytes - 300_000, 300_000), readAt(videoBytes - 300_000, 400_000))
        assertArrayEquals(piece(20_000_000, 2_500_000), readAt(20_000_000, 2_500_000))
        assertEquals(1, timesAsked("/link"))
    }
}
