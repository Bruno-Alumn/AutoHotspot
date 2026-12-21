// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import org.junit.Test;

public final class AutoOffControllerTest {
    private static final String HOTSPOT = "Bruno's Flip5";
    private static final String UNKNOWN = "<unknown ssid>";
    private static final long HOME_ID = 101L;
    private static final long HOTSPOT_ID = 202L;
    private static final long NEXT_ID = 303L;

    // ── SSID comparison ──

    @Test
    public void normalizesQuotesAndUnknownSsids() {
        assertEquals("Home", AutoOffController.normalizeSsid("\"Home\""));
        assertEquals("Home", AutoOffController.normalizeSsid(" Home "));
        assertEquals("\"", AutoOffController.normalizeSsid("\""));
        assertEquals("", AutoOffController.normalizeSsid("\"\""));
        assertEquals("", AutoOffController.normalizeSsid(null));
        assertEquals("", AutoOffController.normalizeSsid(UNKNOWN));
    }

    @Test
    public void sameHotspotNeverTriggers() {
        assertFalse(ssidOnly(HOTSPOT, HOTSPOT));
        assertFalse(ssidOnly(HOTSPOT, "\"" + HOTSPOT + "\""));
        assertFalse(ssidOnly("\"" + HOTSPOT + "\"", "BRUNO'S FLIP5"));
    }

    @Test
    public void differentSsidTriggersOnlyWhenValidatedAndPastTheHotspot() {
        assertTrue(ssidOnly(HOTSPOT, "\"Home\""));
        assertTrue(ssidOnly(HOTSPOT, "Home"));
        assertFalse(AutoOffController.shouldTriggerAutoOff(HOTSPOT, "Home", false, true));
        assertFalse(AutoOffController.shouldTriggerAutoOff(HOTSPOT, "Home", true, false));
    }

    @Test
    public void unknownSsidAloneNeverTriggers() {
        assertFalse(ssidOnly(HOTSPOT, null));
        assertFalse(ssidOnly(HOTSPOT, ""));
        assertFalse(ssidOnly(HOTSPOT, UNKNOWN));
        assertFalse(ssidOnly("", "Home"));
        assertFalse(ssidOnly(null, null));
    }

    // ── Network ID fallback ──

    @Test
    public void unknownSsidFallsBackToNetworkIdChange() {
        assertTrue(byId(HOTSPOT, null, HOTSPOT_ID, HOME_ID, false));
        assertTrue(byId("", "Home", HOTSPOT_ID, HOME_ID, false));
        assertFalse(byId(HOTSPOT, UNKNOWN, HOTSPOT_ID, HOTSPOT_ID, false));
        assertFalse(byId(HOTSPOT, UNKNOWN, AutoOffController.NO_NETWORK, HOME_ID, false));
        assertFalse(byId(HOTSPOT, UNKNOWN, HOTSPOT_ID, HOME_ID, true));
    }

    @Test
    public void knownSsidsOutrankNetworkIds() {
        assertFalse(byId(HOTSPOT, "\"" + HOTSPOT + "\"", HOTSPOT_ID, NEXT_ID, false));
        assertTrue(byId(HOTSPOT, "Home", HOTSPOT_ID, HOME_ID, true));
    }

    // ── Sequences since the wake ──

    @Test
    public void hotspotThenRealWifiTriggersWithoutSsids() {
        AutoOffController.NetworkTracker t = tracker();
        assertFalse(t.evaluate(HOTSPOT_ID, UNKNOWN, true, true, false));
        assertFalse(t.evaluate(HOME_ID, UNKNOWN, false, false, false));
        assertTrue(t.evaluate(HOME_ID, UNKNOWN, true, false, false));
    }

    @Test
    public void hotspotReconnectWithANewIdDoesNotTrigger() {
        AutoOffController.NetworkTracker t = tracker();
        assertFalse(t.evaluate(HOTSPOT_ID, UNKNOWN, true, true, false));
        assertFalse(t.evaluate(NEXT_ID, UNKNOWN, true, true, true));
        assertTrue(t.evaluate(HOME_ID, UNKNOWN, true, false, true));
    }

    @Test
    public void wifiFromBeforeTheWakeIsIgnored() {
        AutoOffController.NetworkTracker t = tracker(HOME_ID);
        assertFalse(t.evaluate(HOME_ID, UNKNOWN, true, false, true));
        assertFalse(t.evaluate(HOTSPOT_ID, UNKNOWN, true, true, true));
        assertTrue(t.evaluate(NEXT_ID, UNKNOWN, true, false, true));

        assertFalse(tracker(HOME_ID).evaluate(HOME_ID, "Home", true, false, true));
    }

    @Test
    public void wakingAgainWhileOnTheHotspotStillDetectsRealWifi() {
        AutoOffController.NetworkTracker t = tracker(HOTSPOT_ID);
        assertFalse(t.evaluate(HOTSPOT_ID, UNKNOWN, true, true, false));
        assertTrue(t.evaluate(HOME_ID, UNKNOWN, true, false, false));
    }

    @Test
    public void differentSsidWaitsForTheHotspotOrTheGracePeriod() {
        AutoOffController.NetworkTracker t = tracker();
        assertFalse(t.evaluate(HOME_ID, "\"Home\"", true, false, false));
        assertTrue(t.evaluate(HOME_ID, "\"Home\"", true, false, true));

        t = tracker();
        assertFalse(t.evaluate(HOTSPOT_ID, "\"" + HOTSPOT + "\"", true, true, false));
        assertTrue(t.evaluate(HOME_ID, "\"Home\"", true, false, false));
    }

    private static boolean ssidOnly(String woken, String current) {
        return AutoOffController.shouldTriggerAutoOff(woken, current, true, true);
    }

    private static boolean byId(String woken, String current, long first, long now, boolean metered) {
        return AutoOffController.shouldTriggerAutoOff(woken, current, true, true, first, now, metered);
    }

    private static AutoOffController.NetworkTracker tracker(Long... preWakeIds) {
        return new AutoOffController.NetworkTracker(HOTSPOT, preWakeIds.length == 0
                ? Collections.emptySet() : new HashSet<>(Arrays.asList(preWakeIds)));
    }
}
