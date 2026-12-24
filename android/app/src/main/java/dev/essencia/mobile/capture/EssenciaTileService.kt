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
 * Quick Settings tile → instant capture (M1 entry points, ADR
 * capture philosophy: the phone captures instantly, never waits).
 *
 * Tapping the tile opens the compose screen (the app's primary
 * surface). The tile is a plain action button: it never reflects or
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
        val intent = Intent(this, EssenciaActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val start = {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pendingIntent = PendingIntent.getActivity(
                    this,
                    0,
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
}
