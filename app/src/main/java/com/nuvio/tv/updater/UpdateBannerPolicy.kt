package com.nuvio.tv.updater

internal object UpdateBannerPolicy {
    /** An update that installs itself does so as soon as the device is idle for long enough, so mostly within a day. */
    private const val INSTALLS_ITSELF_WITHIN_MS = 3 * 24 * 60 * 60_000L

    fun shouldShow(
        isRemoteNewer: Boolean,
        force: Boolean,
        bannerEnabled: Boolean,
        dismissedTag: String?,
        updateTag: String,
        willInstallItself: Boolean = false
    ): Boolean {
        if (!isRemoteNewer) return false
        if (force) return true
        return bannerEnabled && dismissedTag != updateTag && !willInstallItself
    }

    /**
     * True as long as an update can be expected to install itself. Nobody has to be asked about it then, and a banner would
     * only be in the way. Once the installed version has been outdated for too long, something keeps it from doing so.
     */
    fun willInstallItself(installsByItself: Boolean, outdatedForMs: Long): Boolean =
        installsByItself && outdatedForMs in 0 until INSTALLS_ITSELF_WITHIN_MS

    /**
     * Whether a newer release is worth downloading in the background. Closing the banner turns an update down where only
     * the banner can install it. Where updates install themselves it says no more than that the banner was in the way.
     */
    fun shouldDownload(installsByItself: Boolean, dismissedTag: String?, updateTag: String): Boolean =
        installsByItself || dismissedTag != updateTag
}
