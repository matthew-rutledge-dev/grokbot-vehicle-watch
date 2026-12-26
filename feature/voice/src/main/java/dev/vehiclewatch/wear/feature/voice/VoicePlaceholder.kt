package dev.vehiclewatch.wear.feature.voice

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.wear.compose.material3.Text

/** Tap-to-speak and spoken confirmations land in the voice PR. */
@Composable
fun VoicePlaceholder(modifier: Modifier = Modifier) {
    Text(
        text = "Voice: not wired yet",
        modifier = modifier.fillMaxWidth(),
    )
}
