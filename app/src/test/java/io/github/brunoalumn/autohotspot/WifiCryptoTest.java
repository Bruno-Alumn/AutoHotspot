// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.brunoalumn.autohotspot.WifiCrypto.Envelope;
import java.util.Base64;
import org.junit.Test;

public final class WifiCryptoTest {
    private static final long NOW = 1_790_000_000_000L;
    private static final byte[] KEY = WifiCrypto.newKey();

    private static Envelope envelope() {
        return new Envelope("id-1", NOW, "AA:BB:CC:DD:EE:01", "Móvil \"Ñ\" 📱",
                "SMS_IN:{\"body\":\"línea 1\\nlínea 2\"}");
    }

    @Test
    public void roundTripsEverythingInTheEnvelope() throws Exception {
        String frame = WifiCrypto.seal(KEY, envelope());
        assertTrue(frame.startsWith("AHW1:"));
        assertFalse(frame.contains("\n"));
        Envelope out = WifiCrypto.open(KEY, frame);
        assertEquals("id-1", out.id);
        assertEquals(NOW, out.ts);
        assertEquals("AA:BB:CC:DD:EE:01", out.fromMac);
        assertEquals(envelope().fromName, out.fromName);
        assertEquals(envelope().payload, out.payload);
    }

    @Test
    public void aRequestIdIsOptional() throws Exception {
        assertEquals("", WifiCrypto.open(KEY, WifiCrypto.seal(KEY, envelope())).requestId);
        Envelope out = WifiCrypto.open(KEY, WifiCrypto.seal(KEY,
                new Envelope("frame-1", NOW, "m", "n", "RING", "tap-1")));
        assertEquals("tap-1", out.requestId);
        assertEquals("frame-1", out.id);
        assertEquals("RING", out.payload);
    }

    @Test
    public void frameIsIvThenCiphertextThenTag() throws Exception {
        String frame = WifiCrypto.seal(KEY, new Envelope("i", 1L, "m", "n", "p"));
        int plain = "{\"id\":\"i\",\"ts\":1,\"fromMac\":\"m\",\"fromName\":\"n\",\"payload\":\"p\"}".length();
        assertEquals(12 + plain + 16, Base64.getDecoder().decode(frame.substring(5)).length);
    }

    @Test
    public void sameMessageNeverLooksTheSame() throws Exception {
        assertNotEquals(WifiCrypto.seal(KEY, envelope()), WifiCrypto.seal(KEY, envelope()));
    }

    @Test
    public void nothingReadableIsSent() throws Exception {
        String raw = new String(Base64.getDecoder().decode(
                WifiCrypto.seal(KEY, envelope()).substring(5)), "ISO-8859-1");
        assertFalse(raw.contains("SMS_IN"));
        assertFalse(raw.contains("AA:BB"));
    }

    @Test
    public void rejectsAChangeToAnyByte() throws Exception {
        byte[] raw = Base64.getDecoder().decode(WifiCrypto.seal(KEY, envelope()).substring(5));
        for (int i = 0; i < raw.length; i++) {
            raw[i] ^= 1;
            assertNull("byte " + i, WifiCrypto.open(KEY,
                    "AHW1:" + Base64.getEncoder().encodeToString(raw)));
            raw[i] ^= 1;
        }
        assertEquals("id-1", WifiCrypto.open(KEY,
                "AHW1:" + Base64.getEncoder().encodeToString(raw)).id);
    }

    @Test
    public void rejectsAnotherKey() throws Exception {
        assertNull(WifiCrypto.open(WifiCrypto.newKey(), WifiCrypto.seal(KEY, envelope())));
        assertNull(WifiCrypto.open(null, WifiCrypto.seal(KEY, envelope())));
    }

    @Test
    public void rejectsMalformedFrames() throws Exception {
        String good = WifiCrypto.seal(KEY, envelope());
        for (String frame : new String[] {null, "", "AHW1:", "AHW1:!!!", "AHW1:AAAA", "PING",
                good.substring(5), "AHW2:" + good.substring(5), good.substring(0, good.length() - 8)}) {
            assertNull(frame, WifiCrypto.open(KEY, frame));
        }
    }

    @Test
    public void keysAreExactly256Bits() {
        assertEquals(32, KEY.length);
        assertArrayEquals(KEY, WifiCrypto.decodeKey(WifiCrypto.encodeKey(KEY)));
        assertNull(WifiCrypto.decodeKey(WifiCrypto.encodeKey(new byte[16])));
        assertNull(WifiCrypto.decodeKey(WifiCrypto.encodeKey(new byte[33])));
        assertNull(WifiCrypto.decodeKey("not base64!"));
        assertNull(WifiCrypto.decodeKey(""));
        assertNull(WifiCrypto.decodeKey(null));
    }

    @Test
    public void acceptsTwoMinutesOfClockDifferenceEitherWay() {
        WifiCrypto.ReplayGuard guard = new WifiCrypto.ReplayGuard();
        assertTrue(guard.accept("a", NOW - 120_000L, NOW));
        assertTrue(guard.accept("b", NOW + 120_000L, NOW));
        assertFalse(guard.accept("c", NOW - 120_001L, NOW));
        assertFalse(guard.accept("d", NOW + 120_001L, NOW));
        assertFalse(guard.accept("", NOW, NOW));
        assertFalse(guard.accept(null, NOW, NOW));
    }

