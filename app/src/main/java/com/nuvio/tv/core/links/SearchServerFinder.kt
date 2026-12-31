package com.nuvio.tv.core.links

import android.content.Context
import com.nuvio.tv.core.server.DeviceIpAddress
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/** Looks for a Jackett on the home network, so that nobody has to type its address and its key with a remote. */
@Singleton
class SearchServerFinder @Inject constructor(@ApplicationContext private val context: Context, private val jackett: Jackett) {
    /** The first one that hands out its key, else one that keeps it behind a password (its key is empty), else null. */
    suspend fun find(): SearchServer? {
        val own = withContext(Dispatchers.IO) { DeviceIpAddress.get(context) } ?: return null
        val servers = among(neighboursOf(own), SearchServer.PORT)
        return servers.firstOrNull { it.apiKey.isNotEmpty() } ?: servers.firstOrNull()
    }

    internal suspend fun among(hosts: List<String>, port: Int): List<SearchServer> = coroutineScope {
        // A computer that is awake answers within a few milliseconds, also over Wi-Fi.
        val doors = Dispatchers.IO.limitedParallelism(64)
        hosts.map { host -> async(doors) { host.takeIf { isOpen(it, port) } } }.awaitAll().filterNotNull()
            .map { host -> async { SearchServer.addressOf("http://$host:$port")?.let { jackett.meet(it) } } }.awaitAll().filterNotNull()
    }

    private fun isOpen(host: String, port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(host, port), 700) }
        true
    } catch (_: IOException) {
        false
    }

    companion object {
        /** The other addresses of a home network, which differ in the last number only. */
        internal fun neighboursOf(own: String): List<String> {
            val numbers = own.split('.')
            if (numbers.size != 4) return emptyList()
            val net = numbers.take(3).joinToString(".")
            return (1..254).map { "$net.$it" } - own
        }
    }
}
