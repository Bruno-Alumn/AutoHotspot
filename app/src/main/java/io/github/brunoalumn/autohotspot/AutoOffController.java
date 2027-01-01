// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.TransportInfo;
import android.net.wifi.WifiInfo;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Turns the woken phone's hotspot off once this phone settles on a different, working Wi-Fi network.
 * Main-thread-only. Monitoring lives in this process: it ends if Android kills the app.
 */
final class AutoOffController {
    private static final String TAG = "AutoHotspotAutoOff";
    private static final String PREFS = "autohotspot_features";
    private static final String KEY_AUTO_OFF = "auto_off_enabled";
    /** What Android reports instead of the SSID when location access is missing. */
    private static final String UNKNOWN_SSID = "<unknown ssid>";

    static final long DEBOUNCE_MS = 10_000L;
    /** Time the hotspot gets to come up before a different SSID counts without having seen it. */
    static final long HOTSPOT_GRACE_MS = 60_000L;
    static final long MAX_MONITOR_MS = 4L * 60L * 60L * 1000L;
    static final long NO_NETWORK = 0L;

    interface Listener {
        void onAutoOffSent(HotspotPeerStore.Peer peer, boolean ok, String msg);
    }

    /** Holds only the application context; cleared by {@link #stopMonitoring()}. */
    @SuppressLint("StaticFieldLeak")
    private static Session session;

    private AutoOffController() {}

    static boolean isAutoOffEnabled(Context context) {
        return prefs(context).getBoolean(KEY_AUTO_OFF, true);
    }

