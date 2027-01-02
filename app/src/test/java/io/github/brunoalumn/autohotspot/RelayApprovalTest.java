// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public final class RelayApprovalTest {
    private static void syncPeer(FakeContext ctx, String mac, String name, boolean clientOnly) {
        String key = WifiCrypto.encodeKey(WifiCrypto.newKey());
        String line = WifiPeerStore.formatSync(new WifiPeerStore.SyncMessage(
                key, mac, "11:22:33:44:55:66", name, "", "", WifiPeerTransport.PORT, clientOnly));
        WifiPeerStore.answerSync(ctx, mac, line, "Host", new WifiPeerStore.Addresses("", ""),
                1_700_000_000_000L);
    }

    @Test
    public void returnsNullWhenNeitherRelayNorOtpIsEnabled() {
        FakeContext ctx = new FakeContext();
        syncPeer(ctx, "AA:BB:CC:DD:EE:01", "S24", false);
        assertNull(RelayApproval.next(ctx));
    }

    @Test
    public void surfacesPendingPeersForRelayOrOtpAndSkipsDecidedOrClientOnlyPeers() {
        FakeContext ctx = new FakeContext();
        syncPeer(ctx, "AA:BB:CC:DD:EE:01", "Mac", true);
        syncPeer(ctx, "AA:BB:CC:DD:EE:02", "Flip5", false);
        syncPeer(ctx, "AA:BB:CC:DD:EE:03", "Find N5", false);

        // Enabling OTP forwarding alone surfaces the first non-clientOnly pending peer.
        OtpForwarder.setOtpForwardEnabled(ctx, true);
        WifiPeerStore.Link next = RelayApproval.next(ctx);
        assertNotNull(next);
        assertEquals("AA:BB:CC:DD:EE:02", next.mac);

        // Approving Flip5 moves to Find N5.
        WifiPeerStore.setRelayAllowed(ctx, "AA:BB:CC:DD:EE:02", true);
        next = RelayApproval.next(ctx);
        assertNotNull(next);
        assertEquals("AA:BB:CC:DD:EE:03", next.mac);

        // Pausing Find N5 settles everyone; even with Call relay enabled, nothing remains.
        WifiPeerStore.setRelayAllowed(ctx, "AA:BB:CC:DD:EE:03", false);
        CallRelayManager.setRelayEnabled(ctx, true);
        assertNull(RelayApproval.next(ctx));
    }
}
