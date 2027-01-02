// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.app.AppOpsManager;
import android.app.usage.NetworkStats;
import android.app.usage.NetworkStatsManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.os.BatteryManager;
import android.os.Process;
import android.util.Log;

/**
 * Tracks remaining prepaid mobile data (GB) locally using Android's NetworkStatsManager
 * (includes both phone cellular traffic and hotspot tethering traffic) with a calibrated
 * anchor and Vodafone ES Prepago's 28-day rolling renewal cycle.
 *
 * Zero root, zero carrier USSD fees, works 100% offline.
 */
final class DataPlanTracker {
    private static final String TAG = "AutoHotspotPlan";
    private static final String PREFS = "autohotspot_plan";

    private static final String KEY_ENABLED = "plan_enabled";
    private static final String KEY_TOTAL_GB = "plan_total_gb";
    private static final String KEY_CYCLE_DAYS = "plan_cycle_days";
    private static final String KEY_CYCLE_START_MS = "plan_cycle_start_ms";
    private static final String KEY_ANCHOR_REMAINING_GB = "plan_anchor_rem_gb";
    private static final String KEY_ANCHOR_TIME_MS = "plan_anchor_time_ms";

    static final int DEFAULT_CYCLE_DAYS = 28; // Vodafone ES Prepago renews every 28 days
    static final long DAY_MS = 24L * 60L * 60L * 1000L;
    static final double BYTES_PER_GB = 1024.0 * 1024.0 * 1024.0;

    static final class PlanConfig {
        final boolean enabled;
        final double totalGb;
        final int cycleDays;
        final long cycleStartMs;
        final double anchorRemainingGb;
        final long anchorTimeMs;

        PlanConfig(boolean enabled, double totalGb, int cycleDays,
                   long cycleStartMs, double anchorRemainingGb, long anchorTimeMs) {
            this.enabled = enabled;
            this.totalGb = finiteNonNegative(totalGb);
            this.cycleDays = Math.max(1, cycleDays);
            this.cycleStartMs = cycleStartMs;
            this.anchorRemainingGb = finiteNonNegative(anchorRemainingGb);
            this.anchorTimeMs = anchorTimeMs;
        }
    }

    private static double finiteNonNegative(double value) {
        return Double.isFinite(value) ? Math.max(0.0, value) : 0.0;
    }

    static final class CycleSnapshot {
        final long effectiveAnchorTimeMs;
        final double effectiveAnchorGb;
        final long nextRenewalMs;
        final int daysLeft;
        final boolean rolledOver;

        CycleSnapshot(long effectiveAnchorTimeMs, double effectiveAnchorGb,
                      long nextRenewalMs, int daysLeft, boolean rolledOver) {
            this.effectiveAnchorTimeMs = effectiveAnchorTimeMs;
            this.effectiveAnchorGb = effectiveAnchorGb;
            this.nextRenewalMs = nextRenewalMs;
            this.daysLeft = daysLeft;
            this.rolledOver = rolledOver;
        }
    }

    private DataPlanTracker() {}

    static synchronized PlanConfig loadConfig(Context context) {
        SharedPreferences p = prefs(context);
        return new PlanConfig(
                p.getBoolean(KEY_ENABLED, false),
                Double.longBitsToDouble(p.getLong(KEY_TOTAL_GB, Double.doubleToRawLongBits(0.0))),
                p.getInt(KEY_CYCLE_DAYS, DEFAULT_CYCLE_DAYS),
                p.getLong(KEY_CYCLE_START_MS, 0L),
                Double.longBitsToDouble(p.getLong(KEY_ANCHOR_REMAINING_GB, Double.doubleToRawLongBits(0.0))),
                p.getLong(KEY_ANCHOR_TIME_MS, 0L));
    }

