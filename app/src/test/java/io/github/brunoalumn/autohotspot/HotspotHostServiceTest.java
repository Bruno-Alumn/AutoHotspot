// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import io.github.brunoalumn.autohotspot.WifiPeerTransport.PeerKey;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.After;
import org.junit.Test;

public final class HotspotHostServiceTest {
    @After
    public void resetHotspotOnTracker() {
        HotspotHostService.resetHotspotOnForTest();
        HotspotHostService.elapsedClock = android.os.SystemClock::elapsedRealtime;
    }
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

    /**
     * A phone reached at two addresses, where the command gets through on the first and its answer
     * doesn't come back. Returns what the phone did, {@code laterMs} passing between the two.
     */
    private static List<String> commandWhoseFirstAnswerIsLost(String command, long laterMs)
            throws Exception {
        PeerKey phone = new PeerKey("AA:BB:CC:DD:EE:01", "S24", "AA:BB:CC:DD:EE:02",
                WifiCrypto.newKey());
        PeerKey asker = new PeerKey(phone.selfMac, "Find N5", phone.mac, phone.key);
        List<String> done = new CopyOnWriteArrayList<>();
        AtomicLong now = new AtomicLong(1_700_000_000_000L);
        HotspotHostService.CommandDedupe filter = new HotspotHostService.CommandDedupe();
        EventDedupe events = new EventDedupe();
        try (WifiPeerTransport.Server server = new WifiPeerTransport.Server(0,
                     () -> List.of(asker), () -> "S24", new WifiCrypto.ReplayGuard(),
                     (peer, fromName, payload, ip, requestId) -> {
                         long at = now.get();
                         return HotspotHostService.once(events, peer.mac, payload, requestId, at,
                                 () -> {
                                     if (!filter.shouldSkip(peer.mac, payload, at)) {
                                         done.add(payload);
                                     }
                                     return HotspotProtocol.responseFor(payload, "S24");
                                 });
                     });
             ServerSocket lan = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"));
             ServerSocket tailscale = new ServerSocket(lan.getLocalPort(), 5,
                     InetAddress.getByName("::1"))) {
            server.start();
            for (int i = 0; i < 100 && server.boundPort() < 0; i++) Thread.sleep(20L);
            // Whichever address is asked first loses the answer.
            AtomicInteger questions = new AtomicInteger();
            for (ServerSocket address : List.of(lan, tailscale)) {
                Thread path = new Thread(() -> {
                    try (Socket in = address.accept();
                         Socket out = new Socket("127.0.0.1", server.boundPort())) {
                        String frame = WifiPeerTransport.readLine(in, 100_000, 5_000L);
                        boolean lost = questions.getAndIncrement() == 0;
                        out.getOutputStream().write((frame + "\n").getBytes(StandardCharsets.UTF_8));
                        String answer = WifiPeerTransport.readLine(out, 100_000, 3_000L);
                        now.addAndGet(laterMs);
                        if (lost) Thread.sleep(2_000L);
                        else in.getOutputStream().write((answer + "\n")
                                .getBytes(StandardCharsets.UTF_8));
                    } catch (Exception ignored) {}
                });
                path.setDaemon(true);
                path.start();
            }
            WifiPeerTransport.Reply reply = WifiPeerTransport.exchange(
                    List.of("127.0.0.1", "::1"), lan.getLocalPort(), phone, "Find N5", command,
                    1_000, 5_000, null, null, 500L);
            assertEquals(2, questions.get());
            assertNotNull("the second address answers", reply);
            assertTrue(reply.payload, HotspotProtocol.isSuccessResponse(command, reply.payload));
        }
        return done;
    }

    @Test
    public void aCommandWhoseAnswerWasLostIsNotRepeatedByTheSecondAddress() throws Exception {
        for (String command : List.of(PhoneRinger.CMD_RING, HotspotProtocol.CMD_ON,
                HotspotProtocol.CMD_OFF)) {
            assertEquals(List.of(command), commandWhoseFirstAnswerIsLost(command,
                    WifiPeerTransport.PER_HOST_READ_CAP_MS));
        }
    }

    @Test
    public void onlyTheSameRequestCountsAsARepeat() {
        for (String cmd : List.of(PhoneRinger.CMD_RING, HotspotProtocol.CMD_ON,
                HotspotProtocol.CMD_OFF)) {
            assertEquals(cmd + "|tap-1", RelayWire.eventKey(cmd, "tap-1"));
            // A second tap is a new request.
            assertEquals(cmd + "|tap-2", RelayWire.eventKey(" " + cmd.toLowerCase() + " ", "tap-2"));
            // Bluetooth and older versions send no id, which leaves it to the short window.
            assertEquals("", RelayWire.eventKey(cmd, ""));
            assertEquals("", RelayWire.eventKey(cmd, null));
        }
        // Asking twice is harmless, and the second answer is the fresher one.
        assertEquals("", RelayWire.eventKey(HotspotProtocol.CMD_STATUS, "tap-1"));
        assertEquals("", RelayWire.eventKey(HotspotProtocol.CMD_PING, "tap-1"));
        // A text keeps its own id, which also holds across Bluetooth and Wi-Fi.
        assertEquals("SMS_SEND|7", RelayWire.eventKey("SMS_SEND:{\"id\":\"7\"}", "tap-1"));
    }

