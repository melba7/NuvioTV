package com.nuvio.tv.core.recap

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The on/off switch for skipping recaps and previews. Kept on the device, apart from the settings
 * that sync with the account, so it cannot disturb them.
 */
object RecapSkipPreferences {
    private const val FILE = "recap_skip"
    private const val KEY_ENABLED = "enabled"

    @Volatile
    private var state: MutableStateFlow<Boolean>? = null

    fun enabled(context: Context): StateFlow<Boolean> = flow(context)

    fun isEnabled(context: Context): Boolean = flow(context).value

    fun setEnabled(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
        flow(context).value = enabled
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
