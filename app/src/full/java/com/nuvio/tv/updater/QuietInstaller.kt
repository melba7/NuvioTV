package com.nuvio.tv.updater

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.nuvio.tv.core.recap.SkipDiary
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val TAG = "UpdateInstall"

/**
 * Installs a downloaded update soon after the viewer has stopped using the app: once the TV has been switched off, or
 * the app has been left.
 *
 * The idle job of [UpdateJobService] is not enough for that. Some TVs close apps that are off the screen for lack of
 * memory, and never start one by themselves, not even for its jobs. So an update has to go in while the app still runs.
 */
@Singleton
class QuietInstaller internal constructor(
    private val context: Context,
    private val preferences: UpdatePreferences,
    private val downloadStore: UpdateDownloadStore,
    dispatcher: CoroutineDispatcher,
    private val nowMs: () -> Long,
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        preferences: UpdatePreferences,
        downloadStore: UpdateDownloadStore,
    ) : this(context, preferences, downloadStore, Dispatchers.IO, SystemClock::elapsedRealtime)

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val installing = Mutex()

    @Volatile
    private var isAppShown = false

    @Volatile
    private var isInVideo = false
    private var waiting: Job? = null
    private var attempts = 0
    private var handedOverAtMs: Long? = null

    fun onAppShown() {
        isAppShown = true
        waitWith(null)
        UpdateJobService.cancelQuietInstall(context)
    }

    /**
     * [isInVideo] tells that a video is still open, in the app or in another player. The viewer comes back to it, from a
     * screensaver for example, so the update waits for the TV to be switched off then.
     */
    fun onAppHidden(isInVideo: Boolean) {
        isAppShown = false
        this.isInVideo = isInVideo
        installSoon()
    }

    /** Installs the update that waits, if there is one, once the app has not been used for a few minutes. */
    fun installSoon() {
        waitWith {
            // The app can be told that it is off the screen before the TV is off.
            delay(TV_GOES_OFF_WITHIN_MS)
            if (isInUse() || installing.isLocked || !isUpdateWaiting()) return@waitWith
            val waitMs = if (isTvOn()) AFTER_APP_IS_LEFT_MS else AFTER_TV_IS_OFF_MS
            // The system keeps a TV awake for a job. In case it runs none while the TV is off, this goes on without.
            UpdateJobService.scheduleQuietInstall(context, waitMs)
            delay(waitMs + JOB_IS_LATE_AFTER_MS)
            installIfUnused()
        }
    }

    /**
     * The viewer has closed the app, so an update that waits goes in right away. Without one, [orElse] is called on the
     * main thread, which may end the process.
     */
    fun onExit(orElse: () -> Unit) {
        isAppShown = false
        isInVideo = false
        waitWith(null)
        scope.launch {
            val isInstalling = isUpdateWaiting() && run {
                // An app without anything on the screen can be stopped at any time, but not while it has a job to do.
                UpdateJobService.scheduleQuietInstall(context, 0L)
                installIfUnused()
            }
            if (!isInstalling && !isAppShown) launch(Dispatchers.Main) { orElse() }
        }
    }

    suspend fun isUpdateWaiting(): Boolean = updateToInstall() != null

    /** Has the system install the update that waits, unless the app is in use. Returns whether it is being installed. */
    suspend fun installIfUnused(): Boolean = installing.withLock {
        val (tag, apkFile) = updateToInstall() ?: return false
        // The system takes a moment for it, and closes the app at the end.
        if (handedOverAtMs?.let { nowMs() - it < TAKES_LESS_THAN_MS } == true) return true
        if (isInUse() || attempts >= MOST_ATTEMPTS) return false
        SkipDiary.open(context)
        SkipDiary.note("update: installing $tag, the TV is ${if (isTvOn()) "on, the app is not in use" else "off"}")
        preferences.setAutoInstalledTag(tag)
        attempts++
        val isHandedOver = try {
            ApkInstaller.install(context, apkFile, background = true) { !isInUse() }
        } catch (error: Exception) {
            Log.w(TAG, "Quiet install failed", error)
            SkipDiary.note("update: installing it failed, ${error.javaClass.simpleName}")
            return false
        }
        if (isHandedOver) {
            handedOverAtMs = nowMs()
        } else {
            attempts--
            SkipDiary.note("update: put off, the app is in use again")
        }
        return isHandedOver
    }

    /** Null when there is none, or when it cannot be installed without asking. */
    private suspend fun updateToInstall(): Pair<String, File>? = try {
        if (!UpdateJobService.canInstallSilently(context) || !preferences.autoInstallEnabled.first()) null
        else downloadStore.pendingInstall()
    } catch (error: IOException) {
        Log.w(TAG, "Could not look for a downloaded update", error)
        null
    }

    /** Gives up the wait for the last time that the app was left, and begins another one if there is a [next]. */
    @Synchronized
    private fun waitWith(next: (suspend () -> Unit)?) {
        waiting?.cancel()
        waiting = next?.let { scope.launch { it() } }
    }

    /** Nobody uses it while the TV is off, whether or not the app has been told. */
    private fun isInUse(): Boolean = (isAppShown || isInVideo) && isTvOn()

    private fun isTvOn(): Boolean =
        (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive != false

    internal companion object {
        const val TV_GOES_OFF_WITHIN_MS = 5_000L

        /** For someone who has pressed the wrong button, and is back in a moment. */
        const val AFTER_TV_IS_OFF_MS = 2 * 60_000L

        /** While the TV is on, they can come back after a look at something else. */
        const val AFTER_APP_IS_LEFT_MS = 5 * 60_000L
        const val JOB_IS_LATE_AFTER_MS = 45_000L
        const val TAKES_LESS_THAN_MS = 10 * 60_000L

        /** Each one copies the whole file, so one that keeps failing waits until the app is started again. */
        const val MOST_ATTEMPTS = 3
    }
}
