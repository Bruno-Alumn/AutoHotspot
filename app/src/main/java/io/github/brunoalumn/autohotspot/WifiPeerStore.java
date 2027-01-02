// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.content.Context;
import android.content.SharedPreferences;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * How to reach each phone without Bluetooth: the shared key, its Tailscale and home Wi-Fi
 * addresses, and an address typed in by hand. Phones swap all of it over their Bluetooth bond with
 * {@code WIFI_SYNC:{json}}, sent by one and answered in the same format by the other.
 */
final class WifiPeerStore {
    static final String CMD_WIFI_SYNC_PREFIX = "WIFI_SYNC:";

    private static final String PREFS = "autohotspot_wifi";
    private static final String KEY_LINKS = "links_json";
    /** Saved-peer explicit relay denials that must survive Bluetooth unpair/link removal. */
    private static final String KEY_PAUSED_MACS = "relay_paused_macs";
    private static final Pattern IPV4 = Pattern.compile("[0-9]{1,3}(?:\\.[0-9]{1,3}){3}");
    private static final Pattern HOST_NAME = Pattern.compile(
            "[A-Za-z0-9](?:[A-Za-z0-9_-]{0,62})(?:\\.[A-Za-z0-9_-]{1,63})*\\.?");
    private static final Pattern HEX_GROUP = Pattern.compile("[0-9A-Fa-f]{1,4}");

    static final class Link {
        final String mac;
        String name = "";
        /** Base64, or empty. */
        String key = "";
        /** This phone's Bluetooth address as the other phone sees it; Android hides it from apps. */
        String selfMac = "";
        String tailscaleIp = "";
        String lanIp = "";
        String customHost = "";
        int port = WifiPeerTransport.PORT;
        /** When both phones last confirmed the key, or 0 if they never did. */
        long syncedAtMs;
        /** The addresses the other phone was given then, to notice when they change. */
        String sentAddresses = "";
        /** The user stopped calls, texts and codes from going to or coming from this phone. */
        boolean relayPaused;
        /** The user agreed to share with this phone. One they added here needs no second yes. */
        boolean relayApproved;
        /** True for client-only companions (e.g. macOS menu bar) that accept no call/SMS/OTP push. */
        boolean clientOnly;

        Link(String mac) {
            this.mac = normalizeMac(mac);
        }

        boolean isSynced() {
            return syncedAtMs > 0L && WifiCrypto.decodeKey(key) != null;
        }

        /** Every address worth dialling, the one the user typed first. */
        List<String> hosts() {
            Set<String> hosts = new LinkedHashSet<>();
            for (String h : new String[] {customHost, lanIp, tailscaleIp}) {
                if (!h.isEmpty()) hosts.add(h);
            }
            return new ArrayList<>(hosts);
        }

        /** Null without a usable key. */
        WifiPeerTransport.PeerKey peerKey() {
            byte[] raw = WifiCrypto.decodeKey(key);
            return raw == null ? null : new WifiPeerTransport.PeerKey(mac, name, selfMac, raw);
        }
    }

    static final class Addresses {
        final String tailscaleIp;
        final String lanIp;

        Addresses(String tailscaleIp, String lanIp) {
            this.tailscaleIp = tailscaleIp;
            this.lanIp = lanIp;
        }

        String signature() {
            return tailscaleIp + "|" + lanIp;
        }
    }

    /** One side's half of the exchange. */
    static final class SyncMessage {
        final String key;
        /** The writer's own address, or empty if it hasn't learned it yet. */
        final String mac;
        /** The address the writer reaches the reader at, which is how the reader learns its own. */
        final String peerMac;
        final String name;
        final String tailscaleIp;
        final String lanIp;
        final int port;
        final boolean clientOnly;

        SyncMessage(String key, String mac, String peerMac, String name, String tailscaleIp,
                    String lanIp, int port) {
            this(key, mac, peerMac, name, tailscaleIp, lanIp, port, false);
        }

        SyncMessage(String key, String mac, String peerMac, String name, String tailscaleIp,
                    String lanIp, int port, boolean clientOnly) {
            this.key = key;
            this.mac = normalizeMac(mac);
            this.peerMac = normalizeMac(peerMac);
            this.name = RelayWire.clean(name, RelayWire.MAX_NAME);
            this.tailscaleIp = isTailscaleIp(tailscaleIp) ? tailscaleIp : "";
            this.lanIp = isPrivateLanIp(lanIp) ? lanIp : "";
            this.port = port > 0 && port <= 65535 ? port : WifiPeerTransport.PORT;
            this.clientOnly = clientOnly;
        }
    }

