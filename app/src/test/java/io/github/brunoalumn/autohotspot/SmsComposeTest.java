// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.brunoalumn.autohotspot.PeerRelayClient.Route;
import io.github.brunoalumn.autohotspot.SmsRelayManager.OutgoingSms;
import org.json.JSONObject;
import org.junit.Test;

public final class SmsComposeTest {
    private static final String ID = "3f2c1a9e-0000-4000-8000-000000000001";

    // ── When it is offered ──

    @Test
    public void offeredOnlyForAPhoneThatSharesCallsAndTexts() {
        assertTrue(SmsCompose.isOffered(true, true));
        assertFalse(SmsCompose.isOffered(false, true));
        assertFalse(SmsCompose.isOffered(true, false));
        assertFalse(SmsCompose.isOffered(false, false));
    }

    // ── Number ──

    @Test
    public void takesNumbersAsPeopleWriteThem() {
        assertEquals("+34600111222", SmsCompose.normalizeNumber("+34 600 111 222"));
        assertEquals("+34600111222", SmsCompose.normalizeNumber("  +34-600-111-222  "));
        assertEquals("+34600111222", SmsCompose.normalizeNumber("+34 (600) 111.222"));
        assertEquals("600111222", SmsCompose.normalizeNumber("600 11 12 22"));
        assertEquals("0034600111222", SmsCompose.normalizeNumber("0034 600/111/222"));
        assertEquals("22500", SmsCompose.normalizeNumber("22500"));
    }

    @Test
    public void dropsWhatAnAddressBookHidesInANumber() {
        // Non-breaking and narrow spaces, direction marks, a zero-width space.
        assertEquals("+34600111222",
                SmsCompose.normalizeNumber("\u202A+34\u00A0600\u202F111\u2007222\u202C"));
        assertEquals("600111222", SmsCompose.normalizeNumber("600\u200B111\u200E222\n"));
    }

    @Test
    public void readsDigitsOfOtherScripts() {
        assertEquals("+34600111222", SmsCompose.normalizeNumber("\uFF0B３４６００１１１２２２"));
        assertEquals("600111222", SmsCompose.normalizeNumber("٦٠٠١١١٢٢٢"));
        assertNull(SmsCompose.numberError("٦٠٠ ١١١ ٢٢٢"));
    }

    @Test
    public void nothingTypedIsNothing() {
        assertEquals("", SmsCompose.normalizeNumber(null));
        assertEquals("", SmsCompose.normalizeNumber("   "));
        assertEquals("", SmsCompose.normalizeNumber(" ( ) - . "));
    }

    @Test
    public void acceptsNumbersThatCanGetAText() {
        for (String ok : new String[] {"+34600111222", "600 111 222", "+1 (415) 555-0100",
                "0034 600 111 222", "22500", "112", "+44 7700 900123", "123456789012345",
                "+123456789012345", "+34 600\u2011111\u2011222", "+49 30\u2013123456",
                "+1 415\u2212555\u20140100"}) {
            assertNull(ok, SmsCompose.numberError(ok));
        }
    }

    @Test
    public void asksForANumberWhenThereIsNone() {
        assertEquals("Enter a phone number", SmsCompose.numberError(null));
        assertEquals("Enter a phone number", SmsCompose.numberError(""));
        assertEquals("Enter a phone number", SmsCompose.numberError("  \n "));
        assertEquals("Enter a phone number", SmsCompose.numberError("(-)"));
    }

    @Test
    public void turnsDownWhatIsNotANumber() {
        for (String bad : new String[] {"BBVA", "Mum", "600 111 22a", "+34+600111222",
                "600+111", "++34600111222", "*123#", "600111222,1", "600;111", "+", "tel:600",
                "600111222 ext 4", "mum@example.com", "६००x"}) {
            assertEquals(bad, "Use digits only, like +34 600 111 222", SmsCompose.numberError(bad));
        }
    }

    @Test
    public void turnsDownNumbersNoNetworkCarries() {
        assertEquals("That number is too short", SmsCompose.numberError("12"));
        assertEquals("That number is too short", SmsCompose.numberError("+12"));
        assertNull(SmsCompose.numberError("123"));
        assertEquals("That number is too long", SmsCompose.numberError("1234567890123456"));
        assertEquals("That number is too long", SmsCompose.numberError("+1234567890123456"));
        assertEquals("That number is too long", SmsCompose.numberError("6".repeat(4000)));
    }

    /** What this phone lets through is exactly what the phone with the SIM will send. */
    @Test
    public void agreesWithThePhoneThatSendsIt() {
        for (String typed : new String[] {"+34600111222", "600 111 222", "+1 (415) 555-0100",
                "22500", "112", "12", "+12", "BBVA", "", "1234567890123456", "*123#",
                "0034 600/111/222", "+34+600", "\u202A+34\u00A0600\u202F111\u2007222\u202C"}) {
            assertEquals(typed, SmsCompose.numberError(typed) == null,
                    SmsRelayManager.isTextable(SmsCompose.normalizeNumber(typed)));
        }
    }

