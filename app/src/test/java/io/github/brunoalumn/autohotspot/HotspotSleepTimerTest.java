// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class HotspotSleepTimerTest {
    private static final long NOW = 1_700_000_000_000L;
    private static final long SECOND = 1_000L;
    private static final long MINUTE = 60L * SECOND;

    @Test
    public void remainingNeverGoesNegative() {
        assertEquals(15 * MINUTE, HotspotSleepTimer.remainingMs(NOW + 15 * MINUTE, NOW));
        assertEquals(0L, HotspotSleepTimer.remainingMs(NOW, NOW));
        assertEquals(0L, HotspotSleepTimer.remainingMs(NOW - MINUTE, NOW));
        assertEquals(0L, HotspotSleepTimer.remainingMs(0L, NOW));
    }

    @Test
    public void formatsNothingWhenOver() {
        assertEquals("", HotspotSleepTimer.formatRemaining(0L));
        assertEquals("", HotspotSleepTimer.formatRemaining(-1L));
        assertEquals("", HotspotSleepTimer.formatRemaining(-5 * MINUTE));
    }

    @Test
    public void formatsSecondsAsUnderAMinute() {
        assertEquals("Off in <1m", HotspotSleepTimer.formatRemaining(1L));
        assertEquals("Off in <1m", HotspotSleepTimer.formatRemaining(MINUTE - 1L));
    }

    @Test
    public void formatsMinutesRoundedToNearest() {
        assertEquals("Off in 1m", HotspotSleepTimer.formatRemaining(MINUTE));
        assertEquals("Off in 1m", HotspotSleepTimer.formatRemaining(MINUTE + 29 * SECOND));
        assertEquals("Off in 2m", HotspotSleepTimer.formatRemaining(MINUTE + 30 * SECOND));
        assertEquals("Off in 24m", HotspotSleepTimer.formatRemaining(24 * MINUTE));
        assertEquals("Off in 15m", HotspotSleepTimer.formatRemaining(15 * MINUTE - 1L));
        assertEquals("Off in 59m", HotspotSleepTimer.formatRemaining(59 * MINUTE));
    }

    @Test
    public void formatsHours() {
        assertEquals("Off in 1h", HotspotSleepTimer.formatRemaining(60 * MINUTE));
        assertEquals("Off in 1h", HotspotSleepTimer.formatRemaining(60 * MINUTE - 1L));
        assertEquals("Off in 1h 1m", HotspotSleepTimer.formatRemaining(61 * MINUTE));
        assertEquals("Off in 1h 15m", HotspotSleepTimer.formatRemaining(75 * MINUTE));
        assertEquals("Off in 2h", HotspotSleepTimer.formatRemaining(120 * MINUTE));
    }

    @Test
    public void clampsMinutesToPresetRange() {
        assertArrayEquals(new int[] {15, 30, 60, 90}, HotspotSleepTimer.PRESET_MINUTES);
        for (int preset : HotspotSleepTimer.PRESET_MINUTES) {
            assertEquals(preset, HotspotSleepTimer.clampMinutes(preset));
        }
        assertEquals(15, HotspotSleepTimer.clampMinutes(Integer.MIN_VALUE));
        assertEquals(15, HotspotSleepTimer.clampMinutes(0));
        assertEquals(45, HotspotSleepTimer.clampMinutes(45));
        assertEquals(90, HotspotSleepTimer.clampMinutes(91));
        assertEquals(90, HotspotSleepTimer.clampMinutes(Integer.MAX_VALUE));
    }

    @Test
    public void restoreWaitsFiresOrDropsByAge() {
        assertEquals(10 * MINUTE, HotspotSleepTimer.restoreDelayMs(NOW + 10 * MINUTE, NOW));
        assertEquals(0L, HotspotSleepTimer.restoreDelayMs(NOW, NOW));
        assertEquals(0L, HotspotSleepTimer.restoreDelayMs(NOW - 5 * MINUTE + 1L, NOW));
        assertEquals(HotspotSleepTimer.STALE,
                HotspotSleepTimer.restoreDelayMs(NOW - 5 * MINUTE, NOW));
    }

    @Test
    public void backwardClockJumpIsClampedAndBootReceiverRestoresBothActions() {
        assertEquals(HotspotSleepTimer.MAX_DELAY_MS,
                HotspotSleepTimer.remainingMs(NOW + 500 * MINUTE, NOW));
        assertEquals(HotspotSleepTimer.MAX_DELAY_MS,
                HotspotSleepTimer.restoreDelayMs(NOW + 500 * MINUTE, NOW));
        org.junit.Assert.assertTrue(
                BootReceiver.shouldRestoreTimer(android.content.Intent.ACTION_BOOT_COMPLETED));
        org.junit.Assert.assertTrue(
                BootReceiver.shouldRestoreTimer(android.content.Intent.ACTION_MY_PACKAGE_REPLACED));
        org.junit.Assert.assertFalse(BootReceiver.shouldRestoreTimer("other"));
    }

    @Test
    public void alarmsNeverEndATimerLaterThanTheSlackAllows() {
        for (int preset : HotspotSleepTimer.PRESET_MINUTES) {
            // Worst case: Android holds every alarm back for three quarters of its wait.
            long total = preset * MINUTE;
            long now = 0L;
            int alarms = 0;
            while (now < total) {
                long wait = HotspotSleepTimer.alarmDelayMs(total - now);
                now += wait + wait * 3L / 4L;
                assertTrue("too many wake-ups for " + preset, ++alarms <= 10);
            }
            assertTrue(preset + "m ended late by " + (now - total),
                    now - total <= HotspotSleepTimer.MAX_ALARM_SLACK_MS);

            // Best case: every alarm is on time. Each one costs a wake-up, so there are few.
            now = 0L;
            alarms = 0;
            while (now < total) {
                now += HotspotSleepTimer.alarmDelayMs(total - now);
                alarms++;
            }
            assertEquals(total, now);
            assertTrue(alarms + " wake-ups for " + preset, alarms <= 5);
        }
        assertEquals(0L, HotspotSleepTimer.alarmDelayMs(0L));
        assertEquals(0L, HotspotSleepTimer.alarmDelayMs(-MINUTE));
    }

    @Test
    public void aLateAlarmStillTurnsOffButAnOvernightOneDoesNot() {
        long limit = HotspotSleepTimer.LATE_ALARM_MS;
        assertEquals(0L, HotspotSleepTimer.delayMs(NOW - 6 * MINUTE, NOW, limit));
        assertEquals(0L, HotspotSleepTimer.delayMs(NOW - 45 * MINUTE, NOW, limit));
        assertEquals(HotspotSleepTimer.STALE,
                HotspotSleepTimer.delayMs(NOW - 8 * 60 * MINUTE, NOW, limit));
        assertEquals("a restart keeps the short limit", HotspotSleepTimer.STALE,
                HotspotSleepTimer.restoreDelayMs(NOW - 6 * MINUTE, NOW));
    }
}
