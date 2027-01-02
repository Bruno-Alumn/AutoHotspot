// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;

public final class HotspotPeerStoreTest {
    private static final String MAC_A = "AA:BB:CC:DD:EE:01";
    private static final String MAC_B = "AA:BB:CC:DD:EE:02";

    @Test
    public void savesUpdatesAndRemovesPeersCaseInsensitively() {
        FakeContext ctx = new FakeContext();
        assertTrue(HotspotPeerStore.loadPeers(ctx).isEmpty());

        HotspotPeerStore.savePeer(ctx, new HotspotPeerStore.Peer("S24 Ultra", MAC_A, "MyAP", "pw"));
        HotspotPeerStore.savePeer(ctx, new HotspotPeerStore.Peer("Z Flip5", MAC_B, "", ""));
        assertEquals(2, HotspotPeerStore.loadPeers(ctx).size());

        // Saving the same address in lowercase updates the existing entry in place.
        HotspotPeerStore.savePeer(ctx, new HotspotPeerStore.Peer("S24", MAC_A.toLowerCase(), "AP2", ""));
        List<HotspotPeerStore.Peer> peers = HotspotPeerStore.loadPeers(ctx);
        assertEquals(2, peers.size());
        assertEquals("S24", peers.get(0).name);
        assertEquals("AP2", peers.get(0).ssid);

        HotspotPeerStore.removePeer(ctx, MAC_A.toLowerCase());
        peers = HotspotPeerStore.loadPeers(ctx);
        assertEquals(1, peers.size());
        assertEquals(MAC_B, peers.get(0).btAddress);
    }

    @Test
    public void sanitizesDeviceRoleAndHostEnabled() {
        FakeContext ctx = new FakeContext();
        assertEquals(HotspotPeerStore.ROLE_UNSET, HotspotPeerStore.getDeviceRole(ctx));
        assertFalse(HotspotPeerStore.isHostEnabled(ctx));

        HotspotPeerStore.setDeviceRole(ctx, HotspotPeerStore.ROLE_HOST);
        assertEquals(HotspotPeerStore.ROLE_HOST, HotspotPeerStore.getDeviceRole(ctx));
        HotspotPeerStore.setDeviceRole(ctx, "invalid_role");
        assertEquals(HotspotPeerStore.ROLE_UNSET, HotspotPeerStore.getDeviceRole(ctx));

        HotspotPeerStore.setHostEnabled(ctx, true);
        assertTrue(HotspotPeerStore.isHostEnabled(ctx));
        HotspotPeerStore.setHostEnabled(ctx, false);
        assertFalse(HotspotPeerStore.isHostEnabled(ctx));
    }

    @Test
    public void cachesAndClearsPeerStatus() {
        FakeContext ctx = new FakeContext();
        long now = 1_790_000_000_000L;
        assertNull(HotspotPeerStore.loadPeerStatus(ctx, MAC_A));

        HotspotProtocol.HostStatus s = new HotspotProtocol.HostStatus(
                "S24", true, true, 18.5, 100.0, 9, 77, false, now, 28, "5G", 3);
        HotspotPeerStore.savePeerStatus(ctx, MAC_A, s);
        HotspotProtocol.HostStatus loaded = HotspotPeerStore.loadPeerStatus(ctx, MAC_A.toLowerCase());
        assertNotNull(loaded);
        assertEquals(18.5, loaded.remainingGb, 0.01);
        assertEquals(77, loaded.batteryPct);
        assertEquals("5G", loaded.netType);
        assertEquals(3, loaded.signalBars);

        HotspotPeerStore.clearPeerStatus(ctx, MAC_A);
        assertNull(HotspotPeerStore.loadPeerStatus(ctx, MAC_A));
    }
}
