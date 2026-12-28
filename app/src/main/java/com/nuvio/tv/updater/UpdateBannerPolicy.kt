package com.nuvio.tv.updater

internal object UpdateBannerPolicy {
    fun shouldShow(
        isRemoteNewer: Boolean,
        force: Boolean,
        bannerEnabled: Boolean,
        dismissedTag: String?,
        updateTag: String
    ): Boolean {
        if (!isRemoteNewer) return false
        if (force) return true
        return bannerEnabled && dismissedTag != updateTag
    }

    /**
     * Whether a newer release is worth downloading in the background. Closing the banner turns an update down where only
     * the banner can install it. Where updates install themselves it says no more than that the banner was in the way.
     */
    fun shouldDownload(installsByItself: Boolean, dismissedTag: String?, updateTag: String): Boolean =
        installsByItself || dismissedTag != updateTag
}
