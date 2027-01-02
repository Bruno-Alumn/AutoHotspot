// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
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

    // ── With the clock changed under a running timer ──

    private static final String PHONE = "AA:BB:CC:DD:EE:01";

    private static final class TestClock implements HotspotSleepTimer.Clock {
        long wall = NOW;
        long elapsed = 7 * MINUTE;
        int boot = 3;

        void pass(long ms) {
            wall += ms;
            elapsed += ms;
        }

        @Override public long wallMs() { return wall; }
        @Override public long elapsedMs() { return elapsed; }
        @Override public int bootCount(android.content.Context context) { return boot; }
    }

    private final TestClock clock = new TestClock();
    private final FakeContext context = new FakeContext();

    @After
    public void stopTheTimer() {
        HotspotSleepTimer.cancel(context);
        HotspotSleepTimer.clock = HotspotSleepTimer.SYSTEM_CLOCK;
        HotspotSleepTimer.sender = HotspotSleepTimer.SYSTEM_SENDER;
    }

    private void start(int minutes) {
        HotspotSleepTimer.clock = clock;
        HotspotSleepTimer.schedule(context, new HotspotPeerStore.Peer("S24", PHONE, "", ""),
                minutes, null);
    }

    private long left() {
        return HotspotSleepTimer.getActiveTimerForPeer(context, PHONE, clock.wall);
    }

    /** The alarm on the way to the end, which sets the next one. */
    private void alarm() {
        boolean[] finished = new boolean[1];
        HotspotSleepTimer.onAlarm(context, () -> finished[0] = true);
        assertTrue("the broadcast must be finished", finished[0]);
    }

    @Test
    public void aClockSetBackDoesNotMakeTheTimerLonger() {
        start(60);
        clock.pass(34 * MINUTE);
        clock.wall -= 60 * MINUTE;
        alarm();
        assertEquals(26 * MINUTE, left());
        clock.pass(10 * MINUTE);
        HotspotSleepTimer.restoreIfPending(context, null);
        assertEquals(16 * MINUTE, left());
    }

    @Test
    public void aClockSetBackByDaysDoesNotRestartTheTimer() {
        start(15);
        clock.pass(9 * MINUTE);
        clock.wall -= 3 * 24 * 60 * MINUTE;
        assertEquals("before anything set it again", 6 * MINUTE, left());
        alarm();
        assertEquals(6 * MINUTE, left());
    }

    @Test
    public void aClockSetForwardNeitherDropsNorShortensTheTimer() {
        start(60);
        clock.pass(30 * MINUTE);
        clock.wall += 5 * 60 * MINUTE;
        alarm();
        assertEquals(30 * MINUTE, left());
        HotspotSleepTimer.restoreIfPending(context, null);
        assertEquals(30 * MINUTE, left());
    }

    @Test
    public void afterARestartTheTimerGoesByTheClockAsItWasLastSet() {
        start(60);
        clock.pass(20 * MINUTE);
        clock.wall -= 2 * 60 * MINUTE;
        alarm();
        // The phone restarts, which takes two minutes.
        clock.wall += 2 * MINUTE;
        clock.elapsed = MINUTE;
        clock.boot++;
        HotspotSleepTimer.restoreIfPending(context, null);
        assertEquals(38 * MINUTE, left());
        clock.pass(8 * MINUTE);
        clock.wall -= 60 * MINUTE;
        alarm();
        assertEquals(30 * MINUTE, left());
    }

    @Test
    public void aTimerFoundLongAfterItsEndIsDropped() {
        start(30);
        clock.pass(8 * 60 * MINUTE);
        alarm();
        assertEquals(0L, left());
        clock.pass(-7 * 60 * MINUTE - 45 * MINUTE);
        assertEquals("gone for good", 0L, left());
    }

    @Test
    public void speaksTheCountdownInWords() {
        assertEquals("", HotspotSleepTimer.spokenRemaining(0L));
        assertEquals("Off in less than a minute", HotspotSleepTimer.spokenRemaining(1L));
        assertEquals("Off in less than a minute", HotspotSleepTimer.spokenRemaining(MINUTE - 1L));
        assertEquals("Off in 1 minute", HotspotSleepTimer.spokenRemaining(MINUTE));
        assertEquals("Off in 2 minutes", HotspotSleepTimer.spokenRemaining(MINUTE + 30 * SECOND));
        assertEquals("Off in 24 minutes", HotspotSleepTimer.spokenRemaining(24 * MINUTE));
        assertEquals("Off in 1 hour", HotspotSleepTimer.spokenRemaining(60 * MINUTE - 1L));
        assertEquals("Off in 1 hour 1 minute", HotspotSleepTimer.spokenRemaining(61 * MINUTE));
        assertEquals("Off in 1 hour 30 minutes", HotspotSleepTimer.spokenRemaining(90 * MINUTE));
    }

    @Test
    public void overdueTimerOnBootAcquiresHoldAndFiresImmediately() {
        start(15);
        // Phone reboots and comes back 1 minute past the timer's end.
        clock.wall += 16 * MINUTE;
        clock.elapsed = MINUTE;
        clock.boot++;

        Runnable[] finishSend = new Runnable[1];
        HotspotPeerStore.Peer[] sentPeer = new HotspotPeerStore.Peer[1];
        HotspotSleepTimer.sender = (app, peer, listener, onComplete) -> {
            sentPeer[0] = peer;
            finishSend[0] = () -> {
                if (listener != null) listener.onSleepTimerFired(peer, true, "Turn-off requested.");
                if (onComplete != null) onComplete.run();
            };
        };
        boolean[] holdAcquired = new boolean[1];
        boolean[] holdReleased = new boolean[1];
        boolean[] listenerCalled = new boolean[1];

        HotspotSleepTimer.restoreIfPending(context,
                (peer, ok, msg) -> listenerCalled[0] = ok && PHONE.equals(peer.btAddress),
                () -> {
                    holdAcquired[0] = true;
                    return () -> holdReleased[0] = true;
                });

        assertTrue("broadcast hold must be acquired synchronously on boot", holdAcquired[0]);
        assertNotNull("turn-off must be dispatched immediately", sentPeer[0]);
        assertEquals(PHONE, sentPeer[0].btAddress);
        assertFalse("hold stays active until turn-off finishes", holdReleased[0]);
        assertEquals("saved timer is cleared once firing begins", 0L, left());

        finishSend[0].run();
        assertTrue(listenerCalled[0]);
        assertTrue("hold releases once turn-off completes", holdReleased[0]);
    }

    @Test
    public void futureOrStaleTimerOnBootDoesNotAcquireBroadcastHold() {
        start(30);
        // Phone reboots with 10 minutes left: should rearm, not hold the broadcast.
        clock.wall += 20 * MINUTE;
        clock.elapsed = MINUTE;
        clock.boot++;
        int[] holds = new int[1];
        HotspotSleepTimer.restoreIfPending(context, null, () -> {
            holds[0]++;
            return () -> {};
        });
        assertEquals(0, holds[0]);
        assertEquals(10 * MINUTE, left());

        // Phone reboots again 16 minutes later (6 minutes overdue, past STALE_AFTER_MS).
        clock.wall += 16 * MINUTE;
        clock.elapsed = MINUTE;
        clock.boot++;
        HotspotSleepTimer.restoreIfPending(context, null, () -> {
            holds[0]++;
            return () -> {};
        });
        assertEquals(0, holds[0]);
        assertEquals(0L, left());
    }
}
