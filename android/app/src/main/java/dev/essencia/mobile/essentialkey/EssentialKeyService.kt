package dev.essencia.mobile.essentialkey

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Intent
import android.graphics.Bitmap
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.VibratorManager
import android.provider.MediaStore
import android.provider.Settings
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import dev.essencia.mobile.EssenciaActivity
import dev.essencia.mobile.capture.AutoProcessQueue
import dev.essencia.mobile.capture.CaptureComposerActivity
import dev.essencia.mobile.capture.ComposerContent
import dev.essencia.mobile.capture.GesturePrewarm
import dev.essencia.mobile.capture.MeetingRecorderController
import dev.essencia.mobile.capture.MeetingRecorderService
import dev.essencia.mobile.capture.OutlineOrigin
import dev.essencia.mobile.capture.OverlayComposeHost
import dev.essencia.mobile.capture.PushToTalk
import dev.essencia.mobile.capture.PushToTalkSource
import dev.essencia.mobile.capture.VoiceRecorder
import dev.essencia.mobile.capture.copyToSoftwareBitmap
import dev.essencia.mobile.capture.resolveOutlineOrigin
import dev.essencia.mobile.models.EngineConfigStore
import dev.essencia.mobile.models.InferenceEngine
import dev.essencia.mobile.models.ModelRegistry
import dev.essencia.mobile.models.ModelTask
import dev.essencia.mobile.models.NativeCpuGate
import dev.essencia.mobile.sync.SyncStateHolder
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors

/**
 * Essential Key / volume hotkey listener (ADR-0012). Filtered hardware
 * key events only — window content is never retrieved (see
 * res/xml/key_service.xml). Gestures resolve in [KeyGestureClassifier];
 * Essential Key actions are user-configurable per press pattern
 * (ADR-0037/0038, defaults: double → screenshot+text, triple → open
 * app, long-press → screenshot+voice, single → assistant action
 * once freed).
 * Screenshot captures save silently through the workspace core
 * and join the automatic processing queue; compose/voice open the app
 * at that mode. The service instance is exposed (same-process) so the
 * capture notification and assistant session can request screenshots.
 */
