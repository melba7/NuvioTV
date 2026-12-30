package com.nuvio.tv.updater

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.util.Log
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.core.recap.SkipDiary
import com.nuvio.tv.core.util.hasPendingJob
import com.nuvio.tv.core.util.scheduleSafely
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private const val TAG = "UpdateJobs"
private const val JOB_ID_CHECK = 10_020
private const val JOB_ID_INSTALL = 10_021
private const val JOB_ID_CHECK_NOW = 10_022
private const val JOB_ID_INSTALL_QUIETLY = 10_023
private const val CHECK_INTERVAL_MS = 12 * 60 * 60_000L

/**
 * Background update work. The periodic job checks for a new release and downloads it, so the banner can offer an
 * install without waiting for the download. On Android 12+, with automatic installs enabled, the downloaded update is
 * installed without a confirmation screen: by [QuietInstaller] as soon as nobody uses the app any more, or by a second
 * job while the device is idle.
 *
 * Dependencies are obtained via Hilt EntryPoint since JobService is not a supported Hilt injection target.
 */
class UpdateJobService : JobService() {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface UpdateJobEntryPoint {
        fun updateRepository(): UpdateRepository
        fun updatePreferences(): UpdatePreferences
        fun updateDownloadStore(): UpdateDownloadStore
        fun quietInstaller(): QuietInstaller
    }

    private var jobScope: CoroutineScope? = null

    override fun onStartJob(params: JobParameters): Boolean {
        // Nobody is there to see how an update goes, so it is written down.
        SkipDiary.open(applicationContext)
        val entryPoint = EntryPointAccessors.fromApplication(applicationContext, UpdateJobEntryPoint::class.java)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        jobScope = scope
        scope.launch {
            // A failed check or download asks for a retry with backoff instead of waiting for the next run.
            var retry = false
            try {
                when (params.jobId) {
                    JOB_ID_CHECK, JOB_ID_CHECK_NOW -> checkAndDownload(entryPoint)
                    JOB_ID_INSTALL_QUIETLY -> entryPoint.quietInstaller().installIfUnused()
                    // A TV with a screensaver is idle as well, but a video can still be open there. The next idle time will do.
                    JOB_ID_INSTALL -> with(entryPoint.quietInstaller()) { retry = !installIfUnused() && isUpdateWaiting() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: NoEligibleUpdateException) {
                Log.d(TAG, e.message.orEmpty())
            } catch (e: Exception) {
                Log.w(TAG, "Update job ${params.jobId} failed", e)
                SkipDiary.note("update: job ${params.jobId} failed, ${e.javaClass.simpleName}")
                retry = true
            } finally {
                jobFinished(params, retry)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        SkipDiary.note("update: job ${params.jobId} was stopped by the system")
        jobScope?.cancel()
        return true // reschedule on stop
    }

    private suspend fun checkAndDownload(entryPoint: UpdateJobEntryPoint) {
        val preferences = entryPoint.updatePreferences()
        val autoInstallEnabled = preferences.autoInstallEnabled.first()
        if (!preferences.updateBannerEnabled.first() && !autoInstallEnabled) return

        val downloadStore = entryPoint.updateDownloadStore()
        downloadStore.clearIfInstalled()
        val channel = preferences.getOrInitializeUpdateChannel()
        val update = entryPoint.updateRepository().getLatestUpdate(channel).getOrThrow()
        preferences.setLastCheckAtMs(System.currentTimeMillis())
        if (!VersionUtils.isRemoteNewer(update.tag, BuildConfig.VERSION_NAME)) return
        // The time that the banner is held back for counts from here on, also when the app is not opened again for days.
        preferences.outdatedForMs()
        val installsByItself = autoInstallEnabled && canInstallSilently(applicationContext)
        if (!UpdateBannerPolicy.shouldDownload(installsByItself, preferences.ignoredTag.first(), update.tag)) return

        downloadStore.download(update).getOrThrow()
        SkipDiary.note("update: ${update.tag} is downloaded, " + if (installsByItself) "for when nobody uses the app" else "for the banner")
        if (installsByItself) {
            scheduleIdleInstall(applicationContext)
            entryPoint.quietInstaller().installSoon()
        }
    }

    companion object {
        /** Silent self-updates need Android 12+ and the "install unknown apps" permission. */
        fun canInstallSilently(context: Context): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && ApkInstaller.canRequestPackageInstalls(context)

        fun schedulePeriodicCheck(context: Context) {
            val scheduler = context.jobScheduler()
            if (scheduler.hasPendingJob(JOB_ID_CHECK)) return
            val job = JobInfo.Builder(JOB_ID_CHECK, ComponentName(context, UpdateJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(CHECK_INTERVAL_MS)
                .setPersisted(true)
                .build()
            scheduler.scheduleSafely(job)
        }

        /** Downloads a newer release found by the in-app check without waiting for the next periodic run. */
        fun scheduleCheckNow(context: Context) {
            val job = JobInfo.Builder(JOB_ID_CHECK_NOW, ComponentName(context, UpdateJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .build()
            context.jobScheduler().scheduleSafely(job)
        }

        fun cancelPeriodicCheck(context: Context) {
            context.jobScheduler().cancel(JOB_ID_CHECK)
        }

        fun scheduleIdleInstall(context: Context) {
            if (!canInstallSilently(context)) return
            val job = JobInfo.Builder(JOB_ID_INSTALL, ComponentName(context, UpdateJobService::class.java))
                .setRequiresDeviceIdle(true)
                .setPersisted(true)
                .build()
            context.jobScheduler().scheduleSafely(job)
        }

        fun cancelIdleInstall(context: Context) {
            context.jobScheduler().cancel(JOB_ID_INSTALL)
        }

        /** Has the update installed [afterMs] from now if the app is not in use then, see [QuietInstaller]. */
        fun scheduleQuietInstall(context: Context, afterMs: Long) {
            val job = JobInfo.Builder(JOB_ID_INSTALL_QUIETLY, ComponentName(context, UpdateJobService::class.java))
                .setMinimumLatency(afterMs)
                .build()
            context.jobScheduler().scheduleSafely(job)
        }

        fun cancelQuietInstall(context: Context) {
            context.jobScheduler().cancel(JOB_ID_INSTALL_QUIETLY)
        }

        private fun Context.jobScheduler(): JobScheduler =
            getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
    }
}
