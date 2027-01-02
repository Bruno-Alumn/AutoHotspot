// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.Manifest;
import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.text.format.DateFormat;
import android.util.Log;
import android.util.SizeF;
import android.view.View;
import android.widget.RemoteViews;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Home screen widget with the first two saved phones: last known data and battery, plus a
 * one-tap Connect for each. All mutable state is main-thread-only; broadcasts and
 * {@link HotspotClient} callbacks both arrive there.
 */
public final class AutoHotspotWidgetProvider extends AppWidgetProvider {
    static final String ACTION_WIDGET_CONNECT =
            "io.github.brunoalumn.autohotspot.action.WIDGET_CONNECT";
    static final String ACTION_WIDGET_REFRESH =
            "io.github.brunoalumn.autohotspot.action.WIDGET_REFRESH";
    static final String EXTRA_BT_ADDRESS = "bt_address";

    private static final String TAG = "AutoHotspotWidget";
    /** Taps arrive as background broadcasts, which Android lets run for 60 seconds. */
    private static final long BROADCAST_DEADLINE_MS = 50_000L;
    /** HotspotClient scans for Wi-Fi up to 5.2s after a wake; stay alive until it has. */
    private static final long WIFI_NUDGE_MS = 6_000L;
    private static final long MESSAGE_TTL_MS = 60_000L;
    private static final long CLOCK_TIME_MAX_AGE_MS = 12L * 60L * 60L * 1000L;

    /** Smallest heights, in dp, that fit the slots with telemetry, and those plus the header. */
    private static final float TELEMETRY_HEIGHT_DP = 110f;
    private static final float HEADER_HEIGHT_DP = 158f;
    private static final float MIN_WIDTH_DP = 180f;

    private static final int REQUEST_OPEN = 200;
    private static final int REQUEST_REFRESH = 201;
    private static final int REQUEST_CONNECT_1 = 202;
    private static final int REQUEST_CONNECT_2 = 203;
    private static final int REQUEST_ADD_PHONE = 204;

    /** Created on first use, so the pure helpers here still run in plain JVM tests. */
    private static final class Main {
        static final Handler HANDLER = new Handler(Looper.getMainLooper());
    }

