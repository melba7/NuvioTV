package com.nuvio.tv.core.recap

import java.io.ByteArrayOutputStream

/** Builds a Matroska file that holds nothing but text subtitle tracks, each line in its own cluster. */
internal object RecapTestVideo {
    fun build(vararg tracks: List<RecapCue>): ByteArray {
        val info = element(
            0x1549A966,
            element(0x2AD7B1, number(1_000_000)) + element(0x4489, number(lengthMs(*tracks).toDouble().toRawBits()))
        )
        val trackList = element(
            0x1654AE6B,
            tracks.indices.map { index ->
                element(
                    0xAE,
                    element(0xD7, number(index + 1L)) + element(0x83, number(0x11)) +
                        element(0x86, "S_TEXT/UTF8".toByteArray()) + element(0x22B59C, "eng".toByteArray())
                )
            }.join()
        )
        class Placed(val track: Int, val cue: RecapCue, val cluster: ByteArray, val relative: Int)

        val placed = tracks.flatMapIndexed { index, cues ->
            cues.map { cue ->
                val time = element(0xE7, number(cue.startMs))
                val block = byteArrayOf((0x80 or (index + 1)).toByte(), 0, 0, 0) + cue.text.toByteArray()
                val group = element(0xA0, element(0xA1, block) + element(0x9B, number(cue.endMs - cue.startMs)))
                Placed(index, cue, element(0x1F43B675, time + group), time.size)
            }
        }.sortedBy { it.cue.startMs }

        fun cues(positions: List<Long>) = element(
            0x1C53BB6B,
            placed.mapIndexed { i, line ->
                element(
                    0xBB,
                    element(0xB3, number(line.cue.startMs)) + element(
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

    /** The length the file gives for itself. */
    fun lengthMs(vararg tracks: List<RecapCue>): Long = tracks.maxOf { it.last().endMs } + 30_000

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
