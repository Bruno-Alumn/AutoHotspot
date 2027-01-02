// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.brunoalumn.autohotspot.PeerRelayClient.Route;
import io.github.brunoalumn.autohotspot.RelayTest.Ping;
import io.github.brunoalumn.autohotspot.RelayTest.Plan;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

public final class RelayTestTest {
    private static final long NOW = 1_790_000_000_000L;
    private static final String MAC = "AA:BB:CC:DD:EE:01";

    @After
    public void cleanWaiting() {
        RelayTest.forget("w1");
        RelayTest.forget("w2");
        RelayTest.forget("w3");
    }

    // ── Wire format ──

    @Test
    public void aTestRoundTrips() {
        String line = RelayTest.format(new Ping("t1", RelayTest.KIND_SMS, false, "", NOW));
        assertTrue(line, line.startsWith("RELAY_TEST:{"));
        assertFalse(line.contains("\n"));
        Ping got = RelayTest.parse(line + "\n");
        assertEquals("t1", got.id);
        assertEquals(RelayTest.KIND_SMS, got.kind);
        assertFalse(got.echo);
        assertEquals("", got.re);
        assertEquals(NOW, got.ts);
    }

    @Test
    public void aRequestForAnAlertRoundTrips() {
        Ping got = RelayTest.parse(RelayTest.format(
                new Ping("t1", RelayTest.KIND_CALL, true, "", NOW)));
        assertTrue(got.echo);
        assertEquals(RelayTest.KIND_CALL, got.kind);
        Ping back = RelayTest.parse(RelayTest.format(
                new Ping("t2", RelayTest.KIND_CALL, false, "t1", NOW)));
        assertFalse(back.echo);
        assertEquals("t1", back.re);
    }

    @Test
    public void carriesAnIdAKindAndATimeAndNothingPrivate() throws Exception {
        String line = RelayTest.format(new Ping("t1", RelayTest.KIND_CALL, false, "", NOW));
        JSONObject o = new JSONObject(line.substring(RelayTest.CMD_PREFIX.length()));
        assertEquals(3, o.length());
        assertEquals("t1", o.getString("id"));
        assertEquals("call", o.getString("kind"));
        assertEquals(NOW, o.getLong("ts"));
        JSONObject asked = new JSONObject(RelayTest.format(new Ping("t1", "sms", true, "", NOW))
                .substring(RelayTest.CMD_PREFIX.length()));
        assertEquals(4, asked.length());
        assertTrue(asked.getBoolean("echo"));
        JSONObject back = new JSONObject(RelayTest.format(new Ping("t2", "sms", false, "t1", NOW))
                .substring(RelayTest.CMD_PREFIX.length()));
        assertEquals(4, back.length());
        assertEquals("t1", back.getString("re"));
    }

    @Test
    public void readsWhatAnotherVersionMightSend() {
        Ping bare = RelayTest.parse("RELAY_TEST:{\"id\":\"t1\"}");
        assertEquals(RelayTest.KIND_CALL, bare.kind);
        assertFalse(bare.echo);
        assertEquals(0L, bare.ts);
        assertEquals(RelayTest.KIND_CALL,
                RelayTest.parse("RELAY_TEST:{\"id\":\"t1\",\"kind\":\"video\"}").kind);
        assertEquals(RelayTest.KIND_SMS, RelayTest.parse(
                "  RELAY_TEST: {\"id\":\"t1\",\"kind\":\"sms\",\"extra\":[1,2]}  ").kind);
    }

