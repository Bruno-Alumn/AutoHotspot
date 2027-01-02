// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import io.github.brunoalumn.autohotspot.SmartHostPicker.Candidate;
import io.github.brunoalumn.autohotspot.SmartHostPicker.PickResult;
import java.util.Arrays;
import java.util.Collections;
import org.junit.Test;

public final class SmartHostPickerTest {
    private static final long NOW = 1_800_000_000_000L;
    private static final long HOUR = 3_600_000L;
    private static final long DAY = DataPlanTracker.DAY_MS;

    private static final HotspotPeerStore.Peer FLIP =
            new HotspotPeerStore.Peer("Galaxy Z Flip5", "AA:BB:CC:DD:EE:01", "", "");
    private static final HotspotPeerStore.Peer ULTRA =
            new HotspotPeerStore.Peer("Galaxy S24 Ultra", "AA:BB:CC:DD:EE:02", "", "");

    // ── Reachability ──

    @Test
    public void emptyListHasNoPick() {
        assertNull(SmartHostPicker.pickBest(Collections.emptyList(), NOW));
        assertNull(SmartHostPicker.pickBest(null, NOW));
    }

    @Test
    public void liveBeatsAMuchHealthierOfflinePhone() {
        PickResult r = pick(offline(FLIP, plan(140, 150, 5, 100, true, NOW - HOUR)),
                live(ULTRA, plan(0.4, 150, 20, 5, false, NOW)));
        assertSame(ULTRA, r.peer);
        assertTrue(r.live);
    }

    @Test
    public void allOfflineStillPicksTheHealthiestCachedPhone() {
        PickResult r = pick(offline(ULTRA, null),
                offline(FLIP, plan(48.2, 150, 10, 82, false, NOW - 3 * HOUR)));
        assertSame(FLIP, r.peer);
        assertFalse(r.live);
        assertEquals("Z Flip5 · last seen 3h ago · 48.2 GB left · 82%", r.reason);
    }

    // ── Data ──

    @Test
    public void higherDailyHeadroomBeatsMoreTotalGb() {
        // 60 GB over 20 days is 3 a day; 48.2 GB over 4 days is 12 a day.
        PickResult r = pick(live(ULTRA, plan(60, 150, 20, 95, false, NOW)),
                live(FLIP, plan(48.2, 150, 4, 82, false, NOW)));
        assertSame(FLIP, r.peer);
        assertEquals("Z Flip5 · 48.2 GB left · 82%", r.reason);
    }

    @Test
    public void criticalDataLosesEvenOnRenewalDay() {
        assertSame(ULTRA, pick(live(FLIP, plan(0.99, 150, 1, 100, true, NOW)),
                live(ULTRA, plan(5, 150, 25, 40, false, NOW))).peer);
        assertSame(ULTRA, pick(live(FLIP, plan(0.5, 150, 1, 100, true, NOW)),
                live(ULTRA, noPlan(40, false))).peer);
    }

    @Test
    public void cachedPhoneWhosePlanRenewedIsNotTreatedAsEmpty() {
        PickResult r = pick(offline(ULTRA, plan(20, 150, 20, 80, false, NOW - HOUR)),
                offline(FLIP, plan(0.2, 150, 2, 80, false, NOW - 3 * DAY)));
        assertSame(FLIP, r.peer);
        assertEquals("Z Flip5 · last seen 3d ago · 80% battery", r.reason);
    }

    // ── Battery ──

    @Test
    public void lowBatteryLosesUnlessCharging() {
        Candidate healthy = live(ULTRA, plan(20, 150, 20, 60, false, NOW));
        assertSame(ULTRA,
                pick(live(FLIP, plan(100, 150, 10, 19, false, NOW)), healthy).peer);
        assertSame(FLIP,
                pick(live(FLIP, plan(100, 150, 10, 19, true, NOW)), healthy).peer);
        assertSame(FLIP,
                pick(live(FLIP, plan(100, 150, 10, 20, false, NOW)), healthy).peer);
    }

    @Test
    public void unknownBatteryIsNotTreatedAsLow() {
        assertSame(FLIP, pick(live(FLIP, plan(100, 150, 10, -1, false, NOW)),
                live(ULTRA, plan(20, 150, 20, 60, false, NOW))).peer);
    }

    @Test
    public void batteryAndChargingBreakTiesInHeadroom() {
        assertSame(ULTRA, pick(live(FLIP, plan(50, 150, 10, 40, false, NOW)),
                live(ULTRA, plan(50, 150, 10, 90, false, NOW))).peer);
        assertSame(ULTRA, pick(live(FLIP, plan(50, 150, 10, 90, false, NOW)),
                live(ULTRA, plan(50, 150, 10, 90, true, NOW))).peer);
    }

    // ── No plan ──

