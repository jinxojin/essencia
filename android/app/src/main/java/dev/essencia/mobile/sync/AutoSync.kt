package dev.essencia.mobile.sync

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.concurrent.Executors

/**
 * Pure resumed-activity reference count (no Android types, so the
 * refcount logic is unit-testable on the host).
 *
 * A single foreground boolean breaks activity transitions: launching
 * `CaptureComposerActivity` over `MainActivity` pauses the latter, so
 * its `markBackground` used to cancel a debounce runnable that the
 * composer had just scheduled, and the returning `MainActivity`
 * never re-fired it. Counting resumed activities fixes the ordering:
 * the count only reaches zero when the last resumed activity pauses
 * (the app actually went to the background).
 */
internal class ResumedActivityCounter {

    @Volatile
    private var count = 0

    /** Number of currently resumed activities, clamped at 0. */
    val resumedCount: Int
        get() = count

    val isForeground: Boolean
        get() = count > 0

    /** Registers a resume; returns true only on the 0 -> 1 transition. */
    @Synchronized
    fun increment(): Boolean {
        val becameForeground = count == 0
        count += 1
        return becameForeground
    }

    /**
     * Registers a pause; returns true only when the count reaches 0
     * (the last resumed activity went away). Decrements are clamped
     * so an unbalanced pause can never drive the count negative.
     */
    @Synchronized
    fun decrement(): Boolean {
        if (count > 0) count -= 1
        return count == 0
    }
}

/** True when a finished sync brought inbound changes worth a UI refresh. */
internal fun syncHasInboundChanges(applied: Long, blobsReceived: Long): Boolean =
    applied > 0 || blobsReceived > 0

/**
 * Holds the single registered inbound-update (UI refresh) listener.
 * Pure Kotlin so the register/replace/clear and dispatch-gating logic
 * is unit-testable without Android classes; [AutoSync] guarantees the
 * listener is only ever invoked on the main thread.
 */
internal class InboundUpdateNotifier {

    @Volatile
    private var listener: (() -> Unit)? = null

    /** Registers [listener], replacing any previous one; null clears it. */
    fun setListener(listener: (() -> Unit)?) {
        this.listener = listener
    }

    /**
     * Invokes the listener iff [syncHasInboundChanges] holds for the
     * given outcome counts. Returns true when the listener ran.
     */
    fun notifyIfInbound(applied: Long, blobsReceived: Long): Boolean {
        if (!syncHasInboundChanges(applied, blobsReceived)) return false
        val current = listener ?: return false
        current()
        return true
    }
}

/**
 * Foreground-only, debounced, silent LAN auto-sync after local user
 * writes (capture/edit/trash/restore/delete/task/collection/
 * SyncPrefs), plus one silent pull whenever the app comes to the
 * foreground.
 *
 * This is deliberately not a background daemon: there is no service,
 * alarm, polling loop, or wake lock. [schedule] is only called from
 * foreground UI write paths, and only while an activity is resumed
 * ([markForeground]/[markBackground] come from the activities'
 * lifecycle). Repeated writes within [DEBOUNCE_MS] coalesce into one
 * session. The session itself runs the same blocking
 * `TransportHandle.syncPeer` the manual Sync button uses (dynamic
 * post-batch blob exchange, so SyncPrefs flips apply in-session);
 * every failure — desktop offline, peer unreachable, discovery not
 * resolved yet — is swallowed silently with zero error-banner spam.
 * A manual sync already in flight simply defers the attempt by one
 * more debounce window.
 *
 * Foreground state is a resumed-activity reference count
 * ([ResumedActivityCounter.resumedCount], clamped at 0) rather than a
 * single boolean: closing `CaptureComposerActivity` back to
 * `MainActivity` decrements 2 -> 1 and must never cancel a pending
 * debounce, while the last activity pausing (1 -> 0) still cancels
 * it so no sync starts off-screen. The 0 -> 1 transition (app opened
 * / returned to foreground) additionally schedules one silent sync so
 * Desktop -> Mobile edits arrive on app open without a manual sync.
 *
 * Each session holds a `WifiManager.MulticastLock` for the duration
 * of `transport.syncPeer(...)` (released in `finally`), matching
 * [SyncService]: without it Android Wi-Fi chips drop the mDNS
 * packets discovery depends on. When a session applies inbound
 * changes, [setInboundUpdateListener] listeners are invoked on the
 * main thread so the UI can refresh without a manual restart.
 */
