// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;

import io.github.brunoalumn.autohotspot.BatteryAlertManager.AlertEvent;
import io.github.brunoalumn.autohotspot.BatteryAlertManager.AlertType;
import org.junit.Test;

public class BatteryAlertManagerTest {
    private static final String NAME = "Bruno's S24 Ultra";

    private static AlertEvent eval(int prevPct, boolean prevCharging, int nowPct, boolean nowCharging) {
        return BatteryAlertManager.evaluateTransition(
                NAME, prevPct, prevCharging, nowPct, nowCharging, 85, 20);
    }

    private static void assertNone(int prevPct, boolean prevCharging, int nowPct, boolean nowCharging) {
        assertEquals(AlertType.NONE, eval(prevPct, prevCharging, nowPct, nowCharging).type);
    }

    @Test
    public void chargeTargetFiresOnceWhenCrossed() {
        assertNone(83, true, 84, true);
        AlertEvent event = eval(84, true, 85, true);
        assertEquals(AlertType.CHARGE_TARGET_REACHED, event.type);
        assertEquals("Bruno's S24 Ultra reached 85%", event.title);
        assertEquals("Ready to unplug from your power bank.", event.body);
        assertNone(85, true, 86, true);
    }

    @Test
    public void chargeTargetFiresWhenPollingSkippedPastIt() {
        AlertEvent event = eval(60, false, 92, true);
        assertEquals(AlertType.CHARGE_TARGET_REACHED, event.type);
        assertEquals("Bruno's S24 Ultra reached 92%", event.title);
    }

    @Test
    public void pluggingInAboveTargetStartsNewSession() {
        assertEquals(AlertType.CHARGE_TARGET_REACHED, eval(90, false, 90, true).type);
        assertNone(90, true, 91, true);
    }

    @Test
    public void unpluggedAboveTargetDoesNotFire() {
        assertNone(90, false, 90, false);
        assertNone(91, true, 90, false);
        assertNone(84, true, 90, false);
    }

    @Test
    public void lowBatteryFiresOnceWhenCrossed() {
        assertNone(22, false, 21, false);
        AlertEvent event = eval(21, false, 20, false);
        assertEquals(AlertType.LOW_BATTERY, event.type);
        assertEquals("Bruno's S24 Ultra is at 20%", event.title);
        assertEquals("Consider plugging it in or switching phones.", event.body);
        assertNone(20, false, 19, false);
    }

    @Test
    public void lowBatteryDoesNotFireWhileCharging() {
        assertNone(21, false, 18, true);
    }

    @Test
    public void unknownBatteryIsIgnored() {
        assertNone(50, false, -1, false);
        assertNone(84, true, -1, true);
        assertNone(-1, false, 15, false);
        assertNone(-1, false, 95, true);
        assertNone(-1, false, -1, false);
    }

    @Test
    public void blankNameFallsBack() {
        assertEquals("Your other phone is at 18%", BatteryAlertManager.evaluateTransition(
                "  ", 30, false, 18, false, 85, 20).title);
    }

    @Test
    public void unsupportedChargeTargetBecomesDefault() {
        for (int pct : new int[] {80, 85, 90, 100}) {
            assertEquals(pct, BatteryAlertManager.normalizeChargeTarget(pct));
        }
        assertEquals(85, BatteryAlertManager.normalizeChargeTarget(0));
        assertEquals(85, BatteryAlertManager.normalizeChargeTarget(95));
    }

    @Test
    public void unpluggingLowPhoneFiresLowBatteryAndStatefulCooldownWorks() {
        assertEquals(AlertType.LOW_BATTERY, eval(15, true, 15, false).type);
        assertEquals(AlertType.LOW_BATTERY, eval(18, true, 17, false).type);
        assertNone(15, false, 14, false);

        FakeContext ctx = new FakeContext();
        String mac = "AA:BB:CC:DD:EE:01";
        long t = 1_700_000_000_000L;
        java.util.List<AlertType> fired = new java.util.ArrayList<>();
        java.util.function.Predicate<AlertEvent> record = e -> {
            fired.add(e.type);
            return true;
        };
        HotspotProtocol.HostStatus s90Chg = new HotspotProtocol.HostStatus(
                "S24", false, false, 0, 0, 0, 90, true, t);
        HotspotProtocol.HostStatus s15Chg = new HotspotProtocol.HostStatus(
                "S24", false, false, 0, 0, 0, 15, true, t);
        HotspotProtocol.HostStatus s15Off = new HotspotProtocol.HostStatus(
                "S24", false, false, 0, 0, 0, 15, false, t);

        // Alerts off: records baseline (15% charging) without notifying.
        BatteryAlertManager.onLiveStatus(ctx, mac, "S24", s15Chg, t, record);
        assertEquals(0, fired.size());

        // Turn alerts on, then unplug at 15% -> notifies once.
        BatteryAlertManager.setAlertsEnabled(ctx, true);
        BatteryAlertManager.onLiveStatus(ctx, mac, "S24", s15Off, t + 1_000L, record);
        assertEquals(java.util.Collections.singletonList(AlertType.LOW_BATTERY), fired);

        // Plugging back in and unplugging within cooldown does not duplicate low-battery alert.
        BatteryAlertManager.onLiveStatus(ctx, mac, "S24", s15Chg, t + 2_000L, record);
        BatteryAlertManager.onLiveStatus(ctx, mac, "S24", s15Off, t + 3_000L, record);
        assertEquals(1, fired.size());

        // Reaching charge target fires once per charge session even if level dips and rises.
        BatteryAlertManager.onLiveStatus(ctx, mac, "S24", s90Chg, t + 4_000L, record);
        assertEquals(2, fired.size());
        assertEquals(AlertType.CHARGE_TARGET_REACHED, fired.get(1));
    }
}
