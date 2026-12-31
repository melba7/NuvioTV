package com.nuvio.tv.core.debrid

import com.nuvio.tv.core.debrid.PremiumizeDownloads.Stage
import com.nuvio.tv.core.debrid.PremiumizeDownloads.State
import com.nuvio.tv.data.local.DebridSettingsDataStore
import com.nuvio.tv.data.remote.api.PremiumizeApi
import com.nuvio.tv.domain.model.DebridSettings
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import io.mockk.every
import io.mockk.mockk
import java.net.URLDecoder
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory

class PremiumizeDownloadsTest {
    private val hash = "7db44b3713094e622246b715de410bb9b6d91230"
    private val file = PremiumizeFile(hash, "A.Film.2026.1080p.WEB.mkv")
    private val server = MockWebServer()
    private val asked = ArrayList<String>()
    private var isCached = false
    private var transfers = ""
    private var created = """{"status":"success","type":"torrent","id":"new","name":"A.Film.2026.1080p.WEB"}"""
    private var content = ""

    @Before
    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                synchronized(asked) { asked.add("${request.path} ${URLDecoder.decode(request.body.readUtf8(), "UTF-8")}".trim()) }
                if (request.getHeader("Authorization") != "Bearer key") return MockResponse().setResponseCode(401)
                val body = when (request.path) {
                    "/api/cache/check" -> """{"status":"success","response":[$isCached],"filename":[null],"filesize":[0]}"""
                    "/api/transfer/list" -> """{"status":"success","transfers":[$transfers]}"""
                    "/api/transfer/create" -> created
                    "/api/transfer/directdl" -> """{"status":"success","content":[$content]}"""
                    else -> return MockResponse().setResponseCode(404)
                }
                return MockResponse().setBody(body)
            }
        }
        server.start()
    }

    @After
    fun stop() = server.shutdown()

    private fun downloads(key: String = "key"): PremiumizeDownloads {
        val api = Retrofit.Builder().baseUrl(server.url("/"))
            .addConverterFactory(MoshiConverterFactory.create(Moshi.Builder().add(KotlinJsonAdapterFactory()).build()))
            .build().create(PremiumizeApi::class.java)
        val settings = mockk<DebridSettingsDataStore> { every { settings } returns flowOf(DebridSettings(premiumizeApiKey = key)) }
        return PremiumizeDownloads(settings, api, LocalDebridService(mockk(), api), PremiumizeDirectDownloadFileSelector())
    }

    private fun transfer(id: String, status: String, progress: String, message: String = "", more: String = "") =
        """{"id":"$id","name":"Something else","status":"$status","progress":$progress,"message":"$message","folder_id":null$more}"""

    private fun timesCreated() = synchronized(asked) { asked.count { it.startsWith("/api/transfer/create") } }

    @Test
    fun `a link names the torrent and the file`() {
        val link = "https://addon.example/play/movie/premiumize/abcdef0123/Key9/${hash.uppercase()}/A%20Film%20%2B%20More+.mkv?x=1"
        assertEquals(PremiumizeFile(hash, "A Film + More+.mkv"), PremiumizeFile.behind(link))
        assertEquals(PremiumizeFile(hash, null), PremiumizeFile.behind("https://addon.example/Premiumize/$hash"))
        assertEquals("a name that is not written properly", "50%.mkv", PremiumizeFile.behind("https://addon.example/premiumize/$hash/50%.mkv")?.name)
    }

    @Test
    fun `other links do not`() {
        assertNull(PremiumizeFile.behind("https://addon.example/play/torbox/$hash/film.mkv"))
        assertNull(PremiumizeFile.behind("https://addon.example/play/premiumize/${hash.dropLast(1)}/film.mkv"))
        assertNull(PremiumizeFile.behind("https://premiumize/$hash/film.mkv"))
        assertNull(PremiumizeFile.behind(""))
    }

    @Test
    fun `what is not on its way is asked for once, and then followed`() = runBlocking {
        val download = downloads().download(file)
        assertEquals(State(Stage.DOWNLOADING), download.look())
        assertTrue(asked.any { it.startsWith("/api/transfer/create src=magnet:?xt=urn:btih:$hash&tr=udp") })
        transfers = transfer("other", "finished", "1.0") + "," + transfer("new", "running", "0.374", "3 peers")
        assertEquals(State(Stage.DOWNLOADING, 37, "3 peers"), download.look())
        transfers = transfer("new", "seeding", "1")
        assertEquals(Stage.READY, download.look().stage)
        assertEquals(1, timesCreated())
    }

    @Test
    fun `what the add-on has asked for is not asked for again`() = runBlocking {
        transfers = transfer("a", "queued", "0", more = ""","src":"magnet:?xt=urn:btih:${hash.uppercase()}&dn=x"""")
        assertEquals(State(Stage.DOWNLOADING), downloads().download(file).look())
        transfers = """{"id":"b","name":"a.film.2026.1080p.web","status":"running","progress":0.5,"message":null}"""
        assertEquals(State(Stage.DOWNLOADING, 50), downloads().download(file).look())
        assertEquals(0, timesCreated())
    }

    @Test
    fun `one that has failed before is tried once more`() = runBlocking {
        val failed = ""","src":"magnet:?xt=urn:btih:$hash""""
        transfers = transfer("old", "error", "0", "no peers", failed)
        val download = downloads().download(file)
        assertEquals(Stage.DOWNLOADING, download.look().stage)
        transfers = transfer("new", "running", "0") + "," + transfer("old", "error", "0", "no peers", failed)
        assertEquals(Stage.DOWNLOADING, download.look().stage)
        transfers = transfer("new", "error", "0", "still no peers") + "," + transfer("old", "error", "0", "no peers", failed)
        assertEquals(State(Stage.FAILED, 0, "still no peers"), download.look())
        assertEquals(1, timesCreated())
    }

    @Test
    fun `it says when it takes no more downloads`() = runBlocking {
        created = """{"status":"error","message":"Account limit reached","code":"limit"}"""
        assertEquals(State(Stage.FAILED, 0, "Account limit reached"), downloads().download(file).look())
        created = """{"status":"error","message":"You already have this job added."}"""
        assertEquals(Stage.DOWNLOADING, downloads().download(file).look().stage)
    }

    @Test
    fun `what it has is ready, whatever its list says`() = runBlocking {
        isCached = true
        assertEquals(State(Stage.READY), downloads().download(file).look())
        assertEquals(setOf(hash), downloads().readyOnes(listOf(hash)))
        assertEquals(0, timesCreated())
    }

    @Test
    fun `no answer is no failure`() = runBlocking {
        assertEquals(State(Stage.UNKNOWN, 0, "HTTP 401"), downloads("wrong").download(file).look())
        assertNull(downloads("wrong").readyOnes(listOf(hash)))
        assertFalse(downloads(" ").isConnected())
        val download = downloads().download(file)
        server.shutdown()
        assertEquals(Stage.UNKNOWN, download.look().stage)
    }

    @Test
    fun `its own link leads to the file that was chosen`() = runBlocking {
        fun entry(path: String, size: Int) = """{"path":"$path","size":$size,"link":"https://its.example/${path.substringAfterLast('/')}"}"""
        content = listOf(entry("F/Sample.mkv", 5), entry("F/A.Film.2026.1080p.WEB.mkv", 900), entry("F/Extra.mkv", 1000), entry("F/read.txt", 1)).joinToString(",")
        assertEquals("https://its.example/A.Film.2026.1080p.WEB.mkv", downloads().linkTo(file, null, null))
        assertEquals("the largest one of a film", "https://its.example/Extra.mkv", downloads().linkTo(file.copy(name = "Renamed.mkv"), null, null))
        content = listOf(entry("S/Show.S01E01.mkv", 900), entry("S/Show.S01E02.mkv", 800)).joinToString(",")
        assertEquals("https://its.example/Show.S01E02.mkv", downloads().linkTo(file, 1, 2))
        assertNull("not any other episode", downloads().linkTo(file, 1, 3))
        content = ""
        assertNull(downloads().linkTo(file, null, null))
    }
}
