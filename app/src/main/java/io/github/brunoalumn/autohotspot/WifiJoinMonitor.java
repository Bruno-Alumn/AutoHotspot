// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

/**
 * Watches for this phone really joining Wi-Fi after a wake was accepted. Main thread only, one
 * watch at a time. Android hides the SSID without location access, so this confirms that a new,
 * working Wi-Fi network appeared, not that it belongs to the woken phone.
 * Requires ACCESS_NETWORK_STATE; without it a watch simply times out.
 */
final class WifiJoinMonitor {
    private static final String TAG = "AutoHotspotWifiJoin";
    static final long STILL_TRYING_MS = 5_000L;
    static final long TIMEOUT_MS = 20_000L;

    enum State {
        IDLE(""),
        WAITING_FOR_WIFI("Hotspot starting…"),
        STILL_TRYING("Still connecting to Wi-Fi…"),
        JOINED_WIFI("Connected on Wi-Fi"),
        TIMED_OUT("Wake sent · Wi-Fi hasn't joined yet");

        final String label;

        State(String label) {
            this.label = label;
        }

        boolean isFinal() {
            return this == JOINED_WIFI || this == TIMED_OUT;
        }
    }

    interface Listener {
        void onStateChanged(String peerAddress, State state, String label);
    }

    private static Watch current;

    private WifiJoinMonitor() {}

    /**
     * Starts watching, replacing any earlier watch. The listener hears WAITING_FOR_WIFI before
     * this returns and everything after that on the main thread.
     */
    static void startWatching(Context context, String peerAddress, Listener listener) {
        cancel();
        ConnectivityManager cm = context.getApplicationContext()
                .getSystemService(ConnectivityManager.class);
        AndroidLink link = new AndroidLink(cm);
        Watch watch = new Watch(peerAddress, currentWifi(cm), listener, link::close);
        current = watch;
        watch.begin();
        // The listener may already have cancelled or replaced this watch.
        if (current == watch) link.open(watch);
    }

    /** Stops without telling the listener. Safe to call at any time, including when idle. */
    static void cancel() {
        Watch watch = current;
        current = null;
        if (watch != null) watch.cancel();
    }

    /**
     * The whole decision, free of Android. A validated network counts unless it is the Wi-Fi that
     * was already connected when the wake began; a real join wins over the timeout.
     */
    static State evaluateTransition(boolean hadPriorWifi, boolean isSameNetwork,
            boolean isValidated, long elapsedMs) {
        if (isValidated && !(hadPriorWifi && isSameNetwork)) return State.JOINED_WIFI;
        if (elapsedMs >= TIMEOUT_MS) return State.TIMED_OUT;
        if (elapsedMs >= STILL_TRYING_MS) return State.STILL_TRYING;
        return State.WAITING_FOR_WIFI;
    }

    /**
     * Every connected Wi-Fi, not only the active network: a café Wi-Fi still waiting for sign-in,
     * or one behind a VPN, isn't the active network but must not count as a new join either.
     */
    @SuppressWarnings("deprecation")
    private static Set<Network> currentWifi(ConnectivityManager cm) {
        Set<Network> out = new HashSet<>();
        if (cm == null) return out;
        try {
            for (Network network : cm.getAllNetworks()) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(network);
                if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    out.add(network);
                }
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Couldn't read current Wi-Fi", e);
        }
        return out;
    }

    /** One watch's state, free of Android so it can be unit-tested. Networks are opaque keys. */
    static final class Watch {
        private final String peerAddress;
        private final Set<Object> priorWifi;
        private final Listener listener;
        private final Runnable release;
        private State state = State.IDLE;
        private long latestMs;
        private boolean ended;

        Watch(String peerAddress, Collection<?> priorWifi, Listener listener, Runnable release) {
            this.peerAddress = peerAddress;
            this.priorWifi = new HashSet<>(priorWifi);
            this.listener = listener;
            this.release = release;
        }

        State state() {
            return state;
        }

        void begin() {
            advance(false, false, 0L);
        }

        void onElapsed(long elapsedMs) {
            advance(false, false, elapsedMs);
        }

        void onWifi(Object network, boolean validated, long elapsedMs) {
            advance(priorWifi.contains(network), validated, elapsedMs);
        }

        /** Once the earlier Wi-Fi is gone, any Wi-Fi that validates afterwards is a new join. */
        void onLost(Object network) {
            priorWifi.remove(network);
        }

        void cancel() {
            if (ended) return;
            ended = true;
            state = State.IDLE;
            release.run();
        }

        private void advance(boolean sameNetwork, boolean validated, long elapsedMs) {
            if (ended) return;
            // Timers and network events read the clock separately; never step backwards.
            latestMs = Math.max(latestMs, elapsedMs);
            State next = evaluateTransition(!priorWifi.isEmpty(), sameNetwork, validated, latestMs);
            if (next == state) return;
            state = next;
            if (next.isFinal()) {
                // Release first, so the listener may start another watch right away.
                ended = true;
                release.run();
            }
            if (listener != null) listener.onStateChanged(peerAddress, next, next.label);
        }
    }

    /** Feeds a Watch from ConnectivityManager and the main-thread timers. */
    private static final class AndroidLink {
        private final ConnectivityManager cm;
        private final Handler main = new Handler(Looper.getMainLooper());
        private ConnectivityManager.NetworkCallback callback;

        AndroidLink(ConnectivityManager cm) {
            this.cm = cm;
        }

        void open(Watch watch) {
            long startedAt = SystemClock.elapsedRealtime();
            main.postDelayed(() -> watch.onElapsed(STILL_TRYING_MS), STILL_TRYING_MS);
            main.postDelayed(() -> watch.onElapsed(TIMEOUT_MS), TIMEOUT_MS);
            if (cm == null) return;
            ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                    watch.onWifi(network,
                            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                            SystemClock.elapsedRealtime() - startedAt);
                }

                @Override
                public void onLost(Network network) {
                    watch.onLost(network);
                }
            };
            try {
                // The builder excludes VPNs by default, which also report the Wi-Fi transport.
                cm.registerNetworkCallback(new NetworkRequest.Builder()
                        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build(), cb, main);
                callback = cb;
            } catch (RuntimeException e) {
                Log.w(TAG, "Couldn't watch Wi-Fi", e);
            }
        }

        void close() {
            main.removeCallbacksAndMessages(null);
            ConnectivityManager.NetworkCallback cb = callback;
            callback = null;
            if (cb == null) return;
            try {
                cm.unregisterNetworkCallback(cb);
            } catch (RuntimeException e) {
                Log.w(TAG, "Couldn't stop watching Wi-Fi", e);
            }
        }
    }
}
