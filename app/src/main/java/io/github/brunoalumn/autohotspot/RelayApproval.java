// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import java.util.List;

/**
 * Asks once before a phone that synced by itself gets calls, texts or codes. The question is
 * answered in Settings, so it takes an unlocked phone.
 */
final class RelayApproval {
    private static final int NOTIF_ID = 1012;
    private static final String CHANNEL = "relay_approval";

    private RelayApproval() {}

    /** The next phone to ask about, or null when nothing is shared or everyone is settled. */
    static WifiPeerStore.Link next(Context context) {
        if (!CallRelayManager.isRelayEnabled(context)
                && !OtpForwarder.isOtpForwardEnabled(context)) return null;
        List<WifiPeerStore.Link> waiting = WifiPeerStore.awaitingApproval(context);
        return waiting.isEmpty() ? null : waiting.get(0);
    }

    static void askIfNeeded(Context context) {
        WifiPeerStore.Link link = next(context);
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (link == null || nm == null) return;
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "New phones asking to share",
                NotificationManager.IMPORTANCE_DEFAULT));
        nm.notify(NOTIF_ID, new Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_phone)
                .setContentTitle("Share calls, texts and codes with "
                        + WifiPeerStore.displayName(context, link.mac, link.name) + "?")
                .setContentText("Tap to choose. Nothing is shared until you do.")
                .setContentIntent(PendingIntent.getActivity(context, NOTIF_ID,
                        new Intent(context, SettingsActivity.class),
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .build());
    }

    static void cancel(Context context) {
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(NOTIF_ID);
    }
}