    @Test
    public void rejectsMalformedTests() {
        for (String line : new String[] {null, "", "RELAY_TEST", "RELAY_TEST:", "RELAY_TEST:{",
                "RELAY_TEST:{}", "RELAY_TEST:{\"id\":null}", "RELAY_TEST:{\"id\":\"\"}",
                "RELAY_TEST:{\"id\":\"  \"}",
                "RELAY_TEST:[1]", "RELAY_TEST:hello", "SMS_IN:{\"id\":\"t1\"}",
                "CALL_RING:{\"id\":\"t1\"}", "relay_test:{\"id\":\"t1\"}",
                "RELAY_TEST:{\"id\":\"" + "x".repeat(65) + "\"}",
                "RELAY_TEST:{\"id\":\"t1\",\"re\":\"" + "x".repeat(65) + "\"}"}) {
            assertNull(line, RelayTest.parse(line));
        }
        Ping nullRe = RelayTest.parse("RELAY_TEST:{\"id\":\"t1\",\"kind\":null,\"re\":null}");
        assertNotNull(nullRe);
        assertEquals(RelayTest.KIND_CALL, nullRe.kind);
        assertEquals("", nullRe.re);
        assertNotNull(RelayTest.parse("RELAY_TEST:{\"id\":\"" + "x".repeat(64) + "\"}"));
    }

    @Test
    public void aRealIdFits() {
        String id = WifiCrypto.newId();
        assertEquals(id, RelayTest.parse(RelayTest.format(new Ping(id, "call", true, id, NOW))).id);
    }

    @Test
    public void aSecondCopyOverTheOtherLinkIsTheSameEvent() {
        String line = RelayTest.format(new Ping("t1", RelayTest.KIND_CALL, false, "", NOW));
        assertEquals("RELAY_TEST|t1", RelayWire.eventKey(line));
        assertNotEquals(RelayWire.eventKey(line), RelayWire.eventKey(
                RelayTest.format(new Ping("t2", RelayTest.KIND_CALL, false, "", NOW))));
    }

    @Test
    public void handledOnceHoweverOftenItArrives() {
        EventDedupe events = new EventDedupe();
        AtomicInteger shown = new AtomicInteger();
        String line = RelayTest.format(new Ping("t1", RelayTest.KIND_CALL, false, "", NOW));
        String key = MAC + "|" + RelayWire.eventKey(line);
        for (int i = 0; i < 3; i++) {
            assertEquals(RelayTest.RESP_OK, events.run(key, NOW + i, () -> {
                shown.incrementAndGet();
                return RelayTest.plan(line, true, "n", NOW).reply;
            }));
        }
        assertEquals(1, shown.get());
    }

    @Test
    public void countsAsATestInRecentActivityAndAsNothingElse() {
        String line = RelayTest.format(new Ping("t1", RelayTest.KIND_SMS, false, "", NOW));
        assertEquals(RelayLog.Kind.TEST, RelayLog.kindOf(line));
        assertEquals("OK", RelayLog.outcomeOf(RelayTest.RESP_OK));
        assertTrue(RelayWire.isOk(RelayTest.RESP_OK));
        assertFalse(RelayWire.isOk(RelayTest.ERR_NO_NOTIFICATIONS));
        assertEquals("Notifications are off", RelayLog.outcomeOf(RelayTest.ERR_NO_NOTIFICATIONS));
        // It must never be taken for a call or a text, which would act on the SIM.
        assertFalse(line.startsWith("CALL_"));
        assertFalse(line.startsWith("SMS_"));
        assertEquals("", CallRelayManager.actionOf(line));
        assertNull(SmsRelayManager.parseSend(line));
        assertNull(SmsRelayManager.parseIncoming(line));
        assertNull(CallRelayManager.parseRing(line));
    }

    @Test
    public void aPhoneThatDoesNotKnowTheTestTurnsItDown() {
        String line = RelayTest.format(new Ping("t1", RelayTest.KIND_CALL, false, "", NOW));
        String old = HotspotProtocol.responseFor(HotspotProtocol.normalizeCommand(line), "S24");
        assertFalse(RelayWire.isOk(old));
        assertEquals("Update AutoHotspot on S24 to test alerts", RelayTest.describeError("S24", old));
    }

    // ── Deciding ──

