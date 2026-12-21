// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;

import io.github.brunoalumn.autohotspot.WifiJoinMonitor.State;
import io.github.brunoalumn.autohotspot.WifiJoinMonitor.Watch;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

public final class WifiJoinMonitorTest {
    private static final String PEER = "AA:BB:CC:DD:EE:FF";
    private static final String CAFE = "cafe";
    private static final String HOTSPOT = "hotspot";

    private final List<String> events = new ArrayList<>();
    private int releases;

    // ── evaluateTransition ──

    @Test
    public void statesSwitchExactlyAtTheThresholds() {
        assertEquals(State.WAITING_FOR_WIFI, waiting(0));
        assertEquals(State.WAITING_FOR_WIFI, waiting(4_999));
        assertEquals(State.STILL_TRYING, waiting(5_000));
        assertEquals(State.STILL_TRYING, waiting(19_999));
        assertEquals(State.TIMED_OUT, waiting(20_000));
        assertEquals(State.TIMED_OUT, waiting(60_000));
    }

    @Test
    public void newValidatedWifiJoinsAtAnyTime() {
        for (long ms : new long[] {0, 5_000, 20_000}) {
            assertEquals(State.JOINED_WIFI,
                    WifiJoinMonitor.evaluateTransition(false, false, true, ms));
            assertEquals(State.JOINED_WIFI,
                    WifiJoinMonitor.evaluateTransition(true, false, true, ms));
        }
    }

    @Test
    public void priorWifiNeverCountsAsJoined() {
        assertEquals(State.WAITING_FOR_WIFI,
                WifiJoinMonitor.evaluateTransition(true, true, true, 0));
        assertEquals(State.STILL_TRYING,
                WifiJoinMonitor.evaluateTransition(true, true, true, 5_000));
        assertEquals(State.TIMED_OUT,
                WifiJoinMonitor.evaluateTransition(true, true, true, 20_000));
    }

    @Test
    public void unvalidatedNewWifiKeepsWaiting() {
        assertEquals(State.WAITING_FOR_WIFI,
                WifiJoinMonitor.evaluateTransition(true, false, false, 1_000));
        assertEquals(State.STILL_TRYING,
                WifiJoinMonitor.evaluateTransition(false, false, false, 6_000));
    }

    @Test
    public void labelsMatchTheCopy() {
        assertEquals("", State.IDLE.label);
        assertEquals("Hotspot starting…", State.WAITING_FOR_WIFI.label);
        assertEquals("Still connecting to Wi-Fi…", State.STILL_TRYING.label);
        assertEquals("Connected on Wi-Fi", State.JOINED_WIFI.label);
        assertEquals("Wake sent · Wi-Fi hasn't joined yet", State.TIMED_OUT.label);
    }

    // ── A whole watch ──

    @Test
    public void newWifiJoinsOnceItValidatesAndReleasesOnce() {
        Watch w = begin(Collections.emptyList());
        w.onWifi(HOTSPOT, false, 2_000);
        w.onWifi(HOTSPOT, true, 3_000);
        w.onWifi(HOTSPOT, true, 3_100);
        w.onElapsed(5_000);
        w.onElapsed(20_000);
        assertEvents(State.WAITING_FOR_WIFI, State.JOINED_WIFI);
        assertEquals(1, releases);
    }

    @Test
    public void silentWatchReportsEachStepOnceThenTimesOut() {
        Watch w = begin(Collections.emptyList());
        w.onElapsed(5_000);
        // A network event whose clock reads slightly earlier must not step back.
        w.onWifi(HOTSPOT, false, 4_999);
        w.onElapsed(20_000);
        w.onWifi(HOTSPOT, true, 21_000);
        assertEvents(State.WAITING_FOR_WIFI, State.STILL_TRYING, State.TIMED_OUT);
        assertEquals(1, releases);
    }

    @Test
    public void priorWifiIsIgnoredUntilThePhoneSwitches() {
        Watch w = begin(Collections.singletonList(CAFE));
        w.onWifi(CAFE, true, 10);
        w.onElapsed(5_000);
        w.onWifi(CAFE, true, 6_000);
        assertEvents(State.WAITING_FOR_WIFI, State.STILL_TRYING);
        w.onWifi(HOTSPOT, true, 7_000);
        assertEvents(State.WAITING_FOR_WIFI, State.STILL_TRYING, State.JOINED_WIFI);
    }

    @Test
    public void everyPriorWifiIsIgnored() {
        Watch w = begin(Arrays.asList(CAFE, "second"));
        w.onLost(CAFE);
        w.onWifi("second", true, 1_000);
        assertEvents(State.WAITING_FOR_WIFI);
    }

    @Test
    public void wifiRejoinedAfterALossCounts() {
        Watch w = begin(Collections.singletonList(CAFE));
        w.onLost(CAFE);
        assertEvents(State.WAITING_FOR_WIFI);
        w.onWifi(CAFE, true, 3_000);
        assertEvents(State.WAITING_FOR_WIFI, State.JOINED_WIFI);
    }

    // ── Cancel ──

    @Test
    public void cancelSilencesLateEventsAndReleasesOnce() {
        Watch w = begin(Collections.emptyList());
        w.cancel();
        w.cancel();
        w.onWifi(HOTSPOT, true, 1_000);
        w.onElapsed(20_000);
        assertEvents(State.WAITING_FOR_WIFI);
        assertEquals(State.IDLE, w.state());
        assertEquals(1, releases);
    }

    @Test
    public void cancelAfterTheEndDoesNothing() {
        Watch w = begin(Collections.emptyList());
        w.onWifi(HOTSPOT, true, 1_000);
        w.cancel();
        assertEquals(State.JOINED_WIFI, w.state());
        assertEquals(1, releases);
    }

    @Test
    public void listenerMayCancelFromItsOwnCallback() {
        Watch[] holder = new Watch[1];
        holder[0] = new Watch(PEER, Collections.emptyList(), (peer, state, label) -> {
            events.add(peer + "|" + state + "|" + label);
            holder[0].cancel();
        }, () -> releases++);
        holder[0].begin();
        holder[0].onElapsed(5_000);
        assertEvents(State.WAITING_FOR_WIFI);
        assertEquals(1, releases);
    }

    @Test
    public void cancelWhenIdleIsSafe() {
        WifiJoinMonitor.cancel();
        WifiJoinMonitor.cancel();
    }

    private static State waiting(long elapsedMs) {
        return WifiJoinMonitor.evaluateTransition(false, false, false, elapsedMs);
    }

    private Watch begin(Collection<String> priorWifi) {
        Watch w = new Watch(PEER, priorWifi,
                (peer, state, label) -> events.add(peer + "|" + state + "|" + label),
                () -> releases++);
        w.begin();
        return w;
    }

    private void assertEvents(State... expected) {
        List<String> want = new ArrayList<>();
        for (State s : expected) want.add(PEER + "|" + s + "|" + s.label);
        assertEquals(want, events);
    }
}
