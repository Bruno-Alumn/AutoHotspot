// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.app.NotificationManager;
import android.content.Context;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * A test alert: a call or a text that isn't one, sent the way a real one travels, to hear the
 * sound, try the buttons and see which link carried it. It dials nothing and texts nobody.
 * <p>
 * {@code RELAY_TEST:{"id":…,"kind":"call"|"sms","ts":…}} makes the phone that gets it show the
 * alert. With {@code "echo":true} it shows nothing and sends a test of its own back instead, so a
 * phone can ask to be alerted the way another phone's calls reach it.
 */
final class RelayTest {
    static final String CMD_PREFIX = "RELAY_TEST:";
    static final String RESP_OK = "OK:RELAY_TEST";
    /** The alert can't be shown, and neither could a real one. */
    static final String ERR_NO_NOTIFICATIONS = HotspotProtocol.RESP_ERR_PREFIX + "NO_NOTIF";
    static final String KIND_CALL = "call";
    static final String KIND_SMS = "sms";
    /** How long the alert a phone was asked for may take to get back. */
    static final long ECHO_WAIT_MS = 12_000L;

    private static final long BOUNCE_DELAY_MS = 400L;
    private static final int MAX_ID = 64;

    /** One test, as it travels. */
    static final class Ping {
        final String id;
        final String kind;
        /** Don't show it: send one back. */
        final boolean echo;
        /** The request this one answers, or empty. */
        final String re;
        final long ts;

        Ping(String id, String kind, boolean echo, String re, long ts) {
            this.id = id == null ? "" : id.trim();
            // A kind from a newer version still rings.
            this.kind = KIND_SMS.equals(kind) ? KIND_SMS : KIND_CALL;
            this.echo = echo;
            this.re = re == null ? "" : re.trim();
            this.ts = ts;
        }
    }

    /** What to do about a line that came in. */
    static final class Plan {
        final String reply;
        /** To send to the phone that asked, or null. */
        final Ping bounce;
        /** To show on this phone, or null. */
        final Ping show;

        private Plan(String reply, Ping bounce, Ping show) {
            this.reply = reply;
            this.bounce = bounce;
            this.show = show;
        }
    }

    static final class Outcome {
        final boolean ok;
        final String text;

        Outcome(boolean ok, String text) {
            this.ok = ok;
            this.text = text;
        }
    }

    /** Requests whose alert is on its way back, by their id. */
    private static final Map<String, CompletableFuture<PeerRelayClient.Route>> WAITING =
            new ConcurrentHashMap<>();

    private RelayTest() {}

    // ── Wire format ──

    static String format(Ping ping) {
        try {
            JSONObject o = new JSONObject()
                    .put("id", ping.id)
                    .put("kind", ping.kind)
                    .put("ts", ping.ts);
            if (ping.echo) o.put("echo", true);
            if (!ping.re.isEmpty()) o.put("re", ping.re);
            return CMD_PREFIX + o;
        } catch (JSONException e) {
            return "";
        }
    }

    /** Null without an id, which is what keeps a second copy over the other link from ringing. */
    static Ping parse(String line) {
        JSONObject o = RelayWire.body(CMD_PREFIX, line);
        if (o == null) return null;
        Ping ping = new Ping(RelayWire.optString(o, "id"), RelayWire.optString(o, "kind"),
                o.optBoolean("echo", false), RelayWire.optString(o, "re"), o.optLong("ts", 0L));
        if (ping.id.isEmpty() || ping.id.length() > MAX_ID || ping.re.length() > MAX_ID) return null;
        return ping;
    }

    /**
     * Decides about a test from another phone. {@code allowed} is whether this phone shares calls
     * and texts with it: a phone that wouldn't get a call doesn't get to ring this one either.
     * What goes back never asks for an echo, so two phones can't keep each other ringing.
     */
    static Plan plan(String line, boolean allowed, String newId, long nowMs) {
        if (!allowed) return new Plan(CallRelayManager.ERR_RELAY_OFF, null, null);
        Ping ping = parse(line);
        if (ping == null) return new Plan(CallRelayManager.ERR_BAD_REQUEST, null, null);
        if (ping.echo) {
            return new Plan(RESP_OK, new Ping(newId, ping.kind, false, ping.id, nowMs), null);
        }
        return new Plan(RESP_OK, null, ping);
    }

    // ── Waiting for the alert that was asked for ──

    static CompletableFuture<PeerRelayClient.Route> expect(String id) {
        CompletableFuture<PeerRelayClient.Route> arrival = new CompletableFuture<>();
        WAITING.put(id, arrival);
        return arrival;
    }

    /** The alert answering request {@code re} is here, over {@code route}. */
    static void arrived(String re, PeerRelayClient.Route route) {
        if (re == null || re.isEmpty()) return;
        CompletableFuture<PeerRelayClient.Route> arrival = WAITING.remove(re);
        if (arrival != null) arrival.complete(route);
    }

    static void forget(String id) {
        WAITING.remove(id);
    }

    // ── Wording ──

    /** Below the alert itself: how it got here. */
    static String detail(PeerRelayClient.Route route) {
        String link = route == null ? "" : route.label();
        return link.isEmpty() ? "Preview on this phone. Nothing is ringing."
                : "Arrived via " + link + ". Nothing is ringing.";
    }

