package com.nuvio.tv.core.recap

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.util.Log
import com.nuvio.tv.BuildConfig
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Keeps in a file on the device what the skipping does: what it finds and skips, how long the picture stands still, and
 * where the viewer goes with the remote. The log of the system is gone a while later. This one can be read after an
 * evening of watching, by a computer connected to the device, to check every skip of it.
 *
 * It is sent nowhere, and there are no addresses, file names or titles in it.
 */
internal object SkipDiary {
    private const val TAG = "RecapSkip"
    private const val FOLDER = "recap-skip-diary"
    private const val FILE = "diary.txt"

    /** That is some thirty episodes. */
    private const val MAX_BYTES = 512L * 1024
    private const val MAX_WAITING = 1_000
    private const val GATHER_MS = 1_000L
    private const val MAX_ENDS = 8
    private const val MAX_CAUSES = 5
    private const val PLACES_OF_CRASH = 5

    private val timeFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val isOpen = AtomicBoolean()

    /** Lines stay in here until they are written, so that a crash finds the last ones. */
    private val waiting = ArrayBlockingQueue<String>(MAX_WAITING)
    private val isWaiting = Channel<Unit>(Channel.CONFLATED)

    /** Can be called from any thread, as it only leaves the [text] to be written. */
    fun note(text: String) {
        Log.d(TAG, text)
        waiting.offer(stamped(text))
        isWaiting.trySend(Unit)
    }

    /** Begins to write, also what was noted before. Does nothing when called again. */
    fun open(context: Context) {
        if (!isOpen.compareAndSet(false, true)) return
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val file = DiaryFile(File(context.getExternalFilesDir(FOLDER) ?: return@launch, FILE), MAX_BYTES)
                file.add(endsAfter(file.writtenAtMs, context) + stamped(describeApp()))
                keepWhenCrashing(file)
                for (signal in isWaiting) {
                    // They come in groups.
                    delay(GATHER_MS)
                    file.add(takeWaiting())
                }
            } catch (_: Exception) {
                // Only a help for checking; nothing depends on it.
            }
        }
    }

    private fun takeWaiting(): List<String> = ArrayList<String>().also { waiting.drainTo(it) }

    private fun stamped(text: String, atMs: Long = System.currentTimeMillis()): String = "${timeOf(atMs)} $text"

    /** As the lines in it have the time. */
    fun timeOf(ms: Long): String = timeFormat.format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))

    private fun describeApp(): String =
        "version ${BuildConfig.VERSION_NAME} on ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, " +
            "up to ${Runtime.getRuntime().maxMemory() / 1024 / 1024} MB of memory"

    /** Why the app was not running any more, each time after [sinceMs]: the system may have closed it, or it crashed. */
    private fun endsAfter(sinceMs: Long, context: Context): List<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        return try {
            context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(null, 0, MAX_ENDS)
                .filter { it.timestamp > sinceMs }
                .sortedBy { it.timestamp }
                .map { stamped("the app ended: reason ${it.reason}, ${it.description}, ${it.rss / 1024} MB in use", it.timestamp) }
        } catch (_: Exception) {
            // Not every maker of TVs has kept that working.
            emptyList()
        }
    }

    /** Has the last lines written as well when the app crashes, and what kind of crash it was. */
    private fun keepWhenCrashing(file: DiaryFile) {
        val next = Thread.getDefaultUncaughtExceptionHandler() ?: return
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val cause = generateSequence(error) { it.cause }.take(MAX_CAUSES).last()
                val places = cause.stackTrace.take(PLACES_OF_CRASH).joinToString(" ")
                file.add(takeWaiting() + stamped("the app crashes: ${error.javaClass.name}, ${cause.javaClass.name} at $places"))
            } catch (_: Throwable) {
                // The crash itself has to go its way.
            }
            next.uncaughtException(thread, error)
        }
    }
}
