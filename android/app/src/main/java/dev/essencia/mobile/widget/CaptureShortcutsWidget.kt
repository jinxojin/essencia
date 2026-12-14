package dev.essencia.mobile.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import dev.essencia.mobile.R
import dev.essencia.mobile.capture.CaptureComposerActivity

/**
 * 2x2 homescreen widget: two stacked full-width icon-only pill
 * buttons — Text over Voice, sharing the cell height equally —
 * quick capture shortcuts on a device-driven inverted card
 * (see WidgetPalette)
 * (ADR-0097). Taps route through ShortcutTrampolineActivity
 * (invisible NoDisplay window) into the standalone composer
 * (no screenshot attached — the composer's blank-image branch),
 * so the launcher's tap-origin launch morph lands on an empty
 * window and only the dock's bottom glide animates, as with
 * Essential Key entries. Capture never opens the full app.
 */
class CaptureShortcutsWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        appWidgetIds.forEach { id ->
            appWidgetManager.updateAppWidget(id, widgetViews(context))
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        super.onReceive(context, intent)
        // Device night-mode flips recolor widgets immediately
        // (scheme is inverted vs device mode — see WidgetPalette).
        if (intent?.action == Intent.ACTION_CONFIGURATION_CHANGED) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(
                ComponentName(context, CaptureShortcutsWidgetProvider::class.java),
            )
            if (ids.isNotEmpty()) onUpdate(context, manager, ids)
        }
    }

    private fun widgetViews(context: Context): RemoteViews {
        // Device-driven inverted scheme (see WidgetPalette):
        // device Light = black card, white Text pill (black
        // keyboard), dark Voice pill (white mic); device Dark =
        // white card, black Text pill (white keyboard), light
        // Voice pill (black mic).
        val scheme = widgetColorScheme(context)
        val views = RemoteViews(context.packageName, R.layout.widget_capture)
        views.setInt(
            R.id.widget_capture_root,
            "setBackgroundResource",
            scheme.cardBackgroundRes,
        )
        views.setInt(
            R.id.widget_capture_text_row,
            "setBackgroundResource",
            scheme.textButtonRes,
        )
        views.setInt(
            R.id.widget_capture_voice_row,
            "setBackgroundResource",
            scheme.voiceButtonRes,
        )
        views.setWidgetIconTint(R.id.widget_capture_text_icon, scheme.textIconColor)
        views.setWidgetIconTint(R.id.widget_capture_voice_icon, scheme.voiceIconColor)
        views.setOnClickPendingIntent(
            R.id.widget_capture_text_row,
            captureIntent(context, 1, CaptureComposerActivity.MODE_TEXT),
        )
        views.setOnClickPendingIntent(
            R.id.widget_capture_voice_row,
            captureIntent(context, 2, CaptureComposerActivity.MODE_VOICE),
        )
        return views
    }

    private fun captureIntent(context: Context, requestCode: Int, mode: String): PendingIntent {
        // Via the trampoline (see class doc): the launcher morph
        // targets its invisible window, not the composer.
        val intent = Intent(context, ShortcutTrampolineActivity::class.java).apply {
            action = if (mode == CaptureComposerActivity.MODE_TEXT) {
                ACTION_TEXT_CAPTURE
            } else {
                ACTION_VOICE_CAPTURE
            }
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION,
            )
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
