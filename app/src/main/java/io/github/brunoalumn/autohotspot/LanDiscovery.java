// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import java.net.InetAddress;
import java.util.ArrayDeque;

/**
 * Finds the user's phones again after the router gives them new addresses. Advertises this phone
 * on the Wi-Fi it is on, without naming it, and looks for others for a few seconds after each
 * network change; searching all the time would keep the Wi-Fi radio awake. Main thread only.
 */
final class LanDiscovery {
    private static final String TAG = "AutoHotspotLan";
    private static final String SERVICE_TYPE = "_autohotspot._tcp.";
    private static final long SEARCH_MS = 12_000L;
    private static final long RESOLVE_MS = 5_000L;
    private static volatile LanDiscovery active;

    private final Context app;
    private final NsdManager nsd;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ArrayDeque<NsdServiceInfo> toResolve = new ArrayDeque<>();
    private final Runnable stopSearch = this::stopSearch;
    /** The lookup under way, or null. Android may never report back on one. */
    private NsdManager.ResolveListener resolving;
    private boolean stopped;
    private NsdManager.RegistrationListener advertised;
    private NsdManager.DiscoveryListener searching;

    LanDiscovery(Context context) {
        app = context.getApplicationContext();
        nsd = app.getSystemService(NsdManager.class);
        active = this;
    }

    /** After a sync: there is a new phone to look for, or this one can answer for the first time. */
    static void refreshActive() {
        LanDiscovery d = active;
        if (d != null) d.main.post(d::refresh);
    }

    /** Advertises if needed and searches again. */
    void refresh() {
        // Before the first sync there is nobody to look for and no key to answer with.
        if (stopped || nsd == null || WifiPeerStore.peerKeys(app).isEmpty()) return;
        try {
            advertise();
            search();
        } catch (RuntimeException e) {
            Log.d(TAG, "Local discovery unavailable: " + e.getClass().getSimpleName());
        }
    }

    void stop() {
        stopped = true;
        if (active == this) active = null;
        resolving = null;
        main.removeCallbacksAndMessages(null);
        stopSearch();
        toResolve.clear();
        if (advertised == null) return;
        try {
            nsd.unregisterService(advertised);
        } catch (RuntimeException ignored) {}
        advertised = null;
    }

    private void advertise() {
        if (advertised != null) return;
        NsdServiceInfo info = new NsdServiceInfo();
        info.setServiceName("AutoHotspot");
        info.setServiceType(SERVICE_TYPE);
        info.setPort(WifiPeerTransport.PORT);
        NsdManager.RegistrationListener listener = new NsdManager.RegistrationListener() {
            @Override
            public void onRegistrationFailed(NsdServiceInfo i, int error) {
                main.post(() -> {
                    if (advertised == this) advertised = null;
                });
            }

            @Override public void onUnregistrationFailed(NsdServiceInfo i, int error) {}
            @Override public void onServiceRegistered(NsdServiceInfo i) {}
            @Override public void onServiceUnregistered(NsdServiceInfo i) {}
        };
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener);
        advertised = listener;
    }

    private void search() {
        stopSearch();
        toResolve.clear();
        NsdManager.DiscoveryListener listener = new NsdManager.DiscoveryListener() {
            @Override
            public void onServiceFound(NsdServiceInfo service) {
                main.post(() -> {
                    if (searching != this) return;
                    toResolve.add(service);
                    resolveNext();
                });
            }

            @Override
            public void onStartDiscoveryFailed(String type, int error) {
                main.post(() -> {
                    if (searching == this) searching = null;
                });
            }

            @Override public void onStopDiscoveryFailed(String type, int error) {}
            @Override public void onDiscoveryStarted(String type) {}
            @Override public void onDiscoveryStopped(String type) {}
            @Override public void onServiceLost(NsdServiceInfo service) {}
        };
        nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener);
        searching = listener;
        main.postDelayed(stopSearch, SEARCH_MS);
    }

    private void stopSearch() {
        main.removeCallbacks(stopSearch);
        if (searching == null) return;
        try {
            nsd.stopServiceDiscovery(searching);
        } catch (RuntimeException ignored) {}
        searching = null;
    }

    /** Android resolves one service at a time and fails the rest. */
    @SuppressWarnings("deprecation")
    private void resolveNext() {
        if (resolving != null || toResolve.isEmpty()) return;
        NsdManager.ResolveListener listener = new NsdManager.ResolveListener() {
            @Override
            public void onResolveFailed(NsdServiceInfo service, int error) {
                main.post(() -> onResolved(this, null));
            }

            @Override
            public void onServiceResolved(NsdServiceInfo service) {
                main.post(() -> onResolved(this, service.getHost()));
            }
        };
        resolving = listener;
        try {
            nsd.resolveService(toResolve.poll(), listener);
            main.postDelayed(() -> onResolved(listener, null), RESOLVE_MS);
        } catch (RuntimeException e) {
            resolving = null;
        }
    }

    private void onResolved(NsdManager.ResolveListener listener, InetAddress host) {
        if (resolving != listener) return; // Timed out before.
        resolving = null;
        String ip = host == null ? "" : host.getHostAddress();
        if (WifiPeerStore.isPrivateLanIp(ip)) {
            PeerRelayClient.execute(() -> {
                // This phone finds its own advertisement too.
                if (!ip.equals(WifiPeerStore.localAddresses().lanIp)) PeerRelayClient.identify(app, ip);
            });
        }
        resolveNext();
    }
}