    @Test
    public void withoutPlansTheBestBatteryWins() {
        PickResult r = pick(live(FLIP, noPlan(55, false)), live(ULTRA, noPlan(91, false)));
        assertSame(ULTRA, r.peer);
        assertEquals("S24 Ultra · best battery (91%)", r.reason);
    }

    @Test
    public void bestBatteryIsOnlyClaimedWhenTrue() {
        PickResult r = pick(live(FLIP, noPlan(90, true)), live(ULTRA, noPlan(91, false)));
        assertSame(FLIP, r.peer);
        assertEquals("Z Flip5 · 90% battery", r.reason);
    }

    @Test
    public void manualSyncNumbersEarnNoHeadroom() {
        HotspotProtocol.HostStatus unverified = new HotspotProtocol.HostStatus(
                "", true, false, 140, 150, 5, 80, false, NOW);
        assertSame(ULTRA, pick(live(FLIP, unverified),
                live(ULTRA, plan(40, 150, 20, 80, false, NOW))).peer);
        assertEquals("Z Flip5 · 140 GB at last sync · 80%", pick(live(FLIP, unverified)).reason);
    }

    // ── Single phone and ties ──

    @Test
    public void singlePhoneIsAlwaysPicked() {
        PickResult never = pick(offline(FLIP, null));
        assertSame(FLIP, never.peer);
        assertFalse(never.live);
        assertEquals("Z Flip5 · not seen yet", never.reason);

        PickResult drained = pick(live(FLIP, plan(0, 150, 10, 3, false, NOW)));
        assertSame(FLIP, drained.peer);
        assertEquals("Z Flip5 · 0.0 GB left · 3%", drained.reason);

        assertEquals("Z Flip5 · 91% battery", pick(live(FLIP, noPlan(91, false))).reason);
        assertEquals("Z Flip5 · nearby", pick(live(FLIP, noPlan(-1, false))).reason);
    }

    @Test
    public void equalPhonesKeepListOrder() {
        Candidate a = live(FLIP, noPlan(80, false));
        Candidate b = live(ULTRA, noPlan(80, false));
        assertSame(FLIP, pick(a, b).peer);
        assertSame(ULTRA, pick(b, a).peer);
    }

    private static PickResult pick(Candidate... candidates) {
        return SmartHostPicker.pickBest(Arrays.asList(candidates), NOW);
    }

    private static Candidate live(HotspotPeerStore.Peer peer, HotspotProtocol.HostStatus status) {
        return new Candidate(peer, status, true);
    }

    private static Candidate offline(HotspotPeerStore.Peer peer,
                                     HotspotProtocol.HostStatus status) {
        return new Candidate(peer, status, false);
    }

    private static HotspotProtocol.HostStatus plan(double remainingGb, double totalGb, int days,
                                                   int battery, boolean charging, long updatedAt) {
        return new HotspotProtocol.HostStatus("", true, true, remainingGb, totalGb, days,
                battery, charging, updatedAt);
    }

    private static HotspotProtocol.HostStatus noPlan(int battery, boolean charging) {
        return new HotspotProtocol.HostStatus("", false, false, 0, 0, 0, battery, charging, NOW);
    }

    @Test
    public void freshBluetoothStatusGuardRejectsFutureZeroStaleAndWifiRoutes() {
        HotspotProtocol.HostStatus recent = new HotspotProtocol.HostStatus(
                "", true, true, 10, 100, 5, 80, false, NOW - 2_000L);
        assertTrue(SmartHostPicker.isFreshBluetoothStatus(
                recent, PeerRelayClient.Route.BLUETOOTH, NOW, NOW + 1_000L));
        assertFalse("LAN route is not nearby Bluetooth", SmartHostPicker.isFreshBluetoothStatus(
                recent, PeerRelayClient.Route.LAN, NOW, NOW + 1_000L));
        assertFalse("Tailscale route is not nearby Bluetooth",
                SmartHostPicker.isFreshBluetoothStatus(
                        recent, PeerRelayClient.Route.TAILSCALE, NOW, NOW + 1_000L));
        assertFalse("Zero timestamp is rejected", SmartHostPicker.isFreshBluetoothStatus(
                new HotspotProtocol.HostStatus("", true, true, 10, 100, 5, 80, false, 0L),
                PeerRelayClient.Route.BLUETOOTH, NOW, NOW));
        assertFalse("Future timestamp (backward clock jump) is rejected",
                SmartHostPicker.isFreshBluetoothStatus(
                        new HotspotProtocol.HostStatus(
                                "", true, true, 10, 100, 5, 80, false, NOW + 5_000L),
                        PeerRelayClient.Route.BLUETOOTH, NOW, NOW));
        assertFalse("Expired reading is rejected", SmartHostPicker.isFreshBluetoothStatus(
                new HotspotProtocol.HostStatus(
                        "", true, true, 10, 100, 5, 80, false, NOW - SmartHostPicker.PICK_REUSE_MS),
                PeerRelayClient.Route.BLUETOOTH, NOW, NOW));
    }
}
