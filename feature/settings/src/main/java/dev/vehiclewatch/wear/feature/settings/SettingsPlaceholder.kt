package dev.vehiclewatch.wear.feature.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.wear.compose.material3.Text

/** Gateway URL, units, proximity calibration, and unpair land in later PRs. */
@Composable
fun SettingsPlaceholder(modifier: Modifier = Modifier) {
    Text(
        text = "Settings: not wired yet",
        modifier = modifier.fillMaxWidth(),
    )
}
