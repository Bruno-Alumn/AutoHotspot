// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import java.util.regex.Pattern;

/**
 * What "Send text" needs to know before anything is sent: whether the number can get a text, how
 * the request reads on the wire, and what to tell the user. Pure Java, so it is unit-tested.
 */
final class SmsCompose {
    /** A text takes 15 digits at most, and nothing shorter than a short code. */
    static final int MIN_DIGITS = 3;
    static final int MAX_DIGITS = 15;

    /** What people and address books put between the digits, non-breaking spaces and Unicode dashes included. */
    private static final Pattern SEPARATORS =
            Pattern.compile("[\\s\\u00A0\\u2007\\u202F().\\-/\\u2010-\\u2014\\u2212]+");
    private static final Pattern NUMBER = Pattern.compile("\\+?[0-9]+");

    /** The letters one text holds 160 of. Any other letter makes it a text of 70. */
    private static final String GSM_BASIC = "@£$¥èéùìòÇ\nØø\rÅåΔ_ΦΓΛΩΠΨΣΘΞÆæßÉ !\"#¤%&'()*+,-./"
            + "0123456789:;<=>?¡ABCDEFGHIJKLMNOPQRSTUVWXYZÄÖÑÜ§¿abcdefghijklmnopqrstuvwxyzäöñüà";
    /** These count twice. */
    private static final String GSM_EXTENDED = "^{}\\[~]|€\f";

    private SmsCompose() {}

    /** The menu entry is there for a phone this one shares calls and texts with. */
    static boolean isOffered(boolean relayEnabled, boolean sharesWithPhone) {
        return relayEnabled && sharesWithPhone;
    }

    // ── Recipient ──

    /**
     * The number as it is sent: digits, after a plus if it had one. Spaces, brackets, dots, dashes
     * and the invisible marks a pasted or picked number can carry are dropped; anything else
     * stays, for {@link #numberError} to turn down.
     */
    static String normalizeNumber(String typed) {
        String s = SEPARATORS.matcher(RelayWire.clean(typed, Integer.MAX_VALUE)).replaceAll("");
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            // Digits of other scripts are the same digits to a phone.
            if (Character.isDigit(c)) out.append((char) ('0' + Character.digit(c, 10)));
            else out.append(c == '\uFF0B' ? '+' : c);
        }
        return out.toString();
    }

    /** Why a text can't go to what was typed, or null when it can. */
    static String numberError(String typed) {
        String number = normalizeNumber(typed);
        if (number.isEmpty()) return "Enter a phone number";
        if (!NUMBER.matcher(number).matches()) return "Use digits only, like +34 600 111 222";
        int digits = number.startsWith("+") ? number.length() - 1 : number.length();
        if (digits < MIN_DIGITS) return "That number is too short";
        if (digits > MAX_DIGITS) return "That number is too long";
        return null;
    }

    // ── Message ──

    static String bodyError(String typed) {
        String body = typed == null ? "" : typed.trim();
        if (body.isEmpty()) return "Write a message";
        if (body.length() > SmsRelayManager.MAX_REPLY) {
            return "Keep it under " + SmsRelayManager.MAX_REPLY + " characters";
        }
        return null;
    }

    /**
     * How many texts the message travels as, 0 for none. Close enough to tell one from several:
     * the network has the last word.
     */
    static int parts(String typed) {
        String body = typed == null ? "" : typed.trim();
        if (body.isEmpty()) return 0;
        int septets = 0;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (GSM_BASIC.indexOf(c) >= 0) {
                septets++;
            } else if (GSM_EXTENDED.indexOf(c) >= 0) {
                septets += 2;
            } else {
                int units = body.length();
                return units <= 70 ? 1 : (units + 66) / 67;
            }
        }
        return septets <= 160 ? 1 : (septets + 152) / 153;
    }

    /** "1 text", "3 texts", or empty before anything is typed. */
    static String partsLabel(String typed) {
        int parts = parts(typed);
        return parts == 0 ? "" : parts == 1 ? "1 text" : parts + " texts";
    }

    // ── Request ──

    /**
     * The SMS_SEND line, or null when the number or the message wouldn't be accepted. {@code id}
     * is what lets the other phone send once when the same request reaches it twice.
     */
    static String request(String id, String typedNumber, String typedBody) {
        if (id == null || id.isEmpty() || numberError(typedNumber) != null
                || bodyError(typedBody) != null) return null;
        String line = SmsRelayManager.formatSend(new SmsRelayManager.OutgoingSms(
                id, normalizeNumber(typedNumber), typedBody, ""));
        return line.isEmpty() ? null : line;
    }

    /** Tells two requests apart: a second try of the same text must not send it twice. */
    static String draftKey(String typedNumber, String typedBody) {
        return normalizeNumber(typedNumber) + "\n" + (typedBody == null ? "" : typedBody.trim());
    }

    // ── Status ──

    static String sendingStatus(String host) {
        return "Sending via " + host + "…";
    }

    /** "Sent via S24 Ultra (Tailscale)". */
    static String sentStatus(String host, PeerRelayClient.Route route) {
        String link = route == null ? "" : route.label();
        return "Sent via " + host + (link.isEmpty() ? "" : " (" + link + ")");
    }

    /** What went wrong and what to do about it. {@code reply} is null when nothing came back. */
    static String failedStatus(String host, String reply) {
        if (reply == null) {
            return SmsRelayManager.describeError(host, null)
                    + ". Check Bluetooth, Wi-Fi or Tailscale on both phones, then try again.";
        }
        if (CallRelayManager.ERR_BAD_REQUEST.equals(reply.trim())) {
            return host + " can't text that number";
        }
        return SmsRelayManager.describeError(host, reply.trim());
    }
}
