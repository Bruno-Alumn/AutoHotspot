// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.brunoalumn.autohotspot.CallRelayManager.CallEvent;
import io.github.brunoalumn.autohotspot.CallRelayManager.CallTracker;
import org.junit.Test;

public final class CallRelayManagerTest {
    private static final long NOW = 1_790_000_000_000L;
    private static final String MAC = "AA:BB:CC:DD:EE:01";

    private static CallEvent call(boolean missed) {
        return new CallEvent("c1", missed, "+34600111222", "Mamá \"Ñ\"", "S24 Ultra", MAC, NOW);
    }

    private static void assertSame(CallEvent want, CallEvent got) {
        assertEquals(want.id, got.id);
        assertEquals(want.missed, got.missed);
        assertEquals(want.num, got.num);
        assertEquals(want.name, got.name);
        assertEquals(want.host, got.host);
        assertEquals(want.hostMac, got.hostMac);
        assertEquals(want.ts, got.ts);
    }

    @Test
    public void ringRoundTrips() {
        String line = CallRelayManager.formatRing(call(false));
        assertTrue(line.startsWith("CALL_RING:{"));
        assertSame(call(false), CallRelayManager.parseRing(line + "\n"));
        assertNull(CallRelayManager.parseEnd(line));
    }

    @Test
    public void endRoundTrips() {
        for (boolean missed : new boolean[] {true, false}) {
            String line = CallRelayManager.formatEnd(call(missed));
            assertTrue(line.startsWith("CALL_END:{"));
            assertSame(call(missed), CallRelayManager.parseEnd(line));
        }
    }

    @Test
    public void rejectsMalformedCalls() {
        for (String line : new String[] {null, "", "CALL_RING", "CALL_RING:", "CALL_RING:{",
                "CALL_RING:{}", "CALL_RING:{\"id\":null}", "CALL_RING:{\"num\":\"1\"}",
                "CALL_ANSWER"}) {
            assertNull(line, CallRelayManager.parseRing(line));
        }
        CallEvent nulls = CallRelayManager.parseRing(
                "CALL_RING:{\"id\":\"c1\",\"num\":null,\"name\":null,\"host\":null}");
        assertNotNull(nulls);
        assertEquals("", nulls.num);
        assertEquals("", nulls.name);
        assertEquals("Hidden number", nulls.caller());
        assertEquals("", CallRelayManager.callIdOf("CALL_ANSWER:{\"call\":null}"));
        assertEquals("", RelayWire.eventKey("CALL_RING:{\"id\":null}"));
    }

    @Test
    public void namesCannotFakeOtherLines() {
        CallEvent c = new CallEvent("c", false, "1\n2", "Bank\u202Egnp\n\u0000x", "h", MAC, NOW);
        assertFalse((c.name + c.num).matches("(?s).*[\\n\\u0000\\u202E].*"));
        assertEquals(RelayWire.MAX_NAME, new CallEvent("c", false, "", "📱".repeat(99) + "x", "",
                "", NOW).name.length(), 1);
    }

    @Test
    public void trustsTheLinkOverTheMessage() {
        CallEvent c = call(false).from("aa:bb:cc:dd:ee:07", "Flip5");
        assertEquals("AA:BB:CC:DD:EE:07", c.hostMac);
        assertEquals("Flip5", c.host);
        assertEquals("c1", c.id);
    }

    @Test
    public void describesTheCaller() {
        assertEquals("Mamá \"Ñ\" (+34600111222)", call(false).caller());
        assertEquals("600", new CallEvent("c", false, "600", "", "", "", 0L).caller());
        assertEquals("600", new CallEvent("c", false, "600", "600", "", "", 0L).caller());
        assertEquals("Hidden number", new CallEvent("c", false, null, null, "", "", 0L).caller());
    }

