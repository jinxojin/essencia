package dev.essencia.mobile.sync

import android.app.job.JobParameters
import android.app.job.JobService
import android.content.Context
import android.net.wifi.WifiManager
import dev.essencia.mobile.identity.loadIdentityOrNull
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_mobile.TransportHandle
import uniffi.essencia_mobile.newTransportHandle

/**
 * Periodic background Wi-Fi sync (opt-in, see
 * [BackgroundSyncScheduler]): fired by the platform `JobScheduler`
 * every 15 minutes on unmetered networks. Runs one silent
 * `syncPeer` against the first paired LAN peer and finishes.
 *
 * Cold-start safe: when the process is already warm it reuses the
 * live [SyncStateHolder] handles; otherwise it opens the workspace
 * from the Keystore-wrapped identity, runs the session, and closes
 * everything it opened in `finally`. The Wi-Fi multicast lock mDNS
 * discovery needs is held for the session and released in the same
 * `finally`. Failures (peer offline, discovery unresolved) finish
 * the job without rescheduling — the next period retries.
 */
class BackgroundSyncJobService : JobService() {

    private val executor = Executors.newSingleThreadExecutor()

    // One job at a time on this service instance: a second
    // onStartJob while a sync is running finishes immediately
    // instead of queueing a duplicate sync behind it.
    private val jobRunning = AtomicBoolean(false)

    @Volatile
    private var activeTransport: TransportHandle? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        val jobParams = params ?: return false
        if (!jobRunning.compareAndSet(false, true)) {
            // A sync is already running on this instance: finish this
            // job synchronously. Returning false IS the completion
            // signal — calling jobFinished here too would double-
            // finish (and mis-signal the platform about the job that
            // is genuinely still running).
            return false
        }
        try {
            executor.execute {
                try {
                    runSyncOnce()
                } catch (e: Exception) {
                    // Silent periodic job: nothing to surface, no retry
                    // storm — the next scheduled period is the retry.
                } finally {
                    jobRunning.set(false)
                    jobFinished(jobParams, false)
                }
            }
        } catch (e: RejectedExecutionException) {
            // Service is being destroyed (executor shut down): no
            // work was scheduled, so the false return below already
            // reports the job as done — no jobFinished call.
            jobRunning.set(false)
            return false
        }
        // Work continues asynchronously on the executor.
        return true
    }

    override fun onDestroy() {
        try {
            activeTransport?.cancel()
        } catch (e: Exception) {
            // Session is ending regardless.
        }
        // The executor was never shut down: its thread leaked for
        // the life of the process on every service recreation.
        executor.shutdownNow()
        super.onDestroy()
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        try {
            activeTransport?.cancel()
        } catch (e: Exception) {
            // Session is ending regardless.
        }
        // Reschedule: the platform stopped us (network lost, etc.).
        return true
    }

    private fun runSyncOnce() {
        val liveCore = SyncStateHolder.core
        val liveTransport = SyncStateHolder.transport
        if (liveCore != null && liveTransport != null) {
            val (applied, blobsReceived) = syncWith(liveCore, liveTransport)
            if (syncHasInboundChanges(applied, blobsReceived)) {
                AutoSync.notifyInboundChanges(applied, blobsReceived)
                refreshAfterInboundSync(applicationContext)
            }
            return
        }
        // Cold start: open from the persisted identity, close after.
        val identity = loadIdentityOrNull(applicationContext) ?: return
        if (identity.endpointSecretBase64.isEmpty()) return
        val dbPath = File(filesDir, "essencia.db").absolutePath
        val core = CoreHandle.open(dbPath, identity.deviceId, identity.vaultKeyBase64)
        val transport = newTransportHandle(core, identity.endpointSecretBase64)
        val (applied, blobsReceived) = try {
            syncWith(core, transport)
        } finally {
            try {
                transport.shutdown()
            } catch (e: Exception) {
                // Shutdown is best effort on the cold path.
            }
            try {
                core.close()
            } catch (e: Exception) {
                // Already closed.
            }
        }
        // Desktop-side task edits landed while the app was closed:
        // refresh the widget + re-arm reminders only after the cold
        // handles are closed, so both refreshers can reopen the
        // vault themselves.
        if (syncHasInboundChanges(applied, blobsReceived)) {
            refreshAfterInboundSync(applicationContext)
        }
    }

    /** Returns summed `(applied, blobsReceived)` across all paired peers. */
    private fun syncWith(core: CoreHandle, transport: TransportHandle): Pair<Long, Long> {
        val peerIds = core.pairedDevices()
            .mapNotNull { it.nodeId?.trim()?.takeIf(String::isNotEmpty) }
            .distinct()
        if (peerIds.isEmpty()) return 0L to 0L
        val blobDir = File(filesDir, BLOB_DIR_NAME).apply { mkdirs() }
        val multicastLock = acquireMulticastLock()
        activeTransport = transport
        var totalApplied = 0L
        var totalBlobs = 0L
        try {
            for (peerId in peerIds) {
                try {
                    val outcome = transport.syncPeer(
                        peerId,
                        blobDir.absolutePath,
                    )
                    totalApplied += outcome.applied
                    totalBlobs += outcome.blobsReceived
                } catch (e: Exception) {
                    // Continue to the next paired peer when one is unreachable.
                }
            }
            return totalApplied to totalBlobs
        } finally {
            activeTransport = null
            releaseMulticastLock(multicastLock)
        }
    }

    private fun acquireMulticastLock(): WifiManager.MulticastLock? {
        try {
            val wifi = getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: return null
            return wifi.createMulticastLock(LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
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

    private companion object {
        const val BLOB_DIR_NAME = "blobs"
        const val LOCK_TAG = "essencia-sync"
    }
}
