// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Turns one phone's hotspot off after a chosen time. Only one timer exists at a time; a new one
 * replaces it. The countdown lives in this process and pauses while the phone is in deep sleep, so
 * call {@link #restoreIfPending} whenever the app comes to the front to catch up with the clock.
 */
final class HotspotSleepTimer {
    static final int[] PRESET_MINUTES = new int[] {15, 30, 60, 90};
    /** After a restart, a timer missed by this much or more is dropped instead of sent late. */
    static final long STALE_AFTER_MS = 5L * 60_000L;
    static final long STALE = -1L;

    private static final String PREFS = "autohotspot_sleep_timer";
    private static final String KEY_ADDRESS = "peerAddress";
    private static final String KEY_NAME = "peerName";
    private static final String KEY_FIRE_AT = "fireAtMs";
    private static final long MINUTE_MS = 60_000L;

    interface Listener {
        /** Called on the main thread once the host answered or couldn't be reached. */
        void onSleepTimerFired(HotspotPeerStore.Peer peer, boolean ok, String message);
    }

    // Guarded by the class lock.
    private static ScheduledThreadPoolExecutor executor;
    private static ScheduledFuture<?> pending;
    /** Tells a task that already started running that it was cancelled or replaced. */
    private static int generation;

    private HotspotSleepTimer() {}

    /** Replaces any earlier timer. The listener is held until it ends, so don't pass an Activity. */
    static synchronized void schedule(Context context, HotspotPeerStore.Peer peer, int minutes,
                                      Listener listener) {
        Context app = context.getApplicationContext();
        cancel(app);
        if (peer == null || peer.btAddress.isEmpty()) return;
        long delayMs = clampMinutes(minutes) * MINUTE_MS;
        prefs(app).edit()
                .putString(KEY_ADDRESS, peer.btAddress)
                .putString(KEY_NAME, peer.name)
                .putLong(KEY_FIRE_AT, System.currentTimeMillis() + delayMs)
                .apply();
        arm(app, peer, delayMs, listener);
    }

    /** Cancels the timer only if it belongs to this phone. */
    static synchronized void cancelFor(Context context, String btAddress) {
        if (btAddress != null
                && btAddress.trim().equalsIgnoreCase(prefs(context).getString(KEY_ADDRESS, ""))) {
            cancel(context);
        }
    }

    static synchronized void cancel(Context context) {
        disarm();
        prefs(context).edit().clear().apply();
    }

    /**
     * Picks a saved timer up again after a restart, or realigns a running one with the clock and
     * hands it the new listener. Safe to call on every resume.
     */
    static synchronized void restoreIfPending(Context context, Listener listener) {
        Context app = context.getApplicationContext();
        SharedPreferences prefs = prefs(app);
        String address = prefs.getString(KEY_ADDRESS, "");
        long fireAtMs = prefs.getLong(KEY_FIRE_AT, 0L);
        if (address.isEmpty() || fireAtMs <= 0L) return;
        long nowMs = System.currentTimeMillis();
        // Even an in-process timer can pause across overnight Doze; drop it if stale.
        long delayMs = restoreDelayMs(fireAtMs, nowMs);
        if (delayMs == STALE) {
            cancel(app);
            return;
        }
        // Turning off needs only the address and name.
        arm(app, new HotspotPeerStore.Peer(prefs.getString(KEY_NAME, address), address, "", ""),
                delayMs, listener);
    }

    /** Milliseconds until this phone's hotspot is turned off, or 0 without a timer for it. */
    static long getActiveTimerForPeer(Context context, String btAddress, long nowMs) {
        if (btAddress == null || btAddress.trim().isEmpty()) return 0L;
        SharedPreferences prefs = prefs(context);
        if (!btAddress.trim().equalsIgnoreCase(prefs.getString(KEY_ADDRESS, ""))) return 0L;
        return remainingMs(prefs.getLong(KEY_FIRE_AT, 0L), nowMs);
    }

    // ── Pure helpers ──

    static int clampMinutes(int minutes) {
        int min = PRESET_MINUTES[0];
        int max = PRESET_MINUTES[PRESET_MINUTES.length - 1];
        return Math.max(min, Math.min(max, minutes));
    }

    static long remainingMs(long fireAtMs, long nowMs) {
        return Math.max(0L, fireAtMs - nowMs);
    }

    /** Delay for a timer found after a restart: 0 when slightly overdue, STALE when too late. */
    static long restoreDelayMs(long fireAtMs, long nowMs) {
        return nowMs - fireAtMs >= STALE_AFTER_MS ? STALE : remainingMs(fireAtMs, nowMs);
    }

    /** Rounded to the nearest minute, so a timer just set to 15 minutes reads 15m and not 14m. */
    static String formatRemaining(long remainingMs) {
        if (remainingMs <= 0L) return "";
        if (remainingMs < MINUTE_MS) return "Off in <1m";
        long total = (remainingMs + MINUTE_MS / 2L) / MINUTE_MS;
        long hours = total / 60L;
        long minutes = total % 60L;
        if (hours == 0L) return "Off in " + minutes + "m";
        if (minutes == 0L) return "Off in " + hours + "h";
        return "Off in " + hours + "h " + minutes + "m";
    }

    // ── Scheduling (class lock held) ──

    private static void arm(Context app, HotspotPeerStore.Peer peer, long delayMs, Listener listener) {
        disarm();
        if (executor == null) {
            executor = new ScheduledThreadPoolExecutor(1, r -> {
                Thread t = new Thread(r, "HotspotSleepTimer");
                t.setDaemon(true);
                return t;
            });
            executor.setRemoveOnCancelPolicy(true);
        }
        int armed = generation;
        pending = executor.schedule(() -> fire(app, peer, armed, listener),
                delayMs, TimeUnit.MILLISECONDS);
    }

    private static void disarm() {
        generation++;
        if (pending != null) pending.cancel(false);
        pending = null;
    }

    private static void fire(Context app, HotspotPeerStore.Peer peer, int armed, Listener listener) {
        synchronized (HotspotSleepTimer.class) {
            if (armed != generation) return;
            long fireAtMs = prefs(app).getLong(KEY_FIRE_AT, 0L);
            cancel(app);
            if (fireAtMs > 0L && restoreDelayMs(fireAtMs, System.currentTimeMillis()) == STALE) {
                return;
            }
        }
        // HotspotClient reports back on the main thread.
        HotspotClient.sendCommand(app, peer, HotspotProtocol.CMD_OFF, (ok, message) -> {
            if (ok) PeerSession.onTurnedOff(app, peer.btAddress);
            if (listener != null) listener.onSleepTimerFired(peer, ok, message);
        });
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
