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
 * 2x2 homescreen widget: two stacked full-width icon-only pill
 * buttons — Text (Secondary pill, keyboard icon in textPrimary)
 * over Voice (Primary pill, mic icon in highlightInk), sharing
 * the cell height equally — quick capture shortcuts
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

    private fun widgetViews(context: Context): RemoteViews {
        // Palette colors (always-black reference cut reverted
        // same-day): Text = Secondary pill (surface + hairline,
        // keyboard icon in textPrimary — black in Light), Voice =
        // Primary pill (highlightFill, icon in highlightInk).
        val kind = widgetPaletteKind(context)
        val colors = kind.palette
        val views = RemoteViews(context.packageName, R.layout.widget_capture)
        views.setInt(
            R.id.widget_capture_root,
            "setBackgroundResource",
            kind.surfaceBackgroundRes,
        )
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
