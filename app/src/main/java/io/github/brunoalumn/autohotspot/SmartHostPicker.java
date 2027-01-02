// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * One-tap "Smart Pick": checks every paired phone at once, ranks them and wakes only the winner.
 * Scoring is pure and deterministic; only {@link #pick} and {@link #pickAndWake} touch Android.
 */
final class SmartHostPicker {
    static final long GATHER_WINDOW_MS = 3_500L;
    /** A fresh Bluetooth answer within this window is reused without re-polling. */
    static final long PICK_REUSE_MS = 10_000L;
    static final int LOW_BATTERY_PCT = 20;

    // Each tier outweighs everything below it: reachable, then enough data, then enough battery,
    // then daily headroom. Battery level only separates phones with similar headroom.
    private static final double LIVE_BONUS = 10_000.0;
    private static final double NEVER_SEEN_PENALTY = 5_000.0;
    private static final double CRITICAL_DATA_PENALTY = 1_000.0;
    private static final double LOW_BATTERY_PENALTY = 500.0;
    private static final double MAX_HEADROOM = 400.0;
    /** A full battery is worth half a GB per day of headroom. */
    private static final double FULL_BATTERY_BONUS = 0.5;
    private static final double CHARGING_BONUS = 0.1;

    private static final AtomicBoolean RUNNING = new AtomicBoolean();

    static final class Candidate {
        final HotspotPeerStore.Peer peer;
        /** Latest known status, or null if this phone has never answered. */
        final HotspotProtocol.HostStatus status;
        final boolean live;

        Candidate(HotspotPeerStore.Peer peer, HotspotProtocol.HostStatus status, boolean live) {
            this.peer = peer;
            this.status = status;
            this.live = live;
        }
    }

    static final class PickResult {
        final HotspotPeerStore.Peer peer;
        final double score;
        final String reason;
        final boolean live;

        PickResult(HotspotPeerStore.Peer peer, double score, String reason, boolean live) {
            this.peer = peer;
            this.score = score;
            this.reason = reason;
            this.live = live;
        }
    }

    /** Called on the main thread. */
    interface PickCallback {
        /** {@code best} is null only when there were no phones to choose from. */
        void onPicked(PickResult best);
    }

    /** Called on the main thread. */
    interface Callback {
        /** The winner is known and is about to be woken. */
        default void onPicked(PickResult best) {}

        /** {@code best} is null when nothing was woken. */
        void onComplete(PickResult best, boolean ok, String message);
    }

    private SmartHostPicker() {}

    // ── Pure scoring ──

    /** The best phone, or null only for an empty list. Equal scores keep list order. */
    static PickResult pickBest(List<Candidate> candidates, long nowMs) {
        if (candidates == null || candidates.isEmpty()) return null;
        Candidate best = null;
        double bestScore = 0.0;
        for (Candidate c : candidates) {
            double score = score(c, nowMs);
            if (best == null || score > bestScore) {
                best = c;
                bestScore = score;
            }
        }
        return new PickResult(best.peer, bestScore, reason(best, candidates, nowMs), best.live);
    }

    static double score(Candidate c, long nowMs) {
        double score = c.live ? LIVE_BONUS : 0.0;
        HotspotProtocol.HostStatus s = c.status;
        if (s == null) return c.live ? score : score - NEVER_SEEN_PENALTY;

        if (s.batteryPct >= 0) {
            if (s.batteryPct < LOW_BATTERY_PCT && !s.charging) score -= LOW_BATTERY_PENALTY;
            score += FULL_BATTERY_BONUS * Math.min(100, s.batteryPct) / 100.0;
            if (s.charging) score += CHARGING_BONUS;
        }
        if (hasPlan(s)) {
            if (renewed(c, nowMs)) {
                // The cached remainder belongs to a finished cycle; assume a fresh allowance.
                if (s.usageAccessGranted) score += headroom(s.totalGb, s.cycleDays);
            } else {
                if (s.remainingGb < PeerUiModel.CRITICAL_GB) score -= CRITICAL_DATA_PENALTY;
                // Without usage access the number is only a manual sync, so it earns no headroom.
                if (s.usageAccessGranted) {
                    score += headroom(s.remainingGb, PeerUiModel.adjustedDaysLeft(s, nowMs));
                }
            }
        }
        return score;
    }

    /** GB this phone can spend per day until its plan renews. */
    private static double headroom(double gb, int days) {
        return Math.min(MAX_HEADROOM, gb / Math.max(1, days));
    }

    private static boolean hasPlan(HotspotProtocol.HostStatus s) {
        return s.planEnabled && s.totalGb > 0.0;
    }

    private static boolean renewed(Candidate c, long nowMs) {
        return !c.live && PeerUiModel.hasRenewedSince(c.status, nowMs);
    }

    private static String reason(Candidate c, List<Candidate> all, long nowMs) {
        HotspotProtocol.HostStatus s = c.status;
        String name = PeerUiModel.compactName(c.peer.name);
        if (name.isEmpty()) name = "Phone";
        if (s == null) return name + (c.live ? " · nearby" : " · not seen yet");

        StringBuilder sb = new StringBuilder(name);
        if (!c.live) {
            sb.append(s.updatedAtMs > 0L
                    ? " · last seen " + PeerUiModel.ago(nowMs - s.updatedAtMs) : " · not nearby");
        }
        if (hasPlan(s) && !renewed(c, nowMs)) {
            sb.append(" · ").append(PeerUiModel.formatGb(s.remainingGb))
                    .append(s.usageAccessGranted ? " GB left" : " GB at last sync");
            if (s.batteryPct >= 0) sb.append(" · ").append(s.batteryPct).append('%');
        } else if (s.batteryPct >= 0) {
            if (c.live && hasBestBattery(c, all)) {
                sb.append(" · best battery (").append(s.batteryPct).append("%)");
            } else {
                sb.append(" · ").append(s.batteryPct).append("% battery");
            }
        } else if (c.live) {
            sb.append(" · nearby");
        }
        return sb.toString();
    }

    /** Only true when it beats at least one other live phone and none matches it. */
    private static boolean hasBestBattery(Candidate c, List<Candidate> all) {
        boolean compared = false;
        for (Candidate other : all) {
            if (other == c || !other.live || other.status == null
                    || other.status.batteryPct < 0) continue;
            if (other.status.batteryPct >= c.status.batteryPct) return false;
            compared = true;
        }
        return compared;
    }

    // ── Bluetooth ──

    /**
     * Checks all phones and reports the best one without waking anything. Returns false, without
     * calling back, if a pick is already running.
     */
    static boolean pick(Context context, List<HotspotPeerStore.Peer> peers, PickCallback callback) {
        List<HotspotPeerStore.Peer> copy = peers == null ? List.of() : new ArrayList<>(peers);
        if (!RUNNING.compareAndSet(false, true)) return false;
        gather(context.getApplicationContext(), copy, best -> {
            RUNNING.set(false);
            if (callback != null) callback.onPicked(best);
        });
        return true;
    }

    /**
     * Checks all phones, then sends HOTSPOT_ON to the single best one. Returns false, without
     * calling back, if a pick is already running, so a double tap can't wake two phones.
     *
     * This talks to {@link HotspotClient} directly. Screens backed by {@link PeerSession} should
     * use {@link #pick} and {@link PeerSession#send} so the wake shows up in their state.
     */
    static boolean pickAndWake(Context context, List<HotspotPeerStore.Peer> peers,
                               Callback callback) {
        List<HotspotPeerStore.Peer> copy = peers == null ? List.of() : new ArrayList<>(peers);
        if (!RUNNING.compareAndSet(false, true)) return false;
        Context app = context.getApplicationContext();
        gather(app, copy, best -> {
            if (best == null) {
                RUNNING.set(false);
                if (callback != null) callback.onComplete(null, false, "No paired phones yet");
                return;
            }
            if (callback != null) callback.onPicked(best);
            HotspotClient.sendCommand(app, best.peer, HotspotProtocol.CMD_ON, (ok, message) -> {
                RUNNING.set(false);
                if (callback != null) callback.onComplete(best, ok, message);
            });
        });
        return true;
    }

    /**
     * True only when a cached status was received over Bluetooth, has a non-zero timestamp not in
     * the future, and is within {@link #PICK_REUSE_MS} of {@code startedAtMs}.
     */
    static boolean isFreshBluetoothStatus(HotspotProtocol.HostStatus cached,
                                          PeerRelayClient.Route route,
                                          long startedAtMs, long nowMs) {
        return cached != null
                && route == PeerRelayClient.Route.BLUETOOTH
                && cached.updatedAtMs > 0L
                && cached.updatedAtMs <= nowMs
                && startedAtMs - cached.updatedAtMs < PICK_REUSE_MS;
    }

    /** Polls in parallel, waits at most the gather window, and delivers on the main thread. */
    private static void gather(Context app, List<HotspotPeerStore.Peer> peers,
                               PickCallback callback) {
        Thread worker = new Thread(() -> {
            PickResult best = null;
            try {
                long startedAt = System.currentTimeMillis();
                int n = peers.size();
                AtomicReferenceArray<Candidate> answers = new AtomicReferenceArray<>(n);
                CountDownLatch pending = new CountDownLatch(n);
                for (int i = 0; i < n; i++) {
                    int slot = i;
                    HotspotPeerStore.Peer peer = peers.get(i);
                    HotspotProtocol.HostStatus cached =
                            HotspotPeerStore.loadPeerStatus(app, peer.btAddress);
                    if (isFreshBluetoothStatus(cached, HotspotClient.routeOf(peer.btAddress),
                            startedAt, startedAt)) {
                        answers.set(slot, new Candidate(peer, cached, true));
                        pending.countDown();
                        continue;
                    }
                    HotspotClient.queryStatusForPick(app, peer, GATHER_WINDOW_MS,
                            (status, live, route) -> {
                                // Reached over Wi-Fi means out of Bluetooth range, so its hotspot
                                // is likely out of range too: it ranks with the phones that didn't
                                // answer.
                                answers.set(slot, new Candidate(peer, status,
                                        live && route == PeerRelayClient.Route.BLUETOOTH));
                                pending.countDown();
                            });
                }
                try {
                    pending.await(GATHER_WINDOW_MS, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }

                long now = System.currentTimeMillis();
                List<Candidate> candidates = new ArrayList<>(n);
                for (int i = 0; i < n; i++) {
                    Candidate c = answers.get(i);
                    if (c == null) {
                        HotspotPeerStore.Peer peer = peers.get(i);
                        HotspotProtocol.HostStatus cached =
                                HotspotPeerStore.loadPeerStatus(app, peer.btAddress);
                        // Our check may be queued behind another one that this phone just answered.
                        c = new Candidate(peer, cached, isFreshBluetoothStatus(
                                cached, HotspotClient.routeOf(peer.btAddress), startedAt, now));
                    }
                    candidates.add(c);
                }
                best = pickBest(candidates, now);
            } finally {
                PickResult result = best;
                main().post(() -> callback.onPicked(result));
            }
        }, "smart-pick");
        worker.start();
    }

    /** Not a static field: JVM unit tests load this class without a main looper. */
    private static Handler main() {
        return new Handler(Looper.getMainLooper());
    }
}
