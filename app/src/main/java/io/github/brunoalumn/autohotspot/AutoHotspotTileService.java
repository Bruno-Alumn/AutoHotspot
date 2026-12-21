// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.app.PendingIntent;
import android.content.Intent;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import java.util.List;

/**
 * 1-tap Quick Settings tile that opens a compact floating picker right over
 * whatever you're doing so you can choose exactly which paired phone (e.g.
 * Z Flip5 vs S24 Ultra) should turn on its hotspot.
 */
public final class AutoHotspotTileService extends TileService {
    @Override
    public void onStartListening() {
        super.onStartListening();
        Tile tile = getQsTile();
        if (tile == null) return;
        List<HotspotPeerStore.Peer> peers = HotspotPeerStore.loadPeers(this);
        tile.setLabel("Auto Hotspot");
        if (Build.VERSION.SDK_INT >= 29) {
            if (peers.isEmpty()) {
                tile.setSubtitle("Add a phone");
            } else if (peers.size() == 1) {
                tile.setSubtitle(peers.get(0).name);
            } else {
                tile.setSubtitle(peers.size() + " phones");
            }
        }
        tile.setState(peers.isEmpty() ? Tile.STATE_INACTIVE : Tile.STATE_ACTIVE);
        tile.updateTile();
    }

    @Override
    public void onClick() {
        super.onClick();
        Intent intent = new Intent(this, HotspotPickerActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        if (Build.VERSION.SDK_INT >= 34) {
            PendingIntent pi = PendingIntent.getActivity(
                    this, 100, intent,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            startActivityAndCollapse(pi);
        } else {
            startActivityAndCollapse(intent);
        }
    }
}
