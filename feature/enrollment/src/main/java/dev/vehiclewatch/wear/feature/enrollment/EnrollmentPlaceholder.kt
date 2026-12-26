package dev.vehiclewatch.wear.feature.enrollment

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.wear.compose.material3.Text

/** Pairing UI lands in the network-enrollment PR. */
@Composable
fun EnrollmentPlaceholder(modifier: Modifier = Modifier) {
    Text(
        text = "Enrollment: not wired yet",
        modifier = modifier.fillMaxWidth(),
    )
}
