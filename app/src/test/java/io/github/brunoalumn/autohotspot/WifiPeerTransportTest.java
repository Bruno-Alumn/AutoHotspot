// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.brunoalumn.autohotspot.WifiCrypto.Envelope;
import io.github.brunoalumn.autohotspot.WifiPeerTransport.PeerKey;
import io.github.brunoalumn.autohotspot.WifiPeerTransport.Probe;
import io.github.brunoalumn.autohotspot.WifiPeerTransport.Reply;
import io.github.brunoalumn.autohotspot.WifiPeerTransport.Server;
import java.io.ByteArrayInputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** Real frames over real sockets, on this machine's loopback address. */
public final class WifiPeerTransportTest {
    private static final String SAMSUNG = "AA:BB:CC:DD:EE:01";
    private static final String OPPO = "AA:BB:CC:DD:EE:02";
    private static final byte[] KEY = WifiCrypto.newKey();
    private static final List<String> LOOPBACK = List.of("127.0.0.1");

    /** The Samsung as the OPPO knows it, and the other way round. */
    private final PeerKey samsung = new PeerKey(SAMSUNG, "S24", OPPO, KEY);
    private final PeerKey oppo = new PeerKey(OPPO, "Find N5", SAMSUNG, KEY);
    private final PeerKey stranger = new PeerKey("AA:BB:CC:DD:EE:09", "?", SAMSUNG, WifiCrypto.newKey());
    private final List<String> handled = new CopyOnWriteArrayList<>();
    private Server server;
    private int port;

    @Before
    public void listenOnTheSamsung() throws Exception {
        server = new Server(0, () -> List.of(stranger, oppo), () -> "S24",
                new WifiCrypto.ReplayGuard(), (peer, fromName, payload, ip, requestId) -> {
                    handled.add(peer.mac + " " + fromName + " " + ip + " " + payload);
                    return "PONG:S24";
                });
        server.start();
        for (int i = 0; i < 100 && server.boundPort() < 0; i++) Thread.sleep(20L);
        port = server.boundPort();
        assertTrue(port > 0);
    }

    @After
    public void stop() {
        server.close();
    }

    private Reply ask(List<String> hosts, PeerKey peer, String payload) {
        return WifiPeerTransport.exchange(hosts, port, peer, "Find N5", payload, 1_000, 2_000);
    }

