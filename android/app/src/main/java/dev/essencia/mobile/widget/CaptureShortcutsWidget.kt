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
import dev.essencia.mobile.theme.EssenciaIcons
import dev.essencia.mobile.theme.UiIcon

/** Asks the system to re-run [CaptureShortcutsWidgetProvider.onUpdate]
 *  for every placed widget. The Settings icon-pack switch calls this so
 *  the pill glyphs repaint with the new pack. */
object CaptureShortcutsWidgetRefresher {
    fun refresh(context: Context) {
        val manager = AppWidgetManager.getInstance(context)
        val ids = manager.getAppWidgetIds(
            ComponentName(context, CaptureShortcutsWidgetProvider::class.java),
        )
        if (ids.isEmpty()) return
        val intent = Intent(context, CaptureShortcutsWidgetProvider::class.java)
            .setAction(AppWidgetManager.ACTION_APPWIDGET_UPDATE)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
        context.sendBroadcast(intent)
    }
}

/**
 * 2x2 homescreen widget: two stacked full-width icon-only pill
 * buttons — Text over Voice, sharing the cell height equally —
 * quick capture shortcuts on a device-matched card (colors come
 * entirely from the `widget_*` resources, values-night overrides)
 * (ADR-0097). Taps route through ShortcutTrampolineActivity
 * (invisible NoDisplay window) into the standalone composer
 * (no screenshot attached — the composer's blank-image branch),
 * so the launcher's tap-origin launch morph lands on an empty
 * window and only the dock's bottom glide animates, as with
 * Essential Key entries. Capture never opens the full app.
 *
 * The two pill glyphs follow the saved icon pack (2026-12-29
 * polish): [EssenciaIcons.resource] with [savedIconPack], the same
 * routing point every in-app glyph uses, so a pack switch in
 * Settings repaints the widget through
 * [CaptureShortcutsWidgetRefresher].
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
        // Colors/backgrounds/tints come entirely from resources
        // (layout + values-night/drawable-night) so the launcher
        // re-resolves them on device flips; the provider sets the
        // pack glyphs and the clicks.
        val views = RemoteViews(context.packageName, R.layout.widget_capture)
        val pack = EssenciaIcons.savedIconPack(context)
        views.setImageViewResource(
            R.id.widget_capture_text_icon,
            EssenciaIcons.resource(pack, UiIcon.Keyboard),
        )
        views.setImageViewResource(
            R.id.widget_capture_voice_icon,
            EssenciaIcons.resource(pack, UiIcon.Microphone),
        )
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
