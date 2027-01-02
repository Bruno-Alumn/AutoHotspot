// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.github.brunoalumn.autohotspot.PeerRelayClient.Route;
import io.github.brunoalumn.autohotspot.WifiLinkTest.Result;
import io.github.brunoalumn.autohotspot.WifiLinkTest.Verdict;
import io.github.brunoalumn.autohotspot.WifiPeerTransport.PeerKey;
import io.github.brunoalumn.autohotspot.WifiPeerTransport.Probe;
import io.github.brunoalumn.autohotspot.WifiPeerTransport.Server;
import java.net.ServerSocket;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.After;
import org.junit.Test;

public final class WifiLinkTestTest {
    private static final String SAMSUNG = "AA:BB:CC:DD:EE:01";
    private static final String OPPO = "AA:BB:CC:DD:EE:02";

    private final FakeContext oppo = new FakeContext();
    private final List<String> handled = new CopyOnWriteArrayList<>();
    private Server server;

    @After
    public void stop() {
        if (server != null) server.close();
    }

    private static Probe answered(String ip, long ms) {
        return new Probe(Probe.Outcome.ANSWERED, "PONG:S24", ip, ms, 0L);
    }

    /** The Samsung listening on this machine, answering frames sealed with {@code key}. */
    private int listen(byte[] key, String reply) throws Exception {
        server = new Server(0, () -> List.of(new PeerKey(OPPO, "Find N5", SAMSUNG, key)),
                () -> "S24", new WifiCrypto.ReplayGuard(), (peer, fromName, payload, ip, requestId) -> {
                    handled.add(payload);
                    return reply;
                });
        server.start();
        for (int i = 0; i < 100 && server.boundPort() < 0; i++) Thread.sleep(20L);
        assertTrue(server.boundPort() > 0);
        return server.boundPort();
    }

    /** What the OPPO keeps about the Samsung after a sync. */
    private void link(byte[] key, String host, int port) {
        WifiPeerStore.update(oppo, SAMSUNG, l -> {
            l.name = "S24";
            l.key = WifiCrypto.encodeKey(key);
            l.selfMac = OPPO;
            l.customHost = host;
            l.port = port;
            l.syncedAtMs = 1L;
        });
    }

    // ── Wording ──

    @Test
    public void saysWhichLinkAnsweredAndHowFast() {
        Result tailscale = WifiLinkTest.judge(answered("100.101.1.2", 42L));
        assertEquals("Reachable via Tailscale · 42 ms", tailscale.text);
        assertEquals(Verdict.REACHABLE, tailscale.verdict);
        assertEquals(Route.TAILSCALE, tailscale.route);
        assertEquals(42L, tailscale.roundTripMs);
        assertTrue(tailscale.isReachable());

        Result home = WifiLinkTest.judge(answered("192.168.1.20", 8L));
        assertEquals("Reachable via Home Wi-Fi · 8 ms", home.text);
        assertEquals(Route.LAN, home.route);

        assertEquals("Reachable via Tailscale · 17 ms",
                WifiLinkTest.judge(answered("fd7a:115c:a1e0::1", 17L)).text);
    }

    @Test
    public void anyAnswerTheKeyOpensProvesTheLink() {
        // A phone that isn't sharing its hotspot turns the PING down, over a link that works.
        Result r = WifiLinkTest.judge(new Probe(Probe.Outcome.ANSWERED, "ERR:HOST_DISABLED",
                "192.168.1.20", 12L, 0L));
        assertTrue(r.isReachable());
        assertEquals("Reachable via Home Wi-Fi · 12 ms", r.text);
    }

    @Test
    public void formatsLatency() {
        assertEquals("<1 ms", WifiLinkTest.latency(0L));
        assertEquals("1 ms", WifiLinkTest.latency(1L));
        assertEquals("999 ms", WifiLinkTest.latency(999L));
        assertEquals("3840 ms", WifiLinkTest.latency(3_840L));
        assertEquals("12 s", WifiLinkTest.latency(12_400L));
        // A negative reading can't come out of the transport, and still reads sanely.
        assertEquals("<1 ms", WifiLinkTest.latency(new Probe(Probe.Outcome.ANSWERED, "", "", -5L,
                0L).roundTripMs));
    }

    @Test
    public void aSilentPhoneThatIsThereMeansTheKeysDiffer() {
        Result r = WifiLinkTest.judge(Probe.silent("192.168.1.20"));
        assertEquals(Verdict.KEY_MISMATCH, r.verdict);
        assertEquals("Key mismatch — sync over Bluetooth", r.text);
        assertEquals(Route.NONE, r.route);
        assertFalse(r.isReachable());
    }

    @Test
    public void noConnectionAtAllIsUnreachable() {
        Result r = WifiLinkTest.judge(Probe.silent(null));
        assertEquals(Verdict.UNREACHABLE, r.verdict);
        assertEquals("Unreachable — check Wi-Fi or Tailscale on both phones", r.text);
        assertFalse(r.isReachable());
    }

    @Test
    public void saysHowFarApartTheClocksAre() {
        Result behind = WifiLinkTest.judge(new Probe(Probe.Outcome.CLOCK_SKEW,
                WifiPeerTransport.ERR_CLOCK_SKEW, "192.168.1.20", 9L, 5 * 60_000L + 2_000L));
        assertEquals(Verdict.CLOCK_SKEW, behind.verdict);
        assertEquals("Clock skew — the clocks are 5 min apart. Set both phones to automatic time.",
                behind.text);
        assertFalse(behind.isReachable());
        assertEquals(Route.NONE, behind.route);
        // Ahead or behind reads the same: the user can't tell which clock is right either.
        assertEquals(behind.text, WifiLinkTest.judge(new Probe(Probe.Outcome.CLOCK_SKEW,
                WifiPeerTransport.ERR_CLOCK_SKEW, "192.168.1.20", 9L, -5 * 60_000L)).text);
    }

