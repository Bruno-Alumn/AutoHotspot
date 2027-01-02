// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSuggestion;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Sends a targeted unicast command to a single paired host phone through {@link PeerRelayClient}
 * and nudges Wi-Fi to join its hotspot automatically.
 */
final class HotspotClient {
    private static final String TAG = "AutoHotspotClient";
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private static final ExecutorService STATUS_POOL = Executors.newFixedThreadPool(6, r -> {
        Thread t = new Thread(r, "AutoHotspot-status");
        t.setDaemon(true);
        return t;
    });
    private static final ExecutorService PICK_POOL = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "AutoHotspot-pick");
        t.setDaemon(true);
        return t;
    });
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    interface Callback {
        void onComplete(boolean ok, String message);
    }

    interface StatusCallback {
        void onStatus(HotspotProtocol.HostStatus status, boolean live);
    }

    private HotspotClient() {}

    /** How each phone last answered, so the screens can tell "here" from "reachable". */
    private static final Map<String, PeerRelayClient.Route> ROUTES = new ConcurrentHashMap<>();

    static PeerRelayClient.Route routeOf(String btAddress) {
        return ROUTES.getOrDefault(WifiPeerStore.normalizeMac(btAddress), PeerRelayClient.Route.NONE);
    }

    static void queryStatus(Context context, HotspotPeerStore.Peer peer, StatusCallback callback) {
        queryStatus(context, peer, PeerRelayClient.COMMAND_BUDGET_MS, STATUS_POOL, callback);
    }

    /** Bounded, dedicated-pool poll for latency-sensitive Smart Pick so background polls can't starve it. */
    static void queryStatusForPick(Context context, HotspotPeerStore.Peer peer, long budgetMs,
                                   StatusCallback callback) {
        queryStatus(context, peer, budgetMs, PICK_POOL, callback);
    }

    private static void queryStatus(Context context, HotspotPeerStore.Peer peer, long budgetMs,
                                    ExecutorService pool, StatusCallback callback) {
        Context app = context.getApplicationContext();
        pool.execute(() -> {
            PeerRelayClient.Result r = exchange(app, peer, HotspotProtocol.CMD_STATUS, budgetMs);
            HotspotProtocol.HostStatus parsed =
                    HotspotProtocol.parseStatusResponse(r.reply, System.currentTimeMillis());
            if (parsed != null) {
                HotspotPeerStore.savePeerStatus(app, peer.btAddress, parsed);
                deliverStatus(callback, parsed, true);
            } else {
                deliverStatus(callback, HotspotPeerStore.loadPeerStatus(app, peer.btAddress), false);
            }
        });
    }

    private static PeerRelayClient.Result exchange(Context app, HotspotPeerStore.Peer peer,
                                                   String command) {
        return exchange(app, peer, command, PeerRelayClient.COMMAND_BUDGET_MS);
    }

    private static PeerRelayClient.Result exchange(Context app, HotspotPeerStore.Peer peer,
                                                   String command, long budgetMs) {
        PeerRelayClient.Result r = PeerRelayClient.exchange(app, peer.btAddress, command, false,
                budgetMs);
        ROUTES.put(WifiPeerStore.normalizeMac(peer.btAddress), r.route);
        return r;
    }

    private static void deliverStatus(StatusCallback cb, HotspotProtocol.HostStatus status, boolean live) {
        if (cb != null) MAIN.post(() -> cb.onStatus(status, live));
    }

    static void sendCommand(Context context, HotspotPeerStore.Peer peer, String command, Callback callback) {
        Context app = context.getApplicationContext();
        IO.execute(() -> {
            PeerRelayClient.Result r = exchange(app, peer, command);
            if (r.reply == null) {
                deliver(callback, false, describe(peer, r.problem));
                return;
            }
            if (!HotspotProtocol.isSuccessResponse(command, r.reply)) {
                String blocked = HostGuardrailManager.describeBlockedReply(peer.name, r.reply);
                deliver(callback, false, blocked != null ? blocked
                        : peer.name + " didn't respond as expected.");
                return;
            }

            if (HotspotProtocol.CMD_ON.equals(command)) {
                nudgeWifi(app, peer);
                // OK:HOTSPOT_ON only confirms the request arrived, not that the hotspot is up.
                String msg = r.route == PeerRelayClient.Route.TAILSCALE
                        ? "Wake sent to " + peer.name + ", but it may be too far away to join."
                        : peer.ssid.isEmpty()
                        ? "Wake sent to " + peer.name + ". Open Wi-Fi if it doesn't join by itself."
                        : "Wake sent to " + peer.name + ". Wi-Fi can join " + peer.ssid
                                + " once it appears.";
                deliver(callback, true, msg);
            } else if (HotspotProtocol.CMD_OFF.equals(command)) {
                deliver(callback, true, "Turn-off requested on " + peer.name + ".");
            } else if (PhoneRinger.CMD_RING.equals(command)) {
                deliver(callback, true, peer.name + " is ringing.");
            } else {
                deliver(callback, true, peer.name
                        + (r.route.isWifi() ? " is online and ready." : " is nearby and ready."));
            }
        });
    }

    private static String describe(HotspotPeerStore.Peer peer, PeerRelayClient.Problem problem) {
        switch (problem) {
            case PERMISSION:
                return "Bluetooth permission required";
            case BLUETOOTH_OFF:
                return "Turn on Bluetooth first";
            case BAD_ADDRESS:
                return "Invalid Bluetooth address";
            case NOT_BONDED:
                return "Pair " + peer.name + " in Bluetooth Settings first";
            default:
                return "Couldn't reach " + peer.name
                        + " — make sure Bluetooth and Remote wake are on there.";
        }
    }

    @SuppressWarnings("deprecation")
    private static void nudgeWifi(Context app, HotspotPeerStore.Peer peer) {
        try {
            WifiManager wm = app.getSystemService(WifiManager.class);
            if (wm == null) return;
            if (!peer.ssid.isEmpty()) {
                WifiNetworkSuggestion.Builder b = new WifiNetworkSuggestion.Builder()
                        .setSsid(peer.ssid)
                        .setIsAppInteractionRequired(false);
                if (!peer.password.isEmpty()) {
                    b.setWpa2Passphrase(peer.password);
                }
                wm.addNetworkSuggestions(Collections.singletonList(b.build()));
            }
            // Trigger immediate scans after 2s and 5s so Android auto-joins the newly raised AP.
            MAIN.postDelayed(() -> {
                try { wm.startScan(); } catch (Throwable ignored) {}
            }, 2200L);
            MAIN.postDelayed(() -> {
                try { wm.startScan(); } catch (Throwable ignored) {}
            }, 5200L);
        } catch (Throwable t) {
            Log.w(TAG, "Wi-Fi nudge skipped", t);
        }
    }

    private static void deliver(Callback cb, boolean ok, String msg) {
        if (cb != null) MAIN.post(() -> cb.onComplete(ok, msg));
    }
}