class EssentialKeyService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: EssentialKeyService? = null
            private set

        /** Shade settle wait before a shade-triggered screenshot: the
         *  notification/QS shade needs this long to clear the screen
         *  after the activity PendingIntent collapses it, so the
         *  screenshot never captures the shade itself. */
        const val SHADE_SETTLE_DELAY_MS = 420L

        /** Nothing OS handlers that own the Essential Key single press. */
        val NOTHING_HANDLER_PACKAGES = listOf(
            "com.nothing.ntessentialspace",
            "com.nothing.ntessentialrecorder",
        )
    }

    private val handler = Handler(Looper.getMainLooper())
    private val screenshotExecutor = Executors.newSingleThreadExecutor()

    /** Gesture pre-warm runs serialized here: one worker, never a raw
      *  thread per press (a burst of gestures would otherwise spawn
      *  unbounded model-loading threads). Shut down in [onDestroy]. */
    private val prewarmExecutor = Executors.newSingleThreadExecutor()
    private val essentialClassifier = KeyGestureClassifier(
        KeySource.ESSENTIAL,
        singleActionProvider = {
            // Single press belongs to the system until the user frees
            // it (Settings > CAPTURE wizard); only then does the
            // configured single-press action apply (ADR-0037).
            if (isSinglePressFreed()) {
                essentialActionFor(CaptureAccessibles.GESTURE_SINGLE)
            } else {
                null
            }
        },
        holdActionProvider = {
            essentialActionFor(CaptureAccessibles.GESTURE_HOLD)
        },
        multiPressActionProvider = { count ->
            essentialActionFor(
                if (count >= 3) {
                    CaptureAccessibles.GESTURE_TRIPLE
                } else {
                    CaptureAccessibles.GESTURE_DOUBLE
                },
            )
        },
    )

    /**
     * Maps a stored gesture action (ADR-0037/0038) to a capture
     * action. "Assistant action" defers to the assistant-action
     * pref; "none" resolves to null (gesture swallowed silently).
     */
    private fun essentialActionFor(gesture: String): GestureAction? =
        when (CaptureAccessibles.essentialGestureAction(this, gesture)) {
            CaptureAccessibles.ACTION_SCREENSHOT_TEXT -> GestureAction.SCREENSHOT_TEXT
            CaptureAccessibles.ACTION_SCREENSHOT_VOICE -> GestureAction.SCREENSHOT_VOICE
            CaptureAccessibles.ACTION_OPEN_APP -> GestureAction.OPEN_APP
            CaptureAccessibles.ACTION_MEETING -> GestureAction.MEETING
            CaptureAccessibles.ACTION_CAMERA -> GestureAction.CAMERA
            CaptureAccessibles.ACTION_FLASHLIGHT -> GestureAction.FLASHLIGHT
            CaptureAccessibles.ACTION_SOUND_MODE -> GestureAction.SOUND_MODE
            CaptureAccessibles.ACTION_DND -> GestureAction.DND
            CaptureAccessibles.ACTION_OPEN_CUSTOM_APP -> {
                pendingOpenCustomPackage =
                    CaptureAccessibles.openAppPackage(this, gesture)
                GestureAction.OPEN_CUSTOM_APP
            }
            CaptureAccessibles.ACTION_ASSISTANT -> when (
                CaptureAccessibles.assistAction(this)
            ) {
                CaptureAccessibles.ASSIST_SCREENSHOT_VOICE ->
                    GestureAction.SCREENSHOT_VOICE
                CaptureAccessibles.ASSIST_OPEN_APP -> GestureAction.OPEN_APP
                else -> GestureAction.SCREENSHOT_TEXT
            }
            else -> null
        }

    /**
     * True when neither Nothing handler package blocks the key:
     * absent packages don't block, disabled/disabled-user are freed.
     */
    private fun isSinglePressFreed(): Boolean =
        NOTHING_HANDLER_PACKAGES.all { pkg ->
            try {
                val state = packageManager.getApplicationEnabledSetting(pkg)
                state == android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED ||
                    state == android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
            } catch (e: Exception) {
                // Absent (non-Nothing device) or hidden by package
                // visibility: nothing blocks the key, treat as freed.
                // Never let a status check kill the service.
                true
            }
        }
    private val volumeClassifier = KeyGestureClassifier(KeySource.VOLUME_DOWN)
    private var lastPackage: String? = null

    // Flashlight state: the callback fires on registration with the
    // current torch state, then on every external change, so the
    // gesture toggle never guesses wrong.
    private var torchOn = false
    private var torchCameraId: String? = null
    // Resolved at gesture-decision time by essentialActionFor (the
    // classifier returns only the enum); read by perform().
    @Volatile
    private var pendingOpenCustomPackage: String? = null

    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            if (cameraId == torchCameraId) {
                torchOn = enabled
            }
        }
    }

    private val essentialHold = Runnable {
        essentialClassifier.onHoldTimeout(SystemClock.uptimeMillis())
            ?.let { perform(it, fromHold = true, PushToTalkSource.ESSENTIAL_KEY) }
    }
    private val volumeHold = Runnable {
        volumeClassifier.onHoldTimeout(SystemClock.uptimeMillis())
            ?.let { perform(it, fromHold = true, PushToTalkSource.VOLUME_DOWN) }
    }
    private val essentialDecision = Runnable {
        essentialClassifier.onDecisionTimeout()?.let { perform(it) }
    }
    private val volumeDecision = Runnable {
        volumeClassifier.onDecisionTimeout()?.let { perform(it) }
    }

    private val overlayHost by lazy { OverlayComposeHost(this) }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        try {
            val manager = getSystemService(CAMERA_SERVICE) as? CameraManager
            if (manager != null) {
                torchCameraId = manager.cameraIdList.firstOrNull { id ->
                    manager.getCameraCharacteristics(id)
                        .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                }
                manager.registerTorchCallback(torchCallback, handler)
            }
        } catch (e: Exception) {
            // No camera HAL (emulator): flashlight gestures no-op.
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        overlayHost.dismiss()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        overlayHost.dismiss()
        try {
            (getSystemService(CAMERA_SERVICE) as? CameraManager)
                ?.unregisterTorchCallback(torchCallback)
        } catch (e: Exception) {
            // Best effort cleanup.
        }
        handler.removeCallbacksAndMessages(null)
        screenshotExecutor.shutdownNow()
        prewarmExecutor.shutdownNow()
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    override fun onInterrupt() {
        // Nothing to interrupt: we consume no continuous gestures.
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Package name only (labels screenshots with their source app);
        // no window content is ever read (canRetrieveWindowContent=false).
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            lastPackage = event.packageName?.toString()
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        // Power button (ADR-0065): observed, never consumed — the
        // system keeps full ownership (screen, assistant launch).
        // A lift while a power-started push-to-talk voice capture
        // is armed releases it (see PushToTalk); deliveries depend
        // on the OEM exposing POWER to the accessibility key
        // filter at all, hence the assistant session's onHide
        // fallback in AssistServices.
        if (event.keyCode == KeyEvent.KEYCODE_POWER) {
            if (event.action == KeyEvent.ACTION_UP) {
                PushToTalk.release(PushToTalkSource.POWER_BUTTON)
            }
            return false
        }
        val source = when {
            event.scanCode == KeyGestureClassifier.ESSENTIAL_SCAN_CODE ->
                KeySource.ESSENTIAL
            event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN &&
                CaptureAccessibles.volumeShortcut(this) ->
                KeySource.VOLUME_DOWN
            else -> return false
        }
        val classifier = if (source == KeySource.ESSENTIAL) {
            essentialClassifier
        } else {
            volumeClassifier
        }
        val holdRunnable = if (source == KeySource.ESSENTIAL) essentialHold else volumeHold
        val decisionRunnable =
            if (source == KeySource.ESSENTIAL) essentialDecision else volumeDecision
        val now = SystemClock.uptimeMillis()
        return when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                handler.removeCallbacks(decisionRunnable)
                if (event.repeatCount == 0) {
                    handler.postDelayed(holdRunnable, KeyGestureClassifier.HOLD_MS)
                }
                classifier.onDown(now, event.repeatCount)
            }
            KeyEvent.ACTION_UP -> {
                handler.removeCallbacks(holdRunnable)
                val consumed = classifier.onUp()
                // Hold-to-talk (ADR-0065): this lift submits a voice
                // capture armed by this key's hold. Harmless when
                // nothing is armed or the armed source differs —
                // the latch itself enforces the match.
                PushToTalk.release(
                    if (source == KeySource.ESSENTIAL) {
                        PushToTalkSource.ESSENTIAL_KEY
                    } else {
                        PushToTalkSource.VOLUME_DOWN
                    },
                )
                handler.postDelayed(
                    decisionRunnable,
                    KeyGestureClassifier.DOUBLE_PRESS_MS,
                )
                consumed
            }
            else -> false
        }
    }

    private fun perform(
        action: GestureAction,
        fromHold: Boolean = false,
        pushToTalkSource: PushToTalkSource = PushToTalkSource.ESSENTIAL_KEY,
    ) {
        buzz()
        when (action) {
            // Screenshot combos warm inside captureScreen (shared with
            // the notification/assistant entries) and continue into
            // text/voice input on the saved capture (ADR-0038).
            GestureAction.SCREENSHOT_TEXT -> captureScreen(
                // Let transient UI (volume panel, key overlay) fade first.
                KeyGestureClassifier.DOUBLE_PRESS_MS / 2,
                CaptureComposerActivity.MODE_TEXT,
                pushToTalkSource = pushToTalkSource,
            )
            GestureAction.SCREENSHOT_VOICE -> captureScreen(
                KeyGestureClassifier.DOUBLE_PRESS_MS / 2,
                CaptureComposerActivity.MODE_VOICE,
                // Hold-to-talk (ADR-0065): only a voice entry whose
                // key is still held arms the latch — decision-time
                // entries (double/single) released the key already.
                holdToTalk = fromHold,
                pushToTalkSource = pushToTalkSource,
            )
            // Open Essencia only — no capture, no pre-warm.
            GestureAction.OPEN_APP -> openMode(EssenciaActivity.MODE_NOTE)
            // Meeting Mode (ADR-0111 fast entry): a live session takes a
            // highlight marker, otherwise the gesture starts one.
            GestureAction.MEETING -> meetingGesture()
            // Unrelated system actions (2026-12-14): no capture.
            GestureAction.CAMERA -> openCamera()
            GestureAction.FLASHLIGHT -> toggleFlashlight()
            GestureAction.SOUND_MODE -> cycleSoundMode()
            GestureAction.DND -> toggleDoNotDisturb()
            GestureAction.OPEN_CUSTOM_APP -> openCustomApp()
        }
    }

    /**
     * Gesture pre-warm (ADR-0033): starts loading the resident engines
     * on a background thread at gesture decision time, so the model
     * load overlaps the capture input (typing, speaking, or the
     * screenshot settling) instead of starting at process time. The
     * native caches are process-global, so no workspace/transport is
     * needed here. Best-effort by design (ADR-0011): toggle off, CPU
     * gate, no installed models, or any failure is a silent no-op —
     * the gesture path never waits on this.
     */
    private fun warmEngineOnGesture() {
        try {
            if (!GesturePrewarm.isEnabled(this)) return
            if (!NativeCpuGate.deviceSupported()) return
            // RAM mutual exclusion (ADR-0011): the experimental
            // LiteRT-LM engine owns the model RAM while selected —
            // never pre-warm the llama.cpp engines underneath it
            // (Gemma 4 E2B would be evicted/duplicated).
            if (EngineConfigStore.load(this).engine == InferenceEngine.LITERT_EXPERIMENTAL) {
                return
            }
            val registry = ModelRegistry(this)
            val textPath = registry.resolvedModelPath(ModelTask.TEXT) ?: ""
            val speechPath = registry.resolvedModelPath(ModelTask.SPEECH) ?: ""
            if (textPath.isEmpty() && speechPath.isEmpty()) return
            // Serialized single worker (see [prewarmExecutor]): a burst
            // of presses queues instead of spawning raw threads.
            prewarmExecutor.execute {
                runCatching {
                    uniffi.essencia_mobile.warmEngineAtPaths(textPath, speechPath)
                }
            }
        } catch (e: Exception) {
            // Never let pre-warm disturb the gesture itself (also
            // covers a rejected task after onDestroy).
        }
    }

    private fun openMode(mode: String) {
        val intent = android.content.Intent(this, EssenciaActivity::class.java).apply {
            addFlags(
                android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                    android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP,
            )
            putExtra(EssenciaActivity.EXTRA_MODE, mode)
        }
        startActivity(intent)
    }

    /**
     * Meeting gesture (ADR-0111 fast entry): a live session takes one
     * highlight marker with a confirmation click; with no session the
     * gesture opens the app and starts a fresh recording. The activity
     * consumes the autostart extra once, so a relaunch never double-starts.
     */
    private fun meetingGesture() {
        if (MeetingRecorderService.isSessionActive()) {
            MeetingRecorderController.addMarker(
                this,
                MeetingRecorderService.MEETING_MARKER_LABEL,
                haptic = true,
            )
            return
        }
        startActivity(
            android.content.Intent(this, EssenciaActivity::class.java).apply {
                addFlags(
                    android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                        android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP,
                )
                putExtra(EssenciaActivity.EXTRA_MODE, EssenciaActivity.MODE_MEETING)
                putExtra(EssenciaActivity.EXTRA_MEETING_AUTOSTART, true)
            },
        )
    }

    /** Opens the system camera app (unrelated gesture action). */
    private fun openCamera() {
        try {
            startActivity(
                android.content.Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
        } catch (e: Exception) {
            // No camera app on the device: nothing to open.
        }
    }

    /** Toggles the torch on the first camera that has a flash. */
    private fun toggleFlashlight() {
        try {
            val manager = getSystemService(CAMERA_SERVICE) as? CameraManager ?: return
            val cameraId = torchCameraId ?: manager.cameraIdList.firstOrNull { id ->
                manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return
            torchCameraId = cameraId
            manager.setTorchMode(cameraId, !torchOn)
        } catch (e: Exception) {
            // Camera in use / no HAL: the gesture buzz already fired.
        }
    }

    /** Cycles ringer mode normal → vibrate → silent → normal. */
    private fun cycleSoundMode() {
        val audio = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
        val next = when (audio.ringerMode) {
            AudioManager.RINGER_MODE_NORMAL -> AudioManager.RINGER_MODE_VIBRATE
            AudioManager.RINGER_MODE_VIBRATE -> AudioManager.RINGER_MODE_SILENT
            else -> AudioManager.RINGER_MODE_NORMAL
        }
        setSoundMode(next)
    }

    /**
     * Sets an absolute ringer mode. Silent/vibrate
     * changes need the notification-policy special access; without
     * it, send the user to the grant screen once instead of
     * failing silently forever.
     */
    private fun setSoundMode(mode: Int) {
        val audio = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
        try {
            audio.ringerMode = mode
        } catch (e: SecurityException) {
            openNotificationPolicySettings()
        } catch (e: Exception) {
            // Best effort: ringer state stays as the system left it.
        }
    }

    /**
     * Toggles Do Not Disturb (priority filter on/off) as its own
     * gesture action, separate from ringer silent. Same
     * notification-policy grant as [setSoundMode].
     */
    private fun toggleDoNotDisturb() {
        val manager =
            getSystemService(NOTIFICATION_SERVICE) as? NotificationManager ?: return
        try {
            val target =
                if (manager.currentInterruptionFilter ==
                    NotificationManager.INTERRUPTION_FILTER_ALL
                ) {
                    NotificationManager.INTERRUPTION_FILTER_PRIORITY
                } else {
                    NotificationManager.INTERRUPTION_FILTER_ALL
                }
            manager.setInterruptionFilter(target)
        } catch (e: SecurityException) {
            openNotificationPolicySettings()
        } catch (e: Exception) {
            // Best effort: filter state stays as the system left it.
        }
    }

    private fun openNotificationPolicySettings() {
        try {
            startActivity(
                android.content.Intent(
                    Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS,
                ).apply {
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
        } catch (e: Exception) {
            // No settings activity: nothing more to do.
        }
    }

    /** Opens the user-chosen app for this gesture (launch intent). */
    private fun openCustomApp() {
        val pkg = pendingOpenCustomPackage ?: return
        try {
            val intent = packageManager.getLaunchIntentForPackage(pkg) ?: return
            startActivity(
                intent.apply {
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
        } catch (e: Exception) {
            // App uninstalled / no launcher entry: nothing to open.
        }
    }

    /**
     * Captures the screen (after [delayMs]) and saves it as a
     * screenshot capture in the workspace. With [composerMode] set
     * (ADR-0038/0039 combos), the standalone composer activity then
     * opens directly (the full app never opens) carrying the saved
     * capture id, and the capture is NOT queued yet — processing
     * starts once input lands. Without a mode it queues for
     * automatic processing as before. Safe to call from
     * notification/assistant paths while this service instance lives.
     */
    // Internal: the outline-origin override type is internal, and
    // every caller lives in this module.
    internal fun captureScreen(
        delayMs: Long,
        composerMode: String? = null,
        holdToTalk: Boolean = false,
        pushToTalkSource: PushToTalkSource = PushToTalkSource.ESSENTIAL_KEY,
        outlineOriginOverride: OutlineOrigin? = null,
        dismissShadeFirst: Boolean = false,
    ) {
        // Gesture pre-warm (ADR-0033): also covers the notification /
        // assistant entries that call this directly, bypassing perform().
        warmEngineOnGesture()
        // Hold-to-talk arm (ADR-0065): voice entry + still-held key
        // + setting on. Armed here, before the screenshot delay, so
        // a lift during the capture/decode wait latches correctly.
        val pushToTalkSessionId = if (
            holdToTalk &&
            composerMode == CaptureComposerActivity.MODE_VOICE &&
            CaptureAccessibles.holdToTalk(this)
        ) {
            System.nanoTime().coerceAtLeast(1L).also { id ->
                PushToTalk.arm(id, pushToTalkSource)
            }
        } else {
            0L
        }
        if (dismissShadeFirst) {
            // Shade triggers (notification / QS tile): collapse the
            // shade first, then wait out the settle delay so the
            // screenshot lands on the app behind, never the shade.
            runCatching {
                performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
            }
        }
        handler.postDelayed(
            {
                takeScreenshotNow(
                    composerMode,
                    pushToTalkSessionId,
                    pushToTalkSource,
                    outlineOriginOverride,
                )
            },
            delayMs,
        )
    }

    private fun takeScreenshotNow(
        composerMode: String?,
        pushToTalkSessionId: Long = 0L,
        pushToTalkSource: PushToTalkSource = PushToTalkSource.ESSENTIAL_KEY,
        outlineOriginOverride: OutlineOrigin? = null,
    ) {
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                screenshotExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val softwareBitmap = try {
                            val wrapped = Bitmap.wrapHardwareBuffer(
                                result.hardwareBuffer,
                                result.colorSpace,
                            )
                            if (wrapped != null) {
                                val copied = copyToSoftwareBitmap(wrapped)
                                if (copied !== wrapped) wrapped.recycle()
                                copied
                            } else {
                                null
                            }
                        } catch (e: Exception) {
                            null
                        } finally {
                            result.hardwareBuffer.close()
                        }
                        if (softwareBitmap == null) {
                            handler.post {
                                toast("Screenshot could not be read")
                                if (pushToTalkSessionId != 0L) {
                                    PushToTalk.disarm(pushToTalkSessionId)
                                }
                            }
                            return
                        }
                        handler.post {
                            handleCapturedBitmap(
                                softwareBitmap,
                                composerMode,
                                pushToTalkSessionId,
                                pushToTalkSource,
                                outlineOriginOverride,
                            )
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        handler.post {
                            toast("Screenshot failed")
                            if (pushToTalkSessionId != 0L) {
                                PushToTalk.disarm(pushToTalkSessionId)
                            }
                        }
                    }
                },
            )
        } catch (e: Exception) {
            toast("Screenshot is unavailable")
            if (pushToTalkSessionId != 0L) {
                PushToTalk.disarm(pushToTalkSessionId)
            }
        }
    }

    private fun handleCapturedBitmap(
        bitmap: Bitmap,
        composerMode: String?,
        pushToTalkSessionId: Long = 0L,
        pushToTalkSource: PushToTalkSource = PushToTalkSource.ESSENTIAL_KEY,
        outlineOriginOverride: OutlineOrigin? = null,
    ) {
        val sourcePackage = lastPackage
        val sourceLabel = if (
            sourcePackage == "android" ||
            sourcePackage?.startsWith("com.android.systemui") == true
        ) {
            null
        } else {
            appLabel(sourcePackage)
        }
        val title = if (sourceLabel != null) {
            "$sourceLabel screenshot"
        } else {
            "Screenshot"
        }
        if (composerMode != null) {
            // Native TYPE_ACCESSIBILITY_OVERLAY composer: zero-copy in-memory
            // Bitmap handoff, zero cacheDir JPEG write on open (disk I/O is
            // deferred to Send), and no SystemUI bar-hide flicker.
            var activeRecorder: VoiceRecorder? = null
            val isLocked =
                (getSystemService(KEYGUARD_SERVICE) as? KeyguardManager)?.isKeyguardLocked == true
            val outlineOrigin =
                outlineOriginOverride ?: resolveOutlineOrigin(pushToTalkSource)
            val shown = overlayHost.show(
                onDismissCleanup = {
                    val abandoned = activeRecorder
                    activeRecorder = null
                    if (abandoned != null) {
                        Thread { runCatching { abandoned.stop() } }.start()
                    }
                    // No bitmap.recycle() here (ADR-0051 amendment,
                    // 2026-12-21): the bitmap may still be composed
                    // or mid-save on Dispatchers.IO — recycling it
                    // crashed the send path. GC reclaims it.
                },
            ) { registerCancel, onWindowAlpha, finish ->
                ComposerContent(
                    initialMode = composerMode,
                    imagePath = "",
                    sourceTitle = title,
                    pushToTalkSessionId = pushToTalkSessionId,
                    initialBitmap = null,
                    inMemoryBitmap = bitmap,
                    showCloseButton = isLocked,
                    outlineOrigin = outlineOrigin,
                    // Overlay window draws beside the live nav bar.
                    respectNavigationBarInset = true,
                    onRecorderReady = { activeRecorder = it },
                    onFinish = finish,
                    onRegisterCancel = registerCancel,
                    onWindowAlpha = onWindowAlpha,
                    // Meeting Mode handoff (Slice 6, ADR-0111 fast
                    // entry, Android 14+ safe): the overlay never calls
                    // startForegroundService from the background — the
                    // seed WAV path rides the launch intent and the
                    // opened app seeds the service from the foreground.
                    onMeetingHandoff = { seedWavPath ->
                        MeetingRecorderController.launchMeetingHandoff(
                            this@EssentialKeyService,
                            seedWavPath,
                        )
                        finish()
                    },
                )
            }
            if (shown) {
                return
            }
            // Fallback path if WindowManager rejects TYPE_ACCESSIBILITY_OVERLAY.
            saveBitmapToCacheAndLaunchActivity(
                bitmap,
                composerMode,
                title,
                pushToTalkSessionId,
                pushToTalkSource,
                outlineOriginOverride,
            )
            return
        }
        Thread {
            try {
                val file = File(cacheDir, "screenshot-${System.currentTimeMillis()}.jpg")
                FileOutputStream(file).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
                }
                bitmap.recycle()
                val core = SyncStateHolder.core
                if (core == null) {
                    toast("Essencia workspace is not open yet. Open the app once")
                    file.delete()
                    return@Thread
                }
                val saved = core.saveImageCapture(
                    file.absolutePath,
                    title,
                    File(filesDir, "blobs").absolutePath,
                )
                file.delete()
                if (AutoProcessQueue.isEnabled(this@EssentialKeyService)) {
                    AutoProcessQueue.enqueue(this@EssentialKeyService, saved.id)
                }
            } catch (e: Exception) {
                if (pushToTalkSessionId != 0L) {
                    PushToTalk.disarm(pushToTalkSessionId)
                }
                toast("Screenshot could not be saved")
            }
        }.start()
    }

    private fun saveBitmapToCacheAndLaunchActivity(
        bitmap: Bitmap,
        composerMode: String,
        title: String,
        pushToTalkSessionId: Long,
        outlineSource: PushToTalkSource = PushToTalkSource.ESSENTIAL_KEY,
        outlineOriginOverride: OutlineOrigin? = null,
    ) {
        Thread {
            try {
                val file = File(cacheDir, "screenshot-${System.currentTimeMillis()}.jpg")
                FileOutputStream(file).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
                }
                if (!bitmap.isRecycled) {
                    bitmap.recycle()
                }
                handler.post {
                    startActivity(
                        CaptureComposerActivity.intent(
                            this@EssentialKeyService,
                            composerMode,
                            file.absolutePath,
                            title,
                            pushToTalkSessionId,
                            outlineSource,
                            outlineOriginOverride,
                        ),
                    )
                }
            } catch (e: Exception) {
                if (pushToTalkSessionId != 0L) {
                    PushToTalk.disarm(pushToTalkSessionId)
                }
                if (!bitmap.isRecycled) {
                    bitmap.recycle()
                }
                toast("Screenshot could not be saved")
            }
        }.start()
    }

    private fun appLabel(packageName: String?): String? {
        packageName ?: return null
        return try {
            val info = packageManager.getApplicationInfo(packageName, 0)
            packageManager.getApplicationLabel(info).toString()
        } catch (e: Exception) {
            null
        }
    }

    private fun buzz() {
        try {
            val vibrator = getSystemService(VibratorManager::class.java)
                ?.defaultVibrator
            vibrator?.vibrate(
                VibrationEffect.createOneShot(40, VibrationEffect.DEFAULT_AMPLITUDE),
            )
        } catch (e: Exception) {
            // Haptics are confirmation garnish; never fail the capture.
        }
    }

    private fun toast(message: String) {
        // Global toast entry point (2026-12-15): in-app card above
        // the dock when Essencia's UI is composed, system Toast
        // otherwise (gesture feedback while in another app).
        handler.post {
            dev.essencia.mobile.components.AppToasts.notify(this, message)
        }
    }
}
