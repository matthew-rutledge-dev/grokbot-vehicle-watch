package dev.vehiclewatch.wear.core.proximity

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class BleScanMode {
    STOPPED,
    LOW_LATENCY_BURST,
    LOW_POWER,
}

data class BleScannerStatus(
    val readiness: BleScanReadiness,
    val mode: BleScanMode,
    val scanning: Boolean,
)

/**
 * Environment abstraction so unit tests can deny permission or disable the adapter
 * without touching a real Bluetooth stack.
 */
interface BleEnvironment {
    fun sdkInt(): Int
    fun bluetoothScanGranted(): Boolean
    fun fineLocationGranted(): Boolean
    fun adapterPresent(): Boolean
    fun adapterEnabled(): Boolean
    fun startScan(mode: BleScanMode, callback: BleScanSink): Boolean
    fun stopScan(callback: BleScanSink)
}

fun interface BleScanSink {
    fun onAdvertisement(
        serviceUuids: List<java.util.UUID>,
        localName: String?,
        rssiDbm: Int,
        timestampEpochMs: Long,
    )
}

/**
 * Passive Tesla BLE advertisement scanner. Never opens a GATT connection or pairs.
 * Foreground entry uses a short [BleScanMode.LOW_LATENCY_BURST], then drops to
 * [BleScanMode.LOW_POWER] while the app stays active, and stops when backgrounded.
 */
class TeslaBleProximityScanner(
    private val environment: BleEnvironment,
    private val clock: () -> Long,
    private val scope: CoroutineScope,
    private val namePrefixes: List<String> = TeslaBleAdvertisementFilter.DEFAULT_NAME_PREFIXES,
    private val burstDurationMs: Long = 9_000L,
    private val onSighting: (BleSighting) -> Unit,
) {
    private val mutableStatus = MutableStateFlow(
        BleScannerStatus(BleScanReadiness.ADAPTER_MISSING, BleScanMode.STOPPED, scanning = false),
    )
    val status: StateFlow<BleScannerStatus> = mutableStatus.asStateFlow()

    private var burstJob: Job? = null
    private var started = false

    private val sink = BleScanSink { serviceUuids, localName, rssiDbm, timestampEpochMs ->
        if (TeslaBleAdvertisementFilter.matches(serviceUuids, localName, namePrefixes)) {
            onSighting(
                BleSighting(
                    rssiDbm = rssiDbm,
                    timestampEpochMs = timestampEpochMs,
                    localName = localName,
                ),
            )
        }
    }

    fun currentReadiness(): BleScanReadiness = BleScanReadinessChecker.evaluate(
        sdkInt = environment.sdkInt(),
        bluetoothScanGranted = environment.bluetoothScanGranted(),
        fineLocationGranted = environment.fineLocationGranted(),
        adapterPresent = environment.adapterPresent(),
        adapterEnabled = environment.adapterEnabled(),
    )

    fun onForeground() {
        start(burst = true)
    }

    fun onBackground() {
        stop()
    }

    fun start(burst: Boolean = true) {
        val readiness = currentReadiness()
        if (readiness != BleScanReadiness.READY) {
            stopInternal()
            mutableStatus.value = BleScannerStatus(readiness, BleScanMode.STOPPED, scanning = false)
            return
        }
        started = true
        val mode = if (burst) BleScanMode.LOW_LATENCY_BURST else BleScanMode.LOW_POWER
        val startedScan = runCatching { environment.startScan(mode, sink) }
            .onFailure { BleScanLog.warn("start", it) }
            .getOrDefault(false)
        if (!startedScan) {
            started = false
            mutableStatus.value = BleScannerStatus(
                BleScanReadiness.ADAPTER_OFF,
                BleScanMode.STOPPED,
                scanning = false,
            )
            return
        }
        mutableStatus.value = BleScannerStatus(BleScanReadiness.READY, mode, scanning = true)
        burstJob?.cancel()
        if (burst) {
            burstJob = scope.launch {
                delay(burstDurationMs)
                if (started) {
                    switchToLowPower()
                }
            }
        }
    }

    fun stop() {
        stopInternal()
        mutableStatus.value = BleScannerStatus(currentReadiness(), BleScanMode.STOPPED, scanning = false)
    }

    private fun switchToLowPower() {
        runCatching { environment.stopScan(sink) }
            .onFailure { BleScanLog.warn("stop", it) }
        val startedScan = runCatching { environment.startScan(BleScanMode.LOW_POWER, sink) }
            .onFailure { BleScanLog.warn("start", it) }
            .getOrDefault(false)
        mutableStatus.value = if (startedScan) {
            BleScannerStatus(BleScanReadiness.READY, BleScanMode.LOW_POWER, scanning = true)
        } else {
            started = false
            BleScannerStatus(currentReadiness(), BleScanMode.STOPPED, scanning = false)
        }
    }

    private fun stopInternal() {
        started = false
        burstJob?.cancel()
        burstJob = null
        runCatching { environment.stopScan(sink) }
            .onFailure { BleScanLog.warn("stop", it) }
    }
}

