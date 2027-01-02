package dev.essencia.mobile

import android.net.Uri
import android.os.Bundle
import androidx.core.content.IntentCompat
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.Modifier
import androidx.activity.compose.LocalActivity
import androidx.core.view.WindowInsetsControllerCompat
import android.content.Intent
import androidx.compose.ui.graphics.toArgb
import dev.essencia.mobile.theme.EssenciaIconPack
import dev.essencia.mobile.theme.EssenciaPalette
import dev.essencia.mobile.theme.EssenciaTheme
import dev.essencia.mobile.theme.ThemeMode
import dev.essencia.mobile.theme.ThemePrefs
import dev.essencia.mobile.theme.toColorPalette

class EssenciaActivity : ComponentActivity() {

    companion object {
        /** Capture-entry mode extra understood by the scaffold (ADR-0012). */
        const val EXTRA_MODE = "dev.essencia.mobile.extra.MODE"

        /** Open Essencia only (no capture). */
        const val MODE_NOTE = "note"

        /** Standalone voice note (assistant fallback / legacy entries). */
        const val MODE_VOICE = "voice"

        /** Sync now with the first paired peer (app shortcut, ADR-0097). */
        const val MODE_SYNC = "sync"

        /** Meeting recording surface (ADR-0111 Phase 1 Slice B):
          *  the recording notification reopens the scaffold sheet. */
        const val MODE_MEETING = "meeting"

        /** Local API settings deep-link (2026-12-28 handout): the
          *  LocalApiService ongoing notification reopens the scaffold
          *  at Settings > Local API instead of the default tab. */
        const val MODE_LOCAL_API = "local_api"

        /**
         * Start the meeting session as soon as the workspace opens
         * (ADR-0111 fast entry: Essential Key, QS tile, widget). The
         * scaffold consumes it once and clears the extra from the
         * intent, so a rotation or a reopen never double-starts.
         */
        const val EXTRA_MEETING_AUTOSTART = "dev.essencia.mobile.extra.MEETING_AUTOSTART"

        /**
         * Seed WAV path for the meeting handoff (ADR-0111 fast entry,
         * Android 14+ safe): the composer records the take, stops it,
         * and hands the path here instead of starting the foreground
         * service from a background overlay. The scaffold passes it to
         * the meeting sheet, which seeds the service from the
         * foreground once the mic grant exists. Consumed once, like
         * [EXTRA_MEETING_AUTOSTART].
         */
        const val EXTRA_MEETING_SEED_WAV_PATH =
            "dev.essencia.mobile.extra.MEETING_SEED_WAV_PATH"
    }

    /** Pending share-sheet text (ACTION_SEND), consumed by the scaffold
     *  screen once the workspace is open. Survives onNewIntent because
     *  launchMode is singleTop. */
    private val sharedTextState = mutableStateOf<String?>(null)

    /** Pending capture mode from hotkey/notification/assistant entry. */
    private val captureModeState = mutableStateOf<String?>(null)

    /** Pending shared image URIs (ACTION_SEND / SEND_MULTIPLE, image types). */
    private val pendingImageUris = mutableStateOf<List<Uri>>(emptyList())

    /** Pending shared audio URI (ACTION_SEND, audio types), consumed once. */
    private val pendingAudioUriState = mutableStateOf<Uri?>(null)

    /**
     * Pending meeting autostart (ADR-0111 fast entry): true when a
     * gesture, tile, or widget asked for a fresh session. The scaffold
     * consumes it once, so rotation and a bare relaunch never start a
     * second session.
     */
    private val meetingAutostartState = mutableStateOf(false)

    /**
     * Pending meeting seed WAV path (ADR-0111 fast entry, Android 14+
     * safe): null unless a composer handoff carried a recorded take.
     * The scaffold consumes it once with [meetingAutostartState] and
     * hands it to the meeting sheet, which seeds the service from the
     * foreground.
     */
    private val meetingSeedWavState = mutableStateOf<String?>(null)

