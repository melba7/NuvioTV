package com.nuvio.tv.ui.screens.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import kotlin.math.roundToInt

/** A little picture of the place that the viewer is about to go to, above that place on the seek bar. */
@Composable
internal fun SeekPictureOverlay(
    view: SeekPictureView,
    isBarVisible: Boolean,
    durationMs: () -> Long,
    timeText: (Long) -> String,
    gap: Dp,
    modifier: Modifier = Modifier,
) {
    val now = view.shown.takeIf { isBarVisible && view.bar != null }
    // Stays the same while it fades out.
    var last by remember { mutableStateOf<SeekPictureView.Shown?>(null) }
    if (now != null && now !== last) last = now
    AnimatedVisibility(
        visible = now != null,
        enter = fadeIn(animationSpec = tween(100)),
        exit = fadeOut(animationSpec = tween(150)),
        modifier = modifier.fillMaxSize(),
    ) {
        val shown = last ?: return@AnimatedVisibility
        val image = remember(shown.bitmap) { shown.bitmap.asImageBitmap() }
        Box(modifier = Modifier.fillMaxSize()) {
            Box(
                contentAlignment = Alignment.BottomCenter,
                modifier = Modifier
                    .layout { measurable, constraints ->
                        val picture = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
                        layout(constraints.maxWidth, constraints.maxHeight) {
                            val bar = view.bar ?: return@layout
                            val lengthMs = durationMs()
                            val part = if (lengthMs > 0) (shown.soughtMs.toFloat() / lengthMs).coerceIn(0f, 1f) else 0f
                            // Along the bar, and never beyond its ends.
                            val farthest = (bar.right - picture.width).coerceAtLeast(bar.left)
                            val x = (bar.left + bar.width * part - picture.width / 2f).coerceIn(bar.left, farthest)
                            picture.place(x.roundToInt(), (bar.top - gap.toPx() - picture.height).roundToInt())
                        }
                    }
                    .width(200.dp)
                    .aspectRatio((image.width.toFloat() / image.height).coerceIn(1f, 2.4f))
                    .clip(PICTURE_SHAPE)
                    .background(Color.Black)
                    .border(1.5.dp, Color.White.copy(alpha = 0.85f), PICTURE_SHAPE)
            ) {
                Image(bitmap = image, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                Text(
                    text = timeText(shown.soughtMs),
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.White,
                    modifier = Modifier
                        .padding(bottom = 6.dp)
                        .background(Color.Black.copy(alpha = 0.7f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 6.dp, vertical = 1.dp)
                )
            }
        }
    }
}

private val PICTURE_SHAPE = RoundedCornerShape(8.dp)
