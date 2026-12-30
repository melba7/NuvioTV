package com.nuvio.tv.core.recap

import com.nuvio.tv.core.recap.RecapTestVideo.Picture
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PictureSizesTest {
    private val cues = List(60) { RecapCue(1_000L + it * 2_500, 2_400L + it * 2_500, "Line number $it of the episode") }

    @Test
    fun `reads the sizes of the pictures of a stretch out of the file`() = runBlocking {
        val random = Random(2)
        val pictures = List(1_200) { index ->
            // Every second pair is stored the other way round.
            val shown = when (index % 48) { in 1..44 step 4 -> index + 1; in 2..44 step 4 -> index - 1; else -> index }
            val isKey = index % 48 == 0
            Picture(shown * 1_001L / 24, if (isKey) 250_000 else random.nextInt(60, 60_000), isKey, inGroup = index % 5 == 0)
        }
        val reads = ArrayList<IntRange>()
        val file = RecapTestVideo.build(cues, pictures = pictures)
        val reader = MatroskaSubtitleTextReader { start, length ->
            reads += start.toInt() until start.toInt() + length
            file.copyOfRange(start.toInt(), minOf(file.size, start.toInt() + length))
        }
        assertTrue(reader.open())
        assertEquals(pictures.count { it.isKey }, reader.keyPictures.size)
        reads.clear()

        val log = VideoPictureLog()
        val keys = LinkedHashMap<Long, ByteArray>()
        assertTrue(reader.readPictureSizes(11_000, 21_500, log))

        // From the last key picture before to the first one after.
        val wanted = pictures.filter { it.timeMs in 10_010 until 22_022 }.sortedBy { it.timeMs }
        val found = log.between(0, Long.MAX_VALUE)
        assertEquals(wanted.map { it.timeMs }, found.map { it.timeMs })
        assertEquals(wanted.map { it.bytes }, found.map { it.bytes })
        assertEquals(wanted.map { it.isKey }, found.map { it.isKey })
        // No more than those take, and what the last read is too long.
        val bytes = wanted.sumOf { it.bytes }
        assertTrue("read ${reads.sumOf { it.count() }} for $bytes", reads.sumOf { it.count() } < bytes * 5 / 4 + 1024 * 1024)

        assertFalse(reader.readPictureSizes(40_000, 90_000, log))

        // The key pictures can be had as they are stored, together with the sizes or without the others.
        val stored = wanted.filter { it.isKey }.associate { it.timeMs to it.stored }
        reads.clear()
        assertTrue(reader.readPictureSizes(11_000, 21_500, VideoPictureLog(), keys::put))
        assertEquals(stored.keys, keys.keys)
        for ((timeMs, picture) in stored) assertArrayEquals(picture, keys[timeMs])
        val withOthers = reads.sumOf { it.count() }
        reads.clear()
        val alone = reader.readKeyPictures(reader.timesOfKeyPictures(10_010L..22_021L))
        assertEquals(stored.keys.toList(), alone.keys.toList())
        for ((timeMs, picture) in stored) assertArrayEquals(picture, alone[timeMs])
        assertTrue("read ${reads.sumOf { it.count() }}, and $withOthers with the others", reads.sumOf { it.count() } * 3 < withOthers * 2)
        assertEquals("V_MPEG4/ISO/AVC", reader.videoFormat?.codecId)
        assertArrayEquals(RecapTestVideo.SET_UP, reader.videoFormat?.setUp)
    }

    @Test
    fun `reads all pictures from one key picture up to the next in the order they are stored`() = runBlocking {
        val random = Random(3)
        val pictures = List(480) { index ->
            // Every second pair is stored the other way round.
            val shown = when (index % 96) { in 1..92 step 4 -> index + 1; in 2..92 step 4 -> index - 1; else -> index }
            val isKey = index % 96 == 0
            val bytes = if (isKey) 90_000 else if (index in 192 until 288) random.nextInt(60, 1_000) else random.nextInt(1_000, 30_000)
            Picture(shown * 1_001L / 24, bytes, isKey, inGroup = index % 5 == 0)
        }
        val file = RecapTestVideo.build(cues, pictures = pictures)
        val reader = MatroskaSubtitleTextReader { start, length -> file.copyOfRange(start.toInt(), minOf(file.size, start.toInt() + length)) }
        assertTrue(reader.open())
        val requests = reader.requests

        val groups = reader.groupsIn(4_100L..12_100L)

        assertEquals(listOf(4_004L to 8_008L, 8_008L to 12_012L, 12_012L to 16_016L), groups.map { it.fromMs to it.untilMs })
        assertEquals("known from the index alone", requests, reader.requests)
        assertEquals(8_008L, groups.minBy { it.bytesPerSecond }.fromMs)
        for (group in groups) {
            val stored = pictures.subList((group.fromMs * 24 / 1_001).toInt(), (group.untilMs * 24 / 1_001).toInt())
            val read = reader.readGroup(group.fromMs)!!
            assertEquals(stored.map { it.timeMs to it.isKey }, read.map { it.timeMs to it.isKey })
            for ((picture, itself) in stored.zip(read)) assertArrayEquals(picture.stored, itself.bytes)
        }
        assertNull("no key picture is there", reader.readGroup(5_000))
        assertNull("nothing tells where the last one ends", reader.readGroup(16_016))
    }

    @Test
    fun `a server that takes its time to answer is asked for more at once`() = runBlocking {
        // The key picture at 4 seconds is larger than most of them.
        val pictures = List(288) { index ->
            Picture(index * 1_001L / 24, if (index == 96) 400_000 else if (index % 96 == 0) 90_000 else 20_000, isKey = index % 96 == 0)
        }
        val file = RecapTestVideo.build(cues, pictures = pictures)
        for (isSlow in listOf(false, true)) {
            val reads = ArrayList<Int>()
            val reader = MatroskaSubtitleTextReader(object : ByteRangeSource {
                override fun isSlowToAnswer() = isSlow

                override suspend fun read(start: Long, length: Int): ByteArray {
                    reads += length
                    return file.copyOfRange(start.toInt(), minOf(file.size, start.toInt() + length))
                }
            })
            assertTrue(reader.open())
            fun readsSoFar() = reads.toList().also { reads.clear() }
            readsSoFar()

            assertArrayEquals(pictures[96].stored, reader.readKeyPictures(listOf(4_004L))[4_004L])
            val forKey = readsSoFar()
            assertEquals("$forKey", if (isSlow) 1 else 2, forKey.size)
            assertTrue("$forKey", forKey.sum() < 700_000)

            assertEquals(96, reader.readGroup(4_004L)!!.size)
            val forGroup = readsSoFar()
            assertEquals("$forGroup", if (isSlow) 1 else 3, forGroup.size)

            assertTrue(reader.readPictureSizes(4_004L, 8_007L, VideoPictureLog()))
            val forSizes = readsSoFar()
            assertEquals("$forSizes", if (isSlow) 1 else 3, forSizes.size)
        }
    }

    @Test
    fun `finds the pictures of a file without subtitles when they are needed`() = runBlocking {
        val pictures = List(480) { Picture(it * 1_001L / 24, if (it % 48 == 0) 90_000 else 9_000, isKey = it % 48 == 0) }
        val file = RecapTestVideo.build(pictures = pictures)
        val reader = MatroskaSubtitleTextReader { start, length -> file.copyOfRange(start.toInt(), minOf(file.size, start.toInt() + length)) }
        assertTrue(reader.open())
        assertEquals(emptyList<Any>(), reader.tracks)
        val requests = reader.requests

        val times = reader.timesOfKeyPictures(6_000L..12_000L)
        assertEquals(listOf(6_006L, 8_008L, 10_010L), times)
        assertEquals(times, reader.readKeyPictures(times).keys.toList())
        // One for the index, which is not asked for again.
        assertEquals(requests + 1 + 3, reader.requests)
        val log = VideoPictureLog()
        assertTrue(reader.readPictureSizes(6_006, 7_900, log))
        assertEquals(48, log.size)
    }

    @Test
    fun `tells which part of the file a player reads to begin at a place`() = runBlocking {
        val pictures = List(480) { Picture(it * 1_001L / 24, if (it % 48 == 0) 90_000 else 9_000, isKey = it % 48 == 0) }
        val file = RecapTestVideo.build(pictures = pictures)
        val reader = MatroskaSubtitleTextReader { start, length -> file.copyOfRange(start.toInt(), minOf(file.size, start.toInt() + length)) }
        assertTrue(reader.open())

        /** The time of the cluster that begins there. It is a little before that of its first picture. */
        fun clusterAt(position: Long): Long {
            assertEquals(0x1F43B675, java.nio.ByteBuffer.wrap(file, position.toInt(), 4).getInt())
            return position
        }
        val keys = pictures.filter { it.isKey }.map { it.timeMs }
        val clusters = keys.map { clusterAt(reader.bytesToPlay(it, 1)!!.first) }
        assertEquals(clusters.sorted().distinct(), clusters)
        // From the last key picture before that place to the first one that is not needed any more.
        assertEquals(clusters[3] until clusters[6], reader.bytesToPlay(keys[3], 5_000))
        assertEquals(clusters[2] until clusters[6], reader.bytesToPlay(keys[3] - 1, 5_001))
        assertEquals(clusters[2] until clusters[5], reader.bytesToPlay(keys[3] - 1, 4_005))
        assertEquals(clusters[0] until clusters[1], reader.bytesToPlay(0, 1))
        assertEquals(clusters.last() until Long.MAX_VALUE, reader.bytesToPlay(keys.last() + 1_000, 1))
        assertNull(MatroskaSubtitleTextReader { _, _ -> null }.bytesToPlay(0, 1_000))
    }

    @Test
    fun `an index that is longer than most takes one read more`() = runBlocking {
        val lines = List(14_000) { RecapCue(1_000L + it * 300, 1_250L + it * 300, "Line $it") }
        val file = RecapTestVideo.build(lines)
        val reader = MatroskaSubtitleTextReader { start, length -> file.copyOfRange(start.toInt(), minOf(file.size, start.toInt() + length)) }

        assertTrue(reader.open())

        assertEquals(lines.size, reader.tracks.single().lineCount)
        assertEquals(2, reader.requests)
    }

    @Test
    fun `a decoder is given start codes in place of lengths`() {
        val stored = byteArrayOf(0, 0, 0, 2, 9, 16, 0, 0, 0, 3, 101, 7, 8)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 9, 16, 0, 0, 0, 1, 101, 7, 8), withStartCodes(stored, lengthBytes = 4))
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 9, 16), withStartCodes(byteArrayOf(0, 2, 9, 16), lengthBytes = 2))
        // What is left of a picture that is not whole is of no use.
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 9, 16), withStartCodes(stored.copyOf(12), lengthBytes = 4))
    }

    /** The sizes at the title cards of two real episodes, and when their first new picture was seen. */
    @Test
    fun `a recap goes on until the title card is gone`() {
        assertEquals(146_980, endOf(TITLE_CARD, fromMs = 140_140, lastWordMs = 140_849, nextMs = 158_000), 3)
        // The words of the new scene can begin a moment before its picture.
        assertEquals(146_980, endOf(TITLE_CARD, fromMs = 140_140, lastWordMs = 140_849, nextMs = 146_849), 3)
        // When the episode opens there, nothing before that has been loaded.
        assertEquals(146_980, endOf(TITLE_CARD.lines().drop(5).joinToString("\n"), fromMs = 144_144, lastWordMs = 140_849, nextMs = 158_000), 3)
    }

    @Test
    fun `without a clear cut a recap ends where its words say`() {
        val sizes = List(24 * 20) { if (it % 48 == 0) "K200k" else if (it % 4 == 0) "60k" else "30k" }.joinToString(" ")
        assertEquals(145_849, endOf(sizes, fromMs = 140_140, lastWordMs = 140_849, nextMs = 158_000), 0)
    }

    @Test
    fun `the end of a recap waits for its pictures`() {
        val planner = PartPlanner()
        val untilTheCard = log(TITLE_CARD.lines().take(7).joinToString("\n"), fromMs = 140_140)
        val recap = recap(lastWordMs = 140_849, nextMs = 158_000)
        assertEquals(145_849, planner.plan(listOf(recap), { null }, untilTheCard, positionMs = 100_000).single().endMs, 0)
        assertEquals(0, planner.seenCount)
        val all = log(TITLE_CARD, fromMs = 140_140)
        assertEquals(146_980, planner.plan(listOf(recap), { null }, all, positionMs = 100_000).single().endMs, 3)
        assertEquals(1, planner.seenCount)
    }

    @Test
    fun `tells whether a new shot can start within a moment`() {
        val log = log(TITLE_CARD, fromMs = 140_140)
        assertTrue(HardCuts.isAnyIn(log, 146_300L..147_150L))
        // The title card stands still.
        assertFalse(HardCuts.isAnyIn(log, 145_200L..146_050L))
        assertFalse(HardCuts.isAnyIn(VideoPictureLog(), 146_300L..147_150L))
    }

    private fun assertEquals(expectedMs: Long, actualMs: Long, slackMs: Long) =
        assertTrue("ends at $actualMs, not $expectedMs", actualMs in expectedMs - slackMs..expectedMs + slackMs)

    private fun endOf(sizes: String, fromMs: Long, lastWordMs: Long, nextMs: Long): Long {
        val recap = recap(lastWordMs, nextMs)
        val planner = PartPlanner()
        val end = planner.plan(listOf(recap), { null }, log(sizes, fromMs), positionMs = 100_000).single().endMs
        // It is kept for the next time.
        val again = PartPlanner(seenBefore = planner.seen).plan(listOf(recap), { null }, VideoPictureLog(), positionMs = 0).single()
        assertEquals(end, again.endMs)
        return end
    }

    private fun recap(lastWordMs: Long, nextMs: Long) = RecapSegment(
        0L, 145_849L, RecapSegmentKind.RECAP, 40, 50, talk = RecapSegment.Talk(0L, 1_000L, lastWordMs, nextMs),
    )

    private fun log(sizes: String, fromMs: Long) = VideoPictureLog().apply {
        sizes.trim().split(Regex("\\s+")).forEachIndexed { index, size ->
            val number = size.removePrefix("K")
            val bytes = if (number.endsWith("k")) number.dropLast(1).toInt() * 1_000 else number.toInt()
            add(fromMs + index * 1_001_000L / 24_000L, bytes, isKey = number != size)
        }
    }

    private companion object {
        const val TITLE_CARD = """
            K190k 41k 60k 39k 94k 41k 33k 78k 34k 46k 36k 78k 34k 47k 31k 84k 32k 46k 32k 60k 25k 52k 40k 72k
            31k 38k 27k 78k 37k 45k 35k 68k 19k 57k 38k 74k 51k 58k 47k 79k 47k 59k 49k 75k 52k 63k 54k 73k
            K190k 41k 60k 39k 94k 41k 33k 78k 34k 46k 36k 78k 34k 47k 31k 84k 32k 46k 32k 60k 25k 52k 69k 72k
            72k 93k 84k 110k 110k 102k 103k 109k 94k 83k 48k 40k 88k 29k 27k 19k 87k 16k 17k 41k 12k 26k 16k 71k
            K171k 33k 88k 50k 99k 38k 80k 39k 26k 83k 20k 11k 11k 97k 10k 10k 72k 19k 17k 12k 60k 12k 20k 12k
            50k 12k 15k 11k 47k 15k 14k 9476 46k 12k 17k 12k 48k 13k 13k 10k 43k 10k 14k 10k 42k 12k 10k 31k
            K242k 6405 13k 11k 31k 8182 18k 9072 32k 8059 11k 8522 39k 11k 15k 18k 36k 3735 44k 23k 186k 25k 22k 120k
            46k 25k 154k 25k 42k 23k 117k 15k 44k 26k 152k 13k 25k 13k 98k 17k 31k 16k 92k 17k 32k 18k 91k 74k
            K347k 27k 24k 87k 33k 28k 130k 142k 14k 45k 24k 116k 37k 44k 37k 85k 42k 57k 41k 116k 39k 47k 39k 91k
            31k 38k 27k 78k 37k 45k 35k 68k 19k 57k 38k 154k 51k 58k 47k 119k 47k 59k 49k 115k 52k 63k 54k 133k
            K275k 56k 59k 54k 134k 64k 73k 61k 101k 58k 68k 60k 98k 67k 52k 94k 61k 74k 64k 98k 63k 73k 63k 108k
            12k 10k 159k 9008 13k 8996 37k 7862 12k 7600 36k 5982 8123 4990 22k 4259 6232 4069 15k 4053 6108 4048 7992 52k
            K84k 5438 5311 16k 4762 4897 16k 4499 6223 4531 14k 4981 6432 4720 18k 5746 6938 5665 37k 12k 16k 14k 68k 14k
            K84k 5438 5311 16k 4762 4897 16k 4499 6223 4531 14k 4981 6432 4720 18k 5746 6938 5665 37k 12k 16k 14k 68k 14k
            K84k 5438 5311 16k 4762 4897 16k 4499 6223 4531 14k 4981 6432 4720 18k 5746 6938 5665 37k 12k 16k 14k 68k 14k
        """
    }
}
