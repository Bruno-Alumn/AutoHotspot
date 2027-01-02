// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Turns one phone's hotspot off after a chosen time. Only one timer exists at a time; a new one
 * replaces it. Uses an AlarmManager wakeup alarm alongside an in-process timer so Doze and deep
 * sleep do not pause the countdown past {@link #STALE_AFTER_MS}.
 */
public final class HotspotSleepTimer {
    static final int[] PRESET_MINUTES = new int[] {15, 30, 60, 90};
    /** After a restart, a timer missed by this much or more is dropped instead of sent late. */
    static final long STALE_AFTER_MS = 5L * 60_000L;
    /**
     * Android may hold an inexact alarm back for up to an hour. Within one run of the phone, a
     * turn-off that late is still what the user asked for, and dropping it would leave the
     * hotspot on.
     */
    static final long LATE_ALARM_MS = 60L * 60_000L;
    static final long STALE = -1L;
    /** How late the last alarm of a timer may be by Android's own rules. */
    static final long MAX_ALARM_SLACK_MS = 4L * 60_000L;
    /** Within the 60 s a background broadcast gets, and longer than any one command takes. */
    static final long BROADCAST_DEADLINE_MS = 45_000L;

    private static final String ACTION_SLEEP_ALARM =
            "io.github.brunoalumn.autohotspot.action.SLEEP_TIMER_ALARM";
    private static final int ALARM_REQUEST_CODE = 1091;
    private static final String PREFS = "autohotspot_sleep_timer";
    private static final String KEY_ADDRESS = "peerAddress";
    private static final String KEY_NAME = "peerName";
    /** The end by the wall clock, which is all that is left of it after a restart. */
    private static final String KEY_FIRE_AT = "fireAtMs";
    /** The end by {@link Clock#elapsedMs}, and the run of the phone in which that holds. */
    private static final String KEY_END_ELAPSED = "endElapsedMs";
    private static final String KEY_BOOT = "bootCount";
    private static final long MINUTE_MS = 60_000L;
    static final long MAX_DELAY_MS = PRESET_MINUTES[PRESET_MINUTES.length - 1] * MINUTE_MS;

    /** Keeps a broadcast receiver alive until an asynchronous turn-off completes or times out. */
    static Runnable holdBroadcast(BroadcastReceiver.PendingResult pending) {
        if (pending == null) return () -> {};
        Handler main = new Handler(Looper.getMainLooper());
        Runnable[] finishRef = new Runnable[1];
        Runnable finish = PeerRelayClient.once(() -> {
            main.removeCallbacks(finishRef[0]);
            pending.finish();
        });
        finishRef[0] = finish;
        main.postDelayed(finish, BROADCAST_DEADLINE_MS);
        return finish;
    }

    /** Receives the Doze-safe wakeup alarm and fires the pending turn-off with goAsync(). */
    public static final class AlarmReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !ACTION_SLEEP_ALARM.equals(intent.getAction())) return;
            Context app = context.getApplicationContext();
            Runnable finish = holdBroadcast(goAsync());
            PeerRelayClient.execute(() -> onAlarm(app, finish));
        }
    }

    /** Turns the hotspot off, or sets the next alarm when this was one on the way to the end. */
    static void onAlarm(Context app, Runnable finish) {
        HotspotPeerStore.Peer peer;
        int armed;
        synchronized (HotspotSleepTimer.class) {
            SharedPreferences p = prefs(app);
            String address = p.getString(KEY_ADDRESS, "");
            if (address.isEmpty() || p.getLong(KEY_FIRE_AT, 0L) <= 0L) {
                finish.run();
                return;
            }
            long delayMs = delayMs(leftMs(app, clock.wallMs()), 0L, LATE_ALARM_MS);
            if (delayMs == STALE) {
                cancel(app);
                finish.run();
                return;
            }
            if (delayMs > 0L) {
                // One of the alarms on the way to the end, see alarmDelayMs().
                rearm(app, delayMs, PeerSession::onSleepTimerFired);
                finish.run();
                return;
            }
            peer = new HotspotPeerStore.Peer(p.getString(KEY_NAME, address), address, "", "");
            armed = generation;
        }
        fire(app, peer, armed, PeerSession::onSleepTimerFired, finish);
    }

    /** The phone's clocks, which only a test replaces. */
    interface Clock {
        long wallMs();

        /** Since the phone started, sleep included. Nobody can set it. */
        long elapsedMs();

        /** Changes with every restart of the phone; negative when unknown. */
        int bootCount(Context context);
    }

    static final Clock SYSTEM_CLOCK = new Clock() {
        @Override
        public long wallMs() {
            return System.currentTimeMillis();
        }

        @Override
        public long elapsedMs() {
            return SystemClock.elapsedRealtime();
        }

        @Override
        public int bootCount(Context context) {
            return Settings.Global.getInt(context.getContentResolver(),
                    Settings.Global.BOOT_COUNT, -1);
        }
    };

    static volatile Clock clock = SYSTEM_CLOCK;

    /** How the turn-off command is sent, which only a test replaces. */
    interface Sender {
        void sendOff(Context app, HotspotPeerStore.Peer peer, Listener listener,
                     Runnable onComplete);
    }

    static final Sender SYSTEM_SENDER = (app, peer, listener, onComplete) ->
            HotspotClient.sendCommand(app, peer, HotspotProtocol.CMD_OFF, (ok, message) -> {
                try {
                    if (ok) PeerSession.onTurnedOff(app, peer.btAddress);
                    if (listener != null) listener.onSleepTimerFired(peer, ok, message);
                } finally {
                    if (onComplete != null) onComplete.run();
                }
            });

    static volatile Sender sender = SYSTEM_SENDER;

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
                .apply();
        saveEnd(app, delayMs);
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
        cancelAlarm(context);
        prefs(context).edit().clear().apply();
    }

    /**
     * Picks a saved timer up again after a restart, or sets a running one again and
     * hands it the new listener. Safe to call on every resume.
     */
    static void restoreIfPending(Context context, Listener listener) {
        restoreIfPending(context, listener, null);
    }

    /**
     * Picks a saved timer up again after a restart or resume. When called from a
     * {@link BroadcastReceiver} and the timer is already due, invokes {@code acquireHold}
     * synchronously before firing so Android keeps a receiver-only process alive until the
     * turn-off finishes.
     */
    static void restoreIfPending(Context context, Listener listener,
                                 Supplier<Runnable> acquireHold) {
        Context app = context.getApplicationContext();
        HotspotPeerStore.Peer duePeer;
        int armed;
        Runnable onComplete = null;
        synchronized (HotspotSleepTimer.class) {
            SharedPreferences prefs = prefs(app);
            String address = prefs.getString(KEY_ADDRESS, "");
            if (address.isEmpty() || prefs.getLong(KEY_FIRE_AT, 0L) <= 0L) return;
            // A timer still armed in this process only waits for a late alarm. Either way one that
            // slept through the night is dropped.
            long delayMs = delayMs(leftMs(app, clock.wallMs()), 0L,
                    pending != null && sameBoot(app) ? LATE_ALARM_MS : STALE_AFTER_MS);
            if (delayMs == STALE) {
                cancel(app);
                return;
            }
            if (delayMs > 0L) {
                rearm(app, delayMs, listener);
                return;
            }
            // Due now: fire immediately with the broadcast hold rather than scheduling a task
            // after onReceive() returns, when Android may freeze a receiver-only process.
            disarm();
            armed = generation;
            duePeer = new HotspotPeerStore.Peer(
                    prefs.getString(KEY_NAME, address), address, "", "");
            if (acquireHold != null) onComplete = acquireHold.get();
        }
        fire(app, duePeer, armed, listener, onComplete);
    }

    /** Arms the saved timer again. Class lock held. */
    private static void rearm(Context app, long delayMs, Listener listener) {
        SharedPreferences prefs = prefs(app);
        // The wall clock may have been changed since, and a restart leaves nothing else to go by.
        saveEnd(app, delayMs);
        // Turning off needs only the address and name.
        String address = prefs.getString(KEY_ADDRESS, "");
        arm(app, new HotspotPeerStore.Peer(prefs.getString(KEY_NAME, address), address, "", ""),
                delayMs, listener);
    }

    private static void saveEnd(Context app, long delayMs) {
        int boot = bootCount(app);
        SharedPreferences.Editor edit = prefs(app).edit()
                .putLong(KEY_FIRE_AT, clock.wallMs() + delayMs)
                .putInt(KEY_BOOT, boot);
        if (boot >= 0) edit.putLong(KEY_END_ELAPSED, clock.elapsedMs() + delayMs);
        edit.apply();
    }

    private static boolean sameBoot(Context context) {
        int boot = prefs(context).getInt(KEY_BOOT, -1);
        return boot >= 0 && boot == bootCount(context);
    }

    /**
     * Time until the saved end, negative once it has passed. Within one run of the phone this
     * doesn't go by the wall clock: setting that back would keep the hotspot on for longer, and
     * setting it forward would drop the timer as one that was missed.
     */
    private static long leftMs(Context context, long wallNowMs) {
        SharedPreferences prefs = prefs(context);
        if (sameBoot(context)) {
            return prefs.getLong(KEY_END_ELAPSED, 0L) - clock.elapsedMs();
        }
        return prefs.getLong(KEY_FIRE_AT, 0L) - wallNowMs;
    }

    private static int bootCount(Context context) {
        try {
            return clock.bootCount(context);
        } catch (RuntimeException e) {
            return -1;
        }
    }

    /** Milliseconds until this phone's hotspot is turned off, or 0 without a timer for it. */
    static long getActiveTimerForPeer(Context context, String btAddress, long nowMs) {
        if (btAddress == null || btAddress.trim().isEmpty()) return 0L;
        SharedPreferences prefs = prefs(context);
        if (!btAddress.trim().equalsIgnoreCase(prefs.getString(KEY_ADDRESS, ""))) return 0L;
        return remainingMs(leftMs(context, nowMs), 0L);
    }

    // ── Pure helpers ──

    static int clampMinutes(int minutes) {
        int min = PRESET_MINUTES[0];
        int max = PRESET_MINUTES[PRESET_MINUTES.length - 1];
        return Math.max(min, Math.min(max, minutes));
    }

    static long remainingMs(long fireAtMs, long nowMs) {
        return Math.min(MAX_DELAY_MS, Math.max(0L, fireAtMs - nowMs));
    }

    /** Delay for a timer found after a restart: 0 when slightly overdue, STALE when too late. */
    static long restoreDelayMs(long fireAtMs, long nowMs) {
        return delayMs(fireAtMs, nowMs, STALE_AFTER_MS);
    }

    /** Delay until the end, 0 when overdue by less than {@code staleAfterMs}, STALE beyond it. */
    static long delayMs(long fireAtMs, long nowMs, long staleAfterMs) {
        return nowMs - fireAtMs >= staleAfterMs ? STALE : remainingMs(fireAtMs, nowMs);
    }

    /**
     * When to ask for the next alarm. Android may deliver an inexact one late by three quarters of
     * the wait, which is 45 minutes for an hour. So a long wait is split: 4/7 of it, plus three
     * quarters of that, is at most the whole. The wake-up that finds the timer not yet due asks
     * again, until the rest is short enough for the slack not to matter.
     */
    static long alarmDelayMs(long delayMs) {
        long wait = Math.max(0L, delayMs);
        return wait * 3L / 4L <= MAX_ALARM_SLACK_MS ? wait : wait * 4L / 7L;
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

    /** {@link #formatRemaining} in words for TalkBack, which can't tell minutes from metres. */
    static String spokenRemaining(long remainingMs) {
        if (remainingMs <= 0L) return "";
        if (remainingMs < MINUTE_MS) return "Off in less than a minute";
        long total = (remainingMs + MINUTE_MS / 2L) / MINUTE_MS;
        long hours = total / 60L;
        long minutes = total % 60L;
        String h = hours == 0L ? "" : hours == 1L ? " 1 hour" : " " + hours + " hours";
        String m = minutes == 0L ? "" : minutes == 1L ? " 1 minute" : " " + minutes + " minutes";
        return "Off in" + h + m;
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
        pending = executor.schedule(() -> fire(app, peer, armed, listener, null),
                delayMs, TimeUnit.MILLISECONDS);
        scheduleAlarm(app, delayMs);
    }

    private static void scheduleAlarm(Context app, long delayMs) {
        try {
            AlarmManager am = app.getSystemService(AlarmManager.class);
            if (am == null) return;
            PendingIntent pi = alarmIntent(app, PendingIntent.FLAG_UPDATE_CURRENT);
            if (pi != null) {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        SystemClock.elapsedRealtime() + alarmDelayMs(delayMs), pi);
            }
        } catch (RuntimeException ignored) {}
    }

    private static void cancelAlarm(Context context) {
        try {
            Context app = context.getApplicationContext();
            if (app == null) return;
            AlarmManager am = app.getSystemService(AlarmManager.class);
            if (am == null) return;
            PendingIntent pi = alarmIntent(app, PendingIntent.FLAG_NO_CREATE);
            if (pi != null) {
                am.cancel(pi);
                pi.cancel();
            }
        } catch (RuntimeException ignored) {}
    }

    private static PendingIntent alarmIntent(Context app, int flags) {
        Intent i = new Intent(app, AlarmReceiver.class).setAction(ACTION_SLEEP_ALARM);
        return PendingIntent.getBroadcast(app, ALARM_REQUEST_CODE, i,
                flags | PendingIntent.FLAG_IMMUTABLE);
    }

    private static void disarm() {
        generation++;
        if (pending != null) pending.cancel(false);
        pending = null;
    }

    private static void fire(Context app, HotspotPeerStore.Peer peer, int armed, Listener listener,
                             Runnable onComplete) {
        synchronized (HotspotSleepTimer.class) {
            if (armed != generation) {
                if (onComplete != null) onComplete.run();
                return;
            }
            boolean stale = prefs(app).getLong(KEY_FIRE_AT, 0L) > 0L
                    && delayMs(leftMs(app, clock.wallMs()), 0L, LATE_ALARM_MS) == STALE;
            cancel(app);
            if (stale) {
                if (onComplete != null) onComplete.run();
                return;
            }
        }
        // HotspotClient reports back on the main thread.
        try {
            sender.sendOff(app, peer, listener, onComplete);
        } catch (RuntimeException e) {
            if (onComplete != null) onComplete.run();
            throw e;
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
