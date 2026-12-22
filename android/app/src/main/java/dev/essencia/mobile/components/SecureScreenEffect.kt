package dev.essencia.mobile.components

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.Window
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext

/**
 * Screens that show a secret call [SecureScreenEffect] while the secret
 * is on screen. It sets `FLAG_SECURE` on the host Activity window, so
 * screenshots, screen recording, and the recent-apps thumbnail stay
 * blank instead of capturing a vault key or a bearer token.
 *
 * The flag is a window property, not Compose state, so the effect
 * snapshots what it changes: it adds the flag only when the window did
 * not already carry it, and clears it on dispose only when this effect
 * was the one that added it. A window that was already secure (host app
 * policy, another secret surface) is never loosened.
 */
@Composable
internal fun SecureScreenEffect(active: Boolean) {
    val context = LocalContext.current
    DisposableEffect(context, active) {
        val window = if (active) context.hostActivityWindow() else null
        // `Window.getFlags()` is not public API; the attributes holder
        // exposes the same mask, so the snapshot reads from there.
        val currentFlags = window?.attributes?.flags ?: 0
        val addedByUs = window != null &&
            (currentFlags and WindowManager.LayoutParams.FLAG_SECURE) == 0
        if (window != null && addedByUs) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        onDispose {
            if (window != null && addedByUs) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
    }
}

/** The host Activity window, or null when no Activity sits in the
 *  context chain (a service context carries no window flag). */
private fun Context.hostActivityWindow(): Window? {
    var candidate = this
    // Bounded walk: a ContextWrapper chain is short, and the bound keeps
    // a pathological self-referencing wrapper from looping forever.
    repeat(16) {
        if (candidate is Activity) return candidate.window
        candidate = candidate as? ContextWrapper ?: return null
    }
    return null
}
