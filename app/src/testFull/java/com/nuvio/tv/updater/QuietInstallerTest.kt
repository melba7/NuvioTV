package com.nuvio.tv.updater

import android.content.Context
import android.os.PowerManager
import com.nuvio.tv.MainDispatcherRule
import com.nuvio.tv.core.recap.SkipDiary
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import java.io.File
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** An update is installed when the viewer has stopped using the app, and never while they do. */
@OptIn(ExperimentalCoroutinesApi::class)
class QuietInstallerTest {

    @get:Rule
    val mainDispatcher = MainDispatcherRule()

    private val power = mockk<PowerManager>()
    private val context = mockk<Context>(relaxed = true)
    private val preferences = mockk<UpdatePreferences>(relaxed = true)
    private val store = mockk<UpdateDownloadStore>()

    /** When each install was asked for. */
    private val installs = ArrayList<Long>()

    @Before
    fun setUp() {
        every { context.getSystemService(Context.POWER_SERVICE) } returns power
        every { power.isInteractive } returns true
        every { preferences.autoInstallEnabled } returns flowOf(true)
        coEvery { store.pendingInstall() } returns ("v9999.0.0" to File("update.apk"))
        mockkObject(UpdateJobService, ApkInstaller, SkipDiary)
        every { UpdateJobService.canInstallSilently(any()) } returns true
        every { UpdateJobService.scheduleQuietInstall(any(), any()) } just Runs
        every { UpdateJobService.cancelQuietInstall(any()) } just Runs
        every { SkipDiary.open(any()) } just Runs
        every { SkipDiary.note(any()) } just Runs
    }

    @After
    fun tearDown() = unmockkAll()

    @Test
    fun `an update goes in two minutes after the TV was switched off`() = test { installer ->
        switchOff(installer, isInVideo = true)
        advanceTimeBy(10_000)
        verify { UpdateJobService.scheduleQuietInstall(any(), 2 * MINUTE_MS) }
        advanceTimeBy(2 * MINUTE_MS)
        // The system has started the job for it.
        installer.installIfUnused()
        advanceUntilIdle()

        assertEquals(listOf(2 * MINUTE_MS + 10_000), installs)
    }

    @Test
    fun `the app can be off the screen a moment before the TV is off`() = test { installer ->
        installer.onAppShown()
        installer.onAppHidden(isInVideo = true)
        advanceTimeBy(2_000)
        every { power.isInteractive } returns false
        advanceUntilIdle()

        assertTrue(installs.single() in 2 * MINUTE_MS..3 * MINUTE_MS)
    }

    @Test
    fun `it goes in as well where the system starts no jobs while the TV is off`() = test { installer ->
        switchOff(installer)
        advanceUntilIdle()

        assertEquals(1, installs.size)
        assertTrue(installs.single() in 2 * MINUTE_MS..3 * MINUTE_MS)
    }

    @Test
    fun `nothing happens when the TV is on again at once`() = test { installer ->
        switchOff(installer)
        advanceTimeBy(MINUTE_MS)
        every { power.isInteractive } returns true
        installer.onAppShown()
        advanceUntilIdle()

        verify { UpdateJobService.cancelQuietInstall(any()) }
        assertEquals(emptyList<Long>(), installs)
        // A job that was started all the same finds the app in use.
        installer.installIfUnused()
        assertEquals(emptyList<Long>(), installs)
    }

    @Test
    fun `it waits for much longer when something else is on the TV`() = test { installer ->
        installer.onAppShown()
        installer.onAppHidden(isInVideo = false)
        advanceTimeBy(29 * MINUTE_MS)
        // The idle job, or a screensaver.
        installer.installIfUnused()
        assertEquals(emptyList<Long>(), installs)
        assertTrue(installer.isUpdateWaiting())
        advanceUntilIdle()

        assertTrue(installs.single() in 30 * MINUTE_MS..31 * MINUTE_MS)
    }

    @Test
    fun `a TV that is switched off during that longer wait does not have to wait for its end`() = test { installer ->
        installer.onAppShown()
        installer.onAppHidden(isInVideo = false)
        advanceTimeBy(5 * MINUTE_MS)
        every { power.isInteractive } returns false
        advanceTimeBy(10 * MINUTE_MS)
        // The idle job.
        assertTrue(installer.installIfUnused())

        assertEquals(listOf(15 * MINUTE_MS), installs)
    }

    @Test
    fun `a TV that is on again with something else gets the longer wait`() = test { installer ->
        installer.onAppShown()
        switchOff(installer)
        advanceTimeBy(MINUTE_MS)
        every { power.isInteractive } returns true
        advanceTimeBy(MINUTE_MS + 10_000)
        // The job for the shorter wait.
        assertEquals(false, installer.installIfUnused())
        advanceTimeBy(20 * MINUTE_MS)
        assertEquals(emptyList<Long>(), installs)
        advanceUntilIdle()

        assertTrue(installs.single() in 30 * MINUTE_MS..35 * MINUTE_MS)
    }

    @Test
    fun `a video that is still open keeps it away until the TV is off`() = test { installer ->
        installer.onAppShown()
        // A screensaver has come up while the video was paused.
        installer.onAppHidden(isInVideo = true)
        advanceUntilIdle()
        installer.installIfUnused()
        assertEquals(emptyList<Long>(), installs)
        assertTrue(installer.isUpdateWaiting())

        // The idle job comes along once more after that.
        every { power.isInteractive } returns false
        installer.installIfUnused()
        assertEquals(1, installs.size)
    }