    static void setAutoOffEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_AUTO_OFF, enabled).apply();
    }

    /** Replaces any earlier monitoring. The listener is held until it ends, so don't pass an Activity. */
    static void startMonitoring(Context context, HotspotPeerStore.Peer wokenPeer, Listener listener) {
        stopMonitoring();
        Context app = context.getApplicationContext();
        if (wokenPeer == null || !isAutoOffEnabled(app)) return;
        ConnectivityManager cm = app.getSystemService(ConnectivityManager.class);
        if (cm == null) return;
        Session s = new Session(app, cm, wokenPeer, listener);
        session = s;
        s.start();
    }

    static void stopMonitoring() {
        Session s = session;
        session = null;
        if (s != null) s.close();
    }

    /** Stops only if this phone is the one being monitored. */
    static void stopMonitoring(String btAddress) {
        Session s = session;
        if (s != null && s.peer.btAddress.equalsIgnoreCase(btAddress)) stopMonitoring();
    }

    // ── Pure decisions ──

    /** Trimmed SSID without surrounding quotes, or "" when Android withheld it. */
    static String normalizeSsid(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            s = s.substring(1, s.length() - 1).trim();
        }
        return UNKNOWN_SSID.equalsIgnoreCase(s) ? "" : s;
    }

    /** SSID-only decision; an unknown SSID on either side never triggers. */
    static boolean shouldTriggerAutoOff(String wokenSsid, String currentSsid,
                                        boolean wifiValidated, boolean sawHotspotOrElapsed) {
        if (!wifiValidated || !sawHotspotOrElapsed) return false;
        String woken = normalizeSsid(wokenSsid);
        String current = normalizeSsid(currentSsid);
        return !woken.isEmpty() && !current.isEmpty() && !woken.equalsIgnoreCase(current);
    }

    /**
     * Same decision, falling back to a network ID change when either SSID is unknown. Every
     * reconnect gets a new ID, so a brief hotspot dropout looks like a change too. Android hotspots
     * announce themselves as metered, so a metered network is never taken for real Wi-Fi here.
     */
    static boolean shouldTriggerAutoOff(String wokenSsid, String currentSsid,
                                        boolean wifiValidated, boolean sawHotspotOrElapsed,
                                        long firstNetworkId, long currentNetworkId, boolean metered) {
        if (!normalizeSsid(wokenSsid).isEmpty() && !normalizeSsid(currentSsid).isEmpty()) {
            return shouldTriggerAutoOff(wokenSsid, currentSsid, wifiValidated, sawHotspotOrElapsed);
        }
        return wifiValidated && sawHotspotOrElapsed && !metered
                && firstNetworkId != NO_NETWORK && currentNetworkId != NO_NETWORK
                && firstNetworkId != currentNetworkId;
    }

    /** Remembers which Wi-Fi networks were seen since the wake. No Android calls. */
    static final class NetworkTracker {
        private final String wokenSsid;
        private final Set<Long> preWakeIds;
        private long firstNetworkId = NO_NETWORK;
        private boolean sawHotspot;

        NetworkTracker(String wokenSsid, Set<Long> preWakeIds) {
            this.wokenSsid = normalizeSsid(wokenSsid);
            this.preWakeIds = new HashSet<>(preWakeIds);
        }

        /** True when this network means the hotspot is no longer needed. */
        boolean evaluate(long networkId, String ssid, boolean validated, boolean metered,
                         boolean graceElapsed) {
            if (!validated) return false;
            String current = normalizeSsid(ssid);
            boolean ssidsKnown = !wokenSsid.isEmpty() && !current.isEmpty();
            if (ssidsKnown && wokenSsid.equalsIgnoreCase(current)) {
                sawHotspot = true;
                firstNetworkId = networkId;
                return false;
            }
            if (preWakeIds.contains(networkId)) {
                // Waking from home Wi-Fi is deliberate; that connection isn't a reason to turn off.
                // An unnamed metered one is probably the hotspot itself, woken a second time.
                if (ssidsKnown || !metered || firstNetworkId != NO_NETWORK) return false;
            }
            if (!ssidsKnown && firstNetworkId == NO_NETWORK) {
                firstNetworkId = networkId;
                sawHotspot = true;
                return false;
            }
            return shouldTriggerAutoOff(wokenSsid, current, true, sawHotspot || graceElapsed,
                    firstNetworkId, networkId, metered);
        }
    }

    // ── Monitoring ──

    private static final class Session extends ConnectivityManager.NetworkCallback {
        private final Handler main = new Handler(Looper.getMainLooper());
        private final Context app;
        private final ConnectivityManager cm;
        private final HotspotPeerStore.Peer peer;
        private final Listener listener;
        private final long startedAtMs = SystemClock.elapsedRealtime();
        private final Map<Network, NetworkCapabilities> live = new HashMap<>();
        private NetworkTracker tracker;
        private Network pending;
        private boolean registered;

        Session(Context app, ConnectivityManager cm, HotspotPeerStore.Peer peer, Listener listener) {
            // The SSID is still redacted unless the app also holds location permission.
            super(FLAG_INCLUDE_LOCATION_INFO);
            this.app = app;
            this.cm = cm;
            this.peer = peer;
            this.listener = listener;
        }

        void start() {
            try {
                tracker = new NetworkTracker(peer.ssid, connectedWifiIds());
                NetworkRequest request = new NetworkRequest.Builder()
                        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                        .build();
                cm.registerNetworkCallback(request, this, main);
                registered = true;
            } catch (RuntimeException e) {
                // SecurityException without ACCESS_NETWORK_STATE, or too many callbacks.
                Log.w(TAG, "Auto-off monitoring unavailable", e);
                stopMonitoring();
                return;
            }
            main.postDelayed(this::evaluateAll, HOTSPOT_GRACE_MS);
            main.postDelayed(this::stopIfCurrent, MAX_MONITOR_MS);
        }

        void close() {
            main.removeCallbacksAndMessages(null);
            pending = null;
            live.clear();
            if (!registered) return;
            registered = false;
            try {
                cm.unregisterNetworkCallback(this);
            } catch (RuntimeException e) {
                Log.w(TAG, "Network callback was already gone", e);
            }
        }

        @Override
        public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
            if (session != this) return;
            live.put(network, caps);
            evaluate(network, caps);
        }

        @Override
        public void onLost(Network network) {
            if (session != this) return;
            live.remove(network);
            if (network.equals(pending)) {
                cancelPending();
                // Another real network may still be connected.
                evaluateAll();
            }
        }

        private void evaluateAll() {
            if (session != this) return;
            for (Map.Entry<Network, NetworkCapabilities> e : new ArrayList<>(live.entrySet())) {
                evaluate(e.getKey(), e.getValue());
                if (session != this) return;
            }
        }

        private void evaluate(Network network, NetworkCapabilities caps) {
            long age = SystemClock.elapsedRealtime() - startedAtMs;
            // Handler delays pause while the phone sleeps, so check the real age as well.
            if (age >= MAX_MONITOR_MS) {
                stopMonitoring();
                return;
            }
            boolean trigger = tracker.evaluate(network.getNetworkHandle(), ssidOf(caps),
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                    !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                    age >= HOTSPOT_GRACE_MS);
            if (trigger) {
                if (pending != null) return;
                pending = network;
                main.postDelayed(fire, DEBOUNCE_MS);
            } else if (network.equals(pending)) {
                cancelPending();
            }
        }

        private void cancelPending() {
            pending = null;
            main.removeCallbacks(fire);
        }

        private final Runnable fire = this::sendOff;

        private void sendOff() {
            if (session != this || pending == null) return;
            boolean expired = SystemClock.elapsedRealtime() - startedAtMs >= MAX_MONITOR_MS;
            stopMonitoring();
            if (expired || !isAutoOffEnabled(app)) return;
            HotspotClient.sendCommand(app, peer, HotspotProtocol.CMD_OFF, (ok, msg) -> {
                if (ok) UiPrefs.clearWake(app, peer.btAddress);
                if (listener != null) listener.onAutoOffSent(peer, ok, msg);
            });
        }

        private void stopIfCurrent() {
            if (session == this) stopMonitoring();
        }

        @SuppressWarnings("deprecation")
        private Set<Long> connectedWifiIds() {
            Set<Long> ids = new HashSet<>();
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(n);
                if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    ids.add(n.getNetworkHandle());
                }
            }
            return ids;
        }

        private static String ssidOf(NetworkCapabilities caps) {
            TransportInfo info = caps.getTransportInfo();
            return info instanceof WifiInfo ? ((WifiInfo) info).getSSID() : null;
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
