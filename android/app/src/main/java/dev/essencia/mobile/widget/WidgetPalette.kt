package dev.essencia.mobile.widget

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.widget.RemoteViews
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import dev.essencia.mobile.R
import dev.essencia.mobile.theme.EssenciaTokens

/**
 * Widget color scheme (ADR-0097): follows DEVICE night mode
 * DIRECTLY (dark device → dark widgets, light → light;
 * maintainer correction 2026-12-14 — an inverted scheme
 * matching official Nothing widgets was tried first and
 * rejected by the maintainer). In-app theme prefs do NOT
 * drive widgets. Colors are fixed ExtraDark/Light token
 * values per scheme.
 */
internal enum class WidgetColorScheme(
    val cardBackgroundRes: Int,
    val textButtonRes: Int,
    val voiceButtonRes: Int,
    val titleColor: Color,
    val dueColor: Color,
    val dueErrorColor: Color,
    val textIconColor: Color,
    val voiceIconColor: Color,
) {
    /** Device Dark → black card, white ink, white Text pill. */
    DARK_CARD(
        cardBackgroundRes = R.drawable.bg_widget_surface_black,
        textButtonRes = R.drawable.bg_widget_button_white,
        voiceButtonRes = R.drawable.bg_widget_button_raised_dark,
        titleColor = EssenciaTokens.ExtraDark.textDisplay,
        dueColor = EssenciaTokens.ExtraDark.textDisplay,
        dueErrorColor = EssenciaTokens.ExtraDark.error,
        textIconColor = EssenciaTokens.ExtraDark.highlightInk,
        voiceIconColor = EssenciaTokens.ExtraDark.textDisplay,
    ),

    /** Device Light → white card, black ink, black Text pill. */
    LIGHT_CARD(
        cardBackgroundRes = R.drawable.bg_widget_surface_white,
        textButtonRes = R.drawable.bg_widget_button_black,
        voiceButtonRes = R.drawable.bg_widget_button_light_grey,
        titleColor = EssenciaTokens.Light.textDisplay,
        dueColor = EssenciaTokens.Light.textDisplay,
        dueErrorColor = EssenciaTokens.Light.error,
        textIconColor = EssenciaTokens.ExtraDark.textDisplay,
        voiceIconColor = EssenciaTokens.Light.textDisplay,
    ),
}

internal fun widgetColorScheme(context: Context): WidgetColorScheme {
    // UiModeManager is the authoritative current night setting;
    // a broadcast receiver's Configuration can lag the flip that
    // triggered the update (widgets stuck on first render —
    // field-reported 2026-12-14).
    val night = context.getSystemService(UiModeManager::class.java)?.nightMode ==
        UiModeManager.MODE_NIGHT_YES ||
        (context.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES &&
        context.getSystemService(UiModeManager::class.java) == null
    return if (night) WidgetColorScheme.DARK_CARD else WidgetColorScheme.LIGHT_CARD
}

/** RemoteViews has no typed color setters on all API levels; the
 *  reflection-backed setInt setters drive the public View methods. */
internal fun RemoteViews.setWidgetTextColor(viewId: Int, color: Color) {
    setInt(viewId, "setTextColor", color.toArgb())
}

internal fun RemoteViews.setWidgetIconTint(viewId: Int, color: Color) {
    setInt(viewId, "setColorFilter", color.toArgb())
}