    @Test
    public void aTestIsShownAndAnswered() {
        String line = RelayTest.format(new Ping("t1", RelayTest.KIND_SMS, false, "r9", NOW));
        Plan plan = RelayTest.plan(line, true, "new", NOW + 5);
        assertEquals("OK:RELAY_TEST", plan.reply);
        assertNull(plan.bounce);
        assertEquals("t1", plan.show.id);
        assertEquals(RelayTest.KIND_SMS, plan.show.kind);
        assertEquals("r9", plan.show.re);
    }

    @Test
    public void aRequestIsAnsweredWithATestOfTheSameKindAndShowsNothingHere() {
        for (String kind : new String[] {RelayTest.KIND_CALL, RelayTest.KIND_SMS}) {
            String line = RelayTest.format(new Ping("t1", kind, true, "", NOW));
            Plan plan = RelayTest.plan(line, true, "new", NOW + 5);
            assertEquals("OK:RELAY_TEST", plan.reply);
            assertNull(plan.show);
            assertEquals("new", plan.bounce.id);
            assertEquals(kind, plan.bounce.kind);
            assertEquals("t1", plan.bounce.re);
            assertEquals(NOW + 5, plan.bounce.ts);
        }
    }

    @Test
    public void twoPhonesCanNeverKeepEachOtherRinging() {
        String asked = RelayTest.format(new Ping("t1", RelayTest.KIND_CALL, true, "", NOW));
        Plan there = RelayTest.plan(asked, true, "t2", NOW);
        assertFalse(there.bounce.echo);
        // What comes back is shown, and that is the end of it.
        Plan here = RelayTest.plan(RelayTest.format(there.bounce), true, "t3", NOW);
        assertNull(here.bounce);
        assertNotNull(here.show);
        assertEquals("t1", here.show.re);
    }

    @Test
    public void aPhoneThisOneDoesNotShareWithGetsNothing() {
        for (boolean echo : new boolean[] {false, true}) {
            String line = RelayTest.format(new Ping("t1", RelayTest.KIND_CALL, echo, "", NOW));
            Plan plan = RelayTest.plan(line, false, "new", NOW);
            assertEquals(CallRelayManager.ERR_RELAY_OFF, plan.reply);
            assertNull(plan.show);
            assertNull(plan.bounce);
        }
        // Not even word of whether the line made sense.
        assertEquals(CallRelayManager.ERR_RELAY_OFF,
                RelayTest.plan("RELAY_TEST:{", false, "new", NOW).reply);
    }

    @Test
    public void aLineThatMakesNoSenseDoesNothing() {
        for (String line : new String[] {"RELAY_TEST:{}", "RELAY_TEST:", "RELAY_TEST:{\"echo\":true}",
                null}) {
            Plan plan = RelayTest.plan(line, true, "new", NOW);
            assertEquals(CallRelayManager.ERR_BAD_REQUEST, plan.reply);
            assertNull(plan.show);
            assertNull(plan.bounce);
        }
    }

    // ── Waiting for the alert ──

    @Test
    public void theAlertThatWasAskedForEndsTheWait() throws Exception {
        CompletableFuture<Route> arrival = RelayTest.expect("w1");
        assertFalse(arrival.isDone());
        RelayTest.arrived("someone-else", Route.LAN);
        assertFalse(arrival.isDone());
        RelayTest.arrived("w1", Route.TAILSCALE);
        assertEquals(Route.TAILSCALE, arrival.get(1, TimeUnit.SECONDS));
    }

    @Test
    public void onlyTheFirstArrivalCounts() throws Exception {
        CompletableFuture<Route> arrival = RelayTest.expect("w2");
        RelayTest.arrived("w2", Route.BLUETOOTH);
        RelayTest.arrived("w2", Route.TAILSCALE);
        assertEquals(Route.BLUETOOTH, arrival.get(1, TimeUnit.SECONDS));
    }

