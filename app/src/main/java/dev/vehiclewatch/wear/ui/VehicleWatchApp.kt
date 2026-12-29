package dev.vehiclewatch.wear.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import androidx.wear.compose.navigation.SwipeDismissableNavHost
import androidx.wear.compose.navigation.composable
import androidx.wear.compose.navigation.rememberSwipeDismissableNavController
import dev.vehiclewatch.wear.VehicleWatchContainer
import dev.vehiclewatch.wear.feature.dashboard.DashboardScreen
import dev.vehiclewatch.wear.feature.enrollment.EnrollmentScreen
import dev.vehiclewatch.wear.feature.settings.SettingsScreen
import dev.vehiclewatch.wear.feature.voice.VoiceScreen

private val SplashBackground = Color(0xFF1B4D3E)
private val SplashForeground = Color(0xFFE8F5E9)

private object Routes {
    const val ENROLLMENT = "enrollment"
    const val DASHBOARD = "dashboard"
    const val VOICE = "voice"
    const val SETTINGS = "settings"
}

@Composable
fun VehicleWatchApp(
    container: VehicleWatchContainer,
    audioPermissionGranted: () -> Boolean,
    onRequestAudioPermission: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // null until the stored enrollment has been read off the main thread.
    val enrolled by container.enrolled.collectAsStateWithLifecycle()
    val startEnrolled = enrolled
    if (startEnrolled == null) {
        MaterialTheme {
            AppScaffold(modifier = modifier.fillMaxSize()) {
                LaunchLoading()
            }
        }
        return
    }

    VehicleWatchNavHost(
        container = container,
        startEnrolled = startEnrolled,
        audioPermissionGranted = audioPermissionGranted,
        onRequestAudioPermission = onRequestAudioPermission,
        modifier = modifier,
    )
}

@Composable
private fun LaunchLoading() {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(SplashBackground),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator()
            Spacer(modifier = Modifier.height(8.dp))
            Text(text = "Loading…", color = SplashForeground)
        }
    }
}

@Composable
private fun VehicleWatchNavHost(
    container: VehicleWatchContainer,
    startEnrolled: Boolean,
    audioPermissionGranted: () -> Boolean,
    onRequestAudioPermission: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val navController = rememberSwipeDismissableNavController()
    var revokedNotice by remember { mutableStateOf(false) }
    val start = if (startEnrolled) Routes.DASHBOARD else Routes.ENROLLMENT

    MaterialTheme {
        AppScaffold(modifier = modifier.fillMaxSize()) {
            SwipeDismissableNavHost(
                navController = navController,
                startDestination = start,
            ) {
                composable(Routes.ENROLLMENT) {
                    val viewModel = remember(revokedNotice) {
                        container.enrollmentViewModel(revokedNotice)
                    }
                    val state by viewModel.state.collectAsStateWithLifecycle()
                    EnrollmentScreen(viewModel = viewModel)
                    LaunchedEffect(state.enrolled) {
                        if (state.enrolled) {
                            container.setEnrolled(true)
                            revokedNotice = false
                            navController.navigate(Routes.DASHBOARD) {
                                popUpTo(Routes.ENROLLMENT) { inclusive = true }
                            }
                        }
                    }
                }
                composable(Routes.DASHBOARD) {
                    val viewModel = remember { container.dashboardViewModel() }
                    val state by viewModel.state.collectAsStateWithLifecycle()
                    DashboardScreen(
                        viewModel = viewModel,
                        onOpenVoice = { navController.navigate(Routes.VOICE) },
                        onOpenSettings = { navController.navigate(Routes.SETTINGS) },
                    )
                    LaunchedEffect(state.revoked) {
                        if (state.revoked) {
                            container.setEnrolled(false)
                            revokedNotice = true
                            navController.navigate(Routes.ENROLLMENT) {
                                popUpTo(Routes.DASHBOARD) { inclusive = true }
                            }
                        }
                    }
                }
                composable(Routes.VOICE) {
                    val viewModel = remember {
                        container.voiceViewModel(audioPermissionGranted)
                    }
                    val state by viewModel.state.collectAsStateWithLifecycle()
                    VoiceScreen(
                        viewModel = viewModel,
                        onRequestAudioPermission = onRequestAudioPermission,
                    )
                    LaunchedEffect(state.revoked) {
                        if (state.revoked) {
                            container.setEnrolled(false)
                            revokedNotice = true
                            navController.navigate(Routes.ENROLLMENT) {
                                popUpTo(Routes.DASHBOARD) { inclusive = true }
                            }
                        }
                    }
                }
                composable(Routes.SETTINGS) {
                    val viewModel = remember { container.settingsViewModel() }
                    val state by viewModel.state.collectAsStateWithLifecycle()
                    SettingsScreen(viewModel = viewModel)
                    LaunchedEffect(state.unenrolled) {
                        if (state.unenrolled) {
                            container.setEnrolled(false)
                            revokedNotice = false
                            navController.navigate(Routes.ENROLLMENT) {
                                popUpTo(Routes.DASHBOARD) { inclusive = true }
                            }
                        }
                    }
                }
            }
        }
    }
}