    @Test
    public void actionsWorkWithAndWithoutTheirCall() {
        for (String cmd : new String[] {"CALL_ANSWER", "CALL_ANSWER_SPEAKER", "CALL_DECLINE"}) {
            assertEquals(cmd, CallRelayManager.formatAction(cmd, ""));
            assertEquals(cmd, CallRelayManager.actionOf(cmd + "\n"));
            assertEquals("", CallRelayManager.callIdOf(cmd));
            String line = CallRelayManager.formatAction(cmd, "c1");
            assertEquals(cmd, CallRelayManager.actionOf(line));
            assertEquals("c1", CallRelayManager.callIdOf(line));
            assertTrue(RelayWire.eventKey(line).startsWith(cmd + "|"));
            assertFalse("a second tap is a new try", RelayWire.eventKey(line).equals(
                    RelayWire.eventKey(CallRelayManager.formatAction(cmd, "c1"))));
        }
        for (String other : new String[] {null, "", "PING", "CALL_DECLINE_SMS:{\"to\":\"600\"}",
                "CALL_RING:{}", "CALL_ANSWERS", "call_answer"}) {
            assertEquals(other, "", CallRelayManager.actionOf(other));
        }
    }

    @Test
    public void anUnansweredCallIsMissed() {
        CallTracker t = new CallTracker();
        assertFalse(t.isRinging());
        assertEquals("c1", t.ring("600", "c1"));
        assertTrue(t.isRinging());
        CallEvent end = t.end(false, NOW);
        assertEquals("c1", end.id);
        assertEquals("600", end.num);
        assertTrue(end.missed);
        assertFalse(t.isRinging());
        assertNull(t.end(false, NOW));
    }

    @Test
    public void anAnsweredOrDeclinedCallIsNot() {
        CallTracker t = new CallTracker();
        t.ring("600", "c1");
        assertFalse(t.end(true, NOW).missed);
        assertNull("hanging up later", t.end(false, NOW));
        t.ring("600", "c2");
        t.setDeclined(true);
        assertFalse(t.end(false, NOW).missed);
        t.ring("600", "c3");
        assertTrue("the next call starts afresh", t.end(false, NOW).missed);
    }

    @Test
    public void aDeclineThatDidNotGoThroughStillCountsAsMissed() {
        CallTracker t = new CallTracker();
        t.ring("600", "c1");
        // Marked before Android is asked to end the call, and taken back when Android refuses.
        t.setDeclined(true);
        t.setDeclined(false);
        assertTrue(t.end(false, NOW).missed);
    }

    @Test
    public void knowsWhenPhoneStatesDoNotSettleIt() {
        CallTracker t = new CallTracker();
        t.ring("600", "c1");
        t.end(true, NOW);
        assertFalse("answered", t.isUnsure());
        // A second caller during that call: answered and given up look the same.
        t.ring("700", "c2");
        t.end(true, NOW);
        assertTrue(t.isUnsure());
        t.end(false, NOW);
        t.ring("600", "c3");
        t.end(false, NOW);
        assertTrue("missed or rejected", t.isUnsure());
        t.ring("600", "c4");
        t.setDeclined(true);
        t.end(false, NOW);
        assertFalse("declined from another phone", t.isUnsure());
        // One the user makes also counts as being in a call.
        t.end(true, NOW);
        t.ring("700", "c5");
        t.end(true, NOW);
        assertTrue(t.isUnsure());
    }

    @Test
    public void aCallTheUserMakesIsNotRelayed() {
        CallTracker t = new CallTracker();
        assertNull(t.end(true, NOW));
        assertNull(t.end(false, NOW));
    }

    @Test
    public void announcesEachCallOnce() {
        CallTracker t = new CallTracker();
        assertNotNull(t.ring("600", "c1"));
        assertNull(t.ring("600", "c2"));
        assertNull(t.ring(null, "c3"));
        assertEquals("another caller took over", "c4", t.ring("700", "c4"));
        assertEquals("c4", t.end(false, NOW).id);
        assertNotNull(t.ring(null, "c5"));
        assertNull(t.ring("600", "c6"));
    }

