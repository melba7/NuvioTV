package com.nuvio.tv.core.recap

import java.io.ByteArrayOutputStream

/**
 * Builds a Matroska file with text subtitle tracks, each line in its own cluster, and with
 * [Picture]s that hold nothing but their time, a cluster for every key picture.
 */
internal object RecapTestVideo {
    /** In the order they are stored in. */
    class Picture(
        val timeMs: Long,
        val bytes: Int,
        val isKey: Boolean,
        /** Stored the longer way. */
        val inGroup: Boolean = false,
        /** False for a key picture that the index of the file does not have. */
        val isListed: Boolean = true,
    ) {
        val stored: ByteArray get() = ByteArray(bytes) { (timeMs shr it % 4 * 8).toByte() }
    }

    fun build(
        vararg tracks: List<RecapCue>,
        pictures: List<Picture> = emptyList(),
        lengthMs: Long = if (tracks.isEmpty()) pictures.last().timeMs else lengthMs(*tracks),
    ): ByteArray {
        val info = element(
            0x1549A966,
            element(0x2AD7B1, number(1_000_000)) + element(0x4489, number(lengthMs.toDouble().toRawBits()))
        )
        val trackList = element(
            0x1654AE6B,
            tracks.indices.map { index ->
                element(
                    0xAE,
                    element(0xD7, number(index + 1L)) + element(0x83, number(0x11)) +
                        element(0x86, "S_TEXT/UTF8".toByteArray()) + element(0x22B59C, "eng".toByteArray())
                )
            }.join() + element(
                0xAE,
                element(0xD7, number(VIDEO_TRACK)) + element(0x83, number(1)) +
                    element(0x86, "V_MPEG4/ISO/AVC".toByteArray()) + element(0x63A2, SET_UP)
            )
        )
        class Placed(val track: Int, val startMs: Long, val cluster: ByteArray, val relative: Int, val isListed: Boolean = true)

        val placed = tracks.flatMapIndexed { index, cues ->
            cues.map { cue ->
                val time = element(0xE7, number(cue.startMs))
                val block = byteArrayOf((0x80 or (index + 1)).toByte(), 0, 0, 0) + cue.text.toByteArray()
                val group = element(0xA0, element(0xA1, block) + element(0x9B, number(cue.endMs - cue.startMs)))
                Placed(index, cue.startMs, element(0x1F43B675, time + group), time.size)
            }
        }.plus(
            pictures.indices.filter { pictures[it].isKey }.map { first ->
                val group = pictures.drop(first).withIndex().takeWhile { it.index == 0 || !it.value.isKey }.map { it.value }
                val time = element(0xE7, number(group[0].timeMs - 7))
                // Sound in between, which is not to be taken for a picture.
                val sound = element(0xA3, byteArrayOf(0x8F.toByte(), 0, 0, 0x80.toByte()) + ByteArray(1_500))
                val cluster = element(0x1F43B675, time + group.map { sound + block(it, group[0].timeMs - 7) }.join())
                Placed(VIDEO_TRACK.toInt() - 1, group[0].timeMs, cluster, time.size + sound.size, group[0].isListed)
            }
        ).sortedBy { it.startMs }

        fun cues(positions: List<Long>) = element(
            0x1C53BB6B,
            placed.indices.filter { placed[it].isListed }.map { i ->
                val line = placed[i]
                element(
                    0xBB,
                    element(0xB3, number(line.startMs)) + element(
                        0xB7,
                        element(0xF7, number(line.track + 1L)) + element(0xF1, number(positions[i])) +
                            element(0xF0, number(line.relative.toLong()))
                    )
                )
            }.join()
        )

        var at = (info.size + trackList.size + cues(placed.map { 0L }).size).toLong()
        val positions = placed.map { line -> at.also { at += line.cluster.size } }
        val body = info + trackList + cues(positions) + placed.map { it.cluster }.join()
        return element(0x1A45DFA3, element(0x4282, "matroska".toByteArray())) + element(0x18538067, body)
    }

    private fun block(picture: Picture, clusterMs: Long): ByteArray {
        val ticks = (picture.timeMs - clusterMs).toInt()
        val flags = if (picture.isKey && !picture.inGroup) 0x80 else 0
        val data = byteArrayOf((0x80 or VIDEO_TRACK.toInt()).toByte(), (ticks shr 8).toByte(), ticks.toByte(), flags.toByte()) + picture.stored
        if (!picture.inGroup) return element(0xA3, data)
        return element(0xA0, element(0xA1, data) + if (picture.isKey) ByteArray(0) else element(0xFB, number(-42)))
    }

    /** The length the file gives for itself. */
    fun lengthMs(vararg tracks: List<RecapCue>): Long = tracks.maxOf { it.last().endMs } + 30_000

    val SET_UP = byteArrayOf(1, 100, 0, 40)

    private const val VIDEO_TRACK = 9L

    private fun List<ByteArray>.join(): ByteArray {
        val out = ByteArrayOutputStream()
        forEach { out.write(it) }
        return out.toByteArray()
    }

    private fun number(value: Long) = ByteArray(8) { (value shr (56 - 8 * it)).toByte() }

    private fun element(id: Long, data: ByteArray): ByteArray {
        val idBytes = number(id).dropWhile { it == 0.toByte() }.toByteArray()
        val size = number(data.size.toLong() or (1L shl 56))
        return idBytes + size + data
    }
}
