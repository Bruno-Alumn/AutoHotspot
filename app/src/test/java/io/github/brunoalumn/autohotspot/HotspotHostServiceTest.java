// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class HotspotHostServiceTest {
    @Test
    public void nextBackoffDoublesAndCapsAtThirtySeconds() {
        assertEquals(3_000L, HotspotHostService.nextBackoffMs(0));
        assertEquals(3_000L, HotspotHostService.nextBackoffMs(1));
        assertEquals(6_000L, HotspotHostService.nextBackoffMs(2));
        assertEquals(12_000L, HotspotHostService.nextBackoffMs(3));
        assertEquals(24_000L, HotspotHostService.nextBackoffMs(4));
        assertEquals(30_000L, HotspotHostService.nextBackoffMs(5));
        assertEquals(30_000L, HotspotHostService.nextBackoffMs(100));
    }

    @Test
    public void shouldListenTracksHostOtpAndRelayFlags() {
        FakeContext ctx = new FakeContext();
        assertFalse(HotspotHostService.shouldListen(ctx));

        HotspotPeerStore.setHostEnabled(ctx, true);
        assertTrue(HotspotHostService.shouldListen(ctx));
        HotspotPeerStore.setHostEnabled(ctx, false);
        assertFalse(HotspotHostService.shouldListen(ctx));

        OtpForwarder.setOtpForwardEnabled(ctx, true);
        assertTrue(HotspotHostService.shouldListen(ctx));
        OtpForwarder.setOtpForwardEnabled(ctx, false);
        assertFalse(HotspotHostService.shouldListen(ctx));

        CallRelayManager.setRelayEnabled(ctx, true);
        assertTrue(HotspotHostService.shouldListen(ctx));
    }

    @Test
    public void isOtpAllowedRequiresBothToggleAndApprovedPeer() {
        FakeContext ctx = new FakeContext();
        String mac = "AA:BB:CC:DD:EE:01";
        String key = WifiCrypto.encodeKey(WifiCrypto.newKey());
        WifiPeerStore.finishSync(ctx, mac, WifiPeerStore.formatSync(
                new WifiPeerStore.SyncMessage(key, mac, "11:22:33:44:55:66", "S24",
                        "", "", WifiPeerTransport.PORT)),
                new WifiPeerStore.Addresses("", ""), 1_700_000_000_000L);

        // OTP toggle off -> denied even if approved.
        WifiPeerStore.setRelayAllowed(ctx, mac, true);
        assertFalse(HotspotHostService.isOtpAllowed(ctx, mac));

        // OTP toggle on + approved -> allowed.
        OtpForwarder.setOtpForwardEnabled(ctx, true);
        assertTrue(HotspotHostService.isOtpAllowed(ctx, mac));

        // Explicit pause -> denied even with OTP toggle on.
        WifiPeerStore.setRelayAllowed(ctx, mac, false);
        assertFalse(HotspotHostService.isOtpAllowed(ctx, mac));
    }

    @Test
    public void commandDedupeBlocksImmediateDuplicatesWithoutBlockingRetriesOrStatus() {
        HotspotHostService.CommandDedupe dedupe = new HotspotHostService.CommandDedupe();
        long t = 1_700_000_000_000L;

        // First trigger runs; duplicate within 4.5s window from same MAC is skipped.
        assertFalse(dedupe.shouldSkip("AA:BB:CC:DD:EE:01", HotspotProtocol.CMD_ON, t));
        assertTrue(dedupe.shouldSkip("aa:bb:cc:dd:ee:01", HotspotProtocol.CMD_ON, t + 1_500L));
        // Different command or different peer is not skipped.
        assertFalse(dedupe.shouldSkip("AA:BB:CC:DD:EE:01", HotspotProtocol.CMD_OFF, t + 1_500L));
        assertFalse(dedupe.shouldSkip("AA:BB:CC:DD:EE:02", HotspotProtocol.CMD_ON, t + 1_500L));
        // Ring is also deduped within the window.
        assertFalse(dedupe.shouldSkip("AA:BB:CC:DD:EE:01", PhoneRinger.CMD_RING, t));
        assertTrue(dedupe.shouldSkip("AA:BB:CC:DD:EE:01", PhoneRinger.CMD_RING, t + 4_000L));
        // Deliberate retry after the window runs normally.
        assertFalse(dedupe.shouldSkip("AA:BB:CC:DD:EE:01", HotspotProtocol.CMD_ON,
                t + HotspotHostService.COMMAND_DEDUPE_MS + 1L));
        // STATUS is never deduped.
        assertFalse(dedupe.shouldSkip("AA:BB:CC:DD:EE:01", HotspotProtocol.CMD_STATUS, t));
        assertFalse(dedupe.shouldSkip("AA:BB:CC:DD:EE:01", HotspotProtocol.CMD_STATUS, t + 10L));
    }
}