    @Test
    public void aLateTapDoesNotTouchTheNextCall() {
        CallTracker t = new CallTracker();
        t.ring("600", "c2");
        assertFalse(t.matches("c1"));
        assertTrue(t.matches("c2"));
        assertTrue(t.matches(""));
    }

    // ── Which call a ring notification belongs to ──

    private static final String S24 = "AA:BB:CC:DD:EE:01";
    private static final String FLIP = "AA:BB:CC:DD:EE:03";

    @Test
    public void aCallRingsOnceAndItsEndTakesTheRingDown() {
        CallRelayManager.RingBook book = new CallRelayManager.RingBook();
        assertTrue(book.ring(S24, "c1"));
        assertTrue("the same ring again only updates it", book.ring(S24, "c1"));
        assertFalse(book.isShowingAnother(S24, "c1"));
        assertTrue(book.end(S24, "c1"));
    }

    @Test
    public void aRingThatArrivesAfterItsCallEndedIsNotShown() {
        CallRelayManager.RingBook book = new CallRelayManager.RingBook();
        book.end(S24, "c1");
        assertFalse(book.ring(S24, "c1"));
        assertTrue("another call from that phone still rings", book.ring(S24, "c2"));
        assertTrue("and so does the same id from another phone", book.ring(FLIP, "c1"));
    }

    @Test
    public void theLateEndOfOneCallLeavesTheNextCallRinging() {
        CallRelayManager.RingBook book = new CallRelayManager.RingBook();
        book.ring(S24, "c1");
        // Turned down, and the caller tries again before word of the first call's end arrives.
        book.ring(S24, "c2");
        assertFalse(book.end(S24, "c1"));
        assertFalse(book.isShowingAnother(S24, "c2"));
        assertTrue(book.isShowingAnother(S24, "c1"));
        assertTrue(book.end(S24, "c2"));
        // Both are over for good.
        assertFalse(book.ring(S24, "c1"));
        assertFalse(book.ring(S24, "c2"));
    }

    @Test
    public void aLateTapOrReplyDoesNotReplaceTheNextCallsRing() {
        CallRelayManager.RingBook book = new CallRelayManager.RingBook();
        book.ring(S24, "c1");
        book.ring(S24, "c2");
        // What cancelRing() and finishTyped() ask before touching the notification.
        assertFalse(book.clear(S24, "c1"));
        assertTrue(book.isShowingAnother(S24, "c1"));
        assertTrue(book.clear(S24, "c2"));
    }

    @Test
    public void anAnsweredCallStopsShowingButIsNotOverYet() {
        CallRelayManager.RingBook book = new CallRelayManager.RingBook();
        book.ring(S24, "c1");
        assertTrue(book.clear(S24, "c1"));
        // A failed tap may put the ring back until the call really ends.
        assertTrue(book.ring(S24, "c1"));
        assertTrue(book.end(S24, "c1"));
        assertFalse(book.ring(S24, "c1"));
    }

    @Test
    public void eachPhoneHasItsOwnRing() {
        CallRelayManager.RingBook book = new CallRelayManager.RingBook();
        book.ring(S24, "c1");
        book.ring(FLIP, "c9");
        assertFalse(book.isShowingAnother(S24, "c1"));
        assertFalse(book.isShowingAnother(FLIP, "c9"));
        assertTrue(book.end(FLIP, "c9"));
        assertFalse("the other phone still rings", book.isShowingAnother(S24, "c1"));
        assertTrue(book.end(S24, "c1"));
    }

    @Test
    public void afterARestartARingOfUnknownOriginMayBeTakenDown() {
        CallRelayManager.RingBook book = new CallRelayManager.RingBook();
        // Nothing is known, but a notification from before may still be on screen.
        assertFalse(book.isShowingAnother(S24, "c1"));
        assertTrue(book.clear(S24, "c1"));
        assertTrue(book.end(S24, "c1"));
    }

