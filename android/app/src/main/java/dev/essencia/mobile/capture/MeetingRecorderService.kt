package dev.essencia.mobile.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.essencia.mobile.EssenciaActivity
import dev.essencia.mobile.home.CaptureProcessor
import dev.essencia.mobile.identity.loadIdentityOrNull
import dev.essencia.mobile.sync.AutoSync
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.UiIcon
import dev.essencia.mobile.widget.MeetingSurfaceRefresher
import dev.essencia.mobile.widget.MeetingWidgetRefresher
import dev.essencia.mobile.widget.MeetingWidgetTicker
import dev.essencia.mobile.widget.NextTaskWidgetRefresher
import java.io.File
import java.lang.ref.WeakReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.essencia_core.CoreHandle

/**
 * Pure notification spec for the ongoing meeting recording (2026-12-28
 * handout): active recording ticks inside SystemUI via the native
 * chronometer — zero service wakeups and no 1 Hz timer loop for the
 * notification — while a pause freezes the text at "Paused · MM:SS" and
 * resuming rebases the chronometer so the paused gap never counts. (The
 * homescreen Tape widget runs its own screen-gated 1 Hz partial tick;
 * see MeetingWidgetTicker.) Unit-tested by MeetingNotificationSpecTest.
 */
internal data class MeetingNotificationSpec(
    val contentText: String,
    val usesChronometer: Boolean,
    val showWhen: Boolean,
    val whenMs: Long,
    val isPaused: Boolean,
)

internal fun meetingNotificationSpec(
    starting: Boolean,
    paused: Boolean,
    elapsedMs: Long,
    markerCount: Int,
    nowWallMs: Long,
): MeetingNotificationSpec {
    if (starting) {
        return MeetingNotificationSpec(
            // 2026-12-28 bundle: the shade copy trims to the moment —
            // the chronometer carries the state, no duplicate wording.
            contentText = "Starting…",
            usesChronometer = false,
            showWhen = false,
            whenMs = nowWallMs,
            isPaused = false,
        )
    }
    val markerSuffix = when (markerCount) {
        0 -> ""
        1 -> " · 1 marker"
        else -> " · $markerCount markers"
    }
    return if (paused) {
        MeetingNotificationSpec(
            contentText = "Paused · ${formatMeetingTimestamp(elapsedMs)}$markerSuffix",
            usesChronometer = false,
            showWhen = false,
            whenMs = nowWallMs,
            isPaused = true,
        )
    } else {
        // Active recording (2026-12-28 bundle): the native chronometer
        // carries the state — no duplicate "Recording" body line. The
        // body shows only the marker tally when markers exist.
        val activeText = when (markerCount) {
            0 -> ""
            1 -> "1 marker"
            else -> "$markerCount markers"
        }
        MeetingNotificationSpec(
            contentText = activeText,
            usesChronometer = true,
            showWhen = true,
            // NotificationCompat.Builder.setWhen takes WALL-CLOCK epoch ms
            // (System.currentTimeMillis()), NOT SystemClock.elapsedRealtime().
            whenMs = (nowWallMs - elapsedMs).coerceAtLeast(0L),
            isPaused = false,
        )
    }
}

/**
 * The recording notification's open-app deep-link shape (2026-12-30
 * routing handout), split out so a pure JVM test pins it without an
 * Intent: request code 4 stays disjoint from the other activity
 * deep-links (capture 0, sync 1, reminders 2, local API 3, tape tile 5)
 * because PendingIntent identity ignores extras, and the flags make the
 * tap land on a fresh task instead of resuming a stale one.
 */
internal data class MeetingOpenActivitySpec(
    val requestCode: Int,
    val modeExtra: String,
    val flags: Int,
)

/** The tape notification's open-app spec. Pure — unit-tested. */
internal fun meetingOpenActivitySpec(): MeetingOpenActivitySpec = MeetingOpenActivitySpec(
    requestCode = 4,
    modeExtra = EssenciaActivity.EXTRA_MODE,
    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP,
)

/**
 * Meeting recording foreground service (ADR-0111 Phase 1 Slice B): owns
 * the [StreamingWavWriter] session, the IMPORTANCE_LOW
 * "meeting_recording" notification (Pause/Resume, Add marker, Stop
 * actions; the content intent reopens [MeetingRecorderSheet]), and the
 * PARTIAL_WAKE_LOCK scoped strictly to the ACTIVE recording — taken when
 * recording starts, released on pause/stop/discard, never held while
 * paused, processing, or idle (ADR-0111 §6 battery honesty).
 *
 * Save/Discard run app-side through [MeetingRecorderController] so the
 * core write, cleanup, and auto-process enqueue stay on the scaffold
 * scope; a killed process leaves the draft on disk for the orphaned
 * recovery banner.
 */
