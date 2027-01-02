// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.app.RemoteInput;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

/** Sends the buttons on an incoming call notification back to the phone that is ringing. */
public final class CallActionReceiver extends BroadcastReceiver {
    private static final String PREFIX = "io.github.brunoalumn.autohotspot.action.";
    static final String ACTION_ANSWER = PREFIX + "CALL_ANSWER";
    static final String ACTION_SPEAKER = PREFIX + "CALL_ANSWER_SPEAKER";
    static final String ACTION_DECLINE = PREFIX + "CALL_DECLINE";
    static final String ACTION_DECLINE_SMS = PREFIX + "CALL_DECLINE_SMS";
    /** A button of a test ring, which acts on no call. */
    static final String ACTION_TEST = PREFIX + "CALL_TEST";
    static final String EXTRA_CALL = "call";
    static final String EXTRA_BUTTON = "button";
    /** Matches ACTION_BUDGET_MS + margin; notification actions run without FLAG_RECEIVER_FOREGROUND. */
    static final long ACTION_BROADCAST_BUDGET_MS = PeerRelayClient.ACTION_BUDGET_MS + 1_000L;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        if (ACTION_TEST.equals(intent.getAction())) {
            toast(context.getApplicationContext(), CallRelayManager.onTestButton(context,
                    intent.getStringExtra(EXTRA_BUTTON)));
            return;
        }
        CallRelayManager.CallEvent call =
                CallRelayManager.parseRing(intent.getStringExtra(EXTRA_CALL));
        if (call == null || call.hostMac.isEmpty()) return;
        String action = String.valueOf(intent.getAction());
        String line;
        String text = "";
        switch (action) {
            case ACTION_ANSWER:
                line = CallRelayManager.formatAction(CallRelayManager.CMD_ANSWER, call.id);
                break;
            case ACTION_SPEAKER:
                line = CallRelayManager.formatAction(CallRelayManager.CMD_ANSWER_SPEAKER, call.id);
                break;
            case ACTION_DECLINE:
                line = CallRelayManager.formatAction(CallRelayManager.CMD_DECLINE, call.id);
                break;
            case ACTION_DECLINE_SMS:
                Bundle typed = RemoteInput.getResultsFromIntent(intent);
                CharSequence reply = typed == null ? null
                        : typed.getCharSequence(SmsReplyReceiver.KEY_REPLY);
                text = reply == null ? "" : reply.toString().trim();
                String textError = validateDeclineText(text);
                if (textError != null) {
                    // Only posting again takes the sending spinner away.
                    CallRelayManager.onActionFailed(context, call,
                            textError.isEmpty() ? null : textError, true);
                    if (!textError.isEmpty()) toast(context.getApplicationContext(), textError);
                    return;
                }
                line = SmsRelayManager.formatDeclineSms(new SmsRelayManager.OutgoingSms(
                        WifiCrypto.newId(), call.num, text, call.id));
                break;
            default:
                return;
        }
        Context app = context.getApplicationContext();
        String sent = text;
        PeerRelayClient.runWithin(ACTION_BROADCAST_BUDGET_MS,
                () -> send(app, call, line, sent), goAsync()::finish);
    }

    /** Null when valid, empty when blank (dismiss spinner silently), else user-facing error. */
    static String validateDeclineText(String trimmedText) {
        if (trimmedText == null || trimmedText.isEmpty()) return "";
        if (trimmedText.length() > SmsRelayManager.MAX_REPLY) return "Too long for a text";
        return null;
    }

    static boolean isStillRingingReply(String reply) {
        if (reply == null) return true;
        String trimmed = reply.trim();
        return CallRelayManager.ERR_NO_CALL_PERM.equals(trimmed)
                || CallRelayManager.ERR_CALL_FAILED.equals(trimmed)
                || CallRelayManager.ERR_BAD_REQUEST.equals(trimmed)
                || SmsRelayManager.ERR_NO_SMS_PERM.equals(trimmed);
    }

    private static void send(Context app, CallRelayManager.CallEvent call, String line, String text) {
        PeerRelayClient.Result r = PeerRelayClient.exchange(app, call.hostMac, line, true,
                PeerRelayClient.ACTION_BUDGET_MS);
        if (r.isOk()) {
            if (text.isEmpty()) CallRelayManager.cancelRing(app, call);
            else CallRelayManager.finishTyped(app, call, "Sent via " + call.host);
            return;
        }
        String reply = r.reply == null ? null : r.reply.trim();
        String error = SmsRelayManager.describeError(call.host, reply);
        if (isStillRingingReply(reply)) {
            CallRelayManager.onActionFailed(app, call, error, !text.isEmpty());
        } else {
            if (text.isEmpty()) {
                CallRelayManager.cancelRing(app, call);
            } else {
                CallRelayManager.finishTyped(app, call, error);
                // The call is over but the text never left, so leave a way to try again.
                CallRelayManager.postMissed(app, call, "Text not sent");
            }
        }
        toast(app, error);
    }

    private static void toast(Context app, String text) {
        new Handler(Looper.getMainLooper()).post(
                () -> Toast.makeText(app, text, Toast.LENGTH_LONG).show());
    }
}
