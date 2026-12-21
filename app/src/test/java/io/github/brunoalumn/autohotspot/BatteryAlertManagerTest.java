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
}
