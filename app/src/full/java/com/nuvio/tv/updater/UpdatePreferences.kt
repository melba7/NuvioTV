package com.nuvio.tv.updater

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStore
import com.nuvio.tv.BuildConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.updateDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "update_settings",
    corruptionHandler = ReplaceFileCorruptionHandler { ex ->
        android.util.Log.e("UpdatePreferences", "DataStore corrupted: ${ex.message} — resetting to empty")
        emptyPreferences()
    }
)

@Singleton
class UpdatePreferences @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val dataStore = context.updateDataStore

    private val ignoredTagKey = stringPreferencesKey("ignored_release_tag")
    private val lastCheckAtKey = longPreferencesKey("last_check_at_ms")
    private val updateBannerEnabledKey = booleanPreferencesKey("update_banner_enabled")
    private val updateChannelKey = stringPreferencesKey("update_channel")
    private val autoInstallEnabledKey = booleanPreferencesKey("auto_install_enabled")
    private val downloadedTagKey = stringPreferencesKey("downloaded_release_tag")
    private val downloadedApkPathKey = stringPreferencesKey("downloaded_apk_path")
    private val autoInstalledTagKey = stringPreferencesKey("auto_installed_release_tag")
    private val autoInstallNoticeEnabledKey = booleanPreferencesKey("auto_install_notice_enabled")
    private val optimizeDuringInstallKey = booleanPreferencesKey("optimize_during_install")
    private val optimizedInstallNoticeShownKey = booleanPreferencesKey("optimized_install_notice_shown")
    private val outdatedVersionKey = stringPreferencesKey("outdated_version")
    private val outdatedSinceKey = longPreferencesKey("outdated_since_ms")

    val ignoredTag: Flow<String?> = dataStore.data.map { prefs ->
        prefs[ignoredTagKey]
    }

    val lastCheckAtMs: Flow<Long> = dataStore.data.map { prefs ->
        prefs[lastCheckAtKey] ?: 0L
    }

    val updateBannerEnabled: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[updateBannerEnabledKey] ?: true
    }

    val updateChannel: Flow<UpdateChannel> = dataStore.data.map { prefs ->
        UpdateChannel.fromStoredValue(prefs[updateChannelKey])
            ?: UpdateChannel.defaultForVersion(BuildConfig.VERSION_NAME)
    }

    // On unless turned off: this fork is installed once by hand and then keeps itself up to date.
    val autoInstallEnabled: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[autoInstallEnabledKey] ?: true
    }

    /** Release tag and APK path of the update already downloaded, if any, so it survives the app being closed. */
    val downloadedUpdate: Flow<Pair<String, String>?> = dataStore.data.map { prefs ->
        val tag = prefs[downloadedTagKey]
        val path = prefs[downloadedApkPathKey]
        if (tag != null && path != null) tag to path else null
    }

    /** Release the idle job last installed without asking, so the next launch can say the app was updated. */
    val autoInstalledTag: Flow<String?> = dataStore.data.map { prefs ->
        prefs[autoInstalledTagKey]
    }

    // Off unless turned on: a fork that is updated every week would open with that banner every week.
    val autoInstallNoticeEnabled: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[autoInstallNoticeEnabledKey] ?: false
    }

    /**
     * Whether updates the user installs carry dex metadata, or go through the system installer screen instead. Off by
     * default: an optimized install closes the app with nothing on screen for up to a minute, which reads as a crash.
     */
    val optimizeDuringInstall: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[optimizeDuringInstallKey] ?: false
    }

    /** Whether the user confirmed the notice before an optimized install since the setting was last turned on. */
    val optimizedInstallNoticeShown: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[optimizedInstallNoticeShownKey] ?: false
    }

    suspend fun setOptimizeDuringInstall(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[optimizeDuringInstallKey] = enabled
            // Turning it on again brings the notice back for the next optimized install.
            if (enabled) prefs.remove(optimizedInstallNoticeShownKey)
        }
    }

    suspend fun setOptimizedInstallNoticeShown() {
        dataStore.edit { prefs ->
            prefs[optimizedInstallNoticeShownKey] = true
        }
    }

    suspend fun getOrInitializeUpdateChannel(): UpdateChannel {
        val defaultChannel = UpdateChannel.defaultForVersion(BuildConfig.VERSION_NAME)
        var resolvedChannel = defaultChannel
        dataStore.edit { prefs ->
            resolvedChannel = UpdateChannel.fromStoredValue(prefs[updateChannelKey])
                ?: defaultChannel
            prefs[updateChannelKey] = resolvedChannel.storedValue
        }
        return resolvedChannel
    }

    suspend fun setIgnoredTag(tag: String?) {
        dataStore.edit { prefs ->
            if (tag == null) prefs.remove(ignoredTagKey) else prefs[ignoredTagKey] = tag
        }
    }

    suspend fun setLastCheckAtMs(value: Long) {
        dataStore.edit { prefs ->
            prefs[lastCheckAtKey] = value
        }
    }

    /** How long it is known that there is a newer release than the installed version. The first call says so. */
    suspend fun outdatedForMs(nowMs: Long = System.currentTimeMillis()): Long {
        var sinceMs = nowMs
        dataStore.edit { prefs ->
            val knownSinceMs = prefs[outdatedSinceKey]?.takeIf { prefs[outdatedVersionKey] == BuildConfig.VERSION_NAME }
            if (knownSinceMs != null) {
                sinceMs = knownSinceMs
            } else {
                prefs[outdatedVersionKey] = BuildConfig.VERSION_NAME
                prefs[outdatedSinceKey] = nowMs
            }
        }
        return nowMs - sinceMs
    }

    suspend fun setUpdateBannerEnabled(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[updateBannerEnabledKey] = enabled
        }
    }

    suspend fun setAutoInstallEnabled(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[autoInstallEnabledKey] = enabled
        }
    }

    suspend fun setDownloadedUpdate(tag: String?, apkPath: String?) {
        dataStore.edit { prefs ->
            if (tag == null || apkPath == null) {
                prefs.remove(downloadedTagKey)
                prefs.remove(downloadedApkPathKey)
            } else {
                prefs[downloadedTagKey] = tag
                prefs[downloadedApkPathKey] = apkPath
            }
        }
    }

    suspend fun setAutoInstallNoticeEnabled(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[autoInstallNoticeEnabledKey] = enabled
        }
    }

    suspend fun setAutoInstalledTag(tag: String?) {
        dataStore.edit { prefs ->
            if (tag == null) prefs.remove(autoInstalledTagKey) else prefs[autoInstalledTagKey] = tag
        }
    }

    suspend fun setUpdateChannel(channel: UpdateChannel) {
        dataStore.edit { prefs ->
            prefs[updateChannelKey] = channel.storedValue
            prefs.remove(ignoredTagKey)
        }
    }
}
