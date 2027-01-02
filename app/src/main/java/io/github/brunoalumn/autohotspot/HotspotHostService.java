// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import androidx.core.content.ContextCompat;
import androidx.core.content.IntentCompat;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Lightweight listener for Host Mode (e.g. Z Flip5 / S24 Ultra) and for calls, texts and codes
 * from the user's other phones. Accepts Bluetooth RFCOMM connections ONLY from already-bonded
 * devices, and TCP frames ONLY when a key exchanged over such a bond opens them. For hotspot
 * commands it posts a short-lived local trigger notification that Samsung Modes & Routines
 * uses to switch Mobile Hotspot ON or OFF with zero root and zero ADB.
 */
public final class HotspotHostService extends Service {
    private static final String TAG = "AutoHotspotHost";
    private static final String CHANNEL_SERVICE = "host_listener";
    private static final String CHANNEL_TRIGGER = "hotspot_trigger";
    private static final int NOTIF_SERVICE_ID = 1001;
    private static final int NOTIF_TRIGGER_ID = 1002;
    /** System broadcast sent when Mobile Hotspot changes state; value 13 is WIFI_AP_STATE_ENABLED. */
    static final String ACTION_WIFI_AP_STATE_CHANGED = "android.net.wifi.WIFI_AP_STATE_CHANGED";
    static final String EXTRA_WIFI_AP_STATE = "wifi_state";
    static final int WIFI_AP_STATE_ENABLED = 13;

    /** Monotonic clock for hotspot-on age, which only a test replaces. */
    static volatile LongSupplier elapsedClock = SystemClock::elapsedRealtime;
    private static volatile long lastHotspotOnElapsedMs = -1L;

    static void noteHotspotOn(long elapsedMs) {
        if (elapsedMs >= 0L) lastHotspotOnElapsedMs = elapsedMs;
    }

    static void resetHotspotOnForTest() {
        lastHotspotOnElapsedMs = -1L;
    }

    /** Milliseconds since the hotspot was last enabled on this phone, or -1 if unknown. */
    static long hotspotOnAgeMs(long nowElapsedMs) {
        long onAt = lastHotspotOnElapsedMs;
        if (onAt < 0L || nowElapsedMs < onAt) {
            return HotspotProtocol.HostStatus.HOTSPOT_ON_AGE_UNKNOWN;
        }
        return nowElapsedMs - onAt;
    }

    /** Records local hotspot toggles from WIFI_AP_STATE_CHANGED, ignoring sticky replays. */
    static void onWifiApStateBroadcast(Intent intent, boolean initialSticky) {
        if (intent == null) return;
        onWifiApState(intent.getAction(), intent.getIntExtra(EXTRA_WIFI_AP_STATE, -1),
                initialSticky);
    }

    static void onWifiApState(String action, int wifiApState, boolean initialSticky) {
        if (initialSticky || !ACTION_WIFI_AP_STATE_CHANGED.equals(action)) return;
        if (wifiApState == WIFI_AP_STATE_ENABLED) {
            noteHotspotOn(elapsedClock.getAsLong());
        }
    }

    private volatile boolean running;
    private volatile BluetoothServerSocket serverSocket;
    private final Object acceptWakeLock = new Object();
    private boolean acceptWakeSignaled;
    private Thread acceptThread;
    private final Handler main = new Handler(Looper.getMainLooper());
    /** A phone that connects and stays silent must not keep others waiting. */
    private final ExecutorService clients = Executors.newCachedThreadPool();
    private WifiPeerTransport.Server wifiServer;
    private LanDiscovery discovery;
    private ConnectivityManager.NetworkCallback networkCallback;
    private BroadcastReceiver bondReceiver;
    private final AddressWatch addresses = new AddressWatch();
    /** A network appeared since the last look at the addresses. Main thread only. */
    private boolean networkJoined;
    private final Runnable networkSettled = this::onNetworkSettled;

    /** Process-wide, so restarting the service doesn't forget what was already handled. */
    private static final EventDedupe EVENTS = new EventDedupe();
    /**
     * Short window so a simultaneous Bluetooth + Wi-Fi command never triggers twice. Kept short,
     * since a second tap after it is meant. A repeat over Wi-Fi is told by its request id.
     */
    static final long COMMAND_DEDUPE_MS = 4_500L;
    static final class CommandDedupe {
        private final Map<String, Long> recent = new HashMap<>();

