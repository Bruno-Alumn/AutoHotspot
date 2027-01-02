// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

public final class RelayWireTest {
    @Test
    public void bodyValidatesPrefixAndJsonObject() {
        assertNull(RelayWire.body("SMS_IN:", null));
        assertNull(RelayWire.body("SMS_IN:", "CALL_RING:{\"id\":\"1\"}"));
        assertNull(RelayWire.body("SMS_IN:", "SMS_IN:not-json"));
        assertNull(RelayWire.body("SMS_IN:", "SMS_IN:[1,2]"));
        JSONObject obj = RelayWire.body("SMS_IN:", "  SMS_IN:{\"id\":\"1\",\"body\":\"hi\"}\r\n");
        assertNotNull(obj);
        assertEquals("1", RelayWire.optString(obj, "id"));
        assertEquals("hi", RelayWire.optString(obj, "body"));
    }

    @Test
    public void optStringTreatsJsonNullAndMissingAsEmpty() throws Exception {
        JSONObject obj = new JSONObject("{\"a\":\"ok\",\"b\":null,\"c\":42}");
        assertEquals("ok", RelayWire.optString(obj, "a"));
        assertEquals("", RelayWire.optString(obj, "b"));
        assertEquals("42", RelayWire.optString(obj, "c"));
        assertEquals("", RelayWire.optString(obj, "missing"));
        assertEquals("", RelayWire.optString(null, "a"));
    }

    @Test
    public void eventKeyExtractsCommandAndIdOnlyWhenPresent() {
        assertEquals("SMS_SEND|abc", RelayWire.eventKey("SMS_SEND:{\"id\":\"abc\"}"));
        assertEquals("CALL_RING|9", RelayWire.eventKey("  CALL_RING:{\"id\":\"9\"}  "));
        assertEquals("", RelayWire.eventKey("SMS_SEND:{\"id\":null}"));
        assertEquals("", RelayWire.eventKey("SMS_SEND:{\"id\":\"\"}"));
        assertEquals("", RelayWire.eventKey("HOTSPOT_ON"));
        assertEquals("", RelayWire.eventKey(":{\"id\":\"1\"}"));
    }

    @Test
    public void cleanStripsControlsBidiAndNewlines() {
        assertEquals("", RelayWire.clean(null, 20));
        assertEquals("Hello world", RelayWire.clean("  Hello\r\n\u2028\t\u202Eworld\u2069  ", 20));
        assertEquals("a b c", RelayWire.clean("a\u0000b\u0007c", 20));
    }

    @Test
    public void clipPreservesEmojiSurrogatePairsAndHandlesSmallLimits() {
        assertEquals("", RelayWire.clip(null, 5));
        assertEquals("", RelayWire.clip("hello", 0));
        assertEquals("…", RelayWire.clip("hello", 1));
        // "📱" is 2 UTF-16 chars; max=4 backs off the split surrogate to keep 1 complete emoji + "…".
        assertEquals("📱…", RelayWire.clip("📱📱📱", 4));
        assertEquals("📱📱", RelayWire.clip("📱📱", 4));
    }

    @Test
    public void isOkMatchesOkPrefixOnly() {
        assertTrue(RelayWire.isOk("OK:SMS_SEND"));
        assertTrue(RelayWire.isOk("OK:CALL_RING\n"));
        assertFalse(RelayWire.isOk(null));
        assertFalse(RelayWire.isOk("ERR:FAILED"));
        assertFalse(RelayWire.isOk("OKAY"));
    }
}
