// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import org.json.JSONException;
import org.json.JSONObject;

/** What the {@code NAME:{json}} commands share. Pure Java. */
final class RelayWire {
    static final int MAX_NAME = 60;
    static final int MAX_NUMBER = 40;
    /** Room for a UUID. Ids are kept for a while, and a frame could carry one of 90 KB. */
    static final int MAX_ID = 64;
    /** Longer than any command, whose name is kept along with the id. */
    private static final int MAX_COMMAND = 32;

    private RelayWire() {}

    /** The JSON after the prefix, or null when the line is another command or malformed. */
    static JSONObject body(String prefix, String line) {
        if (line == null) return null;
        String t = line.trim();
        if (!t.startsWith(prefix)) return null;
        try {
            return new JSONObject(t.substring(prefix.length()).trim());
        } catch (JSONException e) {
            return null;
        }
    }

    /** Returns the string value of {@code key}, or "" when absent or JSON null. */
    static String optString(JSONObject o, String key) {
        return o == null || o.isNull(key) ? "" : o.optString(key, "");
    }

    /**
     * "CALL_RING" and the event's id joined, or "" for a command that carries no id or one that is
     * too long.
     */
    static String eventKey(String line) {
        if (line == null) return "";
        int brace = line.indexOf(":{");
        if (brace <= 0) return "";
        String name = line.substring(0, brace).trim();
        if (name.isEmpty() || name.length() > MAX_COMMAND) return "";
        JSONObject o = body(name + ":", line);
        String id = optString(o, "id");
        return id.isEmpty() || id.length() > MAX_ID ? "" : name + "|" + id;
    }

    /**
     * As {@link #eventKey(String)}, and for a command that does something but carries no id of its
     * own, the command and the id of the request it came in. That one is empty over Bluetooth and
     * from older versions, and one that is too long counts as none.
     */
    static String eventKey(String line, String requestId) {
        String event = eventKey(line);
        if (!event.isEmpty() || requestId == null || requestId.isEmpty()
                || requestId.length() > MAX_ID) return event;
        String cmd = HotspotProtocol.normalizeCommand(line);
        return HotspotProtocol.isAction(cmd) ? cmd + "|" + requestId : "";
    }

    /** One visible line: names and numbers come from outside and end up in notifications. */
    static String clean(String raw, int max) {
        if (raw == null) return "";
        String s = raw.replaceAll("[\\p{Cc}\\p{Cf}\\u2028\\u2029]+", " ").trim();
        return clip(s, max);
    }

    /** Cuts between characters, never through an emoji. */
    static String clip(String s, int max) {
        if (s == null || max <= 0) return "";
        if (s.length() <= max) return s;
        int end = max - 1;
        if (end > 0 && Character.isHighSurrogate(s.charAt(end - 1))) end--;
        return s.substring(0, end) + "…";
    }

    static boolean isOk(String reply) {
        return reply != null && reply.startsWith("OK:");
    }
}