        synchronized boolean shouldSkip(String mac, String cmd, long nowMs) {
            if (!HotspotProtocol.isAction(cmd)) return false;
            recent.values().removeIf(ts -> nowMs < ts || nowMs - ts > COMMAND_DEDUPE_MS);
            String key = WifiPeerStore.normalizeMac(mac) + "|" + cmd;
            Long prev = recent.get(key);
            if (prev != null && nowMs - prev <= COMMAND_DEDUPE_MS) return true;
            recent.put(key, nowMs);
            return false;
        }
    }
    private static final CommandDedupe RECENT_COMMANDS = new CommandDedupe();
    private static WifiCrypto.ReplayGuard replays;
    private static final long NETWORK_SETTLE_MS = 2_000L;
    private static final long TRIGGER_TIMEOUT_MS = 3_500L;
    private static final long RFCOMM_BACKOFF_INITIAL_MS = 3_000L;
    private static final long RFCOMM_BACKOFF_MAX_MS = 30_000L;
    /** Between asking Android for this service and Android delivering the start. */
    private static final AtomicInteger PENDING_STARTS = new AtomicInteger();
    private static Handler mainHandler;
    private static Runnable cancelTrigger;

    private static synchronized Handler sharedMain() {
        if (mainHandler == null) mainHandler = new Handler(Looper.getMainLooper());
        return mainHandler;
    }

    /** Exponential backoff for consecutive RFCOMM listener failures, capped at 30 s. */
    static long nextBackoffMs(int consecutiveFailures) {
        if (consecutiveFailures <= 1) return RFCOMM_BACKOFF_INITIAL_MS;
        int shift = Math.min(4, consecutiveFailures - 1);
        return Math.min(RFCOMM_BACKOFF_MAX_MS, RFCOMM_BACKOFF_INITIAL_MS << shift);
    }

    static boolean shouldListen(Context context) {
        return HotspotPeerStore.isHostEnabled(context) || OtpForwarder.isOtpForwardEnabled(context)
                || CallRelayManager.isRelayEnabled(context);
    }

    static boolean hasBluetoothConnect(Context context) {
        return context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED;
    }

    static void start(Context context) {
        // API 34+ requires BLUETOOTH_CONNECT for connectedDevice foreground services.
        if (!hasBluetoothConnect(context)) return;
        PENDING_STARTS.incrementAndGet();
        try {
            context.startForegroundService(new Intent(context, HotspotHostService.class));
        } catch (RuntimeException e) {
            PENDING_STARTS.updateAndGet(n -> Math.max(0, n - 1));
            throw e;
        }
    }

    static void stop(Context context) {
        // Android ends the app when a service it was asked to bring to the foreground is stopped
        // before it got there. The start that is on its way finds nothing to listen for and stops
        // the service itself.
        if (PENDING_STARTS.get() > 0) return;
        context.stopService(new Intent(context, HotspotHostService.class));
    }

