package dev.vehiclewatch.wear.core.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.vehiclewatch.wear.core.model.GatewayJson
import dev.vehiclewatch.wear.core.model.StatusResponse
import android.util.Log
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

private val Context.vehicleWatchDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "vehicle_watch_local",
)

/** Consistent local snapshot for tiles and complications. */
data class GlanceSnapshot(
    val enrolled: Boolean,
    val status: StatusResponse?,
    val cachedAtEpochMs: Long? = null,
)

/**
 * Preferences DataStore for enrollment metadata, cached status, last BLE parking fix,
 * and an optional user-saved parking pin.
 * Tesla tokens, VINs, and private keys are never written here.
 */
class DataStoreWatchLocalStore(
    private val dataStore: DataStore<Preferences>,
    private val onGlanceChanged: (suspend () -> Unit)? = null,
) {
    constructor(
        context: Context,
        onGlanceChanged: (suspend () -> Unit)? = null,
    ) : this(context.applicationContext.vehicleWatchDataStore, onGlanceChanged)

    private suspend fun editGlance(transform: (androidx.datastore.preferences.core.MutablePreferences) -> Unit) {
        var changed = false
        dataStore.edit { prefs ->
            val before = GLANCE_KEYS.map { prefs[it] }
            transform(prefs)
            changed = before != GLANCE_KEYS.map { prefs[it] }
        }
        if (changed && onGlanceChanged != null) {
            withContext(NonCancellable) {
                try {
                    onGlanceChanged.invoke()
                } catch (e: Exception) {
                    Log.w("VehicleWatchGlance", "Unable to refresh tile or complication (" + e.javaClass.simpleName + ")")
                }
            }
        }
    }

    suspend fun readGlance(): GlanceSnapshot {
        val prefs = dataStore.data.first()
        val enrolled = prefs[KEY_GATEWAY_BASE_URL] != null &&
            prefs[KEY_DEVICE_ID] != null &&
            prefs[KEY_VEHICLE_ALIAS] != null &&
            prefs[KEY_ENROLLED_AT] != null
        if (!enrolled) return GlanceSnapshot(enrolled = false, status = null)
        val status = prefs[KEY_CACHED_STATUS]?.let { raw ->
            runCatching { GatewayJson.decodeFromString(StatusResponse.serializer(), raw) }.getOrNull()
        }
        return GlanceSnapshot(true, status, prefs[KEY_CACHED_STATUS_AT])
    }

    /** Marks the cached vehicle locked without restoring data that was wiped by unpairing. */
    suspend fun markCachedLocked() {
        editGlance { prefs ->
            val raw = prefs[KEY_CACHED_STATUS]
            if (raw != null && prefs[KEY_DEVICE_ID] != null) {
                val status = runCatching {
                    GatewayJson.decodeFromString(StatusResponse.serializer(), raw)
                }.getOrNull()
                if (status != null) {
                    prefs[KEY_CACHED_STATUS] =
                        GatewayJson.encodeToString(StatusResponse.serializer(), status.copy(locked = true))
                }
            }
        }
    }

    suspend fun readEnrollment(): EnrollmentMetadata? {
        val prefs = dataStore.data.first()
        val baseUrl = prefs[KEY_GATEWAY_BASE_URL] ?: return null
        val deviceId = prefs[KEY_DEVICE_ID] ?: return null
        val vehicleAlias = prefs[KEY_VEHICLE_ALIAS] ?: return null
        val enrolledAt = prefs[KEY_ENROLLED_AT] ?: return null
        return EnrollmentMetadata(
            gatewayBaseUrl = baseUrl,
            deviceId = deviceId,
            vehicleAlias = vehicleAlias,
            enrolledAt = enrolledAt,
        )
    }

    suspend fun saveEnrollment(metadata: EnrollmentMetadata) {
        editGlance { prefs ->
            prefs[KEY_GATEWAY_BASE_URL] = metadata.gatewayBaseUrl
            prefs[KEY_DEVICE_ID] = metadata.deviceId
            prefs[KEY_VEHICLE_ALIAS] = metadata.vehicleAlias
            prefs[KEY_ENROLLED_AT] = metadata.enrolledAt
        }
    }

    suspend fun readStatus(): StatusResponse? {
        val raw = dataStore.data.first()[KEY_CACHED_STATUS] ?: return null
        return runCatching {
            GatewayJson.decodeFromString(StatusResponse.serializer(), raw)
        }.getOrNull()
    }

    suspend fun writeStatus(status: StatusResponse) {
        editGlance { prefs ->
            val previous = prefs[KEY_CACHED_STATUS]?.let { raw ->
                runCatching { GatewayJson.decodeFromString(StatusResponse.serializer(), raw) }.getOrNull()
            }
            // Optimistic command updates rewrite the same snapshot; keep its original age.
            val sameSnapshot = previous != null &&
                previous.updatedAt == status.updatedAt &&
                previous.staleSeconds == status.staleSeconds
            prefs[KEY_CACHED_STATUS] = GatewayJson.encodeToString(StatusResponse.serializer(), status)
            if (!sameSnapshot || prefs[KEY_CACHED_STATUS_AT] == null) {
                prefs[KEY_CACHED_STATUS_AT] = System.currentTimeMillis()
            }
        }
    }

    suspend fun readParking(): ParkingFix? = readParkingKeys(
        latKey = KEY_PARKING_LAT,
        lonKey = KEY_PARKING_LON,
        recordedAtKey = KEY_PARKING_RECORDED_AT,
        source = ParkingSource.BLE_LAST_SEEN,
    )

    suspend fun writeParking(fix: ParkingFix) {
        writeParkingKeys(
            latKey = KEY_PARKING_LAT,
            lonKey = KEY_PARKING_LON,
            recordedAtKey = KEY_PARKING_RECORDED_AT,
            fix = fix,
        )
    }

    suspend fun readUserParkingPin(): ParkingFix? = readParkingKeys(
        latKey = KEY_USER_PARKING_LAT,
        lonKey = KEY_USER_PARKING_LON,
        recordedAtKey = KEY_USER_PARKING_RECORDED_AT,
        source = ParkingSource.USER_PIN,
    )

    suspend fun writeUserParkingPin(fix: ParkingFix) {
        writeParkingKeys(
            latKey = KEY_USER_PARKING_LAT,
            lonKey = KEY_USER_PARKING_LON,
            recordedAtKey = KEY_USER_PARKING_RECORDED_AT,
            fix = fix,
        )
    }

    suspend fun clearUserParkingPin() {
        dataStore.edit { prefs ->
            prefs.remove(KEY_USER_PARKING_LAT)
            prefs.remove(KEY_USER_PARKING_LON)
            prefs.remove(KEY_USER_PARKING_RECORDED_AT)
        }
    }

    suspend fun readPreferences(): WatchPreferenceSnapshot {
        val prefs = dataStore.data.first()
        return WatchPreferenceSnapshot(
            confirmGuardMode = prefs[KEY_CONFIRM_GUARD_MODE]
                ?.let { runCatching { ConfirmGuardMode.valueOf(it) }.getOrNull() }
                ?: ConfirmGuardMode.HOLD_TO_CONFIRM,
            ttsConfirmationsEnabled = prefs[KEY_TTS_CONFIRMATIONS] ?: true,
            proximityOverride = prefs[KEY_PROXIMITY_OVERRIDE]
                ?.let { runCatching { ProximityOverride.valueOf(it) }.getOrNull() }
                ?: ProximityOverride.AUTO,
        )
    }

    suspend fun writeConfirmGuardMode(mode: ConfirmGuardMode) {
        dataStore.edit { prefs -> prefs[KEY_CONFIRM_GUARD_MODE] = mode.name }
    }

    suspend fun writeTtsConfirmationsEnabled(enabled: Boolean) {
        dataStore.edit { prefs -> prefs[KEY_TTS_CONFIRMATIONS] = enabled }
    }

    suspend fun writeProximityOverride(override: ProximityOverride) {
        dataStore.edit { prefs -> prefs[KEY_PROXIMITY_OVERRIDE] = override.name }
    }

    /** Wipes enrollment, cached status, and parking fallback after revoke or unpair. */
    suspend fun clearEnrollment() {
        editGlance { prefs ->
            prefs.remove(KEY_GATEWAY_BASE_URL)
            prefs.remove(KEY_DEVICE_ID)
            prefs.remove(KEY_VEHICLE_ALIAS)
            prefs.remove(KEY_ENROLLED_AT)
            prefs.remove(KEY_CACHED_STATUS)
            prefs.remove(KEY_CACHED_STATUS_AT)
            prefs.remove(KEY_PARKING_LAT)
            prefs.remove(KEY_PARKING_LON)
            prefs.remove(KEY_PARKING_RECORDED_AT)
            prefs.remove(KEY_USER_PARKING_LAT)
            prefs.remove(KEY_USER_PARKING_LON)
            prefs.remove(KEY_USER_PARKING_RECORDED_AT)
        }
    }

    private suspend fun readParkingKeys(
        latKey: Preferences.Key<Double>,
        lonKey: Preferences.Key<Double>,
        recordedAtKey: Preferences.Key<Long>,
        source: ParkingSource,
    ): ParkingFix? {
        val prefs = dataStore.data.first()
        val lat = prefs[latKey] ?: return null
        val lon = prefs[lonKey] ?: return null
        val recordedAt = prefs[recordedAtKey] ?: return null
        return ParkingFix(
            latitude = lat,
            longitude = lon,
            recordedAtEpochMs = recordedAt,
            source = source,
        )
    }

    private suspend fun writeParkingKeys(
        latKey: Preferences.Key<Double>,
        lonKey: Preferences.Key<Double>,
        recordedAtKey: Preferences.Key<Long>,
        fix: ParkingFix,
    ) {
        dataStore.edit { prefs ->
            prefs[latKey] = fix.latitude
            prefs[lonKey] = fix.longitude
            prefs[recordedAtKey] = fix.recordedAtEpochMs
        }
    }

    companion object {
        private val KEY_GATEWAY_BASE_URL = stringPreferencesKey("gateway_base_url")
        private val KEY_DEVICE_ID = stringPreferencesKey("device_id")
        private val KEY_VEHICLE_ALIAS = stringPreferencesKey("vehicle_alias")
        private val KEY_ENROLLED_AT = stringPreferencesKey("enrolled_at")
        private val KEY_CACHED_STATUS = stringPreferencesKey("cached_status_json")
        private val KEY_CACHED_STATUS_AT = longPreferencesKey("cached_status_at_epoch_ms")
        private val GLANCE_KEYS: List<Preferences.Key<*>> = listOf(
            KEY_GATEWAY_BASE_URL, KEY_DEVICE_ID, KEY_VEHICLE_ALIAS, KEY_ENROLLED_AT, KEY_CACHED_STATUS,
        )
        private val KEY_PARKING_LAT = doublePreferencesKey("parking_lat")
        private val KEY_PARKING_LON = doublePreferencesKey("parking_lon")
        private val KEY_PARKING_RECORDED_AT = longPreferencesKey("parking_recorded_at_epoch_ms")
        private val KEY_USER_PARKING_LAT = doublePreferencesKey("user_parking_lat")
        private val KEY_USER_PARKING_LON = doublePreferencesKey("user_parking_lon")
        private val KEY_USER_PARKING_RECORDED_AT = longPreferencesKey("user_parking_recorded_at_epoch_ms")
        private val KEY_CONFIRM_GUARD_MODE = stringPreferencesKey("confirm_guard_mode")
        private val KEY_TTS_CONFIRMATIONS = booleanPreferencesKey("tts_confirmations_enabled")
        private val KEY_PROXIMITY_OVERRIDE = stringPreferencesKey("proximity_override")
    }
}

