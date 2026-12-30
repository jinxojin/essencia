package dev.essencia.mobile.capture

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import dev.essencia.mobile.EssenciaActivity
import dev.essencia.mobile.R

/**
 * Quick Settings tile for Meeting Mode (ADR-0111 fast entry). The tile
 * mirrors the live [MeetingRecorderService] session: STATE_ACTIVE while
 * a session runs (subtitle "Recording", or "Paused" on API 29+),
 * STATE_INACTIVE when nothing runs.
 *
 * One tap toggles the session: it opens [EssenciaActivity] in meeting
 * mode with `EXTRA_MEETING_AUTOSTART` set only when no session is
 * active, so the scaffold starts a fresh recording or just reopens the
 * sheet. Like [EssenciaTileService] the tile is a plain action button —
 * it never does background work, and the recording itself stays in the
 * foreground service the user started.
 */
class MeetingTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        val active = MeetingRecorderService.isSessionActive()
        val paused = MeetingRecorderService.isPaused()
        qsTile?.apply {
            label = getString(R.string.meeting_tile_label)
            // Distinct Twin-Reel glyph (2026-12-29 widget/QS polish): the
            // Tape tile no longer shares the capture tile's ring, so the
            // two tiles read apart in the QS editor.
            icon = Icon.createWithResource(this@MeetingTileService, R.drawable.ic_tile_tape)
            subtitle = if (active && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                getString(
                    if (paused) {
                        R.string.meeting_tile_subtitle_paused
                    } else {
                        R.string.meeting_tile_subtitle_recording
                    },
                )
            } else {
                null
            }
            state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        val intent = Intent(this, EssenciaActivity::class.java)
            .putExtra(EssenciaActivity.EXTRA_MODE, EssenciaActivity.MODE_MEETING)
            .putExtra(
                EssenciaActivity.EXTRA_MEETING_AUTOSTART,
                !MeetingRecorderService.isSessionActive(),
            )
            .apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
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
        /** Open-app PendingIntent request code (2026-12-30 routing
         *  handout): the tape tile owns code 5, disjoint from every other
         *  activity deep-link (capture 0, sync 1, reminders 2, local API
         *  3, recording notification 4). */
        internal const val OPEN_ACTIVITY_REQUEST_CODE = 5
    }
}