    @Test
    public void remembersEndedCallsWithoutGrowingForever() {
        CallRelayManager.RingBook book = new CallRelayManager.RingBook();
        for (int i = 0; i < 200; i++) book.end(S24, "old" + i);
        assertFalse("a recent call stays over", book.ring(S24, "old199"));
        assertTrue("one from long ago was let go", book.ring(S24, "old0"));
    }

    @Test
    public void ringBookSeparatesHostAndCallId() {
        CallRelayManager.RingBook book = new CallRelayManager.RingBook();
        book.end("AA", "BC");
        assertTrue(book.ring("AAB", "C"));
    }

    @Test
    public void relayIsOffUntilTurnedOnAndAReceiverKeepsItsCalls() {
        FakeContext context = new FakeContext();
        assertFalse(CallRelayManager.isRelayEnabled(context));
        assertFalse(HotspotHostService.shouldListen(context));
        CallRelayManager.setRelayEnabled(context, true);
        assertTrue(HotspotHostService.shouldListen(context));
        HotspotPeerStore.setDeviceRole(context, HotspotPeerStore.ROLE_CLIENT);
        assertFalse(CallRelayManager.sharesFromThisPhone(context));
        HotspotPeerStore.setDeviceRole(context, HotspotPeerStore.ROLE_HOST);
        assertTrue(CallRelayManager.sharesFromThisPhone(context));
    }

    @Test
    public void callLogBackfillRespectsCallerIdPresentationAndSentinels() {
        assertEquals("+34600111222", CallRelayManager.allowedCallLogNumber(
                " +34600111222 ", android.provider.CallLog.Calls.PRESENTATION_ALLOWED));
        assertEquals("", CallRelayManager.allowedCallLogNumber(
                "+34600111222", android.provider.CallLog.Calls.PRESENTATION_RESTRICTED));
        assertEquals("", CallRelayManager.allowedCallLogNumber(
                "+34600111222", android.provider.CallLog.Calls.PRESENTATION_UNKNOWN));
        assertEquals("", CallRelayManager.allowedCallLogNumber(
                "-2", android.provider.CallLog.Calls.PRESENTATION_ALLOWED));
        assertEquals("", CallRelayManager.allowedCallLogNumber(
                "-1", android.provider.CallLog.Calls.PRESENTATION_ALLOWED));
        assertEquals("", CallRelayManager.allowedCallLogNumber(
                null, android.provider.CallLog.Calls.PRESENTATION_ALLOWED));
    }

    @Test
    public void callLogMatchingRejectsSentinelsRestrictedAndShortSuffixCollisions() {
        int allowed = android.provider.CallLog.Calls.PRESENTATION_ALLOWED;
        int restricted = android.provider.CallLog.Calls.PRESENTATION_RESTRICTED;
        // Sentinels "-1", "-2", "-3" must never match numbers ending in 1, 2, or 3.
        assertFalse(CallRelayManager.callLogNumbersMatch("+34600111221", "-1", allowed));
        assertFalse(CallRelayManager.callLogNumbersMatch("+34600111222", "-2", allowed));
        assertFalse(CallRelayManager.callLogNumbersMatch("+34600111223", "-3", allowed));
        // Restricted presentation must never match even when digits are present.
        assertFalse(CallRelayManager.callLogNumbersMatch("+34600111222", "+34600111222", restricted));
        // Short service codes must not suffix-match full subscriber numbers.
        assertFalse(CallRelayManager.callLogNumbersMatch("+34600111112", "112", allowed));
        assertFalse(CallRelayManager.callLogNumbersMatch("112", "+34600111112", allowed));
        // Exact short-code match and >=7-digit local/international suffix matches still work.
        assertTrue(CallRelayManager.callLogNumbersMatch("112", "112", allowed));
        assertTrue(CallRelayManager.callLogNumbersMatch("+34600111222", "600 111 222", allowed));
        assertTrue(CallRelayManager.callLogNumbersMatch("600111222", "+34 600-111-222", allowed));
    }

