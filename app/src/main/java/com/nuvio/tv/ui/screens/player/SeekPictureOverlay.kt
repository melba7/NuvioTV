package com.nuvio.tv.ui.screens.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * A little picture of the place that the viewer is about to go to, above that place on the seek bar. While a key is held it
 * changes many times a second, so moving it is only a matter of layout, and changing it one of drawing.
 */
@Composable
internal fun SeekPictureOverlay(
    view: SeekPictureView,
    isBarVisible: Boolean,
    durationMs: () -> Long,
    timeText: (Long) -> String,
    gap: Dp,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = view.isShown && isBarVisible && view.bar != null,
        enter = fadeIn(animationSpec = tween(100)),
        exit = fadeOut(animationSpec = tween(150)),
        modifier = modifier.fillMaxSize(),
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .layout { measurable, constraints ->
                        val card = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
                        layout(constraints.maxWidth, constraints.maxHeight) {
                            val bar = view.bar ?: return@layout
                            val lengthMs = durationMs()
                            val part = if (lengthMs > 0) (view.soughtMs.toFloat() / lengthMs).coerceIn(0f, 1f) else 0f
                            // Along the bar, and never beyond its ends.
                            val farthest = (bar.right - card.width).coerceAtLeast(bar.left)
                            val x = (bar.left + bar.width * part - card.width / 2f).coerceIn(bar.left, farthest)
                            card.place(x.roundToInt(), (bar.top - gap.toPx() - card.height).roundToInt())
                        }
                    }
                    .size(CARD_WIDTH, CARD_HEIGHT)
                    .clip(CARD_SHAPE)
                    .background(Color.Black)
                    .border(1.5.dp, Color.White.copy(alpha = 0.85f), CARD_SHAPE)
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val image = view.bitmap?.asImageBitmap() ?: return@Canvas
                    // Black above and below a wide film, as on the screen.
                    val scale = min(size.width / image.width, size.height / image.height)
                    val shown = IntSize((image.width * scale).roundToInt(), (image.height * scale).roundToInt())
                    drawImage(
                        image = image,
                        dstOffset = IntOffset(((size.width - shown.width) / 2).roundToInt(), ((size.height - shown.height) / 2).roundToInt()),
                        dstSize = shown,
                        filterQuality = FilterQuality.Low,
                    )
                }
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val from = size.height * 0.68f
                    drawRect(
                        brush = Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.75f)), startY = from, endY = size.height),
                        topLeft = Offset(0f, from),
                    )
                }
                SeekPictureTime(view, timeText, Modifier.align(Alignment.BottomCenter).padding(bottom = 6.dp))
            }
        }
    }
}

/** Apart from the rest, as it changes with every step. */
@Composable
private fun SeekPictureTime(view: SeekPictureView, timeText: (Long) -> String, modifier: Modifier) {
    Text(text = timeText(view.soughtMs), style = MaterialTheme.typography.titleSmall, color = Color.White, modifier = modifier)
}

/** Its pictures have twice as many points either way, which is what a TV of 1080 lines shows there. */
private val CARD_WIDTH = 240.dp
private val CARD_HEIGHT = 135.dp
private val CARD_SHAPE = RoundedCornerShape(8.dp)
