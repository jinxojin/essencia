package dev.essencia.mobile.localapi

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.essencia.mobile.identity.DeviceIdentityStore
import dev.essencia.mobile.sync.SyncStateHolder
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_mobile.LocalApiHandle
import uniffi.essencia_mobile.generateLocalApiToken
import uniffi.essencia_mobile.newLocalApiHandle

/**
 * User-started foreground local API server (ADR-0105 phase 2c,
 * PRINCIPLES §7): owns the persistent low-priority notification and the
 * Stop action, then drives the blocking `LocalApiHandle.start/stop` on
 * a worker thread. Default OFF — nothing listens until the user flips
 * the Settings > Local API toggle. Reuses `SyncStateHolder.core` when
 * the app process has the workspace open; otherwise cold-opens an owned
 * `CoreHandle` and closes it on stop. Strictly read-only in v1; no
 * polling loop, alarm, or background start anywhere in the shell.
 */
class LocalApiService : Service() {

    // One worker serializes every start/stop transition; the FFI calls
    // block (bind/join) and must never run on the main thread.
    private val executor = Executors.newSingleThreadExecutor()

    // FIFO queue order: the newest startId wins. Tasks queued ahead of
    // a newer command bail out when they notice they were superseded
    // (instead of racing a second bind), and the winner's finishWith
    // owns stopSelfResult.
    private val latestStartId = AtomicInteger(0)

    @Volatile
    private var handle: LocalApiHandle? = null

    // Cold-opened workspace handle owned by this service (no
    // SyncStateHolder entry). Null on the warm holder path; closed when
    // the server stops.
    @Volatile
    private var ownedCore: CoreHandle? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Local API",
            NotificationManager.IMPORTANCE_LOW,
        )
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId.set(startId)
        // Must reach the foreground state promptly after
        // startForegroundService, before any validation below.
        val stopRequested = intent?.action == ACTION_STOP
        startForeground(
            NOTIFICATION_ID,
            if (stopRequested) {
                buildNotification("Stopping local API…", ongoing = false)
            } else {
                buildNotification("Starting local API…", ongoing = true)
            },
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
        try {
            executor.execute {
                if (startId != latestStartId.get()) {
                    // Superseded by a newer start/restart command.
                    return@execute
                }
                try {
                    if (stopRequested) {
                        stopServer()
                        finishWith("Local API stopped", startId)
                    } else {
                        LocalApiStateHolder.set(LocalApiUiStatus(starting = true))
                        startServer(startId)
                    }
                } catch (e: Exception) {
                    LocalApiStateHolder.set(
                        LocalApiUiStatus(starting = false, error = e.message),
                    )
                    finishWith(
                        "Local API failed: ${e.message ?: "unknown error"}",
                        startId,
                    )
                }
            }
        } catch (e: RejectedExecutionException) {
            // Destroyed concurrently (onDestroy shut the executor
            // down): nothing left to run.
        }
        return START_NOT_STICKY
    }

    /**
     * Reads fresh settings, ensures a bearer token exists (generating +
     * persisting one on first start), and (re)starts the server. A
     * config or token change restarts in place — the FFI `start` stops
     * the previous listener first. On success the service keeps running
     * to host the foreground session.
     */
    private fun startServer(startId: Int) {
        if (startId != latestStartId.get()) return
        val store = LocalApiStore(applicationContext)
        val settings = store.loadSettings()
        val token = store.loadToken() ?: generateLocalApiToken().also { store.saveToken(it) }
        val core = resolveCore() ?: run {
            LocalApiStateHolder.set(
                LocalApiUiStatus(starting = false, error = "workspace unavailable"),
            )
            finishWith("Local API failed: workspace unavailable", startId)
            return
        }
        val current = handle ?: newLocalApiHandle(core).also { handle = it }
        val blobDir = File(filesDir, BLOB_DIR_NAME).apply { mkdirs() }
        runCatching {
            current.start(
                LocalApiRules.bindAddress(settings.bindMode, settings.port),
                token,
                blobDir.absolutePath,
            )
        }.exceptionOrNull()?.let { error ->
            LocalApiStateHolder.set(
                LocalApiUiStatus(starting = false, error = error.message),
            )
            finishWith("Local API failed to start: ${error.message ?: "error"}", startId)
            return
        }
        val status = current.status()
        LocalApiStateHolder.set(
            LocalApiUiStatus(running = status.running, bindAddr = status.bindAddr),
        )
        notifyNow(
            buildNotification("Listening on ${status.bindAddr} · Read-only", ongoing = true),
        )
    }

    private fun stopServer(error: String? = null) {
        val hadServer = handle != null || ownedCore != null
        runCatching { handle?.stop() }
        handle = null
        runCatching { ownedCore?.close() }
        ownedCore = null
        if (error != null) {
            LocalApiStateHolder.set(LocalApiUiStatus(error = error))
        } else if (hadServer || LocalApiStateHolder.status.value.error == null) {
            LocalApiStateHolder.clear()
        }
    }

    /**
     * The live holder workspace when the app process has it open;
     * otherwise a cold-opened owned handle, closed by [stopServer].
     */
    private fun resolveCore(): CoreHandle? {
        SyncStateHolder.core?.let { return it }
        val identity = DeviceIdentityStore(applicationContext).load() ?: return null
        val core = CoreHandle.open(
            File(filesDir, "essencia.db").absolutePath,
            identity.deviceId,
            identity.vaultKeyBase64,
        )
        ownedCore = core
        return core
    }

    private fun finishWith(text: String, startId: Int) {
        if (startId != latestStartId.get()) return
        notifyNow(buildNotification(text, ongoing = false))
        stopForeground(STOP_FOREGROUND_REMOVE)
        // Only the start that owns this session may stop the service
        // (the startId makes the ownership explicit and race-free).
        stopSelfResult(startId)
    }

    private fun notifyNow(notification: android.app.Notification) {
        // Android 13+: posting updates requires the runtime permission
        // (asked at toggle time from the Settings page). The foreground
        // notification itself is exempt and always posted via
        // startForeground; this guard covers updates only.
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
            .setContentTitle("Essencia local API")
            .setContentText(text)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
        if (ongoing) {
            val stopIntent = PendingIntent.getService(
                this,
                1,
                Intent(this, LocalApiService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(
                NotificationCompat.Action.Builder(null, "Stop", stopIntent).build(),
            )
        }
        return builder.build()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15+ caps dataSync foreground services at 6 h / 24 h
        // and faults the app unless the service stops promptly here.
        // Omit super.onTimeout(...) to stay free of NewApi lint below API 35.
        latestStartId.incrementAndGet()
        stopServer(
            error = "Stopped after Android's 6-hour background limit. Start again when needed.",
        )
        notifyNow(
            buildNotification(
                "Local API stopped (Android 6-hour limit)",
                ongoing = false,
            ),
        )
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    override fun onDestroy() {
        // The shutdown join is bounded (oneshot signal + accept-loop
        // exit); in-flight connections finish naturally in the runtime.
        stopServer()
        executor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "dev.essencia.mobile.localapi.STOP"

        private const val CHANNEL_ID = "local_api"
        private const val NOTIFICATION_ID = 42
        private const val BLOB_DIR_NAME = "blobs"
    }
}