    @Test
    public void aSecondTapAfterTheShortWindowStillRuns() {
        HotspotHostService.CommandDedupe filter = new HotspotHostService.CommandDedupe();
        EventDedupe events = new EventDedupe();
        AtomicInteger rings = new AtomicInteger();
        long t = 1_700_000_000_000L;
        // The first tap, its repeat at the second address, and a tap made right after that.
        long[] at = {t, t + 7_500L, t + 7_600L};
        String[] request = {"tap-1", "tap-1", "tap-2"};
        for (int i = 0; i < at.length; i++) {
            long now = at[i];
            assertEquals(PhoneRinger.RESP_OK_RING, HotspotHostService.once(events,
                    "AA:BB:CC:DD:EE:01", PhoneRinger.CMD_RING, request[i], now, () -> {
                        if (!filter.shouldSkip("AA:BB:CC:DD:EE:01", PhoneRinger.CMD_RING, now)) {
                            rings.incrementAndGet();
                        }
                        return PhoneRinger.RESP_OK_RING;
                    }));
        }
        assertEquals(2, rings.get());
    }

    @Test
    public void anOverlongRequestIdIsNotKept() throws Exception {
        String real = WifiCrypto.newId();
        assertEquals("RING|" + real, RelayWire.eventKey(PhoneRinger.CMD_RING, real));
        // The longest that fits in a frame; 512 of them would hold on to some 45 MB.
        String huge = "x".repeat(90_000);
        byte[] key = WifiCrypto.newKey();
        String frame = WifiCrypto.seal(key, new WifiCrypto.Envelope("frame-1", 1L,
                "AA:BB:CC:DD:EE:01", "Mac", PhoneRinger.CMD_RING, huge));
        assertTrue(frame.length() < WifiPeerTransport.MAX_LINE_BYTES);
        WifiCrypto.Envelope in = WifiCrypto.open(key, frame);
        assertNotNull(in);
        assertEquals("", RelayWire.eventKey(in.payload, in.requestId));
    }

    @Test
    public void theSameRequestIdFromTwoMacsIsTwoRequests() {
        EventDedupe events = new EventDedupe();
        AtomicInteger rings = new AtomicInteger();
        for (String mac : List.of("AA:BB:CC:DD:EE:01", "AA:BB:CC:DD:EE:03", "aa:bb:cc:dd:ee:01")) {
            HotspotHostService.once(events, mac, PhoneRinger.CMD_RING, "tap-1", 1_700_000_000_000L,
                    () -> "OK:" + rings.incrementAndGet());
        }
        assertEquals(2, rings.get());
    }

    @Test
    public void nothingAFrameCarriesMakesAnEventKeyLong() {
        String real = WifiCrypto.newId();
        for (String name : List.of("SMS_SEND", "SMS_IN", "CALL_RING", "CALL_END", "OTP",
                "CALL_ANSWER_SPEAKER", "CALL_DECLINE_SMS", "RELAY_TEST")) {
            assertEquals(name + "|" + real, RelayWire.eventKey(name + ":{\"id\":\"" + real + "\"}"));
        }
        // As much as fits in a line; 512 of them are remembered.
        String huge = "x".repeat(100_000);
        for (String line : List.of("SMS_SEND:{\"id\":\"" + huge + "\"}",
                "CALL_ANSWER:{\"id\":\"" + huge + "\"}", huge + ":{\"id\":\"1\"}")) {
            assertTrue(line.length() < WifiPeerTransport.MAX_LINE_BYTES);
            assertEquals("", RelayWire.eventKey(line, real));
        }
    }

    @Test
    public void tracksHotspotOnAgeFromLocalEnableAndIgnoresStickyOrOtherStates() {
        AtomicLong elapsed = new AtomicLong(100_000L);
        HotspotHostService.elapsedClock = elapsed::get;
        assertEquals(HotspotProtocol.HostStatus.HOTSPOT_ON_AGE_UNKNOWN,
                HotspotHostService.hotspotOnAgeMs(elapsed.get()));

        // Remote HOTSPOT_ON or local enable records monotonic time.
        HotspotHostService.noteHotspotOn(100_000L);
        elapsed.set(145_000L);
        assertEquals(45_000L, HotspotHostService.hotspotOnAgeMs(elapsed.get()));

        // Clock before recorded time returns unknown instead of negative.
        assertEquals(HotspotProtocol.HostStatus.HOTSPOT_ON_AGE_UNKNOWN,
                HotspotHostService.hotspotOnAgeMs(90_000L));

        // Sticky WIFI_AP_STATE_CHANGED replay must not overwrite the age.
        HotspotHostService.resetHotspotOnForTest();
        HotspotHostService.onWifiApStateBroadcast(null, false);
        HotspotHostService.onWifiApState(HotspotHostService.ACTION_WIFI_AP_STATE_CHANGED,
                HotspotHostService.WIFI_AP_STATE_ENABLED, true);
        assertEquals("sticky replay must be ignored",
                HotspotProtocol.HostStatus.HOTSPOT_ON_AGE_UNKNOWN,
                HotspotHostService.hotspotOnAgeMs(elapsed.get()));

        // Disabled/other states or wrong action do not record a wake.
        HotspotHostService.onWifiApState(HotspotHostService.ACTION_WIFI_AP_STATE_CHANGED, 11, false);
        HotspotHostService.onWifiApState("other.action",
                HotspotHostService.WIFI_AP_STATE_ENABLED, false);
        assertEquals(HotspotProtocol.HostStatus.HOTSPOT_ON_AGE_UNKNOWN,
                HotspotHostService.hotspotOnAgeMs(elapsed.get()));

        // Non-sticky WIFI_AP_STATE_ENABLED records monotonic elapsed time.
        elapsed.set(200_000L);
        HotspotHostService.onWifiApState(HotspotHostService.ACTION_WIFI_AP_STATE_CHANGED,
                HotspotHostService.WIFI_AP_STATE_ENABLED, false);
        elapsed.set(230_000L);
        assertEquals(30_000L, HotspotHostService.hotspotOnAgeMs(elapsed.get()));
    }
}
