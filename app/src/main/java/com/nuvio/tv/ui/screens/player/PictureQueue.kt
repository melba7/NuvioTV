package com.nuvio.tv.ui.screens.player

import androidx.media3.common.Format
import com.nuvio.tv.core.recap.PictureLooks
import com.nuvio.tv.core.recap.StartFinder
import kotlin.math.max
import kotlin.math.min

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

    /** When the last one of all that were added is shown. They are not in the order they are shown. */
    private var lastMs = Long.MIN_VALUE
    var bytes = 0
        private set

    fun add(picture: Picture) {
        pictures.add(picture)
        lastMs = max(lastMs, picture.timeMs)
        bytes += picture.bytes.size
    }

    fun keepOnlyKeyPicture() {
        while (pictures.size > 1) bytes -= pictures.removeAt(pictures.lastIndex).bytes.size
    }

    /** True when a new shot can start around the key picture. */
    var isAtCut = false

    /** What is left to look at, in this order. There is nothing for those that are only kept. */
    val steps = ArrayDeque<Step>()

    /** All that are shown up to this time have been looked at. */
    var seenUntilMs = Long.MIN_VALUE

    /** True when all of them are shown before [timeMs]. */
    fun isBefore(timeMs: Long): Boolean = lastMs < timeMs

    /** True when there is a picture inside one of the [stretches] that may not have been looked at. */
    fun isIn(stretches: List<LongRange>): Boolean =
        stretches.any { lastMs >= it.first && max(keyMs, seenUntilMs + 1) <= it.last }

    /** How much of the [stretch] these pictures show, in milliseconds. */
    fun sharedWith(stretch: LongRange): Long = min(lastMs, stretch.last) - max(keyMs, stretch.first)

    /**
     * The ones that are looked at in a [step], up to a time. When all are wanted and only a few are left behind them,
     * it takes these as well: a few are missing nearly everywhere, so nobody could tell that there are more to come.
     */
    fun picturesFor(step: Step, untilMs: Long = lastShownFor(step)): List<Picture> {
        return when {
            untilMs == Long.MAX_VALUE || isClose && lastMs <= untilMs + StartFinder.MAX_GAP_MS -> pictures
            step == Step.KEY -> pictures.take(1)
            // Up to the last one that is shown early enough.
            else -> pictures.take(pictures.indexOfLast { it.timeMs <= untilMs } + 1)
        }
    }

    /** Up to when the pictures are looked at in a [step]. */
    fun lastShownFor(step: Step): Long = when (step) {
        Step.KEY -> keyMs
        Step.SIGN -> keyMs + PictureQueue.SIGN_BEHIND_KEY_MS
        Step.SEARCH -> max(keyMs, lastMs - PictureQueue.SIGN_STANDS_MS)
        Step.ALL -> Long.MAX_VALUE
    }

    enum class Step {
        /** The key picture alone, which takes next to no time. */
        KEY,

        /** The ones right behind it, where a sign shows that has only begun to open in the key picture. */
        SIGN,

        /** As many as it takes for no sign to be missed. One that comes up later is still there in the next key picture. */
        SEARCH,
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
 *
 * Where nobody knows of a preview yet, only those few are looked at. The rest is kept as long as
 * there is room: the pictures before a sign tell exactly where its preview starts. And where key
 * pictures are far apart, a sign can show in between, which is looked for once there has to be one.
 */
internal class PictureQueue(private val maxBytes: Int, private val maxKeptBytes: Int = maxBytes) {
    class Work(
        val group: PictureGroup,
        val step: PictureGroup.Step,
        /** Up to when the pictures are looked at. */
        val untilMs: Long = group.lastShownFor(step),
    ) {
        val pictures: List<PictureGroup.Picture> = group.picturesFor(step, untilMs)
    }

    private val waiting = ArrayList<PictureGroup>()
    private var bytes = 0

    /** Those that nobody has asked for so far, the ones loaded first at the beginning. */
    private val kept = ArrayDeque<PictureGroup>()
    private var keptBytes = 0

    /** True when nothing waits. */
    @get:Synchronized
    val isEmpty: Boolean get() = waiting.isEmpty()

    @Synchronized
    fun clear() {
        waiting.clear()
        bytes = 0
        kept.clear()
        keptBytes = 0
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
        makeRoom()
    }

    /**
     * Told of a [group] with all its pictures. Of these, only the key picture has been handed to [add], and the
     * others are looked at when that turns out to be of use.
     */
    @Synchronized
    fun keep(group: PictureGroup) {
        group.seenUntilMs = group.keyMs
        kept.addLast(group)
        keptBytes += group.bytes
        makeRoom()
    }

    /** What waits comes before what is only kept. */
    private fun makeRoom() {
        while (kept.isNotEmpty() && keptBytes > min(maxKeptBytes, maxBytes - bytes)) keptBytes -= kept.removeFirst().bytes
    }

    /**
     * What to look at now, or null when there is nothing. [closely] is where all pictures are still wanted, first
     * those [atSigns], and [searched] where there can be a sign that has not been seen. In both of these the most
     * urgent place comes first. What waits [fromMs] on is wanted, and nothing before that.
     */
    @Synchronized
    fun next(
        closely: List<LongRange>,
        searched: List<LongRange> = emptyList(),
        atSigns: List<LongRange> = emptyList(),
        fromMs: Long = 0L,
    ): Work? {
        for (group in ArrayList(waiting)) {
            val isWanted = group.steps.first() == PictureGroup.Step.KEY || !group.isClose || group.isIn(closely) || group.isIn(atSigns)
            if (!isWanted || group.isBefore(fromMs)) remove(group)
        }
        val urgency = waiting.minOfOrNull { urgencyOf(it) }
        // There may not be much time until the preview begins.
        if (urgency != Urgency.KEY_CLOSE) atSigns.firstNotNullOfOrNull { workIn(it, atSigns) }?.let { return it }
        if (urgency == null || urgency >= Urgency.ALL_CLOSE) {
            kept.lastOrNull { it.isIn(closely) }?.let { return Work(it, PictureGroup.Step.ALL) }
        }
        if (urgency != null) {
            // The closer to its first word, the likelier a preview starts there. Elsewhere the first one is due first.
            val group = if (urgency.isClose) waiting.last { urgencyOf(it) == urgency } else waiting.first { urgencyOf(it) == urgency }
            return Work(group, group.steps.first())
        }
        for (stretch in searched) {
            val group = kept.firstOrNull { it.seenUntilMs < it.lastShownFor(PictureGroup.Step.SEARCH) && it.isIn(listOf(stretch)) }
            if (group != null) return Work(group, PictureGroup.Step.SEARCH)
        }
        return null
    }

    /** The pictures that cover the most of a [stretch], up to the last one that is in any of the [stretches]. */
    private fun workIn(stretch: LongRange, stretches: List<LongRange>): Work? {
        val group = (waiting + kept).filter { it.isClose && it.isIn(listOf(stretch)) }.maxByOrNull { it.sharedWith(stretch) } ?: return null
        return Work(group, PictureGroup.Step.ALL, untilMs = stretches.filter { group.isIn(listOf(it)) }.maxOf { it.last })
    }

    /** Told when [work] is done. */
    @Synchronized
    fun onDone(work: Work) {
        val group = work.group
        if (work.pictures.size == group.pictures.size) {
            remove(group)
            if (kept.remove(group)) keptBytes -= group.bytes
            return
        }
        group.seenUntilMs = work.untilMs
        // The steps that would show less have been taken along.
        while (group.steps.isNotEmpty() && group.lastShownFor(group.steps.first()) <= work.untilMs) group.steps.removeFirst()
        if (group.steps.isEmpty()) remove(group)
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
        else -> Urgency.ALL_CLOSE
    }

    companion object {
        /** A sign can be told from 0.58 seconds after the first picture of a preview on. */
        const val SIGN_BEHIND_KEY_MS = 650L

        /** And then for at least this long. */
        const val SIGN_STANDS_MS = 1_500L
    }
}