    /** Null when the server hung up without a word. */
    private String raw(String line) throws Exception {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(3_000);
            s.getOutputStream().write((line + "\n").getBytes(StandardCharsets.UTF_8));
            return WifiPeerTransport.readLine(s.getInputStream(), 100_000, 3_000L);
        }
    }

    @Test
    public void asksAndAnswersEncrypted() {
        Reply reply = ask(LOOPBACK, samsung, "PING");
        assertEquals("PONG:S24", reply.payload);
        assertEquals("127.0.0.1", reply.remoteIp);
        assertEquals(List.of(OPPO + " Find N5 127.0.0.1 PING"), handled);
    }

    @Test
    public void carriesLongTexts() {
        String body = "ñ📱".repeat(5_000);
        assertNotNull(ask(LOOPBACK, samsung, body));
        assertTrue(handled.get(0).endsWith(body));
    }

    @Test
    public void usesWhicheverAddressAnswers() {
        assertNotNull(ask(List.of("no-such-host.invalid", "127.0.0.1"), samsung, "PING"));
        assertNull(ask(List.of("no-such-host.invalid"), samsung, "PING"));
        assertNull(ask(List.of(), samsung, "PING"));
    }

    @Test
    public void ignoresStrangers() throws Exception {
        PeerKey wrongKey = new PeerKey(SAMSUNG, "S24", OPPO, WifiCrypto.newKey());
        assertNull(ask(LOOPBACK, wrongKey, "HOTSPOT_ON"));
        assertNull(raw("HOTSPOT_ON"));
        assertNull(raw("AHW1:AAAA"));
        assertTrue(handled.isEmpty());
    }

    @Test
    public void ignoresAReplayedFrame() throws Exception {
        String frame = WifiCrypto.seal(KEY, new Envelope("1", System.currentTimeMillis(), OPPO,
                "Find N5", "SMS_SEND:{}"));
        assertNotNull(raw(frame));
        assertNull(raw(frame));
        assertEquals(1, handled.size());
    }

    @Test
    public void ignoresAnOldFrame() throws Exception {
        assertNull(raw(WifiCrypto.seal(KEY, new Envelope("1",
                System.currentTimeMillis() - WifiCrypto.MAX_SKEW_MS - 5_000L, OPPO, "", "PING"))));
        assertTrue(handled.isEmpty());
    }

    @Test
    public void ignoresItsOwnFramesBouncedBack() throws Exception {
        long now = System.currentTimeMillis();
        // What the Samsung sends the OPPO is sealed with the same key.
        assertNull(raw(WifiCrypto.seal(KEY, new Envelope("1", now, SAMSUNG, "S24", "HOTSPOT_ON"))));
        assertNull(raw(WifiCrypto.seal(KEY, new Envelope("2", now, "", "", "HOTSPOT_ON"))));
        // And an answer the OPPO gave is not a request.
        assertNull(raw(WifiCrypto.seal(KEY, new Envelope("re:3", now, OPPO, "", "HOTSPOT_ON"))));
        assertTrue(handled.isEmpty());
    }

    @Test
    public void doesNotTakeAnotherAnswerForItsOwn() throws Exception {
        try (ServerSocket fake = new ServerSocket(0)) {
            Thread t = new Thread(() -> {
                try (Socket s = fake.accept()) {
                    WifiPeerTransport.readLine(s.getInputStream(), 100_000, 2_000L);
                    s.getOutputStream().write((WifiCrypto.seal(KEY, new Envelope("re:earlier",
                            System.currentTimeMillis(), SAMSUNG, "S24", "OK:SMS_SEND")) + "\n")
                            .getBytes(StandardCharsets.UTF_8));
                } catch (Exception ignored) {}
            });
            t.start();
            assertNull(WifiPeerTransport.exchange(LOOPBACK, fake.getLocalPort(), samsung,
                    "Find N5", "SMS_SEND:{}", 1_000, 2_000));
            t.join(3_000L);
        }
    }

    // ── Testing the link ──

    private Probe probe(List<String> hosts, PeerKey peer) {
        return WifiPeerTransport.probe(hosts, port, peer, "Find N5", 1_000, 2_000);
    }

    /** As {@link #probe}, from a phone whose clock is off by that much. */
    private Probe probeWithClockOffBy(long ms) {
        return WifiPeerTransport.probe(LOOPBACK, port, samsung, "Find N5", 1_000, 2_000,
                () -> System.currentTimeMillis() + ms);
    }

    @Test
    public void aTestOfTheLinkIsARealPingAndIsTimed() {
        Probe p = probe(LOOPBACK, samsung);
        assertEquals(Probe.Outcome.ANSWERED, p.outcome);
        assertEquals("PONG:S24", p.payload);
        assertEquals("127.0.0.1", p.remoteIp);
        assertTrue(String.valueOf(p.roundTripMs), p.roundTripMs >= 0L && p.roundTripMs < 2_000L);
        assertTrue(String.valueOf(p.clockAheadMs), Math.abs(p.clockAheadMs) < 2_000L);
        // The other phone handled it like any PING, from the phone the key belongs to.
        assertEquals(List.of(OPPO + " Find N5 127.0.0.1 PING"), handled);
    }

    @Test
    public void aTestCountsTheWaitForTheAnswer() throws Exception {
        try (ServerSocket slow = new ServerSocket(0)) {
            Thread t = new Thread(() -> {
                try (Socket s = slow.accept()) {
                    Envelope in = WifiCrypto.open(KEY, WifiPeerTransport.readLine(
                            s.getInputStream(), 100_000, 2_000L));
                    Thread.sleep(150L);
                    s.getOutputStream().write((WifiCrypto.seal(KEY, new Envelope("re:" + in.id,
                            System.currentTimeMillis(), SAMSUNG, "S24", "PONG:S24")) + "\n")
                            .getBytes(StandardCharsets.UTF_8));
                } catch (Exception ignored) {}
            });
            t.start();
            Probe p = WifiPeerTransport.probe(LOOPBACK, slow.getLocalPort(), samsung, "Find N5",
                    1_000, 2_000);
            t.join(3_000L);
            assertEquals(Probe.Outcome.ANSWERED, p.outcome);
            // A little under the pause: a sleep may end a hair early.
            assertTrue(String.valueOf(p.roundTripMs), p.roundTripMs >= 140L && p.roundTripMs < 2_000L);
        }
    }

    @Test
    public void aTestMarksItsIdSoThatItCanBeToldApart() throws Exception {
        try (ServerSocket fake = new ServerSocket(0)) {
            String[] id = new String[1];
            Thread t = new Thread(() -> {
                try (Socket s = fake.accept()) {
                    Envelope in = WifiCrypto.open(KEY, WifiPeerTransport.readLine(
                            s.getInputStream(), 100_000, 2_000L));
                    id[0] = in.id + " " + in.payload + " " + in.fromMac;
                } catch (Exception ignored) {}
            });
            t.start();
            WifiPeerTransport.probe(LOOPBACK, fake.getLocalPort(), samsung, "Find N5", 1_000, 500);
            t.join(3_000L);
            assertTrue(id[0], id[0].startsWith(WifiPeerTransport.TEST_ID_PREFIX));
            assertTrue(id[0], id[0].endsWith(" PING " + OPPO));
        }
    }

    @Test
    public void aTestWithTheWrongKeyGetsSilenceFromAPhoneThatIsThere() {
        PeerKey wrongKey = new PeerKey(SAMSUNG, "S24", OPPO, WifiCrypto.newKey());
        Probe p = probe(LOOPBACK, wrongKey);
        assertEquals(Probe.Outcome.NO_ANSWER, p.outcome);
        assertEquals("127.0.0.1", p.remoteIp);
        assertEquals("", p.payload);
        assertTrue(handled.isEmpty());
    }

    @Test
    public void aTestOfAPhoneThatIsNotThereSaysSo() throws Exception {
        int closed;
        try (ServerSocket taken = new ServerSocket(0)) {
            closed = taken.getLocalPort();
        }
        Probe nobody = WifiPeerTransport.probe(LOOPBACK, closed, samsung, "Find N5", 500, 500);
        assertEquals(Probe.Outcome.UNREACHABLE, nobody.outcome);
        assertEquals("", nobody.remoteIp);
        assertEquals(Probe.Outcome.UNREACHABLE,
                probe(List.of("no-such-host.invalid"), samsung).outcome);
        assertEquals(Probe.Outcome.UNREACHABLE, probe(List.of(), samsung).outcome);
    }

    @Test
    public void aTestUsesWhicheverAddressAnswers() {
        Probe p = probe(List.of("no-such-host.invalid", "127.0.0.1"), samsung);
        assertEquals(Probe.Outcome.ANSWERED, p.outcome);
        assertEquals("127.0.0.1", p.remoteIp);
    }

    @Test
    public void aTestIsToldWhenTheClocksAreTooFarApart() {
        long tenMinutes = 10 * 60_000L;
        Probe behind = probeWithClockOffBy(-tenMinutes);
        assertEquals(Probe.Outcome.CLOCK_SKEW, behind.outcome);
        assertEquals(WifiPeerTransport.ERR_CLOCK_SKEW, behind.payload);
        assertEquals("127.0.0.1", behind.remoteIp);
        // The other phone's clock is ten minutes ahead of this one's.
        assertTrue(String.valueOf(behind.clockAheadMs),
                Math.abs(behind.clockAheadMs - tenMinutes) < 5_000L);
        Probe ahead = probeWithClockOffBy(tenMinutes);
        assertEquals(Probe.Outcome.CLOCK_SKEW, ahead.outcome);
        assertTrue(String.valueOf(ahead.clockAheadMs),
                Math.abs(ahead.clockAheadMs + tenMinutes) < 5_000L);
        // Nothing was done for either: a wrong clock opens no door.
        assertTrue(handled.isEmpty());
    }

    @Test
    public void aClockWithinTheAllowedDifferenceStillWorks() {
        assertEquals(Probe.Outcome.ANSWERED,
                probeWithClockOffBy(WifiCrypto.MAX_SKEW_MS - 20_000L).outcome);
        assertEquals(Probe.Outcome.ANSWERED,
                probeWithClockOffBy(20_000L - WifiCrypto.MAX_SKEW_MS).outcome);
        assertEquals(2, handled.size());
    }

    @Test
    public void onlyATestIsToldAboutTheClock() throws Exception {
        long old = System.currentTimeMillis() - WifiCrypto.MAX_SKEW_MS - 5_000L;
        // A call, a text or an ordinary PING from a phone with a wrong clock gets silence as
        // before, so that it goes over Bluetooth instead.
        assertNull(raw(WifiCrypto.seal(KEY, new Envelope("1", old, OPPO, "", "PING"))));
        assertNull(raw(WifiCrypto.seal(KEY, new Envelope("2", old, OPPO, "", "SMS_SEND:{}"))));
        String answer = raw(WifiCrypto.seal(KEY, new Envelope(
                WifiPeerTransport.TEST_ID_PREFIX + "3", old, OPPO, "", "PING")));
        Envelope out = WifiCrypto.open(KEY, answer);
        assertEquals(WifiPeerTransport.ERR_CLOCK_SKEW, out.payload);
        assertEquals("re:" + WifiPeerTransport.TEST_ID_PREFIX + "3", out.id);
        assertEquals(SAMSUNG, out.fromMac);
        assertTrue(handled.isEmpty());
    }

    @Test
    public void aTestCannotBeUsedToGetAnythingElseDone() throws Exception {
        long now = System.currentTimeMillis();
        long old = now - WifiCrypto.MAX_SKEW_MS - 5_000L;
        // Old and marked as a test: told about the clock once, and the command is not run.
        String staleTest = WifiCrypto.seal(KEY, new Envelope(
                WifiPeerTransport.TEST_ID_PREFIX + "1", old, OPPO, "", "HOTSPOT_ON"));
        Envelope out = WifiCrypto.open(KEY, raw(staleTest));
        assertEquals(WifiPeerTransport.ERR_CLOCK_SKEW, out.payload);
        assertNull("replaying a stale test frame must not act as an online oracle", raw(staleTest));
        assertTrue(handled.isEmpty());
        // A stranger's key, or the wrong sender, gets nothing even when marked as a test.
        assertNull(raw(WifiCrypto.seal(WifiCrypto.newKey(), new Envelope(
                WifiPeerTransport.TEST_ID_PREFIX + "2", old, OPPO, "", "PING"))));
        assertNull(raw(WifiCrypto.seal(KEY, new Envelope(
                WifiPeerTransport.TEST_ID_PREFIX + "3", old, SAMSUNG, "", "PING"))));
        // A fresh test frame sent twice is a replay like any other.
        String fresh = WifiCrypto.seal(KEY, new Envelope(
                WifiPeerTransport.TEST_ID_PREFIX + "4", now, OPPO, "", "PING"));
        assertNotNull(raw(fresh));
        assertNull(raw(fresh));
        assertEquals(1, handled.size());
    }

    @Test
    public void anOrdinaryQuestionNeverSeesTheClockAnswer() {
        // exchange() sends unmarked ids, so a phone from before the test existed, or a call that
        // has to get through, is never handed an error where it used to fall back to Bluetooth.
        Reply reply = ask(LOOPBACK, samsung, "PING");
        assertEquals("PONG:S24", reply.payload);
        assertFalse(handled.isEmpty());
    }

    @Test
    public void linesHaveALimit() throws Exception {
        assertEquals("ab", WifiPeerTransport.readLine(stream("ab\ncd"), 2, 1_000L));
        assertEquals("ab", WifiPeerTransport.readLine(stream("ab"), 2, 1_000L));
        assertEquals("", WifiPeerTransport.readLine(stream("\n"), 2, 1_000L));
        assertNull(WifiPeerTransport.readLine(stream(""), 2, 1_000L));
        assertNull(WifiPeerTransport.readLine(stream("abc\n"), 2, 1_000L));
        assertNull(WifiPeerTransport.readLine(stream("x".repeat(50_000)), 10_000, 1_000L));
    }

    @Test
    public void ignoresFramesWithEmptyOrMultilineIds() throws Exception {
        long now = System.currentTimeMillis();
        assertNull(raw(WifiCrypto.seal(KEY, new Envelope("", now, OPPO, "Find N5", "PING"))));
        assertNull(raw(WifiCrypto.seal(KEY, new Envelope("a\nb", now, OPPO, "Find N5", "PING"))));
        assertTrue(handled.isEmpty());
    }

    @Test
    public void ignoresFramesWithOverlongIds() throws Exception {
        long now = System.currentTimeMillis();
        long old = now - WifiCrypto.MAX_SKEW_MS - 5_000L;
        // Up to 4096 ids are remembered, on disk too, and a frame has room for one this long.
        String huge = "x".repeat(90_000);
        assertNull(raw(WifiCrypto.seal(KEY, new Envelope(huge, now, OPPO, "Find N5", "PING"))));
        assertNull(raw(WifiCrypto.seal(KEY, new Envelope(
                WifiPeerTransport.TEST_ID_PREFIX + huge, old, OPPO, "Find N5", "PING"))));
        assertTrue(handled.isEmpty());
        assertNotNull(raw(WifiCrypto.seal(KEY, new Envelope(
                "x".repeat(64), now, OPPO, "Find N5", "PING"))));
    }

    @Test
    public void cancellableExchangeAbortsWaitingSocketPromptly() throws Exception {
        java.util.concurrent.CountDownLatch accepted = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        try (ServerSocket silent = new ServerSocket(0)) {
            Thread serverThread = new Thread(() -> {
                try (Socket s = silent.accept()) {
                    accepted.countDown();
                    release.await(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (Exception ignored) {}
            });
            serverThread.start();
            java.util.concurrent.atomic.AtomicBoolean cancelled =
                    new java.util.concurrent.atomic.AtomicBoolean();
            java.util.concurrent.atomic.AtomicReference<java.io.Closeable> active =
                    new java.util.concurrent.atomic.AtomicReference<>();
            long start = System.nanoTime();
            Thread canceller = new Thread(() -> {
                try {
                    accepted.await(2, java.util.concurrent.TimeUnit.SECONDS);
                    Thread.sleep(50L);
                    cancelled.set(true);
                    java.io.Closeable c = active.get();
                    if (c != null) c.close();
                } catch (Exception ignored) {}
            });
            canceller.start();
            Reply reply = WifiPeerTransport.exchange(LOOPBACK, silent.getLocalPort(), samsung,
                    "Find N5", "PING", 2_000, 5_000, cancelled, active);
            long elapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                    System.nanoTime() - start);
            release.countDown();
            canceller.join(2_000L);
            serverThread.join(2_000L);
            assertNull(reply);
            assertTrue("should abort well before 5s read timeout, took " + elapsedMs + "ms",
                    elapsedMs < 2_000L);
        }
    }

    @Test
    public void nullHostsOrPeerAreHandledSafely() {
        assertNull(WifiPeerTransport.exchange(null, port, samsung, "Find N5", "PING", 100, 100));
        assertNull(WifiPeerTransport.exchange(LOOPBACK, port, null, "Find N5", "PING", 100, 100));
        assertNull(WifiPeerTransport.exchange(LOOPBACK, 0, samsung, "Find N5", "PING", 100, 100));
        assertNull(WifiPeerTransport.exchange(LOOPBACK, 70_000, samsung, "Find N5", "PING", 100, 100));
        assertEquals(Probe.Outcome.UNREACHABLE,
                WifiPeerTransport.probe(null, port, samsung, "Find N5", 100, 100).outcome);
        assertEquals(Probe.Outcome.UNREACHABLE,
                WifiPeerTransport.probe(LOOPBACK, port, null, "Find N5", 100, 100).outcome);
        assertEquals(Probe.Outcome.UNREACHABLE,
                WifiPeerTransport.probe(LOOPBACK, -1, samsung, "Find N5", 100, 100).outcome);
        assertEquals(Probe.Outcome.UNREACHABLE,
                WifiPeerTransport.probe(LOOPBACK, 65_536, samsung, "Find N5", 100, 100).outcome);
    }

    @Test
    public void blackholedHostDoesNotStarveFallbackHost() throws Exception {
        java.net.InetAddress v4 = java.net.InetAddress.getByName("127.0.0.1");
        java.net.InetAddress v6 = java.net.InetAddress.getByName("::1");
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        try (ServerSocket blackhole = new ServerSocket(0, 5, v4);
             ServerSocket healthy = new ServerSocket(blackhole.getLocalPort(), 5, v6)) {
            Thread t1 = new Thread(() -> {
                try (Socket s = blackhole.accept()) {
                    release.await(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (Exception ignored) {}
            });
            Thread t2 = new Thread(() -> {
                try (Socket s = healthy.accept()) {
                    Envelope in = WifiCrypto.open(KEY, WifiPeerTransport.readLine(
                            s.getInputStream(), 100_000, 3_000L));
                    if (in != null) {
                        s.getOutputStream().write((WifiCrypto.seal(KEY, new Envelope(
                                "re:" + in.id, System.currentTimeMillis(), SAMSUNG, "S24",
                                "PONG:S24")) + "\n").getBytes(StandardCharsets.UTF_8));
                        s.getOutputStream().flush();
                    }
                } catch (Exception ignored) {}
            });
            t1.start();
            t2.start();
            long start = System.nanoTime();
            Reply reply = WifiPeerTransport.exchange(
                    java.util.Arrays.asList("127.0.0.1", "::1"), blackhole.getLocalPort(), samsung,
                    "Find N5", "PING", 1_000, 5_000, null, null, 250L);
            long elapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                    System.nanoTime() - start);
            release.countDown();
            t1.join(2_000L);
            t2.join(2_000L);
            assertNotNull("fallback host must answer even when first host blackholes", reply);
            assertEquals("PONG:S24", reply.payload);
            assertTrue("should finish well before full 5s readTimeout, took " + elapsedMs + "ms",
                    elapsedMs < 2_500L);
        }
    }

    @Test
    public void perHostCapExceedsSmsWaitAndDeadSiblingDoesNotCapLiveHost() throws Exception {
        assertTrue("per-host cap must exceed SmsRelayManager.SENT_WAIT_MS",
                WifiPeerTransport.PER_HOST_READ_CAP_MS > SmsRelayManager.SENT_WAIT_MS);
        java.net.InetAddress v4 = java.net.InetAddress.getByName("127.0.0.1");
        try (ServerSocket slow = new ServerSocket(0, 5, v4)) {
            Thread responder = new Thread(() -> {
                try (Socket s = slow.accept()) {
                    Envelope in = WifiCrypto.open(KEY, WifiPeerTransport.readLine(
                            s.getInputStream(), 100_000, 3_000L));
                    Thread.sleep(350L);
                    if (in != null) {
                        s.getOutputStream().write((WifiCrypto.seal(KEY, new Envelope(
                                "re:" + in.id, System.currentTimeMillis(), SAMSUNG, "S24",
                                "OK:SMS_SEND")) + "\n").getBytes(StandardCharsets.UTF_8));
                        s.getOutputStream().flush();
                    }
                } catch (Exception ignored) {}
            });
            responder.start();
            // ::1 is not listening on slow.getLocalPort() and fails immediately; once it fails,
            // Dial.hasMore() becomes false so 127.0.0.1 gets the full readTimeoutMs (2000ms)
            // rather than the 150ms perHostReadCapMs.
            Reply reply = WifiPeerTransport.exchange(
                    java.util.Arrays.asList("127.0.0.1", "::1"), slow.getLocalPort(), samsung,
                    "Find N5", "SMS_SEND:{}", 1_000, 2_000, null, null, 150L);
            responder.join(2_000L);
            assertNotNull("sole surviving host must not be cut short by perHostReadCapMs", reply);
            assertEquals("OK:SMS_SEND", reply.payload);
        }
    }

    @Test
    public void theCapCountsOnlyWhileAnotherAddressIsLeft() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 5, java.net.InetAddress.getLoopbackAddress())) {
            // Another address was left at first, and failed before the cap was reached.
            java.util.concurrent.atomic.AtomicBoolean more =
                    new java.util.concurrent.atomic.AtomicBoolean(true);
            try (Socket client = new Socket(server.getInetAddress(), server.getLocalPort());
                 Socket phone = server.accept()) {
                Thread late = new Thread(() -> {
                    try {
                        Thread.sleep(100L);
                        more.set(false);
                        Thread.sleep(500L);
                        phone.getOutputStream().write("late\n".getBytes(StandardCharsets.UTF_8));
                    } catch (Exception ignored) {}
                });
                late.start();
                assertEquals("late",
                        WifiPeerTransport.readLine(client, 100, 300L, 5_000L, more::get));
                late.join(2_000L);
            }
            try (Socket client = new Socket(server.getInetAddress(), server.getLocalPort());
                 Socket silent = server.accept()) {
                long start = System.nanoTime();
                assertNull(WifiPeerTransport.readLine(client, 100, 100L, 5_000L, () -> true));
                assertNull(WifiPeerTransport.readLine(client, 100, 100L, 200L, () -> false));
                long tookMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                        System.nanoTime() - start);
                assertTrue("took " + tookMs + "ms", tookMs < 3_000L);
                assertTrue(silent.isConnected());
            }
        }
    }

    /**
     * Two addresses of one phone, where the path the question took first goes dead. The phone hangs
     * up on a connection that stays silent, which the other one has been all along.
     */
    @Test
    public void theNextAddressStillWorksAfterThePhoneHungUpOnItsIdleConnection() throws Exception {
        java.util.concurrent.atomic.AtomicInteger questions =
                new java.util.concurrent.atomic.AtomicInteger();
        try (ServerSocket lan = new ServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1"));
             ServerSocket tailscale = new ServerSocket(lan.getLocalPort(), 5,
                     java.net.InetAddress.getByName("::1"))) {
            for (ServerSocket address : List.of(lan, tailscale)) {
                Thread accepting = new Thread(() -> {
                    while (true) {
                        Socket s;
                        try {
                            s = address.accept();
                        } catch (java.io.IOException closed) {
                            return;
                        }
                        Thread t = new Thread(() -> serveAllButTheFirst(s, questions));
                        t.setDaemon(true);
                        t.start();
                    }
                });
                accepting.setDaemon(true);
                accepting.start();
            }
            Reply reply = WifiPeerTransport.exchange(List.of("127.0.0.1", "::1"),
                    lan.getLocalPort(), samsung, "Find N5", "PING", 1_000, 12_000, null, null,
                    WifiPeerTransport.READ_TIMEOUT_MS + 700L);
            assertNotNull("the second address is there and must be asked", reply);
            assertEquals("PONG:S24", reply.payload);
            assertEquals(2, questions.get());
        }
    }

    /** As {@link Server} does it, except that the very first question gets no answer. */
    private static void serveAllButTheFirst(Socket socket,
                                            java.util.concurrent.atomic.AtomicInteger questions) {
        try (Socket s = socket) {
            Envelope in = WifiCrypto.open(KEY, WifiPeerTransport.readLine(
                    s, 100_000, WifiPeerTransport.READ_TIMEOUT_MS));
            if (in == null) return;
            if (questions.incrementAndGet() == 1) {
                Thread.sleep(12_000L);
                return;
            }
            s.getOutputStream().write((WifiCrypto.seal(KEY, new Envelope("re:" + in.id,
                    System.currentTimeMillis(), SAMSUNG, "S24", "PONG:S24")) + "\n")
                    .getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {}
    }

    @Test
    public void aNameStillBeingLookedUpAfterTheDialIsNoAddressToTurnTo() throws Exception {
        java.util.concurrent.CountDownLatch found = new java.util.concurrent.CountDownLatch(1);
        try (WifiPeerTransport.Dial dial = new WifiPeerTransport.Dial(
                List.of("127.0.0.1", "my-phone.example"), port, 200, (host, p) -> {
                    if (!host.equals("127.0.0.1")) {
                        try {
                            found.await(5, java.util.concurrent.TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {}
                    }
                    return new java.net.InetSocketAddress("127.0.0.1", p);
                })) {
            try (Socket connected = dial.next()) {
                assertNotNull(connected);
                assertTrue("there is still time for the other one", dial.hasMore());
                Thread.sleep(600L);
                // next() has nothing to give any more, so the connected one must not be given up.
                assertFalse(dial.hasMore());
            }
            assertNull(dial.next());
            found.countDown();
        }
    }

    private static ByteArrayInputStream stream(String s) {
        return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8));
    }
}
