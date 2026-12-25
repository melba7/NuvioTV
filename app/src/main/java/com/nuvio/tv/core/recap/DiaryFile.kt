package com.nuvio.tv.core.recap

import java.io.File
import java.io.IOException

/**
 * A file that lines are added to for as long as the app is in use. Once it has grown to [maxBytes] it becomes the older
 * one of two and a new one begins, so what happened last is always there without taking more and more space.
 */
internal class DiaryFile(private val file: File, private val maxBytes: Long) {
    private val older = File(file.parentFile, "older-${file.name}")

    /** When the last lines were added, 0 if there are none yet. */
    val writtenAtMs: Long get() = file.lastModified()

    @Synchronized
    fun add(lines: List<String>) {
        if (lines.isEmpty()) return
        try {
            if (file.length() >= maxBytes) {
                older.delete()
                file.renameTo(older)
            }
            file.appendText(lines.joinToString("") { "$it\n" })
        } catch (_: IOException) {
            // Only a help for checking; nothing depends on it.
        }
    }
}
