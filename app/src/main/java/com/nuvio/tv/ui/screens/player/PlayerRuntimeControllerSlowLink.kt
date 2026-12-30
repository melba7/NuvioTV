package com.nuvio.tv.ui.screens.player

import androidx.media3.common.MimeTypes
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * True while the player waits for the answer of the link it opens. An add-on can need most of a minute to find the video
 * behind a link, and every other request in that time holds it up further.
 */
internal fun PlayerRuntimeController.isWaitingForLink(url: String): Boolean {
    if (url != currentStreamUrl || openedLink?.first == url || _uiState.value.error != null) return false
    // The start of the video can play from the device in the meantime.
    return AwaitedAddress.isAsked(url) ||
        !hasRenderedFirstFrame && !isUsingMpvEngine() && currentStreamMimeType !in ADAPTIVE_TYPES && isReadableInPieces(url)
}

/** Called on a loader thread once the player has opened the video behind a [link]. */
internal fun PlayerRuntimeController.noteOpenedLink(link: String, servedFrom: String) {
    // What it opens from the device does not tell where the link leads.
    val isKnownBetter = servedFrom == link && (AwaitedAddress.isAsked(link) || openedLink?.first == link)
    if (!isKnownBetter) openedLink = link to servedFrom
}

/** Waits until the player has that answer, or no longer waits for it. */
internal suspend fun PlayerRuntimeController.awaitLink(url: String) {
    withTimeoutOrNull(LINK_PATIENCE_MS) { while (isWaitingForLink(url)) delay(LOOK_EVERY_MS) }
}

/** These are opened piece by piece, without a first answer that everything depends on. */
private val ADAPTIVE_TYPES = setOf(MimeTypes.APPLICATION_M3U8, MimeTypes.APPLICATION_MPD, MimeTypes.APPLICATION_SS)
private const val LINK_PATIENCE_MS = 90_000L
private const val LOOK_EVERY_MS = 100L
