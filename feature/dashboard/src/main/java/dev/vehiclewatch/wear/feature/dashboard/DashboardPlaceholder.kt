package dev.vehiclewatch.wear.feature.dashboard

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.wear.compose.material3.Text

/** Context-aware home, status, and guarded commands land in the dashboard-guards PR. */
@Composable
fun DashboardPlaceholder(modifier: Modifier = Modifier) {
    Text(
        text = "Dashboard: not wired yet",
        modifier = modifier.fillMaxWidth(),
    )
}