    // ── Message ──

    @Test
    public void wantsSomethingToSay() {
        assertEquals("Write a message", SmsCompose.bodyError(null));
        assertEquals("Write a message", SmsCompose.bodyError(""));
        assertEquals("Write a message", SmsCompose.bodyError(" \n\t "));
        assertNull(SmsCompose.bodyError("Ok"));
        assertNull(SmsCompose.bodyError("  Llego en 5 min 👍\nBesos  "));
    }

    @Test
    public void stopsWhereThePhoneWithTheSimWould() {
        assertNull(SmsCompose.bodyError("a".repeat(SmsRelayManager.MAX_REPLY)));
        assertNull(SmsCompose.bodyError("  " + "a".repeat(SmsRelayManager.MAX_REPLY) + "  "));
        assertEquals("Keep it under 1600 characters",
                SmsCompose.bodyError("a".repeat(SmsRelayManager.MAX_REPLY + 1)));
    }

    @Test
    public void countsPlainTexts() {
        assertEquals(0, SmsCompose.parts(null));
        assertEquals(0, SmsCompose.parts("   "));
        assertEquals(1, SmsCompose.parts("Hola"));
        assertEquals(1, SmsCompose.parts("a".repeat(160)));
        assertEquals(2, SmsCompose.parts("a".repeat(161)));
        assertEquals(2, SmsCompose.parts("a".repeat(306)));
        assertEquals(3, SmsCompose.parts("a".repeat(307)));
    }

    @Test
    public void spanishFitsInAPlainText() {
        assertEquals(1, SmsCompose.parts("¿Dónde estás? Llego mañana, ¡no te olvides! "
                .replace('ó', 'o').replace('á', 'a') + "ñ".repeat(100)));
        // The euro sign and brackets count twice.
        assertEquals(1, SmsCompose.parts("€".repeat(80)));
        assertEquals(2, SmsCompose.parts("€".repeat(81)));
    }

    @Test
    public void anEmojiOrAnAccentOutsideTheAlphabetMakesTextsShorter() {
        assertEquals(1, SmsCompose.parts("a".repeat(69) + "ó"));
        assertEquals(2, SmsCompose.parts("a".repeat(70) + "ó"));
        assertEquals(1, SmsCompose.parts("Voy 👍"));
        assertEquals(2, SmsCompose.parts("中".repeat(71)));
        assertEquals(2, SmsCompose.parts("中".repeat(134)));
        assertEquals(3, SmsCompose.parts("中".repeat(135)));
    }

    @Test
    public void saysHowManyTextsItIs() {
        assertEquals("", SmsCompose.partsLabel(""));
        assertEquals("", SmsCompose.partsLabel(null));
        assertEquals("1 text", SmsCompose.partsLabel("Hola"));
        assertEquals("2 texts", SmsCompose.partsLabel("a".repeat(200)));
        assertEquals("11 texts", SmsCompose.partsLabel("a".repeat(SmsRelayManager.MAX_REPLY)));
    }

    // ── Request ──

    @Test
    public void theRequestIsAnSmsSendThePhoneWithTheSimAccepts() {
        String line = SmsCompose.request(ID, " +34 600 111 222 ", "  Llego en 5 min  ");
        assertNotNull(line);
        assertTrue(line, line.startsWith("SMS_SEND:{"));
        OutgoingSms got = SmsRelayManager.parseSend(line);
        assertNotNull(got);
        assertEquals(ID, got.id);
        assertEquals("+34600111222", got.to);
        assertEquals("Llego en 5 min", got.body);
        assertEquals("", got.call);
    }

    @Test
    public void theRequestHasAnIdATargetAndAMessageAndNothingElse() throws Exception {
        String line = SmsCompose.request(ID, "600 111 222", "Hola");
        JSONObject o = new JSONObject(line.substring("SMS_SEND:".length()));
        assertEquals(3, o.length());
        assertEquals(ID, o.getString("id"));
        assertEquals("600111222", o.getString("to"));
        assertEquals("Hola", o.getString("body"));
        assertFalse("not a reply to a ringing call", o.has("call"));
    }

    @Test
    public void staysOnOneLineWhateverIsTyped() {
        String body = "Línea 1\nLínea 2\r\n\"comillas\" {llaves} \\ 👍\u2028fin";
        String line = SmsCompose.request(ID, "600111222", body);
        assertNotNull(line);
        assertFalse(line.contains("\n"));
        assertFalse(line.contains("\r"));
        assertEquals(body, SmsRelayManager.parseSend(line).body);
    }

    @Test
    public void theIdMakesItAnEventThatIsHandledOnce() {
        String line = SmsCompose.request(ID, "600111222", "Hola");
        assertEquals("SMS_SEND|" + ID, RelayWire.eventKey(line));
        assertEquals(RelayLog.Kind.SENT_SMS, RelayLog.kindOf(line));
    }

