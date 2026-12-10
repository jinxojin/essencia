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
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.Future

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
    private val futures = mutableListOf<Future<*>>()

    @Volatile
    private var sessionRunning = false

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
            } catch (e: Exception) {
                // Nothing to surface: the session is ending regardless.
            }
            return START_NOT_STICKY
        }

        // Must reach the foreground state promptly after
        // startForegroundService, before any validation below.
        startForeground(
            NOTIFICATION_ID,
            buildNotification("Preparing sync…", ongoing = true),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )

        val peerNodeId = intent?.getStringExtra(EXTRA_PEER_NODE_ID)
        val core = SyncStateHolder.core
        val transport = SyncStateHolder.transport
        if (peerNodeId.isNullOrBlank() || core == null || transport == null) {
            finishWith("Sync failed: workspace or paired device unavailable")
            return START_NOT_STICKY
        }

        sessionRunning = true
        acquireMulticastLock()

        // Status poller: refreshes the notification from the live
        // transport snapshot while the session runs.
        futures += executor.submit {
            while (sessionRunning) {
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

        futures += executor.submit {
            val finalText = try {
                val blobDir = File(filesDir, BLOB_DIR_NAME).apply { mkdirs() }
                // Wanted = blob hashes referenced by local captures
                // whose files are missing here (ADR-0006 §6). The
                // transport re-verifies every hash on send/receive.
                val wanted = core.listCaptures(500u)
                    .flatMap { capture ->
                        listOfNotNull(capture.audioAsset, capture.imageAsset)
                    }
                    .filter { hash -> !File(blobDir, hash).exists() }
                    .distinct()
                val outcome = transport.syncPeer(
                    peerNodeId,
                    blobDir.absolutePath,
                    wanted,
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
            sessionRunning = false
            finishWith(finalText)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        sessionRunning = false
        try {
            SyncStateHolder.transport?.cancel()
        } catch (e: Exception) {
            // Best effort only.
        }
        futures.forEach { it.cancel(true) }
        executor.shutdownNow()
        releaseMulticastLock()
        super.onDestroy()
    }

    private fun finishWith(text: String) {
        notifyNow(buildNotification(text, ongoing = false))
        stopForeground(STOP_FOREGROUND_REMOVE)
        releaseMulticastLock()
        stopSelf()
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
