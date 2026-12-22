// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;

/**
 * The last few calls, texts and codes that went between this phone and the user's others, to see
 * which link each one took. It lives in memory and goes with the app: nothing here is written
 * anywhere. An entry has no place for a number, a contact or a word of a message, and what went
 * wrong is one of a few fixed phrases, never text that came from outside. Pure Java.
 */
final class RelayLog {
    static final int MAX_ENTRIES = 10;
    static final String OK = "OK";

    enum Direction { IN, OUT }

    enum Kind {
        CALL("Call"), SMS("SMS"), OTP("OTP"), SENT_SMS("Sent SMS"), TEST("Test alert");

        final String label;

        Kind(String label) {
            this.label = label;
        }
    }

    static final class Entry {
        final Direction direction;
        final Kind kind;
        /** The other phone, as the user named it. */
        final String peer;
        /** The link it travelled over, or NONE when nothing got through. */
        final PeerRelayClient.Route route;
        final long atMs;
        /** {@link #OK}, or one of the phrases of {@link #outcomeOf}. */
        final String outcome;

        private Entry(Direction direction, Kind kind, String peer, PeerRelayClient.Route route,
                      long atMs, String outcome) {
            this.direction = direction;
            this.kind = kind;
            this.peer = peer;
            this.route = route;
            this.atMs = atMs;
            this.outcome = outcome;
        }

        boolean isOk() {
            return OK.equals(outcome);
        }

        /** "SMS from S24 Ultra", "Sent SMS via S24 Ultra". */
        String title() {
            if (kind == Kind.SENT_SMS) {
                // Out: this phone asked the other to send a text. In: the other asked this one.
                return kind.label + (direction == Direction.OUT ? " via " : " for ") + peer;
            }
            return kind.label + (direction == Direction.OUT ? " to " : " from ") + peer;
        }

        /** "Bluetooth", "Home Wi-Fi" or "Tailscale"; "No link" when nothing got through. */
        String routeLabel() {
            String label = route.label();
            return label.isEmpty() ? "No link" : label;
        }
    }

    private static final RelayLog SHARED = new RelayLog();

    private final Deque<Entry> entries = new ArrayDeque<>();
    private volatile Runnable listener;

    /** The one the app writes to. Tests make their own. */
    static RelayLog shared() {
        return SHARED;
    }

    /**
     * What a line is about, going by its first word alone, or null when it is none of the things
     * listed here: a status check, a hotspot command, the end of a call.
     */
    static Kind kindOf(String line) {
        if (line == null) return null;
        String t = line.trim();
        if (t.startsWith(CallRelayManager.CMD_RING_PREFIX)) return Kind.CALL;
        if (t.startsWith(SmsRelayManager.CMD_IN_PREFIX)) return Kind.SMS;
        if (t.startsWith(OtpForwarder.CMD_OTP_PREFIX)) return Kind.OTP;
        if (t.startsWith(SmsRelayManager.CMD_SEND_PREFIX)
                || t.startsWith(CallRelayManager.CMD_DECLINE_SMS_PREFIX)) return Kind.SENT_SMS;
        if (t.startsWith(RelayTest.CMD_PREFIX)) return Kind.TEST;
        return null;
    }

    /**
     * A reply in words that are safe to keep. Anything unknown is just "Failed", so that nothing
     * a phone sends can end up in the list.
     */
    static String outcomeOf(String reply) {
        if (reply == null) return "No answer";
        String r = reply.trim();
        if (RelayWire.isOk(r)) return OK;
        switch (r) {
            case "ERR:RELAY_OFF":
                return "Sharing is off";
            case "ERR:NO_SMS_PERM":
                return "SMS not allowed";
            case "ERR:NO_CALL_PERM":
                return "Phone calls not allowed";
            case "ERR:SMS_FAILED":
                return "Text not sent";
            case "ERR:NOT_RINGING":
                return "Call already over";
            case "ERR:OTP":
                return "Login codes are off";
            case "ERR:NO_NOTIF":
                return "Notifications are off";
            case "ERR:BAD_REQUEST":
                return "Not understood";
            case "ERR:UNKNOWN_COMMAND":
            case "ERR:HOST_DISABLED":
                return "Needs an update";
            default:
                return "Failed";
        }
    }

    /**
     * Notes one line that just went out or came in, if it is a call, a text, a code or a test.
     * Only its first word is looked at; the line is not kept.
     */
    void note(Direction direction, String line, String peer, PeerRelayClient.Route route,
              long atMs, String reply) {
        Kind kind = kindOf(line);
        if (kind != null) record(direction, kind, peer, route, atMs, reply);
    }

    void record(Direction direction, Kind kind, String peer, PeerRelayClient.Route route,
                long atMs, String reply) {
        if (direction == null || kind == null) return;
        String name = RelayWire.clean(peer, RelayWire.MAX_NAME);
        Entry entry = new Entry(direction, kind, name.isEmpty() ? "your other phone" : name,
                route == null ? PeerRelayClient.Route.NONE : route, atMs, outcomeOf(reply));
        synchronized (entries) {
            entries.addFirst(entry);
            while (entries.size() > MAX_ENTRIES) entries.removeLast();
        }
        changed();
    }

    /** Newest first. A copy, so it stays as it is while the list moves on. */
    List<Entry> recent() {
        synchronized (entries) {
            return Collections.unmodifiableList(new ArrayList<>(entries));
        }
    }

    int size() {
        synchronized (entries) {
            return entries.size();
        }
    }

    void clear() {
        synchronized (entries) {
            entries.clear();
        }
        changed();
    }

    /** "Nothing yet", "1 event", "4 events". */
    static String summary(int count) {
        return count <= 0 ? "Nothing yet" : count == 1 ? "1 event" : count + " events";
    }

    /** Told after every change, on whichever thread made it. One at a time; null for none. */
    void setListener(Runnable onChange) {
        listener = onChange;
    }

    private void changed() {
        Runnable l = listener;
        if (l == null) return;
        try {
            l.run();
        } catch (RuntimeException ignored) {
            // A screen that went away must not stop a call from being relayed.
        }
    }
}