    @Test
    public void formatsATimeSpanRoughly() {
        assertEquals("under a minute", WifiLinkTest.span(10_000L));
        assertEquals("2 min", WifiLinkTest.span(125_000L));
        assertEquals("89 min", WifiLinkTest.span(89 * 60_000L));
        assertEquals("2 h", WifiLinkTest.span(100 * 60_000L));
        assertEquals("47 h", WifiLinkTest.span(47 * 3_600_000L));
        assertEquals("3 days", WifiLinkTest.span(72 * 3_600_000L));
        assertEquals("365 days", WifiLinkTest.span(365L * 24 * 3_600_000L));
    }

    @Test
    public void everyVerdictStartsWithWhatItIs() {
        assertTrue(WifiLinkTest.judge(answered("10.0.0.2", 1L)).text.startsWith("Reachable via "));
        assertTrue(WifiLinkTest.judge(Probe.silent("10.0.0.2")).text.startsWith("Key mismatch"));
        assertTrue(WifiLinkTest.judge(Probe.silent(null)).text.startsWith("Unreachable"));
        assertTrue(WifiLinkTest.judge(new Probe(Probe.Outcome.CLOCK_SKEW, "", "", 0L, 0L)).text
                .startsWith("Clock skew"));
        assertTrue(WifiLinkTest.unsent(Verdict.NOT_SYNCED).text.startsWith("Not synced yet"));
        assertTrue(WifiLinkTest.unsent(Verdict.NO_ADDRESS).text.startsWith("No address yet"));
    }

    // ── The whole test, against a phone on this machine ──

    @Test
    public void aPhoneThatNeverSyncedIsNotTested() {
        Result r = WifiLinkTest.run(oppo, SAMSUNG);
        assertEquals(Verdict.NOT_SYNCED, r.verdict);
        assertEquals("Not synced yet — sync over Bluetooth", r.text);
        assertFalse(r.isReachable());
    }

    @Test
    public void aSyncedPhoneWithoutAnAddressSaysSo() {
        link(WifiCrypto.newKey(), "", 47831);
        Result r = WifiLinkTest.run(oppo, SAMSUNG);
        assertEquals(Verdict.NO_ADDRESS, r.verdict);
        assertEquals("No address yet — sync while both phones are on Wi-Fi or Tailscale", r.text);
    }

    @Test
    public void reachesASyncedPhoneAndTimesIt() throws Exception {
        byte[] key = WifiCrypto.newKey();
        link(key, "127.0.0.1", listen(key, "PONG:S24"));
        Result r = WifiLinkTest.run(oppo, SAMSUNG.toLowerCase());
        assertEquals(Verdict.REACHABLE, r.verdict);
        assertTrue(r.text, r.text.matches("Reachable via Tailscale · (<1|\\d+) ms"));
        assertTrue(String.valueOf(r.roundTripMs), r.roundTripMs >= 0L && r.roundTripMs < 4_000L);
        assertEquals(List.of("PING"), handled);
    }

    @Test
    public void aPhoneThatTurnsThePingDownIsStillReachable() throws Exception {
        byte[] key = WifiCrypto.newKey();
        link(key, "127.0.0.1", listen(key, "ERR:HOST_DISABLED"));
        assertTrue(WifiLinkTest.run(oppo, SAMSUNG).isReachable());
    }

    @Test
    public void aKeyTheOtherPhoneNoLongerHasIsAMismatch() throws Exception {
        link(WifiCrypto.newKey(), "127.0.0.1", listen(WifiCrypto.newKey(), "PONG:S24"));
        Result r = WifiLinkTest.run(oppo, SAMSUNG);
        assertEquals(Verdict.KEY_MISMATCH, r.verdict);
        assertEquals("Key mismatch — sync over Bluetooth", r.text);
        assertTrue(handled.isEmpty());
    }

    @Test
    public void aPhoneThatIsNotListeningIsUnreachable() throws Exception {
        int closed;
        try (ServerSocket taken = new ServerSocket(0)) {
            closed = taken.getLocalPort();
        }
        link(WifiCrypto.newKey(), "127.0.0.1", closed);
        Result r = WifiLinkTest.run(oppo, SAMSUNG);
        assertEquals(Verdict.UNREACHABLE, r.verdict);
        assertEquals("Unreachable — check Wi-Fi or Tailscale on both phones", r.text);
    }

    @Test
    public void aTestDoesNotChangeTheLinkItTested() throws Exception {
        byte[] key = WifiCrypto.newKey();
        int port = listen(key, "PONG:S24");
        link(key, "127.0.0.1", port);
        WifiLinkTest.run(oppo, SAMSUNG);
        WifiPeerStore.Link after = WifiPeerStore.find(oppo, SAMSUNG);
        assertEquals("127.0.0.1", after.customHost);
        assertEquals(port, after.port);
        assertEquals(WifiCrypto.encodeKey(key), after.key);
        assertEquals("", after.lanIp);
        assertEquals("", after.tailscaleIp);
    }
}
