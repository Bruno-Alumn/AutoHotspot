// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.brunoalumn.autohotspot.SmsRelayManager.IncomingSms;
import io.github.brunoalumn.autohotspot.SmsRelayManager.OutgoingSms;
import org.junit.Test;

public final class SmsRelayManagerTest {
    private static final long NOW = 1_790_000_000_000L;
    private static final String MAC = "AA:BB:CC:DD:EE:01";

    @Test
    public void incomingRoundTrips() {
        String body = "Hola 📱 \"Ñ\"\nlínea 2 {x}: y";
        String line = SmsRelayManager.formatIncoming(new IncomingSms(
                "s1", "+34600111222", "Mamá", body, "S24", MAC, NOW, "482910"));
        assertTrue(line.startsWith("SMS_IN:{"));
        assertFalse("must stay one line", line.contains("\n"));
        IncomingSms got = SmsRelayManager.parseIncoming(line + "\n");
        assertEquals("s1", got.id);
        assertEquals("+34600111222", got.num);
        assertEquals("Mamá", got.name);
        assertEquals(body, got.body);
        assertEquals("S24", got.host);
        assertEquals(MAC, got.hostMac);
        assertEquals(NOW, got.ts);
        assertEquals("482910", got.code);
    }

    @Test
    public void codeIsOptionalAndOnlyEverDigits() {
        assertEquals("", SmsRelayManager.parseIncoming(
                "SMS_IN:{\"id\":\"1\",\"num\":\"BBVA\",\"body\":\"x\"}").code);
        assertEquals("", SmsRelayManager.parseIncoming(
                "SMS_IN:{\"id\":\"1\",\"num\":\"BBVA\",\"body\":\"x\",\"code\":\"http://x\"}").code);
    }

    @Test
    public void rejectsMalformedIncoming() {
        for (String line : new String[] {null, "", "SMS_IN:", "SMS_IN:{", "SMS_IN:{}",
                "SMS_IN:{\"id\":null,\"num\":\"600\",\"body\":\"x\"}",
                "SMS_IN:{\"num\":\"1\",\"body\":\"x\"}", "SMS_IN:{\"id\":\"1\"}", "SMS_SEND:{}"}) {
            assertNull(line, SmsRelayManager.parseIncoming(line));
        }
        IncomingSms nulls = SmsRelayManager.parseIncoming(
                "SMS_IN:{\"id\":\"1\",\"num\":\"600\",\"name\":null,\"body\":\"hi\",\"code\":null}");
        assertEquals("", nulls.name);
        assertEquals("", nulls.code);
    }

    @Test
    public void theLongestTextFitsInOneFrame() throws Exception {
        String line = SmsRelayManager.formatIncoming(new IncomingSms("s1", "600", "", "\u4E2D"
                .repeat(50_000), "S24", MAC, NOW, ""));
        String frame = WifiCrypto.seal(WifiCrypto.newKey(),
                new WifiCrypto.Envelope("1", NOW, MAC, "S24", line));
        assertTrue(frame.length() < WifiPeerTransport.MAX_LINE_BYTES);
    }

    @Test
    public void sendRoundTrips() {
        String line = SmsRelayManager.formatSend(new OutgoingSms("r1", "+34 600 111 222",
                " Voy ya\n¡5 min! ", ""));
        assertTrue(line.startsWith("SMS_SEND:{"));
        OutgoingSms got = SmsRelayManager.parseSend(line);
        assertEquals("r1", got.id);
        assertEquals("+34 600 111 222", got.to);
        assertEquals("Voy ya\n¡5 min!", got.body);
        assertEquals("", got.call);
        assertNull(SmsRelayManager.parseDeclineSms(line));
    }

    @Test
    public void declineSmsRoundTrips() {
        String line = SmsRelayManager.formatDeclineSms(new OutgoingSms("r1", "600111222", "Luego", "c1"));
        assertTrue(line.startsWith("CALL_DECLINE_SMS:{"));
        OutgoingSms got = SmsRelayManager.parseDeclineSms(line);
        assertEquals("600111222", got.to);
        assertEquals("Luego", got.body);
        assertEquals("c1", got.call);
        assertEquals("CALL_DECLINE_SMS|r1", RelayWire.eventKey(line));
    }

    @Test
    public void acceptsAMinimalSend() {
        assertEquals("Hi", SmsRelayManager.parseSend(
                "SMS_SEND:{\"to\":\"600111222\",\"body\":\"Hi\"}").body);
    }

    @Test
    public void refusesToSendWithoutANumberOrText() {
        for (String json : new String[] {"{}", "{\"to\":\"600111222\"}", "{\"body\":\"x\"}",
                "{\"to\":\"\",\"body\":\"x\"}", "{\"to\":\"BBVA\",\"body\":\"x\"}",
                "{\"to\":\"*21*600#\",\"body\":\"x\"}", "{\"to\":\"600111222\",\"body\":\"  \"}",
                "{\"to\":\"600111222;700\",\"body\":\"x\"}",
                "{\"to\":\"600111222\",\"body\":\"" + "x".repeat(1_601) + "\"}"}) {
            assertNull(json, SmsRelayManager.parseSend("SMS_SEND:" + json));
        }
    }

    @Test
    public void offersReplyOnlyWhereATextCanGo() {
        for (String ok : new String[] {"+34600111222", "600 111 222", "(600) 111-222", "22123",
                "+34\u00A0600\u202F111\u00A0222"}) {
            assertTrue(ok, SmsRelayManager.isTextable(ok));
        }
        for (String no : new String[] {null, "", "BBVA", "12", "+", "1234567890123456"}) {
            assertFalse(no, SmsRelayManager.isTextable(no));
        }
        assertEquals("+34600111222", SmsRelayManager.dialable("+34 (600) 111-222"));
        assertEquals("+34600111222", SmsRelayManager.dialable("+34\u00A0600\u202F111\u00A0222"));
    }

