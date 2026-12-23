package com.nuvio.tv.core.recap

import android.content.Context
import com.nuvio.tv.BuildConfig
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

    private const val KEY_SHOWS_WITH_BLACK = "shows_with_black"
    private const val ENOUGH_BLACK_SCREENS = 3

    private const val KEY_SIGNS_OF = "signs_"
    private const val KEY_CARDS_OF = "cards_"
    private const val NEXT = "|"

    private const val KEY_TRUST_IN = "trust_"
    private const val MOST_TRUST = 3

    private const val KEY_HANGING_CUTS = "hanging_cuts"
    private const val MAX_HANGING_CUTS = 2

    @Volatile
    private var state: MutableStateFlow<Boolean>? = null

    @Volatile
    private var realityShowIds: Set<String>? = null

    @Volatile
    private var showIdsWithBlack: Set<String>? = null

    @Volatile
    private var hangingCuts = -1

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
        realityShowIds = remember(context, KEY_REALITY_SHOWS, realityShows(context), showId)
    }

    /** True when the previews in an episode of [showId] were seen to end in a black screen. */
    fun previewsEndInBlack(context: Context, showId: String): Boolean = showId in showsWithBlack(context)

    /** Remembers that [count] previews of an episode ended in a black screen, when that is no coincidence. */
    fun noteEndsInBlack(context: Context, showId: String, count: Int) {
        if (count < ENOUGH_BLACK_SCREENS) return
        showIdsWithBlack = remember(context, KEY_SHOWS_WITH_BLACK, showsWithBlack(context), showId)
    }

    /** The signs that previews of [showId] were seen to begin with, see [PreviewSigns]. */
    internal fun signsOf(context: Context, showId: String): List<PreviewSign> =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getString(KEY_SIGNS_OF + showId, null)?.split(NEXT)?.mapNotNull { PreviewSign.decode(it) }.orEmpty()

    internal fun rememberSigns(context: Context, showId: String, signs: List<PreviewSign>) {
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putString(KEY_SIGNS_OF + showId, signs.joinToString(NEXT) { it.encode() }).apply()
    }

    /** What was seen right before the first new scene in episodes of [showId], see [TitleCards]. */
    internal fun cardsOf(context: Context, showId: String): List<TitleCards.Seen> =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getString(KEY_CARDS_OF + showId, null)?.split(NEXT)?.mapNotNull { TitleCards.Seen.decode(it) }.orEmpty()

    internal fun rememberCard(context: Context, showId: String, card: TitleCards.Seen) {
        val cards = TitleCards.added(cardsOf(context, showId), card)
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putString(KEY_CARDS_OF + showId, cards.joinToString(NEXT) { it.encode() }).apply()
    }

    /**
     * How well the words tell the previews of [showId], going by what the viewer went back for or past by hand.
     * It starts at zero.
     */
    fun trustIn(context: Context, showId: String): Int =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE).getInt(KEY_TRUST_IN + showId, 0)

    fun changeTrust(context: Context, showId: String, by: Int) {
        val trust = (trustIn(context, showId) + by).coerceIn(-MOST_TRUST, MOST_TRUST)
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putInt(KEY_TRUST_IN + showId, trust).apply()
    }

    private fun remember(context: Context, key: String, known: Set<String>, showId: String): Set<String> {
        if (showId in known || known.size >= MAX_REMEMBERED_SHOWS) return known
        val updated = known + showId
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putStringSet(key, updated).apply()
        return updated
    }

    /**
     * False on a device where playback hung after parts had been left out of the video. There, parts
     * are jumped over instead, until another version of the app may do better.
     */
    fun canLeavePartsOut(context: Context): Boolean = hangingCuts(context) < MAX_HANGING_CUTS

    /** Remembers whether playback went on after a part had been left out. */
    fun noteCut(context: Context, wentOn: Boolean) {
        val before = hangingCuts(context)
        val now = if (wentOn) 0 else before + 1
        if (now == before) return
        hangingCuts = now
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putString(KEY_HANGING_CUTS, "${BuildConfig.VERSION_CODE}:$now").apply()
    }

    private fun hangingCuts(context: Context): Int {
        if (hangingCuts < 0) {
            val saved = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
                .getString(KEY_HANGING_CUTS, null)?.split(':').orEmpty()
            hangingCuts = saved.getOrNull(1)?.toIntOrNull()?.takeIf { saved[0] == "${BuildConfig.VERSION_CODE}" } ?: 0
        }
        return hangingCuts
    }

    private fun realityShows(context: Context): Set<String> =
        realityShowIds ?: saved(context, KEY_REALITY_SHOWS).also { realityShowIds = it }

    private fun showsWithBlack(context: Context): Set<String> =
        showIdsWithBlack ?: saved(context, KEY_SHOWS_WITH_BLACK).also { showIdsWithBlack = it }

    private fun saved(context: Context, key: String): Set<String> =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE).getStringSet(key, null).orEmpty().toSet()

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
