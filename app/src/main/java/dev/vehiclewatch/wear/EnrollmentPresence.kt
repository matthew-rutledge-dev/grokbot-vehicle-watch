package dev.vehiclewatch.wear

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Enrollment state loaded off the main thread.
 *
 * `null` means "not known yet"; the UI shows a loading indicator until the first value
 * arrives. The stored enrollment is read on [ioDispatcher], never by blocking the caller,
 * so constructing this (and the first Compose composition) returns immediately.
 */
class EnrollmentPresence(
    scope: CoroutineScope,
    private val readEnrolled: suspend () -> Boolean,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val mutableEnrolled = MutableStateFlow<Boolean?>(null)
    private val lock = Any()
    private var overridden = false

    /** `null` while loading, then `true` when enrolled or `false` when not enrolled. */
    val enrolled: StateFlow<Boolean?> = mutableEnrolled.asStateFlow()

    init {
        scope.launch(ioDispatcher) {
            // A failed read falls back to "not enrolled" so launch never stays on the spinner.
            val stored = runCatching { readEnrolled() }.getOrDefault(false)
            synchronized(lock) {
                // A local change recorded while the read was in flight wins over the stored value.
                if (!overridden) mutableEnrolled.value = stored
            }
        }
    }

    /** Records a local enrollment change (enrolled, unenrolled, or revoked). */
    fun set(enrolled: Boolean) {
        synchronized(lock) {
            overridden = true
            mutableEnrolled.value = enrolled
        }
    }
}