class MeetingRecorderService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Tape recording",
            NotificationManager.IMPORTANCE_LOW,
        )
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        serviceInstance = WeakReference(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startSession(null)
            ACTION_START_SEEDED ->
                startSession(intent.getStringExtra(EXTRA_SEED_WAV_PATH)?.let(::File))
            ACTION_PAUSE -> pauseSession()
            ACTION_RESUME -> resumeSession()
            ACTION_ADD_MARKER -> addMarker(
                intent.getStringExtra(EXTRA_LABEL).orEmpty(),
                intent.getBooleanExtra(EXTRA_HAPTIC, false),
            )
            ACTION_EDIT_MARKER ->
                editMarkerLabel(
                    intent.getStringExtra(EXTRA_MARKER_ID).orEmpty(),
                    intent.getStringExtra(EXTRA_LABEL).orEmpty(),
                )
            ACTION_STOP -> stopSession()
            ACTION_STOP_AND_SAVE -> stopAndSaveSession()
            ACTION_DISCARD -> discardSession()
            // Unknown action: nothing to do; never start a session.
            else -> Unit
        }
        return START_NOT_STICKY
    }

    // -- Session lifecycle (main thread; state lock guards the reads the
    // UI/controller make from elsewhere) ------------------------------

    private fun startSession(seedWav: File?) {
        // Must reach the foreground state promptly after
        // startForegroundService, before any validation below.
        startForeground(
            NOTIFICATION_ID,
            buildNotification(
                meetingNotificationSpec(
                    starting = true,
                    paused = false,
                    elapsedMs = 0L,
                    markerCount = 0,
                    nowWallMs = System.currentTimeMillis(),
                ),
            ),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
        )
        if (isSessionActive()) {
            // Duplicate start: the live session stays, state re-asserts.
            updateNotification()
            refreshSurfaces()
            return
        }
        val writer = StreamingWavWriter(this)
        val sessionId = "meeting-${System.currentTimeMillis()}"
        val draftsDir = StreamingWavWriter.draftsDir(filesDir)
        // Register the session BEFORE the reader thread exists: a mic
        // fault inside the start window races this block, and the
        // callback only ends a session that is actually live
        // ([stateLock] serializes both sides).
        synchronized(stateLock) {
            activeWriter = writer
            activeSessionId = sessionId
            sessionActive = true
            paused = false
            startError = null
            _sessionVersion.update { it + 1 }
        }
        // Unexpected mic preemption (deep-sweep v2): the writer reports
        // a mid-session EOF/throw so the service releases the wake lock,
        // ends the session, shows an honest error, and refreshes every
        // surface — the partial draft stays on disk for the
        // orphaned-draft banner. The release runs under [stateLock] so it
        // cannot race [startSession]'s acquire.
        val onUnexpectedStop = {
            synchronized(stateLock) {
                releaseWakeLock()
                sessionActive = false
                activeWriter = null
                activeSessionId = null
                paused = false
                startError = "Microphone was interrupted by another app."
                _sessionVersion.update { it + 1 }
            }
            endWidgetTicking()
            refreshSurfaces()
            stopSelf()
        }
        val started = if (seedWav == null) {
            writer.start(sessionId, draftsDir, onUnexpectedStop)
        } else {
            writer.startSeeded(sessionId, draftsDir, seedWav, onUnexpectedStop)
        }
        if (!started) {
            synchronized(stateLock) {
                activeWriter = null
                activeSessionId = null
                sessionActive = false
                paused = false
                startError = "Microphone could not start recording."
                _sessionVersion.update { it + 1 }
            }
            stopSelf()
            return
        }
        // Wake lock only for the active recording (ADR-0111 §6), and the
        // liveness check plus the acquire are one atomic step under
        // [stateLock]: the mic can fault inside the start window, and a
        // fault landing between the check and the acquire would release a
        // lock that was never taken (or strand one the owner already took).
        synchronized(stateLock) {
            // A fault already ended the session (the callback cleared it):
            // never wake-lock or relabel a dead writer.
            if (!sessionActive || activeWriter !== writer || !writer.isRecording) {
                stopSelf()
                return
            }
            acquireWakeLock()
        }
        updateNotification()
        refreshSurfaces()
        // Session live: arm the widget tick and the screen-on refresh.
        registerScreenOnReceiver()
        MeetingWidgetTicker.start(this)
    }

    private fun pauseSession() = synchronized(stateLock) {
        val writer = activeWriter ?: return@synchronized
        paused = true
        writer.pause()
        _sessionVersion.update { it + 1 }
        // Paused: not actively recording — the lock is released and the
        // widget timer freezes (the 1 Hz tick stops with it).
        releaseWakeLock()
        updateNotification()
        refreshSurfaces()
        MeetingWidgetTicker.stop()
    }

    private fun resumeSession() = synchronized(stateLock) {
        val writer = activeWriter ?: return@synchronized
        paused = false
        writer.resume()
        _sessionVersion.update { it + 1 }
        acquireWakeLock()
        updateNotification()
        refreshSurfaces()
        MeetingWidgetTicker.start(this)
    }

    private fun addMarker(label: String, haptic: Boolean) = synchronized(stateLock) {
        val writer = activeWriter ?: return@synchronized
        // Pure timestamp markers (Tape Mode slice 3): a blank label stays
        // blank — the take's moment is the whole record. Duplicate
        // seconds are ignored so nothing bumps, vibrates, or refreshes.
        writer.addMarker(label) ?: return@synchronized
        _sessionVersion.update { it + 1 }
        if (haptic) clickOnce()
        updateNotification()
        refreshSurfaces()
    }

    private fun editMarkerLabel(id: String, label: String) = synchronized(stateLock) {
        val writer = activeWriter ?: return@synchronized
        writer.editMarkerLabel(id, label)
    }

    /** Stop recording, keep the draft on disk (the orphaned recovery
     *  banner then offers Save/Discard), release the lock, stop. */
    private fun stopSession() {
        val writer = takeSessionWriter()
        synchronized(stateLock) { releaseWakeLock() }
        writer?.let { runCatching { it.stop() } }
        endWidgetTicking()
        refreshSurfaces()
        stopSelf()
    }

    /**
     * Stop and save in one action (ADR-0111 fast entry: the widget Stop
     * button lands here). Takes the live writer and releases the wake
     * lock first, then runs the finalized draft through the same
     * NonCancellable IO save the sheet uses: cold-open the workspace
     * core, `saveMeetingNote`, close in `finally`. A saved capture
     * deletes the draft + sidecar, enqueues auto-processing, and
     * refreshes both widgets. A failed save keeps both files on disk so
     * the orphaned-draft banner can still recover them.
     */
    private fun stopAndSaveSession() {
        val writer = takeSessionWriter()
        synchronized(stateLock) { releaseWakeLock() }
        endWidgetTicking()
        refreshSurfaces()
        if (writer == null) {
            stopSelf()
            return
        }
        val appContext = applicationContext
        saveScope.launch {
            try {
                val savedId = withContext(NonCancellable + Dispatchers.IO) {
                    saveFinalizedDraft(writer, appContext) ?: return@withContext null
                } ?: return@launch
                if (AutoProcessQueue.isEnabled(appContext)) {
                    AutoProcessQueue.enqueue(appContext, savedId)
                }
                // Headless Stop-and-save (widget/notification Stop with
                // the app UI closed): queue sync here, matching the
                // ComposerContent and CaptureProcessor save paths, so a
                // widget-stopped meeting still reaches paired devices.
                AutoSync.schedule(appContext)
                NextTaskWidgetRefresher.refresh(appContext)
                MeetingSurfaceRefresher.refreshAll(appContext)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                startError = e.message ?: "could not save tape"
                _sessionVersion.update { it + 1 }
            } finally {
                // A Tape session started while this save ran owns the
                // service: never stop it out from under the new take.
                if (!MeetingRecorderService.isSessionActive()) {
                    stopSelf()
                }
            }
        }
    }

    /** Final flush + core write for one finalized draft. Returns the
      *  saved capture id, or null when there is nothing to save. Throws
      *  past the cleanup on a core failure, so the draft + sidecar stay
      *  on disk for the orphaned-draft banner. */
    private suspend fun saveFinalizedDraft(
        writer: StreamingWavWriter,
        appContext: Context,
    ): String? {
        val draft = writer.file() ?: return null
        val durationMs = writer.stop()
        val body = formatMarkersBody(writer.markers())
        val identity = loadIdentityOrNull(appContext) ?: return null
        val core = CoreHandle.open(
            File(appContext.filesDir, "essencia.db").absolutePath,
            identity.deviceId,
            identity.vaultKeyBase64,
        )
        // The old `return … finally … .also { … }` shape returned from
        // inside the try, so the .also cleanup never ran: every
        // widget/notification Stop stranded the WAV + sidecar in
        // files/meeting_drafts/ and tripped the orphaned-draft banner.
        // Assign first, clean up after the try-finally expression.
        val savedId = try {
            core.saveMeetingNote(
                title = "Tape",
                body = body,
                audioPath = draft.absolutePath,
                durationMs = durationMs.toULong(),
                blobDir = File(appContext.filesDir, "blobs").absolutePath,
            ).id
        } finally {
            runCatching { core.close() }
        }
        // Reached only when the write succeeded: a throw keeps both
        // files on disk for the orphaned-draft recovery banner.
        deleteDraftFiles(draft)
        return savedId
    }

    private fun discardSession() {
        val writer = takeSessionWriter()
        synchronized(stateLock) { releaseWakeLock() }
        writer?.discard()
        endWidgetTicking()
        refreshSurfaces()
        stopSelf()
    }

    /** Clear the session state and hand back the live writer (null when
      *  none was active). The caller owns the flush and the cleanup. */
    private fun takeSessionWriter(): StreamingWavWriter? = synchronized(stateLock) {
        val writer = activeWriter
        activeWriter = null
        activeSessionId = null
        sessionActive = false
        paused = false
        _sessionVersion.update { it + 1 }
        writer
    }

    override fun onDestroy() {
        synchronized(stateLock) { releaseWakeLock() }
        val writer = takeSessionWriter()
        // Service death never deletes a draft: stop it and leave it
        // recoverable through the orphaned-draft banner.
        writer?.let { runCatching { it.stop() } }
        endWidgetTicking()
        refreshSurfaces()
        super.onDestroy()
    }

    /** Widget + tile refresh for one state transition: both read the
      *  companion session state, so they re-render together. */
    private fun refreshSurfaces() = MeetingSurfaceRefresher.refreshAll(this)

    // -- Widget surface ticking (2026-12-29 dot-matrix polish) ---------
    //
    // The homescreen Tape widget renders its timer as a Doto bitmap the
    // launcher cannot tick by itself, so the service drives a 1 Hz
    // PARTIAL update while a session records (the notification keeps its
    // native chronometer). The receiver below re-renders the card when the
    // screen comes back on — the ticker stops on an off screen, so the
    // widget never shows a stale second. Both are session-scoped and
    // idempotent: every end path calls [endWidgetTicking].

    /** Screen-on receiver: refresh every Meeting surface, immediately tick
      *  the timer bitmap, and restart the ticker when recording. */
    private val screenOnReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refreshSurfaces()
            if (MeetingRecorderService.isSessionActive() && !MeetingRecorderService.isPaused()) {
                MeetingWidgetRefresher.tickTimer(
                    this@MeetingRecorderService,
                    MeetingRecorderService.elapsedMs(),
                )
                MeetingWidgetTicker.start(this@MeetingRecorderService)
            }
        }
    }

    private val screenOnLock = Any()
    private var screenOnRegistered = false

    /** Register the screen-on receiver once per session. Thread-safe and
      *  exception-safe: a rejected registration never breaks recording. */
    private fun registerScreenOnReceiver() {
        synchronized(screenOnLock) {
            if (screenOnRegistered) return
            screenOnRegistered = runCatching {
                ContextCompat.registerReceiver(
                    this,
                    screenOnReceiver,
                    IntentFilter(Intent.ACTION_SCREEN_ON),
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
            }.isSuccess
        }
    }

    /** Unregister the screen-on receiver. Thread-safe, idempotent, and
      *  exception-safe across stop, discard, unexpected stop, and onDestroy. */
    private fun unregisterScreenOnReceiver() {
        val shouldUnregister = synchronized(screenOnLock) {
            if (!screenOnRegistered) {
                false
            } else {
                screenOnRegistered = false
                true
            }
        }
        if (shouldUnregister) {
            runCatching { unregisterReceiver(screenOnReceiver) }
        }
    }

    /** End every widget-side tick for this session: cancel the 1 Hz timer
      *  and drop the screen-on receiver. Safe from any end path. */
    private fun endWidgetTicking() {
        MeetingWidgetTicker.stop()
        unregisterScreenOnReceiver()
    }

    /** Guarded confirmation click for a marker tap: haptics are garnish,
      *  never a failure path. */
    private fun clickOnce() {
        runCatching {
            getSystemService(VibratorManager::class.java)?.defaultVibrator
                ?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
        }
    }

    // -- Wake lock (active recording only) -----------------------------

    internal fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
        wakeLock?.acquire()
    }

    internal fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    // -- Notification --------------------------------------------------

    private fun updateNotification() {
        val spec = synchronized(stateLock) {
            meetingNotificationSpec(
                starting = false,
                paused = paused,
                elapsedMs = activeWriter?.elapsedMs() ?: 0L,
                markerCount = activeWriter?.markers()?.size ?: 0,
                nowWallMs = System.currentTimeMillis(),
            )
        }
        notifySafely(buildNotification(spec))
    }

    private fun notifySafely(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.POST_NOTIFICATIONS,
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        try {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            // POST_NOTIFICATIONS denied; the sheet stays the surface.
        }
    }

    private fun buildNotification(spec: MeetingNotificationSpec): Notification {
        val open = meetingOpenActivitySpec()
        val openIntent = PendingIntent.getActivity(
            this,
            open.requestCode,
            Intent(this, EssenciaActivity::class.java)
                .putExtra(open.modeExtra, EssenciaActivity.MODE_MEETING)
                .addFlags(open.flags),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val toggleAction = if (spec.isPaused) ACTION_RESUME else ACTION_PAUSE
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(
                EssenciaIcons.resource(
                    EssenciaIcons.savedIconPack(this),
                    UiIcon.Microphone,
                ),
            )
            .setContentTitle("Tape recording")
            .setContentText(spec.contentText)
            // Native SystemUI chronometer (2026-12-28 handout): active
            // recording ticks every second with zero service work;
            // pause freezes the text and hides the chronometer.
            .setShowWhen(spec.showWhen)
            .setUsesChronometer(spec.usesChronometer)
            .setWhen(spec.whenMs)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(
                0,
                if (spec.isPaused) "Resume" else "Pause",
                servicePendingIntent(toggleAction, 1),
            )
            .addAction(0, "Add marker", servicePendingIntent(ACTION_ADD_MARKER, 2))
            // Stop saves (ADR-0111 fast entry): the notification's one
            // Stop action must never strand a recording as an orphan
            // draft — it lands on the same stop-and-save path as the
            // widget's Stop pill.
            .addAction(0, "Stop", servicePendingIntent(ACTION_STOP_AND_SAVE, 3))
            .build()
    }

    private fun servicePendingIntent(action: String, requestCode: Int): PendingIntent =
        PendingIntent.getService(
            this,
            requestCode,
            Intent(this, MeetingRecorderService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    companion object {
        const val ACTION_START = "dev.essencia.mobile.capture.MEETING_START"
        const val ACTION_START_SEEDED = "dev.essencia.mobile.capture.MEETING_START_SEEDED"
        const val ACTION_PAUSE = "dev.essencia.mobile.capture.MEETING_PAUSE"
        const val ACTION_RESUME = "dev.essencia.mobile.capture.MEETING_RESUME"
        const val ACTION_ADD_MARKER = "dev.essencia.mobile.capture.MEETING_ADD_MARKER"
        const val ACTION_EDIT_MARKER = "dev.essencia.mobile.capture.MEETING_EDIT_MARKER"
        const val ACTION_STOP = "dev.essencia.mobile.capture.MEETING_STOP"
        const val ACTION_STOP_AND_SAVE = "dev.essencia.mobile.capture.MEETING_STOP_AND_SAVE"
        const val ACTION_DISCARD = "dev.essencia.mobile.capture.MEETING_DISCARD"
        const val EXTRA_LABEL = "dev.essencia.mobile.capture.MEETING_LABEL"
        const val EXTRA_MARKER_ID = "dev.essencia.mobile.capture.MEETING_MARKER_ID"
        const val EXTRA_SEED_WAV_PATH = "dev.essencia.mobile.capture.MEETING_SEED_WAV"
        /** Confirm the marker tap with one haptic click (widget/Essential
          *  Key entries only; the sheet's inline rows stay silent). */
        const val EXTRA_HAPTIC = "dev.essencia.mobile.capture.MEETING_HAPTIC"

        /** Label the fast-entry marker buttons drop (Essential Key and
          *  the Meeting widget). Tape Mode slice 3 markers are pure
          *  timestamps: the label is always blank. */
        const val MEETING_MARKER_LABEL = ""

        private const val CHANNEL_ID = "meeting_recording"
        private const val NOTIFICATION_ID = 73
        private const val WAKE_LOCK_TAG = "essencia::meeting-recording"

        /** Process-scoped save scope: the Stop-and-save coroutine must
          *  outlive `stopSelf()`, so it never runs on the service scope. */
        private val saveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        private fun sidecarFor(draft: File): File =
            File(draft.parentFile, "${draft.nameWithoutExtension}.markers.txt")

        /** Delete a finalized draft and its markers sidecar after a
          *  successful save (best-effort: a failed delete leaves both
          *  files for the orphaned-draft banner). Pure filesystem —
          *  unit-tested by MeetingRecorderDraftCleanupTest. */
        internal fun deleteDraftFiles(draft: File) {
            runCatching { draft.delete() }
            runCatching { sidecarFor(draft).delete() }
        }

        private val stateLock = Any()
        private var activeWriter: StreamingWavWriter? = null
        private var activeSessionId: String? = null
        private var sessionActive = false
        private var paused = false
        private var serviceInstance: WeakReference<MeetingRecorderService>? = null

        /** Bumped on every real session transition (start, pause,
          *  resume, marker, stop, discard): the sheet collects it so the
          *  UI re-reads state the instant a control fires, never waiting
          *  for the next 250ms poll tick (zero-lag readout). */
        private val _sessionVersion = MutableStateFlow(0)
        val sessionVersion: StateFlow<Int> = _sessionVersion

        /** Set when the mic fails to start; the sheet surfaces it. */
        @Volatile
        var startError: String? = null
            private set

        fun isSessionActive(): Boolean = synchronized(stateLock) { sessionActive }

        fun isPaused(): Boolean = synchronized(stateLock) { paused }

        fun elapsedMs(): Long = synchronized(stateLock) { activeWriter?.elapsedMs() ?: 0L }

        /**
         * Chronometer base for the widget's live timer (ADR-0111 fast
         * entry): `RemoteViews.setChronometer` counts from an
         * `elapsedRealtime` base, so the base is "now minus the bytes
         * already recorded". The widget therefore shows a running timer
         * without a poll loop, and the paused state hides it for a
         * static label.
         */
        fun chronometerBaseMs(): Long =
            SystemClock.elapsedRealtime() - elapsedMs()

        /** Marker count for the widget's "N markers" line (0 hides it). */
        fun markerCount(): Int = synchronized(stateLock) { activeWriter?.markers()?.size ?: 0 }

        /** `0f` while paused — the meter never lights for discarded
         *  samples. */
        fun inputLevel(): Float = synchronized(stateLock) {
            if (paused) 0f else activeWriter?.inputLevel ?: 0f
        }

        fun markers(): List<MeetingMarker> = synchronized(stateLock) {
            activeWriter?.markers() ?: emptyList()
        }

        /** True when the active session already has a marker at the
          *  current formatted second (used by the Tape widget while paused). */
        fun isCurrentSecondMarked(): Boolean = synchronized(stateLock) {
            val writer = activeWriter ?: return false
            val stamp = formatMeetingTimestamp(writer.elapsedMs())
            writer.markers().any { formatMeetingTimestamp(it.timestampMs) == stamp }
        }

        /** The live draft, or null when no session is active. */
        fun activeDraftFile(): File? = synchronized(stateLock) { activeWriter?.file() }

        internal fun clearStartError() {
            startError = null
            _sessionVersion.update { it + 1 }
        }

        /** Surface a start failure the sheet cannot raise itself (2026-
         *  12-28 handout): a denied mic grant on the autostart path
         *  reports why nothing started — the idle Start button is gone. */
        internal fun noteStartError(message: String) {
            startError = message
            _sessionVersion.update { it + 1 }
        }

        /** The live session's id (null when none is active): the
          *  scaffold's orphan scan excludes it so a live tape is never
          *  offered as an orphan. */
        fun activeSessionId(): String? = synchronized(stateLock) { activeSessionId }

        /** Take the live writer for Save: ends the session state here;
         *  the caller owns the final flush, the core write, and the
         *  draft/sidecar cleanup. Null when no session is active. */
        internal fun takeWriter(): StreamingWavWriter? = synchronized(stateLock) {
            val writer = activeWriter
            activeWriter = null
            activeSessionId = null
            sessionActive = false
            paused = false
            _sessionVersion.update { it + 1 }
            writer
        }

        /** Controller-side session end after Save: releases the wake
         *  lock and stops the service instance (no-op when none lives).
         *  The release runs under [stateLock], so it serializes with the
         *  service's own acquire and release paths. */
        internal fun finishServiceSession() {
            serviceInstance?.get()?.let {
                synchronized(stateLock) { it.releaseWakeLock() }
                it.stopSelf()
            }
        }
    }
}

/**
 * App-side bridge for the recording session: starts the service actions
 * and runs Save / orphaned-draft recovery on the scaffold scope. Save
 * takes the live writer, stops it under [NonCancellable] on
 * [Dispatchers.IO], writes the meeting capture through
 * `core.saveMeetingNote` (markers in the body, transcript never
 * overwritten — ADR-0111 invariant 1), deletes the draft + sidecar,
 * enqueues auto-processing, and hands the saved id back so the scaffold
 * opens the CaptureInspectorSheet.
 */
object MeetingRecorderController {

    fun start(context: Context) {
        MeetingRecorderService.clearStartError()
        ContextCompat.startForegroundService(
            context,
            Intent(context, MeetingRecorderService::class.java)
                .setAction(MeetingRecorderService.ACTION_START),
        )
    }

    fun pause(context: Context) = sendAction(context, MeetingRecorderService.ACTION_PAUSE)

    fun resume(context: Context) = sendAction(context, MeetingRecorderService.ACTION_RESUME)

    /** Start with audio already on disk (ADR-0111 fast entry). A missing
      *  or short seed falls back to a plain start inside the writer. */
    fun startSeeded(context: Context, seedWav: File) {
        MeetingRecorderService.clearStartError()
        ContextCompat.startForegroundService(
            context,
            Intent(context, MeetingRecorderService::class.java)
                .setAction(MeetingRecorderService.ACTION_START_SEEDED)
                .putExtra(
                    MeetingRecorderService.EXTRA_SEED_WAV_PATH,
                    seedWav.absolutePath,
                ),
        )
    }

    /**
     * Meeting handoff intent (ADR-0111 fast entry, Android 14+ safe):
     * opens the app onto the meeting sheet with the composer's seed WAV
     * path in [EXTRA_MEETING_SEED_WAV_PATH]. The launched foreground
     * activity seeds the service from the foreground (sheet autostart),
     * so a background overlay never calls startForegroundService
     * itself. Autostart stays on because the composer no longer starts
     * the session: the sheet's permission-gated start is the only one.
     */
    fun meetingHandoffIntent(context: Context, seedWavPath: String?): Intent =
        Intent(context, EssenciaActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP,
            )
            putExtra(EssenciaActivity.EXTRA_MODE, EssenciaActivity.MODE_MEETING)
            putExtra(EssenciaActivity.EXTRA_MEETING_AUTOSTART, true)
            if (!seedWavPath.isNullOrBlank()) {
                putExtra(EssenciaActivity.EXTRA_MEETING_SEED_WAV_PATH, seedWavPath)
            }
        }

    /** Launch the meeting handoff from a plain-startActivity host
      *  (widget, composer activity, key service overlay). */
    fun launchMeetingHandoff(context: Context, seedWavPath: String?) {
        context.startActivity(meetingHandoffIntent(context, seedWavPath))
    }

    fun addMarker(context: Context, label: String, haptic: Boolean = false) =
        sendAction(
            context,
            MeetingRecorderService.ACTION_ADD_MARKER,
            MeetingRecorderService.EXTRA_LABEL to label,
            MeetingRecorderService.EXTRA_HAPTIC to haptic,
        )

    fun editMarkerLabel(context: Context, id: String, label: String) =
        sendAction(
            context,
            MeetingRecorderService.ACTION_EDIT_MARKER,
            MeetingRecorderService.EXTRA_MARKER_ID to id,
            MeetingRecorderService.EXTRA_LABEL to label,
        )

    /** Stop recording; the draft stays on disk for recovery. */
    fun stop(context: Context) = sendAction(context, MeetingRecorderService.ACTION_STOP)

    /** Stop, save the capture, and delete the draft + sidecar. The
      *  service owns the whole path, so a widget or hotkey can call it
      *  with no app UI open. */
    fun stopAndSave(context: Context) =
        sendAction(context, MeetingRecorderService.ACTION_STOP_AND_SAVE)

    /** Stop recording and delete the draft + sidecar. */
    fun discard(context: Context) = sendAction(context, MeetingRecorderService.ACTION_DISCARD)

    /**
     * Fire one session-control action. Typed pairs keep the boolean
     * haptic flag honest; the session must be active, because these
     * actions drive a live foreground service and a background
     * `startService` for a dead one is both illegal and meaningless.
     */
    private fun sendAction(
        context: Context,
        action: String,
        vararg extras: Pair<String, Any>,
    ) {
        if (!MeetingRecorderService.isSessionActive()) return
        val intent = Intent(context, MeetingRecorderService::class.java).setAction(action)
        extras.forEach { (key, value) -> putExtraTyped(intent, key, value) }
        context.startService(intent)
    }

    /** putExtra has no Any overload: route the two extra types we send
      *  (marker label, haptic flag) to their typed setters. */
    internal fun putExtraTyped(intent: Intent, key: String, value: Any) {
        when (value) {
            is String -> intent.putExtra(key, value)
            is Boolean -> intent.putExtra(key, value)
            is Int -> intent.putExtra(key, value)
            else -> error("unsupported meeting extra type: ${value::class}")
        }
    }

    /** Save the live session: NonCancellable IO block does the final
     *  header flush + `saveMeetingNote` + draft/sidecar cleanup, then
     *  auto-process and the inspector handoff run on the scaffold scope.
     *  [onDone] fires on every path (saved, already-ended session,
     *  failure) so the caller's busy latch always releases. */
    fun save(
        scope: CoroutineScope,
        context: Context,
        handle: CoreHandle?,
        processor: CaptureProcessor,
        onSaved: (String) -> Unit,
        onDone: () -> Unit = {},
    ) {
        val current = handle
        if (current == null) {
            processor.error = "Workspace is not open."
            onDone()
            return
        }
        scope.launch {
            try {
                val saved = withContext(NonCancellable + Dispatchers.IO) {
                    val writer = MeetingRecorderService.takeWriter() ?: return@withContext null
                    val draft = writer.file() ?: return@withContext null
                    val durationMs = writer.stop()
                    val body = formatMarkersBody(writer.markers())
                    val result = current.saveMeetingNote(
                        title = "Tape",
                        body = body,
                        audioPath = draft.absolutePath,
                        durationMs = durationMs.toULong(),
                        blobDir = File(context.filesDir, "blobs").absolutePath,
                    )
                    runCatching { draft.delete() }
                    runCatching { sidecarFor(draft).delete() }
                    result
                } ?: return@launch
                processor.refreshNotes()
                AutoSync.schedule(context)
                processor.maybeAutoProcess(saved.id)
                onSaved(saved.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                processor.error = e.message ?: "could not save tape"
            } finally {
                // The service lifecycle ends on every path — a failed
                // save keeps the draft WAV + sidecar on disk for the
                // orphaned-draft banner, so nothing leaks here. A Tape
                // session started while this save ran keeps its own
                // service and wake lock alive.
                if (!MeetingRecorderService.isSessionActive()) {
                    runCatching { MeetingRecorderService.finishServiceSession() }
                }
                runCatching { MeetingSurfaceRefresher.refreshAll(context) }
                // Every path releases the caller's busy latch.
                onDone()
            }
        }
    }

    /** Save an orphaned draft left by a killed process: repair the
     *  header, take the sidecar markers verbatim as the body, save, and
     *  clean up both files. */
    fun saveOrphanDraft(
        scope: CoroutineScope,
        context: Context,
        handle: CoreHandle?,
        processor: CaptureProcessor,
        draft: File,
        onSaved: (String) -> Unit,
    ) {
        val current = handle ?: return
        scope.launch {
            try {
                val saved = withContext(NonCancellable + Dispatchers.IO) {
                    if (!draft.isFile) return@withContext null
                    val durationMs = StreamingWavWriter.repairDraftHeaderIfNeeded(draft)
                    val sidecar = sidecarFor(draft)
                    val body = runCatching { sidecar.readText() }.getOrDefault("").trim()
                    val result = current.saveMeetingNote(
                        title = "Tape",
                        body = body,
                        audioPath = draft.absolutePath,
                        durationMs = durationMs.toULong(),
                        blobDir = File(context.filesDir, "blobs").absolutePath,
                    )
                    runCatching { draft.delete() }
                    runCatching { sidecar.delete() }
                    result
                } ?: return@launch
                processor.refreshNotes()
                AutoSync.schedule(context)
                processor.maybeAutoProcess(saved.id)
                onSaved(saved.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                processor.error = e.message ?: "could not save tape"
            } finally {
                // Surface refresh on every path; finishServiceSession is
                // a no-op unless a session lingers, and a failed save
                // keeps the draft + sidecar on disk for retry. A live
                // session owns its own wake lock and service, so an
                // orphan save never ends one.
                if (!MeetingRecorderService.isSessionActive()) {
                    runCatching { MeetingRecorderService.finishServiceSession() }
                }
                runCatching { MeetingSurfaceRefresher.refreshAll(context) }
            }
        }
    }

    /** Delete an orphaned draft + sidecar (Discard). */
    fun discardOrphanDraft(draft: File) {
        val sidecar = sidecarFor(draft)
        runCatching { draft.delete() }
        runCatching { sidecar.delete() }
    }

    private fun sidecarFor(draft: File): File =
        File(draft.parentFile, "${draft.nameWithoutExtension}.markers.txt")
}