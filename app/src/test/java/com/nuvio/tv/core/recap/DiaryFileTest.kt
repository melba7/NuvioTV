package com.nuvio.tv.core.recap

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DiaryFileTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val file by lazy { File(folder.root, "diary.txt") }
    private val older by lazy { File(folder.root, "older-diary.txt") }

    @Test
    fun `lines are added behind the ones before, also after a new start`() {
        assertEquals(0L, DiaryFile(file, 1_000L).writtenAtMs)
        DiaryFile(file, 1_000L).add(listOf("one", "two"))
        DiaryFile(file, 1_000L).add(listOf("three"))
        assertEquals("one\ntwo\nthree\n", file.readText())
        assertTrue(DiaryFile(file, 1_000L).writtenAtMs > 0L)
        assertFalse(older.exists())
    }

    @Test
    fun `a full one is kept until the next is full`() {
        val diary = DiaryFile(file, 10L)
        for (i in 1..7) diary.add(listOf("line $i"))
        assertEquals("line 7\n", file.readText())
        assertEquals("line 5\nline 6\n", older.readText())
    }

    @Test
    fun `nothing happens where it cannot be written`() {
        val nowhere = File(folder.newFile("no folder"), "diary.txt")
        DiaryFile(nowhere, 1_000L).add(listOf("one"))
        assertFalse(nowhere.exists())
    }
}