    private WifiPeerStore() {}

    static String normalizeMac(String mac) {
        return mac == null ? "" : mac.trim().toUpperCase(Locale.ROOT);
    }

    // ── Storage ──

    static synchronized List<Link> loadLinks(Context context) {
        return parseLinks(prefs(context).getString(KEY_LINKS, "[]"));
    }

    static Link find(Context context, String mac) {
        String wanted = normalizeMac(mac);
        for (Link link : loadLinks(context)) {
            if (link.mac.equals(wanted)) return link;
        }
        return null;
    }

    /** Changes one phone's link, creating it if needed, and returns the saved result. */
    static synchronized Link update(Context context, String mac, Consumer<Link> change) {
        List<Link> links = loadLinks(context);
        String wanted = normalizeMac(mac);
        Link link = null;
        for (Link l : links) {
            if (l.mac.equals(wanted)) link = l;
        }
        if (link == null) {
            link = new Link(wanted);
            links.add(link);
        }
        change.accept(link);
        save(context, links);
        return link;
    }

    /** Changes one phone's link only if it already exists; atomic under the class lock. */
    static synchronized boolean updateIfPresent(Context context, String mac, Consumer<Link> change) {
        List<Link> links = loadLinks(context);
        String wanted = normalizeMac(mac);
        for (Link l : links) {
            if (l.mac.equals(wanted)) {
                change.accept(l);
                save(context, links);
                return true;
            }
        }
        return false;
    }

    static synchronized void remove(Context context, String mac) {
        List<Link> links = loadLinks(context);
        String wanted = normalizeMac(mac);
        if (links.removeIf(l -> l.mac.equals(wanted))) save(context, links);
    }

    private static void save(Context context, List<Link> links) {
        prefs(context).edit().putString(KEY_LINKS, toJson(links)).apply();
    }

