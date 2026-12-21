// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Stops the ring when its notification is tapped, dismissed, or "Stop ringing" is pressed. */
public final class StopRingReceiver extends BroadcastReceiver {
    static final String ACTION_STOP_RING = "io.github.brunoalumn.autohotspot.action.STOP_RING";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION_STOP_RING.equals(intent.getAction())) return;
        PhoneRinger.stopRinging(context);
    }
}
