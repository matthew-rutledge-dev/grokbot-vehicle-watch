package dev.vehiclewatch.wear

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.lifecycleScope
import dev.vehiclewatch.wear.ui.VehicleWatchApp

class MainActivity : ComponentActivity() {
    private lateinit var container: VehicleWatchContainer

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        // Denied BLE, location, or microphone permissions fall back safely in each feature.
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Must be called before super.onCreate so the green splash (launcher glyph) is shown
        // from the first frame instead of a blank window while the app starts.
        installSplashScreen()
        val createdAtMs = android.os.SystemClock.uptimeMillis()
        super.onCreate(savedInstanceState)
        container = VehicleWatchContainer(
            context = applicationContext,
            defaultGatewayBaseUrl = BuildConfig.DEFAULT_GATEWAY_BASE_URL,
            scope = lifecycleScope,
        )
        // Permission prompts are deferred until after the first frame so they never delay launch.
        window.decorView.post { requestRuntimePermissions() }
        setContent {
            VehicleWatchApp(
                container = container,
                audioPermissionGranted = { granted(Manifest.permission.RECORD_AUDIO) },
                onRequestAudioPermission = {
                    permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                },
            )
        }
        android.util.Log.i(
            "VehicleWatch",
            "startup_activity_created elapsed_ms=" + (android.os.SystemClock.uptimeMillis() - createdAtMs),
        )
    }

    override fun onStart() {
        super.onStart()
        container.proximityMonitor.start()
    }

    override fun onStop() {
        container.proximityMonitor.stop()
        super.onStop()
    }

    private fun requestRuntimePermissions() {
        val needed = buildList {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 31) {
                add(Manifest.permission.BLUETOOTH_SCAN)
            }
        }.filterNot(::granted)
        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
}
