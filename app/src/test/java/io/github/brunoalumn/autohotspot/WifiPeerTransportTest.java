// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.brunoalumn.autohotspot.WifiCrypto.Envelope;
import io.github.brunoalumn.autohotspot.WifiPeerTransport.PeerKey;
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
                new WifiCrypto.ReplayGuard(), (peer, fromName, payload, ip) -> {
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

    @Test
    public void linesHaveALimit() throws Exception {
        assertEquals("ab", WifiPeerTransport.readLine(stream("ab\ncd"), 2, 1_000L));
        assertEquals("ab", WifiPeerTransport.readLine(stream("ab"), 2, 1_000L));
        assertEquals("", WifiPeerTransport.readLine(stream("\n"), 2, 1_000L));
        assertNull(WifiPeerTransport.readLine(stream(""), 2, 1_000L));
        assertNull(WifiPeerTransport.readLine(stream("abc\n"), 2, 1_000L));
        assertNull(WifiPeerTransport.readLine(stream("x".repeat(50_000)), 10_000, 1_000L));
    }

    private static ByteArrayInputStream stream(String s) {
        return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8));
    }
}
