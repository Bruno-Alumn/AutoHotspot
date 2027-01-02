// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.drawable.Icon;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Low-battery and low-data limits. A sender uses them to refuse a wake it can't afford; a receiver
 * uses the same limits to suggest another saved phone once the one it is using runs low.
 */
final class HostGuardrailManager {
    static final int DEFAULT_MIN_BATTERY_PCT = 15;
    static final double DEFAULT_MIN_REMAINING_GB = 1.0;
    /** A phone must have at least this much battery (or be charging) to be worth switching to. */
    static final int HEALTHY_BATTERY_PCT = 25;

    static final String REASON_LOW_BATTERY = "LOW_BATTERY";
    static final String REASON_LOW_DATA = "LOW_DATA";

    private static final String PREFS = "autohotspot_guardrails";
    private static final String KEY_BATTERY_ENABLED = "battery_guard_enabled";
    private static final String KEY_MIN_BATTERY_PCT = "battery_guard_min_pct";
    private static final String KEY_DATA_ENABLED = "data_guard_enabled";
    private static final String KEY_MIN_REMAINING_GB = "data_guard_min_gb";
    private static final String KEY_LAST_NUDGE_PREFIX = "last_nudge_ms_";

    private static final String CHANNEL_SWITCH = "hotspot_switch";
    private static final int NOTIF_SWITCH_ID = 1005;
    private static final long NUDGE_COOLDOWN_MS = 30L * 60L * 1000L;
    private static final long NUDGE_TIMEOUT_MS = 10L * 60L * 1000L;

    static final class GuardResult {
        final boolean blocked;
        /** For example "LOW_BATTERY:12%" or "LOW_DATA:0.4GB"; empty when not blocked. */
        final String reason;

        GuardResult(boolean blocked, String reason) {
            this.blocked = blocked;
            this.reason = reason == null ? "" : reason;
        }
    }

    static final class SwitchSuggestion {
        final HotspotPeerStore.Peer activePeer;
        final HotspotPeerStore.Peer targetPeer;
        final String title;
        final String body;

        SwitchSuggestion(HotspotPeerStore.Peer activePeer, HotspotPeerStore.Peer targetPeer,
                         String title, String body) {
            this.activePeer = activePeer;
            this.targetPeer = targetPeer;
            this.title = title;
            this.body = body;
        }
    }

    private HostGuardrailManager() {}

    // ── Settings ──

    static boolean isBatteryGuardEnabled(Context context) {
        return prefs(context).getBoolean(KEY_BATTERY_ENABLED, true);
    }

    static int getMinBatteryPct(Context context) {
        return prefs(context).getInt(KEY_MIN_BATTERY_PCT, DEFAULT_MIN_BATTERY_PCT);
    }

    static void setBatteryGuard(Context context, boolean enabled, int minPct) {
        prefs(context).edit()
                .putBoolean(KEY_BATTERY_ENABLED, enabled)
                .putInt(KEY_MIN_BATTERY_PCT, Math.max(0, Math.min(100, minPct)))
                .apply();
    }

    static boolean isDataGuardEnabled(Context context) {
        return prefs(context).getBoolean(KEY_DATA_ENABLED, true);
    }

    static double getMinRemainingGb(Context context) {
        return Double.longBitsToDouble(prefs(context).getLong(KEY_MIN_REMAINING_GB,
                Double.doubleToRawLongBits(DEFAULT_MIN_REMAINING_GB)));
    }

    static void setDataGuard(Context context, boolean enabled, double minGb) {
        double safe = Double.isNaN(minGb) || Double.isInfinite(minGb)
                ? DEFAULT_MIN_REMAINING_GB : Math.max(0.0, minGb);
        prefs(context).edit()
                .putBoolean(KEY_DATA_ENABLED, enabled)
                .putLong(KEY_MIN_REMAINING_GB, Double.doubleToRawLongBits(safe))
                .apply();
    }

    // ── Sender ──

    /** Applies this phone's saved limits to its own status. */
    static GuardResult checkSenderGuardrail(Context context, HotspotProtocol.HostStatus status) {
        return checkSenderGuardrail(status,
                isBatteryGuardEnabled(context), getMinBatteryPct(context),
                isDataGuardEnabled(context), getMinRemainingGb(context));
    }

    /** Unknown battery or data never blocks: a missing reading must not disable the hotspot. */
    static GuardResult checkSenderGuardrail(HotspotProtocol.HostStatus status,
                                            boolean batGuard, int minBat,
                                            boolean dataGuard, double minGb) {
        if (status == null) return new GuardResult(false, "");
        if (batGuard && isBatteryLow(status, minBat)) {
            return new GuardResult(true, REASON_LOW_BATTERY + ":" + status.batteryPct + "%");
        }
        if (dataGuard && isDataLow(status, minGb)) {
            return new GuardResult(true, REASON_LOW_DATA + ":" + gbDown(status.remainingGb) + "GB");
        }
        return new GuardResult(false, "");
    }

