package dev.essencia.mobile.sync

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.essencia.mobile.identity.loadIdentityOrNull
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.UiIcon
import java.io.File
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_mobile.TransportHandle
import uniffi.essencia_mobile.newTransportHandle

/** Result of attempting to sync with one paired peer. */
internal data class PeerSyncAttempt(
    val peerNodeId: String,
    val applied: Long = 0L,
    val blobsReceived: Long = 0L,
    val cancelled: Boolean = false,
    val errorMessage: String? = null,
)

/** Aggregate outcome across all attempted paired peers in one sync session. */
internal data class MultiPeerSyncOutcome(
    val attemptedPeers: Int,
    val succeededPeers: Int,
    val applied: Long,
    val blobsReceived: Long,
    val cancelled: Boolean,
    val lastError: String?,
)

/**
 * Runs [syncPeer] across distinct non-blank [peerNodeIds], continuing past
 * unreachable peers and stopping early if cancelled.
 */
internal fun syncPairedPeers(
    peerNodeIds: List<String>,
    isCancelled: () -> Boolean,
    syncPeer: (String) -> PeerSyncAttempt,
): MultiPeerSyncOutcome {
    val distinctPeers = peerNodeIds
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
    var attempted = 0
    var succeeded = 0
    var totalApplied = 0L
    var totalBlobs = 0L
    var cancelled = false
    var lastError: String? = null

    for (peerId in distinctPeers) {
        if (isCancelled()) {
            cancelled = true
            break
        }
        attempted += 1
        val attempt = syncPeer(peerId)
        totalApplied += attempt.applied
        totalBlobs += attempt.blobsReceived
        if (attempt.cancelled) {
            cancelled = true
            break
        }
        if (attempt.errorMessage == null) {
            succeeded += 1
        } else {
            lastError = attempt.errorMessage
        }
    }

    return MultiPeerSyncOutcome(
        attemptedPeers = attempted,
        succeededPeers = succeeded,
        applied = totalApplied,
        blobsReceived = totalBlobs,
        cancelled = cancelled,
        lastError = lastError,
    )
}

/** Formats the completion notification text for a [MultiPeerSyncOutcome]. */
internal fun formatMultiPeerSyncNotification(outcome: MultiPeerSyncOutcome): String {
    if (outcome.cancelled) return "Sync cancelled"
    if (outcome.attemptedPeers == 0) return "Sync failed: no paired device yet"
    if (outcome.succeededPeers == 0) {
        val reason = outcome.lastError?.takeIf { it.isNotBlank() } ?: "unknown error"
        return "Sync failed: $reason"
    }
    val hasChanges = syncHasInboundChanges(outcome.applied, outcome.blobsReceived)
    if (outcome.succeededPeers < outcome.attemptedPeers) {
        val peers = "${outcome.succeededPeers}/${outcome.attemptedPeers} peers"
        return if (hasChanges) {
            "Synced ($peers): ${outcome.applied} applied, ${outcome.blobsReceived} blob(s) received"
        } else {
            "Up to date ($peers)"
        }
    }
    return if (hasChanges) {
        "Sync finished: ${outcome.applied} applied, ${outcome.blobsReceived} blob(s) received"
    } else {
        "Up to date"
    }
}

/**
 * Concise last-sync summary for the Settings > Sync readout (Slice
 * 7a): one short phrase without per-peer detail — "Synced", a cancel
 * note, or "Failed · <reason>" with the peer-unreachable fallback.
 * Pure — unit-tested.
 */
internal fun formatLastSyncSummary(outcome: MultiPeerSyncOutcome): String = when {
    outcome.cancelled -> "Sync cancelled"
    outcome.attemptedPeers == 0 -> "Failed · no paired device"
    outcome.succeededPeers == 0 -> {
        val reason = outcome.lastError
            ?.let { sanitizeSyncSummary(it) }
            ?.takeIf { it.isNotBlank() }
        "Failed · ${reason ?: "peer unreachable"}"
    }
    else -> "Synced"
}

/**
 * User-visible foreground sync session (ADR-0006 §6, PRINCIPLES §7):
 * owns the notification + Cancel action and the Wi-Fi multicast lock
 * mDNS discovery needs, then drives one blocking
 * `TransportHandle.syncPeer` on a worker thread. Status is polled from
 * the transport only while this user-started session is active —
 * never when idle. Started explicitly from the Sync button; there is
 * no polling loop, alarm, or background start anywhere in the shell.
 */
class SyncService : Service() {

    private val executor = Executors.newFixedThreadPool(2)
    // Worker threads append (status poller) while the main thread
    // iterates (onDestroy): the list itself must be thread-safe.
    private val futures =
        Collections.synchronizedList(mutableListOf<Future<*>>())

    // Re-entrancy gate: exactly one sync session at a time. A
    // second start while one runs is refused instead of racing a
    // second syncPeer on the same handles (double-tap on Sync, a
    // shortcut sync during a manual session, ...).
    private val sessionActive = AtomicBoolean(false)

