package dev.essencia.mobile.widget

import android.app.UiModeManager
import android.content.Context
import android.widget.RemoteViews
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import dev.essencia.mobile.theme.EssenciaTokens

/**
 * Widget theming (ADR-0097): colors/backgrounds live in resources
 * (`@color/widget_*` + `drawable-night` variants) so the launcher
 * re-resolves them itself on device light/dark flips — recorded
 * RemoteViews color actions never re-resolve and left widgets
 * stuck on their first render (field-reported 2026-12-14).
 * Direct device matching: dark device → dark widgets.
 * Providers set only text/clicks, plus the overdue due tint
 * below (the one color that depends on task state, read from
 * the authoritative `UiModeManager` night setting).
 */
internal fun widgetDueErrorColor(context: Context): Color {
    val night = context.getSystemService(UiModeManager::class.java)?.nightMode ==
        UiModeManager.MODE_NIGHT_YES
    return if (night) {
        EssenciaTokens.ExtraDark.error
    } else {
        EssenciaTokens.Light.error
    }
}

/** Reflection-backed setInt setter for the public View method. */
internal fun RemoteViews.setWidgetTextColor(viewId: Int, color: Color) {
    setInt(viewId, "setTextColor", color.toArgb())
}
