// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.TrafficStats;
import android.provider.Settings;
import java.util.Locale;

/**
 * Counts what this device has transferred since it last woke a phone's hotspot. The number is the
 * whole device's traffic on every network, because per-network totals would need usage access.
 */
final class SessionUsageTracker {
    static final long BYTES_PER_MB = 1024L * 1024L;
    static final long BYTES_PER_GB = 1024L * BYTES_PER_MB;
    static final long FAST_BURN_BYTES = 250L * BYTES_PER_MB;
    static final long FAST_BURN_WINDOW_MS = 30L * 60L * 1000L;
    static final long TOTAL_BURN_BYTES = 500L * BYTES_PER_MB;
    /** Leaving the hotspot's Wi-Fi isn't observed, so an unfinished session lapses after a day. */
    static final long MAX_SESSION_MS = 24L * 60L * 60L * 1000L;

    private static final String PREFS = "autohotspot_session";
    private static final String KEY_PEER_ADDRESS = "peerAddress";
    private static final String KEY_START_TIME_MS = "startTimeMs";
    private static final String KEY_START_TOTAL_BYTES = "startTotalBytes";
    private static final String KEY_BOOT_COUNT = "bootCount";

    static final class SessionStats {
        final long bytesUsed;
        final long durationMs;
        /** On Wi-Fi that Android treats as unlimited, so background backups and updates may run. */
        final boolean activeWifiUnmetered;
        final boolean highBurnRate;

        SessionStats(long bytesUsed, long durationMs, boolean activeWifiUnmetered,
                boolean highBurnRate) {
            this.bytesUsed = bytesUsed;
            this.durationMs = durationMs;
            this.activeWifiUnmetered = activeWifiUnmetered;
            this.highBurnRate = highBurnRate;
        }
    }

    private SessionUsageTracker() {}

    /** Starts counting from zero, unless this only repeats a wake sent in the last 10 minutes. */
    static void startSession(Context context, String peerAddress) {
        if (peerAddress == null || peerAddress.isEmpty()) return;
        long now = System.currentTimeMillis();
        SharedPreferences p = prefs(context);
        if (PeerUiModel.isWakeActive(p.getLong(KEY_START_TIME_MS, 0L), now)
                && getActiveSession(context, peerAddress) != null) {
            return;
        }
        p.edit()
                .putString(KEY_PEER_ADDRESS, peerAddress)
                .putLong(KEY_START_TIME_MS, now)
                .putLong(KEY_START_TOTAL_BYTES, currentTotalBytes())
                .putInt(KEY_BOOT_COUNT, bootCount(context))
                .apply();
    }

    static void endSession(Context context) {
        prefs(context).edit().clear().apply();
    }

    /** Ends the session only if it belongs to this phone, whether or not it can still be measured. */
    static void endSession(Context context, String peerAddress) {
        String saved = prefs(context).getString(KEY_PEER_ADDRESS, "");
        if (!saved.isEmpty() && saved.equalsIgnoreCase(peerAddress)) endSession(context);
    }

    /** This phone's running session, or null when there is none or it can no longer be measured. */
    static SessionStats getActiveSession(Context context, String peerAddress) {
        SharedPreferences p = prefs(context);
        String saved = p.getString(KEY_PEER_ADDRESS, "");
        if (saved.isEmpty() || !saved.equalsIgnoreCase(peerAddress)) return null;
        // The system's byte counters restart at zero on boot, which makes the baseline meaningless.
        if (p.getInt(KEY_BOOT_COUNT, -1) != bootCount(context)) return null;
        long duration = System.currentTimeMillis() - p.getLong(KEY_START_TIME_MS, 0L);
        if (duration < 0L || duration >= MAX_SESSION_MS) return null;
        long start = p.getLong(KEY_START_TOTAL_BYTES, TrafficStats.UNSUPPORTED);
        long current = currentTotalBytes();
        if (start < 0L || current < 0L) return null;
        long used = computeDeltaBytes(start, current);
        return new SessionStats(used, duration, isActiveWifiUnmetered(context),
                isHighBurnRate(used, duration));
    }

