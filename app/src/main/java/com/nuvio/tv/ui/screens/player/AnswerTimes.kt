package com.nuvio.tv.ui.screens.player

/**
 * How long the server that has a video takes for an answer, however little it is asked for. Where that is seconds, it is
 * better to ask for many things at once than for one after the other.
 */
internal object AnswerTimes {
    private var link: String? = null
    private val tookMs = ArrayList<Long>()

    /** The server that the [link] leads to has answered a request after [ms]. */
    @Synchronized
    fun note(link: String, ms: Long) {
        if (this.link != link) {
            this.link = link
            tookMs.clear()
        }
        tookMs.add(ms)
    }

    /** What it takes on average, or 0 as long as nothing is known of it. */
    @Synchronized
    fun averageMs(link: String): Long = if (this.link == link) tookMs.average().toLong() else 0L
}