    static String testText(String host, PeerRelayClient.Route route) {
        String link = route == null ? "" : route.label();
        return link.isEmpty() ? "This is how a text to another of your phones looks here."
                : "Test text from " + host + ", arrived via " + link + ".";
    }

    static String deliveredText(String peer, PeerRelayClient.Route route) {
        return "Shown on " + peer + via(route);
    }

    static String arrivedText(String peer, PeerRelayClient.Route route) {
        return "Alert from " + peer + " arrived" + via(route);
    }

    /** The request got there, but nothing came back in time. */
    static String noEchoText(String peer, PeerRelayClient.Route requestRoute) {
        return peer + " heard this phone" + via(requestRoute) + ", but its alert didn't get "
                + "back. Check that it shares calls & texts with this phone.";
    }

    private static String via(PeerRelayClient.Route route) {
        String link = route == null ? "" : route.label();
        return link.isEmpty() ? "" : " via " + link;
    }

    /** {@code reply} is null when nothing came back. */
    static String describeError(String peer, String reply) {
        if (reply == null) {
            return "Couldn't reach " + peer + ". Check Bluetooth, Wi-Fi or Tailscale on both phones.";
        }
        switch (reply.trim()) {
            case "ERR:RELAY_OFF":
                return "Share calls & texts is off on " + peer + ", or it doesn't share with "
                        + "this phone";
            case "ERR:NO_NOTIF":
                return "Allow notifications for AutoHotspot on " + peer
                        + ", or its calls and texts stay silent";
            case "ERR:UNKNOWN_COMMAND":
            case "ERR:HOST_DISABLED":
            case "ERR:BAD_REQUEST":
                // Versions before 2.1 don't know the test.
                return "Update AutoHotspot on " + peer + " to test alerts";
            default:
                return peer + " couldn't show the test";
        }
    }

    // ── Running one ──

    /**
     * Sends a test to {@code mac} and waits for how it went. With {@code echo}, asks that phone to
     * alert this one and waits for the alert. Blocks, so not for the main thread.
     */
    static Outcome run(Context context, String mac, String peer, String kind, boolean echo) {
        Context app = context.getApplicationContext();
        if (echo && !canAlert(app)) {
            return new Outcome(false, "Turn on notifications for AutoHotspot on this phone first");
        }
        String id = WifiCrypto.newId();
        CompletableFuture<PeerRelayClient.Route> arrival = echo ? expect(id) : null;
        try {
            PeerRelayClient.Result r = PeerRelayClient.exchange(app, mac, format(new Ping(
                    id, kind, echo, "", System.currentTimeMillis())), true,
                    PeerRelayClient.PUSH_BUDGET_MS);
            if (!r.isOk()) return new Outcome(false, describeError(peer, r.reply));
            if (arrival == null) return new Outcome(true, deliveredText(peer, r.route));
            try {
                return new Outcome(true,
                        arrivedText(peer, arrival.get(ECHO_WAIT_MS, TimeUnit.MILLISECONDS)));
            } catch (TimeoutException | ExecutionException e) {
                return new Outcome(false, noEchoText(peer, r.route));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new Outcome(false, noEchoText(peer, r.route));
            }
        } finally {
            forget(id);
        }
    }

    /**
     * Answers a test from {@code mac}, which the bond or the key proved, and that this phone
     * shares with if {@code allowed}. {@code route} is the link it came over.
     */
    static String onPing(Context context, String line, boolean allowed, String mac, String peer,
                         PeerRelayClient.Route route) {
        Context app = context.getApplicationContext();
        Plan plan = plan(line, allowed, WifiCrypto.newId(), System.currentTimeMillis());
        if (plan.bounce != null) {
            PeerRelayClient.execute(() -> {
                try {
                    // The answer goes first: the two would meet on the one Bluetooth link.
                    Thread.sleep(BOUNCE_DELAY_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                PeerRelayClient.exchange(app, mac, format(plan.bounce), true,
                        PeerRelayClient.PUSH_BUDGET_MS);
            });
        }
        if (plan.show != null) {
            // Saying "shown" for an alert Android swallows would hide the very thing to find.
            if (!canAlert(app)) {
                failWaiting(plan.show.re);
                return ERR_NO_NOTIFICATIONS;
            }
            show(app, plan.show.kind, peer, mac, route);
            arrived(plan.show.re, route);
        }
        return plan.reply;
    }

    static void failWaiting(String id) {
        CompletableFuture<PeerRelayClient.Route> wait = WAITING.remove(id);
        if (wait != null) wait.completeExceptionally(new IllegalStateException(ERR_NO_NOTIFICATIONS));
    }

    private static boolean canAlert(Context app) {
        NotificationManager nm = app.getSystemService(NotificationManager.class);
        return nm != null && nm.areNotificationsEnabled();
    }

    /** The alert itself. {@code route} NONE is a preview that went over no link at all. */
    static void show(Context context, String kind, String host, String hostMac,
                     PeerRelayClient.Route route) {
        if (KIND_SMS.equals(kind)) {
            SmsRelayManager.onRemoteSms(context, new SmsRelayManager.IncomingSms(
                    WifiCrypto.newId(), "", "Test text", testText(host, route), host, hostMac,
                    System.currentTimeMillis(), ""));
        } else {
            CallRelayManager.postTestRing(context, host, detail(route));
        }
    }
}
