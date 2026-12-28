package dev.essencia.mobile.sync

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure resumed-activity reference count (no Android types, so the
 * refcount logic is unit-testable on the host).
 *
 * A single foreground boolean breaks activity transitions: launching
 * `CaptureComposerActivity` over `EssenciaActivity` pauses the latter, so
 * its `markBackground` used to cancel a debounce runnable that the
 * composer had just scheduled, and the returning `EssenciaActivity`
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

    /** Invokes the listener iff [current] advanced past [previous]. */
    fun notifyIfRevisionAdvanced(previous: ULong, current: ULong): Boolean {
        if (current <= previous) return false
        val currentListener = listener ?: return false
        currentListener()
        return true
    }
}

/** True when the transport inbound revision moved forward. */
internal fun inboundRevisionAdvanced(previous: ULong, current: ULong): Boolean =
    current > previous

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
 * `EssenciaActivity` decrements 2 -> 1 and must never cancel a pending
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
    private const val REVISION_POLL_MS = 750L
    private const val BLOB_DIR_NAME = "blobs"
    private const val LOCK_TAG = "essencia-sync"

    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val listenerExecutor = Executors.newSingleThreadExecutor()

    private val resumedCounter = ResumedActivityCounter()
    private val inboundNotifier = InboundUpdateNotifier()

    // Foreground LAN listener state (0 -> 1 start / 1 -> 0 stop only):
    // a dedicated MulticastLock held for the listener's whole
    // foreground lifetime, plus the watcher flag the revision poll
    // loop checks. Both are only touched while foreground except the
    // stop dispatch itself, which clears them immediately.
    @Volatile
    private var listenerStarted = false

    // Monotonic listener-session generation: every start and every
    // stop bumps it, so a foreground/background bounce can never leave
    // a stale watcher loop holding listenerExecutor (which would
    // stall every later start/stop behind it). [watcherThread] is the
    // sleeping poll loop, interrupted by [stopLanListener] so it
    // wakes and exits instead of blocking the queued teardown.
    private val listenerGeneration = AtomicLong(0L)

    @Volatile
    private var watcherThread: Thread? = null

    @Volatile
    private var foregroundMulticastLock: WifiManager.MulticastLock? = null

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

    /**
     * Posts a main-thread inbound UI refresh when a manual or
     * periodic sync applied changes outside [runOnce].
     */
    internal fun notifyInboundChanges(applied: Long, blobsReceived: Long) {
        if (!syncHasInboundChanges(applied, blobsReceived)) return
        handler.post {
            inboundNotifier.notifyIfInbound(applied, blobsReceived)
        }
    }

    /** An activity became resumed, with a context for the resume pull. */
    fun markForeground(context: Context) {
        appContext = context.applicationContext
        if (resumedCounter.increment()) {
            // 0 -> 1: the app just came to the foreground — start the
            // LAN listener so Desktop "Sync now"/auto-sync can dial in
            // while both apps are open, and pull once silently so
            // Desktop -> Mobile edits land on app open.
            startLanListenerIfForeground(context.applicationContext)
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
            startLanListenerIfForeground(context)
            schedule(context)
        }
    }

    /**
     * Starts the foreground LAN listener when foreground and paired
     * (idempotent). Called on the 0 -> 1 transition and again when
     * the workspace opens (the first resume can precede it) or after
     * pairing. Runs the blocking bind on [listenerExecutor]; the
     * dedicated foreground [WifiManager.MulticastLock] is acquired
     * before the bind and released only by [stopLanListener].
     */
    fun startLanListenerIfForeground(context: Context) {
        if (!resumedCounter.isForeground || listenerStarted) return
        val appCtx = context.applicationContext
        appContext = appCtx
        listenerStarted = true
        val gen = listenerGeneration.incrementAndGet()
        listenerExecutor.execute {
            if (listenerGeneration.get() != gen || !resumedCounter.isForeground) {
                // Superseded by a stop/start cycle or backgrounded
                // before this runnable ran: [stopLanListener] already
                // dispatched its own teardown behind us.
                return@execute
            }
            val core = SyncStateHolder.core
            val transport = SyncStateHolder.transport
            if (core == null || transport == null) {
                listenerStarted = false
                return@execute
            }
            val hasPeer = try {
                core.pairedDevices().any { it.nodeId != null }
            } catch (e: Exception) {
                false
            }
            if (!hasPeer || !resumedCounter.isForeground) {
                listenerStarted = false
                return@execute
            }
            val blobDir = File(appCtx.filesDir, BLOB_DIR_NAME).apply { mkdirs() }
            val lock = acquireMulticastLock(appCtx)
            foregroundMulticastLock = lock
            try {
                transport.startLanListener(blobDir.absolutePath)
            } catch (e: Exception) {
                releaseMulticastLock(lock)
                foregroundMulticastLock = null
                listenerStarted = false
                return@execute
            }
            if (
                listenerGeneration.get() != gen ||
                !resumedCounter.isForeground ||
                !listenerStarted
            ) {
                // Backgrounded while binding: unwind immediately.
                stopLanListenerNow(transport)
                return@execute
            }
            try {
                watcherThread = Thread.currentThread()
                watchInboundRevision(transport, gen)
            } finally {
                watcherThread = null
                if (listenerGeneration.get() == gen) {
                    // The watch owns the listener until it exits. Any
                    // exit while this generation is still current (a
                    // failed baseline or polling revision read, a
                    // background flag seen before markBackground's own
                    // stop) used to strand the listener: the
                    // MulticastLock stayed held, the endpoint stayed
                    // bound, and every later startLanListenerIfForeground
                    // became a silent no-op. Clear the flag and release
                    // lock/listener here. A superseded generation must
                    // NOT tear down: stopLanListener's own executor
                    // runnable owns that teardown now.
                    listenerStarted = false
                    stopLanListenerNow(transport)
                }
            }
        }
    }

    /**
     * Stops the listener and releases the foreground lock. Dispatched
     * on [listenerExecutor] (the stop blocks until the Rust endpoint
     * closes) but initiated synchronously from [markBackground], so
     * no background multicast drain survives the transition.
     */
    private fun stopLanListener() {
        if (!listenerStarted && foregroundMulticastLock == null) return
        listenerStarted = false
        // Supersede the current watcher session so a sleeping or
        // queued watch loop exits (its finally skips teardown: this
        // dispatch below owns it) and wakes out of its poll sleep so
        // the stop runnable is not stranded behind it.
        listenerGeneration.incrementAndGet()
        watcherThread?.interrupt()
        listenerExecutor.execute {
            val transport = SyncStateHolder.transport
            if (transport != null) {
                stopLanListenerNow(transport)
            } else {
                releaseMulticastLock(foregroundMulticastLock)
                foregroundMulticastLock = null
            }
        }
    }

    private fun stopLanListenerNow(
        transport: uniffi.essencia_mobile.TransportHandle,
    ) {
        try {
            transport.stopLanListener()
        } catch (e: Exception) {
            // Best effort: the endpoint close is bounded in Rust.
        } finally {
            releaseMulticastLock(foregroundMulticastLock)
            foregroundMulticastLock = null
        }
    }

    /**
     * Foreground-only revision watch: polls `inboundRevision()` while
     * this session's generation is current and the app is foreground,
     * posting a main-thread UI refresh whenever the revision advances
     * (an inbound listener session applied changes). Exits as soon as
     * the generation is superseded (a background transition or a
     * bounce) or the app backgrounds; the caller's `finally` tears the
     * listener down (generation-guarded) so a failed poll can never
     * wedge the lock/endpoint (see [stopLanListenerNow]).
     */
    private fun watchInboundRevision(
        transport: uniffi.essencia_mobile.TransportHandle,
        gen: Long,
    ) {
        pollInboundRevision(transport, gen)
    }

    private fun pollInboundRevision(
        transport: uniffi.essencia_mobile.TransportHandle,
        gen: Long,
    ) {
        var lastRevision = try {
            transport.inboundRevision()
        } catch (e: Exception) {
            return
        }
        // Relay preset baseline: a flip arriving via inbound sync
        // (the peer's synced SyncPrefs) must rebind the running
        // listener, or it keeps the old preset until next start.
        var lastAllowRelay: Boolean? = try {
            SyncStateHolder.core?.getSyncPrefs()?.allowRelay
        } catch (e: Exception) {
            null
        }
        while (
            listenerGeneration.get() == gen &&
            listenerStarted &&
            resumedCounter.isForeground
        ) {
            try {
                Thread.sleep(REVISION_POLL_MS)
            } catch (e: InterruptedException) {
                break
            }
            if (
                listenerGeneration.get() != gen ||
                !listenerStarted ||
                !resumedCounter.isForeground
            ) break
            val current = try {
                transport.inboundRevision()
            } catch (e: Exception) {
                break
            }
            if (inboundRevisionAdvanced(lastRevision, current)) {
                val previous = lastRevision
                lastRevision = current
                val relayNow = try {
                    SyncStateHolder.core?.getSyncPrefs()?.allowRelay
                } catch (e: Exception) {
                    null
                }
                if (relayNow != null && lastAllowRelay != null && relayNow != lastAllowRelay) {
                    lastAllowRelay = relayNow
                    val appCtx = appContext
                    if (appCtx != null) {
                        try {
                            transport.restartLanListenerIfRunning(
                                File(appCtx.filesDir, BLOB_DIR_NAME).absolutePath,
                            )
                        } catch (e: Exception) {
                            // Best effort: the next foreground listener
                            // start binds fresh and reads the new preset.
                        }
                    }
                } else if (relayNow != null) {
                    lastAllowRelay = relayNow
                }
                handler.post {
                    inboundNotifier.notifyIfRevisionAdvanced(previous, current)
                }
            }
        }
    }

    /**
     * An activity paused. Only when the resumed count reaches 0 (the
     * last activity went to the background) is any pending debounce
     * cancelled, so no sync starts (or retries) off-screen. A pause
     * that merely hands over to another resumed activity (composer
     * closing back to the main activity) leaves the timer intact.
     *
     * Shares the object monitor with [schedule]: a "already in
     * progress" retry re-scheduled from the sync executor thread can
     * never interleave a fresh pending runnable between this
     * transition's cancel-and-clear, so nothing fires post-
     * background.
     */
    @Synchronized
    fun markBackground() {
        if (resumedCounter.decrement()) {
            pending?.let { handler.removeCallbacks(it) }
            pending = null
            // 1 -> 0: stop the LAN listener and release its
            // MulticastLock right away — zero background drain.
            stopLanListener()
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
            // pairedDevices() touches the (possibly already closed)
            // core: an uncaught throw here would crash the process
            // from the executor thread, so it is guarded like every
            // other AutoSync failure.
            val peerIds = try {
                core.pairedDevices()
                    .mapNotNull { it.nodeId?.trim()?.takeIf(String::isNotEmpty) }
                    .distinct()
            } catch (e: Exception) {
                return@execute
            }
            if (peerIds.isEmpty()) return@execute
            val blobDir = File(context.filesDir, BLOB_DIR_NAME).apply { mkdirs() }
            // Same lock SyncService holds: without it the Wi-Fi chip
            // drops mDNS multicast and discovery never resolves.
            val multicastLock = acquireMulticastLock(context)
            var totalApplied = 0L
            var totalBlobsReceived = 0L
            var retryNeeded = false
            var attemptedPeers = 0
            var failedPeers = 0
            try {
                // Re-check foreground right before each dial: the
                // app may have backgrounded between the debounce
                // firing and this worker reaching the sync (or this
                // run may be an "already in progress" retry that
                // raced markBackground). The finally releases the
                // lock either way.
                for (peerId in peerIds) {
                    if (!resumedCounter.isForeground) break
                    attemptedPeers += 1
                    try {
                        // Wanted hashes are recomputed post-batch by the
                        // transport from the live workspace + SyncPrefs.
                        val outcome = transport.syncPeer(
                            peerId,
                            blobDir.absolutePath,
                        )
                        totalApplied += outcome.applied
                        totalBlobsReceived += outcome.blobsReceived
                    } catch (e: Exception) {
                        failedPeers += 1
                        // Silent by design — except when a manual session is
                        // already running: retry once the debounce expires
                        // instead of dropping the write's sync entirely.
                        if (e.message?.contains("already in progress") == true) {
                            retryNeeded = true
                            break
                        }
                    }
                }
                // F2 readout (Slice 7a): the silent auto-sync records its
                // outcome like the manual session. A pending retry records
                // nothing — the retry run records for both; a run that
                // never reached a peer (backgrounded first) records nothing.
                if (!retryNeeded && attemptedPeers > 0) {
                    SyncStateHolder.recordOutcome(
                        context,
                        succeeded = failedPeers == 0,
                        summary = if (failedPeers == 0) "Synced" else "Failed · peer unreachable",
                    )
                }
                if (syncHasInboundChanges(totalApplied, totalBlobsReceived)) {
                    // Refresh UI on the main thread, never on the
                    // sync executor thread.
                    handler.post {
                        inboundNotifier.notifyIfInbound(
                            totalApplied,
                            totalBlobsReceived,
                        )
                    }
                }
                if (retryNeeded) {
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
