package dev.essencia.mobile.localapi

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import uniffi.essencia_mobile.LocalApiMutationKindFfi

/**
 * Live local API status snapshot for the Settings screen (ADR-0105
 * phase 2c): [LocalApiService] pushes every transition, the UI collects
 * [status] — no polling loop anywhere in the shell. [scopes] carries
 * the enabled scope names of the running server (ADR-0106; empty when
 * not running).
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

    fun set(status: LocalApiUiStatus) {
        _status.value = status
    }

    fun clear() {
        _status.value = LocalApiUiStatus()
    }
}