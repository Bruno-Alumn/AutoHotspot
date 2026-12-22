// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.content.Context;
import java.util.List;

/**
 * Tests the Wi-Fi / Tailscale link to one phone, never Bluetooth, and says in a line what it found
 * and what to do about it. The wording is pure, so it is unit-tested.
 */
final class WifiLinkTest {
    static final int CONNECT_MS = 3_000;
    static final int READ_MS = 4_000;

    enum Verdict { REACHABLE, CLOCK_SKEW, KEY_MISMATCH, UNREACHABLE, NO_ADDRESS, NOT_SYNCED }

    static final class Result {
        final Verdict verdict;
        /** How the phone answered, or NONE when it didn't. */
        final PeerRelayClient.Route route;
        final long roundTripMs;
        final String text;

        Result(Verdict verdict, PeerRelayClient.Route route, long roundTripMs, String text) {
            this.verdict = verdict;
            this.route = route;
            this.roundTripMs = roundTripMs;
            this.text = text;
        }

        boolean isReachable() {
            return verdict == Verdict.REACHABLE;
        }
    }

    private WifiLinkTest() {}

    /** Blocks for up to the two timeouts together, so not for the main thread. */
    static Result run(Context context, String mac) {
        Context app = context.getApplicationContext();
        WifiPeerStore.Link link = WifiPeerStore.find(app, mac);
        if (link == null || !link.isSynced()) return unsent(Verdict.NOT_SYNCED);
        WifiPeerTransport.PeerKey key = link.peerKey();
        if (key == null) return unsent(Verdict.NOT_SYNCED);
        List<String> hosts = link.hosts();
        if (hosts.isEmpty()) return unsent(Verdict.NO_ADDRESS);
        WifiPeerTransport.Probe probe = WifiPeerTransport.probe(hosts, link.port, key,
                PeerRelayClient.localName(app), CONNECT_MS, READ_MS);
        if (probe.outcome == WifiPeerTransport.Probe.Outcome.ANSWERED) {
            // Where it answered from is where the next call or text can go. Which link to try
            // first is left alone: a test says nothing about where the phone is.
            WifiPeerStore.noteAddress(app, link.mac, probe.remoteIp);
        }
        return judge(probe);
    }

    /** For a phone the test never went out to. */
    static Result unsent(Verdict verdict) {
        return new Result(verdict, PeerRelayClient.Route.NONE, 0L,
                verdict == Verdict.NO_ADDRESS
                        ? "No address yet — sync while both phones are on Wi-Fi or Tailscale"
                        : "Not synced yet — sync over Bluetooth");
    }

    static Result judge(WifiPeerTransport.Probe probe) {
        switch (probe.outcome) {
            case ANSWERED: {
                // Any answer the key opens proves the link, even one that turns the PING down.
                PeerRelayClient.Route route = PeerRelayClient.Route.ofRemoteIp(probe.remoteIp);
                return new Result(Verdict.REACHABLE, route, probe.roundTripMs,
                        "Reachable via " + route.label() + " · " + latency(probe.roundTripMs));
            }
            case CLOCK_SKEW:
                return new Result(Verdict.CLOCK_SKEW, PeerRelayClient.Route.NONE, 0L,
                        "Clock skew — the clocks are " + span(Math.abs(probe.clockAheadMs))
                                + " apart. Set both phones to automatic time.");
            case NO_ANSWER:
                // Something took the connection and stayed silent, as a phone does that can't
                // open what it was sent.
                return new Result(Verdict.KEY_MISMATCH, PeerRelayClient.Route.NONE, 0L,
                        "Key mismatch — sync over Bluetooth");
            default:
                return new Result(Verdict.UNREACHABLE, PeerRelayClient.Route.NONE, 0L,
                        "Unreachable — check Wi-Fi or Tailscale on both phones");
        }
    }

    static String latency(long ms) {
        return ms < 1L ? "<1 ms" : ms < 10_000L ? ms + " ms" : (ms / 1_000L) + " s";
    }

    /** A rough length of time: nobody sets a clock by it. */
    static String span(long ms) {
        long minutes = Math.round(ms / 60_000.0);
        if (minutes < 1L) return "under a minute";
        if (minutes < 90L) return minutes + " min";
        long hours = Math.round(minutes / 60.0);
        if (hours < 48L) return hours + " h";
        return Math.round(hours / 24.0) + " days";
    }
}
