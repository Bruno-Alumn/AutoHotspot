// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import io.github.brunoalumn.autohotspot.PeerRelayClient.Route;
import io.github.brunoalumn.autohotspot.RelayLog.Direction;
import io.github.brunoalumn.autohotspot.RelayLog.Entry;
import io.github.brunoalumn.autohotspot.RelayLog.Kind;
import io.github.brunoalumn.autohotspot.SmsRelayManager.IncomingSms;
import io.github.brunoalumn.autohotspot.SmsRelayManager.OutgoingSms;
import java.io.Serializable;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public final class RelayLogTest {
    private static final long NOW = 1_790_000_000_000L;
    private static final String MAC = "AA:BB:CC:DD:EE:01";
    private static final String SECRET_BODY = "Tu codigo secreto es 482910, no lo compartas";
    private static final String SECRET_NUMBER = "+34600111222";
    private static final String SECRET_CONTACT = "Mamá Movil";

    private final RelayLog log = new RelayLog();

    private void add(int n) {
        for (int i = 0; i < n; i++) {
            log.record(Direction.IN, Kind.SMS, "Phone " + i, Route.BLUETOOTH, NOW + i, "OK:SMS_IN");
        }
    }

    /** Every piece of text an entry holds or shows. */
    private static String everythingIn(Entry e) throws Exception {
        StringBuilder all = new StringBuilder();
        for (Field f : Entry.class.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) continue;
            f.setAccessible(true);
            all.append(f.get(e)).append('\n');
        }
        return all.append(e.title()).append('\n').append(e.routeLabel()).toString();
    }

    // ── Ring buffer ──

    @Test
    public void startsEmpty() {
        assertEquals(0, log.size());
        assertTrue(log.recent().isEmpty());
    }

    @Test
    public void keepsWhatItIsTold() {
        log.record(Direction.IN, Kind.CALL, "S24 Ultra", Route.TAILSCALE, NOW, "OK:CALL_RING");
        Entry e = log.recent().get(0);
        assertEquals(Direction.IN, e.direction);
        assertEquals(Kind.CALL, e.kind);
        assertEquals("S24 Ultra", e.peer);
        assertEquals(Route.TAILSCALE, e.route);
        assertEquals(NOW, e.atMs);
        assertEquals("OK", e.outcome);
        assertTrue(e.isOk());
    }

    @Test
    public void newestComesFirst() {
        add(3);
        List<Entry> recent = log.recent();
        assertEquals("Phone 2", recent.get(0).peer);
        assertEquals("Phone 1", recent.get(1).peer);
        assertEquals("Phone 0", recent.get(2).peer);
    }

    @Test
    public void holdsTenAndNoMore() {
        assertEquals(10, RelayLog.MAX_ENTRIES);
        add(10);
        assertEquals(10, log.size());
        add(1);
        assertEquals(10, log.size());
        add(500);
        assertEquals(10, log.size());
        assertEquals(10, log.recent().size());
    }

    @Test
    public void theOldestMakesRoomForTheNewest() {
        add(13);
        List<Entry> recent = log.recent();
        assertEquals("Phone 12", recent.get(0).peer);
        assertEquals("Phone 3", recent.get(9).peer);
        for (Entry e : recent) {
            assertFalse(e.peer, Arrays.asList("Phone 0", "Phone 1", "Phone 2").contains(e.peer));
        }
    }

    @Test
    public void aCopyStaysAsItWasAndCantBeChanged() {
        add(2);
        List<Entry> before = log.recent();
        add(1);
        assertEquals(2, before.size());
        assertEquals(3, log.recent().size());
        try {
            before.clear();
            fail("the list handed out must not be the list itself");
        } catch (UnsupportedOperationException expected) {
            // As it should be.
        }
        assertEquals(3, log.size());
    }

    @Test
    public void clearingEmptiesIt() {
        add(7);
        log.clear();
        assertEquals(0, log.size());
        assertTrue(log.recent().isEmpty());
        add(1);
        assertEquals(1, log.size());
    }

    @Test
    public void ignoresAnEntryWithoutDirectionOrKind() {
        log.record(null, Kind.SMS, "S24", Route.LAN, NOW, "OK:SMS_IN");
        log.record(Direction.IN, null, "S24", Route.LAN, NOW, "OK:SMS_IN");
        assertEquals(0, log.size());
    }

    @Test
    public void aMissingRouteMeansNothingGotThrough() {
        log.record(Direction.OUT, Kind.SMS, "Fold", null, NOW, null);
        Entry e = log.recent().get(0);
        assertEquals(Route.NONE, e.route);
        assertEquals("No link", e.routeLabel());
        assertEquals("No answer", e.outcome);
        assertFalse(e.isOk());
    }

    @Test
    public void staysAtTenWhenManyThreadsWriteAtOnce() throws Exception {
        int threads = 8;
        CountDownLatch go = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            new Thread(() -> {
                try {
                    go.await();
                    for (int i = 0; i < 500; i++) {
                        log.record(Direction.OUT, Kind.OTP, "Fold", Route.LAN, NOW + i, "OK:OTP");
                        assertTrue(log.recent().size() <= RelayLog.MAX_ENTRIES);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            }).start();
        }
        go.countDown();
        assertTrue(done.await(20, TimeUnit.SECONDS));
        assertEquals(RelayLog.MAX_ENTRIES, log.size());
    }

    // ── What kind of thing a line is ──

    @Test
    public void tellsTheKindFromTheFirstWord() {
        assertEquals(Kind.CALL, RelayLog.kindOf("CALL_RING:{\"id\":\"1\"}"));
        assertEquals(Kind.SMS, RelayLog.kindOf("SMS_IN:{\"id\":\"1\"}"));
        assertEquals(Kind.OTP, RelayLog.kindOf("OTP:{\"code\":\"1234\"}"));
        assertEquals(Kind.SENT_SMS, RelayLog.kindOf("SMS_SEND:{\"id\":\"1\"}"));
        assertEquals(Kind.SENT_SMS, RelayLog.kindOf("CALL_DECLINE_SMS:{\"id\":\"1\"}"));
        assertEquals(Kind.TEST, RelayLog.kindOf("RELAY_TEST:{\"id\":\"1\"}"));
        assertEquals(Kind.SMS, RelayLog.kindOf("  SMS_IN:{\"id\":\"1\"}\n"));
    }

    @Test
    public void everythingElseIsNotActivity() {
        for (String line : new String[] {null, "", "STATUS", "PING", "HOTSPOT_ON", "HOTSPOT_OFF",
                "RING", "WIFI_SYNC:{}", "CALL_END:{\"id\":\"1\"}", "CALL_ANSWER",
                "CALL_ANSWER_SPEAKER:{\"call\":\"1\"}", "CALL_DECLINE:{\"call\":\"1\"}",
                "sms_in:{}", "XSMS_IN:{}"}) {
            assertNull(line, RelayLog.kindOf(line));
        }
    }

    @Test
    public void namesTheKindsAsTheUserKnowsThem() {
        assertEquals("Call", Kind.CALL.label);
        assertEquals("SMS", Kind.SMS.label);
        assertEquals("OTP", Kind.OTP.label);
        assertEquals("Sent SMS", Kind.SENT_SMS.label);
        assertEquals("Test alert", Kind.TEST.label);
    }

    @Test
    public void noteKeepsRelayLinesAndSkipsTheRest() {
        log.note(Direction.OUT, "STATUS", "S24", Route.BLUETOOTH, NOW, "STATUS:{}");
        log.note(Direction.OUT, "HOTSPOT_ON", "S24", Route.BLUETOOTH, NOW, "OK:HOTSPOT_ON");
        log.note(Direction.IN, "CALL_END:{\"id\":\"1\"}", "S24", Route.LAN, NOW, "OK:CALL_END");
        assertEquals(0, log.size());
        log.note(Direction.IN, "CALL_RING:{\"id\":\"1\"}", "S24", Route.LAN, NOW, "OK:CALL_RING");
        assertEquals(1, log.size());
        assertEquals(Kind.CALL, log.recent().get(0).kind);
        assertEquals(Route.LAN, log.recent().get(0).route);
    }

    // ── Wording ──

    @Test
    public void saysWhoAndWhichWay() {
        log.record(Direction.IN, Kind.CALL, "S24 Ultra", Route.BLUETOOTH, NOW, "OK:CALL_RING");
        log.record(Direction.OUT, Kind.SMS, "Fold", Route.LAN, NOW, "OK:SMS_IN");
        log.record(Direction.IN, Kind.OTP, "S24 Ultra", Route.TAILSCALE, NOW, "OK:OTP");
        log.record(Direction.OUT, Kind.SENT_SMS, "S24 Ultra", Route.TAILSCALE, NOW, "OK:SMS_SEND");
        log.record(Direction.IN, Kind.SENT_SMS, "Fold", Route.LAN, NOW, "OK:SMS_SEND");
        log.record(Direction.IN, Kind.TEST, "S24 Ultra", Route.TAILSCALE, NOW, "OK:RELAY_TEST");
        List<Entry> e = log.recent();
        assertEquals("Test alert from S24 Ultra", e.get(0).title());
        assertEquals("Sent SMS for Fold", e.get(1).title());
        assertEquals("Sent SMS via S24 Ultra", e.get(2).title());
        assertEquals("OTP from S24 Ultra", e.get(3).title());
        assertEquals("SMS to Fold", e.get(4).title());
        assertEquals("Call from S24 Ultra", e.get(5).title());
    }

    @Test
    public void namesEachLink() {
        log.record(Direction.IN, Kind.SMS, "S24", Route.BLUETOOTH, NOW, "OK:SMS_IN");
        log.record(Direction.IN, Kind.SMS, "S24", Route.LAN, NOW, "OK:SMS_IN");
        log.record(Direction.IN, Kind.SMS, "S24", Route.TAILSCALE, NOW, "OK:SMS_IN");
        log.record(Direction.OUT, Kind.SMS, "S24", Route.NONE, NOW, null);
        List<Entry> e = log.recent();
        assertEquals("No link", e.get(0).routeLabel());
        assertEquals("Tailscale", e.get(1).routeLabel());
        assertEquals("Home Wi-Fi", e.get(2).routeLabel());
        assertEquals("Bluetooth", e.get(3).routeLabel());
    }

    @Test
    public void anAnswerBecomesOkOrAKnownPhrase() {
        assertEquals("OK", RelayLog.outcomeOf("OK:SMS_SEND"));
        assertEquals("OK", RelayLog.outcomeOf("OK:CALL_RING\n"));
        assertEquals("No answer", RelayLog.outcomeOf(null));
        assertEquals("Sharing is off", RelayLog.outcomeOf("ERR:RELAY_OFF"));
        assertEquals("SMS not allowed", RelayLog.outcomeOf("ERR:NO_SMS_PERM"));
        assertEquals("Phone calls not allowed", RelayLog.outcomeOf("ERR:NO_CALL_PERM"));
        assertEquals("Text not sent", RelayLog.outcomeOf("ERR:SMS_FAILED"));
        assertEquals("Call already over", RelayLog.outcomeOf("ERR:NOT_RINGING"));
        assertEquals("Login codes are off", RelayLog.outcomeOf("ERR:OTP"));
        assertEquals("Not understood", RelayLog.outcomeOf("ERR:BAD_REQUEST"));
        assertEquals("Needs an update", RelayLog.outcomeOf("ERR:UNKNOWN_COMMAND"));
        assertEquals("Needs an update", RelayLog.outcomeOf("ERR:HOST_DISABLED"));
    }

    @Test
    public void matchesTheErrorsTheAppReallySends() {
        assertEquals("Sharing is off", RelayLog.outcomeOf(CallRelayManager.ERR_RELAY_OFF));
        assertEquals("SMS not allowed", RelayLog.outcomeOf(SmsRelayManager.ERR_NO_SMS_PERM));
        assertEquals("Phone calls not allowed", RelayLog.outcomeOf(CallRelayManager.ERR_NO_CALL_PERM));
        assertEquals("Text not sent", RelayLog.outcomeOf(SmsRelayManager.ERR_SMS_FAILED));
        assertEquals("Call already over", RelayLog.outcomeOf(CallRelayManager.ERR_NOT_RINGING));
        assertEquals("Not understood", RelayLog.outcomeOf(CallRelayManager.ERR_BAD_REQUEST));
        assertEquals("OK", RelayLog.outcomeOf(SmsRelayManager.RESP_OK_SEND));
        assertEquals("OK", RelayLog.outcomeOf(SmsRelayManager.RESP_OK_IN));
        assertEquals("OK", RelayLog.outcomeOf(OtpForwarder.RESP_OK_OTP));
        assertEquals("OK", RelayLog.outcomeOf(RelayTest.RESP_OK));
    }

    @Test
    public void summarisesHowMuchThereIs() {
        assertEquals("Nothing yet", RelayLog.summary(0));
        assertEquals("Nothing yet", RelayLog.summary(-1));
        assertEquals("1 event", RelayLog.summary(1));
        assertEquals("10 events", RelayLog.summary(10));
    }

    // ── Privacy ──

    @Test
    public void aTextThatCameInLeavesNoTraceOfWhatItSaid() throws Exception {
        String line = SmsRelayManager.formatIncoming(new IncomingSms("s1", SECRET_NUMBER,
                SECRET_CONTACT, SECRET_BODY, "S24 Ultra", MAC, NOW, "482910"));
        log.note(Direction.IN, line, "S24 Ultra", Route.TAILSCALE, NOW, SmsRelayManager.RESP_OK_IN);
        assertEquals(1, log.size());
        assertHoldsNoSecret(log.recent().get(0));
        assertEquals("SMS from S24 Ultra", log.recent().get(0).title());
    }

    @Test
    public void aTextThatWasSentLeavesNoTraceOfWhatItSaid() throws Exception {
        String line = SmsRelayManager.formatSend(
                new OutgoingSms("o1", SECRET_NUMBER, SECRET_BODY, ""));
        log.note(Direction.OUT, line, "S24 Ultra", Route.BLUETOOTH, NOW,
                SmsRelayManager.RESP_OK_SEND);
        String declined = SmsRelayManager.formatDeclineSms(
                new OutgoingSms("o2", SECRET_NUMBER, SECRET_BODY, "call-1"));
        log.note(Direction.OUT, declined, "S24 Ultra", Route.BLUETOOTH, NOW, "OK:CALL_DECLINE_SMS");
        assertEquals(2, log.size());
        for (Entry e : log.recent()) {
            assertEquals(Kind.SENT_SMS, e.kind);
            assertHoldsNoSecret(e);
        }
    }

    @Test
    public void aCallAndACodeLeaveNoNumberNameOrCode() throws Exception {
        String ring = CallRelayManager.formatRing(new CallRelayManager.CallEvent("c1", false,
                SECRET_NUMBER, SECRET_CONTACT, "S24 Ultra", MAC, NOW));
        log.note(Direction.IN, ring, "S24 Ultra", Route.LAN, NOW, "OK:CALL_RING");
        String otp = OtpForwarder.formatOtpCommand(
                new OtpForwarder.OtpPayload("482910", "BBVA", NOW), "e1");
        log.note(Direction.IN, otp, "S24 Ultra", Route.LAN, NOW, OtpForwarder.RESP_OK_OTP);
        assertEquals(2, log.size());
        for (Entry e : log.recent()) {
            assertHoldsNoSecret(e);
            assertFalse(everythingIn(e).contains("BBVA"));
        }
    }

    private static void assertHoldsNoSecret(Entry e) throws Exception {
        String all = everythingIn(e);
        assertFalse(all, all.contains(SECRET_BODY));
        assertFalse(all, all.contains("secreto"));
        assertFalse(all, all.contains("482910"));
        assertFalse(all, all.contains(SECRET_NUMBER));
        assertFalse(all, all.contains("600111222"));
        assertFalse(all, all.contains(SECRET_CONTACT));
        assertFalse(all, all.contains("Mam"));
    }

    @Test
    public void whateverAPhoneAnswersNeverEndsUpInTheList() throws Exception {
        for (String reply : new String[] {"ERR:" + SECRET_BODY, SECRET_BODY, "ERR:",
                "STATUS:{\"host\":\"" + SECRET_CONTACT + "\"}", "PONG:" + SECRET_NUMBER, "",
                "ERR:RELAY_OFF " + SECRET_BODY}) {
            RelayLog one = new RelayLog();
            one.record(Direction.OUT, Kind.SENT_SMS, "S24 Ultra", Route.LAN, NOW, reply);
            Entry e = one.recent().get(0);
            assertEquals(reply, "Failed", e.outcome);
            assertFalse(e.isOk());
            assertHoldsNoSecret(e);
        }
    }

    @Test
    public void anOkWithSomethingBehindItIsStillJustOk() throws Exception {
        log.record(Direction.OUT, Kind.SMS, "S24", Route.LAN, NOW, "OK:" + SECRET_BODY);
        assertEquals("OK", log.recent().get(0).outcome);
        assertHoldsNoSecret(log.recent().get(0));
    }

    @Test
    public void anEntryHasNoPlaceForAMessageOrANumber() {
        Set<String> names = new HashSet<>();
        for (Field f : Entry.class.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers()) && !f.isSynthetic()) names.add(f.getName());
        }
        assertEquals(new HashSet<>(Arrays.asList(
                "direction", "kind", "peer", "route", "atMs", "outcome")), names);
        for (Field f : Entry.class.getDeclaredFields()) {
            if (f.isSynthetic()) continue;
            assertTrue(f.getName() + " must not change once written",
                    Modifier.isFinal(f.getModifiers()));
        }
    }

    @Test
    public void aPhonesNameIsOneShortLine() {
        log.record(Direction.IN, Kind.SMS, "S24\n\u202Eevil\u0007  ", Route.LAN, NOW, "OK:SMS_IN");
        log.record(Direction.IN, Kind.SMS, "x".repeat(500), Route.LAN, NOW, "OK:SMS_IN");
        log.record(Direction.IN, Kind.SMS, "  ", Route.LAN, NOW, "OK:SMS_IN");
        log.record(Direction.IN, Kind.SMS, null, Route.LAN, NOW, "OK:SMS_IN");
        List<Entry> e = log.recent();
        assertEquals("your other phone", e.get(0).peer);
        assertEquals("your other phone", e.get(1).peer);
        assertEquals(RelayWire.MAX_NAME, e.get(2).peer.length());
        assertEquals("S24 evil", e.get(3).peer);
    }

    /**
     * Memory only: neither the list nor an entry can reach a file, preferences, a database or the
     * system log, because none of them holds or is handed anything that could write one.
     */
    @Test
    public void nothingInItCanReachTheDisk() {
        for (Class<?> c : new Class<?>[] {RelayLog.class, Entry.class, Kind.class, Direction.class}) {
            List<Class<?>> touched = new ArrayList<>();
            for (Field f : c.getDeclaredFields()) touched.add(f.getType());
            for (Method m : c.getDeclaredMethods()) {
                touched.add(m.getReturnType());
                touched.addAll(Arrays.asList(m.getParameterTypes()));
            }
            for (Constructor<?> k : c.getDeclaredConstructors()) {
                touched.addAll(Arrays.asList(k.getParameterTypes()));
            }
            for (Class<?> t : touched) {
                String name = t.getName();
                assertFalse(c.getSimpleName() + " touches " + name, name.startsWith("android.")
                        || name.startsWith("java.io.") || name.startsWith("java.nio.")
                        || name.startsWith("java.sql.") || name.startsWith("java.util.logging.")
                        || name.startsWith("org.json."));
            }
        }
        assertFalse("an entry must not be something that can be written out",
                Serializable.class.isAssignableFrom(Entry.class));
        assertFalse(Serializable.class.isAssignableFrom(RelayLog.class));
    }

    @Test
    public void aNewListKnowsNothingOfAnotherOne() {
        add(4);
        assertEquals(0, new RelayLog().size());
        assertNotSame(log, RelayLog.shared());
        assertSame(RelayLog.shared(), RelayLog.shared());
    }

    // ── Listener ──

    @Test
    public void tellsTheListenerAboutEveryChange() {
        AtomicInteger changes = new AtomicInteger();
        log.setListener(changes::incrementAndGet);
        add(3);
        assertEquals(3, changes.get());
        log.clear();
        assertEquals(4, changes.get());
        log.note(Direction.OUT, "STATUS", "S24", Route.BLUETOOTH, NOW, "STATUS:{}");
        assertEquals(4, changes.get());
        log.setListener(null);
        add(1);
        assertEquals(4, changes.get());
    }

    @Test
    public void aListenerThatFailsDoesNotLoseTheEntry() {
        log.setListener(() -> {
            throw new IllegalStateException("the screen is gone");
        });
        add(1);
        assertEquals(1, log.size());
    }
}
