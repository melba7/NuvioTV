package com.nuvio.tv.core.recap

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The on/off switch for skipping recaps and previews, and the shows known to be reality shows.
 * Kept on the device, apart from the settings that sync with the account, so it cannot disturb
 * them.
 */
object RecapSkipPreferences {
    private const val FILE = "recap_skip"
    private const val KEY_ENABLED = "enabled"

    private const val KEY_REALITY_SHOWS = "reality_shows"
    private const val MAX_REMEMBERED_SHOWS = 500

    @Volatile
    private var state: MutableStateFlow<Boolean>? = null

    @Volatile
    private var realityShowIds: Set<String>? = null

    fun enabled(context: Context): StateFlow<Boolean> = flow(context)

    fun isEnabled(context: Context): Boolean = flow(context).value

    fun setEnabled(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
        flow(context).value = enabled
    }

    /** True when [showId] was marked as a reality show by its catalog on an earlier visit. */
    fun isKnownRealityShow(context: Context, showId: String): Boolean = showId in realityShows(context)

    /** Remembers that the catalog lists [showId] as a reality show, for when it gives no answer. */
    fun rememberRealityShow(context: Context, showId: String) {
        val known = realityShows(context)
        if (showId in known || known.size >= MAX_REMEMBERED_SHOWS) return
        val updated = known + showId
        realityShowIds = updated
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putStringSet(KEY_REALITY_SHOWS, updated).apply()
    }

    private fun realityShows(context: Context): Set<String> {
        realityShowIds?.let { return it }
        return synchronized(this) {
            realityShowIds ?: context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
                .getStringSet(KEY_REALITY_SHOWS, null).orEmpty().toSet()
                .also { realityShowIds = it }
        }
    }

    private fun flow(context: Context): MutableStateFlow<Boolean> {
        state?.let { return it }
        return synchronized(this) {
            state ?: MutableStateFlow(
                context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
                    .getBoolean(KEY_ENABLED, true)
            ).also { state = it }
        }
    }
}
