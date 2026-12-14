package dev.essencia.mobile.widget

import android.content.Context
import android.content.res.Configuration
import android.widget.RemoteViews
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import dev.essencia.mobile.R
import dev.essencia.mobile.theme.EssenciaTokens

/**
 * Widget color scheme (ADR-0097): follows DEVICE night mode,
 * inverted like the official Nothing widgets — device Light
 * shows black cards with white ink, device Dark shows white
 * cards with black ink (maintainer screenshots, 2026-12-14).
 * In-app theme prefs deliberately do NOT drive widgets.
 * Colors are fixed ExtraDark/Light token values per scheme.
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
    /** Device Light → black card, white ink, white Text pill. */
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

    /** Device Dark → white card, black ink, black Text pill. */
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
    val night = (context.resources.configuration.uiMode and
        Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    return if (night) WidgetColorScheme.LIGHT_CARD else WidgetColorScheme.DARK_CARD
}

/** RemoteViews has no typed color setters on all API levels; the
 *  reflection-backed setInt setters drive the public View methods. */
internal fun RemoteViews.setWidgetTextColor(viewId: Int, color: Color) {
    setInt(viewId, "setTextColor", color.toArgb())
}

internal fun RemoteViews.setWidgetIconTint(viewId: Int, color: Color) {
    setInt(viewId, "setColorFilter", color.toArgb())
}
