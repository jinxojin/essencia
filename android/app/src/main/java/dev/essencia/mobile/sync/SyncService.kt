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
import dev.essencia.mobile.identity.DeviceIdentityStore
import java.io.File
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_mobile.TransportHandle
import uniffi.essencia_mobile.newTransportHandle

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

        // Must reach the foreground state promptly after
        // startForegroundService, before any validation below.
        startForeground(
            NOTIFICATION_ID,
            buildNotification("Preparing sync…", ongoing = true),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )

        val requestedPeer = intent?.getStringExtra(EXTRA_PEER_NODE_ID)
        // Resolution (holder pair, or cold-open owned pair for the
        // app-shortcut background sync) runs on the worker: opening
        // the vault must not block the main thread past the prompt
        // startForeground above.
        try {
            futures += executor.submit {
                try {
                    val resolved = resolveCoreTransport()
                    if (resolved == null) {
                        finishWith("Sync failed: workspace or paired device unavailable", startId)
                        return@submit
                    }
                    val (core, transport) = resolved
                    val peerNodeId = requestedPeer?.takeIf { it.isNotBlank() }
                        ?: try {
                            core.pairedDevices().firstOrNull { it.nodeId != null }?.nodeId
                        } catch (e: Exception) {
                            null
                        }
                    if (peerNodeId.isNullOrBlank()) {
                        closeOwnedColdHandles()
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

                    var inboundChanges = false
                    val finalText = try {
                        val blobDir = File(filesDir, BLOB_DIR_NAME).apply { mkdirs() }
                        // No shell-computed wanted list: the transport runs
                        // the blob phase AFTER the batches (`BatchesDone`)
                        // and recomputes wants from the post-batch workspace
                        // filtered by the synced SyncPrefs, so media and
                        // prefs synced in this session take effect in the
                        // same session. Hashes are re-verified on transfer.
                        val outcome = transport.syncPeer(
                            peerNodeId,
                            blobDir.absolutePath,
                            emptyList(),
                        )
                        inboundChanges = syncHasInboundChanges(
                            outcome.applied,
                            outcome.blobsReceived,
                        )
                        if (outcome.cancelled) {
                            "Sync cancelled"
                        } else {
                            "Sync finished: ${outcome.applied} applied, " +
                                "${outcome.blobsReceived} blob(s) received"
                        }
                    } catch (e: Exception) {
                        "Sync failed: ${e.message ?: "unknown error"}"
                    }
                    sessionActive.set(false)
                    closeOwnedColdHandles()
                    // Desktop-side task edits may have landed: refresh
                    // the next-task widget and re-arm the reminder
                    // chain after the cold handles are closed so both
                    // refreshers can reopen the vault themselves
                    // (ADR-0097/0099). Runs off the main thread here.
                    if (inboundChanges) refreshAfterInboundSync(applicationContext)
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
        val identity = DeviceIdentityStore(applicationContext).load() ?: return null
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
            0,
            Intent(this, dev.essencia.mobile.MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Essencia sync")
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
        private const val BLOB_DIR_NAME = "blobs"
        private const val LOCK_TAG = "essencia-sync"
        private const val STATUS_POLL_MS = 500L
    }
}
