package dev.vehiclewatch.wear

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import dev.vehiclewatch.wear.ui.VehicleWatchApp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            VehicleWatchApp(
                defaultGatewayBaseUrl = BuildConfig.DEFAULT_GATEWAY_BASE_URL,
            )
        }
    }
}
