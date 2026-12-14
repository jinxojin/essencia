package dev.essencia.mobile.widget

import android.widget.RemoteViews
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb

/**
 * RemoteViews color setters (ADR-0097). Widgets follow the
 * reference look — black cards with white ink in every mode —
 * so providers pass fixed ExtraDark-token colors through these
 * helpers. RemoteViews has no typed color setters on all API
 * levels; the reflection-backed setInt setters drive the public
 * View methods.
 */
internal fun RemoteViews.setWidgetTextColor(viewId: Int, color: Color) {
    setInt(viewId, "setTextColor", color.toArgb())
}

internal fun RemoteViews.setWidgetIconTint(viewId: Int, color: Color) {
    setInt(viewId, "setColorFilter", color.toArgb())
}
