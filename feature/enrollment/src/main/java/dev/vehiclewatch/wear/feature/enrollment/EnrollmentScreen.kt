package dev.vehiclewatch.wear.feature.enrollment

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text

@Composable
fun EnrollmentScreen(
    viewModel: EnrollmentViewModel,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val scrollState = rememberTransformingLazyColumnState()
    ScreenScaffold(scrollState = scrollState, modifier = modifier) { contentPadding ->
        TransformingLazyColumn(
            state = scrollState,
            contentPadding = contentPadding,
        ) {
            item {
                ListHeader(modifier = Modifier.fillMaxWidth()) {
                    Text("Pair watch", textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                }
            }
            if (state.wristLockMissing) {
                item {
                    Text(
                        text = EnrollmentViewModel.WRIST_LOCK_MESSAGE,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                item {
                    Button(onClick = viewModel::recheckWristLock, modifier = Modifier.fillMaxWidth()) {
                        Text("Re-check lock")
                    }
                }
            } else {
                if (state.revokedNotice) {
                    item {
                        Text(
                            text = EnrollmentViewModel.REVOKED_MESSAGE,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                item { FieldLabel("Gateway URL") }
                item {
                    WearTextField(
                        value = state.gatewayUrl,
                        onValueChange = viewModel::onGatewayUrlChanged,
                    )
                }
                item { FieldLabel("Pairing code") }
                item {
                    WearTextField(
                        value = state.pairingCode,
                        onValueChange = viewModel::onPairingCodeChanged,
                    )
                }
                item { FieldLabel("Device label") }
                item {
                    WearTextField(
                        value = state.deviceLabel,
                        onValueChange = viewModel::onDeviceLabelChanged,
                    )
                }
                state.errorMessage?.let { message ->
                    item {
                        Text(text = message, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                    }
                }
                item {
                    Button(
                        onClick = viewModel::enroll,
                        enabled = !state.inProgress,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(if (state.inProgress) "Pairing…" else "Pair")
                    }
                }
            }
        }
    }
}

@Composable
private fun FieldLabel(text: String) {
    Text(text = text, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
}

@Composable
private fun WearTextField(
    value: String,
    onValueChange: (String) -> Unit,
) {
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        textStyle = TextStyle(
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center,
        ),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        modifier = Modifier.fillMaxWidth(),
    )
}
