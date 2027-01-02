// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.content.Context;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Mobile data used on each of the last 7 local calendar days, and what that pace implies. */
final class DailyBurnStore {
    static final int DAYS = 7;
    /** Below this average, "lasts N days" would be noise rather than a forecast. */
    private static final double MIN_PROJECTABLE_GB = 0.01;

    static final class DayBurn {
        final String shortLabel;
        final double gbUsed;
        final boolean isToday;

        DayBurn(String shortLabel, double gbUsed, boolean isToday) {
            this.shortLabel = shortLabel;
            this.gbUsed = Math.max(0.0, gbUsed);
            this.isToday = isToday;
        }
    }

    static final class BurnSummary {
        /** Oldest first, today last. Empty when usage could not be read. */
        final List<DayBurn> days;
        final double total7dGb;
        /** Average over the days that used any data. */
        final double avgDailyGb;
        final double dailyBudgetGb;
        /** Whole days the remaining data lasts at the average pace; -1 when unknown. */
        final int projectedDaysLeft;

        BurnSummary(List<DayBurn> days, double total7dGb, double avgDailyGb,
                    double dailyBudgetGb, int projectedDaysLeft) {
            this.days = List.copyOf(days);
            this.total7dGb = total7dGb;
            this.avgDailyGb = avgDailyGb;
            this.dailyBudgetGb = dailyBudgetGb;
            this.projectedDaysLeft = projectedDaysLeft;
        }
    }

    private DailyBurnStore() {}

    /** Makes one system query per day, so call it off the main thread. */
    static BurnSummary queryLast7Days(Context context, double remainingGb,
                                      int daysLeftInCycle, long nowMs) {
        List<DayBurn> days = new ArrayList<>(DAYS);
        if (DataPlanTracker.hasUsageAccess(context)) {
            ZoneId zone = ZoneId.systemDefault();
            LocalDate today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate();
            for (int ago = DAYS - 1; ago >= 0; ago--) {
                LocalDate date = today.minusDays(ago);
                // Calendar arithmetic, not 24h steps: DST days are 23 or 25 hours long.
                long start = startOfDayMs(date, zone);
                long end = ago == 0 ? nowMs : startOfDayMs(date.plusDays(1), zone);
                long bytes = DataPlanTracker.queryMobileBytes(context, start, end);
                if (bytes < 0L) {
                    // A failed read is not a zero-usage day; show nothing instead of a wrong bar.
                    days.clear();
                    break;
                }
                days.add(new DayBurn(
                        date.getDayOfWeek().getDisplayName(TextStyle.SHORT, Locale.getDefault()),
                        bytes / DataPlanTracker.BYTES_PER_GB, ago == 0));
            }
        }
        return summarize(days, remainingGb, daysLeftInCycle);
    }

    private static long startOfDayMs(LocalDate date, ZoneId zone) {
        return date.atStartOfDay(zone).toInstant().toEpochMilli();
    }

    static BurnSummary summarize(List<DayBurn> days, double remainingGb, int daysLeftInCycle) {
        double remaining = Math.max(0.0, remainingGb);
        double total = 0.0;
        int active = 0;
        for (DayBurn day : days) {
            total += day.gbUsed;
            if (day.gbUsed > 0.0) active++;
        }
        double avg = active == 0 ? 0.0 : total / active;
        double budget = remaining / Math.max(1, daysLeftInCycle);
        int projected = avg > MIN_PROJECTABLE_GB ? (int) Math.floor(remaining / avg) : -1;
        return new BurnSummary(days, total, avg, budget, projected);
    }

    static boolean isOverBudget(DayBurn day, double dailyBudgetGb) {
        return dailyBudgetGb > 0.0 && day.gbUsed > dailyBudgetGb;
    }

    static String formatCaption(BurnSummary summary) {
        if (summary.total7dGb <= 0.0) return "No usage in last 7 days";
        String caption = "7-day avg " + formatUsed(summary.avgDailyGb) + " GB/day";
        if (summary.projectedDaysLeft < 0) return caption;
        return caption + " · lasts "
                + (summary.projectedDaysLeft == 0 ? "<1d" : "~" + summary.projectedDaysLeft + "d");
    }

    /** Spoken form of the chart. */
    static String describe(BurnSummary summary) {
        if (summary.days.isEmpty()) return "Daily data use unavailable";
        StringBuilder sb = new StringBuilder("Mobile data used, last 7 days.");
        for (DayBurn day : summary.days) {
            sb.append(' ').append(day.isToday ? "Today" : day.shortLabel).append(", ");
            if (day.gbUsed > 0.0 && day.gbUsed < 0.05) {
                sb.append("under 0.1");
            } else {
                sb.append(PeerUiModel.formatGb(day.gbUsed));
            }
            sb.append(" gigabytes");
            if (isOverBudget(day, summary.dailyBudgetGb)) sb.append(", over daily budget");
            sb.append('.');
        }
        return sb.toString();
    }

    private static String formatUsed(double gb) {
        return gb > 0.0 && gb < 0.05 ? "<0.1" : PeerUiModel.formatGb(gb);
    }
}
