// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;

public final class QuickRepliesTest {
    private static final String PREFS = "autohotspot_relay";
    private static final String KEY = "quick_replies";

    private final FakeContext ctx = new FakeContext();

    private void store(String raw) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, raw).apply();
    }

    // ── Defaults ──

    @Test
    public void worksOutOfTheBox() {
        assertEquals(List.of("In a meeting, I'll call you back", "Can't talk right now, text me",
                "Call me on WhatsApp", "On my way"), QuickReplies.load(ctx));
        assertTrue(QuickReplies.isDefault(ctx));
        assertEquals(4, QuickReplies.choices(ctx).length);
        assertEquals("In a meeting, I'll call you back", QuickReplies.choices(ctx)[0].toString());
    }

    @Test
    public void theDefaultsThemselvesPassEveryCheck() {
        assertEquals(QuickReplies.DEFAULTS, QuickReplies.sanitize(QuickReplies.DEFAULTS));
        assertTrue(QuickReplies.DEFAULTS.size() <= QuickReplies.MAX_COUNT);
        for (String reply : QuickReplies.DEFAULTS) {
            assertNull(reply, QuickReplies.error(reply, List.of(), -1));
            assertTrue(reply, SmsRelayManager.MAX_REPLY >= reply.length());
        }
    }

    // ── Keeping ──

    @Test
    public void keepsTheUsersRepliesInOrder() {
        QuickReplies.save(ctx, List.of("Llego en 5 min 🚗", "Call my office"));
        assertEquals(List.of("Llego en 5 min 🚗", "Call my office"), QuickReplies.load(ctx));
        assertFalse(QuickReplies.isDefault(ctx));
        assertArrayEquals(new CharSequence[] {"Llego en 5 min 🚗", "Call my office"},
                QuickReplies.choices(ctx));
    }

    @Test
    public void removingThemAllTurnsThemOffRatherThanBringingTheDefaultsBack() {
        QuickReplies.save(ctx, List.of());
        assertTrue(QuickReplies.load(ctx).isEmpty());
        assertEquals(0, QuickReplies.choices(ctx).length);
        assertFalse(QuickReplies.isDefault(ctx));
        assertEquals("Off", QuickReplies.summary(QuickReplies.load(ctx)));
    }

    @Test
    public void resetBringsTheDefaultsBack() {
        QuickReplies.save(ctx, List.of("Busy"));
        QuickReplies.reset(ctx);
        assertEquals(QuickReplies.DEFAULTS, QuickReplies.load(ctx));
        assertTrue(QuickReplies.isDefault(ctx));
    }

    @Test
    public void savingTheDefaultsAgainStillCountsAsDefault() {
        QuickReplies.save(ctx, new ArrayList<>(QuickReplies.DEFAULTS));
        assertTrue(QuickReplies.isDefault(ctx));
    }

    @Test
    public void unreadableStorageFallsBackToTheDefaults() {
        for (String raw : new String[] {"", "{", "not json", "{\"a\":1}"}) {
            store(raw);
            assertEquals(raw, QuickReplies.DEFAULTS, QuickReplies.load(ctx));
        }
    }

    @Test
    public void storedJunkIsCleanedOnTheWayOut() {
        store("[\"  Busy  \", \"\", 7, null, \"busy\", \"Line one\\nline two\", {\"x\":1}]");
        List<String> loaded = QuickReplies.load(ctx);
        assertEquals("Busy", loaded.get(0));
        assertTrue(loaded.contains("7"));
        assertTrue(loaded.contains("Line one line two"));
        assertEquals(1, loaded.stream().filter(r -> r.equalsIgnoreCase("busy")).count());
        assertTrue(loaded.size() <= QuickReplies.MAX_COUNT);
        for (String reply : loaded) assertFalse(reply.isEmpty());
    }

    @Test
    public void sharesItsFileWithTheRelaySwitchWithoutTouchingIt() {
        CallRelayManager.setRelayEnabled(ctx, true);
        QuickReplies.save(ctx, List.of("Busy"));
        QuickReplies.reset(ctx);
        assertTrue(CallRelayManager.isRelayEnabled(ctx));
    }

    // ── Cleaning ──

    @Test
    public void dropsBlanksAndRepeats() {
        assertEquals(List.of("On my way", "Busy"), QuickReplies.sanitize(Arrays.asList(
                "On my way", "", "   ", null, "on my WAY", "Busy", " Busy ")));
    }

    @Test
    public void makesEachReplyOneCleanLine() {
        assertEquals(List.of("Call me later"),
                QuickReplies.sanitize(List.of("  Call\tme\r\n later\u200B ")));
        assertEquals("a b", QuickReplies.tidy("a\u0000\u2028b"));
        assertEquals("", QuickReplies.tidy(null));
    }

    @Test
    public void keepsNoMoreThanFit() {
        List<String> many = new ArrayList<>();
        for (int i = 1; i <= 9; i++) many.add("Reply " + i);
        List<String> kept = QuickReplies.sanitize(many);
        assertEquals(QuickReplies.MAX_COUNT, kept.size());
        assertEquals("Reply 1", kept.get(0));
        assertEquals("Reply " + QuickReplies.MAX_COUNT, kept.get(kept.size() - 1));
    }

    @Test
    public void cutsAnOverlongReplyWithoutSplittingAnEmoji() {
        String cut = QuickReplies.sanitize(List.of("📱".repeat(100))).get(0);
        assertTrue(cut.length() <= QuickReplies.MAX_LENGTH);
        assertTrue(cut.endsWith("…"));
        assertFalse(Character.isHighSurrogate(cut.charAt(cut.length() - 2)));
        assertEquals(1, QuickReplies.sanitize(List.of("x".repeat(QuickReplies.MAX_LENGTH))).size());
        assertEquals("x".repeat(QuickReplies.MAX_LENGTH),
                QuickReplies.sanitize(List.of("x".repeat(QuickReplies.MAX_LENGTH))).get(0));
        assertTrue(QuickReplies.sanitize(null).isEmpty());
    }

    // ── Checking what was typed ──

    @Test
    public void saysWhatIsWrongWithATypedReply() {
        List<String> existing = List.of("On my way", "Busy");
        assertEquals("Enter a reply", QuickReplies.error("", existing, -1));
        assertEquals("Enter a reply", QuickReplies.error("  \n ", existing, -1));
        assertEquals("Enter a reply", QuickReplies.error(null, existing, -1));
        assertNotNull(QuickReplies.error("x".repeat(QuickReplies.MAX_LENGTH + 1), existing, -1));
        assertNull(QuickReplies.error("x".repeat(QuickReplies.MAX_LENGTH), existing, -1));
        assertEquals("You already have this reply", QuickReplies.error(" BUSY ", existing, -1));
        assertEquals("You already have this reply", QuickReplies.error("busy", existing, 0));
        assertNull(QuickReplies.error("Back in 10", existing, -1));
    }

    @Test
    public void aReplyMayBeSavedUnchangedOrRecapitalised() {
        List<String> existing = List.of("On my way", "Busy");
        assertNull(QuickReplies.error("Busy", existing, 1));
        assertNull(QuickReplies.error("BUSY", existing, 1));
    }

    @Test
    public void aFullListTakesEditsButNoNewReply() {
        List<String> full = new ArrayList<>();
        for (int i = 1; i <= QuickReplies.MAX_COUNT; i++) full.add("Reply " + i);
        assertEquals("Remove one first", QuickReplies.error("One more", full, -1));
        assertNull(QuickReplies.error("Changed", full, 2));
    }

    // ── Editing ──

    @Test
    public void aNewReplyGoesFirstSoThatAndroidShowsIt() {
        assertEquals(List.of("Back in 10", "On my way", "Busy"),
                QuickReplies.with(List.of("On my way", "Busy"), "  Back in 10 ", -1));
    }

    @Test
    public void aChangedReplyStaysWhereItWas() {
        assertEquals(List.of("On my way", "Driving"),
                QuickReplies.with(List.of("On my way", "Busy"), "Driving", 1));
        // A place that isn't there is a new reply.
        assertEquals(List.of("Driving", "On my way"),
                QuickReplies.with(List.of("On my way"), "Driving", 5));
    }

    @Test
    public void removesOneReplyAndNothingElse() {
        assertEquals(List.of("On my way"), QuickReplies.without(List.of("On my way", "Busy"), 1));
        assertEquals(List.of("On my way", "Busy"),
                QuickReplies.without(List.of("On my way", "Busy"), 7));
        assertEquals(List.of("On my way", "Busy"),
                QuickReplies.without(List.of("On my way", "Busy"), -1));
        assertTrue(QuickReplies.without(List.of("Busy"), 0).isEmpty());
    }

    @Test
    public void anEditSurvivesBeingSavedAndLoaded() {
        QuickReplies.save(ctx, QuickReplies.with(QuickReplies.load(ctx), "Back in 10", -1));
        assertEquals("Back in 10", QuickReplies.load(ctx).get(0));
        assertEquals(5, QuickReplies.load(ctx).size());
        QuickReplies.save(ctx, QuickReplies.without(QuickReplies.load(ctx), 0));
        assertTrue(QuickReplies.isDefault(ctx));
    }

    @Test
    public void summarisesForTheSettingsRow() {
        assertEquals("Off", QuickReplies.summary(List.of()));
        assertEquals("1 reply", QuickReplies.summary(List.of("Busy")));
        assertEquals("4 replies", QuickReplies.summary(QuickReplies.DEFAULTS));
    }
}
