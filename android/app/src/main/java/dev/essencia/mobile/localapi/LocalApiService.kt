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
import dev.essencia.mobile.home.TaskReminderScheduler
import dev.essencia.mobile.identity.loadIdentityOrNull
import dev.essencia.mobile.sync.AutoSync
import dev.essencia.mobile.sync.SyncStateHolder
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.UiIcon
import dev.essencia.mobile.widget.NextTaskWidgetRefresher
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import uniffi.essencia_core.CoreHandle
import uniffi.essencia_mobile.LocalApiClientObserver
import uniffi.essencia_mobile.LocalApiHandle
import uniffi.essencia_mobile.LocalApiMutationKindFfi
import uniffi.essencia_mobile.LocalApiMutationObserver
import uniffi.essencia_mobile.LocalApiScopesFfi
import uniffi.essencia_mobile.generateLocalApiToken
import uniffi.essencia_mobile.newLocalApiHandle

/**
 * User-started foreground local API server (ADR-0105 phase 2c,
 * PRINCIPLES §7; ADR-0106 mutable scopes): owns the persistent
 * low-priority notification and the Stop action, then drives the
 * blocking `LocalApiHandle.start/stop` on a worker thread. Default OFF
 * — nothing listens until the user flips the Settings > Local API
 * toggle. Reuses `SyncStateHolder.core` when the app process has the
 * workspace open; otherwise cold-opens an owned `CoreHandle` and closes
 * it on stop. No polling loop, alarm, or background start anywhere in
 * the shell: the ADR-0106 mutation observer debounces (~250 ms) into
 * one widget/reminder/sync refresh per batch.
 */
class LocalApiService : Service() {

    // One worker serializes every start/stop transition; the FFI calls
    // block (bind/join) and must never run on the main thread.
    private val executor = Executors.newSingleThreadExecutor()

    // Mutation refresh debouncer (ADR-0106): the FFI observer fires on
    // the local API's tokio runtime; kinds accumulate into one set and
    // a single scheduled task drains it after MUTATION_DEBOUNCE_MS, so
    // a burst of writes refreshes exactly once per distinct family.
    private val refreshExecutor = Executors.newSingleThreadScheduledExecutor()
    private val pendingMutations = linkedSetOf<LocalApiMutationKindFfi>()
    private val refreshLock = Any()

    @Volatile
    private var refreshScheduled = false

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

    // Serializes the teardown-target swap in [stopServer]: every stop
    // path (worker dispatch, onTimeout, onDestroy) owns the targets it
    // takes, so concurrent paths never stop/close the same handle twice.
    private val teardownLock = Any()

    // Set synchronously in [onTimeout] before stopSelf: the timeout error
    // is published right there, the blocking teardown runs on a dedicated
    // worker, and onDestroy preserves the error instead of clearing it.
    @Volatile
    private var timedOut = false

    /**
     * The FFI observer (ADR-0106): one notification per committed
     * mutation, already debounced Rust-side to post-lock events. This
     * side only accumulates kinds — the drain owns the refresh.
     */
    private val mutationObserver = object : LocalApiMutationObserver {
        override fun onMutation(kind: LocalApiMutationKindFfi) {
            val shouldSchedule = synchronized(refreshLock) {
                pendingMutations += kind
                if (refreshScheduled) {
                    false
                } else {
                    refreshScheduled = true
                    true
                }
            }
            if (!shouldSchedule) return
            runCatching {
                refreshExecutor.schedule(
                    { drainMutations() },
                    MUTATION_DEBOUNCE_MS,
                    TimeUnit.MILLISECONDS,
                )
            }
        }
    }

    /**
     * Client-activity observer (ADR-0108 phase 2): one sanitized
     * (client label, surface) pair per authenticated request, fired
     * strictly post-auth on the local API's runtime thread. The shell
     * only records it into [LocalApiStateHolder] — never blocks, never
     * sees tokens, headers, or payloads.
     */
    private val clientObserver = object : LocalApiClientObserver {
        override fun onClientActivity(clientName: String, surface: String) {
            LocalApiStateHolder.recordClientActivity(clientName, surface)
        }
    }

