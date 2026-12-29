package com.nuvio.tv.updater

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateBannerPolicyTest {

    @Test
    fun `automatic check shows a new update when the banner is enabled`() {
        assertTrue(
            UpdateBannerPolicy.shouldShow(
                isRemoteNewer = true,
                force = false,
                bannerEnabled = true,
                dismissedTag = null,
                updateTag = "v1.2.0"
            )
        )
    }

    @Test
    fun `dismissed update stays hidden during automatic checks`() {
        assertFalse(
            UpdateBannerPolicy.shouldShow(
                isRemoteNewer = true,
                force = false,
                bannerEnabled = true,
                dismissedTag = "v1.2.0",
                updateTag = "v1.2.0"
            )
        )
    }

    @Test
    fun `a newer tag is shown after the previous update was dismissed`() {
        assertTrue(
            UpdateBannerPolicy.shouldShow(
                isRemoteNewer = true,
                force = false,
                bannerEnabled = true,
                dismissedTag = "v1.2.0",
                updateTag = "v1.3.0"
            )
        )
    }

    @Test
    fun `manual check shows the update despite dismissal and disabled banner`() {
        assertTrue(
            UpdateBannerPolicy.shouldShow(
                isRemoteNewer = true,
                force = true,
                bannerEnabled = false,
                dismissedTag = "v1.2.0",
                updateTag = "v1.2.0"
            )
        )
    }

    @Test
    fun `current version never shows as an update`() {
        assertFalse(
            UpdateBannerPolicy.shouldShow(
                isRemoteNewer = false,
                force = true,
                bannerEnabled = true,
                dismissedTag = null,
                updateTag = "v1.2.0"
            )
        )
    }

    @Test
    fun `nobody is asked about an update that is going to install itself`() {
        fun shouldShow(force: Boolean) = UpdateBannerPolicy.shouldShow(
            isRemoteNewer = true,
            force = force,
            bannerEnabled = true,
            dismissedTag = null,
            updateTag = "v1.2.0",
            willInstallItself = true
        )
        assertFalse(shouldShow(force = false))
        // Whoever looks for updates in the settings can install it right away.
        assertTrue(shouldShow(force = true))
    }

    @Test
    fun `an update that should have installed itself days ago is offered`() {
        val dayMs = 24 * 60 * 60_000L
        assertTrue(UpdateBannerPolicy.willInstallItself(installsByItself = true, outdatedForMs = 0L))
        assertTrue(UpdateBannerPolicy.willInstallItself(installsByItself = true, outdatedForMs = 2 * dayMs))
        assertFalse(UpdateBannerPolicy.willInstallItself(installsByItself = true, outdatedForMs = 3 * dayMs))
        assertFalse(UpdateBannerPolicy.willInstallItself(installsByItself = false, outdatedForMs = 0L))
    }

    @Test
    fun `an update that installs itself is downloaded although its banner was closed`() {
        assertTrue(UpdateBannerPolicy.shouldDownload(installsByItself = true, dismissedTag = "v1.2.0", updateTag = "v1.2.0"))
    }

    @Test
    fun `an update that only the banner installs is left alone once that was closed`() {
        assertFalse(UpdateBannerPolicy.shouldDownload(installsByItself = false, dismissedTag = "v1.2.0", updateTag = "v1.2.0"))
        assertTrue(UpdateBannerPolicy.shouldDownload(installsByItself = false, dismissedTag = "v1.2.0", updateTag = "v1.3.0"))
        assertTrue(UpdateBannerPolicy.shouldDownload(installsByItself = false, dismissedTag = null, updateTag = "v1.2.0"))
    }
}
