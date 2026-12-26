package dev.vehiclewatch.wear.core.crypto

class DeviceNotSecureException :
    IllegalStateException("A PIN, pattern, or password is required before generating the watch signing key.")

class DeviceLockedException :
    IllegalStateException("Unlock the watch before signing a gateway request.")

class WatchKeyUnavailableException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)
