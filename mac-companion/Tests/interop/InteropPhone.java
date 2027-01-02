// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import io.github.brunoalumn.autohotspot.WifiCrypto.Envelope;
import io.github.brunoalumn.autohotspot.WifiPeerTransport.PeerKey;
import io.github.brunoalumn.autohotspot.WifiPeerTransport.Server;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Stands in for a phone in the Mac companion's tests: the Android app's own HotspotProtocol,
 * WifiCrypto and WifiPeerTransport, compiled as they are and run on a desktop JVM. It listens
 * like a phone does, and seals and opens frames on request, one tab-separated command per line
 * on stdin.
 *
 * Arguments: the shared key in base64, the Mac's Bluetooth address as the phone knows it, and
 * the phone's own address as the Mac knows it.
 */
public final class InteropPhone {
    private static final String NAME = "Java Phone";
    private static volatile long lastOnNanos = -1L;

    private InteropPhone() {}

    public static void main(String[] args) throws Exception {
        PrintStream out = new PrintStream(System.out, true, "UTF-8");
        if (args.length == 4 && args[0].equals("vector")) {
            out.println(vector(Base64.getDecoder().decode(args[1]),
                    Base64.getDecoder().decode(args[2]), args[3]));
            return;
        }
        byte[] key = WifiCrypto.decodeKey(args[0]);
        List<String> handled = new CopyOnWriteArrayList<>();
        EventDedupe events = new EventDedupe();
        Server server = new Server(0, () -> List.of(new PeerKey(args[1], "Mac", args[2], key)),
                () -> NAME, new WifiCrypto.ReplayGuard(),
                (peer, fromName, payload, ip, requestId) -> {
                    // As HotspotHostService.dispatch does it.
                    String event = RelayWire.eventKey(payload, requestId);
                    return event.isEmpty() ? handle(handled, fromName, payload)
                            : events.run(event, System.currentTimeMillis(),
                                    () -> handle(handled, fromName, payload));
                });
        server.start();
        for (int i = 0; i < 250 && server.boundPort() < 0; i++) Thread.sleep(20L);
        out.println("PORT " + server.boundPort());

        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line;
        while ((line = in.readLine()) != null) {
            String[] p = line.split("\t", -1);
            switch (p[0]) {
                case "seal":
                    out.println(WifiCrypto.seal(key,
                            new Envelope(p[1], Long.parseLong(p[2]), p[3], p[4], p[5])));
                    break;
                case "open":
                    Envelope e = WifiCrypto.open(key, p[1]);
                    out.println(e == null ? "null" : String.join("\t", e.id, Long.toString(e.ts),
                            e.fromMac, e.fromName, e.payload));
                    break;
                case "handled":
                    out.println(String.join("\t", handled));
                    break;
                case "sync": {
                    // Runs Android's real WifiPeerStore.parseSync / agreeOnKey / formatSync.
                    WifiPeerStore.SyncMessage incoming = WifiPeerStore.parseSync(p[1]);
                    if (incoming == null) {
                        out.println("null");
                    } else {
                        String existingKey = p.length > 2 ? p[2] : "";
                        String agreed = WifiPeerStore.agreeOnKey(existingKey, incoming.key);
                        String reply = WifiPeerStore.formatSync(new WifiPeerStore.SyncMessage(
                                agreed, args[2], args[1], NAME, "100.101.1.2", "192.168.1.30",
                                WifiPeerTransport.PORT));
                        out.println(incoming.clientOnly + "\t" + agreed + "\t" + reply);
                    }
                    break;
                }
                case "has":
                    // Lets a test skip what this version of the Android sources doesn't have yet.
                    try {
                        WifiPeerTransport.class.getDeclaredField(p[1]);
                        out.println("yes");
                    } catch (NoSuchFieldException missing) {
                        out.println("no");
                    }
                    break;
                default:
                    out.println("?");
            }
        }
        server.close();
        System.exit(0);
    }

    /** What HotspotHostService answers, without the parts that need a phone. */
    private static String handle(List<String> handled, String fromName, String payload) {
        handled.add(fromName + "|" + payload);
        if (payload.startsWith("ECHO:")) return payload;
        String cmd = HotspotProtocol.normalizeCommand(payload);
        if (HotspotProtocol.CMD_ON.equals(cmd)) {
            lastOnNanos = System.nanoTime();
        }
        if (HotspotProtocol.CMD_STATUS.equals(cmd)) {
            long onAt = lastOnNanos;
            long onAgeMs = onAt < 0L ? HotspotProtocol.HostStatus.HOTSPOT_ON_AGE_UNKNOWN
                    : Math.max(0L, (System.nanoTime() - onAt) / 1_000_000L);
            return HotspotProtocol.formatStatusResponse(new HotspotProtocol.HostStatus(
                    NAME, true, true, 42.349, 150.0, 12, 81, true,
                    System.currentTimeMillis(), 30, " 5G ", 7, onAgeMs));
        }
        return HotspotProtocol.responseFor(payload, NAME);
    }

    /** A frame with a chosen IV, which WifiCrypto never allows, for a known-answer test. */
    private static String vector(byte[] key, byte[] iv, String plain) throws Exception {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        byte[] sealed = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
        byte[] frame = new byte[iv.length + sealed.length];
        System.arraycopy(iv, 0, frame, 0, iv.length);
        System.arraycopy(sealed, 0, frame, iv.length, sealed.length);
        return WifiCrypto.FRAME_PREFIX + Base64.getEncoder().encodeToString(frame);
    }
}
