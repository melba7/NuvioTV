package com.nuvio.tv.core.links

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dispatcher
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** What the sites have said up to now. The [links] are those that came last. */
data class LinkSearchStep(val links: List<FoundLink>, val sites: Int, val answered: Int, val failed: Int)

/** Asks a Jackett, the viewer's own search server. Nothing here says which sites there are: that is up to the server. */
@Singleton
class Jackett @Inject constructor() {
    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS).readTimeout(SITE_SECONDS, TimeUnit.SECONDS).callTimeout(SITE_SECONDS, TimeUnit.SECONDS)
        .dispatcher(Dispatcher().apply { maxRequests = 64; maxRequestsPerHost = 64 })
        .build()

    /**
     * Every site is asked by itself, so that the links of the quick ones are there while the slow ones are still at it. A site that fails
     * is only counted.
     */
    fun search(server: SearchServer, words: String): Flow<LinkSearchStep> = channelFlow {
        val sites = sites(server)
        if (sites.isEmpty()) throw SearchServerException(SearchServerException.Kind.NO_SITES)
        send(LinkSearchStep(emptyList(), sites.size, 0, 0))
        val places = Semaphore(SITES_AT_ONCE)
        val results = Channel<List<FoundLink>?>(sites.size)
        sites.forEach { site ->
            launch {
                results.send(places.withPermit {
                    try {
                        JackettAnswers.links(get(server.api(site.id).addQueryParameter("t", "search").addQueryParameter("q", words).build()), site)
                    } catch (_: IOException) {
                        null
                    } catch (_: SearchServerException) {
                        null
                    }
                })
            }
        }
        var failed = 0
        repeat(sites.size) { done ->
            val links = results.receive()
            if (links == null) failed++
            send(LinkSearchStep(links.orEmpty(), sites.size, done + 1, failed))
        }
    }.flowOn(Dispatchers.IO)

    private suspend fun sites(server: SearchServer): List<SearchSite> {
        val url = server.api("all").addQueryParameter("t", "indexers").addQueryParameter("configured", "true").build()
        val answer = try {
            get(url)
        } catch (_: IOException) {
            throw SearchServerException(SearchServerException.Kind.NO_ANSWER)
        }
        return JackettAnswers.sites(answer)
    }

    /**
     * The torrent behind a link of which the site only named the file. The server's address for it leads to the file itself or on to a magnet.
     * Null when it leads to neither.
     */
    suspend fun torrentOf(link: FoundLink): Torrent? {
        link.torrent?.let { return it }
        var url = link.fileUrl?.toHttpUrlOrNull() ?: return null
        val stepwise = client.newBuilder().followRedirects(false).build()
        repeat(6) {
            val next = try {
                stepwise.newCall(Request.Builder().url(url).build()).answer { response ->
                    val place = response.header("Location")
                    if (response.isRedirect && place != null) place else return@answer Torrent.ofFile(response.bytes(MOST_TORRENT_BYTES))
                }
            } catch (_: IOException) {
                return null
            }
            when (next) {
                is Torrent -> return next
                is String -> {
                    Torrent.ofMagnet(next)?.let { return it }
                    url = url.resolve(next) ?: return null
                }
                else -> return null
            }
        }
        return null
    }

    /** What is at this address: a server with its key, one that keeps its key behind a password (with an empty key), or null when it is no Jackett. */
    suspend fun meet(address: HttpUrl): SearchServer? {
        val cookies = ConcurrentHashMap<String, Cookie>()
        val visitor = client.newBuilder().callTimeout(8, TimeUnit.SECONDS).cookieJar(object : CookieJar {
            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = cookies.forEach { cookie -> if (cookie.matches(url)) keep(cookie) }
            override fun loadForRequest(url: HttpUrl): List<Cookie> = cookies.values.filter { it.matches(url) }
            private fun keep(cookie: Cookie) { cookies[cookie.name] = cookie }
        }).build()
        return try {
            // Its page hands out the cookie that its settings ask for, as long as no password is set.
            val page = visitor.newCall(Request.Builder().url(address.with("UI/Dashboard")).build()).answer { String(it.bytes(MOST_BYTES), Charsets.UTF_8) }
            if (!page.contains("Jackett", ignoreCase = true)) return null
            val settings = visitor.newCall(Request.Builder().url(address.with("api/v2.0/server/config")).build())
                .answer { if (it.isSuccessful) String(it.bytes(MOST_BYTES), Charsets.UTF_8) else "" }
            SearchServer(address, keyIn(settings))
        } catch (_: IOException) {
            null
        }
    }

    private fun keyIn(settings: String): String = try {
        ((Json.parseToJsonElement(settings) as? JsonObject)?.get("api_key") as? JsonPrimitive)?.contentOrNull.orEmpty()
    } catch (_: SerializationException) {
        ""
    }

    private suspend fun get(url: HttpUrl): String = client.newCall(Request.Builder().url(url).build()).answer { response ->
        // It tells of a wrong key with 200 or 401, always in an answer that says so.
        if (!response.isSuccessful && response.code != 401) throw SearchServerException(SearchServerException.Kind.OTHER_ANSWER)
        String(response.bytes(MOST_BYTES), Charsets.UTF_8)
    }

    private fun SearchServer.api(site: String): HttpUrl.Builder =
        address.with("api/v2.0/indexers").newBuilder().addPathSegment(site).addPathSegments("results/torznab/api").addQueryParameter("apikey", apiKey)

    private fun HttpUrl.with(path: String): HttpUrl = newBuilder().apply {
        if (pathSegments.last().isEmpty()) removePathSegment(pathSegments.lastIndex)
        addPathSegments(path)
    }.build()

    private fun Response.bytes(most: Long): ByteArray {
        val source = body.source()
        if (source.request(most + 1)) throw IOException("too large an answer")
        return source.readByteArray()
    }

    private suspend fun <T> Call.answer(read: (Response) -> T): T = suspendCancellableCoroutine { waiting ->
        waiting.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = waiting.resumeWithException(e)
            override fun onResponse(call: Call, response: Response) {
                val result = try {
                    Result.success(response.use(read))
                } catch (e: Exception) {
                    Result.failure(e)
                }
                result.fold(waiting::resume, waiting::resumeWithException)
            }
        })
    }

    private companion object {
        /** Jackett itself gives up on a site after a while; some answer only after half a minute. */
        const val SITE_SECONDS = 45L
        const val SITES_AT_ONCE = 16
        const val MOST_BYTES = 12L * 1024 * 1024
        const val MOST_TORRENT_BYTES = 8L * 1024 * 1024
    }
}
