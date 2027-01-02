// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public final class EventDedupeTest {
    private static final long NOW = 1_790_000_000_000L;
    private final EventDedupe events = new EventDedupe();
    private final AtomicInteger runs = new AtomicInteger();

    private String run(String key, long now) {
        return events.run(key, now, () -> "OK:" + runs.incrementAndGet());
    }

    @Test
    public void aRepeatGetsTheFirstAnswerWithoutRunningAgain() {
        assertEquals("OK:1", run("A|SMS_SEND|1", NOW));
        assertEquals("OK:1", run("A|SMS_SEND|1", NOW + 5_000L));
        assertEquals(1, runs.get());
    }

    @Test
    public void otherEventsAndOtherPhonesRunOnTheirOwn() {
        run("A|CALL_RING|1", NOW);
        run("A|CALL_END|1", NOW);
        run("B|CALL_RING|1", NOW);
        assertEquals(3, runs.get());
    }

    @Test
    public void forgetsAfterAWhile() {
        run("A|SMS_IN|1", NOW);
        run("A|SMS_IN|1", NOW + EventDedupe.KEEP_MS + 1L);
        assertEquals(2, runs.get());
    }

    @Test
    public void aRepeatDuringTheFirstWaitsForIt() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        Thread first = new Thread(() -> events.run("A|SMS_SEND|1", NOW, () -> {
            runs.incrementAndGet();
            started.countDown();
            try {
                finish.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {}
            return "OK:SMS_SEND";
        }));
        first.start();
        assertTrue(started.await(5, TimeUnit.SECONDS));
        String[] second = {null};
        Thread repeat = new Thread(() -> second[0] = run("A|SMS_SEND|1", NOW));
        repeat.start();
        finish.countDown();
        repeat.join(5_000L);
        first.join(5_000L);
        assertEquals("OK:SMS_SEND", second[0]);
        assertEquals(1, runs.get());
    }

    @Test
    public void aCrashIsAnErrorAndIsEvictedForRetry() {
        assertEquals("ERR:FAILED", events.run("A|X|1", NOW, () -> {
            throw new IllegalStateException();
        }));
        assertEquals("OK:1", run("A|X|1", NOW + 100L));
        assertEquals(1, runs.get());
    }

    @Test
    public void boundedWaitUnblocksWhenFirstAttemptStalls() throws Exception {
        EventDedupe shortWait = new EventDedupe(120L);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread slow = new Thread(() -> shortWait.run("A|STALL|1", NOW, () -> {
            started.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {}
            return "OK:LATE";
        }));
        slow.start();
        assertTrue(started.await(2, TimeUnit.SECONDS));
        assertEquals("ERR:FAILED", shortWait.run("A|STALL|1", NOW, () -> "OK:RETRY"));
        release.countDown();
        slow.join(2_000L);
        // After timeout eviction, a fresh retry can execute cleanly.
        assertEquals("OK:AFTER", shortWait.run("A|STALL|1", NOW, () -> "OK:AFTER"));
    }

    @Test
    public void readsTheEventFromTheLine() {
        assertEquals("CALL_RING|7", RelayWire.eventKey("CALL_RING:{\"id\":\"7\"}"));
        assertEquals("OTP|x", RelayWire.eventKey(OtpForwarder.formatOtpCommand(
                new OtpForwarder.OtpPayload("7741", "Bank", NOW), "x")));
        for (String line : new String[] {null, "", "PING", "OTP:{\"code\":\"7741\"}", "SMS_IN:{",
                "CALL_ANSWER:{\"call\":\"7\"}", ":{\"id\":\"7\"}", "   :{\"id\":\"7\"}"}) {
            assertEquals(line, "", RelayWire.eventKey(line));
        }
    }

    @Test
    public void clipHandlesSmallAndNullBoundsSafely() {
        assertEquals("", RelayWire.clip(null, 5));
        assertEquals("", RelayWire.clip("abc", 0));
        assertEquals("", RelayWire.clip("abc", -1));
        assertEquals("…", RelayWire.clip("abc", 1));
        assertEquals("a…", RelayWire.clip("abc", 2));
    }
}
