// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.PendingIntent;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.Intent;
import android.content.pm.PackageManager;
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
        refreshTile();
    }

    private void refreshTile() {
        Tile tile = getQsTile();
        if (tile == null) return;
        UiPrefs.setQsTileAdded(this, true);
        List<HotspotPeerStore.Peer> peers = HotspotPeerStore.loadPeers(this);
        HotspotPeerStore.Peer woken = recentlyWoken(peers);
        String subtitle;
        boolean active = false;
        if (peers.isEmpty()) {
            subtitle = "Add a phone";
        } else if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) {
            subtitle = "Permission needed";
        } else if (!isBluetoothOn()) {
            subtitle = "Bluetooth is off";
        } else if (woken != null) {
            subtitle = "Wake sent · " + PeerUiModel.compactName(woken.name);
            active = true;
        } else if (peers.size() == 1) {
            subtitle = PeerUiModel.compactName(peers.get(0).name);
        } else {
            subtitle = peers.size() + " phones";
        }
        tile.setLabel("Auto Hotspot");
        tile.setSubtitle(subtitle);
        // Avoid repeating "Wake sent" in both contentDescription and stateDescription.
        tile.setContentDescription("Auto Hotspot, "
                + (woken != null ? PeerUiModel.compactName(woken.name) : subtitle));
        tile.setStateDescription(active ? "Wake sent" : null);
        // Lit only while a wake is recent. This phone can't see whether the hotspot is really on,
        // so merely having phones saved must not look like an active connection.
        tile.setState(active ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        tile.updateTile();
    }

    @Override
    public void onTileAdded() {
        super.onTileAdded();
        UiPrefs.setQsTileAdded(this, true);
    }

    @Override
    public void onTileRemoved() {
        super.onTileRemoved();
        UiPrefs.setQsTileAdded(this, false);
    }

    private HotspotPeerStore.Peer recentlyWoken(List<HotspotPeerStore.Peer> peers) {
        long now = System.currentTimeMillis();
        for (HotspotPeerStore.Peer p : peers) {
            if (UiPrefs.activeWakeMs(this, p.btAddress, now) > 0L) return p;
        }
        return null;
    }

    private boolean isBluetoothOn() {
        BluetoothManager bm = getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
        return adapter != null && adapter.isEnabled();
    }

    @Override
    public void onClick() {
        super.onClick();
        if (isLocked()) {
            unlockAndRun(this::handleClick);
        } else {
            handleClick();
        }
    }

    private void handleClick() {
        boolean readyForBluetooth = checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED && isBluetoothOn();
        if (readyForBluetooth && TileActionMode.isInstantSmartWake(this)
                && TileActionMode.handleInstantSmartWake(this, this::refreshTile)) {
            return;
        }
        launchPicker();
    }

    @SuppressWarnings("deprecation")
    @SuppressLint("StartActivityAndCollapseDeprecated")
    private void launchPicker() {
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
