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
}
