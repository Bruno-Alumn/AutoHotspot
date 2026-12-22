// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.telephony.TelephonyManager;

/** Hears this phone's calls ring and end while "Share calls &amp; texts" is on. */
public final class CallStateReceiver extends BroadcastReceiver {
    @Override
    @SuppressWarnings("deprecation")
    public void onReceive(Context context, Intent intent) {
        if (intent == null
                || !TelephonyManager.ACTION_PHONE_STATE_CHANGED.equals(intent.getAction())
                || !CallRelayManager.sharesFromThisPhone(context)) return;
        String number = null;
        if (intent.hasExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)) {
            number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER);
            if (number == null) number = ""; // Announced, but hidden by the caller.
        }
        CallRelayManager.onPhoneState(context, intent.getStringExtra(TelephonyManager.EXTRA_STATE),
                number, goAsync()::finish);
    }
}
