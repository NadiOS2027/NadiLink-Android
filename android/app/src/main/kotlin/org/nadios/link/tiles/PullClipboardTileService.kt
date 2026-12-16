package org.nadios.link.tiles

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import org.nadios.link.R
import org.nadios.link.core.LinkForegroundService
import org.nadios.link.core.LinkRepository

/**
 * Tier 0 Quick Settings Tile: user-triggered Pull Clipboard from Nadi OS PC -> Android.
 */
class PullClipboardTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        val repo = LinkRepository.getInstance(this)
        val snap = repo.uiState.value.snapshot
        val pending = snap.pendingRemoteClipboard
        val online = snap.pairedPeers.firstOrNull { it.connected }

        tile.label = getString(R.string.tile_pull_clipboard)
        when {
            pending != null -> {
                tile.state = Tile.STATE_ACTIVE
                tile.subtitle = "${pending.kind} · ${pending.peerName}"
            }
            online != null -> {
                tile.state = Tile.STATE_ACTIVE
                tile.subtitle = online.deviceName
            }
            else -> {
                tile.state = Tile.STATE_INACTIVE
                tile.subtitle = "Offline"
            }
        }
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        LinkForegroundService.ensureStarted(this)
        val intent = ClipboardActionActivity.createIntent(this, ClipboardActionActivity.ACTION_PULL)
        launchTrampoline(intent)
    }

    private fun launchTrampoline(intent: Intent) {
        if (Build.VERSION.SDK_INT >= 34) {
            val pi = PendingIntent.getActivity(
                this,
                7302,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
