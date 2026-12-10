package dev.essencia.mobile.sync

import uniffi.essencia_core.CoreHandle
import uniffi.essencia_mobile.TransportHandle

/**
 * Process-wide holders for the opened workspace + transport (ADR-0006
 * slice 6). The single activity populates them after opening the
 * workspace; [SyncService] consumes them. Exactly one handle pair per
 * process, per ADR-0006 §4. A future DI refactor replaces this object;
 * the service contract (read core/transport, drive a session) stays.
 */
object SyncStateHolder {
    @Volatile
    var core: CoreHandle? = null

    @Volatile
    var transport: TransportHandle? = null
}
