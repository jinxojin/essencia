package dev.essencia.mobile.sync

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.concurrent.Executors

/**
 * Foreground-only, debounced, silent LAN auto-sync after local user
 * writes (capture/edit/trash/restore/delete/task/collection/
 * SyncPrefs).
 *
 * This is deliberately not a background daemon: there is no service,
 * alarm, polling loop, or wake lock. [schedule] is only called from
 * foreground UI write paths, and only while an activity is resumed
 * ([markForeground]/[markBackground] come from the activities'
 * lifecycle). Repeated writes within [DEBOUNCE_MS] coalesce into one
 * session. The session itself runs the same blocking
 * `TransportHandle.sync_peer` the manual Sync button uses (dynamic
 * post-batch blob exchange, so SyncPrefs flips apply in-session);
 * every failure — desktop offline, peer unreachable, discovery not
 * resolved yet — is swallowed silently with zero error-banner spam.
 * A manual sync already in flight simply defers the attempt by one
 * more debounce window.
 */
object AutoSync {

    private const val DEBOUNCE_MS = 2_500L
    private const val BLOB_DIR_NAME = "blobs"

    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()

    @Volatile
    private var foreground = false

    @Volatile
    private var pending: Runnable? = null

    /** An activity became visible: foreground writes may schedule. */
    fun markForeground() {
        foreground = true
    }

    /**
     * The last activity went to the background: cancel any pending
     * debounce so no sync starts (or retries) off-screen.
     */
    fun markBackground() {
        foreground = false
        pending?.let { handler.removeCallbacks(it) }
        pending = null
    }

    /** Schedules (or reschedules) a silent sync after user writes. */
    @Synchronized
    fun schedule(context: Context) {
        if (!foreground) return
        val appContext = context.applicationContext
        pending?.let { handler.removeCallbacks(it) }
        val runnable = Runnable { runOnce(appContext) }
        pending = runnable
        handler.postDelayed(runnable, DEBOUNCE_MS)
    }

    private fun runOnce(context: Context) {
        executor.execute {
            try {
                val core = SyncStateHolder.core ?: return@execute
                val transport = SyncStateHolder.transport ?: return@execute
                val peer = core.pairedDevices().firstOrNull { it.nodeId != null }
                    ?: return@execute
                val blobDir = File(context.filesDir, BLOB_DIR_NAME).apply { mkdirs() }
                // Wanted hashes are recomputed post-batch by the
                // transport from the live workspace + SyncPrefs;
                // the shell passes none.
                transport.syncPeer(
                    checkNotNull(peer.nodeId),
                    blobDir.absolutePath,
                    emptyList(),
                )
            } catch (e: Exception) {
                // Silent by design — except when a manual session is
                // already running: retry once the debounce expires
                // instead of dropping the write's sync entirely.
                if (e.message?.contains("already in progress") == true) {
                    schedule(context)
                }
            }
        }
    }
}
