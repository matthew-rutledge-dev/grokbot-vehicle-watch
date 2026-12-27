package dev.vehiclewatch.wear.core.proximity

import java.util.UUID

/**
 * Passive Tesla advertisement matcher. Primary key is the vehicle BLE service UUID.
 * An optional local-name prefix (`S` / `Tesla`) is applied only when a name is present.
 * This filter never opens a GATT connection.
 */
object TeslaBleAdvertisementFilter {
    const val SERVICE_UUID_STRING = "00000211-b2d1-43f0-9b88-960cebf8b91e"
    val SERVICE_UUID: UUID = UUID.fromString(SERVICE_UUID_STRING)
    val DEFAULT_NAME_PREFIXES: List<String> = listOf("S", "Tesla")

    fun matches(
        serviceUuids: Collection<UUID>,
        localName: String? = null,
        namePrefixes: Collection<String> = DEFAULT_NAME_PREFIXES,
        requireNamePrefixWhenPresent: Boolean = true,
    ): Boolean {
        if (serviceUuids.none { it == SERVICE_UUID }) {
            return false
        }
        if (!requireNamePrefixWhenPresent || localName.isNullOrBlank() || namePrefixes.isEmpty()) {
            return true
        }
        val trimmed = localName.trim()
        return namePrefixes.any { prefix ->
            prefix.isNotBlank() && trimmed.startsWith(prefix, ignoreCase = true)
        }
    }

    fun matchesUuidStrings(
        serviceUuidStrings: Collection<String>,
        localName: String? = null,
        namePrefixes: Collection<String> = DEFAULT_NAME_PREFIXES,
        requireNamePrefixWhenPresent: Boolean = true,
    ): Boolean {
        val parsed = serviceUuidStrings.mapNotNull { raw ->
            runCatching { UUID.fromString(raw) }.getOrNull()
        }
        return matches(parsed, localName, namePrefixes, requireNamePrefixWhenPresent)
    }
}