    @Test
    public void theLongestMessageFitsInOneFrame() throws Exception {
        String line = SmsCompose.request(ID, "+123456789012345",
                "\u4E2D".repeat(SmsRelayManager.MAX_REPLY));
        assertNotNull(line);
        assertNotNull(SmsRelayManager.parseSend(line));
        String frame = WifiCrypto.seal(WifiCrypto.newKey(), new WifiCrypto.Envelope("1",
                1_790_000_000_000L, "AA:BB:CC:DD:EE:01", "Fold", line));
        assertTrue(frame.length() < WifiPeerTransport.MAX_LINE_BYTES);
    }

    @Test
    public void nothingIsSentThatWouldBeTurnedDown() {
        assertNull(SmsCompose.request(ID, "", "Hola"));
        assertNull(SmsCompose.request(ID, "BBVA", "Hola"));
        assertNull(SmsCompose.request(ID, "12", "Hola"));
        assertNull(SmsCompose.request(ID, "600111222", ""));
        assertNull(SmsCompose.request(ID, "600111222", "   "));
        assertNull(SmsCompose.request(ID, "600111222", "a".repeat(SmsRelayManager.MAX_REPLY + 1)));
        assertNull(SmsCompose.request("", "600111222", "Hola"));
        assertNull(SmsCompose.request(null, "600111222", "Hola"));
    }

    @Test
    public void whatItSendsIsNeverTurnedDownByTheOtherPhone() {
        for (String number : new String[] {"+34 600 111 222", "112", "(415) 555-0100",
                "123456789012345", "٦٠٠١١١٢٢٢"}) {
            for (String body : new String[] {"Ok", "a".repeat(SmsRelayManager.MAX_REPLY),
                    " padded ", "👍"}) {
                String line = SmsCompose.request(ID, number, body);
                assertNotNull(number, line);
                assertNotNull(number + " / " + body.length(), SmsRelayManager.parseSend(line));
            }
        }
    }

    @Test
    public void theSameTextToTheSameNumberIsTheSameDraft() {
        String a = SmsCompose.draftKey("+34 600 111 222", "Hola ");
        assertEquals(a, SmsCompose.draftKey("+34600111222", "  Hola"));
        assertNotEquals(a, SmsCompose.draftKey("+34600111223", "Hola"));
        assertNotEquals(a, SmsCompose.draftKey("+34600111222", "Hola!"));
        assertNotEquals(SmsCompose.draftKey("1", "23"), SmsCompose.draftKey("12", "3"));
        assertEquals("\n", SmsCompose.draftKey(null, null));
    }

    // ── Status ──

    @Test
    public void saysItIsOnItsWay() {
        assertEquals("Sending via S24 Ultra…", SmsCompose.sendingStatus("S24 Ultra"));
    }

    @Test
    public void saysWhichLinkCarriedIt() {
        assertEquals("Sent via S24 Ultra (Tailscale)",
                SmsCompose.sentStatus("S24 Ultra", Route.TAILSCALE));
        assertEquals("Sent via S24 Ultra (Home Wi-Fi)",
                SmsCompose.sentStatus("S24 Ultra", Route.LAN));
        assertEquals("Sent via S24 Ultra (Bluetooth)",
                SmsCompose.sentStatus("S24 Ultra", Route.BLUETOOTH));
        assertEquals("Sent via S24 Ultra", SmsCompose.sentStatus("S24 Ultra", Route.NONE));
        assertEquals("Sent via S24 Ultra", SmsCompose.sentStatus("S24 Ultra", null));
    }

    @Test
    public void saysWhatToDoWhenItFails() {
        assertEquals("Couldn't reach S24. Check Bluetooth, Wi-Fi or Tailscale on both phones, "
                + "then try again.", SmsCompose.failedStatus("S24", null));
        assertEquals("Allow SMS in AutoHotspot on S24",
                SmsCompose.failedStatus("S24", SmsRelayManager.ERR_NO_SMS_PERM));
        assertEquals("Share calls & texts is off on S24",
                SmsCompose.failedStatus("S24", CallRelayManager.ERR_RELAY_OFF));
        assertEquals("S24 couldn't send the text",
                SmsCompose.failedStatus("S24", SmsRelayManager.ERR_SMS_FAILED + "\n"));
        assertEquals("S24 can't text that number",
                SmsCompose.failedStatus("S24", CallRelayManager.ERR_BAD_REQUEST));
        assertEquals("S24 couldn't do that", SmsCompose.failedStatus("S24", "ERR:SOMETHING_NEW"));
    }

    @Test
    public void usesTheWordsOfTheReplyNotifications() {
        for (String reply : new String[] {SmsRelayManager.ERR_NO_SMS_PERM,
                SmsRelayManager.ERR_SMS_FAILED, CallRelayManager.ERR_RELAY_OFF,
                CallRelayManager.ERR_NO_CALL_PERM, "ERR:WHATEVER"}) {
            assertEquals(SmsRelayManager.describeError("S24", reply),
                    SmsCompose.failedStatus("S24", reply));
        }
    }
}
