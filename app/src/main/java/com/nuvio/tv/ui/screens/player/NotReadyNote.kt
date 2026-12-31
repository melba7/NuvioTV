package com.nuvio.tv.ui.screens.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R

/** Tells the viewer, over the clip that asks to wait and over the loading screen behind it, what is going on and what they can do. */
@Composable
internal fun NotReadyNote(notReady: NotReady?, isVisible: Boolean, modifier: Modifier = Modifier) {
    AnimatedVisibility(visible = isVisible, enter = fadeIn(tween(200)), exit = fadeOut(tween(120)), modifier = modifier) {
        Box(
            Modifier
                .widthIn(max = 640.dp)
                .background(Color.Black.copy(alpha = 0.82f), RoundedCornerShape(20.dp))
                .padding(horizontal = 22.dp, vertical = 12.dp)
        ) {
            Text(
                text = stringResource(if (notReady == NotReady.GAVE_UP) R.string.player_not_ready_gave_up else R.string.player_not_ready_waiting),
                style = MaterialTheme.typography.bodyLarge,
                color = Color.White,
                textAlign = TextAlign.Center,
            )
        }
    }
}
