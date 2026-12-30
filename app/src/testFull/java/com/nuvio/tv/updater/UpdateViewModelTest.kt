package com.nuvio.tv.updater

import com.nuvio.tv.BuildConfig
import com.nuvio.tv.MainDispatcherRule
import com.nuvio.tv.data.remote.api.GitHubReleaseApi
import com.nuvio.tv.data.remote.dto.GitHubAssetDto
import com.nuvio.tv.data.remote.dto.GitHubReleaseDto
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import retrofit2.Response

/** When the banner about an update comes up, on a device that installs updates by itself and on others. */
@OptIn(ExperimentalCoroutinesApi::class)
class UpdateViewModelTest {

    @get:Rule
    val mainDispatcher = MainDispatcherRule()

    private val preferences = mockk<UpdatePreferences>(relaxed = true)
    private val store = mockk<UpdateDownloadStore>(relaxed = true)
    private val api = mockk<GitHubReleaseApi>()

    @Before
    fun setUp() {
        every { preferences.updateBannerEnabled } returns flowOf(true)
        every { preferences.autoInstallEnabled } returns flowOf(true)
        every { preferences.autoInstallNoticeEnabled } returns flowOf(true)
        every { preferences.optimizeDuringInstall } returns flowOf(false)
        every { preferences.ignoredTag } returns flowOf(null)
        every { preferences.autoInstalledTag } returns flowOf(null)
        coEvery { preferences.getOrInitializeUpdateChannel() } returns UpdateChannel.STABLE
        coEvery { preferences.outdatedForMs(any()) } returns 0L
        coEvery { store.pendingInstall() } returns null
        coEvery { store.downloadedFileFor(any()) } returns null
        coEvery { api.getLatestRelease(any(), any()) } returns Response.success(release(NEWER))

        mockkObject(UpdateJobService)
        every { UpdateJobService.canInstallSilently(any()) } returns true
        every { UpdateJobService.schedulePeriodicCheck(any()) } just Runs
        every { UpdateJobService.scheduleCheckNow(any()) } just Runs
        every { UpdateJobService.scheduleIdleInstall(any()) } just Runs
        every { UpdateJobService.cancelIdleInstall(any()) } just Runs
    }

    @After
    fun tearDown() = unmockkAll()

    @Test
    fun `an update that installs itself is downloaded without a banner`() = runTest(mainDispatcher.dispatcher) {
        val state = opened().uiState.value

        assertFalse(state.showBanner)
        verify { UpdateJobService.scheduleCheckNow(any()) }
    }

    @Test
    fun `looking for updates by hand offers it at once`() = runTest(mainDispatcher.dispatcher) {
        val viewModel = opened()
        viewModel.checkForUpdates(force = true, showNoUpdateFeedback = true)
        advanceUntilIdle()

        assertTrue(viewModel.uiState.value.showBanner)
        assertEquals(NEWER, viewModel.uiState.value.update?.tag)
    }

    @Test
    fun `the banner comes up when an update has not installed itself for days`() = runTest(mainDispatcher.dispatcher) {
        coEvery { preferences.outdatedForMs(any()) } returns 4 * 24 * 60 * 60_000L

        assertTrue(opened().uiState.value.showBanner)
    }

    @Test
    fun `the banner comes up where updates cannot install themselves`() = runTest(mainDispatcher.dispatcher) {
        every { UpdateJobService.canInstallSilently(any()) } returns false

        assertTrue(opened().uiState.value.showBanner)
    }

    @Test
    fun `a new update leaves the banner to the one that was just installed`() = runTest(mainDispatcher.dispatcher) {
        every { preferences.autoInstalledTag } returns flowOf("v${BuildConfig.VERSION_NAME}")
        val viewModel = opened()

        assertTrue(viewModel.uiState.value.showBanner)
        assertEquals("v${BuildConfig.VERSION_NAME}", viewModel.uiState.value.installedUpdate?.tag)
        // The banner tells of this one as long as it is there, and closing it would turn it down.
        assertNull(viewModel.uiState.value.update)
    }

    private fun TestScope.opened(): UpdateViewModel {
        val viewModel = UpdateViewModel(mockk(relaxed = true), UpdateRepository(api), preferences, store, mockk(relaxed = true))
        advanceUntilIdle()
        return viewModel
    }

    private fun release(tag: String) = GitHubReleaseDto(
        tagName = tag,
        name = tag,
        assets = listOf(GitHubAssetDto(name = "app-universal.apk", browserDownloadUrl = "https://example.invalid/app.apk", size = 1L)),
    )

    private companion object {
        const val NEWER = "v9999.0.0"
    }
}
