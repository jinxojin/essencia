package dev.essencia.mobile.widget

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import dev.essencia.mobile.MainActivity
import dev.essencia.mobile.capture.CaptureComposerActivity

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
 * screenshot), Sync → MainActivity MODE_SYNC (scaffold starts
 * the foreground sync exactly like Settings → Sync now).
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
            ShortcutTarget.SYNC -> startActivity(
                Intent(this, MainActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP,
                    )
                    putExtra(MainActivity.EXTRA_MODE, MainActivity.MODE_SYNC)
                },
            )
            null -> Unit
        }
        finish()
    }
}
