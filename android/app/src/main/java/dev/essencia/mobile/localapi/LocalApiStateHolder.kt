package dev.essencia.mobile.localapi

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import uniffi.essencia_mobile.LocalApiMutationKindFfi

/**
 * One authenticated client seen on the local API (ADR-0108 phase 2):
 * the sanitized product label + surface the Rust-side observer fired
 * for — never tokens, headers, or payloads. [connectedAtMs] is the
 * shell receive time (wall clock, display only).
 */
data class LocalApiClientConnection(
    val clientName: String,
    val surface: String,
    val connectedAtMs: Long,
)

/**
 * Live local API status snapshot for the Settings screen (ADR-0105
 * phase 2c): [LocalApiService] pushes every transition, the UI collects
 * [status] — no polling loop anywhere in the shell. [scopes] carries
 * the enabled scope names of the running server (ADR-0106; empty when
 * not running). [lastConnectedClient] is the most recent authenticated
 * client signal while the server runs (ADR-0108 phase 2); start/stop
 * status resets clear it naturally.
 */
data class LocalApiUiStatus(
    val running: Boolean = false,
    /** Actual bound "host:port" ("" when not running). */
    val bindAddr: String = "",
    /** Honest in-flight flag between Start tap and live listener. */
    val starting: Boolean = false,
    /** Last start/stop failure (secret-free), if any. */
    val error: String? = null,
    /** Enabled scope names of the running server ("read" first). */
    val scopes: List<String> = emptyList(),
    /** Latest authenticated client activity (ADR-0108), null when the
     *  server is stopped or no client has been seen yet. */
    val lastConnectedClient: LocalApiClientConnection? = null,
)

/**
 * Process-wide local API status holder (mirrors [dev.essencia.mobile.sync.SyncStateHolder]'s
 * role for sync): the service writes, the Settings page reads.
 *
 * ADR-0106 adds the committed-mutation feed: the service's FFI observer
 * debounces (~250 ms) the Rust-side events and records one notification
 * per distinct entity family. [mutations] is a hot SharedFlow (small
 * drop-oldest buffer — a UI refresh that misses a stale tick is always
 * superseded by the next full reload), and [mutationCount] is the
 * monotonic total for tests/diagnostics.
 */
object LocalApiStateHolder {

    private val _status = MutableStateFlow(LocalApiUiStatus())
    val status: StateFlow<LocalApiUiStatus> = _status.asStateFlow()

    private val _mutations = MutableSharedFlow<LocalApiMutationKindFfi>(
        replay = 0,
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Committed-mutation feed (one event per distinct family per
     *  debounced batch). Collected by the scaffold to reload views. */
    val mutations: SharedFlow<LocalApiMutationKindFfi> = _mutations.asSharedFlow()

    private val recorded = AtomicInteger(0)

    /** Monotonic count of recorded mutation events (tests/diagnostics). */
    val mutationCount: Int get() = recorded.get()

    /** Records one debounced mutation (service thread; never blocks). */
    fun recordMutation(kind: LocalApiMutationKindFfi) {
        recorded.incrementAndGet()
        _mutations.tryEmit(kind)
    }

    /**
     * Records one authenticated client request (ADR-0108 phase 2). The
     * FFI observer fires on the local API's tokio runtime thread after
     * auth only, so this never blocks and never touches secrets. The
     * signal is recorded ONLY while the server status says running —
     * a stopped server keeps [LocalApiUiStatus.lastConnectedClient]
     * null, and every start/stop status reset clears it.
     */
    fun recordClientActivity(clientName: String, surface: String) {
        _status.update { status ->
            if (!status.running) {
                status
            } else {
                status.copy(
                    lastConnectedClient = LocalApiClientConnection(
                        clientName = clientName,
                        surface = surface,
                        connectedAtMs = System.currentTimeMillis(),
                    ),
                )
            }
        }
    }

    fun set(status: LocalApiUiStatus) {
        _status.value = status
    }

    fun clear() {
        _status.value = LocalApiUiStatus()
    }
}