    // Cold-open handles owned by this service instance (shortcut
    // "Sync now" with the app closed — no SyncStateHolder entries).
    // Null on the warm holder path; closed when the session ends.
    @Volatile
    private var ownedCore: CoreHandle? = null

    @Volatile
    private var ownedTransport: TransportHandle? = null

    @Volatile
    private var cancelled = false

    private var multicastLock: WifiManager.MulticastLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Sync",
            NotificationManager.IMPORTANCE_LOW,
        )
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            cancelled = true
            try {
                SyncStateHolder.transport?.cancel()
                ownedTransport?.cancel()
            } catch (e: Exception) {
                // Nothing to surface: the session is ending regardless.
            }
            return START_NOT_STICKY
        }

        if (!sessionActive.compareAndSet(false, true)) {
            // A session is already running: refuse the duplicate.
            // Re-assert foreground state for this start command,
            // then leave the running session alone.
            startForeground(
                NOTIFICATION_ID,
                buildNotification("Sync already in progress…", ongoing = true),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
            return START_NOT_STICKY
        }

        cancelled = false

        // Must reach the foreground state promptly after
        // startForegroundService, before any validation below.
        startForeground(
            NOTIFICATION_ID,
            buildNotification("Preparing sync…", ongoing = true),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )

        val requestedPeer = intent?.getStringExtra(EXTRA_PEER_NODE_ID)?.trim()
        // Resolution (holder pair, or cold-open owned pair for the
        // app-shortcut background sync) runs on the worker: opening
        // the vault must not block the main thread past the prompt
        // startForeground above.
        try {
            futures += executor.submit {
                try {
                    val resolved = resolveCoreTransport()
                    if (resolved == null) {
                        SyncStateHolder.recordOutcome(
                            this,
                            succeeded = false,
                            summary = "Failed · workspace unavailable",
                        )
                        finishWith("Sync failed: workspace or paired device unavailable", startId)
                        return@submit
                    }
                    val (core, transport) = resolved
                    val targetPeers = if (!requestedPeer.isNullOrEmpty()) {
                        listOf(requestedPeer)
                    } else {
                        try {
                            core.pairedDevices()
                                .mapNotNull { it.nodeId?.trim()?.takeIf(String::isNotEmpty) }
                                .distinct()
                        } catch (e: Exception) {
                            emptyList()
                        }
                    }
                    if (targetPeers.isEmpty()) {
                        closeOwnedColdHandles()
                        SyncStateHolder.recordOutcome(
                            this,
                            succeeded = false,
                            summary = "Failed · no paired device",
                        )
                        finishWith("Sync failed: no paired device yet", startId)
                        return@submit
                    }

                    acquireMulticastLock()

                    // Status poller: refreshes the notification from the live
                    // transport snapshot while the session runs.
                    futures += executor.submit {
                        while (sessionActive.get()) {
                            try {
                                val status = transport.status()
                                if (status.phase == "syncing") {
                                    notifyNow(
                                        buildNotification(
                                            "Syncing… applied ${status.applied}, " +
                                                "blobs ${status.blobsReceived}",
                                            ongoing = true,
                                        ),
                                    )
                                }
                            } catch (e: Exception) {
                                break
                            }
                            try {
                                Thread.sleep(STATUS_POLL_MS)
                            } catch (e: InterruptedException) {
                                break
                            }
                        }
                    }

                    val blobDir = File(filesDir, BLOB_DIR_NAME).apply { mkdirs() }
                    val multiOutcome = syncPairedPeers(
                        peerNodeIds = targetPeers,
                        isCancelled = { cancelled },
                    ) { peerNodeId ->
                        try {
                            // No shell-computed wanted list: the transport runs
                            // the blob phase AFTER the batches (`BatchesDone`)
                            // and recomputes wants from the post-batch workspace
                            // filtered by the synced SyncPrefs, so media and
                            // prefs synced in this session take effect in the
                            // same session. Hashes are re-verified on transfer.
                            val outcome = transport.syncPeer(
                                peerNodeId,
                                blobDir.absolutePath,
                            )
                            PeerSyncAttempt(
                                peerNodeId = peerNodeId,
                                applied = outcome.applied,
                                blobsReceived = outcome.blobsReceived,
                                cancelled = outcome.cancelled,
                            )
                        } catch (e: Exception) {
                            PeerSyncAttempt(
                                peerNodeId = peerNodeId,
                                errorMessage = e.message ?: "unknown error",
                            )
                        }
                    }
                    val inboundChanges = syncHasInboundChanges(
                        multiOutcome.applied,
                        multiOutcome.blobsReceived,
                    )
                    val finalText = formatMultiPeerSyncNotification(multiOutcome)
                    sessionActive.set(false)
                    closeOwnedColdHandles()
                    // Desktop-side task edits may have landed: refresh
                    // the live UI (if warm), the next-task widget, and
                    // re-arm the reminder chain after the cold handles
                    // are closed so both refreshers can reopen the vault
                    // themselves (ADR-0097/0099).
                    if (inboundChanges) {
                        AutoSync.notifyInboundChanges(
                            multiOutcome.applied,
                            multiOutcome.blobsReceived,
                        )
                        refreshAfterInboundSync(applicationContext)
                    }
                    // F2 readout (Slice 7a): record the session outcome
                    // (a cancel counts as not succeeded; the summary
                    // names it). A later success replaces the record and
                    // clears the error emphasis in Settings > Sync.
                    SyncStateHolder.recordOutcome(
                        this,
                        succeeded = !multiOutcome.cancelled &&
                            multiOutcome.succeededPeers > 0,
                        summary = formatLastSyncSummary(multiOutcome),
                    )
                    finishWith(finalText, startId)
                } finally {
                    sessionActive.set(false)
                }
            }
        } catch (e: RejectedExecutionException) {
            // Destroyed concurrently (onDestroy shut the
            // executor down): nothing left to run.
            sessionActive.set(false)
        }
        return START_NOT_STICKY
    }

    /**
     * The live holder pair when the app process has the workspace
     * open; otherwise a cold-opened owned pair (app-shortcut sync
     * with the app closed), closed by [closeOwnedColdHandles].
     */
    private fun resolveCoreTransport(): Pair<CoreHandle, TransportHandle>? {
        val holderCore = SyncStateHolder.core
        val holderTransport = SyncStateHolder.transport
        if (holderCore != null && holderTransport != null) {
            return holderCore to holderTransport
        }
        val identity = loadIdentityOrNull(applicationContext) ?: return null
        if (identity.endpointSecretBase64.isEmpty()) return null
        val core = CoreHandle.open(
            File(filesDir, "essencia.db").absolutePath,
            identity.deviceId,
            identity.vaultKeyBase64,
        )
        val transport = newTransportHandle(core, identity.endpointSecretBase64)
        ownedCore = core
        ownedTransport = transport
        return core to transport
    }

    private fun closeOwnedColdHandles() {
        try {
            ownedTransport?.shutdown()
        } catch (e: Exception) {
            // Best effort only.
        }
        try {
            ownedCore?.close()
        } catch (e: Exception) {
            // Already closed.
        }
        ownedTransport = null
        ownedCore = null
    }

    override fun onDestroy() {
        sessionActive.set(false)
        try {
            SyncStateHolder.transport?.cancel()
            ownedTransport?.cancel()
        } catch (e: Exception) {
            // Best effort only.
        }
        closeOwnedColdHandles()
        synchronized(futures) {
            futures.forEach { it.cancel(true) }
        }
        executor.shutdownNow()
        releaseMulticastLock()
        super.onDestroy()
    }

    private fun finishWith(text: String, startId: Int) {
        notifyNow(buildNotification(text, ongoing = false))
        stopForeground(STOP_FOREGROUND_REMOVE)
        releaseMulticastLock()
        // Only the start that owns this session may stop the
        // service (stopSelf() would also kill a session started
        // after this one — impossible behind the gate, but the
        // startId makes the ownership explicit and race-free).
        stopSelfResult(startId)
    }

    private fun notifyNow(notification: android.app.Notification) {
        // Android 13+: posting requires the runtime permission (the
        // user is asked at Sync-tap time from the activity). The
        // foreground-service notification itself is exempt and always
        // posted via startForeground; this guard covers updates.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        getSystemService(NotificationManager::class.java)
            ?.notify(NOTIFICATION_ID, notification)
    }

    private fun buildNotification(text: String, ongoing: Boolean): android.app.Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            OPEN_ACTIVITY_REQUEST_CODE,
            Intent(this, dev.essencia.mobile.EssenciaActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(
                EssenciaIcons.resource(EssenciaIcons.savedIconPack(this), UiIcon.Sync),
            )
            .setContentTitle("Sync")
            .setContentText(text)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
        if (ongoing) {
            val cancelIntent = PendingIntent.getService(
                this,
                1,
                Intent(this, SyncService::class.java).setAction(ACTION_CANCEL),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(
                NotificationCompat.Action.Builder(null, "Cancel", cancelIntent).build(),
            )
        }
        return builder.build()
    }

    private fun acquireMulticastLock() {
        try {
            val wifi = getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wifi.createMulticastLock(LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            // Discovery may still work without the lock on some devices;
            // the session itself will fail honestly if not.
            multicastLock = null
        }
    }

    private fun releaseMulticastLock() {
        try {
            multicastLock?.release()
        } catch (e: Exception) {
            // Already released.
        }
        multicastLock = null
    }

    companion object {
        const val ACTION_CANCEL = "dev.essencia.mobile.sync.CANCEL"
        const val EXTRA_PEER_NODE_ID = "dev.essencia.mobile.sync.PEER_NODE_ID"

        private const val CHANNEL_ID = "sync"
        private const val NOTIFICATION_ID = 41

        /** Open-app PendingIntent request code (2026-12-30 routing
         *  handout): disjoint from the other activity deep-links. */
        internal const val OPEN_ACTIVITY_REQUEST_CODE = 1
        private const val BLOB_DIR_NAME = "blobs"
        private const val LOCK_TAG = "essencia-sync"
        private const val STATUS_POLL_MS = 500L
    }
}
