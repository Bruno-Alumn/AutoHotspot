// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import java.util.Locale;
import java.util.function.Predicate;

/**
 * Tells the user when a paired phone charging in a bag has reached its target, or when one that is
 * not charging runs low. Fed by live status replies, so it only alerts as often as phones are polled.
 */
final class BatteryAlertManager {
    enum AlertType { NONE, CHARGE_TARGET_REACHED, LOW_BATTERY }

    static final class AlertEvent {
        static final AlertEvent NONE = new AlertEvent(AlertType.NONE, "", "");

        final AlertType type;
        final String title;
        final String body;

        AlertEvent(AlertType type, String title, String body) {
            this.type = type;
            this.title = title;
            this.body = body;
        }
    }

    static final int DEFAULT_CHARGE_TARGET_PCT = 85;
    static final int DEFAULT_LOW_BATTERY_PCT = 20;
    static final int UNKNOWN_PCT = -1;

    private static final String PREFS = "autohotspot_battery_alerts";
    private static final String KEY_ENABLED = "alerts_enabled";
    private static final String KEY_CHARGE_TARGET = "charge_target_pct";
    private static final String KEY_LOW_BATTERY = "low_battery_pct";
    private static final String KEY_PREV_PCT_PREFIX = "prev_pct_";
    private static final String KEY_PREV_CHARGING_PREFIX = "prev_charging_";
    /** Highest target already announced in the current charge session; absent when none was. */
    private static final String KEY_SESSION_TARGET_PREFIX = "session_target_";
    private static final String KEY_LAST_ALERT_PREFIX = "last_alert_";

    private static final String CHANNEL_ALERTS = "battery_alerts";
    private static final int NOTIF_BATTERY_ID = 1008;
    /** Keeps a level hovering at a threshold, or a flaky cable, from alerting repeatedly. */
    private static final long ALERT_COOLDOWN_MS = 30L * 60L * 1000L;

    private BatteryAlertManager() {}

    // ── Preferences ──

    static boolean isAlertsEnabled(Context context) {
        return prefs(context).getBoolean(KEY_ENABLED, true);
    }

    static void setAlertsEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    static int getChargeTargetPct(Context context) {
        return normalizeChargeTarget(
                prefs(context).getInt(KEY_CHARGE_TARGET, DEFAULT_CHARGE_TARGET_PCT));
    }

    static void setChargeTargetPct(Context context, int pct) {
        prefs(context).edit().putInt(KEY_CHARGE_TARGET, normalizeChargeTarget(pct)).apply();
    }

    static int getLowBatteryPct(Context context) {
        return clampLowPct(prefs(context).getInt(KEY_LOW_BATTERY, DEFAULT_LOW_BATTERY_PCT));
    }

    static void setLowBatteryPct(Context context, int pct) {
        prefs(context).edit().putInt(KEY_LOW_BATTERY, clampLowPct(pct)).apply();
    }

    /** Only 80, 85, 90 and 100 are offered; anything else becomes the default. */
    static int normalizeChargeTarget(int pct) {
        return pct == 80 || pct == 85 || pct == 90 || pct == 100 ? pct : DEFAULT_CHARGE_TARGET_PCT;
    }

    private static int clampLowPct(int pct) {
        return Math.max(1, Math.min(50, pct));
    }

    // ── Pure logic ──

    /**
     * Compares two consecutive readings of one phone. An unknown level on either side never alerts:
     * the first known reading only sets the baseline. Plugging in a phone that is already at the
     * target starts a new charge session, so that counts as reaching it.
     */
    static AlertEvent evaluateTransition(String peerName, int prevPct, boolean prevCharging,
                                         int nowPct, boolean nowCharging,
                                         int chargeTargetPct, int lowPct) {
        if (!isKnown(prevPct) || !isKnown(nowPct)) return AlertEvent.NONE;
        String name = peerName == null || peerName.trim().isEmpty()
                ? "Your other phone" : peerName.trim();

        if (nowCharging && nowPct >= chargeTargetPct
                && (prevPct < chargeTargetPct || !prevCharging)) {
            return new AlertEvent(AlertType.CHARGE_TARGET_REACHED,
                    name + " reached " + nowPct + "%",
                    "Ready to unplug from your power bank.");
        }
        if (!nowCharging && nowPct > 0 && nowPct <= lowPct
                && (prevPct > lowPct || prevCharging)) {
            return new AlertEvent(AlertType.LOW_BATTERY,
                    name + " is at " + nowPct + "%",
                    "Consider plugging it in or switching phones.");
        }
        return AlertEvent.NONE;
    }