/**
 * Combined watch-local repository used by enrollment, dashboard, and unpair flows.
 */
class WatchLocalRepository(
    private val store: DataStoreWatchLocalStore,
) {
    suspend fun readGlance(): GlanceSnapshot = store.readGlance()

    suspend fun markCachedLocked() = store.markCachedLocked()

    val enrollment: EnrollmentStore = object : EnrollmentStore {
        override suspend fun read(): EnrollmentMetadata? = store.readEnrollment()
        override suspend fun saveEnrollment(metadata: EnrollmentMetadata) {
            store.saveEnrollment(metadata)
        }
        override suspend fun clear() {
            store.clearEnrollment()
        }
    }

    val status: StatusCache = object : StatusCache {
        override suspend fun read(): StatusResponse? = store.readStatus()
        override suspend fun readCachedAtEpochMs(): Long? = store.readGlance().cachedAtEpochMs
        override suspend fun write(status: StatusResponse) {
            store.writeStatus(status)
        }
        override suspend fun clear() {
            store.clearEnrollment()
        }
    }

    val preferences: WatchPreferences = object : WatchPreferences {
        override suspend fun read(): WatchPreferenceSnapshot = store.readPreferences()
        override suspend fun writeConfirmGuardMode(mode: ConfirmGuardMode) {
            store.writeConfirmGuardMode(mode)
        }
        override suspend fun writeTtsConfirmationsEnabled(enabled: Boolean) {
            store.writeTtsConfirmationsEnabled(enabled)
        }
        override suspend fun writeProximityOverride(override: ProximityOverride) {
            store.writeProximityOverride(override)
        }
    }

    val parking: ParkingStore = object : ParkingStore {
        override suspend fun read(): ParkingFix? = store.readParking()
        override suspend fun write(fix: ParkingFix) {
            store.writeParking(fix)
        }
        override suspend fun readUserPin(): ParkingFix? = store.readUserParkingPin()
        override suspend fun writeUserPin(fix: ParkingFix) {
            store.writeUserParkingPin(fix)
        }
        override suspend fun clearUserPin() {
            store.clearUserParkingPin()
        }
        override suspend fun clear() {
            store.clearEnrollment()
        }
    }

    suspend fun clearEnrollment() {
        store.clearEnrollment()
    }
}