    static List<Link> parseLinks(String raw) {
        List<Link> out = new ArrayList<>();
        if (raw == null || raw.isEmpty()) return out;
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                String mac = RelayWire.optString(o, "mac");
                if (o == null || mac.isEmpty()) continue;
                Link link = new Link(mac);
                link.name = RelayWire.optString(o, "name");
                link.key = RelayWire.optString(o, "key");
                link.selfMac = RelayWire.optString(o, "selfMac");
                link.tailscaleIp = RelayWire.optString(o, "tailscaleIp");
                link.lanIp = RelayWire.optString(o, "lanIp");
                link.customHost = RelayWire.optString(o, "customHost");
                int port = o.optInt("port", WifiPeerTransport.PORT);
                link.port = port > 0 && port <= 65535 ? port : WifiPeerTransport.PORT;
                link.syncedAtMs = o.optLong("syncedAt", 0L);
                link.sentAddresses = RelayWire.optString(o, "sent");
                link.relayPaused = o.optBoolean("paused", false);
                link.relayApproved = o.optBoolean("approved", false);
                link.clientOnly = o.optBoolean("clientOnly", false);
                out.add(link);
            }
        } catch (JSONException ignored) {
            // Unreadable; the next sync writes it again.
        }
        return out;
    }

    static String toJson(List<Link> links) {
        JSONArray arr = new JSONArray();
        for (Link l : links) {
            try {
                arr.put(new JSONObject()
                        .put("mac", l.mac)
                        .put("name", l.name)
                        .put("key", l.key)
                        .put("selfMac", l.selfMac)
                        .put("tailscaleIp", l.tailscaleIp)
                        .put("lanIp", l.lanIp)
                        .put("customHost", l.customHost)
                        .put("port", l.port)
                        .put("syncedAt", l.syncedAtMs)
                        .put("sent", l.sentAddresses)
                        .put("paused", l.relayPaused)
                        .put("approved", l.relayApproved)
                        .put("clientOnly", l.clientOnly));
            } catch (JSONException ignored) {}
        }
        return arr.toString();
    }

    /** Every key this phone can be addressed with. */
    static List<WifiPeerTransport.PeerKey> peerKeys(Context context) {
        List<WifiPeerTransport.PeerKey> out = new ArrayList<>();
        for (Link link : loadLinks(context)) {
            WifiPeerTransport.PeerKey key = link.peerKey();
            if (key != null) out.add(key);
        }
        return out;
    }

    // ── Who calls, texts and codes are shared with ──

    /**
     * Phones added here plus synced ones the user agreed to. Syncing alone isn't enough: any
     * paired device can do it, and a friend may be paired only to use the hotspot.
     */
    static List<String> relayTargets(Context context) {
        Set<String> macs = new LinkedHashSet<>();
        for (HotspotPeerStore.Peer peer : HotspotPeerStore.loadPeers(context)) {
            macs.add(normalizeMac(peer.btAddress));
        }
        Set<String> paused = pausedMacs(context);
        macs.removeAll(paused);
        for (Link link : loadLinks(context)) {
            if (link.relayPaused || link.clientOnly || paused.contains(link.mac)) {
                macs.remove(link.mac);
            } else if (link.relayApproved) {
                macs.add(link.mac);
            }
        }
        return new ArrayList<>(macs);
    }

    static boolean mayRelay(Context context, String mac) {
        return relayTargets(context).contains(normalizeMac(mac));
    }

    /** Synced phones the user hasn't said yes or no to. */
    static List<Link> awaitingApproval(Context context) {
        List<String> allowed = relayTargets(context);
        Set<String> paused = pausedMacs(context);
        List<Link> out = new ArrayList<>();
        for (Link link : loadLinks(context)) {
            if (link.isSynced() && !link.clientOnly && !link.relayPaused
                    && !paused.contains(link.mac) && !allowed.contains(link.mac)) {
                out.add(link);
            }
        }
        return out;
    }

    static synchronized void setRelayAllowed(Context context, String mac, boolean allowed) {
        String wanted = normalizeMac(mac);
        Set<String> paused = pausedMacs(context);
        if (allowed) paused.remove(wanted);
        else if (!wanted.isEmpty()) paused.add(wanted);
        prefs(context).edit().putStringSet(KEY_PAUSED_MACS, paused).apply();
        update(context, wanted, l -> {
            l.relayApproved = allowed;
            l.relayPaused = !allowed;
        });
    }

    /** Unpairing a phone, say a lost one, also ends its access over Wi-Fi. */
    static synchronized void keepOnly(Context context, Set<String> pairedMacs) {
        List<Link> links = loadLinks(context);
        if (links.removeIf(l -> !pairedMacs.contains(l.mac))) save(context, links);
    }

    static boolean isRelayPaused(Context context, String mac) {
        String wanted = normalizeMac(mac);
        if (pausedMacs(context).contains(wanted)) return true;
        Link link = find(context, wanted);
        return link != null && link.relayPaused;
    }

    private static synchronized Set<String> pausedMacs(Context context) {
        Set<String> saved = prefs(context).getStringSet(KEY_PAUSED_MACS, null);
        Set<String> out = new LinkedHashSet<>();
        if (saved != null) {
            for (String m : saved) {
                String n = normalizeMac(m);
                if (!n.isEmpty()) out.add(n);
            }
        }
        return out;
    }

    /** The name the user gave the phone, else its own. */
    static String displayName(Context context, String mac, String fallback) {
        String wanted = normalizeMac(mac);
        for (HotspotPeerStore.Peer peer : HotspotPeerStore.loadPeers(context)) {
            if (normalizeMac(peer.btAddress).equals(wanted) && !peer.name.isEmpty()) return peer.name;
        }
        Link link = find(context, wanted);
        if (link != null && !link.name.isEmpty()) return link.name;
        String clean = RelayWire.clean(fallback, RelayWire.MAX_NAME);
        return clean.isEmpty() ? "your other phone" : clean;
    }

    // ── Addresses ──

    /** 100.64.0.0/10, the range Tailscale hands out. */
    static boolean isTailscaleIp(String ip) {
        int[] b = ipv4(ip);
        return b != null && b[0] == 100 && b[1] >= 64 && b[1] <= 127;
    }

    static boolean isPrivateLanIp(String ip) {
        int[] b = ipv4(ip);
        return b != null && (b[0] == 10 || (b[0] == 172 && b[1] >= 16 && b[1] <= 31)
                || (b[0] == 192 && b[1] == 168));
    }

    private static int[] ipv4(String ip) {
        if (ip == null || !IPV4.matcher(ip).matches()) return null;
        String[] parts = ip.split("\\.");
        int[] out = new int[4];
        for (int i = 0; i < 4; i++) {
            out[i] = Integer.parseInt(parts[i]);
            if (out[i] > 255) return null;
        }
        return out;
    }

    /** An error to show under the field, or null. Empty is fine: it means automatic. */
    static String hostError(String host) {
        if (host == null || host.isEmpty()) return null;
        boolean ok = host.length() <= 253 && (host.matches("[0-9.]+") ? ipv4(host) != null
                : HOST_NAME.matcher(host).matches() || isIpv6(host));
        return ok ? null : "Enter a name like phone.tailnet.ts.net or an IP address";
    }

    /** Strict RFC 4291 IPv6 literal check (no DNS lookup). */
    static boolean isIpv6(String host) {
        if (host == null || host.isEmpty() || host.indexOf(':') < 0) return false;
        int doubleColon = host.indexOf("::");
        if (doubleColon >= 0 && host.indexOf("::", doubleColon + 2) >= 0) return false;
        boolean compressed = doubleColon >= 0;
        String[] halves = compressed ? new String[] {
                host.substring(0, doubleColon), host.substring(doubleColon + 2)
        } : new String[] {host};
        int groups = 0;
        for (int h = 0; h < halves.length; h++) {
            String part = halves[h];
            if (part.isEmpty()) continue;
            if (part.startsWith(":") || part.endsWith(":")) return false;
            String[] fields = part.split(":", -1);
            for (int i = 0; i < fields.length; i++) {
                String f = fields[i];
                if (f.indexOf('.') >= 0) {
                    // Embedded IPv4 is only valid as the final 32 bits.
                    if (h != halves.length - 1 || i != fields.length - 1 || ipv4(f) == null) {
                        return false;
                    }
                    groups += 2;
                } else if (HEX_GROUP.matcher(f).matches()) {
                    groups++;
                } else {
                    return false;
                }
            }
        }
        return compressed ? groups < 8 : groups == 8;
    }

    /** This phone's own addresses. Reads interfaces only, so it never touches the network. */
    static Addresses localAddresses() {
        List<String[]> found = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> nics = NetworkInterface.getNetworkInterfaces();
            if (nics != null) {
                for (NetworkInterface nic : Collections.list(nics)) {
                    try {
                        if (!nic.isUp()) continue;
                        for (InetAddress a : Collections.list(nic.getInetAddresses())) {
                            if (a instanceof Inet4Address) {
                                found.add(new String[] {nic.getName(), a.getHostAddress()});
                            }
                        }
                    } catch (Exception ignored) {
                        // One transient/tearing-down interface must not abort scanning wlan0/tun0.
                    }
                }
            }
        } catch (Exception ignored) {
            // No interfaces to read; Bluetooth still works.
        }
        return pickAddresses(found);
    }

    /**
     * From {interface, IPv4} pairs. Mobile carriers use Tailscale's range too, so it only counts
     * on a VPN interface.
     */
    static Addresses pickAddresses(List<String[]> interfaces) {
        String tailscale = "";
        String lan = "";
        for (String[] nic : interfaces) {
            if (tailscale.isEmpty() && nic[0].startsWith("tun") && isTailscaleIp(nic[1])) {
                tailscale = nic[1];
            } else if (nic[0].equals("wlan0") && isPrivateLanIp(nic[1])) {
                lan = nic[1];
            } else if (lan.isEmpty() && nic[0].matches("(?:wlan|swlan|softap|ap)[0-9_a-z]*")
                    && isPrivateLanIp(nic[1])) {
                lan = nic[1]; // This phone's own hotspot.
            }
        }
        return new Addresses(tailscale, lan);
    }

    /** Remembers where an authenticated frame really came from; addresses change all the time. */
    static synchronized void noteAddress(Context context, String mac, String remoteIp) {
        boolean tailscale = isTailscaleIp(remoteIp);
        if (!tailscale && !isPrivateLanIp(remoteIp)) return;
        List<Link> links = loadLinks(context);
        String wanted = normalizeMac(mac);
        for (Link l : links) {
            if (!l.mac.equals(wanted)) continue;
            if (remoteIp.equals(tailscale ? l.tailscaleIp : l.lanIp)) return;
            if (tailscale) l.tailscaleIp = remoteIp;
            else l.lanIp = remoteIp;
            save(context, links);
            return;
        }
    }

    // ── Exchange over Bluetooth ──

    static String formatSync(SyncMessage m) {
        try {
            JSONObject obj = new JSONObject()
                    .put("key", m.key)
                    .put("mac", m.mac)
                    .put("peerMac", m.peerMac)
                    .put("name", m.name)
                    .put("tailscaleIp", m.tailscaleIp)
                    .put("lanIp", m.lanIp)
                    .put("port", m.port);
            if (m.clientOnly) obj.put("clientOnly", true);
            return CMD_WIFI_SYNC_PREFIX + obj;
        } catch (JSONException e) {
            return "";
        }
    }

    /** Null unless it is a sync message with a valid key. Odd addresses are dropped, not fatal. */
    static SyncMessage parseSync(String line) {
        JSONObject o = RelayWire.body(CMD_WIFI_SYNC_PREFIX, line);
        String key = RelayWire.optString(o, "key");
        if (o == null || WifiCrypto.decodeKey(key) == null) return null;
        return new SyncMessage(key.trim(), RelayWire.optString(o, "mac"),
                RelayWire.optString(o, "peerMac"), RelayWire.optString(o, "name"),
                RelayWire.optString(o, "tailscaleIp"), RelayWire.optString(o, "lanIp"),
                o.optInt("port", WifiPeerTransport.PORT), o.optBoolean("clientOnly", false));
    }

    /**
     * Both phones may start at the same moment, each with a key of its own. Picking the smaller
     * one makes them agree whichever message lands first.
     */
    static String agreeOnKey(String mine, String theirs) {
        if (WifiCrypto.decodeKey(mine) == null) return theirs;
        return mine.compareTo(theirs) <= 0 ? mine : theirs;
    }

    /** What this phone sends, making a key first if the two never shared one. */
    static String beginSync(Context context, String peerMac, String localName, Addresses local) {
        Link link = update(context, peerMac, l -> {
            if (WifiCrypto.decodeKey(l.key) == null) l.key = WifiCrypto.encodeKey(WifiCrypto.newKey());
        });
        return formatSync(message(link, localName, local));
    }

    /** The answer to a request from a bonded phone, or null when it isn't valid. */
    static String answerSync(Context context, String peerMac, String line, String localName,
                             Addresses local, long nowMs) {
        SyncMessage m = parseSync(line);
        if (m == null) return null;
        return formatSync(message(apply(context, peerMac, m, local, nowMs), localName, local));
    }

    /** False when the answer isn't valid, such as from a version that can't sync. */
    static boolean finishSync(Context context, String peerMac, String reply, Addresses local,
                              long nowMs) {
        SyncMessage m = parseSync(reply);
        if (m == null) return false;
        // Atomic check-and-update: if removed while the answer was on its way, don't resurrect it.
        return updateIfPresent(context, peerMac, l -> applyFields(l, m, local, nowMs));
    }

    private static SyncMessage message(Link link, String localName, Addresses local) {
        return new SyncMessage(link.key, link.selfMac, link.mac, localName, local.tailscaleIp,
                local.lanIp, WifiPeerTransport.PORT);
    }

    /** The bonded address is the identity; what the message says about itself is only a hint. */
    private static Link apply(Context context, String peerMac, SyncMessage m, Addresses local,
                              long nowMs) {
        return update(context, peerMac, l -> applyFields(l, m, local, nowMs));
    }

    private static void applyFields(Link l, SyncMessage m, Addresses local, long nowMs) {
        l.key = agreeOnKey(l.key, m.key);
        if (!m.peerMac.isEmpty()) l.selfMac = m.peerMac;
        if (!m.name.isEmpty()) l.name = m.name;
        // An empty address means "not connected right now", so the last one is still the best.
        if (!m.tailscaleIp.isEmpty()) l.tailscaleIp = m.tailscaleIp;
        if (!m.lanIp.isEmpty()) l.lanIp = m.lanIp;
        l.port = m.port;
        l.clientOnly = m.clientOnly;
        l.syncedAtMs = nowMs;
        l.sentAddresses = local.signature();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