    private static boolean isKnown(int pct) {
        return pct >= 0 && pct <= 100;
    }

    // ── Live updates ──

    /** Call only with a status the phone just sent, never with a cached one. */
    static synchronized void onLiveStatus(Context context, String peerAddress, String peerName,
                                          HotspotProtocol.HostStatus status) {
        onLiveStatus(context, peerAddress, peerName, status, System.currentTimeMillis(),
                event -> postNotification(context,
                        peerAddress == null ? "" : peerAddress.trim().toUpperCase(Locale.US),
                        event));
    }

    static synchronized void onLiveStatus(Context context, String peerAddress, String peerName,
                                          HotspotProtocol.HostStatus status, long now,
                                          Predicate<AlertEvent> notifier) {
        if (context == null || peerAddress == null || peerAddress.trim().isEmpty()
                || status == null || !isKnown(status.batteryPct)) {
            return;
        }
        String address = peerAddress.trim().toUpperCase(Locale.US);
        SharedPreferences prefs = prefs(context);
        int prevPct = prefs.getInt(KEY_PREV_PCT_PREFIX + address, UNKNOWN_PCT);
        boolean prevCharging = prefs.getBoolean(KEY_PREV_CHARGING_PREFIX + address, false);
        int target = getChargeTargetPct(context);

        // Readings are kept even while alerts are off, so turning them on doesn't replay old ones.
        SharedPreferences.Editor edit = prefs.edit()
                .putInt(KEY_PREV_PCT_PREFIX + address, status.batteryPct)
                .putBoolean(KEY_PREV_CHARGING_PREFIX + address, status.charging);
        String sessionKey = KEY_SESSION_TARGET_PREFIX + address;
        if (!status.charging) edit.remove(sessionKey);

        AlertEvent event = evaluateTransition(peerName, prevPct, prevCharging,
                status.batteryPct, status.charging, target, getLowBatteryPct(context));
        if (event.type != AlertType.NONE && isAlertsEnabled(context)) {
            boolean isCharge = event.type == AlertType.CHARGE_TARGET_REACHED;
            // A phone held at its charge limit dips and recovers for hours; announce it once.
            boolean announced = isCharge && prevCharging && prefs.getInt(sessionKey, 0) >= target;
            // Per target, so raising the target mid-charge can still alert within the cooldown.
            String cooldownKey = KEY_LAST_ALERT_PREFIX
                    + (isCharge ? "charge" + target : "low") + "_" + address;
            long since = now - prefs.getLong(cooldownKey, 0L);
            boolean coolingDown = since >= 0L && since < ALERT_COOLDOWN_MS;
            if (!announced && !coolingDown && notifier != null && notifier.test(event)) {
                edit.putLong(cooldownKey, now);
                if (isCharge) edit.putInt(sessionKey, target);
            }
        }
        edit.apply();
    }

    /** Returns false when notifications are off for the app, so nothing was shown. */
    private static boolean postNotification(Context context, String address, AlertEvent event) {
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm == null || !nm.areNotificationsEnabled()) return false;
        nm.createNotificationChannel(new NotificationChannel(
                CHANNEL_ALERTS, "Battery alerts", NotificationManager.IMPORTANCE_DEFAULT));

        PendingIntent openApp = PendingIntent.getActivity(
                context, NOTIF_BATTERY_ID, new Intent(context, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        int icon = event.type == AlertType.CHARGE_TARGET_REACHED
                ? R.drawable.ic_battery_charging : R.drawable.ic_battery;
        // Tagged by phone, so an alert for one doesn't replace another's.
        nm.notify(address, NOTIF_BATTERY_ID, new Notification.Builder(context, CHANNEL_ALERTS)
                .setSmallIcon(icon)
                .setContentTitle(event.title)
                .setContentText(event.body)
                .setContentIntent(openApp)
                .setAutoCancel(true)
                .build());
        return true;
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