    static synchronized void saveConfig(Context context, double totalGb, double remainingNowGb,
                           int daysUntilRenewal, int cycleDays, long nowMs) {
        int safeCycle = Math.max(1, Math.min(365, cycleDays));
        int safeDaysLeft = Math.max(1, Math.min(safeCycle, daysUntilRenewal));
        double safeTotal = Math.max(0.1, finiteNonNegative(totalGb));
        double safeRemaining = finiteNonNegative(remainingNowGb);

        long nextRenewalMs = nowMs + (long) safeDaysLeft * DAY_MS;
        long cycleStartMs = nextRenewalMs - (long) safeCycle * DAY_MS;

        prefs(context).edit()
                .putBoolean(KEY_ENABLED, true)
                .putLong(KEY_TOTAL_GB, Double.doubleToRawLongBits(safeTotal))
                .putInt(KEY_CYCLE_DAYS, safeCycle)
                .putLong(KEY_CYCLE_START_MS, cycleStartMs)
                .putLong(KEY_ANCHOR_REMAINING_GB, Double.doubleToRawLongBits(safeRemaining))
                .putLong(KEY_ANCHOR_TIME_MS, nowMs)
                .apply();
    }

    /**
     * Re-anchors only the GB left, keeping the allowance, cycle length and renewal date as they
     * are. If a renewal passed since the plan was last read, the stored cycle start is first
     * brought up to the current cycle; otherwise computeCycle() would discard the new anchor.
     */
    static synchronized void syncRemaining(Context context, double gb, long nowMs) {
        PlanConfig cfg = loadConfig(context);
        if (!cfg.enabled || cfg.totalGb <= 0.0 || Double.isNaN(gb) || Double.isInfinite(gb)) return;
        SharedPreferences.Editor edit = prefs(context).edit();
        CycleSnapshot cycle = computeCycle(cfg, nowMs);
        if (cycle.rolledOver) {
            edit.putLong(KEY_CYCLE_START_MS, cycle.effectiveAnchorTimeMs);
        }
        edit.putLong(KEY_ANCHOR_REMAINING_GB, Double.doubleToRawLongBits(Math.max(0.0, gb)))
                .putLong(KEY_ANCHOR_TIME_MS, nowMs)
                .apply();
    }

    /** Changes the plan's size, GB left and cycle length without moving the next renewal. */
    static synchronized void updateKeepingRenewal(Context context, double totalGb, double remainingNowGb,
                                     int cycleDays, long nowMs) {
        long nextRenewalMs = computeCycle(loadConfig(context), nowMs).nextRenewalMs;
        int safeCycle = Math.max(1, Math.min(365, cycleDays));
        long cycleStartMs = Math.min(nowMs, nextRenewalMs - (long) safeCycle * DAY_MS);
        prefs(context).edit()
                .putLong(KEY_TOTAL_GB,
                        Double.doubleToRawLongBits(Math.max(0.1, finiteNonNegative(totalGb))))
                .putInt(KEY_CYCLE_DAYS, safeCycle)
                .putLong(KEY_CYCLE_START_MS, cycleStartMs)
                .putLong(KEY_ANCHOR_REMAINING_GB,
                        Double.doubleToRawLongBits(finiteNonNegative(remainingNowGb)))
                .putLong(KEY_ANCHOR_TIME_MS, nowMs)
                .apply();
    }

    static synchronized void clearConfig(Context context) {
        prefs(context).edit().putBoolean(KEY_ENABLED, false).apply();
    }

