package dev.essencia.mobile.capture

import android.app.PendingIntent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import dev.essencia.mobile.R

/**
 * Quick Settings tile → instant capture (ADR capture philosophy: the
 * phone captures instantly, never waits).
 *
 * Tapping the tile launches [CaptureComposerActivity] directly in text
 * mode. The tile is a plain action button: it never reflects or
 * triggers sync, network, or background work by itself.
 */
class EssenciaTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            label = getString(R.string.tile_label)
            icon = Icon.createWithResource(this@EssenciaTileService, R.drawable.ic_tile)
            state = Tile.STATE_INACTIVE
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        val intent = CaptureComposerActivity.intent(
            this,
            CaptureComposerActivity.MODE_TEXT,
            "",
            "",
        )
        val start = {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pendingIntent = PendingIntent.getActivity(
                    this,
                    OPEN_ACTIVITY_REQUEST_CODE,
                    intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                startActivityAndCollapse(pendingIntent)
            } else {
                // Pre-34 overload (deprecated in 34+, hence the branch).
                startActivityAndCollapse(intent)
            }
        }
        if (isLocked) {
            unlockAndRun(start)
        } else {
            start()
        }
    }

    companion object {
        /** Open-composer PendingIntent request code: disjoint from
         *  CaptureNotification (0), SyncService (1), TaskReminders (2),
         *  LocalApiService (3), MeetingRecorderService (4), and
         *  MeetingTileService (5). */
        internal const val OPEN_ACTIVITY_REQUEST_CODE = 6
    }
}
