// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import org.junit.Test;
import static org.junit.Assert.*;

public class HotspotProtocolTest {
    @Test public void normalizesKnownCommandsOnly() {
        assertEquals(HotspotProtocol.CMD_ON, HotspotProtocol.normalizeCommand("  HOTSPOT_ON\n"));
        assertEquals(HotspotProtocol.CMD_OFF, HotspotProtocol.normalizeCommand("HOTSPOT_OFF"));
        assertEquals(HotspotProtocol.CMD_PING, HotspotProtocol.normalizeCommand("PING\r\n"));
        assertEquals("", HotspotProtocol.normalizeCommand("DROP_TABLE"));
        assertEquals("", HotspotProtocol.normalizeCommand(null));
    }

    @Test public void generatesAndValidatesResponses() {
        assertEquals("OK:HOTSPOT_ON", HotspotProtocol.responseFor(HotspotProtocol.CMD_ON, "Flip5"));
        assertTrue(HotspotProtocol.isSuccessResponse(HotspotProtocol.CMD_ON, "OK:HOTSPOT_ON"));
        assertFalse(HotspotProtocol.isSuccessResponse(HotspotProtocol.CMD_ON, "OK:HOTSPOT_OFF"));

        String pong = HotspotProtocol.responseFor(HotspotProtocol.CMD_PING, "Bruno's Z Flip5");
        assertEquals("PONG:Bruno's Z Flip5", pong);
        assertTrue(HotspotProtocol.isSuccessResponse(HotspotProtocol.CMD_PING, pong));
    }
}
