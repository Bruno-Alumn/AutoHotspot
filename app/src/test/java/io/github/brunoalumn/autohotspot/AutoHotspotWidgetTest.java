// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public final class AutoHotspotWidgetTest {
    private static HotspotProtocol.HostStatus status(
            boolean plan, boolean usage, double remainingGb, double totalGb, int battery) {
        return new HotspotProtocol.HostStatus("Z Flip5", plan, usage, remainingGb, totalGb,
                17, battery, false, 1_700_000_000_000L);
    }

    private static String format(HotspotProtocol.HostStatus status) {
        return AutoHotspotWidgetProvider.formatWidgetTelemetry(status);
    }

    @Test
    public void showsDataAndBattery() {
        assertEquals("64.2 GB · 78%", format(status(true, true, 64.2, 150.0, 78)));
        assertEquals("120 GB · 100%", format(status(true, true, 120.0, 150.0, 100)));
    }

    @Test
    public void showsBatteryAloneWithoutAPlan() {
        assertEquals("78%", format(status(false, false, 0.0, 0.0, 78)));
        assertEquals("0%", format(status(true, true, 0.0, 0.0, 0)));
    }

    @Test
    public void showsDataAloneWithoutABattery() {
        assertEquals("64.2 GB", format(status(true, true, 64.2, 150.0, -1)));
    }

    @Test
    public void fallsBackToPairedWhenNothingIsKnown() {
        assertEquals("Paired", format(null));
        assertEquals("Paired", format(status(false, false, 0.0, 0.0, -1)));
    }

    @Test
    public void keepsADecimalWhenDataIsCriticallyLow() {
        assertEquals("0.4 GB · 9%", format(status(true, true, 0.4, 150.0, 9)));
        assertEquals("0.0 GB · 9%", format(status(true, true, 0.0, 150.0, 9)));
    }

    @Test
    public void marksUntrackedDataAsSynced() {
        assertEquals("Synced 64.2 GB · 78%", format(status(true, false, 64.2, 150.0, 78)));
    }
}
