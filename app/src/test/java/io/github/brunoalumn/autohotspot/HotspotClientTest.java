// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class HotspotClientTest {
    @Test
    public void describesHostDisabledUnknownCommandAndGuardrailsClearly() {
        assertEquals("Remote wake is off on S24. Turn it on there.",
                HotspotClient.describeReplyError("S24", "ERR:HOST_DISABLED"));
        assertEquals("Update AutoHotspot on S24 to use this.",
                HotspotClient.describeReplyError("S24", "ERR:UNKNOWN_COMMAND"));
        assertEquals("S24 kept its hotspot off: battery is at 12%.",
                HotspotClient.describeReplyError("S24", "ERR:LOW_BATTERY:12%"));
        assertEquals("S24 kept its hotspot off: only 0.4 GB left.",
                HotspotClient.describeReplyError("S24", "ERR:LOW_DATA:0.4GB"));
        assertEquals("S24 didn't respond as expected.",
                HotspotClient.describeReplyError("S24", "ERR:SOMETHING_ELSE"));
        assertEquals("That phone didn't respond as expected.",
                HotspotClient.describeReplyError("   ", null));
    }

    @Test
    public void describesTransportProblemsCleanly() {
        HotspotPeerStore.Peer peer = new HotspotPeerStore.Peer("S24", "AA:BB:CC:DD:EE:01", "", "");
        assertEquals("Bluetooth permission required",
                HotspotClient.describe(peer, PeerRelayClient.Problem.PERMISSION));
        assertEquals("Turn on Bluetooth first",
                HotspotClient.describe(peer, PeerRelayClient.Problem.BLUETOOTH_OFF));
        assertEquals("Invalid Bluetooth address",
                HotspotClient.describe(peer, PeerRelayClient.Problem.BAD_ADDRESS));
        assertEquals("Pair S24 in Bluetooth Settings first",
                HotspotClient.describe(peer, PeerRelayClient.Problem.NOT_BONDED));
        assertTrue(HotspotClient.describe(peer, PeerRelayClient.Problem.UNREACHABLE)
                .contains("Couldn't reach S24"));
    }

    @Test
    public void routeOfDefaultsToNone() {
        assertFalse(HotspotClient.routeOf("FF:EE:DD:CC:BB:AA").isWifi());
        assertEquals(PeerRelayClient.Route.NONE, HotspotClient.routeOf("FF:EE:DD:CC:BB:AA"));
    }
}
