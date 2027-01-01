package com.nuvio.tv.core.topten

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.nuvio.tv.domain.model.MetaPreview
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * Samba TV's newest weekly US streaming chart: the titles that the most homes watched.
 *
 * Nielsen adds up minutes, which favours shows with many long episodes. This chart counts homes, so
 * it says best what people are watching, and its shows get a clear lead. It has only ten places, shared
 * with movies, and comes out once a week, so a show that is missing from it is not moved down.
 * On past weeks of 2026 this put more of the chart's next shows in the row, and about as many of Nielsen's.
 */
internal class SambaChart private constructor(private val shows: Map<String, Unit>, private val lead: Double) {

    fun factor(show: MetaPreview): Double =
        if (findTitle(shows, titleKey(show.name), MIN_PARTIAL_WORDS) != null) lead else 1.0

    companion object {
        private const val MIN_PARTIAL_WORDS = 3
        private const val LEAD = 3.0
        private const val FRESH_DAYS = 9L

        /** When a week's chart is skipped, as around holidays, the one before still says a little. */
        private const val LATE_LEAD = 1.5
        private const val LATE_DAYS = 16L

        /** Reads "samba" from the same file as Nielsen's lists. Null without a chart that is recent enough. */
        fun parse(json: String, today: LocalDate): SambaChart? = runCatching {
            JsonParser.parseString(json).asJsonObject.getAsJsonArray("samba")
                .map { it.asJsonObject }
                .map { ChronoUnit.DAYS.between(LocalDate.parse(it["published"].asString), today) to it }
                .filter { (age, _) -> age in 0..LATE_DAYS }
                .minByOrNull { (age, _) -> age }
                ?.let { (age, chart) -> SambaChart(chart.shows(), if (age <= FRESH_DAYS) LEAD else LATE_LEAD) }
        }.getOrNull()

        private fun JsonObject.shows(): Map<String, Unit> =
            getAsJsonArray("shows").associate { titleKey(it.asString) to Unit }
    }
}
