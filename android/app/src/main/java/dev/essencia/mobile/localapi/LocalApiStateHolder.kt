package dev.essencia.mobile.localapi

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Live local API status snapshot for the Settings screen (ADR-0105
 * phase 2c): [LocalApiService] pushes every transition, the UI collects
 * [status] — no polling loop anywhere in the shell.
 */
data class LocalApiUiStatus(
    val running: Boolean = false,
    /** Actual bound "host:port" ("" when not running). */
    val bindAddr: String = "",
    /** Honest in-flight flag between Start tap and live listener. */
    val starting: Boolean = false,
    /** Last start/stop failure (secret-free), if any. */
    val error: String? = null,
)

/**
 * Process-wide local API status holder (mirrors [dev.essencia.mobile.sync.SyncStateHolder]'s
 * role for sync): the service writes, the Settings page reads.
 */
object LocalApiStateHolder {

    private val _status = MutableStateFlow(LocalApiUiStatus())
    val status: StateFlow<LocalApiUiStatus> = _status.asStateFlow()

    fun set(status: LocalApiUiStatus) {
        _status.value = status
    }

    fun clear() {
        _status.value = LocalApiUiStatus()
    }
}