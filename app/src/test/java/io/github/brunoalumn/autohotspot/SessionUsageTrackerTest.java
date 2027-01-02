// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.net.TrafficStats;
import org.junit.Test;

public final class SessionUsageTrackerTest {
    private static final long MB = SessionUsageTracker.BYTES_PER_MB;
    private static final long GB = SessionUsageTracker.BYTES_PER_GB;
    private static final long MIN = 60_000L;

    @Test
    public void formatsBytes() {
        assertEquals("0 MB", SessionUsageTracker.formatBytes(-5L));
        assertEquals("0 MB", SessionUsageTracker.formatBytes(0L));
        assertEquals("<1 MB", SessionUsageTracker.formatBytes(MB - 1L));
        assertEquals("1 MB", SessionUsageTracker.formatBytes(MB));
        assertEquals("14 MB", SessionUsageTracker.formatBytes(14L * MB));
        assertEquals("184 MB", SessionUsageTracker.formatBytes(184L * MB));
        assertEquals("1023 MB", SessionUsageTracker.formatBytes(GB - 1L));
        assertEquals("1.00 GB", SessionUsageTracker.formatBytes(GB));
        assertEquals("1.24 GB", SessionUsageTracker.formatBytes(1270L * MB));
    }

    @Test
    public void formatsDuration() {
        assertEquals("<1m", SessionUsageTracker.formatDuration(-MIN));
        assertEquals("<1m", SessionUsageTracker.formatDuration(MIN - 1L));
        assertEquals("1m", SessionUsageTracker.formatDuration(MIN));
        assertEquals("18m", SessionUsageTracker.formatDuration(18L * MIN));
        assertEquals("59m", SessionUsageTracker.formatDuration(60L * MIN - 1L));
        assertEquals("1h", SessionUsageTracker.formatDuration(60L * MIN));
        assertEquals("1h 12m", SessionUsageTracker.formatDuration(72L * MIN));
    }

    @Test
    public void speaksBytesAndDurationInWords() {
        assertEquals("0 MB", SessionUsageTracker.spokenBytes(0L));
        assertEquals("less than 1 MB", SessionUsageTracker.spokenBytes(MB - 1L));
        assertEquals("14 MB", SessionUsageTracker.spokenBytes(14L * MB));
        assertEquals("1.00 GB", SessionUsageTracker.spokenBytes(GB));

        assertEquals("less than a minute", SessionUsageTracker.spokenDuration(-MIN));
        assertEquals("less than a minute", SessionUsageTracker.spokenDuration(MIN - 1L));
        assertEquals("1 minute", SessionUsageTracker.spokenDuration(MIN));
        assertEquals("18 minutes", SessionUsageTracker.spokenDuration(18L * MIN));
        assertEquals("1 hour", SessionUsageTracker.spokenDuration(60L * MIN));
        assertEquals("1 hour 1 minute", SessionUsageTracker.spokenDuration(61L * MIN));
        assertEquals("2 hours 12 minutes", SessionUsageTracker.spokenDuration(132L * MIN));
    }

    @Test
    public void formatsSummary() {
        assertEquals("This session · 184 MB · 18m", SessionUsageTracker.formatSummary(
                new SessionUsageTracker.SessionStats(184L * MB, 18L * MIN, true, false)));
    }

    @Test
    public void deltaIgnoresUnsupportedAndResetCounters() {
        assertEquals(50L, SessionUsageTracker.computeDeltaBytes(100L, 150L));
        assertEquals(150L, SessionUsageTracker.computeDeltaBytes(0L, 150L));
        assertEquals(0L, SessionUsageTracker.computeDeltaBytes(150L, 100L));
        assertEquals(0L, SessionUsageTracker.computeDeltaBytes(TrafficStats.UNSUPPORTED, 150L));
        assertEquals(0L, SessionUsageTracker.computeDeltaBytes(100L, TrafficStats.UNSUPPORTED));
    }

    @Test
    public void totalIsUnsupportedIfEitherDirectionIs() {
        long unsupported = TrafficStats.UNSUPPORTED;
        assertEquals(30L, SessionUsageTracker.combineTotals(10L, 20L));
        assertEquals(unsupported, SessionUsageTracker.combineTotals(unsupported, 20L));
        assertEquals(unsupported, SessionUsageTracker.combineTotals(10L, unsupported));
        assertEquals(unsupported, SessionUsageTracker.combineTotals(unsupported, unsupported));
    }

    @Test
    public void highBurnRateIsFastOrLarge() {
        assertFalse(SessionUsageTracker.isHighBurnRate(250L * MB - 1L, MIN));
        assertTrue(SessionUsageTracker.isHighBurnRate(250L * MB, 30L * MIN - 1L));
        assertFalse(SessionUsageTracker.isHighBurnRate(250L * MB, 30L * MIN));
        assertFalse(SessionUsageTracker.isHighBurnRate(500L * MB - 1L, 60L * MIN));
        assertTrue(SessionUsageTracker.isHighBurnRate(500L * MB, 600L * MIN));
    }

    @Test
    public void endSessionByPeerIsCaseInsensitiveAndPreservesOtherPeers() {
        FakeContext ctx = new FakeContext();
        ctx.getSharedPreferences("autohotspot_session", 0).edit()
                .putString("peerAddress", "AA:BB:CC:DD:EE:01")
                .putLong("startTimeMs", 1_700_000_000_000L)
                .apply();
        // Null/mismatched peer preserves active session.
        SessionUsageTracker.endSession(ctx, null);
        SessionUsageTracker.endSession(ctx, "AA:BB:CC:DD:EE:02");
        assertEquals("AA:BB:CC:DD:EE:01",
                ctx.getSharedPreferences("autohotspot_session", 0).getString("peerAddress", ""));

        // Case-insensitive match clears the session.
        SessionUsageTracker.endSession(ctx, "aa:bb:cc:dd:ee:01");
        assertEquals("",
                ctx.getSharedPreferences("autohotspot_session", 0).getString("peerAddress", ""));
    }
}