object AutoSync {

    private const val DEBOUNCE_MS = 2_500L
    private const val BLOB_DIR_NAME = "blobs"
    private const val LOCK_TAG = "essencia-sync"

    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()

    private val resumedCounter = ResumedActivityCounter()
    private val inboundNotifier = InboundUpdateNotifier()

    /** Number of currently resumed activities (clamped at 0). */
    val resumedCount: Int
        get() = resumedCounter.resumedCount

    @Volatile
    private var pending: Runnable? = null

    @Volatile
    private var appContext: Context? = null

    /**
     * Registers [listener] to run on the main thread whenever a sync
     * applies inbound changes (`outcome.applied > 0` or
     * `outcome.blobsReceived > 0`). Passing null unregisters.
     */
    fun setInboundUpdateListener(listener: (() -> Unit)?) {
        inboundNotifier.setListener(listener)
    }

    /** An activity became resumed, with a context for the resume pull. */
    fun markForeground(context: Context) {
        appContext = context.applicationContext
        if (resumedCounter.increment()) {
            // 0 -> 1: the app just came to the foreground — pull once
            // silently so Desktop -> Mobile edits land on app open.
            schedule(context)
        }
    }

    /**
     * An activity became resumed (no context on hand): resumes the
     * refcount and, on the 0 -> 1 transition, schedules the
     * foreground pull using the last context seen (if any).
     */
    fun markForeground() {
        val context = appContext
        if (resumedCounter.increment() && context != null) {
            schedule(context)
        }
    }

    /**
     * An activity paused. Only when the resumed count reaches 0 (the
     * last activity went to the background) is any pending debounce
     * cancelled, so no sync starts (or retries) off-screen. A pause
     * that merely hands over to another resumed activity (composer
     * closing back to the main activity) leaves the timer intact.
     */
    fun markBackground() {
        if (resumedCounter.decrement()) {
            pending?.let { handler.removeCallbacks(it) }
            pending = null
        }
    }

    /** Schedules (or reschedules) a silent sync after user writes. */
    @Synchronized
    fun schedule(context: Context) {
        if (!resumedCounter.isForeground) return
        val appCtx = context.applicationContext
        appContext = appCtx
        pending?.let { handler.removeCallbacks(it) }
        val runnable = Runnable { runOnce(appCtx) }
        pending = runnable
        handler.postDelayed(runnable, DEBOUNCE_MS)
    }

    private fun runOnce(context: Context) {
        executor.execute {
            val core = SyncStateHolder.core ?: return@execute
            val transport = SyncStateHolder.transport ?: return@execute
            val peer = core.pairedDevices().firstOrNull { it.nodeId != null }
                ?: return@execute
            val blobDir = File(context.filesDir, BLOB_DIR_NAME).apply { mkdirs() }
            // Same lock SyncService holds: without it the Wi-Fi chip
            // drops mDNS multicast and discovery never resolves.
            val multicastLock = acquireMulticastLock(context)
            try {
                // Wanted hashes are recomputed post-batch by the
                // transport from the live workspace + SyncPrefs;
                // the shell passes none.
                val outcome = transport.syncPeer(
                    checkNotNull(peer.nodeId),
                    blobDir.absolutePath,
                    emptyList(),
                )
                if (syncHasInboundChanges(outcome.applied, outcome.blobsReceived)) {
                    // Refresh UI on the main thread, never on the
                    // sync executor thread.
                    handler.post {
                        inboundNotifier.notifyIfInbound(
                            outcome.applied,
                            outcome.blobsReceived,
                        )
                    }
                }
            } catch (e: Exception) {
                // Silent by design — except when a manual session is
                // already running: retry once the debounce expires
                // instead of dropping the write's sync entirely.
                if (e.message?.contains("already in progress") == true) {
                    schedule(context)
                }
            } finally {
                releaseMulticastLock(multicastLock)
            }
        }
    }

    private fun acquireMulticastLock(context: Context): WifiManager.MulticastLock? {
        try {
            val wifi = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: return null
            return wifi.createMulticastLock(LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            // Discovery may still work without the lock on some
            // devices; the session itself fails silently if not.
            return null
        }
    }

    private fun releaseMulticastLock(lock: WifiManager.MulticastLock?) {
        try {
            if (lock?.isHeld == true) {
                lock.release()
            }
        } catch (e: Exception) {
            // Already released.
        }
    }
}
