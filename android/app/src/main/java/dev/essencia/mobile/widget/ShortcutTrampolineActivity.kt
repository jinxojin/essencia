package dev.essencia.mobile.widget

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.core.content.ContextCompat
import dev.essencia.mobile.EssenciaActivity
import dev.essencia.mobile.capture.CaptureComposerActivity
import dev.essencia.mobile.sync.SyncService

/** Long-press app-shortcut targets (ADR-0097 addendum). */
internal enum class ShortcutTarget {
    TEXT,
    VOICE,
    SYNC,

    /** Meeting Mode (ADR-0111 fast entry): open the app in meeting
      *  mode with the one-shot autostart extra. */
    MEETING,
}

/** Pure action → target routing (unit-tested). */
internal fun shortcutTargetForAction(action: String?): ShortcutTarget? =
    when (action) {
        ACTION_TEXT_CAPTURE -> ShortcutTarget.TEXT
        ACTION_VOICE_CAPTURE -> ShortcutTarget.VOICE
        ACTION_SYNC_NOW -> ShortcutTarget.SYNC
        ACTION_MEETING_CAPTURE -> ShortcutTarget.MEETING
        else -> null
    }

internal const val ACTION_TEXT_CAPTURE = "dev.essencia.mobile.action.SHORTCUT_TEXT"
internal const val ACTION_VOICE_CAPTURE = "dev.essencia.mobile.action.SHORTCUT_VOICE"
internal const val ACTION_SYNC_NOW = "dev.essencia.mobile.action.SHORTCUT_SYNC"
internal const val ACTION_MEETING_CAPTURE = "dev.essencia.mobile.action.SHORTCUT_MEETING"

/**
 * Exported no-display trampoline for static app shortcuts
 * (long-press the Essencia icon) AND widget capture taps.
 * Static shortcuts cannot target the exported=false composer
 * activity directly, so they land here and route: Text/Voice →
 * standalone composer (no screenshot), Sync → the foreground
 * SyncService started directly in the background (the service
 * resolves the first paired peer and cold-opens the workspace
 * when the app process has no live handle — no app UI opens).
 *
 * Routing launches through this invisible window also keeps the
 * launcher's tap-origin launch morph (widget/shortcut position)
 * off the composer: the morph targets this empty NoDisplay
 * window, and the composer starts with no window animation —
 * only its in-content dock glide from the bottom remains, as
 * with Essential Key entries (field-reported 2026-12-14).
 */
class ShortcutTrampolineActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Zero-length transitions here too (mirrors the composer
        // activity): whatever the launcher morphs, it morphs an
        // empty window; the composer launch that follows is
        // animation-free by its own flags/override.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(
                Activity.OVERRIDE_TRANSITION_OPEN, 0, 0,
            )
        }
        when (shortcutTargetForAction(intent?.action)) {
            ShortcutTarget.TEXT -> startActivity(
                CaptureComposerActivity.intent(
                    this,
                    CaptureComposerActivity.MODE_TEXT,
                    "",
                    "",
                ),
            )
            ShortcutTarget.VOICE -> startActivity(
                CaptureComposerActivity.intent(
                    this,
                    CaptureComposerActivity.MODE_VOICE,
                    "",
                    "",
                ),
            )
            ShortcutTarget.SYNC -> ContextCompat.startForegroundService(
                this,
                Intent(this, SyncService::class.java),
            )
            ShortcutTarget.MEETING -> startActivity(
                Intent(this, EssenciaActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP,
                    )
                    putExtra(EssenciaActivity.EXTRA_MODE, EssenciaActivity.MODE_MEETING)
                    putExtra(EssenciaActivity.EXTRA_MEETING_AUTOSTART, true)
                },
            )
            null -> Unit
        }
        finish()
    }
}