    /** Readable text for a sender's "ERR:LOW_…" reply, or null if the reply is something else. */
    static String describeBlockedReply(String hostName, String reply) {
        if (reply == null) return null;
        String r = reply.trim();
        String battery = HotspotProtocol.RESP_ERR_PREFIX + REASON_LOW_BATTERY + ":";
        String data = HotspotProtocol.RESP_ERR_PREFIX + REASON_LOW_DATA + ":";
        if (r.startsWith(battery)) {
            return hostName + " kept its hotspot off: battery is at "
                    + r.substring(battery.length()) + ".";
        }
        if (r.startsWith(data)) {
            return hostName + " kept its hotspot off: only "
                    + r.substring(data.length()).replace("GB", " GB") + " left.";
        }
        return null;
    }

    // ── Receiver ──

    /**
     * Suggests the best other phone once the active one is below a limit, or null. Statuses are
     * keyed by Peer.btAddress. A phone without a tracked plan can only replace one that is low on
     * battery, since nothing says it has more data.
     */
    static SwitchSuggestion evaluateSwitchSuggestion(
            HotspotPeerStore.Peer activePeer, HotspotProtocol.HostStatus activeStatus,
            List<HotspotPeerStore.Peer> allPeers,
            Map<String, HotspotProtocol.HostStatus> allStatuses, int minBat, double minGb) {
        if (activePeer == null || activeStatus == null || allPeers == null || allStatuses == null) {
            return null;
        }
        boolean batteryLow = isBatteryLow(activeStatus, minBat);
        boolean dataLow = isDataLow(activeStatus, minGb);
        if (!batteryLow && !dataLow) return null;

        HotspotPeerStore.Peer best = null;
        HotspotProtocol.HostStatus bestStatus = null;
        for (HotspotPeerStore.Peer peer : allPeers) {
            if (peer.btAddress.equalsIgnoreCase(activePeer.btAddress)) continue;
            HotspotProtocol.HostStatus status = allStatuses.get(peer.btAddress);
            if (status == null) continue;
            if (!status.charging
                    && status.batteryPct < Math.max(HEALTHY_BATTERY_PCT, minBat)) continue;
            // Above the limit also means more than the active phone when that one is low on data.
            if (isDataLow(status, minGb)) continue;
            // Even with Data Guard off, never suggest switching onto an exhausted SIM.
            if (status.hasLivePlanData() && status.remainingGb <= 0.0) continue;
            if (dataLow && !status.hasLivePlanData()) continue;
            if (best == null || isBetter(status, bestStatus)) {
                best = peer;
                bestStatus = status;
            }
        }
        if (best == null) return null;

        String activeName = displayName(activePeer);
        String title = batteryLow
                ? activeName + " is at " + activeStatus.batteryPct + "% battery"
                : activeName + " has " + gbDown(activeStatus.remainingGb) + " GB left";
        StringBuilder body = new StringBuilder(displayName(best)).append(" has ");
        boolean hasBattery = bestStatus.batteryPct >= 0;
        if (bestStatus.hasLivePlanData()) {
            body.append(bestStatus.formattedGbLeft()).append(" left");
            if (hasBattery) body.append(" and ");
        }
        if (hasBattery) {
            body.append(bestStatus.batteryPct).append("% battery");
            if (bestStatus.charging) body.append(" (charging)");
        } else if (!bestStatus.hasLivePlanData()) {
            body.setLength(0);
            body.append(displayName(best)).append(" is charging");
        }
        return new SwitchSuggestion(activePeer, best, title, body.append('.').toString());
    }

