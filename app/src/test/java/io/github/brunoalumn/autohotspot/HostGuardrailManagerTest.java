// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;

public final class HostGuardrailManagerTest {
    private static final HotspotPeerStore.Peer FLIP = peer("Z Flip5", "AA:00:00:00:00:01");
    private static final HotspotPeerStore.Peer ULTRA = peer("S24 Ultra", "AA:00:00:00:00:02");
    private static final HotspotPeerStore.Peer SPARE = peer("Spare", "AA:00:00:00:00:03");
    private static final List<HotspotPeerStore.Peer> PEERS = Arrays.asList(FLIP, ULTRA, SPARE);

    // ── Sender: battery ──

    @Test
    public void lowBatteryBlocksWithReason() {
        assertBlocked("LOW_BATTERY:12%", check(plan(50, 12, false)));
    }

    @Test
    public void chargingBypassesOnlyTheBatteryGuard() {
        assertAllowed(check(plan(50, 12, true)));
        assertBlocked("LOW_DATA:0.4GB", check(plan(0.4, 12, true)));
    }

    @Test
    public void batteryAtTheLimitOrUnknownIsAllowed() {
        assertAllowed(check(plan(50, 15, false)));
        assertBlocked("LOW_BATTERY:14%", check(plan(50, 14, false)));
        assertBlocked("LOW_BATTERY:0%", check(plan(50, 0, false)));
        assertAllowed(check(plan(50, -1, false)));
    }

    // ── Sender: data ──

    @Test
    public void lowDataBlocksWithReason() {
        assertBlocked("LOW_DATA:0.4GB", check(plan(0.4, 80, false)));
        assertBlocked("LOW_DATA:0.9GB", check(plan(0.96, 80, false)));
        assertAllowed(check(plan(1.0, 80, false)));
    }

    @Test
    public void untrackedDataNeverBlocks() {
        assertAllowed(check(noPlan(80, false)));
        assertAllowed(check(new HotspotProtocol.HostStatus(
                "h", true, false, 0.0, 100, 10, 80, false, 0L)));
        assertAllowed(check(null));
    }

    @Test
    public void disabledGuardsDoNotBlock() {
        HotspotProtocol.HostStatus low = plan(0.4, 5, false);
        assertAllowed(HostGuardrailManager.checkSenderGuardrail(low, false, 15, false, 1.0));
        assertBlocked("LOW_DATA:0.4GB",
                HostGuardrailManager.checkSenderGuardrail(low, false, 15, true, 1.0));
        assertBlocked("LOW_BATTERY:5%",
                HostGuardrailManager.checkSenderGuardrail(low, true, 15, false, 1.0));
    }

    @Test
    public void blockedRepliesAreReadable() {
        assertEquals("Z Flip5 kept its hotspot off: battery is at 12%.",
                HostGuardrailManager.describeBlockedReply("Z Flip5", "ERR:LOW_BATTERY:12%"));
        assertEquals("Z Flip5 kept its hotspot off: only 0.4 GB left.",
                HostGuardrailManager.describeBlockedReply("Z Flip5", "ERR:LOW_DATA:0.4GB\n"));
        assertNull(HostGuardrailManager.describeBlockedReply("Z Flip5", "ERR:UNKNOWN_COMMAND"));
        assertNull(HostGuardrailManager.describeBlockedReply("Z Flip5", null));
    }

    // ── Receiver ──

    @Test
    public void healthyOrChargingActivePhoneNeedsNoSwitch() {
        assertNull(suggest(plan(50, 80, false), plan(90, 90, false), null));
        assertNull(suggest(plan(50, 5, true), plan(90, 90, false), null));
        assertNull(suggest(null, plan(90, 90, false), null));
    }

    @Test
    public void lowBatterySuggestsThePhoneWithMostData() {
        HostGuardrailManager.SwitchSuggestion s =
                suggest(plan(50, 12, false), plan(20, 60, false), plan(30, 40, false));
        assertNotNull(s);
        assertSame(FLIP, s.activePeer);
        assertSame(SPARE, s.targetPeer);
        assertEquals("Z Flip5 is at 12% battery", s.title);
        assertEquals("Spare has 30.0 GB left and 40% battery.", s.body);
    }