    /** Theme preference (Settings > Appearance): system/light/dark + extra dark. */
    private val themeModeState = mutableStateOf(ThemeMode.System)
    private val extraDarkState = mutableStateOf(false)
    private val iconPackState = mutableStateOf(EssenciaIconPack.Classic)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Edge-to-edge + explicit insets (essencia-mobile-ui §1.8): the
        // scaffold pads for system bars. IME padding is applied to the
        // content column only (fields/lists stay above the keyboard);
        // the floating bottom dock overlays the scaffold pinned to the
        // bottom and deliberately does not rise with the keyboard.
        enableEdgeToEdge()
        themeModeState.value = ThemePrefs.loadThemeMode(this)
        extraDarkState.value = ThemePrefs.loadExtraDark(this)
        iconPackState.value = ThemePrefs.loadIconPack(this)
        // Launch flash fix (2026-12-15): paint the window with the
        // resolved palette canvas before the first frame so dark
        // palettes never flash the starting window's white. Mirrors
        // the composition palette resolution below (theme prefs +
        // system night); values-night covers the splash itself.
        val startSystemDark = ThemePrefs.isSystemDark(this)
        val startPalette = ThemePrefs.resolvePalette(
            mode = themeModeState.value,
            extraDark = extraDarkState.value,
            systemDark = startSystemDark,
        )
        window.setBackgroundDrawable(
            android.graphics.drawable.ColorDrawable(
                startPalette.toColorPalette().background.toArgb(),
            ),
        )
        // Cold-launch capture payload (ADR-0108 phase 4): computed FIRST
        // from the launch intent, before the extractors below strip their
        // extras (extractMode consumes EXTRA_MODE once) and passed to the
        // scaffold's onboarding gate — a cold EXTRA_MODE launch must still
        // count as a payload, and the gate can never read the states
        // afterwards.
        val coldLaunchPayload = intent.action == Intent.ACTION_SEND ||
            intent.action == Intent.ACTION_SEND_MULTIPLE ||
            intent.action == Intent.ACTION_ASSIST ||
            intent.hasExtra(EXTRA_MODE)
        sharedTextState.value = extractSharedText(intent)
        captureModeState.value = extractMode(intent)
        pendingImageUris.value = extractImageUris(intent)
        pendingAudioUriState.value = extractAudioUri(intent)
        meetingAutostartState.value = extractMeetingAutostart(intent)
        meetingSeedWavState.value = extractMeetingSeedWavPath(intent)
        if (dev.essencia.mobile.essentialkey.CaptureAccessibles
                .notificationEnabled(this)
        ) {
            dev.essencia.mobile.capture.CaptureNotification.show(this)
        }
        setContent {
            val systemDark = isSystemInDarkTheme()
            val palette = ThemePrefs.resolvePalette(
                mode = themeModeState.value,
                extraDark = extraDarkState.value,
                systemDark = systemDark,
            )
            // Bar icon appearance follows the resolved palette, not
            // the system night mode (ADR-0080): enableEdgeToEdge()
            // defaults to the system setting, which left white icons
            // on the light bar whenever the app theme was Light
            // while the system was in Dark mode.
            val activity = LocalActivity.current
            SideEffect {
                if (activity != null) {
                    val controller = WindowInsetsControllerCompat(
                        activity.window,
                        activity.window.decorView,
                    )
                    val lightBars = palette == EssenciaPalette.Light
                    controller.isAppearanceLightStatusBars = lightBars
                    controller.isAppearanceLightNavigationBars = lightBars
                }
            }
            EssenciaTheme(palette, iconPackState.value) {
                val colors = EssenciaTheme.colors
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(colors.background)
                        .windowInsetsPadding(WindowInsets.systemBars)
                        .clipToBounds(),
                ) {
                    EssenciaScaffoldScreen(
                        sharedTextState,
                        captureModeState,
                        pendingImageUris,
                        pendingAudioUriState,
                        meetingAutostartState,
                        meetingSeedWavState,
                        launchCapturePayload = coldLaunchPayload,
                        themeMode = themeModeState.value,
                        extraDark = extraDarkState.value,
                        onThemeModeChange = { mode ->
                            themeModeState.value = mode
                            ThemePrefs.saveThemeMode(this@EssenciaActivity, mode)
                        },
                        onExtraDarkChange = { enabled ->
                            extraDarkState.value = enabled
                            ThemePrefs.saveExtraDark(this@EssenciaActivity, enabled)
                        },
                        iconPack = iconPackState.value,
                        onIconPackChange = { pack ->
                            iconPackState.value = pack
                            ThemePrefs.saveIconPack(this@EssenciaActivity, pack)
                            // Icon-pack switch (2026-12-24 audit): a posted
                            // notification keeps the glyph it was built
                            // with — re-post the capture notification only
                            // when enabled, and refresh the Local API
                            // notification only while the service runs.
                            if (dev.essencia.mobile.essentialkey.CaptureAccessibles
                                    .notificationEnabled(this@EssenciaActivity)
                            ) {
                                dev.essencia.mobile.capture.CaptureNotification.show(this@EssenciaActivity)
                            }
                            if (dev.essencia.mobile.localapi.LocalApiStateHolder.status.value.running) {
                                runCatching {
                                    startService(
                                        android.content.Intent(
                                            this@EssenciaActivity,
                                            dev.essencia.mobile.localapi.LocalApiService::class.java,
                                        ).setAction(
                                            dev.essencia.mobile.localapi.LocalApiService.ACTION_REFRESH_NOTIFICATION,
                                        ),
                                    )
                                }
                            }
                            // Homescreen glyphs follow the pack too
                            // (2026-12-29 polish): re-render the Tape widget
                            // and the capture shortcut pills. Both are
                            // guarded — a missing widget never breaks the
                            // settings tap.
                            runCatching {
                                dev.essencia.mobile.widget.MeetingWidgetRefresher
                                    .refresh(this@EssenciaActivity)
                            }
                            runCatching {
                                dev.essencia.mobile.widget.CaptureShortcutsWidgetRefresher
                                    .refresh(this@EssenciaActivity)
                            }
                        },
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        dev.essencia.mobile.sync.AutoSync.markForeground(this)
    }

    override fun onPause() {
        dev.essencia.mobile.sync.AutoSync.markBackground()
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // A bare relaunch (launcher tap, recents) carries no capture
        // payload: assigning the extractors' nulls/empties would
        // clobber a share/mode state not yet consumed by the UI.
        val hasPayload = intent.action == Intent.ACTION_SEND ||
            intent.action == Intent.ACTION_SEND_MULTIPLE ||
            intent.action == Intent.ACTION_ASSIST ||
            intent.hasExtra(EXTRA_MODE) ||
            intent.hasExtra(EXTRA_MEETING_AUTOSTART) ||
            intent.hasExtra(EXTRA_MEETING_SEED_WAV_PATH)
        if (!hasPayload) return
        sharedTextState.value = extractSharedText(intent)
        captureModeState.value = extractMode(intent)
        pendingImageUris.value = extractImageUris(intent)
        pendingAudioUriState.value = extractAudioUri(intent)
        meetingAutostartState.value = extractMeetingAutostart(intent)
        meetingSeedWavState.value = extractMeetingSeedWavPath(intent)
    }

    /**
     * Meeting autostart request, consumed once (ADR-0111 fast entry).
     * Reading the extra also strips it from the live intent, so a
     * configuration change or a bare relaunch of the same intent never
     * re-arms a session the scaffold already started.
     */
    private fun extractMeetingAutostart(intent: Intent?): Boolean {
        if (intent == null || !intent.hasExtra(EXTRA_MEETING_AUTOSTART)) return false
        val requested = intent.getBooleanExtra(EXTRA_MEETING_AUTOSTART, false)
        intent.removeExtra(EXTRA_MEETING_AUTOSTART)
        return requested
    }

    /**
     * Meeting seed WAV path, consumed once (ADR-0111 fast entry,
     * Android 14+ safe). Reading the extra also strips it from the live
     * intent, so a configuration change or a bare relaunch of the same
     * intent never seeds a second session from a stale path.
     */
    private fun extractMeetingSeedWavPath(intent: Intent?): String? {
        if (intent == null || !intent.hasExtra(EXTRA_MEETING_SEED_WAV_PATH)) return null
        val path = intent.getStringExtra(EXTRA_MEETING_SEED_WAV_PATH)
        intent.removeExtra(EXTRA_MEETING_SEED_WAV_PATH)
        return path
    }

    /**
     * Shared text, consumed once like the mode/autostart extras:
     * reading it strips it from the live intent, so a configuration
     * change or process restore re-running onCreate with the same
     * intent never re-seeds (and re-saves) the same share. Bounded
     * by [dev.essencia.mobile.capture.capSharedText].
     */
    private fun extractSharedText(intent: Intent?): String? {
        if (intent?.action != Intent.ACTION_SEND) return null
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)
        intent.removeExtra(Intent.EXTRA_TEXT)
        return text
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { dev.essencia.mobile.capture.capSharedText(it) }
    }

    /** Capture mode from tile/notification/hotkey extras, or the
     *  configured assistant action for a bare ACTION_ASSIST
     *  (ADR-0012/0038). Screenshot combos take the screenshot through
     *  the accessibility service, which re-opens this activity at the
     *  input mode carrying the saved capture id.
     *
     *  The extra is consumed once (2026-12-30 routing handout): reading
     *  it also strips it from the live intent, so a configuration change
     *  or a bare relaunch of the same deep-link never re-arms a mode the
     *  scaffold already handled. onCreate computes its cold-launch
     *  payload check BEFORE this runs. */
    private fun extractMode(intent: Intent?): String? {
        intent?.getStringExtra(EXTRA_MODE)?.let { mode ->
            intent.removeExtra(EXTRA_MODE)
            return mode
        }
        if (intent?.action != Intent.ACTION_ASSIST) return null
        val service = dev.essencia.mobile.essentialkey.EssentialKeyService.instance
        return when (dev.essencia.mobile.essentialkey.CaptureAccessibles
            .assistAction(this)
        ) {
            dev.essencia.mobile.essentialkey.CaptureAccessibles.ASSIST_SCREENSHOT_TEXT -> {
                if (service != null) {
                    service.captureScreen(
                        400,
                        dev.essencia.mobile.capture.CaptureComposerActivity.MODE_TEXT,
                    )
                    null
                } else {
                    MODE_NOTE
                }
            }
            dev.essencia.mobile.essentialkey.CaptureAccessibles.ASSIST_SCREENSHOT_VOICE -> {
                if (service != null) {
                    service.captureScreen(
                        400,
                        dev.essencia.mobile.capture.CaptureComposerActivity.MODE_VOICE,
                        // Power-button voice is tap-to-talk,
                        // NEVER hold-to-talk (ADR-0102): holding
                        // POWER while speaking crosses Android's
                        // ~10s hardware forced-reboot threshold.
                        holdToTalk = false,
                        pushToTalkSource =
                            dev.essencia.mobile.capture.PushToTalkSource
                                .POWER_BUTTON,
                    )
                    null
                } else {
                    MODE_NOTE
                }
            }
            else -> MODE_NOTE
        }
    }

    /**
     * Shared image URIs from SEND / SEND_MULTIPLE image intents,
     * consumed once (the stream extra is stripped, so a recreate
     * never re-imports the same batch) and bounded/deduped by
     * [dev.essencia.mobile.capture.capSharedBatch].
     */
    private fun extractImageUris(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        val type = intent.type ?: return emptyList()
        if (!type.startsWith("image/")) return emptyList()
        val uris = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java),
            )
            Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(
                intent,
                Intent.EXTRA_STREAM,
                Uri::class.java,
            ) ?: emptyList()
            else -> emptyList()
        }
        intent.removeExtra(Intent.EXTRA_STREAM)
        return dev.essencia.mobile.capture.capSharedBatch(uris)
    }

    /**
     * Shared audio URI from an ACTION_SEND audio intent, consumed once
     * (the stream extra is stripped so a recreate never re-imports the
     * same file). Returns early for non-audio intents before stripping.
     */
    private fun extractAudioUri(intent: Intent?): Uri? {
        if (intent?.action != Intent.ACTION_SEND) return null
        val type = intent.type ?: return null
        if (!type.startsWith("audio/")) return null
        val uri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
        intent.removeExtra(Intent.EXTRA_STREAM)
        return uri
    }
}