    /**
     * Evaluates the latest saved statuses and notifies when a switch makes sense. Cheap enough to
     * call after every status update: it skips stale readings and nudges at most once per 30
     * minutes for each active phone. "Active" is the phone last woken, for as long as
     * UiPrefs.activeWakeMs() reports it.
     */
    static void maybeSuggestSwitch(Context context) {
        long now = System.currentTimeMillis();
        List<HotspotPeerStore.Peer> peers = HotspotPeerStore.loadPeers(context);
        HotspotPeerStore.Peer active = null;
        long latestWakeMs = 0L;
        for (HotspotPeerStore.Peer peer : peers) {
            long wakeMs = UiPrefs.activeWakeMs(context, peer.btAddress, now);
            if (wakeMs > latestWakeMs) {
                latestWakeMs = wakeMs;
                active = peer;
            }
        }
        if (active == null) return;
        String nudgeKey = KEY_LAST_NUDGE_PREFIX + active.btAddress;
        long sinceNudge = now - prefs(context).getLong(nudgeKey, 0L);
        if (sinceNudge >= 0L && sinceNudge < NUDGE_COOLDOWN_MS) return;

        Map<String, HotspotProtocol.HostStatus> fresh = new HashMap<>();
        for (HotspotPeerStore.Peer peer : peers) {
            HotspotProtocol.HostStatus status =
                    HotspotPeerStore.loadPeerStatus(context, peer.btAddress);
            // Only suggest phones that are near: one answering over Tailscale can be anywhere.
            if (PeerUiModel.isLive(status, true, now) && (peer == active
                    || HotspotClient.routeOf(peer.btAddress) == PeerRelayClient.Route.BLUETOOTH)) fresh.put(peer.btAddress, status);
        }
        SwitchSuggestion suggestion = evaluateSwitchSuggestion(
                active, fresh.get(active.btAddress), peers, fresh,
                isBatteryGuardEnabled(context) ? getMinBatteryPct(context) : 0,
                isDataGuardEnabled(context) ? getMinRemainingGb(context) : 0.0);
        if (suggestion != null && postSwitchNotification(context, suggestion)) {
            prefs(context).edit().putLong(nudgeKey, now).apply();
        }
    }

    /** Returns false when notifications are off for the app, so nothing was shown. */
    static boolean postSwitchNotification(Context context, SwitchSuggestion suggestion) {
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm == null || suggestion == null || !nm.areNotificationsEnabled()) return false;
        nm.createNotificationChannel(new NotificationChannel(
                CHANNEL_SWITCH, "Switch phone suggestions", NotificationManager.IMPORTANCE_HIGH));

        // Addresses only: the receiver looks the phones up, so no Wi-Fi password is in the intent.
        Intent switchHost = new Intent(context, SwitchHostReceiver.class)
                .setAction(SwitchHostReceiver.ACTION_SWITCH_HOST)
                .putExtra(SwitchHostReceiver.EXTRA_TARGET_ADDRESS, suggestion.targetPeer.btAddress);
        if (suggestion.activePeer != null) {
            switchHost.putExtra(SwitchHostReceiver.EXTRA_OLD_ADDRESS,
                    suggestion.activePeer.btAddress);
        }
        int flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent onSwitch =
                PendingIntent.getBroadcast(context, NOTIF_SWITCH_ID, switchHost, flags);
        PendingIntent openApp = PendingIntent.getActivity(
                context, NOTIF_SWITCH_ID, new Intent(context, MainActivity.class), flags);

        nm.notify(NOTIF_SWITCH_ID, new Notification.Builder(context, CHANNEL_SWITCH)
                .setSmallIcon(R.drawable.ic_hotspot_tile)
                .setContentTitle(suggestion.title)
                .setContentText(suggestion.body)
                .setStyle(new Notification.BigTextStyle().bigText(suggestion.body))
                .setContentIntent(openApp)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setTimeoutAfter(NUDGE_TIMEOUT_MS)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(context, R.drawable.ic_hotspot_tile),
                        "Switch to " + displayName(suggestion.targetPeer), onSwitch).build())
                .build());
        return true;
    }

    static void cancelSwitchNotification(Context context) {
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(NOTIF_SWITCH_ID);
    }

    // ── Helpers ──

    private static boolean isBatteryLow(HotspotProtocol.HostStatus status, int minBat) {
        return !status.charging && status.batteryPct >= 0 && status.batteryPct < minBat;
    }

    private static boolean isDataLow(HotspotProtocol.HostStatus status, double minGb) {
        return status.hasLivePlanData() && status.remainingGb < minGb;
    }

    /** Known data beats unknown, then more GB, then more battery. */
    private static boolean isBetter(HotspotProtocol.HostStatus a, HotspotProtocol.HostStatus b) {
        if (a.hasLivePlanData() != b.hasLivePlanData()) return a.hasLivePlanData();
        if (a.hasLivePlanData() && a.remainingGb != b.remainingGb) {
            return a.remainingGb > b.remainingGb;
        }
        return a.batteryPct > b.batteryPct;
    }

    /** Rounds down, so 0.96 GB under a 1 GB limit doesn't read as "1.0". */
    private static String gbDown(double gb) {
        return String.format(Locale.US, "%.1f", Math.floor(gb * 10.0 + 1e-6) / 10.0);
    }

    private static String displayName(HotspotPeerStore.Peer peer) {
        return peer.name.isEmpty() ? peer.btAddress : peer.name;
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