    @Test
    public void awaitBaselineHandlesCompletedLateTimedOutAndFailedFutures() {
        assertEquals(-1L, CallRelayManager.awaitBaseline(null, 50L));
        assertEquals(42L, CallRelayManager.awaitBaseline(
                java.util.concurrent.CompletableFuture.completedFuture(42L), 50L));

        java.util.concurrent.CompletableFuture<Long> late = new java.util.concurrent.CompletableFuture<>();
        new Thread(() -> {
            try {
                Thread.sleep(40L);
            } catch (InterruptedException ignored) {}
            late.complete(99L);
        }).start();
        assertEquals(99L, CallRelayManager.awaitBaseline(late, 500L));

        java.util.concurrent.CompletableFuture<Long> stalled = new java.util.concurrent.CompletableFuture<>();
        assertEquals(-1L, CallRelayManager.awaitBaseline(stalled, 30L));

        java.util.concurrent.CompletableFuture<Long> failed = new java.util.concurrent.CompletableFuture<>();
        failed.completeExceptionally(new RuntimeException("boom"));
        assertEquals(-1L, CallRelayManager.awaitBaseline(failed, 50L));
    }

    @Test
    public void declineWithSmsChecksSmsPermissionBeforeHangingUpAndActionReceiverGuardsLength() {
        FakeContext ctx = new FakeContext();
        String line = SmsRelayManager.formatDeclineSms(new SmsRelayManager.OutgoingSms(
                "m1", "+34600111222", "Calling back", "c1"));
        assertEquals(SmsRelayManager.ERR_NO_SMS_PERM, CallRelayManager.declineWithSms(ctx, line));

        assertEquals("", CallActionReceiver.validateDeclineText(""));
        assertEquals("Too long for a text", CallActionReceiver.validateDeclineText(
                "x".repeat(SmsRelayManager.MAX_REPLY + 1)));
        assertNull(CallActionReceiver.validateDeclineText("On my way"));

        assertTrue(CallActionReceiver.isStillRingingReply(null));
        assertTrue(CallActionReceiver.isStillRingingReply(CallRelayManager.ERR_BAD_REQUEST));
        assertTrue(CallActionReceiver.isStillRingingReply(SmsRelayManager.ERR_NO_SMS_PERM));
        assertFalse(CallActionReceiver.isStillRingingReply(CallRelayManager.ERR_NOT_RINGING));
        assertTrue(CallActionReceiver.ACTION_BROADCAST_BUDGET_MS > PeerRelayClient.ACTION_BUDGET_MS);
    }

    @Test
    public void declineWithTextNeverKeepsAFinishedCallRinging() {
        String over = CallRelayManager.declineSmsProblem(false, CallRelayManager.ERR_NOT_RINGING);
        assertEquals(CallRelayManager.ERR_NOT_RINGING, over);
        assertFalse(CallActionReceiver.isStillRingingReply(over));
        assertEquals(SmsRelayManager.ERR_NO_SMS_PERM,
                CallRelayManager.declineSmsProblem(false, null));
        assertEquals(CallRelayManager.ERR_NO_CALL_PERM,
                CallRelayManager.declineSmsProblem(true, CallRelayManager.ERR_NO_CALL_PERM));
        assertNull(CallRelayManager.declineSmsProblem(true, null));
    }

    @Test
    public void refusesACallWithAnOverlongId() {
        String longest = "i".repeat(64);
        assertEquals(longest, CallRelayManager.parseRing(
                "CALL_RING:{\"id\":\"" + longest + "\"}").id);
        assertNull(CallRelayManager.parseRing("CALL_RING:{\"id\":\"" + longest + "i\"}"));
        // The ids of calls that are over are kept.
        assertNull(CallRelayManager.parseEnd("CALL_END:{\"id\":\"" + longest + "i\"}"));
    }
}
