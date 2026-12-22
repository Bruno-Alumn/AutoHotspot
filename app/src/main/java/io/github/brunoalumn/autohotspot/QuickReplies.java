// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONException;

/**
 * The ready-made texts offered below a call that rings on another of the user's phones. One tap
 * declines the call and sends the text, so there are a few from the start. Kept on this phone only.
 */
final class QuickReplies {
    /** Android shows as many as fit below a notification, which is rarely more. */
    static final int MAX_COUNT = 5;
    /** A longer text doesn't fit on a button; it can still be typed when the call comes. */
    static final int MAX_LENGTH = 80;
    static final List<String> DEFAULTS = List.of(
            "In a meeting, I'll call you back",
            "Can't talk right now, text me",
            "Call me on WhatsApp",
            "On my way");

    private static final String PREFS = "autohotspot_relay";
    private static final String KEY = "quick_replies";

    private QuickReplies() {}

    /** The user's replies in their order, or the defaults while none were ever saved. */
    static List<String> load(Context context) {
        String saved = prefs(context).getString(KEY, null);
        if (saved == null) return DEFAULTS;
        try {
            JSONArray array = new JSONArray(saved);
            List<String> replies = new ArrayList<>();
            for (int i = 0; i < array.length(); i++) replies.add(array.optString(i, ""));
            return sanitize(replies);
        } catch (JSONException e) {
            return DEFAULTS;
        }
    }

    /** An empty list is kept as such: the user wants none. */
    static void save(Context context, List<String> replies) {
        prefs(context).edit().putString(KEY, new JSONArray(sanitize(replies)).toString()).apply();
    }

    static void reset(Context context) {
        prefs(context).edit().remove(KEY).apply();
    }

    static boolean isDefault(Context context) {
        return load(context).equals(DEFAULTS);
    }

    /** What goes on the notification. Empty when the user removed them all. */
    static CharSequence[] choices(Context context) {
        return load(context).toArray(new CharSequence[0]);
    }

    /** "4 replies", for the settings row. */
    static String summary(List<String> replies) {
        return replies.isEmpty() ? "Off"
                : replies.size() == 1 ? "1 reply" : replies.size() + " replies";
    }

    /**
     * One line each, without the invisible characters a pasted text can carry, each once, and no
     * more or longer than fit.
     */
    static List<String> sanitize(List<String> replies) {
        List<String> clean = new ArrayList<>();
        if (replies == null) return clean;
        for (String raw : replies) {
            String reply = tidy(raw);
            if (reply.isEmpty() || indexOf(clean, reply) >= 0) continue;
            clean.add(RelayWire.clip(reply, MAX_LENGTH));
            if (clean.size() == MAX_COUNT) break;
        }
        return clean;
    }

    static String tidy(String raw) {
        return RelayWire.clean(raw, Integer.MAX_VALUE).replaceAll("\\s+", " ").trim();
    }

    /**
     * Why {@code typed} can't be saved, or null. {@code editing} is the place of the reply being
     * changed, or -1 for a new one, so that a reply may be saved unchanged.
     */
    static String error(String typed, List<String> existing, int editing) {
        String reply = tidy(typed);
        if (reply.isEmpty()) return "Enter a reply";
        if (reply.length() > MAX_LENGTH) return "Keep it under " + MAX_LENGTH + " characters";
        int same = indexOf(existing, reply);
        if (same >= 0 && same != editing) return "You already have this reply";
        if (editing < 0 && existing.size() >= MAX_COUNT) return "Remove one first";
        return null;
    }

    /**
     * The list with {@code typed} put in. A new reply goes first, since Android shows as many as
     * fit starting from the top; a changed one stays where it was.
     */
    static List<String> with(List<String> existing, String typed, int editing) {
        List<String> next = new ArrayList<>(existing);
        if (editing >= 0 && editing < next.size()) next.set(editing, tidy(typed));
        else next.add(0, tidy(typed));
        return sanitize(next);
    }

    static List<String> without(List<String> existing, int index) {
        List<String> next = new ArrayList<>(existing);
        if (index >= 0 && index < next.size()) next.remove(index);
        return next;
    }

    /** Capital letters aside: the same text twice is one button too many. */
    private static int indexOf(List<String> replies, String reply) {
        String wanted = reply.toLowerCase(Locale.ROOT);
        for (int i = 0; i < replies.size(); i++) {
            if (replies.get(i).toLowerCase(Locale.ROOT).equals(wanted)) return i;
        }
        return -1;
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