    @Test
    public void notificationIdsStayInTheirRange() {
        for (int i = 0; i < 5_000; i++) {
            int id = SmsRelayManager.notificationId(MAC, "6001" + i);
            assertTrue(id >= 1020 && id < 1070);
        }
        assertEquals(SmsRelayManager.notificationId(MAC, "600"),
                SmsRelayManager.notificationId(MAC, "600"));
    }

    // ── Which SIM sends ──

    private static final int NONE = SmsRelayManager.NO_SIM;

    @Test
    public void repliesFromTheSimTheTextCameTo() {
        assertEquals(2, SmsRelayManager.pickSim(2, 1, 1, 1));
        assertEquals(0, SmsRelayManager.pickSim(0, NONE, NONE, NONE));
    }

    @Test
    public void leavesTheChoiceToAndroidWhenItHasOne() {
        // One SIM, or two with one chosen for texts: nothing to decide here.
        assertEquals(NONE, SmsRelayManager.pickSim(null, 1, 2, 2));
        assertEquals(NONE, SmsRelayManager.pickSim(null, 0, NONE, NONE));
        assertEquals(NONE, SmsRelayManager.pickSim(-1, 3, NONE, NONE));
    }

    @Test
    public void neverLeavesAnUnattendedPhoneAskingWhichSim() {
        // "Ask every time" for texts: Android would put the question on a screen nobody sees.
        assertEquals("the SIM for calls", 2, SmsRelayManager.pickSim(null, NONE, 2, 1));
        assertEquals("else the one for data", 1, SmsRelayManager.pickSim(null, NONE, NONE, 1));
        assertEquals(0, SmsRelayManager.pickSim(null, NONE, NONE, 0));
        assertEquals(1, SmsRelayManager.pickSim(-1, NONE, NONE, 1));
    }

    @Test
    public void withoutAnySimThereIsNothingToPick() {
        assertEquals(NONE, SmsRelayManager.pickSim(null, NONE, NONE, NONE));
        assertEquals(NONE, SmsRelayManager.pickSim(null, Integer.MIN_VALUE, -5, -1));
    }

    @Test
    public void explainsWhatWentWrong() {
        assertEquals("Couldn't reach S24", SmsRelayManager.describeError("S24", null));
        assertEquals("Allow SMS in AutoHotspot on S24",
                SmsRelayManager.describeError("S24", SmsRelayManager.ERR_NO_SMS_PERM));
        assertEquals("Allow phone calls in AutoHotspot on S24",
                SmsRelayManager.describeError("S24", CallRelayManager.ERR_NO_CALL_PERM));
        assertEquals("The call isn't ringing any more",
                SmsRelayManager.describeError("S24", CallRelayManager.ERR_NOT_RINGING));
        assertEquals("Share calls & texts is off on S24",
                SmsRelayManager.describeError("S24", CallRelayManager.ERR_RELAY_OFF));
        assertEquals("S24 couldn't send the text",
                SmsRelayManager.describeError("S24", SmsRelayManager.ERR_SMS_FAILED + "\r\n"));
        assertEquals("S24 couldn't do that", SmsRelayManager.describeError("S24", "ERR:X"));
    }

    @Test
    public void pickSimIgnoresRemovedKnownSubscriptionAndDialableNormalizesUnicode() {
        java.util.Set<Integer> active = java.util.Collections.singleton(1);
        assertEquals("active known SIM is kept", 1, SmsRelayManager.pickSim(1, active, NONE, 2, 2));
        assertEquals("disabled eSIM falls back to default voice", 2,
                SmsRelayManager.pickSim(3, active, NONE, 2, 1));
        assertEquals("disabled eSIM defers to Android when default SMS SIM exists", NONE,
                SmsRelayManager.pickSim(3, active, 1, 2, 2));

        assertEquals("+34600111222", SmsRelayManager.dialable("\u202A+34 600\u2011111\u2013222\u202C"));
        assertEquals("+4930123456", SmsRelayManager.dialable("+49 30/123456"));
        assertTrue(SmsRelayManager.isTextable("+49 30/123456"));
        assertTrue(SmsRelayManager.isTextable("+34 600\u2011111\u2011222"));
    }

    @Test
    public void aFailedTextNeverMovesTheRetryToTheOtherNumber() {
        assertFalse(SmsRelayManager.mayForgetSim(1, java.util.Set.of(1, 2)));
        assertTrue("taken out", SmsRelayManager.mayForgetSim(3, java.util.Set.of(1, 2)));
        assertTrue("can't tell", SmsRelayManager.mayForgetSim(1, null));
    }

    @Test
    public void refusesATextWithAnOverlongId() {
        String longest = "i".repeat(64);
        String rest = "\",\"to\":\"+34600111222\",\"num\":\"+34600111222\",\"body\":\"Hi\"}";
        assertEquals(longest, SmsRelayManager.parseSend("SMS_SEND:{\"id\":\"" + longest + rest).id);
        assertEquals(longest, SmsRelayManager.parseIncoming("SMS_IN:{\"id\":\"" + longest + rest).id);
        // Its repeats couldn't be told apart, so it isn't sent at all rather than sent twice.
        assertNull(SmsRelayManager.parseSend("SMS_SEND:{\"id\":\"" + longest + "i" + rest));
        assertNull(SmsRelayManager.parseDeclineSms(
                "CALL_DECLINE_SMS:{\"id\":\"" + longest + "i" + rest));
        assertNull(SmsRelayManager.parseIncoming("SMS_IN:{\"id\":\"" + longest + "i" + rest));
    }
}