    /** Whether this device's internet runs over Wi-Fi right now. False when unknown. */
    @SuppressLint("MissingPermission")
    static boolean isOnWifi(Context context) {
        try {
            ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
            if (cm == null) return false;
            Network network = cm.getActiveNetwork();
            NetworkCapabilities caps = network == null ? null : cm.getNetworkCapabilities(network);
            return caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
        } catch (SecurityException ignored) {
            return false;
        }
    }

    /** False when unknown. Needs ACCESS_NETWORK_STATE; without it this is always false. */
    @SuppressLint("MissingPermission")
    static boolean isActiveWifiUnmetered(Context context) {
        try {
            ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
            if (cm == null) return false;
            Network network = cm.getActiveNetwork();
            NetworkCapabilities caps = network == null ? null : cm.getNetworkCapabilities(network);
            return caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    && !cm.isActiveNetworkMetered();
        } catch (SecurityException ignored) {
            return false;
        }
    }

    /**
     * Opens the Wi-Fi list, where the hotspot's own page has the Metered setting. Android has no
     * public intent for that page itself. Returns false if Wi-Fi settings could not be opened.
     */
    static boolean openWifiDetails(Context context) {
        Intent intent = new Intent(Settings.ACTION_WIFI_SETTINGS);
        if (!(context instanceof Activity)) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            context.startActivity(intent);
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /** Bytes since the baseline; 0 if either total is unsupported or the counters went back. */
    static long computeDeltaBytes(long startTotalBytes, long currentTotalBytes) {
        if (startTotalBytes < 0L || currentTotalBytes < 0L) return 0L;
        return Math.max(0L, currentTotalBytes - startTotalBytes);
    }

    /** TrafficStats.UNSUPPORTED if either direction is, so two -1s never pass as a real total. */
    static long combineTotals(long rxBytes, long txBytes) {
        return rxBytes < 0L || txBytes < 0L ? TrafficStats.UNSUPPORTED : rxBytes + txBytes;
    }

    /** 250 MB in under 30 minutes, or 500 MB at any pace: likely a backup or app updates. */
    static boolean isHighBurnRate(long bytesUsed, long durationMs) {
        return bytesUsed >= TOTAL_BURN_BYTES
                || (bytesUsed >= FAST_BURN_BYTES && durationMs < FAST_BURN_WINDOW_MS);
    }

    static String formatBytes(long bytes) {
        long safe = Math.max(0L, bytes);
        if (safe > 0L && safe < BYTES_PER_MB) return "<1 MB";
        if (safe < BYTES_PER_GB) return (safe / BYTES_PER_MB) + " MB";
        return String.format(Locale.US, "%.2f GB", safe / (double) BYTES_PER_GB);
    }

    /** {@link #formatBytes} in words for TalkBack. */
    static String spokenBytes(long bytes) {
        long safe = Math.max(0L, bytes);
        return safe > 0L && safe < BYTES_PER_MB ? "less than 1 MB" : formatBytes(safe);
    }

    static String formatDuration(long ms) {
        long min = Math.max(0L, ms) / 60_000L;
        if (min < 1L) return "<1m";
        if (min < 60L) return min + "m";
        long rest = min % 60L;
        return (min / 60L) + "h" + (rest == 0L ? "" : " " + rest + "m");
    }

    /** {@link #formatDuration} in words for TalkBack, which can't tell minutes from metres. */
    static String spokenDuration(long ms) {
        long min = Math.max(0L, ms) / 60_000L;
        if (min < 1L) return "less than a minute";
        long hours = min / 60L;
        long rest = min % 60L;
        String h = hours == 0L ? "" : hours == 1L ? "1 hour" : hours + " hours";
        String m = rest == 0L ? "" : rest == 1L ? "1 minute" : rest + " minutes";
        return h.isEmpty() ? m : m.isEmpty() ? h : h + " " + m;
    }

    static String formatSummary(SessionStats stats) {
        return "This session · " + formatBytes(stats.bytesUsed)
                + " · " + formatDuration(stats.durationMs);
    }

    private static long currentTotalBytes() {
        return combineTotals(TrafficStats.getTotalRxBytes(), TrafficStats.getTotalTxBytes());
    }

    private static int bootCount(Context context) {
        return Settings.Global.getInt(context.getContentResolver(), Settings.Global.BOOT_COUNT, 0);
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
