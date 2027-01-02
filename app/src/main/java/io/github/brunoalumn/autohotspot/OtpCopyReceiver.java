// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.PersistableBundle;
import android.widget.Toast;

/** Handles "Copy 123456" on a code by itself or on a relayed text that contains one. */
public final class OtpCopyReceiver extends BroadcastReceiver {
    static final String ACTION_COPY_OTP = "io.github.brunoalumn.autohotspot.action.COPY_OTP";
    static final String EXTRA_CODE = "otp_code";
    static final String EXTRA_CANCEL_OTP = "cancel_otp";

    /** ClipDescription.EXTRA_IS_SENSITIVE, which needs API 33. Older versions ignore it. */
    private static final String EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE";

    static PendingIntent copyIntent(Context context, String code) {
        return copyIntent(context, code, true);
    }

    static PendingIntent copyIntent(Context context, String code, boolean cancelOtp) {
        // The code and target kind are part of the identity: several texts can be on screen at once.
        return PendingIntent.getBroadcast(context, OtpForwarder.NOTIF_OTP_ID,
                new Intent(context, OtpCopyReceiver.class)
                        .setAction(ACTION_COPY_OTP)
                        .setIdentifier(code + "|" + cancelOtp)
                        .putExtra(EXTRA_CODE, code)
                        .putExtra(EXTRA_CANCEL_OTP, cancelOtp),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION_COPY_OTP.equals(intent.getAction())) return;
        String code = intent.getStringExtra(EXTRA_CODE);
        ClipboardManager clipboard = context.getSystemService(ClipboardManager.class);
        if (code == null || code.isEmpty() || clipboard == null) return;

        ClipData clip = ClipData.newPlainText("Code", code);
        PersistableBundle extras = new PersistableBundle();
        extras.putBoolean(EXTRA_IS_SENSITIVE, true);
        clip.getDescription().setExtras(extras);
        clipboard.setPrimaryClip(clip);

        if (intent.getBooleanExtra(EXTRA_CANCEL_OTP, true)) {
            OtpForwarder.cancelOtpNotification(context);
        }
        // Android 13+ already shows its own masked clipboard confirmation; on older versions show
        // a generic confirmation without echoing the secret digits on screen.
        if (Build.VERSION.SDK_INT < 33) {
            Toast.makeText(context.getApplicationContext(), "Code copied",
                    Toast.LENGTH_SHORT).show();
        }
    }
}
