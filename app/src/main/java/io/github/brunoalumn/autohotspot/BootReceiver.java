// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public final class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (HotspotHostService.shouldListen(context)) {
            try {
                HotspotHostService.start(context);
            } catch (Throwable ignored) {}
        }
    }
}
