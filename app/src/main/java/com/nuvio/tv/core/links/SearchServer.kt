package com.nuvio.tv.core.links

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** A Jackett of the viewer's own: its [address] up to where its own paths begin, and the key that it asks for. */
data class SearchServer(val address: HttpUrl, val apiKey: String) {
    /** The key stays out of logs. */
    override fun toString(): String = "SearchServer(${address.host})"

    companion object {
        const val PORT = 9117
        private val OWN_PATHS = setOf("UI", "api", "dl")

        /** From what somebody types: "192.168.1.20" is enough, and a link copied from Jackett's page does as well. */
        fun addressOf(typed: String): HttpUrl? {
            val text = typed.trim().ifEmpty { return null }
            val hasScheme = text.contains("://")
            val url = (if (hasScheme) text else "http://$text").toHttpUrlOrNull() ?: return null
            val hasPort = Regex(":\\d+$").containsMatchIn(text.substringAfter("://").substringBefore('/').substringAfter(']'))
            val base = url.pathSegments.takeWhile { it !in OWN_PATHS }.filter { it.isNotEmpty() }
            return HttpUrl.Builder().scheme(url.scheme).host(url.host).port(if (hasPort || hasScheme) url.port else PORT)
                .apply { base.forEach(::addPathSegment) }.build()
        }
    }
}

class SearchServerException(val kind: Kind) : Exception(kind.name) {
    enum class Kind {
        /** Nothing answers at the address: the computer sleeps, is off, or has got another address. */
        NO_ANSWER,
        WRONG_KEY,
        OTHER_ANSWER,
        /** None of its sites has films or episodes. */
        NO_SITES,
    }
}

/** Keeps the search server on this device only: its address means nothing in another home. */
@Singleton
class SearchServerStore @Inject constructor(@ApplicationContext context: Context) {
    private val preferences = context.getSharedPreferences("link_search_server", Context.MODE_PRIVATE)

    fun load(): SearchServer? {
        val address = preferences.getString("address", null)?.toHttpUrlOrNull() ?: return null
        return SearchServer(address, preferences.getString("key", null).orEmpty())
    }

    fun save(server: SearchServer) {
        preferences.edit().putString("address", server.address.toString()).putString("key", server.apiKey).apply()
    }
}
