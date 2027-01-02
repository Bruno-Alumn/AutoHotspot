// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import java.util.Locale;
import java.util.function.IntFunction;

/**
 * Makes this phone ring when a paired phone asks where it is. Plays on the alarm stream, so it is
 * heard on silent and vibrate, and stops by itself after a few seconds.
 */
final class PhoneRinger {
    static final String CMD_RING = "RING";
    static final String RESP_OK_RING = "OK:" + CMD_RING;

    static final long MAX_RING_DURATION_MS = 15_000L;
    static final long MIN_CLAMP_MS = 3_000L;
    static final long MAX_CLAMP_MS = 30_000L;
    static final int MAX_NAME_CODE_POINTS = 40;
    static final String FALLBACK_NAME = "a paired phone";

    private static final String TAG = "AutoHotspotRing";
    private static final String CHANNEL_FIND_PHONE = "find_phone";
    private static final int NOTIF_RING_ID = 1007;
    /** Clears the notification if the process dies before the auto-stop runs. */
    private static final long NOTIF_TIMEOUT_MARGIN_MS = 2_000L;

    // Guarded by PhoneRinger.class. The handler is created on first use so that the pure helpers
    // can be tested on a plain JVM.
    private static Handler handler;
    private static Ringtone ringtone;
    private static Runnable autoStop;

    private PhoneRinger() {}

    /** Starts ringing, or restarts the countdown if the phone is already ringing. */
    static synchronized void startRinging(Context context, String requesterName) {
        Context app = context.getApplicationContext();
        silence();
        long durationMs = clampDurationMs(MAX_RING_DURATION_MS);
        ringtone = playFirstAvailable(app);
        autoStop = () -> stopRinging(app);
        mainHandler().postDelayed(autoStop, durationMs);
        try {
            postNotification(app, sanitizeRequesterName(requesterName), durationMs);
        } catch (RuntimeException e) {
            Log.w(TAG, "Ring notification not shown", e);
        }
    }

    static synchronized void stopRinging(Context context) {
        silence();
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(NOTIF_RING_ID);
    }

    static boolean isRingCommand(String raw) {
        return raw != null && CMD_RING.equals(raw.trim().toUpperCase(Locale.US));
    }

    /** Zero or less means "not specified" and gives the default. */
    static long clampDurationMs(long requestedMs) {
        if (requestedMs <= 0L) return MAX_RING_DURATION_MS;
        return Math.max(MIN_CLAMP_MS, Math.min(MAX_CLAMP_MS, requestedMs));
    }

    /** The name is chosen by the other phone, so keep it to one short line of visible text. */
    static String sanitizeRequesterName(String raw) {
        if (raw == null) return FALLBACK_NAME;
        String name = raw
                .replaceAll("[\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069]", "")
                .replaceAll("[\\p{Cntrl}\\s\\u0085\\u2028\\u2029]+", " ")
                .trim();
        if (name.isEmpty()) return FALLBACK_NAME;
        if (name.codePointCount(0, name.length()) <= MAX_NAME_CODE_POINTS) return name;
        return name.substring(0, name.offsetByCodePoints(0, MAX_NAME_CODE_POINTS - 1)).trim() + "…";
    }

    /** Call with the class lock held. */
    private static void silence() {
        if (autoStop != null) {
            mainHandler().removeCallbacks(autoStop);
            autoStop = null;
        }
        if (ringtone != null) {
            stopQuietly(ringtone);
            ringtone = null;
        }
    }

    private static Handler mainHandler() {
        if (handler == null) handler = new Handler(Looper.getMainLooper());
        return handler;
    }

    /** Abstraction over Android Ringtone so fallback logic is unit-testable on JVM. */
    interface RingtoneLike {
        void play();
        void stop();
    }

    /**
     * The alarm sound can be set to None; then use the ringtone. For one whose file was deleted,
     * Android itself plays a built-in sound.
     */
    private static Ringtone playFirstAvailable(Context app) {
        Ringtone[] chosen = {null};
        playFirstAvailable(type -> {
            // getDefaultUri() is a fixed alias that is never null, so look behind it for None.
            if (RingtoneManager.getActualDefaultRingtoneUri(app, type) == null) return null;
            Ringtone candidate = RingtoneManager.getRingtone(app, RingtoneManager.getDefaultUri(type));
            if (candidate == null) return null;
            candidate.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build());
            candidate.setLooping(true);
            candidate.setVolume(1f);
            return new RingtoneLike() {
                @Override
                public void play() {
                    candidate.play();
                    chosen[0] = candidate;
                }

                @Override
                public void stop() {
                    stopQuietly(candidate);
                }
            };
        });
        return chosen[0];
    }

    /**
     * Picks the first configured sound whose {@link RingtoneLike#play()} succeeds without throwing.
     * Note: Android's remote IRingtonePlayer starts playback asynchronously, so checking
     * {@code isPlaying()} synchronously right after {@code play()} would wrongly kill it.
     */
    static RingtoneLike playFirstAvailable(IntFunction<RingtoneLike> opener) {
        int[] types = {RingtoneManager.TYPE_ALARM, RingtoneManager.TYPE_RINGTONE};
        for (int type : types) {
            RingtoneLike candidate = null;
            try {
                candidate = opener.apply(type);
                if (candidate == null) continue;
                candidate.play();
                return candidate;
            } catch (RuntimeException e) {
                warn("Could not play default sound of type " + type, e);
            }
            if (candidate != null) {
                try {
                    candidate.stop();
                } catch (RuntimeException ignored) {}
            }
        }
        warn("No alarm sound or ringtone could be played", null);
        return null;
    }

    private static void warn(String msg, Throwable t) {
        try {
            if (t == null) Log.w(TAG, msg);
            else Log.w(TAG, msg, t);
        } catch (RuntimeException ignored) {}
    }

    private static void stopQuietly(Ringtone r) {
        try {
            r.stop();
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not stop ringtone", e);
        }
    }

    private static void postNotification(Context app, String requester, long durationMs) {
        NotificationManager nm = app.getSystemService(NotificationManager.class);
        if (nm == null) return;
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_FIND_PHONE, "Ring my phone", NotificationManager.IMPORTANCE_HIGH);
        // PhoneRinger plays the sound itself; a channel sound would play over it.
        channel.setSound(null, null);
        channel.enableVibration(true);
        nm.createNotificationChannel(channel);

        PendingIntent stop = PendingIntent.getBroadcast(app, NOTIF_RING_ID,
                new Intent(app, StopRingReceiver.class)
                        .setAction(StopRingReceiver.ACTION_STOP_RING),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        nm.notify(NOTIF_RING_ID, new Notification.Builder(app, CHANNEL_FIND_PHONE)
                .setSmallIcon(R.drawable.ic_phone)
                .setContentTitle("Ringing from " + requester)
                .setContentText("Tap to stop")
                .setCategory(Notification.CATEGORY_ALARM)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(stop)
                .setDeleteIntent(stop)
                .setTimeoutAfter(durationMs + NOTIF_TIMEOUT_MARGIN_MS)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(app, R.drawable.ic_phone),
                        "Stop ringing", stop).build())
                .build());
    }
}
