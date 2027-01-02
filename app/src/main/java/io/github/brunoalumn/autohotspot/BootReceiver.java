// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public final class BootReceiver extends BroadcastReceiver {
    static boolean shouldRestoreTimer(String action) {
        return Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action);
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (!shouldRestoreTimer(action)) return;
        HotspotSleepTimer.restoreIfPending(context, PeerSession::onSleepTimerFired,
                () -> HotspotSleepTimer.holdBroadcast(goAsync()));
        if (HotspotHostService.shouldListen(context)
                && HotspotHostService.hasBluetoothConnect(context)) {
            try {
                HotspotHostService.start(context);
            } catch (Throwable ignored) {}
        }
    }
}
