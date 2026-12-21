// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSuggestion;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Sends a targeted unicast Bluetooth RFCOMM command to a single paired host phone
 * and nudges Wi-Fi to join its hotspot automatically.
 */
final class HotspotClient {
    private static final String TAG = "AutoHotspotClient";
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private static final ExecutorService STATUS_POOL = Executors.newFixedThreadPool(3);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    /** RFCOMM reads never time out by themselves; closing the socket unblocks a silent host. */
    private static final long SOCKET_TIMEOUT_MS = 20_000L;
    private static final Map<String, ReentrantLock> LINKS = new ConcurrentHashMap<>();

    interface Callback {
        void onComplete(boolean ok, String message);
    }

    interface StatusCallback {
        void onStatus(HotspotProtocol.HostStatus status, boolean live);
    }

    private HotspotClient() {}

    static void queryStatus(Context context, HotspotPeerStore.Peer peer, StatusCallback callback) {
        Context app = context.getApplicationContext();
        STATUS_POOL.execute(() -> {
            if (app.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    != PackageManager.PERMISSION_GRANTED) {
                deliverStatus(callback, HotspotPeerStore.loadPeerStatus(app, peer.btAddress), false);
                return;
            }
            BluetoothManager bm = app.getSystemService(BluetoothManager.class);
            BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
            if (adapter == null || !adapter.isEnabled()) {
                deliverStatus(callback, HotspotPeerStore.loadPeerStatus(app, peer.btAddress), false);
                return;
            }
            BluetoothDevice target;
            try {
                target = adapter.getRemoteDevice(peer.btAddress);
            } catch (IllegalArgumentException e) {
                deliverStatus(callback, HotspotPeerStore.loadPeerStatus(app, peer.btAddress), false);
                return;
            }
            if (target.getBondState() != BluetoothDevice.BOND_BONDED) {
                deliverStatus(callback, HotspotPeerStore.loadPeerStatus(app, peer.btAddress), false);
                return;
            }

            // One RFCOMM link per phone: a tap on Connect waits for a status check already under
            // way instead of colliding with it.
            ReentrantLock link = linkLock(peer.btAddress);
            link.lock();
            BluetoothSocket socket = null;
            Runnable watchdog = null;
            try {
                socket = target.createRfcommSocketToServiceRecord(HotspotProtocol.SERVICE_UUID);
                watchdog = closeAfterTimeout(socket);
                socket.connect();

                OutputStream out = socket.getOutputStream();
                out.write((HotspotProtocol.CMD_STATUS + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();

                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                String reply = reader.readLine();
                HotspotProtocol.HostStatus parsed =
                        HotspotProtocol.parseStatusResponse(reply, System.currentTimeMillis());
                if (parsed != null) {
                    HotspotPeerStore.savePeerStatus(app, peer.btAddress, parsed);
                    deliverStatus(callback, parsed, true);
                } else {
                    deliverStatus(callback, HotspotPeerStore.loadPeerStatus(app, peer.btAddress), false);
                }
            } catch (Exception e) {
                Log.d(TAG, "STATUS poll skipped for " + peer.btAddress + ": " + e.getMessage());
                deliverStatus(callback, HotspotPeerStore.loadPeerStatus(app, peer.btAddress), false);
            } finally {
                if (watchdog != null) MAIN.removeCallbacks(watchdog);
                if (socket != null) {
                    try { socket.close(); } catch (Throwable ignored) {}
                }
                link.unlock();
            }
        });
    }

    private static ReentrantLock linkLock(String btAddress) {
        return LINKS.computeIfAbsent(btAddress, a -> new ReentrantLock());
    }

    private static Runnable closeAfterTimeout(BluetoothSocket socket) {
        Runnable watchdog = () -> {
            try { socket.close(); } catch (Throwable ignored) {}
        };
        MAIN.postDelayed(watchdog, SOCKET_TIMEOUT_MS);
        return watchdog;
    }

    private static void deliverStatus(StatusCallback cb, HotspotProtocol.HostStatus status, boolean live) {
        if (cb != null) MAIN.post(() -> cb.onStatus(status, live));
    }

    static void sendCommand(Context context, HotspotPeerStore.Peer peer, String command, Callback callback) {
        Context app = context.getApplicationContext();
        IO.execute(() -> {
            if (app.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    != PackageManager.PERMISSION_GRANTED) {
                deliver(callback, false, "Bluetooth permission required");
                return;
            }
            BluetoothManager bm = app.getSystemService(BluetoothManager.class);
            BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
            if (adapter == null || !adapter.isEnabled()) {
                deliver(callback, false, "Turn on Bluetooth first");
                return;
            }

            BluetoothDevice target;
            try {
                target = adapter.getRemoteDevice(peer.btAddress);
            } catch (IllegalArgumentException e) {
                deliver(callback, false, "Invalid Bluetooth address");
                return;
            }
            if (target.getBondState() != BluetoothDevice.BOND_BONDED) {
                deliver(callback, false, "Pair " + peer.name + " in Bluetooth Settings first");
                return;
            }

            try {
                if (app.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)
                        == PackageManager.PERMISSION_GRANTED && adapter.isDiscovering()) {
                    adapter.cancelDiscovery();
                }
            } catch (Throwable ignored) {}

            // One RFCOMM link per phone: a tap on Connect waits for a status check already under
            // way instead of colliding with it.
            ReentrantLock link = linkLock(peer.btAddress);
            link.lock();
            BluetoothSocket socket = null;
            Runnable watchdog = null;
            try {
                socket = target.createRfcommSocketToServiceRecord(HotspotProtocol.SERVICE_UUID);
                watchdog = closeAfterTimeout(socket);
                socket.connect();

                OutputStream out = socket.getOutputStream();
                out.write((command + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();

                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                String reply = reader.readLine();
                if (!HotspotProtocol.isSuccessResponse(command, reply)) {
                    String blocked = HostGuardrailManager.describeBlockedReply(peer.name, reply);
                    deliver(callback, false, blocked != null ? blocked
                            : peer.name + " didn't respond as expected.");
                    return;
                }

                if (HotspotProtocol.CMD_ON.equals(command)) {
                    nudgeWifi(app, peer);
                    // OK:HOTSPOT_ON only confirms the request arrived, not that the hotspot is up.
                    String msg = peer.ssid.isEmpty()
                            ? "Wake sent to " + peer.name + ". Open Wi-Fi if it doesn't join by itself."
                            : "Wake sent to " + peer.name + ". Wi-Fi can join " + peer.ssid
                                    + " once it appears.";
                    deliver(callback, true, msg);
                } else if (HotspotProtocol.CMD_OFF.equals(command)) {
                    deliver(callback, true, "Turn-off requested on " + peer.name + ".");
                } else if (PhoneRinger.CMD_RING.equals(command)) {
                    deliver(callback, true, peer.name + " is ringing.");
                } else {
                    deliver(callback, true, peer.name + " is nearby and ready.");
                }
            } catch (Exception e) {
                Log.w(TAG, "RFCOMM send failed to " + peer.btAddress, e);
                deliver(callback, false, "Couldn't reach " + peer.name
                        + " — make sure Bluetooth and Allow remote wake are on there.");
            } finally {
                if (watchdog != null) MAIN.removeCallbacks(watchdog);
                if (socket != null) {
                    try { socket.close(); } catch (Throwable ignored) {}
                }
                link.unlock();
            }
        });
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
