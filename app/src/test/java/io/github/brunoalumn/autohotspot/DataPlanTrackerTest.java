// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class DataPlanTrackerTest {
    @Test
    public void midCycleAnchorSubtractsMobileUsageAndClampsAtZero() {
        long day = DataPlanTracker.DAY_MS;
        long start = 1_700_000_000_000L;
        long anchor = start + 10 * day;
        long now = start + 11 * day;

        DataPlanTracker.PlanConfig cfg = new DataPlanTracker.PlanConfig(
                true, 150.0, 28, start, 64.2, anchor);
        DataPlanTracker.CycleSnapshot snap = DataPlanTracker.computeCycle(cfg, now);

        assertFalse(snap.rolledOver);
        assertEquals(anchor, snap.effectiveAnchorTimeMs);
        assertEquals(64.2, snap.effectiveAnchorGb, 0.001);
        assertEquals(17, snap.daysLeft);

        long used2Gb = (long) (2.2 * DataPlanTracker.BYTES_PER_GB);
        assertEquals(62.0, DataPlanTracker.remainingGbFromUsageBytes(snap.effectiveAnchorGb, used2Gb), 0.01);
        assertEquals(0.0, DataPlanTracker.remainingGbFromUsageBytes(1.5, (long) (5.0 * DataPlanTracker.BYTES_PER_GB)), 0.001);
    }

    @Test
    public void rollsOverEvery28DaysAutomatically() {
        long day = DataPlanTracker.DAY_MS;
        long start = 1_700_000_000_000L;
        long anchor = start + 5 * day;
        long afterOneRenewal = start + 30 * day; // 2 days into the next 28-day cycle

        DataPlanTracker.PlanConfig cfg = new DataPlanTracker.PlanConfig(
                true, 150.0, 28, start, 40.0, anchor);
        DataPlanTracker.CycleSnapshot snap = DataPlanTracker.computeCycle(cfg, afterOneRenewal);

        assertTrue(snap.rolledOver);
        assertEquals(start + 28 * day, snap.effectiveAnchorTimeMs);
        assertEquals(150.0, snap.effectiveAnchorGb, 0.001);
        assertEquals(26, snap.daysLeft);
    }

    @Test
    public void statusWireFormatRoundTripsCleanly() {
        HotspotProtocol.HostStatus original = new HotspotProtocol.HostStatus(
                "Bruno's S24 Ultra", true, true, 64.25, 150.0, 17, 81, true, 123456L);
        String wire = HotspotProtocol.formatStatusResponse(original);
        assertTrue(HotspotProtocol.isSuccessResponse(HotspotProtocol.CMD_STATUS, wire));

        HotspotProtocol.HostStatus parsed = HotspotProtocol.parseStatusResponse(wire, 999999L);
        assertNotNull(parsed);
        assertEquals("Bruno's S24 Ultra", parsed.hostName);
        assertTrue(parsed.hasLivePlanData());
        assertEquals(64.25, parsed.remainingGb, 0.01);
        assertEquals(150.0, parsed.totalGb, 0.01);
        assertEquals(17, parsed.daysLeft);
        assertEquals(81, parsed.batteryPct);
        assertTrue(parsed.charging);
        assertEquals("64.3 GB", parsed.formattedGbLeft());
    }

    @Test
    public void shrinkingCycleLengthKeepsAnchorRemainingGb() {
        FakeContext ctx = new FakeContext();
        long now = 1_700_000_000_000L;
        DataPlanTracker.saveConfig(ctx, 150.0, 100.0, 20, 28, now);
        // Shortening cycle to 7 days when renewal was 20 days away must not put cycleStart in the future.
        DataPlanTracker.updateKeepingRenewal(ctx, 100.0, 42.5, 7, now);
        DataPlanTracker.PlanConfig cfg = DataPlanTracker.loadConfig(ctx);
        DataPlanTracker.CycleSnapshot snap = DataPlanTracker.computeCycle(cfg, now);
        assertFalse(snap.rolledOver);
        assertEquals(42.5, snap.effectiveAnchorGb, 0.001);
        assertTrue(cfg.cycleStartMs <= now);
    }

    @Test
    public void hostStatusSanitizesNonFiniteNumbers() {
        HotspotProtocol.HostStatus status = new HotspotProtocol.HostStatus(
                "S24", true, true, Double.NaN, Double.POSITIVE_INFINITY, 5, 80, false, 123L);
        assertEquals(0.0, status.remainingGb, 0.0);
        assertEquals(0.0, status.totalGb, 0.0);
        assertTrue(HotspotProtocol.formatStatusResponse(status).startsWith("STATUS:{"));
    }

    @Test
    public void sanitizesNonFinitePlanInputsAndClampsBackwardClockJumps() {
        FakeContext ctx = new FakeContext();
        long now = 1_700_000_000_000L;
        DataPlanTracker.saveConfig(ctx, Double.NaN, Double.POSITIVE_INFINITY, 10, 28, now);
        DataPlanTracker.PlanConfig cfg = DataPlanTracker.loadConfig(ctx);
        assertTrue(Double.isFinite(cfg.totalGb) && cfg.totalGb >= 0.1);
        assertEquals(0.0, cfg.anchorRemainingGb, 0.0);

        DataPlanTracker.updateKeepingRenewal(ctx, Double.POSITIVE_INFINITY, Double.NaN, 28, now);
        cfg = DataPlanTracker.loadConfig(ctx);
        assertTrue(Double.isFinite(cfg.totalGb) && cfg.totalGb >= 0.1);
        assertEquals(0.0, cfg.anchorRemainingGb, 0.0);

        // Clock jumps backward before cycleStartMs: daysLeft never exceeds cycleDays and anchor
        // timestamp is never in the future.
        DataPlanTracker.PlanConfig futureCycle = new DataPlanTracker.PlanConfig(
                true, 100.0, 28, now + 50 * DataPlanTracker.DAY_MS, 80.0,
                now + 55 * DataPlanTracker.DAY_MS);
        DataPlanTracker.CycleSnapshot snap = DataPlanTracker.computeCycle(futureCycle, now);
        assertTrue("daysLeft=" + snap.daysLeft, snap.daysLeft >= 0 && snap.daysLeft <= 28);
        assertTrue(snap.effectiveAnchorTimeMs <= now);
    }
}