    private static String busyAddress;
    private static int connectJob;
    /** Phones the current refresh is still waiting for. */
    private static final Set<String> CHECKING = new HashSet<>();
    private static String message;
    private static long messageAtMs;
    private static String failedAddress;
    private static Runnable pendingMessageClear;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (ACTION_WIDGET_CONNECT.equals(action)) {
            connect(context.getApplicationContext(), intent.getStringExtra(EXTRA_BT_ADDRESS));
        } else if (ACTION_WIDGET_REFRESH.equals(action)) {
            refresh(context.getApplicationContext());
        } else {
            super.onReceive(context, intent);
        }
    }

    @Override
    public void onUpdate(Context context, AppWidgetManager manager, int[] appWidgetIds) {
        updateAllWidgets(context);
    }

    @Override
    public void onDisabled(Context context) {
        if (pendingMessageClear != null) {
            Main.HANDLER.removeCallbacks(pendingMessageClear);
            pendingMessageClear = null;
        }
        super.onDisabled(context);
    }

    /** Redraws every placed widget from saved state. Safe to call from any thread. */
    static void updateAllWidgets(Context context) {
        Context app = context.getApplicationContext();
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Main.HANDLER.post(() -> updateAllWidgets(app));
            return;
        }
        try {
            AppWidgetManager manager = AppWidgetManager.getInstance(app);
            if (manager == null) return;
            int[] ids = manager.getAppWidgetIds(
                    new ComponentName(app, AutoHotspotWidgetProvider.class));
            if (ids == null || ids.length == 0) return;
            manager.updateAppWidget(ids, render(app));
        } catch (RuntimeException e) {
            Log.w(TAG, "Widget update skipped", e);
        }
    }

    /** "64.2 GB · 78%", whichever half is known, or "Paired" when neither is. */
    static String formatWidgetTelemetry(HotspotProtocol.HostStatus status) {
        if (status == null) return "Paired";
        String data = "";
        if (status.planEnabled && status.totalGb > 0.0) {
            // Without usage access the number is only what was typed in at the last sync.
            data = (status.usageAccessGranted ? "" : "Synced ")
                    + PeerUiModel.formatGb(status.remainingGb) + " GB";
        }
        String battery = status.batteryPct >= 0 ? status.batteryPct + "%" : "";
        if (data.isEmpty()) return battery.isEmpty() ? "Paired" : battery;
        return battery.isEmpty() ? data : data + " · " + battery;
    }

    private void connect(Context app, String address) {
        HotspotPeerStore.Peer peer = findPeer(app, address);
        if (peer == null) {
            updateAllWidgets(app);
            return;
        }
        // One command at a time, whether it was started here or in the app.
        if (busyAddress != null || PeerSession.isBusy()) return;

        int job = ++connectJob;
        busyAddress = peer.btAddress;
        clearMessage();
        updateAllWidgets(app);

        PendingResult pending = goAsync();
        Runnable deadline = () -> {
            if (job == connectJob) {
                busyAddress = null;
                showMessage(app, "No answer from " + PeerUiModel.compactName(peer.name),
                        peer.btAddress);
            }
            if (pending != null) pending.finish();
        };
        Main.HANDLER.postDelayed(deadline, BROADCAST_DEADLINE_MS);

        HotspotClient.sendCommand(app, peer, HotspotProtocol.CMD_ON, (ok, text) -> {
            if (job == connectJob) {
                busyAddress = null;
                if (ok) clearMessage();
            }
            if (ok) PeerSession.onWakeAccepted(app, peer);
            if (job == connectJob) {
                if (ok) {
                    updateAllWidgets(app);
                } else {
                    showMessage(app, shortMessage(text), peer.btAddress);
                }
            }
            // Past the deadline the broadcast is already finished and must not be again.
            if (!Main.HANDLER.hasCallbacks(deadline)) return;
            Main.HANDLER.removeCallbacks(deadline);
            if (pending == null) return;
            if (ok) {
                Main.HANDLER.postDelayed(pending::finish, WIFI_NUDGE_MS);
            } else {
                pending.finish();
            }
        });
    }

    private void refresh(Context app) {
        if (busyAddress != null || !CHECKING.isEmpty()) return;
        List<HotspotPeerStore.Peer> peers = HotspotPeerStore.loadPeers(app);
        clearMessage();
        String blocker = peers.isEmpty() ? null : bluetoothBlocker(app);
        if (blocker != null && !hasSyncedWifiPeer(app, peers)) {
            showMessage(app, blocker, null);
            return;
        }
        for (HotspotPeerStore.Peer peer : peers) CHECKING.add(peer.btAddress);
        updateAllWidgets(app);
        if (peers.isEmpty()) return;

        boolean[] anyLive = {false};
        PendingResult pending = goAsync();
        Runnable deadline = () -> {
            CHECKING.clear();
            updateAllWidgets(app);
            if (pending != null) pending.finish();
        };
        Main.HANDLER.postDelayed(deadline, BROADCAST_DEADLINE_MS);

        for (HotspotPeerStore.Peer peer : peers) {
            HotspotClient.queryStatus(app, peer, (status, live) -> {
                if (findPeer(app, peer.btAddress) == null) {
                    // Removed while the check was running, which just stored its status again.
                    HotspotPeerStore.clearPeerStatus(app, peer.btAddress);
                }
                if (!Main.HANDLER.hasCallbacks(deadline)) {
                    updateAllWidgets(app);
                    return;
                }
                anyLive[0] |= live;
                CHECKING.remove(peer.btAddress);
                if (!CHECKING.isEmpty()) {
                    updateAllWidgets(app);
                    return;
                }
                Main.HANDLER.removeCallbacks(deadline);
                if (anyLive[0] || busyAddress != null) {
                    updateAllWidgets(app);
                } else {
                    showMessage(app, "No phones nearby", null);
                }
                if (pending != null) pending.finish();
            });
        }
    }

    /** One layout at three heights; the launcher picks the tallest that fits. */
    private static RemoteViews render(Context context) {
        return new RemoteViews(Map.of(
                new SizeF(MIN_WIDTH_DP, 40f), render(context, false, false),
                new SizeF(MIN_WIDTH_DP, TELEMETRY_HEIGHT_DP), render(context, true, false),
                new SizeF(MIN_WIDTH_DP, HEADER_HEIGHT_DP), render(context, true, true)));
    }

    private static RemoteViews render(Context context, boolean telemetry, boolean header) {
        long now = System.currentTimeMillis();
        List<HotspotPeerStore.Peer> peers = HotspotPeerStore.loadPeers(context);
        RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.widget_autohotspot);

        views.setViewVisibility(R.id.widget_header, header ? View.VISIBLE : View.GONE);
        views.setTextViewText(R.id.widget_status, statusText(context, peers, now));
        views.setViewVisibility(R.id.widget_refresh, peers.isEmpty() ? View.GONE : View.VISIBLE);
        views.setOnClickPendingIntent(R.id.widget_refresh,
                broadcast(context, REQUEST_REFRESH, ACTION_WIDGET_REFRESH, null));
        views.setOnClickPendingIntent(android.R.id.background, openApp(context));

        views.setViewVisibility(R.id.widget_slots, peers.isEmpty() ? View.GONE : View.VISIBLE);
        views.setViewVisibility(R.id.widget_empty, peers.isEmpty() ? View.VISIBLE : View.GONE);
        views.setOnClickPendingIntent(R.id.widget_empty, openAddPhone(context));
        if (!telemetry) {
            int px = Math.round(4f * context.getResources().getDisplayMetrics().density);
            views.setViewPadding(android.R.id.background, px, px, px, px);
            views.setViewPadding(R.id.widget_slot1, px, px, px, px);
            views.setViewPadding(R.id.widget_slot2, px, px, px, px);
        }
        bindSlot(context, views, peers.size() > 0 ? peers.get(0) : null, telemetry, header, true, now,
                R.id.widget_slot1, R.id.widget_slot1_name, R.id.widget_slot1_telemetry,
                R.id.widget_slot1_connect, REQUEST_CONNECT_1);
        bindSlot(context, views, peers.size() > 1 ? peers.get(1) : null, telemetry, header, false, now,
                R.id.widget_slot2, R.id.widget_slot2_name, R.id.widget_slot2_telemetry,
                R.id.widget_slot2_connect, REQUEST_CONNECT_2);
        return views;
    }

    private static void bindSlot(Context context, RemoteViews views, HotspotPeerStore.Peer peer,
                                 boolean telemetry, boolean header, boolean firstSlot, long nowMs,
                                 int slotId, int nameId, int telemetryId, int connectId,
                                 int requestCode) {
        views.setViewVisibility(slotId, peer == null ? View.GONE : View.VISIBLE);
        if (peer == null) return;
        String name = PeerUiModel.compactName(peer.name);
        HotspotProtocol.HostStatus status =
                HotspotPeerStore.loadPeerStatus(context, peer.btAddress);
        boolean renewed = status != null && status.planEnabled && status.totalGb > 0.0
                && PeerUiModel.hasRenewedSince(status, nowMs);
        boolean critical = status != null && status.hasLivePlanData() && !renewed
                && PeerUiModel.dataTone(status.remainingGb, status.totalGb)
                        == PeerUiModel.Tone.CRITICAL;

        boolean failed = peer.btAddress.equals(failedAddress) && isMessageCurrent(nowMs);
        // When the header is hidden at 4x2 launcher heights, surface transient errors inline.
        boolean showInlineError = !header && isMessageCurrent(nowMs)
                && (failed || (failedAddress == null && firstSlot));
        views.setTextViewText(nameId, name);
        views.setViewVisibility(telemetryId, telemetry ? View.VISIBLE : View.GONE);
        views.setTextViewText(telemetryId, showInlineError ? message
                : renewed ? "Plan renewed" : formatWidgetTelemetry(status));
        // By resource, not value, so the launcher re-resolves it when dark mode changes.
        views.setColor(telemetryId, "setTextColor",
                (showInlineError || critical) ? R.color.error : R.color.on_surface_variant);

        String label = peer.btAddress.equals(busyAddress)
                ? PeerUiModel.busyLabel(HotspotProtocol.CMD_ON) : failed ? "Retry" : "Connect";
        PendingIntent connectIntent =
                broadcast(context, requestCode, ACTION_WIDGET_CONNECT, peer.btAddress);
        // At compact 4x1 heights, hide the nested Connect button so the full slot is a single
        // non-clipping tap target without duplicate TalkBack announcements.
        views.setViewVisibility(connectId, telemetry ? View.VISIBLE : View.GONE);
        if (telemetry) {
            views.setTextViewText(connectId, label);
            views.setContentDescription(connectId, label + ", " + name);
            views.setOnClickPendingIntent(connectId, connectIntent);
        } else {
            views.setOnClickPendingIntent(slotId, connectIntent);
            views.setContentDescription(slotId, label + ", " + name);
        }
    }

    /** Clock times rather than ages: nothing redraws the widget as minutes pass. */
    static String statusText(Context context, List<HotspotPeerStore.Peer> peers, long now) {
        if (peers.isEmpty()) return "";
        if (busyAddress != null) {
            HotspotPeerStore.Peer busy = findPeer(context, busyAddress);
            return busy == null ? "Waking…" : "Waking " + PeerUiModel.compactName(busy.name) + "…";
        }
        if (!CHECKING.isEmpty()) return "Checking…";
        if (isMessageCurrent(now)) return message;

        HotspotPeerStore.Peer woken = null;
        long wokenAt = 0L;
        long updatedAt = 0L;
        for (HotspotPeerStore.Peer peer : peers) {
            long wake = UiPrefs.activeWakeMs(context, peer.btAddress, now);
            if (wake > wokenAt) {
                woken = peer;
                wokenAt = wake;
            }
            HotspotProtocol.HostStatus status =
                    HotspotPeerStore.loadPeerStatus(context, peer.btAddress);
            if (status != null) updatedAt = Math.max(updatedAt, status.updatedAtMs);
        }
        if (woken != null) return "Wake sent · " + PeerUiModel.compactName(woken.name);
        if (updatedAt <= 0L) return "Not seen yet";
        return "Updated " + (now - updatedAt < CLOCK_TIME_MAX_AGE_MS
                ? DateFormat.getTimeFormat(context).format(new Date(updatedAt))
                : PeerUiModel.ago(now - updatedAt));
    }

    private static void showMessage(Context app, String text, String failedPeer) {
        if (pendingMessageClear != null) Main.HANDLER.removeCallbacks(pendingMessageClear);
        message = text;
        messageAtMs = System.currentTimeMillis();
        failedAddress = failedPeer;
        updateAllWidgets(app);
        pendingMessageClear = () -> {
            pendingMessageClear = null;
            updateAllWidgets(app);
        };
        Main.HANDLER.postDelayed(pendingMessageClear, MESSAGE_TTL_MS + 50L);
    }

    private static void clearMessage() {
        if (pendingMessageClear != null) {
            Main.HANDLER.removeCallbacks(pendingMessageClear);
            pendingMessageClear = null;
        }
        message = null;
        failedAddress = null;
    }

    private static boolean isMessageCurrent(long nowMs) {
        return message != null && nowMs - messageAtMs < MESSAGE_TTL_MS;
    }

    /** Keeps the problem and drops the advice after the dash, which can't fit in the header. */
    static String shortMessage(String text) {
        if (text == null) return "Couldn't connect";
        int dash = text.indexOf(" — ");
        return dash > 0 ? text.substring(0, dash) : text;
    }

    private static String bluetoothBlocker(Context context) {
        if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) {
            return "Permission needed";
        }
        BluetoothManager bm = context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
        return adapter != null && adapter.isEnabled() ? null : "Bluetooth is off";
    }

    private static HotspotPeerStore.Peer findPeer(Context context, String address) {
        if (address == null) return null;
        for (HotspotPeerStore.Peer peer : HotspotPeerStore.loadPeers(context)) {
            if (peer.btAddress.equalsIgnoreCase(address)) return peer;
        }
        return null;
    }

    private static PendingIntent broadcast(Context context, int requestCode, String action,
                                           String address) {
        Intent intent = new Intent(context, AutoHotspotWidgetProvider.class).setAction(action);
        if (address != null) intent.putExtra(EXTRA_BT_ADDRESS, address);
        return PendingIntent.getBroadcast(context, requestCode, intent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    static boolean hasSyncedWifiPeer(Context context, List<HotspotPeerStore.Peer> peers) {
        for (HotspotPeerStore.Peer peer : peers) {
            WifiPeerStore.Link link = WifiPeerStore.find(context, peer.btAddress);
            if (link != null && link.isSynced() && !link.hosts().isEmpty()) return true;
        }
        return false;
    }

    private static PendingIntent openApp(Context context) {
        Intent intent = new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return PendingIntent.getActivity(context, REQUEST_OPEN, intent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private static PendingIntent openAddPhone(Context context) {
        Intent intent = new Intent(context, MainActivity.class)
                .putExtra(MainActivity.EXTRA_ADD_PHONE, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(context, REQUEST_ADD_PHONE, intent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }
}
