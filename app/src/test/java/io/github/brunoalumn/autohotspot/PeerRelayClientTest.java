// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.brunoalumn.autohotspot.PeerRelayClient.Route;
import io.github.brunoalumn.autohotspot.PeerRelayClient.UnpairWatch;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public final class PeerRelayClientTest {
    private static final String OPPO = "AA:BB:CC:DD:EE:02";
    private static final String FLIP = "AA:BB:CC:DD:EE:03";
    private static final long T0 = 50_000_000L;

    private final FakeContext samsung = new FakeContext();
    private final UnpairWatch watch = new UnpairWatch();

    private void link(String mac) {
        WifiPeerStore.update(samsung, mac, l -> {
            l.key = WifiCrypto.encodeKey(WifiCrypto.newKey());
            l.selfMac = "AA:BB:CC:DD:EE:01";
            l.relayApproved = true;
            l.customHost = "phone.tail.ts.net";
            l.syncedAtMs = 1L;
        });
    }

    // ── Routes ──

    @Test
    public void namesEachRouteAsTheUserKnowsIt() {
        assertEquals("Bluetooth", Route.BLUETOOTH.label());
        assertEquals("Home Wi-Fi", Route.LAN.label());
        assertEquals("Tailscale", Route.TAILSCALE.label());
        assertEquals("", Route.NONE.label());
    }

    @Test
    public void onlyWifiAndTailscaleAreRemote() {
        assertTrue(Route.LAN.isWifi());
        assertTrue(Route.TAILSCALE.isWifi());
        assertFalse(Route.BLUETOOTH.isWifi());
        assertFalse(Route.NONE.isWifi());
    }

    @Test
    public void tellsTheHomeNetworkFromTailscaleByTheAddressThatAnswered() {
        for (String home : new String[] {"192.168.1.20", "10.0.0.7", "172.16.4.4"}) {
            assertEquals(home, Route.LAN, Route.ofRemoteIp(home));
        }
        for (String away : new String[] {"100.101.1.2", "fd7a:115c:a1e0::1", "203.0.113.9", "",
                null}) {
            assertEquals(String.valueOf(away), Route.TAILSCALE, Route.ofRemoteIp(away));
        }
    }

    // ── Unpairing ──

    @Test
    public void oneLookIsNeverEnoughToCallAPhoneUnpaired() {
        assertFalse(watch.confirm(OPPO, T0));
        assertFalse(watch.confirm(OPPO, T0 + 1_000L));
        assertFalse(watch.confirm(OPPO, T0 + UnpairWatch.CONFIRM_MS - 1L));
        assertTrue(watch.confirm(OPPO, T0 + UnpairWatch.CONFIRM_MS));
        // Confirmed once; a phone with that address starts over.
        assertFalse(watch.confirm(OPPO, T0 + UnpairWatch.CONFIRM_MS + 1L));
    }

    @Test
    public void seeingThePhonePairedAgainStartsOver() {
        assertFalse(watch.confirm(OPPO, T0));
        watch.paired(OPPO);
        assertFalse(watch.confirm(OPPO, T0 + UnpairWatch.CONFIRM_MS));
        assertTrue(watch.confirm(OPPO, T0 + 2 * UnpairWatch.CONFIRM_MS));
    }

    @Test
    public void bluetoothGoingOffStartsOver() {
        assertFalse(watch.confirm(OPPO, T0));
        watch.reset();
        assertFalse(watch.confirm(OPPO, T0 + UnpairWatch.CONFIRM_MS));
    }

    @Test
    public void anOldFirstLookIsNotBuiltOn() {
        assertFalse(watch.confirm(OPPO, T0));
        assertFalse(watch.confirm(OPPO, T0 + UnpairWatch.WINDOW_MS + 1L));
        assertTrue(watch.confirm(OPPO, T0 + UnpairWatch.WINDOW_MS + 1L + UnpairWatch.CONFIRM_MS));
    }

    @Test
    public void aClockThatWentBackStartsOver() {
        assertFalse(watch.confirm(OPPO, T0));
        assertFalse(watch.confirm(OPPO, T0 - 60_000L));
        assertTrue(watch.confirm(OPPO, T0 - 60_000L + UnpairWatch.CONFIRM_MS));
    }

    @Test
    public void eachPhoneIsWatchedByItself() {
        assertFalse(watch.confirm(OPPO, T0));
        assertFalse(watch.confirm(FLIP, T0 + UnpairWatch.CONFIRM_MS));
        assertTrue(watch.confirm(OPPO, T0 + UnpairWatch.CONFIRM_MS));
    }

    @Test
    public void anEmptyListOfPairingsDoesNotWipeTheKeysAtOnce() {
        link(OPPO);
        link(FLIP);
        // What Android reports for a moment while Bluetooth starts.
        assertTrue(PeerRelayClient.keepPaired(samsung, Set.of(), watch, T0));
        assertEquals(2, WifiPeerStore.peerKeys(samsung).size());
        assertTrue(WifiPeerStore.mayRelay(samsung, OPPO));
        // The pairings are back before the second look.
        assertFalse(PeerRelayClient.keepPaired(samsung, Set.of(OPPO, FLIP), watch,
                T0 + UnpairWatch.CONFIRM_MS));
        assertEquals(2, WifiPeerStore.peerKeys(samsung).size());
        assertEquals("phone.tail.ts.net", WifiPeerStore.find(samsung, OPPO).customHost);
    }

    @Test
    public void aPhoneThatStaysUnpairedLosesItsKeyOnTheSecondLook() {
        link(OPPO);
        link(FLIP);
        assertTrue(PeerRelayClient.keepPaired(samsung, Set.of(FLIP), watch, T0));
        assertNotNull(WifiPeerStore.find(samsung, OPPO));
        // Too soon to count as a second look.
        assertTrue(PeerRelayClient.keepPaired(samsung, Set.of(FLIP), watch, T0 + 2_000L));
        assertNotNull(WifiPeerStore.find(samsung, OPPO));
        assertFalse(PeerRelayClient.keepPaired(samsung, Set.of(FLIP), watch,
                T0 + UnpairWatch.CONFIRM_MS));
        assertNull(WifiPeerStore.find(samsung, OPPO));
        assertNotNull(WifiPeerStore.find(samsung, FLIP));
        assertFalse(WifiPeerStore.mayRelay(samsung, OPPO));
    }

    @Test
    public void nothingToForgetMeansNoSecondLook() {
        assertFalse(PeerRelayClient.keepPaired(samsung, Set.of(), watch, T0));
        link(OPPO);
        assertFalse(PeerRelayClient.keepPaired(samsung, Set.of(OPPO), watch, T0));
    }

    // ── Sending to every phone ──

    @Test
    public void withNobodyToTellItIsDoneAtOnceAndOnce() throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        long start = System.nanoTime();
        PeerRelayClient.forEachTarget(samsung, mac -> calls.incrementAndGet(), () -> {
            calls.addAndGet(100);
            done.countDown();
        });
        assertTrue(done.await(3, TimeUnit.SECONDS));
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
                < PeerRelayClient.PUSH_BUDGET_MS);
        assertEquals("done once, and nothing sent", 100, calls.get());
    }

    @Test
    public void tellsEveryApprovedPhoneOffTheCallersThread() throws Exception {
        link(OPPO);
        link(FLIP);
        WifiPeerStore.setRelayAllowed(samsung, FLIP, false);
        Thread caller = Thread.currentThread();
        List<String> sentTo = new CopyOnWriteArrayList<>();
        AtomicBoolean onCaller = new AtomicBoolean();
        AtomicInteger doneCalls = new AtomicInteger();
        CountDownLatch done = new CountDownLatch(1);
        PeerRelayClient.forEachTarget(samsung, mac -> {
            if (Thread.currentThread() == caller) onCaller.set(true);
            sentTo.add(mac);
        }, () -> {
            if (Thread.currentThread() == caller) onCaller.set(true);
            doneCalls.incrementAndGet();
            done.countDown();
        });
        assertTrue(done.await(3, TimeUnit.SECONDS));
        assertEquals(List.of(OPPO), sentTo);
        // A text arrives on the main thread, which must not wait for Bluetooth or the network.
        assertFalse(onCaller.get());
        Thread.sleep(50L);
        assertEquals(1, doneCalls.get());
    }

    @Test
    public void aSlowPhoneDoesNotHoldUpTheOthers() throws Exception {
        link(OPPO);
        link(FLIP);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch flipSent = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        PeerRelayClient.forEachTarget(samsung, mac -> {
            if (FLIP.equals(mac)) {
                flipSent.countDown();
                return;
            }
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, done::countDown);
        assertTrue("sent while the other phone is still busy", flipSent.await(3, TimeUnit.SECONDS));
        assertFalse("not done before every phone was told", done.await(200, TimeUnit.MILLISECONDS));
        release.countDown();
        assertTrue(done.await(3, TimeUnit.SECONDS));
    }

    @Test
    public void aPhoneAndroidNamesAsUnpairedIsForgottenAtOnce() {
        link(OPPO);
        link(FLIP);
        PeerRelayClient.forgetNow(samsung, OPPO.toLowerCase());
        assertNull(WifiPeerStore.find(samsung, OPPO));
        assertNotNull(WifiPeerStore.find(samsung, FLIP));
    }
}