    static synchronized void postTriggerNotification(Context context, String command,
                                                     String senderName) {
        ensureChannels(context);
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm == null) return;
        String label = HotspotProtocol.CMD_ON.equals(command)
                ? HotspotProtocol.CMD_ON + " · Requested by " + senderName
                : HotspotProtocol.CMD_OFF + " · Requested by " + senderName;
        Notification n = new Notification.Builder(context, CHANNEL_TRIGGER)
                .setSmallIcon(R.drawable.ic_hotspot_tile)
                .setContentTitle("AutoHotspot")
                .setContentText(label)
                .setTimeoutAfter(TRIGGER_TIMEOUT_MS)
                .setAutoCancel(true)
                .build();
        Handler main = sharedMain();
        if (cancelTrigger != null) main.removeCallbacks(cancelTrigger);
        nm.notify(NOTIF_TRIGGER_ID, n);
        cancelTrigger = () -> {
            try { nm.cancel(NOTIF_TRIGGER_ID); } catch (Throwable ignored) {}
        };
        main.postDelayed(cancelTrigger, TRIGGER_TIMEOUT_MS);
    }

    private static void ensureChannels(Context context) {
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm == null) return;
        if (nm.getNotificationChannel(CHANNEL_SERVICE) == null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_SERVICE, "Ready in background", NotificationManager.IMPORTANCE_MIN);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        if (nm.getNotificationChannel(CHANNEL_TRIGGER) == null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_TRIGGER, "Hotspot triggers (for Routines)",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        boolean wanted = shouldListen(this);
        ensureChannels(this);
        PendingIntent openApp = PendingIntent.getActivity(
                this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        boolean hosting = HotspotPeerStore.isHostEnabled(this);
        Notification fg = new Notification.Builder(this, CHANNEL_SERVICE)
                .setSmallIcon(R.drawable.ic_hotspot_tile)
                .setContentTitle("AutoHotspot ready")
                .setContentText(hosting
                        ? "Paired phones can wake your hotspot"
                        : CallRelayManager.isRelayEnabled(this)
                        ? "Ready for calls and texts from your other phones"
                        : "Ready for login codes from your other phones")
                .setContentIntent(openApp)
                .setOngoing(true)
                .build();
        boolean inForeground = false;
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_SERVICE_ID, fg,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            } else {
                startForeground(NOTIF_SERVICE_ID, fg);
            }
            inForeground = true;
        } catch (RuntimeException e) {
            // Android refuses this when it restarts the service by itself while the app is in the
            // background or when BLUETOOTH_CONNECT was revoked.
            Log.w(TAG, "Not in the foreground: " + e.getClass().getSimpleName());
        }
        // Only explicit startForegroundService() calls increment PENDING_STARTS; system restarts
        // deliver intent == null.
        int remainingStarts = intent != null
                ? PENDING_STARTS.updateAndGet(n -> Math.max(0, n - 1))
                : PENDING_STARTS.get();
        if (!inForeground) {
            // Without foreground promotion, keeping START_STICKY causes repeated background kills.
            stopSelfResult(startId);
            return START_NOT_STICKY;
        }
        if ((!wanted || !hasBluetoothConnect(this)) && remainingStarts == 0) {
            // Switched off or Bluetooth permission revoked while this start was on its way. Only
            // now may the service stop: Android ends the app if a service it was asked to bring to
            // the foreground never gets there.
            if (stopSelfResult(startId)) stopForeground(STOP_FOREGROUND_REMOVE);
            return START_NOT_STICKY;
        }
        if (!wanted || !hasBluetoothConnect(this)) return START_NOT_STICKY;
        startAcceptLoop();
        startWifi();
        return START_STICKY;
    }

    private synchronized void startAcceptLoop() {
        if (running) return;
        running = true;
        acceptThread = new Thread(this::acceptLoop, "AutoHotspot-RFCOMM");
        acceptThread.start();
    }

    private void startWifi() {
        if (wifiServer != null) return;
        Context app = getApplicationContext();
        wifiServer = new WifiPeerTransport.Server(WifiPeerTransport.PORT,
                () -> WifiPeerStore.peerKeys(app), () -> PeerRelayClient.localName(app), replays(app),
                (peer, fromName, payload, remoteIp, requestId) -> {
                    PeerRelayClient.noteWifi(app, peer.mac, remoteIp);
                    return dispatch(app, payload, peer.mac, fromName,
                            PeerRelayClient.Route.ofRemoteIp(remoteIp), requestId);
                });
        wifiServer.start();
        discovery = new LanDiscovery(app);
        main.post(discovery::refresh);

        bondReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent != null && ACTION_WIFI_AP_STATE_CHANGED.equals(intent.getAction())) {
                    onWifiApStateBroadcast(intent, isInitialStickyBroadcast());
                    return;
                }
                if (intent != null
                        && BluetoothAdapter.ACTION_STATE_CHANGED.equals(intent.getAction())) {
                    int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1);
                    if (state == BluetoothAdapter.STATE_ON) {
                        wakeAcceptLoop();
                    } else if (state == BluetoothAdapter.STATE_TURNING_OFF
                            || state == BluetoothAdapter.STATE_OFF) {
                        closeServerSocket();
                    }
                }
                BluetoothDevice unpaired = intent == null ? null : unpairedDevice(intent);
                PeerRelayClient.execute(() -> {
                    // Android naming the phone is certain. Everything else is a look at the list
                    // of pairings, which is empty for a moment while Bluetooth starts.
                    if (unpaired != null) PeerRelayClient.forgetNow(app, unpaired.getAddress());
                    PeerRelayClient.forgetUnpaired(app);
                });
            }
        };
        IntentFilter pairing = new IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        pairing.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        pairing.addAction(ACTION_WIFI_AP_STATE_CHANGED);
        ContextCompat.registerReceiver(this, bondReceiver, pairing, ContextCompat.RECEIVER_EXPORTED);
        PeerRelayClient.execute(() -> {
            PeerRelayClient.forgetUnpaired(app);
            // Where this phone starts out, to tell a new address from the many other changes.
            addresses.next(WifiPeerStore.localAddresses(), false);
        });

        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        if (cm == null) return;
        ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                onNetworkChanged(true);
            }

            @Override
            public void onLost(Network network) {
                onNetworkChanged(false);
            }

            /** A new address from the router, or from Tailscale, without the network going away. */
            @Override
            public void onLinkPropertiesChanged(Network network, LinkProperties properties) {
                onNetworkChanged(false);
            }
        };
        try {
            // Not the default network: with Tailscale on, that is the VPN whatever the Wi-Fi does.
            // Tailscale's own network is followed too, and only matches without NOT_VPN.
            cm.registerNetworkCallback(new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build(), callback, main);
            networkCallback = callback;
        } catch (RuntimeException e) {
            Log.w(TAG, "Not following network changes", e);
        }
    }

    /** The phone Android says was just unpaired, or null for every other broadcast. */
    private static BluetoothDevice unpairedDevice(Intent intent) {
        if (!BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(intent.getAction())
                || intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
                != BluetoothDevice.BOND_NONE) {
            return null;
        }
        return IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE,
                BluetoothDevice.class);
    }

    /** Several reports arrive for one change, so the addresses are read once they stop. */
    private void onNetworkChanged(boolean joined) {
        networkJoined |= joined;
        main.removeCallbacks(networkSettled);
        main.postDelayed(networkSettled, NETWORK_SETTLE_MS);
    }

    private void onNetworkSettled() {
        boolean joined = networkJoined;
        networkJoined = false;
        Context app = getApplicationContext();
        LanDiscovery d = discovery;
        if (d == null) return;
        // Reading the addresses asks every network interface, which is not for the main thread.
        PeerRelayClient.execute(() -> {
            AddressWatch.Step step = addresses.next(WifiPeerStore.localAddresses(), joined);
            if (step == AddressWatch.Step.NOTHING) return;
            if (step != AddressWatch.Step.SEARCH) {
                // The other phones keep writing to the old address until they hear from the new.
                PeerRelayClient.announce(app);
            }
            main.post(step == AddressWatch.Step.READVERTISE ? d::readvertise : d::refresh);
        });
    }

    private static synchronized WifiCrypto.ReplayGuard replays(Context app) {
        if (replays == null) {
            SharedPreferences prefs = app.getSharedPreferences("autohotspot_replay", MODE_PRIVATE);
            // Written before the frame is acted on, hence commit().
            replays = new WifiCrypto.ReplayGuard(prefs.getString("seen", ""),
                    state -> prefs.edit().putString("seen", state).commit());
        }
        return replays;
    }

    private void stopWifi() {
        if (bondReceiver != null) {
            try {
                unregisterReceiver(bondReceiver);
            } catch (IllegalArgumentException ignored) {}
            bondReceiver = null;
        }
        if (networkCallback != null) {
            try {
                ConnectivityManager cm = getSystemService(ConnectivityManager.class);
                if (cm != null) cm.unregisterNetworkCallback(networkCallback);
            } catch (RuntimeException e) {
                Log.d(TAG, "Network callback already gone: " + e.getClass().getSimpleName());
            }
            networkCallback = null;
        }
        if (discovery != null) {
            discovery.stop();
            discovery = null;
        }
        if (wifiServer != null) wifiServer.close();
        wifiServer = null;
    }

    private void acceptLoop() {
        int consecutiveFailures = 0;
        while (running) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    != PackageManager.PERMISSION_GRANTED) {
                waitForAcceptRetry(5000L);
                continue;
            }
            BluetoothManager bm = getSystemService(BluetoothManager.class);
            BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
            if (adapter == null || !adapter.isEnabled()) {
                consecutiveFailures = 0;
                waitForAcceptRetry(4000L);
                continue;
            }
            long retryDelayMs = 0L;
            try {
                BluetoothServerSocket ss = adapter.listenUsingRfcommWithServiceRecord(
                        HotspotProtocol.SERVICE_NAME, HotspotProtocol.SERVICE_UUID);
                serverSocket = ss;
                consecutiveFailures = 0;
                Log.i(TAG, "RFCOMM server socket listening");
                while (running) {
                    BluetoothSocket client = ss.accept();
                    try {
                        clients.execute(() -> handleClient(client));
                    } catch (RejectedExecutionException e) {
                        // Shutting down: without this the connection stays open on the other end.
                        try { client.close(); } catch (Throwable ignored) {}
                    }
                }
            } catch (Exception e) {
                if (running) {
                    consecutiveFailures++;
                    retryDelayMs = nextBackoffMs(consecutiveFailures);
                    Log.w(TAG, "RFCOMM listener restarting in " + retryDelayMs + "ms", e);
                }
            } finally {
                closeServerSocket();
            }
            if (retryDelayMs > 0L && running) {
                waitForAcceptRetry(retryDelayMs);
            }
        }
    }

    private void wakeAcceptLoop() {
        synchronized (acceptWakeLock) {
            acceptWakeSignaled = true;
            acceptWakeLock.notifyAll();
        }
    }

    private void waitForAcceptRetry(long ms) {
        synchronized (acceptWakeLock) {
            if (!running) return;
            if (acceptWakeSignaled) {
                acceptWakeSignaled = false;
                return;
            }
            try {
                acceptWakeLock.wait(ms);
            } catch (InterruptedException ignored) {}
            acceptWakeSignaled = false;
        }
    }

    @SuppressLint("MissingPermission") // No client gets here without it.
    private void handleClient(BluetoothSocket socket) {
        ScheduledFuture<?> watchdog =
                PeerRelayClient.closeAfter(socket, PeerRelayClient.COMMAND_BUDGET_MS);
        try (BluetoothSocket s = socket) {
            BluetoothDevice remote = s.getRemoteDevice();
            if (remote == null || remote.getBondState() != BluetoothDevice.BOND_BONDED) {
                Log.w(TAG, "Rejected unbonded Bluetooth device");
                return;
            }
            String senderName = remote.getName();
            if (senderName == null || senderName.isEmpty()) senderName = remote.getAddress();
            String line = WifiPeerTransport.readLine(s.getInputStream(),
                    WifiPeerTransport.MAX_LINE_BYTES, PeerRelayClient.COMMAND_BUDGET_MS);
            PeerRelayClient.noteBluetooth(remote.getAddress());
            String resp = dispatch(getApplicationContext(), line, remote.getAddress(), senderName,
                    PeerRelayClient.Route.BLUETOOTH, "");
            if (line != null && line.startsWith(WifiPeerStore.CMD_WIFI_SYNC_PREFIX)) {
                // The first key makes this phone worth finding on the Wi-Fi.
                LanDiscovery.refreshActive();
            }
            OutputStream out = s.getOutputStream();
            out.write((resp + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (Exception e) {
            // The class alone: a message could quote what was sent.
            Log.w(TAG, "Error handling RFCOMM peer: " + e.getClass().getSimpleName());
        } finally {
            watchdog.cancel(false);
        }
    }

    // ── Commands, whichever link they came over ──

    /**
     * {@code mac} is proven by the Bluetooth bond or by the key that opened the frame, and
     * {@code route} is the link the line came over.
     */
    private static String dispatch(Context app, String line, String mac, String senderName,
                                   PeerRelayClient.Route route, String requestId) {
        if (line == null) return HotspotProtocol.RESP_ERR_PREFIX + "UNKNOWN_COMMAND";
        return once(EVENTS, mac, line, requestId, System.currentTimeMillis(),
                () -> handleNoted(app, line, mac, senderName, route));
    }

    /**
     * A call, a text or a command that arrives again, over the other link or at another address of
     * this phone, gets the first answer and isn't carried out a second time.
     */
    static String once(EventDedupe events, String mac, String line, String requestId, long nowMs,
                       Supplier<String> work) {
        String event = RelayWire.eventKey(line, requestId);
        return event.isEmpty() ? work.get()
                : events.run(WifiPeerStore.normalizeMac(mac) + "|" + event, nowMs, work);
    }

    /** Handles the line and notes a call, a text or a code in the list of recent activity. */
    private static String handleNoted(Context app, String line, String mac, String senderName,
                                      PeerRelayClient.Route route) {
        String reply = handle(app, line, mac, senderName, route);
        RelayLog.Kind kind = RelayLog.kindOf(line);
        if (kind != null) {
            RelayLog.shared().record(RelayLog.Direction.IN, kind,
                    WifiPeerStore.displayName(app, mac, senderName), route,
                    System.currentTimeMillis(), reply);
        }
        return reply;
    }

    private static String handle(Context app, String line, String mac, String senderName,
                                 PeerRelayClient.Route route) {
        boolean overBluetooth = route == PeerRelayClient.Route.BLUETOOTH;
        if (line.startsWith(WifiPeerStore.CMD_WIFI_SYNC_PREFIX)) {
            // Keys are only ever agreed over the bonded link.
            String reply = !overBluetooth ? null : WifiPeerStore.answerSync(app, mac, line,
                    PeerRelayClient.localName(app), WifiPeerStore.localAddresses(),
                    System.currentTimeMillis());
            if (reply != null) RelayApproval.askIfNeeded(app);
            return reply != null ? reply : HotspotProtocol.RESP_ERR_PREFIX + "WIFI_SYNC";
        }
        if (line.startsWith(OtpForwarder.CMD_OTP_PREFIX)) {
            OtpForwarder.OtpPayload otp = isOtpAllowed(app, mac)
                    ? OtpForwarder.parseOtpCommand(line, System.currentTimeMillis()) : null;
            if (otp != null) OtpForwarder.postOtpNotification(app, otp);
            return otp != null ? OtpForwarder.RESP_OK_OTP : HotspotProtocol.RESP_ERR_PREFIX + "OTP";
        }
        if (line.startsWith("CALL_") || line.startsWith("SMS_")) {
            return handleRelay(app, line, mac, senderName);
        }
        if (line.startsWith(RelayTest.CMD_PREFIX)) {
            // Whoever may send this phone a call may send it a test of one.
            boolean allowed = CallRelayManager.isRelayEnabled(app)
                    && WifiPeerStore.mayRelay(app, mac);
            return RelayTest.onPing(app, line, allowed, mac,
                    WifiPeerStore.displayName(app, mac, senderName), route);
        }
        if (!HotspotPeerStore.isHostEnabled(app)) {
            return HotspotProtocol.RESP_ERR_PREFIX + "HOST_DISABLED";
        }
        String cmd = HotspotProtocol.normalizeCommand(line);
        String hostName = PeerRelayClient.localName(app);
        if (HotspotProtocol.CMD_STATUS.equals(cmd)) {
            HotspotProtocol.HostStatus snap = liveStatus(app, hostName)
                    .withHotspotOnAgeMs(hotspotOnAgeMs(elapsedClock.getAsLong()));
            String status = HotspotProtocol.formatStatusResponse(snap);
            // After this app was reinstalled only the other phone still thinks the two are synced.
            WifiPeerStore.Link link = WifiPeerStore.find(app, mac);
            return (link == null || !link.isSynced()) && status.endsWith("}")
                    ? status.substring(0, status.length() - 1) + ","
                            + HotspotProtocol.STATUS_NO_KEY + "}" : status;
        }
        if (HotspotProtocol.CMD_ON.equals(cmd)) {
            HostGuardrailManager.GuardResult guard =
                    HostGuardrailManager.checkSenderGuardrail(app, liveStatus(app, hostName));
            if (guard != null && guard.blocked) {
                Log.i(TAG, "Refused wake: " + guard.reason);
                return HotspotProtocol.RESP_ERR_PREFIX + guard.reason;
            }
            noteHotspotOn(elapsedClock.getAsLong());
        }
        if (!RECENT_COMMANDS.shouldSkip(mac, cmd, System.currentTimeMillis())) {
            Handler main = sharedMain();
            if (HotspotProtocol.CMD_ON.equals(cmd) || HotspotProtocol.CMD_OFF.equals(cmd)) {
                main.post(() -> postTriggerNotification(app, cmd, senderName));
                Log.i(TAG, "Triggered " + cmd + " from a paired phone");
            } else if (PhoneRinger.CMD_RING.equals(cmd)) {
                main.post(() -> PhoneRinger.startRinging(app, senderName));
                Log.i(TAG, "Ringing for a paired phone");
            }
        }
        return HotspotProtocol.responseFor(cmd, hostName);
    }

    /** Same approval gate as calls and texts: an unapproved paired phone cannot push codes. */
    static boolean isOtpAllowed(Context app, String mac) {
        return OtpForwarder.isOtpForwardEnabled(app) && WifiPeerStore.mayRelay(app, mac);
    }

    /** Reading the status can roll the plan over to a new cycle, which must happen once. */
    private static synchronized HotspotProtocol.HostStatus liveStatus(Context app, String hostName) {
        return DataPlanTracker.buildLiveStatus(app, hostName);
    }

    private static String handleRelay(Context app, String line, String mac, String senderName) {
        // A bonded headset or car is not one of the user's phones until the user says so.
        if (!CallRelayManager.isRelayEnabled(app)
                || !WifiPeerStore.mayRelay(app, mac)) {
            return CallRelayManager.ERR_RELAY_OFF;
        }
        String host = WifiPeerStore.displayName(app, mac, senderName);
        if (line.startsWith(CallRelayManager.CMD_RING_PREFIX)) {
            CallRelayManager.CallEvent call = CallRelayManager.parseRing(line);
            if (call == null) return CallRelayManager.ERR_BAD_REQUEST;
            CallRelayManager.onRemoteRing(app, call.from(mac, host));
            return "OK:CALL_RING";
        }
        if (line.startsWith(CallRelayManager.CMD_END_PREFIX)) {
            CallRelayManager.CallEvent call = CallRelayManager.parseEnd(line);
            if (call == null) return CallRelayManager.ERR_BAD_REQUEST;
            CallRelayManager.onRemoteEnd(app, call.from(mac, host));
            return "OK:CALL_END";
        }
        if (line.startsWith(SmsRelayManager.CMD_IN_PREFIX)) {
            SmsRelayManager.IncomingSms sms = SmsRelayManager.parseIncoming(line);
            if (sms == null) return CallRelayManager.ERR_BAD_REQUEST;
            SmsRelayManager.onRemoteSms(app, sms.from(mac, host));
            return SmsRelayManager.RESP_OK_IN;
        }
        // The rest uses this phone's SIM, which a Receiver never offered.
        if (!CallRelayManager.sharesFromThisPhone(app)) return CallRelayManager.ERR_RELAY_OFF;
        if (line.startsWith(SmsRelayManager.CMD_SEND_PREFIX)) {
            return SmsRelayManager.sendRequested(app, line);
        }
        if (line.startsWith(CallRelayManager.CMD_DECLINE_SMS_PREFIX)) {
            return CallRelayManager.declineWithSms(app, line);
        }
        return CallRelayManager.actionOf(line).isEmpty()
                ? HotspotProtocol.RESP_ERR_PREFIX + "UNKNOWN_COMMAND"
                : CallRelayManager.act(app, line);
    }

    private void closeServerSocket() {
        BluetoothServerSocket ss = serverSocket;
        serverSocket = null;
        if (ss != null) {
            try { ss.close(); } catch (Throwable ignored) {}
        }
    }

    @Override
    public void onDestroy() {
        running = false;
        closeServerSocket();
        wakeAcceptLoop();
        if (acceptThread != null) acceptThread.interrupt();
        stopWifi();
        main.removeCallbacksAndMessages(null);
        clients.shutdown();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