    @Test
    public void aRestartDoesNotForgetFrames() {
        String[] saved = {""};
        assertTrue(new WifiCrypto.ReplayGuard("", s -> saved[0] = s).accept("a", NOW, NOW));
        WifiCrypto.ReplayGuard restarted = new WifiCrypto.ReplayGuard(saved[0], s -> {});
        assertFalse(restarted.accept("a", NOW, NOW + 1_000L));
        assertTrue(restarted.accept("b", NOW, NOW + 1_000L));
        assertTrue(new WifiCrypto.ReplayGuard("junk\nx y\n", s -> {}).accept("a", NOW, NOW));
    }

    @Test
    public void aFrameNeverGetsThroughTwice() {
        WifiCrypto.ReplayGuard guard = new WifiCrypto.ReplayGuard();
        // Stamped by a fast clock, so it stays fresh for four minutes here.
        long ts = NOW + 120_000L;
        assertTrue(guard.accept("a", ts, NOW));
        for (long later = 0L; later <= 300_000L; later += 1_000L) {
            assertFalse("after " + later, guard.accept("a", ts, NOW + later));
        }
        assertTrue(guard.accept("b", NOW, NOW));
    }

    @Test
    public void rejectsNon256BitKeysWhenSealingOrOpening() throws Exception {
        byte[] shortKey = new byte[16];
        try {
            WifiCrypto.seal(shortKey, envelope());
            org.junit.Assert.fail("expected GeneralSecurityException for 128-bit key");
        } catch (java.security.GeneralSecurityException expected) {}
        try {
            WifiCrypto.seal(null, envelope());
            org.junit.Assert.fail("expected GeneralSecurityException for null key");
        } catch (java.security.GeneralSecurityException expected) {}
        assertNull(WifiCrypto.open(shortKey, WifiCrypto.seal(KEY, envelope())));
    }

    @Test
    public void replayGuardRejectsLineBreaksAndHandlesNullInit() {
        WifiCrypto.ReplayGuard guard = new WifiCrypto.ReplayGuard(null, null);
        assertFalse(guard.accept("id\ninjected", NOW, NOW));
        assertFalse(guard.accept("id\rinjected", NOW, NOW));
        assertTrue(guard.accept("clean-id", NOW, NOW));
        assertFalse(guard.accept("clean-id", NOW, NOW));
    }

    @Test
    public void isFreshHandlesExtremeTimestampsAndReplayGuardCapsPersistedEntries() {
        assertTrue(WifiCrypto.isFresh(Long.MAX_VALUE, Long.MAX_VALUE));
        assertFalse(WifiCrypto.isFresh(0L, Long.MAX_VALUE));
        assertTrue(WifiCrypto.isFresh(Long.MIN_VALUE, Long.MIN_VALUE));
        assertFalse(WifiCrypto.isFresh(0L, Long.MIN_VALUE));

        StringBuilder bloated = new StringBuilder();
        for (int i = 0; i < 4200; i++) {
            bloated.append(NOW + 120_000L).append(" id-").append(i).append('\n');
        }
        bloated.append(NOW + 120_000L).append(" \n");
        bloated.append(NOW + 120_000L).append(" bad\rid\n");
        WifiCrypto.ReplayGuard guard = new WifiCrypto.ReplayGuard(bloated.toString(), s -> {});
        assertFalse("newest persisted ids stay blocked", guard.accept("id-4199", NOW, NOW));
        assertTrue("entries beyond 4096 were trimmed on load", guard.accept("id-0", NOW, NOW));

        WifiCrypto.ReplayGuard maxGuard = new WifiCrypto.ReplayGuard();
        assertTrue(maxGuard.accept("edge-max", Long.MAX_VALUE, Long.MAX_VALUE));
        assertFalse("saturated expiry must not wrap negative",
                maxGuard.accept("edge-max", Long.MAX_VALUE, Long.MAX_VALUE));
    }

    @Test
    public void openHandlesJsonNullFieldsSafely() throws Exception {
        byte[] iv = new byte[12];
        javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
        c.init(javax.crypto.Cipher.ENCRYPT_MODE, new javax.crypto.spec.SecretKeySpec(KEY, "AES"),
                new javax.crypto.spec.GCMParameterSpec(128, iv));
        byte[] sealed = c.doFinal(("{\"id\":\"i1\",\"ts\":" + NOW
                + ",\"fromMac\":null,\"fromName\":null,\"payload\":\"PING\"}")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        byte[] raw = java.util.Arrays.copyOf(iv, iv.length + sealed.length);
        System.arraycopy(sealed, 0, raw, iv.length, sealed.length);
        Envelope out = WifiCrypto.open(KEY, "AHW1:" + Base64.getEncoder().encodeToString(raw));
        assertEquals("i1", out.id);
        assertEquals("", out.fromMac);
        assertEquals("", out.fromName);
        assertEquals("PING", out.payload);

        // JSON null id or payload must be rejected.
        byte[] iv2 = new byte[12];
        iv2[0] = 1;
        c.init(javax.crypto.Cipher.ENCRYPT_MODE, new javax.crypto.spec.SecretKeySpec(KEY, "AES"),
                new javax.crypto.spec.GCMParameterSpec(128, iv2));
        byte[] nullId = c.doFinal(("{\"id\":null,\"ts\":" + NOW + ",\"payload\":\"PING\"}")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        byte[] rawNullId = java.util.Arrays.copyOf(iv2, iv2.length + nullId.length);
        System.arraycopy(nullId, 0, rawNullId, iv2.length, nullId.length);
        assertNull(WifiCrypto.open(KEY, "AHW1:" + Base64.getEncoder().encodeToString(rawNullId)));
    }
}
