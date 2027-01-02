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

    @Test
    public void shortMessageStripsAdviceAfterEmDashAndHandlesNull() {
        assertEquals("Couldn't connect", AutoHotspotWidgetProvider.shortMessage(null));
        assertEquals("Couldn't reach S24", AutoHotspotWidgetProvider.shortMessage(
                "Couldn't reach S24 — make sure Bluetooth and Remote wake are on there."));
        assertEquals("Turn on Bluetooth first",
                AutoHotspotWidgetProvider.shortMessage("Turn on Bluetooth first"));
    }

    @Test
    public void hasSyncedWifiPeerRequiresKeyAndHost() {
        FakeContext ctx = new FakeContext();
        String mac = "AA:BB:CC:DD:EE:01";
        java.util.List<HotspotPeerStore.Peer> peers = java.util.Collections.singletonList(
                new HotspotPeerStore.Peer("S24", mac, "", ""));
        org.junit.Assert.assertFalse(AutoHotspotWidgetProvider.hasSyncedWifiPeer(ctx, peers));

        String key = WifiCrypto.encodeKey(WifiCrypto.newKey());
        // Synced without any known host is not usable.
        WifiPeerStore.answerSync(ctx, mac, WifiPeerStore.formatSync(
                new WifiPeerStore.SyncMessage(key, mac, "11:22:33:44:55:66", "S24",
                        "", "", WifiPeerTransport.PORT)), "Host",
                new WifiPeerStore.Addresses("", ""), 1_700_000_000_000L);
        org.junit.Assert.assertFalse(AutoHotspotWidgetProvider.hasSyncedWifiPeer(ctx, peers));

        // Synced with a Tailscale address is usable.
        WifiPeerStore.answerSync(ctx, mac, WifiPeerStore.formatSync(
                new WifiPeerStore.SyncMessage(key, mac, "11:22:33:44:55:66", "S24",
                        "100.101.1.2", "", WifiPeerTransport.PORT)), "Host",
                new WifiPeerStore.Addresses("", ""), 1_700_000_000_000L);
        org.junit.Assert.assertTrue(AutoHotspotWidgetProvider.hasSyncedWifiPeer(ctx, peers));
    }

    @Test
    public void statusTextPrecedenceHandlesEmptyActiveWakeAndNotSeen() {
        FakeContext ctx = new FakeContext();
        long now = 1_700_000_000_000L;
        assertEquals("", AutoHotspotWidgetProvider.statusText(
                ctx, java.util.Collections.emptyList(), now));
        HotspotPeerStore.Peer peer = new HotspotPeerStore.Peer(
                "Galaxy S24", "AA:BB:CC:DD:EE:01", "", "");
        java.util.List<HotspotPeerStore.Peer> peers = java.util.Collections.singletonList(peer);
        assertEquals("Not seen yet", AutoHotspotWidgetProvider.statusText(ctx, peers, now));

        UiPrefs.recordWake(ctx, peer.btAddress, now - 5_000L);
        assertEquals("Wake sent · S24", AutoHotspotWidgetProvider.statusText(ctx, peers, now));
    }
}