    @Test
    public void lowDataSuggestsOnlyAPhoneKnownToHaveMore() {
        HostGuardrailManager.SwitchSuggestion s =
                suggest(plan(0.4, 80, false), noPlan(100, false), plan(5, 50, false));
        assertNotNull(s);
        assertSame(SPARE, s.targetPeer);
        assertEquals("Z Flip5 has 0.4 GB left", s.title);
        assertNull(suggest(plan(0.4, 80, false), noPlan(100, false), plan(0.9, 90, false)));
    }

    @Test
    public void targetNeedsHealthyBatteryOrACharger() {
        HotspotProtocol.HostStatus active = plan(50, 12, false);
        assertNull(suggest(active, plan(90, 24, false), null));
        assertNull(suggest(active, plan(90, -1, false), null));
        assertNotNull(suggest(active, plan(90, 25, false), null));
        HostGuardrailManager.SwitchSuggestion s = suggest(active, plan(90, 10, true), null);
        assertNotNull(s);
        assertEquals("S24 Ultra has 90.0 GB left and 10% battery (charging).", s.body);
    }

    @Test
    public void targetBelowAHigherBatteryLimitIsSkipped() {
        Map<String, HotspotProtocol.HostStatus> statuses = new HashMap<>();
        statuses.put(ULTRA.btAddress, plan(90, 35, false));
        assertNull(HostGuardrailManager.evaluateSwitchSuggestion(
                FLIP, plan(50, 30, false), PEERS, statuses, 40, 1.0));
    }

    @Test
    public void untrackedPhoneCanReplaceALowBatteryButRanksLast() {
        HotspotProtocol.HostStatus active = plan(50, 12, false);
        HostGuardrailManager.SwitchSuggestion s = suggest(active, noPlan(90, false), null);
        assertNotNull(s);
        assertEquals("S24 Ultra has 90% battery.", s.body);
        s = suggest(active, noPlan(90, false), plan(2, 30, false));
        assertSame(SPARE, s.targetPeer);
        assertEquals("S24 Ultra is charging.", suggest(active, noPlan(-1, true), null).body);
    }

    @Test
    public void noOtherPhoneMeansNoSuggestion() {
        assertNull(suggest(plan(50, 5, false), null, null));
    }

    @Test
    public void neverSuggestsAnExhaustedSimEvenWhenDataGuardIsOff() {
        Map<String, HotspotProtocol.HostStatus> statuses = new HashMap<>();
        statuses.put(FLIP.btAddress, plan(50, 12, false));
        statuses.put(ULTRA.btAddress, plan(0.0, 90, false));
        assertNull(HostGuardrailManager.evaluateSwitchSuggestion(
                FLIP, statuses.get(FLIP.btAddress), PEERS, statuses, 15, 0.0));
    }

    // ── Fixtures ──

    private static HostGuardrailManager.SwitchSuggestion suggest(
            HotspotProtocol.HostStatus flip, HotspotProtocol.HostStatus ultra,
            HotspotProtocol.HostStatus spare) {
        Map<String, HotspotProtocol.HostStatus> statuses = new HashMap<>();
        statuses.put(FLIP.btAddress, flip);
        statuses.put(ULTRA.btAddress, ultra);
        statuses.put(SPARE.btAddress, spare);
        return HostGuardrailManager.evaluateSwitchSuggestion(FLIP, flip, PEERS, statuses, 15, 1.0);
    }

    private static HostGuardrailManager.GuardResult check(HotspotProtocol.HostStatus status) {
        return HostGuardrailManager.checkSenderGuardrail(status, true, 15, true, 1.0);
    }

    private static void assertBlocked(String reason, HostGuardrailManager.GuardResult result) {
        assertTrue(result.blocked);
        assertEquals(reason, result.reason);
    }

    private static void assertAllowed(HostGuardrailManager.GuardResult result) {
        assertFalse(result.blocked);
        assertEquals("", result.reason);
    }

    private static HotspotPeerStore.Peer peer(String name, String address) {
        return new HotspotPeerStore.Peer(name, address, "", "");
    }

    private static HotspotProtocol.HostStatus plan(double gb, int battery, boolean charging) {
        return new HotspotProtocol.HostStatus("h", true, true, gb, 100, 10, battery, charging, 0L);
    }

    private static HotspotProtocol.HostStatus noPlan(int battery, boolean charging) {
        return new HotspotProtocol.HostStatus("h", false, false, 0, 0, 0, battery, charging, 0L);
    }
}
