// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.brunoalumn.autohotspot.WifiPeerStore.Addresses;
import io.github.brunoalumn.autohotspot.WifiPeerStore.Link;
import io.github.brunoalumn.autohotspot.WifiPeerStore.SyncMessage;
import java.util.List;
import org.junit.Test;

public final class WifiPeerStoreTest {
    private static final long NOW = 1_790_000_000_000L;
    private static final String SAMSUNG = "AA:BB:CC:DD:EE:01";
    private static final String OPPO = "AA:BB:CC:DD:EE:02";
    private static final Addresses SAMSUNG_AT = new Addresses("100.101.1.1", "192.168.1.20");
    private static final Addresses OPPO_AT = new Addresses("100.101.1.2", "");

    private final FakeContext samsung = new FakeContext();
    private final FakeContext oppo = new FakeContext();

    private static String[] nic(String name, String ip) {
        return new String[] {name, ip};
    }

    @Test
    public void knowsTailscalesRange() {
        for (String ip : new String[] {"100.64.0.0", "100.64.0.1", "100.100.100.100",
                "100.127.255.255"}) assertTrue(ip, WifiPeerStore.isTailscaleIp(ip));
        for (String ip : new String[] {"100.63.255.255", "100.128.0.0", "101.64.0.1", "10.64.0.1",
                "192.168.1.1", "100.64.0", "100.64.0.256", "100.64.0.1.5", "100.64.0.1 ", "",
                "fd7a:115c:a1e0::1", null}) assertFalse(ip, WifiPeerStore.isTailscaleIp(ip));
    }

    @Test
    public void knowsHomeNetworks() {
        for (String ip : new String[] {"10.0.0.5", "172.16.0.1", "172.31.255.1", "192.168.43.1"}) {
            assertTrue(ip, WifiPeerStore.isPrivateLanIp(ip));
        }
        for (String ip : new String[] {"172.15.0.1", "172.32.0.1", "192.169.1.1", "8.8.8.8",
                "127.0.0.1", "100.64.0.1", null}) assertFalse(ip, WifiPeerStore.isPrivateLanIp(ip));
    }

    @Test
    public void readsItsOwnAddresses() {
        Addresses a = WifiPeerStore.pickAddresses(List.of(nic("lo", "127.0.0.1"),
                nic("rmnet0", "100.70.1.1"), nic("swlan0", "192.168.43.1"),
                nic("wlan0", "192.168.1.20"), nic("tun0", "100.101.1.1")));
        assertEquals("100.101.1.1", a.tailscaleIp);
        assertEquals("192.168.1.20", a.lanIp);
    }

    @Test
    public void aCarrierOrAnotherVpnIsNotTailscale() {
        Addresses a = WifiPeerStore.pickAddresses(List.of(
                nic("rmnet_data0", "100.70.1.1"), nic("tun0", "10.8.0.2")));
        assertEquals("", a.tailscaleIp);
        assertEquals("", a.lanIp);
    }

    @Test
    public void keepsLinksAcrossRestarts() {
        WifiPeerStore.update(samsung, OPPO.toLowerCase(), l -> {
            l.name = "Find N5";
            l.key = WifiCrypto.encodeKey(new byte[32]);
            l.selfMac = SAMSUNG;
            l.tailscaleIp = "100.101.1.2";
            l.lanIp = "192.168.1.30";
            l.customHost = "find.tail.ts.net";
            l.port = 5000;
            l.syncedAtMs = NOW;
            l.sentAddresses = "a|b";
            l.relayPaused = true;
        });
        Link l = WifiPeerStore.find(samsung, OPPO);
        assertEquals(OPPO, l.mac);
        assertEquals("Find N5", l.name);
        assertEquals(SAMSUNG, l.selfMac);
        assertEquals(List.of("find.tail.ts.net", "192.168.1.30", "100.101.1.2"), l.hosts());
        assertEquals(5000, l.port);
        assertEquals("a|b", l.sentAddresses);
        assertTrue(l.relayPaused);
        assertTrue(l.isSynced());
        WifiPeerStore.remove(samsung, OPPO);
        assertNull(WifiPeerStore.find(samsung, OPPO));
    }

    @Test
    public void unreadableStorageIsEmpty() {
        for (String raw : new String[] {null, "", "{", "[1,{}]", "[{\"name\":\"x\"}]"}) {
            assertTrue(WifiPeerStore.parseLinks(raw).isEmpty());
        }
    }

