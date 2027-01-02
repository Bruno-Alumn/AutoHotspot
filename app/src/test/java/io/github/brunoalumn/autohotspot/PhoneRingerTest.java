// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class PhoneRingerTest {

    @Test
    public void wireConstantsAreStable() {
        assertEquals("RING", PhoneRinger.CMD_RING);
        assertEquals("OK:RING", PhoneRinger.RESP_OK_RING);
    }

    @Test
    public void ringCommandIgnoresCaseAndSurroundingSpace() {
        assertTrue(PhoneRinger.isRingCommand("RING"));
        assertTrue(PhoneRinger.isRingCommand("  ring\r\n"));
    }

    @Test
    public void otherCommandsAreNotRing() {
        assertFalse(PhoneRinger.isRingCommand(null));
        assertFalse(PhoneRinger.isRingCommand(""));
        assertFalse(PhoneRinger.isRingCommand("RINGING"));
        assertFalse(PhoneRinger.isRingCommand("OK:RING"));
        assertFalse(PhoneRinger.isRingCommand(HotspotProtocol.CMD_PING));
        assertFalse(PhoneRinger.isRingCommand(HotspotProtocol.CMD_ON));
    }

    @Test
    public void unspecifiedDurationUsesDefault() {
        assertEquals(15_000L, PhoneRinger.clampDurationMs(0L));
        assertEquals(15_000L, PhoneRinger.clampDurationMs(-1L));
        assertEquals(15_000L, PhoneRinger.clampDurationMs(Long.MIN_VALUE));
    }

    @Test
    public void durationIsClampedToRange() {
        assertEquals(3_000L, PhoneRinger.clampDurationMs(1L));
        assertEquals(3_000L, PhoneRinger.clampDurationMs(3_000L));
        assertEquals(12_345L, PhoneRinger.clampDurationMs(12_345L));
        assertEquals(30_000L, PhoneRinger.clampDurationMs(30_000L));
        assertEquals(30_000L, PhoneRinger.clampDurationMs(Long.MAX_VALUE));
    }

    @Test
    public void ordinaryNamesAreKept() {
        assertEquals("S24 Ultra", PhoneRinger.sanitizeRequesterName("  S24 Ultra "));
        assertEquals("Zoë's 📱", PhoneRinger.sanitizeRequesterName("Zoë's 📱"));
    }

    @Test
    public void missingNamesUseFallback() {
        assertEquals(PhoneRinger.FALLBACK_NAME, PhoneRinger.sanitizeRequesterName(null));
        assertEquals(PhoneRinger.FALLBACK_NAME, PhoneRinger.sanitizeRequesterName(""));
        assertEquals(PhoneRinger.FALLBACK_NAME, PhoneRinger.sanitizeRequesterName(" \n\t\u0000"));
        assertEquals(PhoneRinger.FALLBACK_NAME, PhoneRinger.sanitizeRequesterName("\u202E"));
    }

    @Test
    public void lineBreaksAndDirectionOverridesAreRemoved() {
        assertEquals("Z Flip5", PhoneRinger.sanitizeRequesterName("Z\r\n\u2028Flip5"));
        assertEquals("Z Flip5", PhoneRinger.sanitizeRequesterName("\u202EZ Flip5\u2069"));
    }

    @Test
    public void longNamesAreShortenedWithoutSplittingEmoji() {
        String exact = "📱".repeat(PhoneRinger.MAX_NAME_CODE_POINTS);
        assertEquals(exact, PhoneRinger.sanitizeRequesterName(exact));

        String expected = "📱".repeat(PhoneRinger.MAX_NAME_CODE_POINTS - 1) + "…";
        assertEquals(expected, PhoneRinger.sanitizeRequesterName(exact + "📱"));
    }

    @Test
    public void playFirstAvailableKeepsAsyncRemoteRingtoneAndFallsBackOnError() {
        int[] played = {0};
        int[] stopped = {0};
        PhoneRinger.RingtoneLike alarm = new PhoneRinger.RingtoneLike() {
            @Override public void play() { played[0]++; }
            @Override public void stop() { stopped[0]++; }
        };
        PhoneRinger.RingtoneLike chosen = PhoneRinger.playFirstAvailable(type ->
                type == android.media.RingtoneManager.TYPE_ALARM ? alarm : null);
        assertEquals(alarm, chosen);
        assertEquals(1, played[0]);
        assertEquals("must not stop async remote player after play()", 0, stopped[0]);

        int[] fallbackPlayed = {0};
        PhoneRinger.RingtoneLike ringtone = new PhoneRinger.RingtoneLike() {
            @Override public void play() { fallbackPlayed[0]++; }
            @Override public void stop() {}
        };
        PhoneRinger.RingtoneLike second = PhoneRinger.playFirstAvailable(type -> {
            if (type == android.media.RingtoneManager.TYPE_ALARM) {
                return new PhoneRinger.RingtoneLike() {
                    @Override public void play() { throw new IllegalStateException("broken"); }
                    @Override public void stop() { stopped[0]++; }
                };
            }
            return ringtone;
        });
        assertEquals(ringtone, second);
        assertEquals(1, fallbackPlayed[0]);
        assertEquals(1, stopped[0]);
    }
}
