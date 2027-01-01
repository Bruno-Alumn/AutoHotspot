// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

final class HotspotPeerStore {
    private static final String PREFS = "autohotspot_prefs";
    private static final String KEY_PEERS = "peers_json";
    private static final String KEY_HOST_ENABLED = "host_enabled";
    private static final String KEY_DEVICE_ROLE = "device_role";
    private static final String KEY_STATUS_PREFIX = "peer_status_";

    static final String ROLE_UNSET = "";
    static final String ROLE_CLIENT = "client";
    static final String ROLE_HOST = "host";
    static final String ROLE_BOTH = "both";

    static final class Peer {
        final String name;
        final String btAddress;
        final String ssid;
        final String password;

        Peer(String name, String btAddress, String ssid, String password) {
            this.name = name == null ? "" : name.trim();
            this.btAddress = btAddress == null ? "" : btAddress.trim().toUpperCase(Locale.ROOT);
            this.ssid = ssid == null ? "" : ssid.trim();
            this.password = password == null ? "" : password;
        }
    }

    private HotspotPeerStore() {}

    static boolean isHostEnabled(Context context) {
        return prefs(context).getBoolean(KEY_HOST_ENABLED, false);
    }

    static void setHostEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_HOST_ENABLED, enabled).apply();
    }

    static String getDeviceRole(Context context) {
        return prefs(context).getString(KEY_DEVICE_ROLE, ROLE_UNSET);
    }

    static void setDeviceRole(Context context, String role) {
        String safe = (ROLE_CLIENT.equals(role) || ROLE_HOST.equals(role) || ROLE_BOTH.equals(role))
                ? role : ROLE_UNSET;
        prefs(context).edit().putString(KEY_DEVICE_ROLE, safe).apply();
    }

    static List<Peer> loadPeers(Context context) {
        String raw = prefs(context).getString(KEY_PEERS, "[]");
        return parseJson(raw);
    }

    static synchronized void savePeer(Context context, Peer peer) {
        List<Peer> peers = loadPeers(context);
        List<Peer> updated = new ArrayList<>();
        boolean replaced = false;
        for (Peer existing : peers) {
            if (existing.btAddress.equalsIgnoreCase(peer.btAddress)) {
                updated.add(peer);
                replaced = true;
            } else {
                updated.add(existing);
            }
        }
        if (!replaced) updated.add(peer);
        savePeers(context, updated);
    }

    static synchronized void removePeer(Context context, String btAddress) {
        List<Peer> peers = loadPeers(context);
        List<Peer> updated = new ArrayList<>();
        for (Peer existing : peers) {
            if (!existing.btAddress.equalsIgnoreCase(btAddress)) {
                updated.add(existing);
            }
        }
        savePeers(context, updated);
    }

    static List<Peer> parseJson(String raw) {
        List<Peer> out = new ArrayList<>();
        if (raw == null || raw.isEmpty()) return out;
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String addr = o.optString("btAddress", "");
                if (addr.isEmpty()) continue;
                out.add(new Peer(
                        o.optString("name", addr),
                        addr,
                        o.optString("ssid", ""),
                        o.optString("password", "")));
            }
        } catch (Throwable ignored) {}
        return out;
    }

    static String toJson(List<Peer> peers) {
        JSONArray arr = new JSONArray();
        for (Peer p : peers) {
            try {
                JSONObject o = new JSONObject();
                o.put("name", p.name);
                o.put("btAddress", p.btAddress);
                o.put("ssid", p.ssid);
                o.put("password", p.password);
                arr.put(o);
            } catch (Throwable ignored) {}
        }
        return arr.toString();
    }

    static void savePeerStatus(Context context, String btAddress, HotspotProtocol.HostStatus status) {
        if (btAddress == null || btAddress.isEmpty() || status == null) return;
        String key = KEY_STATUS_PREFIX + btAddress.trim().toUpperCase(Locale.ROOT);
        try {
            JSONObject o = new JSONObject();
            o.put("line", HotspotProtocol.formatStatusResponse(status));
            o.put("ts", status.updatedAtMs);
            prefs(context).edit().putString(key, o.toString()).apply();
        } catch (Throwable ignored) {}
    }

    static HotspotProtocol.HostStatus loadPeerStatus(Context context, String btAddress) {
        if (btAddress == null || btAddress.isEmpty()) return null;
        String key = KEY_STATUS_PREFIX + btAddress.trim().toUpperCase(Locale.ROOT);
        String raw = prefs(context).getString(key, null);
        if (raw == null || raw.isEmpty()) return null;
        try {
            JSONObject o = new JSONObject(raw);
            String line = o.optString("line", "");
            long ts = o.optLong("ts", 0L);
            return HotspotProtocol.parseStatusResponse(line, ts);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static void clearPeerStatus(Context context, String btAddress) {
        if (btAddress == null || btAddress.isEmpty()) return;
        prefs(context).edit().remove(KEY_STATUS_PREFIX + btAddress.trim().toUpperCase(Locale.ROOT)).apply();
    }

    private static void savePeers(Context context, List<Peer> peers) {
        prefs(context).edit().putString(KEY_PEERS, toJson(peers)).apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