    @Test
    public void syncMessageRoundTrips() {
        String key = WifiCrypto.encodeKey(WifiCrypto.newKey());
        String line = WifiPeerStore.formatSync(new SyncMessage(key, SAMSUNG, OPPO, "S24 \"Ñ\"",
                "100.101.1.1", "192.168.1.20", 47831));
        assertTrue(line.startsWith("WIFI_SYNC:{"));
        SyncMessage m = WifiPeerStore.parseSync(line + "\n");
        assertEquals(key, m.key);
        assertEquals(SAMSUNG, m.mac);
        assertEquals(OPPO, m.peerMac);
        assertEquals("S24 \"Ñ\"", m.name);
        assertEquals("100.101.1.1", m.tailscaleIp);
        assertEquals("192.168.1.20", m.lanIp);
        assertEquals(47831, m.port);
    }

    @Test
    public void syncRejectsBadKeysAndDropsBadAddresses() {
        for (String line : new String[] {null, "PING", "WIFI_SYNC:", "WIFI_SYNC:{}",
                "WIFI_SYNC:{\"key\":\"abc\"}", "ERR:HOST_DISABLED"}) {
            assertNull(line, WifiPeerStore.parseSync(line));
        }
        SyncMessage m = WifiPeerStore.parseSync("WIFI_SYNC:{\"key\":\""
                + WifiCrypto.encodeKey(new byte[32])
                + "\",\"tailscaleIp\":\"8.8.8.8\",\"lanIp\":\"evil.example\",\"port\":99999}");
        assertEquals("", m.tailscaleIp);
        assertEquals("", m.lanIp);
        assertEquals(WifiPeerTransport.PORT, m.port);
    }

    private void syncFromOppo() {
        String request = WifiPeerStore.beginSync(oppo, SAMSUNG, "Find N5", OPPO_AT);
        String reply = WifiPeerStore.answerSync(samsung, OPPO, request, "S24", SAMSUNG_AT, NOW);
        assertTrue(WifiPeerStore.finishSync(oppo, SAMSUNG, reply, OPPO_AT, NOW));
    }

    @Test
    public void oneExchangeLinksBothPhones() {
        syncFromOppo();
        Link atOppo = WifiPeerStore.find(oppo, SAMSUNG);
        Link atSamsung = WifiPeerStore.find(samsung, OPPO);
        assertTrue(atOppo.isSynced() && atSamsung.isSynced());
        assertEquals(atOppo.key, atSamsung.key);
        assertEquals("S24", atOppo.name);
        assertEquals(List.of("192.168.1.20", "100.101.1.1"), atOppo.hosts());
        assertEquals(List.of("100.101.1.2"), atSamsung.hosts());
        // Android hides a phone's own address, so each learns it from the other.
        assertEquals(OPPO, atOppo.selfMac);
        assertEquals(SAMSUNG, atSamsung.selfMac);
    }

    @Test
    public void syncingAtTheSameMomentStillAgrees() {
        String fromOppo = WifiPeerStore.beginSync(oppo, SAMSUNG, "Find N5", OPPO_AT);
        String fromSamsung = WifiPeerStore.beginSync(samsung, OPPO, "S24", SAMSUNG_AT);
        String toOppo = WifiPeerStore.answerSync(samsung, OPPO, fromOppo, "S24", SAMSUNG_AT, NOW);
        String toSamsung = WifiPeerStore.answerSync(oppo, SAMSUNG, fromSamsung, "Find N5", OPPO_AT, NOW);
        assertTrue(WifiPeerStore.finishSync(oppo, SAMSUNG, toOppo, OPPO_AT, NOW));
        assertTrue(WifiPeerStore.finishSync(samsung, OPPO, toSamsung, SAMSUNG_AT, NOW));
        assertEquals(WifiPeerStore.find(oppo, SAMSUNG).key, WifiPeerStore.find(samsung, OPPO).key);
    }

    @Test
    public void reinstallingOnePhoneRecovers() {
        syncFromOppo();
        WifiPeerStore.remove(oppo, SAMSUNG);
        syncFromOppo();
        assertEquals(WifiPeerStore.find(oppo, SAMSUNG).key, WifiPeerStore.find(samsung, OPPO).key);
    }

    @Test
    public void syncingAgainKeepsWhatTheUserSetAndTheLastKnownAddress() {
        syncFromOppo();
        WifiPeerStore.update(samsung, OPPO, l -> {
            l.customHost = "find.tail.ts.net";
            l.relayPaused = true;
        });
        String request = WifiPeerStore.beginSync(oppo, SAMSUNG, "Find N5", new Addresses("", ""));
        WifiPeerStore.answerSync(samsung, OPPO, request, "S24", SAMSUNG_AT, NOW + 1L);
        Link l = WifiPeerStore.find(samsung, OPPO);
        assertEquals(List.of("find.tail.ts.net", "100.101.1.2"), l.hosts());
        assertTrue(l.relayPaused);
    }

    @Test
    public void anOldVersionDoesNotCountAsSynced() {
        WifiPeerStore.beginSync(oppo, SAMSUNG, "Find N5", OPPO_AT);
        assertFalse(WifiPeerStore.finishSync(oppo, SAMSUNG, "ERR:HOST_DISABLED", OPPO_AT, NOW));
        assertFalse(WifiPeerStore.find(oppo, SAMSUNG).isSynced());
    }

