package dev.vehiclewatch.wear.core.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.vehiclewatch.wear.core.model.GatewayJson
import dev.vehiclewatch.wear.core.model.StatusResponse
import kotlinx.coroutines.flow.first

private val Context.vehicleWatchDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "vehicle_watch_local",
)

/**
 * Preferences DataStore for enrollment metadata, cached status, and last BLE parking fix.
 * Tesla tokens, VINs, and private keys are never written here.
 */
class DataStoreWatchLocalStore(
    private val dataStore: DataStore<Preferences>,
) {
    constructor(context: Context) : this(context.applicationContext.vehicleWatchDataStore)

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
        dataStore.edit { prefs ->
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
        dataStore.edit { prefs ->
            prefs[KEY_CACHED_STATUS] = GatewayJson.encodeToString(StatusResponse.serializer(), status)
        }
    }

    suspend fun readParking(): ParkingFix? {
        val prefs = dataStore.data.first()
        val lat = prefs[KEY_PARKING_LAT] ?: return null
        val lon = prefs[KEY_PARKING_LON] ?: return null
        val recordedAt = prefs[KEY_PARKING_RECORDED_AT] ?: return null
        return ParkingFix(latitude = lat, longitude = lon, recordedAtEpochMs = recordedAt)
    }

    suspend fun writeParking(fix: ParkingFix) {
        dataStore.edit { prefs ->
            prefs[KEY_PARKING_LAT] = fix.latitude
            prefs[KEY_PARKING_LON] = fix.longitude
            prefs[KEY_PARKING_RECORDED_AT] = fix.recordedAtEpochMs
        }
    }

    /** Wipes enrollment, cached status, and parking fallback after revoke or unpair. */
    suspend fun clearEnrollment() {
        dataStore.edit { prefs ->
            prefs.remove(KEY_GATEWAY_BASE_URL)
            prefs.remove(KEY_DEVICE_ID)
            prefs.remove(KEY_VEHICLE_ALIAS)
            prefs.remove(KEY_ENROLLED_AT)
            prefs.remove(KEY_CACHED_STATUS)
            prefs.remove(KEY_PARKING_LAT)
            prefs.remove(KEY_PARKING_LON)
            prefs.remove(KEY_PARKING_RECORDED_AT)
        }
    }

    companion object {
        private val KEY_GATEWAY_BASE_URL = stringPreferencesKey("gateway_base_url")
        private val KEY_DEVICE_ID = stringPreferencesKey("device_id")
        private val KEY_VEHICLE_ALIAS = stringPreferencesKey("vehicle_alias")
        private val KEY_ENROLLED_AT = stringPreferencesKey("enrolled_at")
        private val KEY_CACHED_STATUS = stringPreferencesKey("cached_status_json")
        private val KEY_PARKING_LAT = doublePreferencesKey("parking_lat")
        private val KEY_PARKING_LON = doublePreferencesKey("parking_lon")
        private val KEY_PARKING_RECORDED_AT = longPreferencesKey("parking_recorded_at_epoch_ms")
    }
}

/**
 * Combined watch-local repository used by enrollment, dashboard, and unpair flows.
 */
class WatchLocalRepository(
    private val store: DataStoreWatchLocalStore,
) {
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
        override suspend fun write(status: StatusResponse) {
            store.writeStatus(status)
        }
        override suspend fun clear() {
            store.clearEnrollment()
        }
    }

    val parking: ParkingStore = object : ParkingStore {
        override suspend fun read(): ParkingFix? = store.readParking()
        override suspend fun write(fix: ParkingFix) {
            store.writeParking(fix)
        }
        override suspend fun clear() {
            store.clearEnrollment()
        }
    }

    suspend fun clearEnrollment() {
        store.clearEnrollment()
    }
}
