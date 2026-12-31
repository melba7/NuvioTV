package com.nuvio.tv.core.links

import com.nuvio.tv.core.links.SearchServerException.Kind
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The answers are those of Jackett 0.25.388 for a site that was made up for it. */
class JackettTest {
    private val web = MockWebServer()
    private val jackett = Jackett()
    private val asked = ConcurrentLinkedQueue<String>()
    private var hasPassword = false
    private var sites = site("films", 2000, 100001) + site("songs", 3000, 100003) + site("mixed", 3000, 5000) + site("own", 100001)
    private val server get() = SearchServer(web.url("/"), "key")

    private fun site(id: String, vararg categories: Int) =
        """<indexer id="$id" configured="true"><title>The $id</title><description>Of $id</description><link>http://$id.invalid/</link><caps>""" +
            """<server title="Jackett" /><categories>${categories.joinToString("") { """<category id="$it" name="C" />""" }}</categories></caps></indexer>"""

    private fun item(title: String, category: Int, link: String, more: String = "", size: String = "4800000000") =
        """<item><title>$title</title><guid>$link</guid><jackettindexer id="films">The films</jackettindexer><type>public</type>
        <pubDate>Tue, 01 Dec 2026 10:00:00 +0000</pubDate><size>$size</size><description /><link>$link</link><category>$category</category>
        <category>100001</category><enclosure url="$link" length="$size" type="application/x-bittorrent" />
        <torznab:attr name="category" value="$category" />$more</item>"""

    private fun answer(items: String) = MockResponse().setBody(
        """<?xml version="1.0" encoding="UTF-8"?><rss version="2.0" xmlns:atom="http://www.w3.org/2005/Atom"
        xmlns:torznab="http://torznab.com/schemas/2015/feed"><channel><atom:link href="http://127.0.0.1:9117/" rel="self" type="application/rss+xml" />
        <title>AggregateSearch</title><link>http://127.0.0.1/</link><category>search</category>$items</channel></rss>""",
    )

