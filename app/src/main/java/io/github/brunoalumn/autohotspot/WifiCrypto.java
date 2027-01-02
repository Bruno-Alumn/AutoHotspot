// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONObject;

/**
 * Seals what travels over Wi-Fi or Tailscale with AES-256-GCM, using a key the two phones agreed
 * on over their Bluetooth bond. One frame is one line: {@code AHW1:base64(iv12 | ciphertext | tag16)}.
 * Pure Java, so all of it is unit-tested.
 */
final class WifiCrypto {
    static final String FRAME_PREFIX = "AHW1:";
    static final int KEY_BYTES = 32;
    /** How far apart the two phones' clocks may be, and so how long a frame can be replayed. */
    static final long MAX_SKEW_MS = 120_000L;

    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    static final class Envelope {
        final String id;
        final long ts;
        final String fromMac;
        final String fromName;
        final String payload;
        /**
         * The same in every frame that asks one thing, while each frame has its own {@link #id}.
         * Empty in answers, and from versions that don't send it; those ignore it, too.
         */
        final String requestId;

        Envelope(String id, long ts, String fromMac, String fromName, String payload) {
            this(id, ts, fromMac, fromName, payload, "");
        }

        Envelope(String id, long ts, String fromMac, String fromName, String payload,
                 String requestId) {
            this.id = id == null ? "" : id;
            this.ts = ts;
            this.fromMac = fromMac == null ? "" : fromMac;
            this.fromName = fromName == null ? "" : fromName;
            this.payload = payload == null ? "" : payload;
            this.requestId = requestId == null ? "" : requestId;
        }
    }

    private WifiCrypto() {}

    static String newId() {
        return UUID.randomUUID().toString();
    }

    static byte[] newKey() {
        byte[] key = new byte[KEY_BYTES];
        RANDOM.nextBytes(key);
        return key;
    }

    static String encodeKey(byte[] key) {
        return Base64.getEncoder().encodeToString(key);
    }

    /** Null unless it is exactly 256 bits of base64. */
    static byte[] decodeKey(String encoded) {
        if (encoded == null || encoded.isEmpty()) return null;
        try {
            byte[] key = Base64.getDecoder().decode(encoded.trim());
            return key.length == KEY_BYTES ? key : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** One line without the trailing newline. */
    static String seal(byte[] key, Envelope envelope) throws GeneralSecurityException {
        if (key == null || key.length != KEY_BYTES) {
            throw new GeneralSecurityException("Key must be 256 bits");
        }
        byte[] plain;
        try {
            JSONObject o = new JSONObject()
                    .put("id", envelope.id)
                    .put("ts", envelope.ts)
                    .put("fromMac", envelope.fromMac)
                    .put("fromName", envelope.fromName)
                    .put("payload", envelope.payload);
            if (!envelope.requestId.isEmpty()) o.put("req", envelope.requestId);
            plain = o.toString().getBytes(StandardCharsets.UTF_8);
        } catch (org.json.JSONException e) {
            throw new GeneralSecurityException("Envelope not encodable", e);
        }
        byte[] iv = new byte[IV_BYTES];
        RANDOM.nextBytes(iv);
        byte[] sealed = cipher(Cipher.ENCRYPT_MODE, key, iv).doFinal(plain);
        byte[] frame = Arrays.copyOf(iv, IV_BYTES + sealed.length);
        System.arraycopy(sealed, 0, frame, IV_BYTES, sealed.length);
        return FRAME_PREFIX + Base64.getEncoder().encodeToString(frame);
    }

    /**
     * Null when the frame is malformed, was changed on the way or belongs to another key. The
     * caller still has to check its age and id with a {@link ReplayGuard}.
     */
    static Envelope open(byte[] key, String frame) {
        if (key == null || key.length != KEY_BYTES
                || frame == null || !frame.startsWith(FRAME_PREFIX)) return null;
        try {
            byte[] raw = Base64.getDecoder().decode(frame.substring(FRAME_PREFIX.length()).trim());
            if (raw.length <= IV_BYTES + TAG_BITS / 8) return null;
            byte[] plain = cipher(Cipher.DECRYPT_MODE, key, Arrays.copyOf(raw, IV_BYTES))
                    .doFinal(raw, IV_BYTES, raw.length - IV_BYTES);
            JSONObject o = new JSONObject(new String(plain, StandardCharsets.UTF_8));
            if (o.isNull("id") || o.isNull("payload")) return null;
            return new Envelope(o.getString("id"), o.getLong("ts"),
                    RelayWire.optString(o, "fromMac"),
                    RelayWire.optString(o, "fromName"),
                    o.getString("payload"),
                    RelayWire.optString(o, "req"));
        } catch (GeneralSecurityException | IllegalArgumentException | org.json.JSONException e) {
            return null;
        }
    }

    private static Cipher cipher(int mode, byte[] key, byte[] iv) throws GeneralSecurityException {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, iv));
        return c;
    }

    static boolean isFresh(long ts, long nowMs) {
        long min = nowMs < Long.MIN_VALUE + MAX_SKEW_MS ? Long.MIN_VALUE : nowMs - MAX_SKEW_MS;
        long max = nowMs > Long.MAX_VALUE - MAX_SKEW_MS ? Long.MAX_VALUE : nowMs + MAX_SKEW_MS;
        return ts >= min && ts <= max;
    }

    /** Lets every id through once, and nothing outside the allowed clock difference. */
    static final class ReplayGuard {
        private static final int MAX_IDS = 4096;
        /** Id to the time its frame stops being fresh, after which age alone rejects it. */
        private final LinkedHashMap<String, Long> seen = new LinkedHashMap<>();
        private final Consumer<String> save;

        ReplayGuard() {
            this("", state -> {});
        }

        /**
         * {@code save} runs before a frame is let through, with what to pass as {@code saved} next
         * time, so restarting the app doesn't make a recorded frame new again.
         */
        ReplayGuard(String saved, Consumer<String> save) {
            this.save = save == null ? state -> {} : save;
            if (saved == null || saved.isEmpty()) return;
            for (String line : saved.split("\n")) {
                int space = line.indexOf(' ');
                if (space <= 0 || space >= line.length() - 1) continue;
                String id = line.substring(space + 1);
                if (id.isEmpty() || id.indexOf('\r') >= 0) continue;
                try {
                    long until = Long.parseLong(line.substring(0, space));
                    if (!seen.containsKey(id) && seen.size() >= MAX_IDS) {
                        Iterator<Map.Entry<String, Long>> oldest = seen.entrySet().iterator();
                        oldest.next();
                        oldest.remove();
                    }
                    seen.put(id, until);
                } catch (NumberFormatException ignored) {}
            }
        }

        synchronized boolean accept(String id, long ts, long nowMs) {
            if (id == null || id.isEmpty() || id.indexOf('\n') >= 0 || id.indexOf('\r') >= 0
                    || !isFresh(ts, nowMs)) return false;
            seen.values().removeIf(until -> until < nowMs);
            if (seen.containsKey(id)) return false;
            if (seen.size() >= MAX_IDS) {
                Iterator<Map.Entry<String, Long>> oldest = seen.entrySet().iterator();
                oldest.next();
                oldest.remove();
            }
            long expiresAt = ts > Long.MAX_VALUE - MAX_SKEW_MS ? Long.MAX_VALUE : ts + MAX_SKEW_MS;
            seen.put(id, expiresAt);
            StringBuilder state = new StringBuilder();
            seen.forEach((k, until) -> state.append(until).append(' ').append(k).append('\n'));
            save.accept(state.toString());
            return true;
        }
    }
}
