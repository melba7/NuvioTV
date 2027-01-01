package com.nuvio.tv.core.topten

/**
 * How big a streaming service is in the US, used to weigh its Top 10 against the others.
 *
 * @property names how the service is written in catalog names, lower case, "+" written as " plus".
 * @property subscribersMillions US subscribers in millions, null for free services.
 * @property viewingSharePercent share of all US TV viewing, null when Nielsen does not list it.
 * @property movieFactor how much its movies count compared with its shows. Hulu's top movies hardly
 * ever reach Nielsen's movie list, however big the service is.
 * @property showFactor the same for its shows. Apple TV has few subscribers, but its one or two hits
 * reach Nielsen's list more often than that suggests. Most of Prime Video's subscribers have it for the
 * free shipping, and its shows reach the list much less often.
 */
internal data class StreamingServiceSize(
    val id: String,
    val names: List<String>,
    val subscribersMillions: Double?,
    val viewingSharePercent: Double?,
    val movieFactor: Double = 1.0,
    val showFactor: Double = 1.0
)

/**
 * The numbers behind the combined Top 10 rows. Reviewed every quarter; last on 2026-12-22.
 *
 * Subscribers: flixpatrol.com/streaming-services/subscribers/united-states. The Prime Video figure
 * (2023) and the Apple TV figure (2024) are estimates, the newest that are published.
 *
 * Viewing: Nielsen's The Gauge, October 2026. Nielsen gives one figure for Disney+ and Hulu (4.2)
 * and one for HBO Max, Paramount+ and Pluto TV (3.2). Disney's is split by subscribers; the split
 * of the other one is an estimate.
 */
internal object StreamingServiceSizes {
    val all: List<StreamingServiceSize> = listOf(
        StreamingServiceSize("netflix", listOf("netflix"), 87.75, 6.4),
        StreamingServiceSize("prime", listOf("amazon prime video", "prime video", "amazon prime"), 75.0, 3.7, showFactor = 0.5),
        StreamingServiceSize("hulu", listOf("hulu"), 64.1, 2.25, movieFactor = 0.5),
        StreamingServiceSize("hbomax", listOf("hbo max", "max", "hbo"), 63.0, 1.2),
        StreamingServiceSize("paramount", listOf("paramount plus", "paramount"), 59.15, 1.2),
        StreamingServiceSize("disney", listOf("disney plus", "disney"), 55.3, 1.95),
        StreamingServiceSize("peacock", listOf("peacock"), 44.0, 1.5),
        StreamingServiceSize("appletv", listOf("apple tv plus", "apple tv"), 18.0, null, showFactor = 2.5),
        StreamingServiceSize("amc", listOf("amc plus", "amc"), 11.6, null),
        StreamingServiceSize("starz", listOf("starz"), 10.2, null),
        StreamingServiceSize("britbox", listOf("britbox"), 2.6, null),
        StreamingServiceSize("discovery", listOf("discovery plus", "discovery"), 2.6, null),
        StreamingServiceSize("vix", listOf("vix"), 1.5, null),
        StreamingServiceSize("tubi", listOf("tubi tv", "tubi"), null, 1.6),
        StreamingServiceSize("pluto", listOf("pluto tv", "pluto"), null, 0.8)
    )
}
