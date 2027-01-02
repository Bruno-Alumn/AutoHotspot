// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSuggestion;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
    /** Created on first use, so the pure helpers here still run in plain JVM tests. */
    private static final class Main {
        static final Handler HANDLER = new Handler(Looper.getMainLooper());
    }

    interface Callback {
        void onComplete(boolean ok, String message);
    }

    interface StatusCallback {
        void onStatus(HotspotProtocol.HostStatus status, boolean live);
    }

    interface RouteStatusCallback {
        void onStatus(HotspotProtocol.HostStatus status, boolean live, PeerRelayClient.Route route);
    }

    private HotspotClient() {}

    /** How each phone last answered, so the screens can tell "here" from "reachable". */
    private static final Map<String, PeerRelayClient.Route> ROUTES = new ConcurrentHashMap<>();

    static PeerRelayClient.Route routeOf(String btAddress) {
        return ROUTES.getOrDefault(WifiPeerStore.normalizeMac(btAddress), PeerRelayClient.Route.NONE);
    }

    static void queryStatus(Context context, HotspotPeerStore.Peer peer, StatusCallback callback) {
        queryStatus(context, peer, PeerRelayClient.COMMAND_BUDGET_MS, STATUS_POOL,
                callback == null ? null : (status, live, route) -> callback.onStatus(status, live));
    }

    /** Bounded, dedicated-pool poll for latency-sensitive Smart Pick so background polls can't starve it. */
    static void queryStatusForPick(Context context, HotspotPeerStore.Peer peer, long budgetMs,
                                   RouteStatusCallback callback) {
        queryStatus(context, peer, budgetMs, PICK_POOL, callback);
    }

    private static void queryStatus(Context context, HotspotPeerStore.Peer peer, long budgetMs,
                                    ExecutorService pool, RouteStatusCallback callback) {
        Context app = context.getApplicationContext();
        pool.execute(() -> {
            PeerRelayClient.Result r = exchange(app, peer, HotspotProtocol.CMD_STATUS, budgetMs);
            HotspotProtocol.HostStatus parsed =
                    HotspotProtocol.parseStatusResponse(r.reply, System.currentTimeMillis());
            if (parsed != null) {
                HotspotPeerStore.savePeerStatus(app, peer.btAddress, parsed);
                deliverStatus(callback, parsed, true, r.route);
            } else {
                deliverStatus(callback, HotspotPeerStore.loadPeerStatus(app, peer.btAddress),
                        false, r.route);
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

    private static void deliverStatus(RouteStatusCallback cb, HotspotProtocol.HostStatus status,
                                      boolean live, PeerRelayClient.Route route) {
        if (cb != null) Main.HANDLER.post(() -> cb.onStatus(status, live, route));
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
                deliver(callback, false, describeReplyError(peer.name, r.reply));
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

    static String describeReplyError(String peerName, String reply) {
        String name = peerName == null || peerName.trim().isEmpty() ? "That phone" : peerName.trim();
        String blocked = HostGuardrailManager.describeBlockedReply(name, reply);
        if (blocked != null) return blocked;
        if ((HotspotProtocol.RESP_ERR_PREFIX + "HOST_DISABLED").equals(reply)) {
            return "Remote wake is off on " + name + ". Turn it on there.";
        }
        if ((HotspotProtocol.RESP_ERR_PREFIX + "UNKNOWN_COMMAND").equals(reply)) {
            return "Update AutoHotspot on " + name + " to use this.";
        }
        return name + " didn't respond as expected.";
    }

    static String describe(HotspotPeerStore.Peer peer, PeerRelayClient.Problem problem) {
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
                WifiNetworkSuggestion suggestion = buildSuggestion(peer);
                int status = wm.addNetworkSuggestions(Collections.singletonList(suggestion));
                if (status == WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_ADD_DUPLICATE) {
                    // Credentials may have changed; refresh all saved peer suggestions cleanly.
                    wm.removeNetworkSuggestions(Collections.emptyList());
                    List<WifiNetworkSuggestion> refreshed = new ArrayList<>();
                    Set<String> seenSsids = new HashSet<>();
                    refreshed.add(suggestion);
                    seenSsids.add(peer.ssid);
                    for (HotspotPeerStore.Peer other : HotspotPeerStore.loadPeers(app)) {
                        if (!other.ssid.isEmpty() && seenSsids.add(other.ssid)) {
                            try {
                                refreshed.add(buildSuggestion(other));
                            } catch (RuntimeException ignored) {}
                        }
                    }
                    wm.addNetworkSuggestions(refreshed);
                } else if (status != WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS) {
                    Log.w(TAG, "Wi-Fi suggestion status: " + status);
                }
            }
            // Trigger immediate scans after 2s and 5s so Android auto-joins the newly raised AP.
            Main.HANDLER.postDelayed(() -> {
                try { wm.startScan(); } catch (Throwable ignored) {}
            }, 2200L);
            Main.HANDLER.postDelayed(() -> {
                try { wm.startScan(); } catch (Throwable ignored) {}
            }, 5200L);
        } catch (Throwable t) {
            Log.w(TAG, "Wi-Fi nudge skipped", t);
        }
    }

    private static WifiNetworkSuggestion buildSuggestion(HotspotPeerStore.Peer peer) {
        WifiNetworkSuggestion.Builder b = new WifiNetworkSuggestion.Builder()
                .setSsid(peer.ssid)
                .setIsMetered(true)
                .setIsAppInteractionRequired(false);
        if (!peer.password.isEmpty()) {
            b.setWpa2Passphrase(peer.password);
        }
        return b.build();
    }

    private static void deliver(Callback cb, boolean ok, String msg) {
        if (cb != null) Main.HANDLER.post(() -> cb.onComplete(ok, msg));
    }
}
