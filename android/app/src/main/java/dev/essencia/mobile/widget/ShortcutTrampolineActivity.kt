package dev.essencia.mobile.widget

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import androidx.core.content.ContextCompat
import dev.essencia.mobile.capture.CaptureComposerActivity
import dev.essencia.mobile.sync.SyncService

/** Long-press app-shortcut targets (ADR-0097 addendum). */
internal enum class ShortcutTarget {
    TEXT,
    VOICE,
    SYNC,
}

/** Pure action → target routing (unit-tested). */
internal fun shortcutTargetForAction(action: String?): ShortcutTarget? =
    when (action) {
        ACTION_TEXT_CAPTURE -> ShortcutTarget.TEXT
        ACTION_VOICE_CAPTURE -> ShortcutTarget.VOICE
        ACTION_SYNC_NOW -> ShortcutTarget.SYNC
        else -> null
    }

internal const val ACTION_TEXT_CAPTURE = "dev.essencia.mobile.action.SHORTCUT_TEXT"
internal const val ACTION_VOICE_CAPTURE = "dev.essencia.mobile.action.SHORTCUT_VOICE"
internal const val ACTION_SYNC_NOW = "dev.essencia.mobile.action.SHORTCUT_SYNC"

/**
 * Exported no-display trampoline for static app shortcuts
 * (long-press the Essencia icon). Static shortcuts cannot target
 * the exported=false composer activity directly, so they land
 * here and route: Text/Voice → standalone composer (no
 * screenshot), Sync → the foreground SyncService started
 * directly in the background (the service resolves the first
 * paired peer and cold-opens the workspace when the app process
 * has no live handle — no app UI opens).
 */
class ShortcutTrampolineActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
            null -> Unit
        }
        finish()
    }
}