    @Test
    public void followsAChangedAddress() {
        syncFromOppo();
        WifiPeerStore.noteAddress(oppo, SAMSUNG, "192.168.1.77");
        WifiPeerStore.noteAddress(oppo, SAMSUNG, "100.99.9.9");
        WifiPeerStore.noteAddress(oppo, SAMSUNG, "8.8.8.8");
        assertEquals(List.of("192.168.1.77", "100.99.9.9"), WifiPeerStore.find(oppo, SAMSUNG).hosts());
        WifiPeerStore.noteAddress(oppo, "AA:BB:CC:DD:EE:09", "192.168.1.5");
        assertNull(WifiPeerStore.find(oppo, "AA:BB:CC:DD:EE:09"));
    }

    @Test
    public void sharesWithSavedAndSyncedPhonesExceptPausedOnes() {
        assertTrue(WifiPeerStore.relayTargets(samsung).isEmpty());
        // A phone that only sends never adds others; syncing is what tells it about them.
        syncFromOppo();
        assertTrue("syncing is not consent", WifiPeerStore.relayTargets(samsung).isEmpty());
        assertFalse(WifiPeerStore.mayRelay(samsung, OPPO));
        assertEquals(1, WifiPeerStore.awaitingApproval(samsung).size());
        WifiPeerStore.setRelayAllowed(samsung, OPPO, true);
        assertTrue(WifiPeerStore.awaitingApproval(samsung).isEmpty());
        assertTrue(WifiPeerStore.mayRelay(samsung, OPPO));
        assertEquals(List.of(OPPO), WifiPeerStore.relayTargets(samsung));
        HotspotPeerStore.savePeer(samsung, new HotspotPeerStore.Peer("Oppo", OPPO, "", ""));
        assertEquals(List.of(OPPO), WifiPeerStore.relayTargets(samsung));
        assertEquals("Oppo", WifiPeerStore.displayName(samsung, OPPO, "x"));
        WifiPeerStore.update(samsung, OPPO, l -> l.relayPaused = true);
        assertTrue(WifiPeerStore.relayTargets(samsung).isEmpty());
        assertTrue(WifiPeerStore.isRelayPaused(samsung, OPPO));
    }

    @Test
    public void aNoIsNotAskedAgain() {
        syncFromOppo();
        WifiPeerStore.setRelayAllowed(samsung, OPPO, false);
        syncFromOppo();
        assertTrue(WifiPeerStore.awaitingApproval(samsung).isEmpty());
        assertFalse(WifiPeerStore.mayRelay(samsung, OPPO));
    }

    @Test
    public void aRemovedPhoneNeedsANewYes() {
        syncFromOppo();
        WifiPeerStore.setRelayAllowed(samsung, OPPO, true);
        WifiPeerStore.remove(samsung, OPPO);
        assertTrue(WifiPeerStore.peerKeys(samsung).isEmpty());
        syncFromOppo();
        assertFalse(WifiPeerStore.mayRelay(samsung, OPPO));
    }

    @Test
    public void unpairingDropsTheKey() {
        syncFromOppo();
        WifiPeerStore.keepOnly(samsung, java.util.Set.of(OPPO));
        assertEquals(1, WifiPeerStore.peerKeys(samsung).size());
        WifiPeerStore.keepOnly(samsung, java.util.Set.of());
        assertTrue(WifiPeerStore.peerKeys(samsung).isEmpty());
    }

    @Test
    public void checksTypedAddresses() {
        assertNull(WifiPeerStore.hostError(null));
        for (String ok : new String[] {"", "100.101.1.1", "s24", "s24.tail1234.ts.net",
                "fd7a:115c:a1e0::1", "::1", "::ffff:192.168.1.20",
                "2001:db8:85a3:0:0:8a2e:370:7334"}) {
            assertNull(ok, WifiPeerStore.hostError(ok));
        }
        for (String bad : new String[] {"300.1.1.1", "1.2.3", "http://s24", "s24:47831", "a b",
                "-x", "s24/x", ":", ":::", "cafe:47831", "fd7a::1::2", "fd7a:115c:a1e0::1:"}) {
            assertNotNull(bad, WifiPeerStore.hostError(bad));
        }
    }

    @Test
    public void clampsOutOfRangePersistedPort() {
        List<Link> parsed = WifiPeerStore.parseLinks(
                "[{\"mac\":\"AA:BB:CC:DD:EE:01\",\"port\":0},{\"mac\":\"AA:BB:CC:DD:EE:02\",\"port\":99999}]");
        assertEquals(2, parsed.size());
        assertEquals(WifiPeerTransport.PORT, parsed.get(0).port);
        assertEquals(WifiPeerTransport.PORT, parsed.get(1).port);
    }