class AndroidBleEnvironment(
    context: Context,
    private val clock: () -> Long = { System.currentTimeMillis() },
) : BleEnvironment {
    private val appContext = context.applicationContext
    private val bluetoothManager = appContext.getSystemService(BluetoothManager::class.java)
    private var activeCallback: ScanCallback? = null
    private var activeSink: BleScanSink? = null

    override fun sdkInt(): Int = Build.VERSION.SDK_INT

    override fun bluetoothScanGranted(): Boolean =
        hasPermission(BlePermissions.BLUETOOTH_SCAN)

    override fun fineLocationGranted(): Boolean =
        hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)

    override fun adapterPresent(): Boolean = bluetoothManager?.adapter != null

    override fun adapterEnabled(): Boolean = bluetoothManager?.adapter?.isEnabled == true

    @SuppressLint("MissingPermission")
    override fun startScan(mode: BleScanMode, callback: BleScanSink): Boolean {
        val adapter = bluetoothManager?.adapter ?: return false
        if (!adapter.isEnabled) return false
        val scanner = adapter.bluetoothLeScanner ?: return false
        stopScan(callback)
        val scanCallback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                dispatch(result, callback)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach { dispatch(it, callback) }
            }
        }
        val settings = ScanSettings.Builder()
            .setScanMode(
                if (mode == BleScanMode.LOW_LATENCY_BURST) {
                    ScanSettings.SCAN_MODE_LOW_LATENCY
                } else {
                    ScanSettings.SCAN_MODE_LOW_POWER
                },
            )
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build()
        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(TeslaBleAdvertisementFilter.SERVICE_UUID))
            .build()
        return try {
            scanner.startScan(listOf(filter), settings, scanCallback)
            activeCallback = scanCallback
            activeSink = callback
            true
        } catch (e: SecurityException) {
            BleScanLog.warn("start", e)
            false
        } catch (e: IllegalStateException) {
            BleScanLog.warn("start", e)
            false
        }
    }

    @SuppressLint("MissingPermission")
    override fun stopScan(callback: BleScanSink) {
        val scanner = bluetoothManager?.adapter?.bluetoothLeScanner
        val scanCallback = activeCallback
        if (scanner != null && scanCallback != null && (activeSink == null || activeSink === callback)) {
            try {
                scanner.stopScan(scanCallback)
            } catch (e: SecurityException) {
                // Permission revoked while scanning; treat as stopped.
                BleScanLog.warn("stop", e)
            } catch (e: IllegalStateException) {
                // Adapter already off.
                BleScanLog.warn("stop", e)
            }
        }
        if (activeSink === callback || callback === activeSink) {
            activeCallback = null
            activeSink = null
        } else if (activeSink == null) {
            activeCallback = null
        }
    }

    private fun dispatch(result: ScanResult, sink: BleScanSink) {
        val record = result.scanRecord
        val uuids = record?.serviceUuids?.map { it.uuid }.orEmpty()
        // Use the advertisement local name only. Device cache lookups can require
        // BLUETOOTH_CONNECT, which this passive scanner does not request.
        val name = record?.deviceName
        sink.onAdvertisement(uuids, name, result.rssi, clock())
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(appContext, permission) == PackageManager.PERMISSION_GRANTED
}
