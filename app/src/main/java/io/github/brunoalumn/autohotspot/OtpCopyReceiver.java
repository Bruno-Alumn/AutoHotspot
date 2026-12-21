// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.os.PersistableBundle;
import android.widget.Toast;

/** Handles "Copy 123456" on the notification posted by {@link OtpForwarder}. */
public final class OtpCopyReceiver extends BroadcastReceiver {
    static final String ACTION_COPY_OTP = "io.github.brunoalumn.autohotspot.action.COPY_OTP";
    static final String EXTRA_CODE = "otp_code";

    /** ClipDescription.EXTRA_IS_SENSITIVE, which needs API 33. Older versions ignore it. */
    private static final String EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE";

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

        OtpForwarder.cancelOtpNotification(context);
        Toast.makeText(context.getApplicationContext(), "Copied " + code, Toast.LENGTH_SHORT).show();
    }
}
