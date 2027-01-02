// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.Bundle;

/** Sends a reply typed into a notification through the phone the text or call came to. */
public final class SmsReplyReceiver extends BroadcastReceiver {
    static final String ACTION_REPLY = "io.github.brunoalumn.autohotspot.action.SMS_REPLY";
    static final String KEY_REPLY = "reply_text";
    static final String KIND_SMS = "sms";
    static final String KIND_MISSED_CALL = "missed_call";

    private static final String EXTRA_KIND = "kind";
    private static final String EXTRA_NUM = "num";
    private static final String EXTRA_NAME = "name";
    private static final String EXTRA_HOST = "host";
    private static final String EXTRA_HOST_MAC = "host_mac";

    static PendingIntent replyIntent(Context context, String num, String name, String host,
                                     String hostMac, String kind) {
        Intent i = new Intent(context, SmsReplyReceiver.class)
                .setAction(ACTION_REPLY)
                .setIdentifier(kind + "|" + hostMac + "|" + num)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra(EXTRA_KIND, kind)
                .putExtra(EXTRA_NUM, num)
                .putExtra(EXTRA_NAME, name)
                .putExtra(EXTRA_HOST, host)
                .putExtra(EXTRA_HOST_MAC, hostMac);
        // Mutable, because Android writes the typed text into it. It names this class, so
        // nothing else can receive it.
        return PendingIntent.getBroadcast(context, SmsRelayManager.NOTIF_SMS_BASE_ID,
                i, PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    static Notification.Action replyAction(Context context, String label, String num, String name,
                                           String host, String hostMac, String kind) {
        return new Notification.Action.Builder(
                Icon.createWithResource(context, R.drawable.ic_edit), label,
                replyIntent(context, num, name, host, hostMac, kind))
                .addRemoteInput(new RemoteInput.Builder(KEY_REPLY)
                        .setLabel("Reply via " + host).build())
                .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
                .setAuthenticationRequired(true)
                .build();
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION_REPLY.equals(intent.getAction())) return;
        String num = extra(intent, EXTRA_NUM);
        String name = extra(intent, EXTRA_NAME);
        String host = extra(intent, EXTRA_HOST);
        String mac = extra(intent, EXTRA_HOST_MAC);
        boolean missedCall = KIND_MISSED_CALL.equals(extra(intent, EXTRA_KIND));
        Bundle typed = RemoteInput.getResultsFromIntent(intent);
        CharSequence reply = typed == null ? null : typed.getCharSequence(KEY_REPLY);
        String text = reply == null ? "" : reply.toString().trim();
        Context app = context.getApplicationContext();

        PeerRelayClient.runWithin(PeerRelayClient.PUSH_BUDGET_MS, () -> {
            String error;
            if (text.isEmpty()) {
                error = "Nothing to send";
            } else if (text.length() > SmsRelayManager.MAX_REPLY) {
                error = "Too long for a text";
            } else {
                PeerRelayClient.Result r = PeerRelayClient.exchange(app, mac,
                        SmsRelayManager.formatSend(new SmsRelayManager.OutgoingSms(
                                WifiCrypto.newId(), num, text, "")),
                        true, PeerRelayClient.ACTION_BUDGET_MS);
                error = r.isOk() ? null : SmsRelayManager.describeError(host, r.reply);
            }
            if (missedCall) {
                CallRelayManager.postMissed(app, new CallRelayManager.CallEvent("", true, num, name,
                                host, mac, System.currentTimeMillis()),
                        error == null ? "Sent via " + host : "Not sent. " + error);
            } else {
                SmsRelayManager.onReplied(app, num, name, host, mac, text, error);
            }
        }, goAsync()::finish);
    }

    private static String extra(Intent intent, String key) {
        String value = intent.getStringExtra(key);
        return value == null ? "" : value;
    }
}
