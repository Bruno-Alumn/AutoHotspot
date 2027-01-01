// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.service.quicksettings.TileService;
import java.util.List;
import java.util.Locale;

/** What a tap on the Quick Settings tile does: open the picker, or wake the best phone at once. */
final class TileActionMode {
    static final String MODE_PICKER = "picker";
    static final String MODE_SMART_WAKE = "smart_wake";

    private static final String PREFS = "autohotspot_tile_mode";
    private static final String KEY_MODE = "mode";
    private static final String CHANNEL_FEEDBACK = "tile_feedback";
    private static final int NOTIF_FEEDBACK_ID = 1009;
    private static final long RESULT_TIMEOUT_MS = 5_000L;
    /**
     * Outlasts the slowest wake (status window, a busy link, then the 20 s socket timeout). The
     * result normally replaces it; this only clears it if the process dies first.
     */
    private static final long SEARCH_TIMEOUT_MS = 45_000L;

    private TileActionMode() {}

    // ── Pure helpers ──

    /** Anything unknown falls back to the picker, which never wakes a phone by itself. */
    static String normalizeMode(String raw) {
        if (raw == null) return MODE_PICKER;
        return MODE_SMART_WAKE.equals(raw.trim().toLowerCase(Locale.ROOT))
                ? MODE_SMART_WAKE : MODE_PICKER;
    }

    static String labelForMode(String mode) {
        return MODE_SMART_WAKE.equals(normalizeMode(mode)) ? "Instant Smart-Wake" : "Open picker";
    }

    static String descriptionForMode(String mode) {
        return MODE_SMART_WAKE.equals(normalizeMode(mode))
                ? "Tap the tile to wake the best phone right away"
                : "Tap the tile to choose which phone to wake";
    }

    // ── Preference ──

    static String getMode(Context context) {
        return normalizeMode(prefs(context).getString(KEY_MODE, MODE_PICKER));
    }

    static void setMode(Context context, String mode) {
        prefs(context).edit().putString(KEY_MODE, normalizeMode(mode)).apply();
    }

    static boolean isInstantSmartWake(Context context) {
        return MODE_SMART_WAKE.equals(getMode(context));
    }

    // ── Tile tap ──

    /**
     * Wakes the best phone without opening any UI. Call on the main thread; {@code onTileUpdate}
     * runs there too, once the wake has succeeded or failed.
     *
     * @return false when no phones are saved, so the caller should open the picker instead
     */
    static boolean handleInstantSmartWake(Context context, Runnable onTileUpdate) {
        Context app = context.getApplicationContext();
        List<HotspotPeerStore.Peer> peers = HotspotPeerStore.loadPeers(app);
        if (peers.isEmpty()) return false;

        boolean started = SmartHostPicker.pickAndWake(app, peers, (best, ok, message) -> {
            if (ok && best != null) {
                PeerSession.onWakeAccepted(app, best.peer);
                notifyFeedback(app, "Wake sent · " + best.reason, RESULT_TIMEOUT_MS);
            } else {
                notifyFeedback(app, message == null || message.isEmpty()
                        ? "Couldn't wake a phone" : message, RESULT_TIMEOUT_MS);
            }
            if (onTileUpdate != null) onTileUpdate.run();
            try {
                TileService.requestListeningState(app,
                        new ComponentName(app, AutoHotspotTileService.class));
            } catch (RuntimeException ignored) {}
        });
        // The result is posted to this thread, so it always lands after this notification.
        if (started) {
            notifyFeedback(app, "Finding best phone…", SEARCH_TIMEOUT_MS);
        } else {
            notifyFeedback(app, "Already finding a phone…", RESULT_TIMEOUT_MS);
        }
        return true;
    }

    private static void notifyFeedback(Context app, String text, long timeoutMs) {
        NotificationManager nm = app.getSystemService(NotificationManager.class);
        if (nm == null || !nm.areNotificationsEnabled()) return;
        nm.createNotificationChannel(new NotificationChannel(
                CHANNEL_FEEDBACK, "Quick Settings tile", NotificationManager.IMPORTANCE_LOW));
        PendingIntent openApp = PendingIntent.getActivity(
                app, NOTIF_FEEDBACK_ID, new Intent(app, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        nm.notify(NOTIF_FEEDBACK_ID, new Notification.Builder(app, CHANNEL_FEEDBACK)
                .setSmallIcon(R.drawable.ic_hotspot_tile)
                .setContentTitle("Auto Hotspot")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(openApp)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setTimeoutAfter(timeoutMs)
                .build());
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