    @Before
    fun start() {
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl!!
                asked += request.path
                val hasCookie = request.getHeader("Cookie")?.contains("Jackett=in") == true
                return when (url.encodedPath) {
                    "/UI/Dashboard" -> if (hasCookie) MockResponse().setBody("<title>Jackett</title>")
                        else MockResponse().setResponseCode(302).setHeader("Location", "/UI/Login?ReturnUrl=%2FUI%2FDashboard")
                    "/UI/Login" -> if (hasPassword) MockResponse().setBody("<title>Jackett</title> <input type=password>")
                        else MockResponse().setResponseCode(302).setHeader("Location", "/UI/Dashboard").setHeader("Set-Cookie", "Jackett=in; path=/; httponly")
                    "/api/v2.0/server/config" -> if (hasCookie) MockResponse().setBody("""{"port":9117,"external":true,"api_key":"key","password":""}""")
                        else MockResponse().setResponseCode(401)
                    "/dl/films/" -> MockResponse().setResponseCode(302).setHeader("Location", "magnet:?xt=urn:btih:${"d".repeat(40)}&tr=http%3A%2F%2Ft.invalid")
                    "/dl/file/" -> MockResponse().setBody("d4:infod6:lengthi1eee")
                    "/dl/page/" -> MockResponse().setBody("<html>Log in first</html>")
                    "/dl/round/" -> MockResponse().setResponseCode(302).setHeader("Location", "/dl/round/")
                    "/other/api/v2.0/indexers/all/results/torznab/api" -> MockResponse().setBody("<!DOCTYPE html><html></html>")
                    else -> api(url.queryParameter("apikey"), url.queryParameter("t"), url.pathSegments[3])
                }
            }
        }
        web.start()
    }

    private fun api(key: String?, type: String?, site: String): MockResponse = when {
        key != "key" -> MockResponse().setBody("""<?xml version="1.0" encoding="UTF-8"?><error code="100" description="Invalid API Key" />""")
        type == "indexers" -> MockResponse().setBody("""<?xml version="1.0" encoding="UTF-8"?><indexers>$sites</indexers>""")
        site == "films" -> answer(
            item(
                "Harbor Night 1968 &amp; Friends &lt;restored&gt;", 2000, "magnet:?xt=urn:btih:${"A".repeat(40)}&amp;dn=x&amp;tr=http%3A%2F%2Ft.invalid",
                """<torznab:attr name="seeders" value="52" /><torznab:attr name="infohash" value="${"a".repeat(40)}" />""",
            ) + item("Harbor Night 720p", 2000, "http://127.0.0.1/dl/films/?jackett_apikey=x&amp;path=y") +
                item("Harbor Night Soundtrack", 3000, "magnet:?xt=urn:btih:${"b".repeat(40)}") +
                item("Harbor Night, filed nowhere", 100001, "magnet:?xt=urn:btih:${"c".repeat(40)}", size = "unknown") +
                item("Harbor Night without a link", 2000, "ftp://nowhere"),
        )
        site == "mixed" -> MockResponse().setResponseCode(500).setBody("""{"result":"error"}""")
        else -> answer("").setBodyDelay(300, TimeUnit.MILLISECONDS)
    }

    @After
    fun stop() = web.shutdown()

    @Test
    fun `every site with films or episodes is asked for the words, and one that fails is only counted`() = runBlocking {
        val steps = jackett.search(server, "harbor night & co").toList()

        assertEquals(LinkSearchStep(emptyList(), 3, 0, 0), steps.first())
        assertEquals(listOf(3, 3, 1), steps.last().run { listOf(sites, answered, failed) })
        val searches = asked.filter { "t=search" in it }
        assertEquals(setOf("films", "mixed", "own"), searches.map { it.substringAfter("indexers/").substringBefore('/') }.toSet())
        assertTrue(searches.all { it.endsWith("&q=harbor%20night%20%26%20co") })
    }

    @Test
    fun `a link has what the list shows, and other things than videos are left out`() = runBlocking {
        val links = jackett.search(server, "harbor night").toList().flatMap { it.links }

        assertEquals(listOf("Harbor Night 1968 & Friends <restored>", "Harbor Night 720p", "Harbor Night, filed nowhere"), links.map { it.title })
        val (film, file, unfiled) = links
        assertEquals(
            FoundLink(film.title, "The films", 4_800_000_000, 52, 1_796_119_200_000, Torrent("a".repeat(40), listOf("http://t.invalid"))), film,
        )
        assertNull(file.torrent)
        assertNull(file.seeds)
        assertEquals("http://127.0.0.1/dl/films/?jackett_apikey=x&path=y", file.fileUrl)
        assertEquals(0L, unfiled.sizeBytes)
    }

    @Test
    fun `the torrent of a link that only names a file is read when it is asked for`() = runBlocking {
        fun link(path: String) = FoundLink("a", "b", fileUrl = web.url(path).toString())

        assertEquals(Torrent("d".repeat(40), listOf("http://t.invalid")), jackett.torrentOf(link("/dl/films/?path=y")))
        assertNotNull(jackett.torrentOf(link("/dl/file/")))
        assertNull(jackett.torrentOf(link("/dl/page/")))
        assertNull(jackett.torrentOf(link("/dl/round/")))
        assertNull(jackett.torrentOf(FoundLink("a", "b")))
        val known = Torrent("e".repeat(40))
        assertEquals(known, jackett.torrentOf(link("/dl/films/").copy(torrent = known)))
    }

    @Test
    fun `it says why there can be no search`() {
        assertEquals(Kind.WRONG_KEY, failureOf(server.copy(apiKey = "old")))
        sites = site("songs", 3000)
        assertEquals(Kind.NO_SITES, failureOf(server))
        assertEquals(Kind.OTHER_ANSWER, failureOf(SearchServer(web.url("/other/"), "key")))
        web.shutdown()
        assertEquals(Kind.NO_ANSWER, failureOf(server))
    }

    private fun failureOf(server: SearchServer): Kind? = try {
        runBlocking { jackett.search(server, "words").toList() }
        null
    } catch (e: SearchServerException) {
        e.kind
    }

    @Test
    fun `a server without a password hands out its key`() = runBlocking {
        assertEquals(server, jackett.meet(web.url("/")))
        hasPassword = true
        assertEquals(server.copy(apiKey = ""), jackett.meet(web.url("/")))
    }

    @Test
    fun `something else at the address is no server`() = runBlocking {
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody("<title>A printer</title>")
        }
        assertNull(jackett.meet(web.url("/")))
        assertEquals(Kind.OTHER_ANSWER, failureOf(server))
    }

    @Test
    fun `an address can be typed short, or copied from the page of the server`() {
        fun of(typed: String) = SearchServer.addressOf(typed)?.toString()

        assertEquals("http://192.168.1.20:9117/", of(" 192.168.1.20 "))
        assertEquals("http://192.168.1.20:8000/", of("192.168.1.20:8000"))
        assertEquals("http://192.168.1.20:9117/", of("http://192.168.1.20:9117/UI/Dashboard#search"))
        assertEquals("http://mac.local:9117/", of("mac.local"))
        assertEquals("https://box.test/jackett", of("https://box.test/jackett/api/v2.0/indexers/all/results/torznab/"))
        assertNull(of(""))
        assertNull(of("not an address"))
    }

    @Test
    fun `a server behind a path is asked there`() = runBlocking {
        runCatching { jackett.search(SearchServer(SearchServer.addressOf("${web.url("/jackett/")}")!!, "key"), "a").toList() }
        assertEquals("/jackett/api/v2.0/indexers/all/results/torznab/api?apikey=key&t=indexers&configured=true", asked.first())
    }

    @Test
    fun `the other addresses of the home network are looked at`() {
        val neighbours = SearchServerFinder.neighboursOf("192.168.1.155")
        assertEquals(253, neighbours.size)
        assertTrue("192.168.1.242" in neighbours && "192.168.1.155" !in neighbours)
        assertEquals(emptyList<String>(), SearchServerFinder.neighboursOf("fe80::1"))
    }

    /** With a Jackett of one's own, whose address is in JACKETT and the words to search for in JACKETT_WORDS. */
    @Test
    fun `a real server gives links`() = runBlocking {
        val address = System.getenv("JACKETT") ?: return@runBlocking
        val real = jackett.meet(SearchServer.addressOf(address)!!)!!
        val links = jackett.search(real, System.getenv("JACKETT_WORDS") ?: "night living dead").toList().flatMap { it.links }
        links.forEach { println("${it.title} | ${it.sizeBytes} | ${it.seeds} | ${jackett.torrentOf(it)?.infoHash}") }
        assertTrue(links.isNotEmpty() && links.all { runBlocking { jackett.torrentOf(it) } != null })
    }
}
