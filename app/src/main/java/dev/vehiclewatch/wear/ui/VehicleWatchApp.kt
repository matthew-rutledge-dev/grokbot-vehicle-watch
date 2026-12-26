package dev.vehiclewatch.wear.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import dev.vehiclewatch.wear.feature.dashboard.DashboardPlaceholder
import dev.vehiclewatch.wear.feature.enrollment.EnrollmentPlaceholder
import dev.vehiclewatch.wear.feature.settings.SettingsPlaceholder
import dev.vehiclewatch.wear.feature.voice.VoicePlaceholder

@Composable
fun VehicleWatchApp(
    defaultGatewayBaseUrl: String,
    modifier: Modifier = Modifier,
) {
    MaterialTheme {
        AppScaffold(modifier = modifier.fillMaxSize()) {
            val scrollState = rememberTransformingLazyColumnState()
            ScreenScaffold(scrollState = scrollState) { contentPadding ->
                TransformingLazyColumn(
                    state = scrollState,
                    contentPadding = contentPadding,
                ) {
                    item {
                        ListHeader(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = "VehicleWatch",
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                    item {
                        Text(
                            text = "Scaffold build. Gateway: $defaultGatewayBaseUrl",
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    item { EnrollmentPlaceholder() }
                    item { DashboardPlaceholder() }
                    item { VoicePlaceholder() }
                    item { SettingsPlaceholder() }
                }
            }
        }
    }
}
