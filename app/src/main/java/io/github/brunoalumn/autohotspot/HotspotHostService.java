// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.Manifest;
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
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Lightweight Bluetooth RFCOMM listener for Host Mode (e.g. Z Flip5 / S24 Ultra).
 * Accepts encrypted connections ONLY from already-bonded Bluetooth devices and
 * posts a short-lived local trigger notification that Samsung Modes & Routines
 * uses to switch Mobile Hotspot ON or OFF with zero root and zero ADB.
 */
public final class HotspotHostService extends Service {
    private static final String TAG = "AutoHotspotHost";
    private static final String CHANNEL_SERVICE = "host_listener";
    private static final String CHANNEL_TRIGGER = "hotspot_trigger";
    private static final int NOTIF_SERVICE_ID = 1001;
    private static final int NOTIF_TRIGGER_ID = 1002;

    private volatile boolean running;
    private volatile BluetoothServerSocket serverSocket;
    private Thread acceptThread;
    private final Handler main = new Handler(Looper.getMainLooper());

    static boolean shouldListen(Context context) {
        return HotspotPeerStore.isHostEnabled(context) || OtpForwarder.isOtpForwardEnabled(context);
    }

    static void start(Context context) {
        Intent i = new Intent(context, HotspotHostService.class);
        context.startForegroundService(i);
    }

    static void stop(Context context) {
        context.stopService(new Intent(context, HotspotHostService.class));
    }

    static void postTriggerNotification(Context context, String command, String senderName) {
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
                .setAutoCancel(true)
                .build();
        nm.notify(NOTIF_TRIGGER_ID, n);
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            try { nm.cancel(NOTIF_TRIGGER_ID); } catch (Throwable ignored) {}
        }, 3500L);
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
        if (!shouldListen(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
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
                        : "Ready to receive SMS codes over Bluetooth")
                .setContentIntent(openApp)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_SERVICE_ID, fg, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            startForeground(NOTIF_SERVICE_ID, fg);
        }
        startAcceptLoop();
        return START_STICKY;
    }

    private synchronized void startAcceptLoop() {
        if (running) return;
        running = true;
        acceptThread = new Thread(this::acceptLoop, "AutoHotspot-RFCOMM");
        acceptThread.start();
    }

    private void acceptLoop() {
        while (running) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    != PackageManager.PERMISSION_GRANTED) {
                sleepQuietly(5000L);
                continue;
            }
            BluetoothManager bm = getSystemService(BluetoothManager.class);
            BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
            if (adapter == null || !adapter.isEnabled()) {
                sleepQuietly(4000L);
                continue;
            }
            try {
                BluetoothServerSocket ss = adapter.listenUsingRfcommWithServiceRecord(
                        HotspotProtocol.SERVICE_NAME, HotspotProtocol.SERVICE_UUID);
                serverSocket = ss;
                Log.i(TAG, "RFCOMM server socket listening");
                while (running) {
                    BluetoothSocket client = ss.accept();
                    handleClient(client, adapter);
                }
            } catch (Exception e) {
                if (running) {
                    Log.w(TAG, "RFCOMM listener restarting", e);
                    sleepQuietly(3000L);
                }
            } finally {
                closeServerSocket();
            }
        }
    }

    private void handleClient(BluetoothSocket socket, BluetoothAdapter adapter) {
        try (BluetoothSocket s = socket) {
            BluetoothDevice remote = s.getRemoteDevice();
            if (remote == null || remote.getBondState() != BluetoothDevice.BOND_BONDED) {
                Log.w(TAG, "Rejected unbonded Bluetooth device");
                return;
            }
            String senderName = remote.getName();
            if (senderName == null || senderName.isEmpty()) senderName = remote.getAddress();

            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            String line = reader.readLine();
            String cmd = HotspotProtocol.normalizeCommand(line);
            String resp;
            if (line != null && line.startsWith(OtpForwarder.CMD_OTP_PREFIX)) {
                OtpForwarder.OtpPayload otp = OtpForwarder.isOtpForwardEnabled(this)
                        ? OtpForwarder.parseOtpCommand(line, System.currentTimeMillis()) : null;
                if (otp != null) OtpForwarder.postOtpNotification(getApplicationContext(), otp);
                resp = otp != null ? OtpForwarder.RESP_OK_OTP : HotspotProtocol.RESP_ERR_PREFIX + "OTP";
            } else if (!HotspotPeerStore.isHostEnabled(this)) {
                resp = HotspotProtocol.RESP_ERR_PREFIX + "HOST_DISABLED";
            } else if (HotspotProtocol.CMD_STATUS.equals(cmd)) {
                HotspotProtocol.HostStatus status = DataPlanTracker.buildLiveStatus(
                        getApplicationContext(), adapter.getName());
                resp = HotspotProtocol.formatStatusResponse(status);
            } else {
                HostGuardrailManager.GuardResult guard = HotspotProtocol.CMD_ON.equals(cmd)
                        ? HostGuardrailManager.checkSenderGuardrail(getApplicationContext(),
                                DataPlanTracker.buildLiveStatus(getApplicationContext(), adapter.getName()))
                        : null;
                if (guard != null && guard.blocked) {
                    resp = HotspotProtocol.RESP_ERR_PREFIX + guard.reason;
                    Log.i(TAG, "Refused wake: " + guard.reason);
                } else {
                    resp = HotspotProtocol.responseFor(cmd, adapter.getName());
                    if (HotspotProtocol.CMD_ON.equals(cmd) || HotspotProtocol.CMD_OFF.equals(cmd)) {
                        final String finalSender = senderName;
                        main.post(() -> postTriggerNotification(getApplicationContext(), cmd, finalSender));
                        Log.i(TAG, "Triggered " + cmd + " from bonded peer " + senderName);
                    } else if (PhoneRinger.CMD_RING.equals(cmd)) {
                        final String requester = senderName;
                        main.post(() -> PhoneRinger.startRinging(getApplicationContext(), requester));
                        Log.i(TAG, "Ringing for bonded peer " + senderName);
                    }
                }
            }
            OutputStream out = s.getOutputStream();
            out.write((resp + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (Exception e) {
            Log.w(TAG, "Error handling RFCOMM peer", e);
        }
    }

    private void closeServerSocket() {
        BluetoothServerSocket ss = serverSocket;
        serverSocket = null;
        if (ss != null) {
            try { ss.close(); } catch (Throwable ignored) {}
        }
    }

    private static void sleepQuietly(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }

    @Override
    public void onDestroy() {
        running = false;
        closeServerSocket();
        if (acceptThread != null) acceptThread.interrupt();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
