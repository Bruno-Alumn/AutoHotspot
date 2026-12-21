// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

final class HotspotPeerStore {
    private static final String PREFS = "autohotspot_prefs";
    private static final String KEY_PEERS = "peers_json";
    private static final String KEY_HOST_ENABLED = "host_enabled";

    static final class Peer {
        final String name;
        final String btAddress;
        final String ssid;
        final String password;

        Peer(String name, String btAddress, String ssid, String password) {
            this.name = name == null ? "" : name.trim();
            this.btAddress = btAddress == null ? "" : btAddress.trim().toUpperCase();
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

    static List<Peer> loadPeers(Context context) {
        String raw = prefs(context).getString(KEY_PEERS, "[]");
        return parseJson(raw);
    }

    static void savePeer(Context context, Peer peer) {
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

    static void removePeer(Context context, String btAddress) {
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

    private static void savePeers(Context context, List<Peer> peers) {
        prefs(context).edit().putString(KEY_PEERS, toJson(peers)).apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
