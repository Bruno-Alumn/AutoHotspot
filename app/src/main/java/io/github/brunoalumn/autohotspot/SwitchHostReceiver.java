// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Handles "Switch to …" on the switch notification. The new phone is woken first and the old one
 * is turned off only after the new one accepts, so a failed switch never costs the connection.
 */
public final class SwitchHostReceiver extends BroadcastReceiver {
    static final String ACTION_SWITCH_HOST = "io.github.brunoalumn.autohotspot.action.SWITCH_HOST";
    static final String EXTRA_OLD_ADDRESS = "old_address";
    static final String EXTRA_TARGET_ADDRESS = "target_address";

    /** Background broadcasts may run for 60 s; two stuck RFCOMM links could take longer. */
    private static final long MAX_RUN_MS = 50_000L;
    /** Keeps the process alive for the Wi-Fi scans HotspotClient schedules after a wake. */
    private static final long WIFI_NUDGE_MS = 5_500L;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION_SWITCH_HOST.equals(intent.getAction())) return;
        Context app = context.getApplicationContext();
        HostGuardrailManager.cancelSwitchNotification(app);

        HotspotPeerStore.Peer target = findPeer(app, intent.getStringExtra(EXTRA_TARGET_ADDRESS));
        HotspotPeerStore.Peer old = findPeer(app, intent.getStringExtra(EXTRA_OLD_ADDRESS));
        if (target == null) {
            toast(app, "That phone is no longer saved in AutoHotspot.");
            return;
        }

        PendingResult pending = goAsync();
        Handler main = new Handler(Looper.getMainLooper());
        AtomicBoolean finished = new AtomicBoolean();
        Runnable[] finishRef = new Runnable[1];
        Runnable finish = () -> {
            if (finished.compareAndSet(false, true)) {
                main.removeCallbacks(finishRef[0]);
                pending.finish();
            }
        };
        finishRef[0] = finish;
        main.postDelayed(finish, MAX_RUN_MS);

        HotspotClient.sendCommand(app, target, HotspotProtocol.CMD_ON, (ok, message) -> {
            toast(app, message);
            if (!ok) {
                finish.run();
                return;
            }
            PeerSession.onWakeAccepted(app, target);
            if (old == null || old.btAddress.equals(target.btAddress)) {
                main.postDelayed(finish, WIFI_NUDGE_MS);
                return;
            }
            HotspotClient.sendCommand(app, old, HotspotProtocol.CMD_OFF, (offOk, offMessage) -> {
                if (offOk) {
                    PeerSession.onTurnedOff(app, old.btAddress);
                } else {
                    toast(app, old.name + "'s hotspot may still be on. " + offMessage);
                }
                main.postDelayed(finish, WIFI_NUDGE_MS);
            });
        });
    }

    private static HotspotPeerStore.Peer findPeer(Context context, String address) {
        if (address == null || address.isEmpty()) return null;
        for (HotspotPeerStore.Peer peer : HotspotPeerStore.loadPeers(context)) {
            if (peer.btAddress.equalsIgnoreCase(address)) return peer;
        }
        return null;
    }

    private static void toast(Context context, String text) {
        Toast.makeText(context, text, Toast.LENGTH_LONG).show();
    }
}
