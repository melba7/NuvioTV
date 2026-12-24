package com.nuvio.tv.ui.screens.player

import androidx.media3.common.Format
import com.nuvio.tv.core.recap.PictureLooks
import com.nuvio.tv.core.recap.StartFinder

/** Pictures that can be decoded one after the other; the first one is a key picture. */
internal class PictureGroup(
    val format: Format,
    val setUp: ByteArray,
    val looks: PictureLooks,
    /** True where all pictures are wanted. */
    val isClose: Boolean = false,
    /** True where the next key picture comes in about two seconds, so that a sign is close to one of them. */
    val isShort: Boolean = false,
) {
    class Picture(val timeMs: Long, val bytes: ByteArray)

    val pictures = ArrayList<Picture>()
    val keyMs: Long get() = pictures[0].timeMs
    var bytes = 0
        private set

    fun add(picture: Picture) {
        pictures.add(picture)
        bytes += picture.bytes.size
    }

    fun keepOnlyKeyPicture() {
        while (pictures.size > 1) bytes -= pictures.removeAt(pictures.lastIndex).bytes.size
    }

    /** True when a new shot can start around the key picture. */
    var isAtCut = false

    /** What is left to look at, in this order. */
    val steps = ArrayDeque<Step>()

    /**
     * The ones that are looked at in a [step]. When all are wanted and only a few are left behind them, it takes these
     * as well: a few are missing nearly everywhere, so nobody could tell that there are more to come.
     */
    fun picturesFor(step: Step): List<Picture> {
        val untilMs = if (step == Step.KEY) keyMs else keyMs + PictureQueue.SIGN_BEHIND_KEY_MS
        return when {
            step == Step.ALL || isClose && pictures.all { it.timeMs <= untilMs + StartFinder.MAX_GAP_MS } -> pictures
            step == Step.KEY -> pictures.take(1)
            // Up to the last one that is shown early enough, as they are not in the order they are shown.
            else -> pictures.take(pictures.indexOfLast { it.timeMs <= untilMs } + 1)
        }
    }

    enum class Step {
        /** The key picture alone, which takes next to no time. */
        KEY,

        /** The ones right behind it, where a sign shows that has only begun to open in the key picture. */
        SIGN,
        ALL,
    }
}

/**
 * The copies of pictures that wait to be looked at, and which of them come next.
 *
 * Decoding them takes a processor in a TV about as long as showing them, and a viewer can jump to
 * shortly before a preview. So what tells most is looked at first: the sign that a preview begins
 * with shows in a key picture or right behind one. When it has been seen, most of the others are
 * not wanted any more.
 */
internal class PictureQueue(private val maxBytes: Int) {
    class Work(val group: PictureGroup, val step: PictureGroup.Step) {
        val pictures: List<PictureGroup.Picture> = group.picturesFor(step)
    }

    private val waiting = ArrayList<PictureGroup>()
    private var bytes = 0

    @get:Synchronized
    val isEmpty: Boolean get() = waiting.isEmpty()

    @Synchronized
    fun clear() {
        waiting.clear()
        bytes = 0
    }

    @Synchronized
    fun add(group: PictureGroup) {
        // The key picture alone is better than nothing.
        if (bytes + group.bytes > maxBytes) group.keepOnlyKeyPicture()
        if (bytes + group.bytes > maxBytes + maxBytes / 4) return
        val wanted = listOfNotNull(
            PictureGroup.Step.KEY,
            PictureGroup.Step.SIGN.takeIf { group.isAtCut || group.isClose && group.isShort },
            PictureGroup.Step.ALL.takeIf { group.isClose },
        )
        // One that has no more pictures than the one before it would show nothing new.
        group.steps.addAll(wanted.distinctBy { group.picturesFor(it).size })
        waiting.add(group)
        bytes += group.bytes
    }

    /** What to look at now, or null when there is nothing. [closely] is where all pictures are still wanted. */
    @Synchronized
    fun next(closely: List<LongRange>): Work? {
        for (group in ArrayList(waiting)) {
            val isWanted = group.steps.first() == PictureGroup.Step.KEY || !group.isClose ||
                closely.any { group.pictures.last().timeMs >= it.first && group.keyMs <= it.last }
            if (!isWanted) remove(group)
        }
        val urgency = waiting.minOfOrNull { urgencyOf(it) } ?: return null
        // The closer to its first word, the likelier a preview starts there. Elsewhere the first one is due first.
        val group = if (urgency.isClose) waiting.last { urgencyOf(it) == urgency } else waiting.first { urgencyOf(it) == urgency }
        return Work(group, group.steps.first())
    }

    /** Told when [work] is done. */
    @Synchronized
    fun onDone(work: Work) {
        work.group.steps.removeFirst()
        if (work.group.steps.isEmpty()) remove(work.group)
    }

    private fun remove(group: PictureGroup) {
        if (waiting.remove(group)) bytes -= group.bytes
    }

    /** From the most urgent on. */
    private enum class Urgency(val isClose: Boolean) {
        KEY_CLOSE(true), SIGN_AT_CUT_CLOSE(true), SIGN_CLOSE(true), KEY(false), ALL_CLOSE(true), SIGN(false)
    }

    private fun urgencyOf(group: PictureGroup): Urgency = when (group.steps.first()) {
        PictureGroup.Step.KEY -> if (group.isClose) Urgency.KEY_CLOSE else Urgency.KEY
        PictureGroup.Step.SIGN -> if (!group.isClose) Urgency.SIGN else if (group.isAtCut) Urgency.SIGN_AT_CUT_CLOSE else Urgency.SIGN_CLOSE
        PictureGroup.Step.ALL -> Urgency.ALL_CLOSE
    }

    companion object {
        /** A sign can be told from 0.58 seconds after the first picture of a preview on. */
        const val SIGN_BEHIND_KEY_MS = 650L
    }
}
