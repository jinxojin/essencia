package dev.essencia.mobile.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import dev.essencia.mobile.R
import dev.essencia.mobile.capture.CaptureComposerActivity

/**
 * 2x2 homescreen widget: two stacked full-width pill buttons —
 * Text (Secondary) over Voice (Primary) — quick capture shortcuts
 * (ADR-0097). Each opens the standalone composer directly
 * (no screenshot attached — the composer's blank-image branch)
 * so capture never opens the full app.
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

    private fun widgetViews(context: Context): RemoteViews {
        val kind = widgetPaletteKind(context)
        val colors = kind.palette
        val views = RemoteViews(context.packageName, R.layout.widget_capture)
        views.setInt(
            R.id.widget_capture_root,
            "setBackgroundResource",
            kind.surfaceBackgroundRes,
        )
        // Two stacked pill buttons: Text = Secondary surface pill,
        // Voice = Primary highlight pill (ink on highlight).
        views.setInt(
            R.id.widget_capture_text_row,
            "setBackgroundResource",
            kind.secondaryButtonRes,
        )
        views.setInt(
            R.id.widget_capture_voice_row,
            "setBackgroundResource",
            kind.primaryButtonRes,
        )
        views.setWidgetTextColor(R.id.widget_capture_header, colors.textSecondary)
        views.setWidgetTextColor(R.id.widget_capture_text_label, colors.textPrimary)
        views.setWidgetTextColor(R.id.widget_capture_voice_label, colors.highlightInk)
        views.setWidgetIconTint(R.id.widget_capture_text_icon, colors.textPrimary)
        views.setWidgetIconTint(R.id.widget_capture_voice_icon, colors.highlightInk)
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
        // Blank image path + title: no-screenshot composer entry
        // (ADR-0097). The activity is exported=false; a PendingIntent
        // created by this app still delivers (creator identity).
        val intent = CaptureComposerActivity.intent(context, mode, "", "")
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