    @Test
    public void anAlertNobodyWaitsForIsJustShown() {
        RelayTest.arrived(null, Route.LAN);
        RelayTest.arrived("", Route.LAN);
        RelayTest.arrived("never-asked", Route.LAN);
        CompletableFuture<Route> arrival = RelayTest.expect("w3");
        RelayTest.forget("w3");
        RelayTest.arrived("w3", Route.LAN);
        assertFalse("given up on, so a late alert ends no wait", arrival.isDone());
    }

    // ── Wording ──

    @Test
    public void theAlertSaysHowItArrived() {
        assertEquals("Arrived via Tailscale. Nothing is ringing.", RelayTest.detail(Route.TAILSCALE));
        assertEquals("Arrived via Home Wi-Fi. Nothing is ringing.", RelayTest.detail(Route.LAN));
        assertEquals("Arrived via Bluetooth. Nothing is ringing.",
                RelayTest.detail(Route.BLUETOOTH));
        assertEquals("Preview on this phone. Nothing is ringing.", RelayTest.detail(Route.NONE));
        assertEquals("Preview on this phone. Nothing is ringing.", RelayTest.detail(null));
        assertEquals("Test text from S24, arrived via Tailscale.",
                RelayTest.testText("S24", Route.TAILSCALE));
        assertEquals("This is how a text to another of your phones looks here.",
                RelayTest.testText("this phone", Route.NONE));
    }

    @Test
    public void theSenderLearnsWhichLinkCarriedIt() {
        assertEquals("Shown on Fold via Bluetooth", RelayTest.deliveredText("Fold", Route.BLUETOOTH));
        assertEquals("Shown on Fold via Home Wi-Fi", RelayTest.deliveredText("Fold", Route.LAN));
        assertEquals("Shown on Fold", RelayTest.deliveredText("Fold", Route.NONE));
        assertEquals("Alert from S24 arrived via Tailscale",
                RelayTest.arrivedText("S24", Route.TAILSCALE));
        assertEquals("Alert from S24 arrived", RelayTest.arrivedText("S24", null));
    }

    @Test
    public void saysWhatToCheckWhenTheAlertDoesNotComeBack() {
        assertEquals("S24 heard this phone via Bluetooth, but its alert didn't get back. Check "
                + "that it shares calls & texts with this phone.",
                RelayTest.noEchoText("S24", Route.BLUETOOTH));
    }

    @Test
    public void saysWhatToDoAboutEachFailure() {
        assertEquals("Couldn't reach S24. Check Bluetooth, Wi-Fi or Tailscale on both phones.",
                RelayTest.describeError("S24", null));
        assertEquals("Share calls & texts is off on S24, or it doesn't share with this phone",
                RelayTest.describeError("S24", CallRelayManager.ERR_RELAY_OFF));
        assertEquals("Update AutoHotspot on S24 to test alerts",
                RelayTest.describeError("S24", "ERR:UNKNOWN_COMMAND\n"));
        assertEquals("Update AutoHotspot on S24 to test alerts",
                RelayTest.describeError("S24", "ERR:HOST_DISABLED"));
        assertEquals("Allow notifications for AutoHotspot on S24, or its calls and texts stay "
                + "silent", RelayTest.describeError("S24", RelayTest.ERR_NO_NOTIFICATIONS));
        assertEquals("S24 couldn't show the test", RelayTest.describeError("S24", "ERR:OTHER"));
    }

    @Test
    public void aTestButtonSaysItWorksAndThatNothingHappened() {
        assertEquals("Answer works. This was only a test.",
                CallRelayManager.testButtonText("Answer"));
        assertEquals("Decline works. This was only a test.",
                CallRelayManager.testButtonText("Decline"));
        assertEquals("The button works. This was only a test.",
                CallRelayManager.testButtonText(null));
    }

    @Test
    public void failWaitingUnblocksEchoFutureImmediately() {
        java.util.concurrent.CompletableFuture<PeerRelayClient.Route> wait =
                RelayTest.expect("echo-fail-1");
        assertFalse(wait.isDone());
        RelayTest.failWaiting("echo-fail-1");
        assertTrue(wait.isCompletedExceptionally());
    }
}
