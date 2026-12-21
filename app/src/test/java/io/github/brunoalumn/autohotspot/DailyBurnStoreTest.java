// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

public final class DailyBurnStoreTest {
    private static final String[] LABELS = {"Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"};

    private static List<DailyBurnStore.DayBurn> week(double... gb) {
        List<DailyBurnStore.DayBurn> days = new ArrayList<>();
        for (int i = 0; i < gb.length; i++) {
            days.add(new DailyBurnStore.DayBurn(LABELS[i], gb[i], i == gb.length - 1));
        }
        return days;
    }

    @Test
    public void summarizesAFullWeek() {
        DailyBurnStore.BurnSummary s =
                DailyBurnStore.summarize(week(1, 2, 3, 4, 3, 2, 1.8), 64.0, 16);
        assertEquals(7, s.days.size());
        assertEquals(16.8, s.total7dGb, 1e-9);
        assertEquals(2.4, s.avgDailyGb, 1e-9);
        assertEquals(4.0, s.dailyBudgetGb, 1e-9);
        assertEquals(26, s.projectedDaysLeft);
        assertEquals("7-day avg 2.4 GB/day · lasts ~26d", DailyBurnStore.formatCaption(s));
    }

    @Test
    public void averageIgnoresDaysWithoutUsage() {
        DailyBurnStore.BurnSummary s =
                DailyBurnStore.summarize(week(0, 0, 2, 0, 4, 0, 0), 10.0, 5);
        assertEquals(6.0, s.total7dGb, 1e-9);
        assertEquals(3.0, s.avgDailyGb, 1e-9);
        assertEquals(3, s.projectedDaysLeft);
    }

    @Test
    public void zeroUsageAndMissingDaysHaveNoProjection() {
        List<List<DailyBurnStore.DayBurn>> cases =
                List.of(week(0, 0, 0, 0, 0, 0, 0), Collections.emptyList());
        for (List<DailyBurnStore.DayBurn> days : cases) {
            DailyBurnStore.BurnSummary s = DailyBurnStore.summarize(days, 50.0, 10);
            assertEquals(0.0, s.total7dGb, 0.0);
            assertEquals(0.0, s.avgDailyGb, 0.0);
            assertEquals(5.0, s.dailyBudgetGb, 1e-9);
            assertEquals(-1, s.projectedDaysLeft);
            assertEquals("No usage in last 7 days", DailyBurnStore.formatCaption(s));
        }
    }

    @Test
    public void tinyUsageIsNotProjectedOrShownAsZero() {
        DailyBurnStore.BurnSummary s = DailyBurnStore.summarize(week(0.005), 50.0, 10);
        assertEquals(-1, s.projectedDaysLeft);
        assertEquals("7-day avg <0.1 GB/day", DailyBurnStore.formatCaption(s));
    }

    @Test
    public void lessThanADayLeft() {
        DailyBurnStore.BurnSummary s = DailyBurnStore.summarize(week(2, 2), 1.0, 10);
        assertEquals(0, s.projectedDaysLeft);
        assertEquals("7-day avg 2.0 GB/day · lasts <1d", DailyBurnStore.formatCaption(s));
    }

    @Test
    public void budgetGuardsAgainstZeroDaysAndNegativeData() {
        assertEquals(8.0, DailyBurnStore.summarize(week(1), 8.0, 0).dailyBudgetGb, 1e-9);
        DailyBurnStore.BurnSummary s = DailyBurnStore.summarize(week(1), -3.0, 5);
        assertEquals(0.0, s.dailyBudgetGb, 0.0);
        assertEquals(0, s.projectedDaysLeft);
    }

    @Test
    public void overBudgetIsStrictAndNeedsABudget() {
        List<DailyBurnStore.DayBurn> days = week(2.0, 2.1);
        assertFalse(DailyBurnStore.isOverBudget(days.get(0), 2.0));
        assertTrue(DailyBurnStore.isOverBudget(days.get(1), 2.0));
        assertFalse(DailyBurnStore.isOverBudget(days.get(1), 0.0));
    }

    @Test
    public void descriptionNamesTodayAndOverBudgetDays() {
        DailyBurnStore.BurnSummary s = DailyBurnStore.summarize(week(3, 1), 20.0, 10);
        assertEquals("Mobile data used, last 7 days. Mon, 3.0 gigabytes, over daily budget."
                + " Today, 1.0 gigabytes.", DailyBurnStore.describe(s));
    }

    @Test
    public void summaryDoesNotShareTheCallersList() {
        List<DailyBurnStore.DayBurn> days = week(1, 2);
        DailyBurnStore.BurnSummary s = DailyBurnStore.summarize(days, 10.0, 5);
        days.clear();
        assertEquals(2, s.days.size());
    }
}
