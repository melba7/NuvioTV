package com.nuvio.tv.updater

import com.nuvio.tv.data.remote.dto.GitHubAssetDto
import com.nuvio.tv.data.remote.dto.GitHubReleaseDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The releases that fork-release.yml publishes must stay in a shape the updater accepts, or the
 * app silently stops updating itself. These tests pin that shape.
 */
class ForkReleaseFormatTest {

    @Test
    fun `a workflow release is offered on the stable channel`() {
        val selected = ReleaseSelector.eligibleReleases(listOf(release(run = 12)), UpdateChannel.STABLE)

        assertEquals(listOf("v100.0.12"), selected.map { it.tagName })
    }

    @Test
    fun `a build made by the workflow uses the stable channel`() {
        assertEquals(UpdateChannel.STABLE, UpdateChannel.defaultForVersion("100.0.12"))
    }

    @Test
    fun `a later run is newer and an earlier or equal run is not`() {
        assertTrue(VersionUtils.isRemoteNewer("v100.0.13", "100.0.12"))
        // Run numbers are compared as numbers, not as text.
        assertTrue(VersionUtils.isRemoteNewer("v100.0.10", "100.0.9"))
        assertTrue(VersionUtils.isRemoteNewer("v100.0.100", "100.0.99"))
        assertFalse(VersionUtils.isRemoteNewer("v100.0.12", "100.0.12"))
        assertFalse(VersionUtils.isRemoteNewer("v100.0.11", "100.0.12"))
    }

    @Test
    fun `a workflow release replaces a build that still carries an upstream version`() {
        assertTrue(VersionUtils.isRemoteNewer("v100.0.1", "1.2.0-beta.8"))
        assertTrue(VersionUtils.isRemoteNewer("v100.0.1", "99.9.9"))
    }

    @Test
    fun `the universal apk is the fallback when no apk names a known cpu type`() {
        // Unit tests run without a device, so no CPU type is known and the fallback applies.
        val chosen = AbiSelector.chooseBestApkAsset(release(run = 12).assets)

        assertEquals("nuvio-skip-universal.apk", chosen?.name)
    }

    @Test
    fun `each cpu type is named by exactly one apk`() {
        val names = release(run = 12).assets.map { it.name }

        assertEquals(1, names.count { it.contains("arm64-v8a") })
        assertEquals(1, names.count { it.contains("armeabi-v7a") })
        assertEquals(1, names.count { it.contains("universal") })
    }

    private fun release(run: Int): GitHubReleaseDto {
        val version = "100.0.$run"
        return GitHubReleaseDto(
            tagName = "v$version",
            name = "Nuvio Skip $version",
            draft = false,
            prerelease = false,
            assets = listOf(
                asset("nuvio-skip-$version-arm64-v8a.apk"),
                asset("nuvio-skip-$version-armeabi-v7a.apk"),
                asset("nuvio-skip-universal.apk"),
            ),
        )
    }

    private fun asset(name: String) = GitHubAssetDto(
        name = name,
        browserDownloadUrl = "https://example.invalid/$name",
        size = 1L,
    )
}
