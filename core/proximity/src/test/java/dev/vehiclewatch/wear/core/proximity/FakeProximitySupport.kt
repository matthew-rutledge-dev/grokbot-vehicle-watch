package dev.vehiclewatch.wear.core.proximity

class FakeClock(var nowMs: Long = 1_767_000_000_000L) {
    fun now(): Long = nowMs
    fun advance(deltaMs: Long) {
        nowMs += deltaMs
    }
}

class FakeBleEnvironment(
    var sdkInt: Int = 34,
    var bluetoothScanGranted: Boolean = true,
    var fineLocationGranted: Boolean = true,
    var adapterPresent: Boolean = true,
    var adapterEnabled: Boolean = true,
    var startScanSucceeds: Boolean = true,
) : BleEnvironment {
    var lastMode: BleScanMode? = null
    var startCount: Int = 0
    var stopCount: Int = 0
    var sink: BleScanSink? = null

    override fun sdkInt(): Int = sdkInt
    override fun bluetoothScanGranted(): Boolean = bluetoothScanGranted
    override fun fineLocationGranted(): Boolean = fineLocationGranted
    override fun adapterPresent(): Boolean = adapterPresent
    override fun adapterEnabled(): Boolean = adapterEnabled

    override fun startScan(mode: BleScanMode, callback: BleScanSink): Boolean {
        startCount += 1
        if (!startScanSucceeds) return false
        lastMode = mode
        sink = callback
        return true
    }

    override fun stopScan(callback: BleScanSink) {
        stopCount += 1
        if (sink === callback) {
            sink = null
        }
        lastMode = BleScanMode.STOPPED
    }

    fun emit(
        uuids: List<java.util.UUID>,
        localName: String?,
        rssiDbm: Int,
        timestampEpochMs: Long,
    ) {
        sink?.onAdvertisement(uuids, localName, rssiDbm, timestampEpochMs)
    }
}

class FakeWatchLocationSource(
    var permissionGranted: Boolean = true,
    var fix: WatchFix? = null,
) : WatchLocationSource {
    override fun hasLocationPermission(): Boolean = permissionGranted
    override fun lastKnownFix(): WatchFix? = if (permissionGranted) fix else null
}
