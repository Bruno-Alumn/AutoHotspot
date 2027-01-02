// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import org.junit.Test;
import static org.junit.Assert.*;

public class HotspotProtocolTest {
    @Test public void normalizesKnownCommandsOnly() {
        assertEquals(HotspotProtocol.CMD_ON, HotspotProtocol.normalizeCommand("  HOTSPOT_ON\n"));
        assertEquals(HotspotProtocol.CMD_OFF, HotspotProtocol.normalizeCommand("HOTSPOT_OFF"));
        assertEquals(HotspotProtocol.CMD_PING, HotspotProtocol.normalizeCommand("PING\r\n"));
        assertEquals(HotspotProtocol.CMD_STATUS, HotspotProtocol.normalizeCommand("status"));
        assertEquals(PhoneRinger.CMD_RING, HotspotProtocol.normalizeCommand("RING"));
        assertEquals("", HotspotProtocol.normalizeCommand("DROP_TABLE"));
        assertEquals("", HotspotProtocol.normalizeCommand(null));
    }

    @Test public void generatesAndValidatesResponses() {
        assertEquals("OK:HOTSPOT_ON", HotspotProtocol.responseFor(HotspotProtocol.CMD_ON, "Flip5"));
        assertTrue(HotspotProtocol.isSuccessResponse(HotspotProtocol.CMD_ON, "OK:HOTSPOT_ON"));
        assertFalse(HotspotProtocol.isSuccessResponse(HotspotProtocol.CMD_ON, "OK:HOTSPOT_OFF"));
        assertTrue(HotspotProtocol.isSuccessResponse(PhoneRinger.CMD_RING, "OK:RING"));
        assertFalse(HotspotProtocol.isSuccessResponse(PhoneRinger.CMD_RING, "ERR:RING"));

        String pong = HotspotProtocol.responseFor(HotspotProtocol.CMD_PING, "Bruno's Z Flip5");
        assertEquals("PONG:Bruno's Z Flip5", pong);
        assertTrue(HotspotProtocol.isSuccessResponse(HotspotProtocol.CMD_PING, pong));
    }

    @Test public void statusRoundTripsWithSignalAndCycleAndRejectsMalformed() {
        long now = 1_790_000_000_000L;
        HotspotProtocol.HostStatus sent = new HotspotProtocol.HostStatus(
                "S24 Ultra", true, true, 42.35, 150.0, 12, 81, true, now, 30, "5G", 7);
        String wire = HotspotProtocol.formatStatusResponse(sent);
        assertTrue(HotspotProtocol.isSuccessResponse(HotspotProtocol.CMD_STATUS, wire));
        HotspotProtocol.HostStatus parsed = HotspotProtocol.parseStatusResponse(wire, now);
        assertNotNull(parsed);
        assertEquals("S24 Ultra", parsed.hostName);
        assertTrue(parsed.hasLivePlanData());
        assertEquals(42.35, parsed.remainingGb, 0.02);
        assertEquals(150.0, parsed.totalGb, 0.01);
        assertEquals(12, parsed.daysLeft);
        assertEquals(81, parsed.batteryPct);
        assertTrue(parsed.charging);
        assertEquals(30, parsed.cycleDays);
        assertEquals("5G", parsed.netType);
        assertEquals(4, parsed.signalBars);
        assertEquals(42.35f / 150.0f, parsed.remainingFraction(), 0.002f);

        assertNull(HotspotProtocol.parseStatusResponse(null, now));
        assertNull(HotspotProtocol.parseStatusResponse("OK:HOTSPOT_ON", now));
        assertNull(HotspotProtocol.parseStatusResponse("STATUS:not-json", now));

        HotspotProtocol.HostStatus withNulls = HotspotProtocol.parseStatusResponse(
                "STATUS:{\"host\":null,\"net\":null,\"bat\":50}", now);
        assertNotNull(withNulls);
        assertEquals("", withNulls.hostName);
        assertEquals("", withNulls.netType);
        assertEquals(50, withNulls.batteryPct);
        assertEquals(HotspotProtocol.HostStatus.HOTSPOT_ON_AGE_UNKNOWN, withNulls.hotspotOnAgeMs);
        assertFalse(wire.contains("\"onAge\""));

        HotspotProtocol.HostStatus withOnAge = sent.withHotspotOnAgeMs(45_000L);
        String wireWithAge = HotspotProtocol.formatStatusResponse(withOnAge);
        assertTrue(wireWithAge.contains("\"onAge\":45000"));
        HotspotProtocol.HostStatus parsedWithAge =
                HotspotProtocol.parseStatusResponse(wireWithAge, now);
        assertNotNull(parsedWithAge);
        assertEquals(45_000L, parsedWithAge.hotspotOnAgeMs);
    }

    @Test public void rfcommListenerBackoffScalesExponentiallyAndCaps() {
        assertEquals(3_000L, HotspotHostService.nextBackoffMs(0));
        assertEquals(3_000L, HotspotHostService.nextBackoffMs(1));
        assertEquals(6_000L, HotspotHostService.nextBackoffMs(2));
        assertEquals(12_000L, HotspotHostService.nextBackoffMs(3));
        assertEquals(24_000L, HotspotHostService.nextBackoffMs(4));
        assertEquals(30_000L, HotspotHostService.nextBackoffMs(5));
        assertEquals(30_000L, HotspotHostService.nextBackoffMs(20));
    }
}