    /** Drains the pending kinds: one refresh per distinct family into
     *  the scaffold collector, then widget + reminders + auto-sync once
     *  for the whole batch. */
    private fun drainMutations() {
        val kinds = synchronized(refreshLock) {
            refreshScheduled = false
            val drained = pendingMutations.toSet()
            pendingMutations.clear()
            drained
        }
        if (kinds.isEmpty()) return
        kinds.forEach(LocalApiStateHolder::recordMutation)
        val context = applicationContext
        NextTaskWidgetRefresher.refresh(context)
        TaskReminderScheduler.rescheduleAsync(context)
        AutoSync.schedule(context)
    }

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
        // Icon-pack refresh (2026-12-24 audit): re-post the ongoing
        // notification with the new pack's glyph. The server, the
        // startId ownership, and any in-flight start/stop stay
        // untouched — this action never restarts anything.
        if (intent?.action == ACTION_REFRESH_NOTIFICATION) {
            runCatching { executor.execute { refreshNotificationForIconPack() } }
            return START_NOT_STICKY
        }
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
                        startServer(startId, intent)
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
     * Reads fresh settings (including the ADR-0106 scope flags), ensures
     * a bearer token exists (generating + persisting one on first
     * start), and (re)starts the server with the observer registered. A
     * config, token, or scope change restarts in place — the FFI start
     * stops the previous listener first. On success the service keeps
     * running to host the foreground session.
     *
     * [intent] may carry the ADR-0108 phase 4 onboarding overrides
     * ([EXTRA_BIND_MODE], [EXTRA_READ_ONLY]): they apply to THIS start
     * only and are never persisted — the tour must never mutate the
     * owner's saved scope flags.
     */
    private fun startServer(startId: Int, intent: Intent?) {
        if (startId != latestStartId.get()) return
        val store = LocalApiStore(applicationContext)
        val settings = store.loadSettings()
        val bindOverride = intent?.getStringExtra(EXTRA_BIND_MODE)
            ?.let { name -> LocalApiBindMode.entries.firstOrNull { it.name == name } }
        val effectiveSettings = bindOverride?.let { settings.copy(bindMode = it) }
            ?: settings
        val readOnlyOverride = intent?.getBooleanExtra(EXTRA_READ_ONLY, false) == true
        val write = effectiveSettings.writeEnabled && !readOnlyOverride
        val update = effectiveSettings.updateEnabled && !readOnlyOverride
        val delete = effectiveSettings.deleteEnabled && !readOnlyOverride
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
        val scopes = LocalApiScopesFfi(
            write = write,
            update = update,
            delete = delete,
        )
        runCatching {
            current.startWithScopes(
                LocalApiRules.bindAddress(effectiveSettings.bindMode, effectiveSettings.port),
                token,
                blobDir.absolutePath,
                scopes,
                mutationObserver,
                // ADR-0108 phase 2: post-auth client-activity signal
                // feeds the "clients seen" onboarding state (phase 3).
                clientObserver,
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
            LocalApiUiStatus(
                running = status.running,
                bindAddr = status.bindAddr,
                scopes = status.scopes,
            ),
        )
        notifyNow(
            buildNotification(
                "Listening on ${status.bindAddr} · " +
                    LocalApiRules.scopeChipLabel(write, update, delete),
                ongoing = true,
            ),
            ongoing = true,
        )
    }

    // [preserveError] keeps a status error already published by the
    // timeout path: teardown never clears the 6-hour-limit message.
    private fun stopServer(error: String? = null, preserveError: Boolean = false) {
        // Take the teardown targets exactly once: whichever stop path
        // grabs a target owns its stop/close, so the worker dispatch,
        // onTimeout, and onDestroy can race without double-closing.
        val stoppingHandle: LocalApiHandle?
        val stoppingCore: CoreHandle?
        synchronized(teardownLock) {
            stoppingHandle = handle
            stoppingCore = ownedCore
            handle = null
            ownedCore = null
        }
        val hadServer = stoppingHandle != null || stoppingCore != null
        runCatching { stoppingHandle?.stop() }
        runCatching { stoppingCore?.close() }
        // A stopped server fires no more mutations: drop any pending
        // batch so a later start never refreshes on stale events.
        synchronized(refreshLock) {
            refreshScheduled = false
            pendingMutations.clear()
        }
        if (error != null) {
            LocalApiStateHolder.set(LocalApiUiStatus(error = error))
        } else if (!preserveError && (hadServer || LocalApiStateHolder.status.value.error == null)) {
            LocalApiStateHolder.clear()
        }
    }

    /**
     * The live holder workspace when the app process has it open;
     * otherwise a cold-opened owned handle, closed by [stopServer].
     * A previously cold-opened owned handle is reused on restart —
     * opening a fresh one here would overwrite [ownedCore] and leak
     * that SQLite connection (every restart re-runs this).
     */
    private fun resolveCore(): CoreHandle? {
        SyncStateHolder.core?.let { return it }
        ownedCore?.let { return it }
        val identity = loadIdentityOrNull(applicationContext) ?: return null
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

    /** Re-posts the running notification with the current icon-pack
      *  glyph (2026-12-24 audit). Uses live [status.scopes] so a
      *  temporary override (e.g. ADR-0108 phase 4 read-only start)
      *  never reverts to persisted settings. A stopped server has no
      *  notification to refresh — the call is a no-op. */
    private fun refreshNotificationForIconPack() {
        val status = LocalApiStateHolder.status.value
        if (!status.running) return
        val liveScopes = status.scopes.mapTo(mutableSetOf()) { it.lowercase() }
        notifyNow(
            buildNotification(
                "Listening on ${status.bindAddr} · " +
                    LocalApiRules.scopeChipLabel(
                        write = "write" in liveScopes,
                        update = "update" in liveScopes,
                        delete = "delete" in liveScopes,
                    ),
                ongoing = true,
            ),
            ongoing = true,
        )
    }

    private fun notifyNow(notification: android.app.Notification, ongoing: Boolean = false) {
        // Ongoing updates go through startForeground, which is exempt
        // from the POST_NOTIFICATIONS runtime permission: on Android
        // 13+ with the permission denied, a plain notify() would be
        // dropped and the notification stuck at "Starting local API…".
        if (ongoing) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
            return
        }
        // Android 13+: posting updates requires the runtime permission
        // (asked at toggle time from the Settings page). The foreground
        // notification itself is exempt and always posted via
        // startForeground; this guard covers non-ongoing updates only.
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
        // Deep-link (2026-12-28 on-device handout): the tap reopens the
        // scaffold at Settings > Local API. Request code 3 stays distinct
        // from the shared code-0 activity PendingIntent family (sync,
        // capture, meeting, reminders) — filterEquals ignores extras, so
        // a shared code let the last writer clobber this tap's mode.
        val openIntent = PendingIntent.getActivity(
            this,
            OPEN_ACTIVITY_REQUEST_CODE,
            Intent(this, dev.essencia.mobile.EssenciaActivity::class.java)
                .putExtra(
                    dev.essencia.mobile.EssenciaActivity.EXTRA_MODE,
                    dev.essencia.mobile.EssenciaActivity.MODE_LOCAL_API,
                )
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP,
                ),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            // Branded API glyph (2026-12-22 capture): the platform
            // upload arrow read as a placeholder in the status bar.
            .setSmallIcon(EssenciaIcons.resource(EssenciaIcons.savedIconPack(this), UiIcon.Api))
            // 2026-12-28 handout: the shade header already brands the
            // app ("Essencia Dev") — the title drops the duplicate.
            .setContentTitle("Local API")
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
        // Publish the timeout error synchronously, before stopSelf: the
        // immediate onDestroy teardown must preserve this message instead
        // of clearing it (stopServer's preserveError = timedOut).
        timedOut = true
        LocalApiStateHolder.set(LocalApiUiStatus(error = TIMEOUT_ERROR))
        // The blocking FFI stop / owned-core close must never run on the
        // main thread: a dedicated daemon thread, so the executor
        // shutdownNow() in onDestroy cannot drop the teardown (the
        // take-once swap in stopServer keeps any concurrent path harmless).
        Thread(
            { stopServer(preserveError = true) },
            "essencia-api-timeout-teardown",
        ).apply {
            isDaemon = true
            start()
        }
        // Prompt foreground shutdown on this thread: the service must
        // leave the foreground state immediately.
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
        // When onTimeout fired it owns the teardown on its dedicated
        // worker: don't block the main thread with a second teardown and
        // never clear the published timeout error. The shutdown join is
        // bounded (oneshot signal + accept-loop exit); in-flight
        // connections finish naturally in the runtime.
        if (!timedOut) {
            stopServer()
        }
        executor.shutdownNow()
        refreshExecutor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "dev.essencia.mobile.localapi.STOP"

        /** Open-app PendingIntent request code (2026-12-30 routing
          *  handout): the Local API deep-link keeps code 3, disjoint from
          *  capture 0, sync 1, reminders 2, tape 4, and the tape tile 5. */
        internal const val OPEN_ACTIVITY_REQUEST_CODE = 3

        /** Icon-pack switch refresh (2026-12-24 audit): rebuild and
          *  re-post the ongoing notification with the new pack's glyph.
          *  The server itself never restarts for this action. */
        const val ACTION_REFRESH_NOTIFICATION =
            "dev.essencia.mobile.localapi.REFRESH_NOTIFICATION"

        /** ADR-0108 phase 4 onboarding override: bind mode name for this
          *  start only (never persisted to LocalApiStore). */
        const val EXTRA_BIND_MODE = "dev.essencia.mobile.localapi.BIND_MODE"

        /** ADR-0108 phase 4 onboarding override: force read-only scopes
          *  for this start only — the persisted ADR-0106 scope flags stay
          *  exactly as the owner saved them. */
        const val EXTRA_READ_ONLY = "dev.essencia.mobile.localapi.READ_ONLY"

        private const val CHANNEL_ID = "local_api"
        private const val NOTIFICATION_ID = 42
        private const val BLOB_DIR_NAME = "blobs"

        /** Android 15+ 6-hour dataSync cap message: published
         *  synchronously in [onTimeout] so the immediate onDestroy
         *  teardown preserves it instead of clearing it. */
        private const val TIMEOUT_ERROR =
            "Stopped after Android's 6-hour background limit. Start again when needed."

        /** ADR-0106 mutation debounce window: a burst of writes drains
         *  as one refresh batch after this quiet period. */
        private const val MUTATION_DEBOUNCE_MS = 250L
    }
}