package dev.essencia.mobile.widget

import android.content.Context
import android.content.res.Configuration
import android.widget.RemoteViews
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import dev.essencia.mobile.R
import dev.essencia.mobile.theme.EssenciaColorPalette
import dev.essencia.mobile.theme.EssenciaTokens

/**
 * Widget palette resolution (ADR-0097): RemoteViews cannot read
 * Compose locals, so providers resolve the same palette the
 * composer activity does — manual theme prefs (`essencia_theme`)
 * over the system night mode — from [EssenciaTokens] directly.
 * (An always-black reference-look cut was reverted same-day at
 * maintainer request: widgets follow the active palette again,
 * keeping only the reference geometry — 28dp card corners, no
 * header labels, serif title.)
 */
internal enum class WidgetPaletteKind(
    val palette: EssenciaColorPalette,
    val surfaceBackgroundRes: Int,
    val secondaryButtonRes: Int,
    val primaryButtonRes: Int,
) {
    LIGHT(
        EssenciaTokens.Light,
        R.drawable.bg_widget_surface_light,
        R.drawable.bg_widget_button_secondary_light,
        R.drawable.bg_widget_button_primary_light,
    ),
    DARK(
        EssenciaTokens.Dark,
        R.drawable.bg_widget_surface_dark,
        R.drawable.bg_widget_button_secondary_dark,
        R.drawable.bg_widget_button_primary_dark,
    ),
    EXTRA_DARK(
        EssenciaTokens.ExtraDark,
        R.drawable.bg_widget_surface_extra,
        R.drawable.bg_widget_button_secondary_extra,
        R.drawable.bg_widget_button_primary_extra,
    ),
}

internal fun widgetPaletteKind(context: Context): WidgetPaletteKind {
    val themePrefs = context.getSharedPreferences("essencia_theme", Context.MODE_PRIVATE)
    val themeMode = themePrefs.getString("theme_mode", "system") ?: "system"
    val extraDark = themePrefs.getBoolean("extra_dark", false)
    val systemDark = (context.resources.configuration.uiMode and
        Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    return when (themeMode) {
        "light" -> WidgetPaletteKind.LIGHT
        "dark" -> if (extraDark) {
            WidgetPaletteKind.EXTRA_DARK
        } else {
            WidgetPaletteKind.DARK
        }
        else -> if (systemDark) {
            if (extraDark) WidgetPaletteKind.EXTRA_DARK else WidgetPaletteKind.DARK
        } else {
            WidgetPaletteKind.LIGHT
        }
    }
}

/** RemoteViews has no typed color setters on all API levels; the
 *  reflection-backed setInt setters drive the public View methods. */
internal fun RemoteViews.setWidgetTextColor(viewId: Int, color: Color) {
    setInt(viewId, "setTextColor", color.toArgb())
}

internal fun RemoteViews.setWidgetIconTint(viewId: Int, color: Color) {
    setInt(viewId, "setColorFilter", color.toArgb())
}
