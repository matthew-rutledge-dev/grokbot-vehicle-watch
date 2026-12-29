package dev.vehiclewatch.wear.glance

import android.content.ComponentName
import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.wear.tiles.TileService
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceUpdateRequester
import dev.vehiclewatch.wear.BuildConfig
import dev.vehiclewatch.wear.VehicleWatchContainer
import dev.vehiclewatch.wear.core.data.DataStoreWatchLocalStore
import dev.vehiclewatch.wear.core.data.GlanceSnapshot
import dev.vehiclewatch.wear.core.data.WatchLocalRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

object GlanceUpdater {
    private const val TAG = "VehicleWatchGlance"

    suspend fun requestTiles(context: Context) = withContext(Dispatchers.IO) {
        try {
            TileService.getUpdater(context.applicationContext)
                .requestUpdate(VehicleWatchTileService::class.java)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Unable to refresh tile (" + e.javaClass.simpleName + ")")
        }
    }

    suspend fun requestUpdate(context: Context) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        requestTiles(app)
        try {
            ComplicationDataSourceUpdateRequester.create(
                app,
                ComponentName(app, VehicleWatchComplicationService::class.java),
            ).requestUpdateAll()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Unable to refresh complication (" + e.javaClass.simpleName + ")")
        }
    }

    /** Local-only read. Never contacts the gateway or wakes the car. */
    suspend fun read(context: Context): GlanceSnapshot = withContext(Dispatchers.IO) {
        try {
            WatchLocalRepository(DataStoreWatchLocalStore(context.applicationContext)).readGlance()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Unable to read cached status (" + e.javaClass.simpleName + ")")
            GlanceSnapshot(enrolled = false, status = null)
        }
    }
}

/** Process-scoped work so a lock command continues if the system unbinds the tile service. */
internal object TileLockRunner {
    private const val TAG = "VehicleWatchGlance"
    private const val FEEDBACK_MILLIS = 60_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val busy = AtomicBoolean(false)

    @Volatile private var feedback: String? = null
    @Volatile private var feedbackAt: Long = 0L

    fun feedback(): String? {
        if (busy.get()) return "Locking…"
        val value = feedback ?: return null
        return if (SystemClock.elapsedRealtime() - feedbackAt < FEEDBACK_MILLIS) value else null
    }

    fun start(context: Context, clickId: String) {
        val app = context.applicationContext
        scope.launch {
            val containerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                // Don't build signing or network components for an unenrolled watch.
                if (!GlanceUpdater.read(app).enrolled) return@launch
                val container = VehicleWatchContainer(
                    context = app,
                    defaultGatewayBaseUrl = BuildConfig.DEFAULT_GATEWAY_BASE_URL,
                    scope = containerScope,
                )
                val controller = TileLockController(
                    isEnrolled = { container.localRepository.enrollment.read() != null },
                    execute = { action -> container.commandExecutor.execute(action) },
                    markCachedLocked = { container.localRepository.markCachedLocked() },
                    refreshGlance = { GlanceUpdater.requestUpdate(app) },
                    busy = busy,
                )
                val result = controller.handle(clickId)
                feedback = result
                feedbackAt = SystemClock.elapsedRealtime()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Tile lock failed (" + e.javaClass.simpleName + ")")
                feedback = "Lock failed; open app"
                feedbackAt = SystemClock.elapsedRealtime()
            } finally {
                containerScope.cancel()
                GlanceUpdater.requestUpdate(app)
            }
        }
    }
}
