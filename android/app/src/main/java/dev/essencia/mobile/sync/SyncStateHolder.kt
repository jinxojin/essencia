package dev.essencia.mobile.sync

import android.content.Context
import android.os.Handler
import android.os.Looper
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_mobile.TransportHandle

/**
 * Process-wide holders for the opened workspace + transport (ADR-0006
 * slice 6). The single activity populates them after opening the
 * workspace; [SyncService] consumes them. Exactly one handle pair per
 * process, per ADR-0006 §4. A future DI refactor replaces this object;
 * the service contract (read core/transport, drive a session) stays.
 *
 * F2 readout (Slice 7a): the holder also owns the persistent
 * last-sync outcome — timestamp, success flag, and concise summary —
 * shown by Settings > Sync. The record persists (SharedPreferences) so
 * the readout survives process restarts; writers run on sync executor
 * threads and the live listener fires on the main thread (UI state
 * never leaves the main thread).
 */
object SyncStateHolder {
    @Volatile
    var core: CoreHandle? = null

    @Volatile
    var transport: TransportHandle? = null

    // -- F2: persistent last-sync outcome (Slice 7a) ------------------

    private const val PREFS_NAME = "essencia_sync_outcome"
    private const val KEY_TIMESTAMP_MS = "last_sync_timestamp_ms"
    private const val KEY_SUCCEEDED = "last_sync_succeeded"
    private const val KEY_SUMMARY = "last_sync_summary"

    /** One recorded sync outcome: when it ran, whether it succeeded,
      *  and the concise summary Settings > Sync renders. */
    data class LastSyncOutcome(
        val timestampMs: Long,
        val succeeded: Boolean,
        val summary: String,
    )

    @Volatile
    private var outcomeListener: ((LastSyncOutcome) -> Unit)? = null

    /** Register the live-outcome listener (null clears). The listener
      *  fires on the main thread after every [recordOutcome]. */
    fun setOutcomeListener(listener: ((LastSyncOutcome) -> Unit)?) {
        outcomeListener = listener
    }

    /** The persisted outcome, or null when no sync has run yet. */
    fun lastOutcome(context: Context): LastSyncOutcome? {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val timestampMs = prefs.getLong(KEY_TIMESTAMP_MS, 0L)
        if (timestampMs <= 0L) return null
        return LastSyncOutcome(
            timestampMs = timestampMs,
            succeeded = prefs.getBoolean(KEY_SUCCEEDED, false),
            summary = prefs.getString(KEY_SUMMARY, "").orEmpty(),
        )
    }

    /** Record one sync outcome (safe from any thread): persist, then
      *  notify the live listener on the main thread. The summary is
      *  sanitized (see [sanitizeSyncSummary]) so a raw transport
      *  wrapper never clips mid-key in Settings > Sync. */
    fun recordOutcome(context: Context, succeeded: Boolean, summary: String) {
        val timestampMs = System.currentTimeMillis()
        val cleanSummary = sanitizeSyncSummary(summary)
        runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_TIMESTAMP_MS, timestampMs)
                .putBoolean(KEY_SUCCEEDED, succeeded)
                .putString(KEY_SUMMARY, cleanSummary)
                .apply()
        }
        val outcome = LastSyncOutcome(timestampMs, succeeded, cleanSummary)
        val listener = outcomeListener ?: return
        Handler(Looper.getMainLooper()).post { listener(outcome) }
    }
}

/** Normalize a sync summary for the Settings > Sync readout: strip raw
 *  `text=` / `text="…"` wrappers (UniFFI/transport display forms that
 *  would otherwise clip the honest reason mid-key) and collapse excess
 *  whitespace. A wrapper-only summary sanitizes to blank — callers
 *  substitute their own fallback phrase. Pure — unit-tested. */
internal fun sanitizeSyncSummary(summary: String): String {
    val wrapper = Regex("^text\\s*=\\s*\"?(.*?)\"?$", RegexOption.DOT_MATCHES_ALL)
    var out = summary.trim()
    while (true) {
        val inner = wrapper.matchEntire(out)?.groupValues?.get(1)?.trim() ?: break
        if (inner == out) break
        out = inner
    }
    return out.replace(Regex("\\s+"), " ").trim()
}