    static boolean hasUsageAccess(Context context) {
        try {
            AppOpsManager appOps = context.getSystemService(AppOpsManager.class);
            if (appOps == null) return false;
            int mode = appOps.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    context.getPackageName());
            return mode == AppOpsManager.MODE_ALLOWED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Pure calculation of the active billing cycle, rolling forward in steps of cycleDays
     * whenever nowMs crosses the renewal timestamp.
     */
    static CycleSnapshot computeCycle(PlanConfig cfg, long nowMs) {
        long cycleLenMs = (long) cfg.cycleDays * DAY_MS;
        long start = cfg.cycleStartMs;
        if (start <= 0L || nowMs < start) start = nowMs;

        boolean rolledOver = false;
        if (nowMs >= start + cycleLenMs) {
            long cyclesElapsed = (nowMs - start) / cycleLenMs;
            start += cyclesElapsed * cycleLenMs;
            rolledOver = true;
        }
        long nextRenewal = start + cycleLenMs;
        long remainingMs = Math.max(0L, Math.min(cycleLenMs, nextRenewal - nowMs));
        int daysLeft = Math.min(cfg.cycleDays, (int) Math.ceil(remainingMs / (double) DAY_MS));

        long effectiveAnchorTime = rolledOver || cfg.anchorTimeMs < start
                ? start : Math.min(cfg.anchorTimeMs, nowMs);
        double effectiveAnchorGb = rolledOver || cfg.anchorTimeMs < start ? cfg.totalGb : cfg.anchorRemainingGb;

        return new CycleSnapshot(effectiveAnchorTime, effectiveAnchorGb, nextRenewal, daysLeft, rolledOver);
    }

    static double remainingGbFromUsageBytes(double anchorGb, long usedBytesSinceAnchor) {
        double usedGb = Math.max(0L, usedBytesSinceAnchor) / BYTES_PER_GB;
        return Math.max(0.0, anchorGb - usedGb);
    }

    @SuppressWarnings("deprecation")
    static long queryMobileBytes(Context context, long startMs, long endMs) {
        if (endMs <= startMs) return 0L;
        try {
            NetworkStatsManager nsm = context.getSystemService(NetworkStatsManager.class);
            if (nsm == null) return 0L;
            NetworkStats.Bucket bucket = nsm.querySummaryForDevice(
                    ConnectivityManager.TYPE_MOBILE, null, startMs, endMs);
            if (bucket == null) return 0L;
            return Math.max(0L, bucket.getRxBytes()) + Math.max(0L, bucket.getTxBytes());
        } catch (SecurityException se) {
            Log.w(TAG, "Usage access not granted for mobile bytes query");
            return -1L;
        } catch (Throwable t) {
            Log.w(TAG, "Failed querying mobile usage", t);
            return -1L;
        }
    }

    static synchronized HotspotProtocol.HostStatus buildLiveStatus(Context context, String hostName) {
        long now = System.currentTimeMillis();
        int batteryPct = readBatteryPercent(context);
        boolean charging = isCharging(context);
        CellularSignalReader.SignalInfo signal = CellularSignalReader.read(context);
        PlanConfig cfg = loadConfig(context);

        if (!cfg.enabled || cfg.totalGb <= 0.0) {
            return new HotspotProtocol.HostStatus(
                    hostName, false, hasUsageAccess(context), 0.0, 0.0, 0, batteryPct, charging, now,
                    DEFAULT_CYCLE_DAYS, signal.netType, signal.bars);
        }

        boolean usageOk = hasUsageAccess(context);
        CycleSnapshot cycle = computeCycle(cfg, now);
        if (cycle.rolledOver) {
            // Persist the rolled-over cycle so subsequent reads stay aligned
            prefs(context).edit()
                    .putLong(KEY_CYCLE_START_MS, cycle.effectiveAnchorTimeMs)
                    .putLong(KEY_ANCHOR_TIME_MS, cycle.effectiveAnchorTimeMs)
                    .putLong(KEY_ANCHOR_REMAINING_GB, Double.doubleToRawLongBits(cfg.totalGb))
                    .apply();
        }

        double remainingGb = cycle.effectiveAnchorGb;
        if (usageOk) {
            long bytes = queryMobileBytes(context, cycle.effectiveAnchorTimeMs, now);
            if (bytes >= 0L) {
                remainingGb = remainingGbFromUsageBytes(cycle.effectiveAnchorGb, bytes);
            } else {
                usageOk = false;
            }
        }

        return new HotspotProtocol.HostStatus(
                hostName,
                true,
                usageOk,
                remainingGb,
                cfg.totalGb,
                cycle.daysLeft,
                batteryPct,
                charging,
                now,
                cfg.cycleDays,
                signal.netType,
                signal.bars);
    }

    private static int readBatteryPercent(Context context) {
        try {
            BatteryManager bm = context.getSystemService(BatteryManager.class);
            if (bm != null) {
                int pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
                if (pct >= 0 && pct <= 100) return pct;
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    private static boolean isCharging(Context context) {
        try {
            Intent sticky = context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (sticky == null) return false;
            int status = sticky.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            return status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