    @Test
    fun `a TV that is off counts even when nobody has told the app`() = test { installer ->
        installer.onAppShown()
        installer.installIfUnused()
        assertEquals(emptyList<Long>(), installs)
        every { power.isInteractive } returns false
        installer.installIfUnused()

        assertEquals(1, installs.size)
    }

    @Test
    fun `closing the app leaves time to open it again`() = test { installer ->
        installer.onAppShown()
        var hasEnded = false
        installer.onExit { hasEnded = true }
        installer.onAppHidden(isInVideo = false)
        advanceTimeBy(29 * MINUTE_MS)
        assertEquals(emptyList<Long>(), installs)
        // The TV would not start the app for an update, so it stays.
        assertEquals(false, hasEnded)
        verify(exactly = 1) { UpdateJobService.scheduleQuietInstall(any(), 30 * MINUTE_MS) }
        verify(exactly = 1) { UpdateJobService.scheduleQuietInstall(any(), any()) }
        advanceUntilIdle()

        assertTrue(installs.single() in 30 * MINUTE_MS..31 * MINUTE_MS)
        assertEquals(false, hasEnded)
    }

    @Test
    fun `an app that is opened again seconds after it was closed stays open`() = test { installer ->
        installer.onAppShown()
        var hasEnded = false
        installer.onExit { hasEnded = true }
        installer.onAppHidden(isInVideo = false)
        advanceTimeBy(5_000)
        installer.onAppShown()
        assertEquals(false, installer.isAboutToCloseApp())
        advanceTimeBy(120 * MINUTE_MS)

        assertEquals(emptyList<Long>(), installs)
        assertEquals(false, hasEnded)
        // It goes in the next time that the app is closed for good.
        installer.onExit { hasEnded = true }
        advanceUntilIdle()
        assertEquals(1, installs.size)
    }

    @Test
    fun `closing the app and then switching the TV off installs it after two minutes`() = test { installer ->
        installer.onAppShown()
        installer.onExit { }
        switchOff(installer)
        advanceUntilIdle()

        assertTrue(installs.single() in 2 * MINUTE_MS..3 * MINUTE_MS)
    }

    @Test
    fun `an app that is opened during the install can tell that it is about to close`() = test { installer ->
        assertEquals(false, installer.isAboutToCloseApp())
        switchOff(installer)
        advanceTimeBy(2 * MINUTE_MS)
        installer.installIfUnused()
        every { power.isInteractive } returns true
        installer.onAppShown()
        assertTrue(installer.isAboutToCloseApp())

        // The system has turned it down after all.
        advanceTimeBy(2 * MINUTE_MS)
        assertEquals(false, installer.isAboutToCloseApp())
    }

    @Test
    fun `closing the app without an update ends the process`() = test { installer ->
        coEvery { store.pendingInstall() } returns null
        installer.onAppShown()
        var hasEnded = false
        installer.onExit { hasEnded = true }
        advanceUntilIdle()

        assertEquals(emptyList<Long>(), installs)
        assertTrue(hasEnded)
    }

    @Test
    fun `an app that is opened again while the update is copied stays open`() = test { installer ->
        every { ApkInstaller.install(any(), any(), any(), any(), any()) } answers {
            installer.onAppShown()
            arg<() -> Boolean>(4)()
        }
        var hasEnded = false
        installer.onExit { hasEnded = true }
        advanceUntilIdle()

        verify { SkipDiary.note("update: put off, the app is in use again") }
        assertEquals(false, installer.isAboutToCloseApp())
        assertEquals(false, hasEnded)
        // It is tried again once they have left.
        letInstallsWork()
        switchOff(installer)
        advanceUntilIdle()
        assertEquals(1, installs.size)
    }

    @Test
    fun `an install that fails is not tried forever`() = test { installer ->
        every { ApkInstaller.install(any(), any(), any(), any(), any()) } answers {
            installs.add(0L)
            throw IOException("full")
        }
        repeat(6) {
            installer.onAppShown()
            switchOff(installer)
            advanceUntilIdle()
        }

        assertEquals(3, installs.size)
    }

    @Test
    fun `an install that the system turns down is not tried forever either`() = test { installer ->
        repeat(6) {
            installer.onAppShown()
            switchOff(installer)
            advanceUntilIdle()
            advanceTimeBy(60 * MINUTE_MS)
        }

        assertEquals(3, installs.size)
    }

    @Test
    fun `it is handed over only once`() = test { installer ->
        switchOff(installer)
        advanceUntilIdle()
        assertTrue(installer.installIfUnused())

        assertEquals(1, installs.size)
    }

    @Test
    fun `without the permission for it nothing is installed`() = test { installer ->
        every { UpdateJobService.canInstallSilently(any()) } returns false
        switchOff(installer)
        advanceUntilIdle()

        verify(exactly = 0) { UpdateJobService.scheduleQuietInstall(any(), any()) }
        assertEquals(emptyList<Long>(), installs)
    }

    private fun switchOff(installer: QuietInstaller, isInVideo: Boolean = false) {
        every { power.isInteractive } returns false
        installer.onAppHidden(isInVideo)
    }

    private fun TestScope.letInstallsWork() {
        every { ApkInstaller.install(any(), any(), any(), any(), any()) } answers {
            arg<() -> Boolean>(4)().also { if (it) installs.add(currentTime) }
        }
    }

    private fun test(block: suspend TestScope.(QuietInstaller) -> Unit) = runTest(mainDispatcher.dispatcher) {
        letInstallsWork()
        block(QuietInstaller(context, preferences, store, mainDispatcher.dispatcher, nowMs = { currentTime }))
    }

    private companion object {
        const val MINUTE_MS = 60_000L
    }
}