    @Test
    public void otpRequiresPeerApprovalJustLikeCallsAndTexts() {
        OtpForwarder.setOtpForwardEnabled(samsung, true);
        syncFromOppo();
        assertFalse("unapproved synced peer must not push OTPs",
                HotspotHostService.isOtpAllowed(samsung, OPPO));
        WifiPeerStore.setRelayAllowed(samsung, OPPO, true);
        assertTrue(HotspotHostService.isOtpAllowed(samsung, OPPO));
        WifiPeerStore.setRelayAllowed(samsung, OPPO, false);
        assertFalse(HotspotHostService.isOtpAllowed(samsung, OPPO));
    }

    @Test
    public void explicitRelayPauseSurvivesUnpairForSavedHotspotPeers() {
        HotspotPeerStore.savePeer(samsung, new HotspotPeerStore.Peer("Oppo", OPPO, "", ""));
        syncFromOppo();
        WifiPeerStore.setRelayAllowed(samsung, OPPO, false);
        assertFalse(WifiPeerStore.mayRelay(samsung, OPPO));

        // Unpair removes the link key, but must not silently re-enable relay for the saved peer.
        WifiPeerStore.keepOnly(samsung, java.util.Set.of());
        assertNull(WifiPeerStore.find(samsung, OPPO));
        assertFalse(WifiPeerStore.mayRelay(samsung, OPPO));
        assertTrue(WifiPeerStore.isRelayPaused(samsung, OPPO));

        // Re-syncing after re-pairing keeps relay paused until the user explicitly allows it.
        syncFromOppo();
        assertFalse(WifiPeerStore.mayRelay(samsung, OPPO));
        assertTrue(WifiPeerStore.awaitingApproval(samsung).isEmpty());

        WifiPeerStore.setRelayAllowed(samsung, OPPO, true);
        assertTrue(WifiPeerStore.mayRelay(samsung, OPPO));
        assertFalse(WifiPeerStore.isRelayPaused(samsung, OPPO));
    }

    @Test
    public void clientOnlyCompanionsDoNotTriggerRelayApprovalOrTargets() {
        String key = WifiCrypto.encodeKey(WifiCrypto.newKey());
        String macLine = WifiPeerStore.formatSync(new SyncMessage(
                key, "", SAMSUNG, "MacBook Pro", "", "", WifiPeerTransport.PORT, true));
        assertNotNull(WifiPeerStore.answerSync(samsung, OPPO, macLine, "S24", SAMSUNG_AT, NOW));
        Link link = WifiPeerStore.find(samsung, OPPO);
        assertNotNull(link);
        assertTrue(link.clientOnly);
        assertTrue(link.isSynced());
        assertTrue("client-only Mac must not trigger relay approval",
                WifiPeerStore.awaitingApproval(samsung).isEmpty());
        assertFalse("client-only Mac must not become a relay target",
                WifiPeerStore.mayRelay(samsung, OPPO));
    }

    @Test
    public void finishSyncDoesNotResurrectRemovedLink() {
        String request = WifiPeerStore.beginSync(oppo, SAMSUNG, "Find N5", OPPO_AT);
        String reply = WifiPeerStore.answerSync(samsung, OPPO, request, "S24", SAMSUNG_AT, NOW);
        WifiPeerStore.remove(oppo, SAMSUNG);
        assertFalse(WifiPeerStore.finishSync(oppo, SAMSUNG, reply, OPPO_AT, NOW));
        assertNull(WifiPeerStore.find(oppo, SAMSUNG));
    }

    @Test
    public void jsonNullFieldsDoNotBecomeLiteralNullStrings() {
        String key = WifiCrypto.encodeKey(new byte[32]);
        SyncMessage sync = WifiPeerStore.parseSync("WIFI_SYNC:{\"key\":\"" + key
                + "\",\"mac\":null,\"peerMac\":null,\"name\":null,\"tailscaleIp\":null,\"lanIp\":null}");
        assertNotNull(sync);
        assertEquals("", sync.mac);
        assertEquals("", sync.peerMac);
        assertEquals("", sync.name);
        assertEquals("", sync.tailscaleIp);
        assertEquals("", sync.lanIp);

        assertNull(WifiPeerStore.parseSync("WIFI_SYNC:{\"key\":null}"));
        assertTrue(WifiPeerStore.parseLinks("[{\"mac\":null}]").isEmpty());
        List<Link> links = WifiPeerStore.parseLinks(
                "[{\"mac\":\"" + OPPO + "\",\"name\":null,\"customHost\":null,\"lanIp\":null}]");
        assertEquals(1, links.size());
        assertEquals("", links.get(0).name);
        assertEquals("", links.get(0).customHost);
        assertEquals("", links.get(0).lanIp);
    }
}
