// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.github.brunoalumn.autohotspot.PeerCardState.Line;
import io.github.brunoalumn.autohotspot.PeerCardState.Phase;
import io.github.brunoalumn.autohotspot.SessionUsageTracker.SessionStats;
import io.github.brunoalumn.autohotspot.WifiJoinMonitor.State;
import java.util.List;
import org.junit.Test;

public final class PeerCardStateTest {
    private static final long NOW = 1_700_000_000_000L;
    private static final long MIN = 60_000L;
    private static final long MB = SessionUsageTracker.BYTES_PER_MB;

    private final PeerUiModel.Input in = new PeerUiModel.Input();
    private SessionStats session;
    private boolean onWifi;
    private State join = State.IDLE;
    private long timerMs;
    private boolean dismissed;

    public PeerCardStateTest() {
        in.address = "AA";
        in.name = "Galaxy S24";
    }

    // ── Phases ──

    @Test
    public void idleHidesTheLineAndOffersConnect() {
        PeerCardState s = state();
        assertEquals(Phase.IDLE, s.phase);
        assertEquals(Line.NONE, s.line);
        assertButtons(s, true, false);
        assertFalse(s.inUse());
    }

    @Test
    public void busyBeatsEverythingAndHidesTheLine() {
        woken();
        joinedSession(false);
        in.message = "Couldn't reach it";
        in.messageIsError = true;
        in.busyCommand = HotspotProtocol.CMD_OFF;
        PeerCardState s = state();
        assertEquals(Phase.BUSY, s.phase);
        assertEquals(Line.NONE, s.line);
        assertEquals("", s.timerLabel);
        assertFalse(s.showMeteredNudge);
        assertButtons(s, true, false);
    }

    @Test
    public void wakingOffersConnectAgainAndTurnOff() {
        woken();
        PeerCardState s = state();
        assertEquals(Phase.WAKING, s.phase);
        assertButtons(s, true, true);
        assertTrue(s.inUse());
    }

    @Test
    public void joiningAfterAWakeIsActive() {
        woken();
        joinedSession(false);
        PeerCardState s = state();
        assertEquals(Phase.ACTIVE, s.phase);
        assertButtons(s, false, true);
        assertTrue(s.inUse());
    }

    @Test
    public void wifiThatWasThereBeforeTheWakeIsNotActiveYet() {
        woken();
        session = stats(false, false);
        onWifi = true;
        for (State j : new State[] {State.IDLE, State.WAITING_FOR_WIFI, State.STILL_TRYING, State.TIMED_OUT}) {
            join = j;
            assertEquals(Phase.WAKING, state().phase);
        }
    }

    @Test
    public void sessionOnWifiIsActiveOnceTheWakeWindowIsOver() {
        in.lastWakeMs = NOW - PeerUiModel.WAKE_WINDOW_MS;
        session = stats(false, false);
        onWifi = true;
        assertEquals(Phase.ACTIVE, state().phase);
    }

    @Test
    public void activeNeedsBothASessionAndWifi() {
        join = State.JOINED_WIFI;
        session = stats(false, false);
        assertEquals(Phase.IDLE, state().phase);
        session = null;
        onWifi = true;
        assertEquals(Phase.IDLE, state().phase);
        woken();
        assertEquals(Phase.WAKING, state().phase);
    }

    // ── The one live line ──

    @Test
    public void joinProgressHasNoWifiShortcut() {
        woken();
        join = State.WAITING_FOR_WIFI;
        PeerCardState s = state();
        assertEquals(Line.INFO, s.line);
        assertEquals("Hotspot starting…", s.lineText);
        assertFalse(s.showOpenWifi);
        join = State.STILL_TRYING;
        assertEquals("Still connecting to Wi-Fi…", state().lineText);
    }

    @Test
    public void timedOutJoinOffersWifi() {
        woken();
        join = State.TIMED_OUT;
        PeerCardState s = state();
        assertEquals("Wake sent. Open Wi-Fi to join.", s.lineText);
        assertTrue(s.showOpenWifi);
        assertEquals("", s.timerLabel);
    }

    @Test
    public void wakeWithNothingWatchingItOffersWifiToo() {
        woken();
        assertTrue(state().showOpenWifi);
    }

    @Test
    public void leavingTheJoinedWifiOffersItAgain() {
        woken();
        joinedSession(false);
        onWifi = false;
        PeerCardState s = state();
        assertEquals(Phase.WAKING, s.phase);
        assertTrue(s.showOpenWifi);
    }

    @Test
    public void joinedWithoutAMeasurableSessionSaysSo() {
        woken();
        join = State.JOINED_WIFI;
        onWifi = true;
        PeerCardState s = state();
        assertEquals("Connected on Wi-Fi", s.lineText);
        assertFalse(s.showOpenWifi);
    }

    @Test
    public void sessionShowsUsageAndNeverNamesAPhoneAsConnected() {
        joinedSession(false);
        PeerCardState s = state();
        assertEquals(Line.SESSION, s.line);
        assertEquals("312 MB · 24m", s.lineText);
        assertEquals("312 MB used by this phone since waking, 24 minutes", s.lineDescription);
        assertFalse(s.lineDescription.contains(in.name));
        assertFalse(s.heavyUse);

        session = new SessionStats(512L * 1024L, 20_000L, false, false);
        s = state();
        assertEquals("<1 MB · <1m", s.lineText);
        assertEquals("less than 1 MB used by this phone since waking, less than a minute",
                s.lineDescription);
    }

    @Test
    public void errorBeatsInfoBeatsSession() {
        joinedSession(true);
        in.message = "Connected on Wi-Fi";
        PeerCardState s = state();
        assertEquals(Line.INFO, s.line);
        assertEquals("Connected on Wi-Fi", s.lineText);
        assertFalse(s.heavyUse);

        in.message = "Couldn't reach Galaxy S24";
        in.messageIsError = true;
        s = state();
        assertEquals(Line.ERROR, s.line);
        assertEquals("", s.timerLabel);
        assertEquals(Phase.ACTIVE, s.phase);
    }

    @Test
    public void errorReplacesTheWifiShortcutWhileWaking() {
        woken();
        join = State.TIMED_OUT;
        in.message = "Couldn't reach Galaxy S24";
        in.messageIsError = true;
        PeerCardState s = state();
        assertEquals(Line.ERROR, s.line);
        assertFalse(s.showOpenWifi);
    }

    @Test
    public void failedConnectShowsItsErrorWhileIdle() {
        in.message = "Couldn't reach Galaxy S24";
        in.messageIsError = true;
        PeerCardState s = state();
        assertEquals(Phase.IDLE, s.phase);
        assertEquals(Line.ERROR, s.line);
    }

    @Test
    public void heavyUseOnlyColoursTheSession() {
        joinedSession(true);
        assertTrue(state().heavyUse);
    }

    // ── Timer ──

    @Test
    public void timerPillShowsTheCountdownOnceSet() {
        joinedSession(false);
        PeerCardState s = state();
        assertEquals("Timer", s.timerLabel);
        assertEquals("Set a turn-off timer", s.timerDescription);
        assertFalse(s.timerActive);
        timerMs = 45L * MIN;
        s = state();
        assertEquals("Off in 45m", s.timerLabel);
        assertEquals("Turn-off timer. Off in 45 minutes", s.timerDescription);
        assertTrue(s.timerActive);
    }

    @Test
    public void timerPillIsOnlyForPhonesInUse() {
        timerMs = 45L * MIN;
        assertEquals("", state().timerLabel);
    }

    // ── Metered nudge ──

    @Test
    public void meteredNudgeReturnsAfterDismissalOnlyForHeavyUse() {
        assertFalse(PeerCardState.showMeteredNudge(false, true, false));
        assertTrue(PeerCardState.showMeteredNudge(true, false, false));
        assertFalse(PeerCardState.showMeteredNudge(true, false, true));
        assertTrue(PeerCardState.showMeteredNudge(true, true, true));
    }

    @Test
    public void meteredNudgeNeedsAnActiveSession() {
        woken();
        session = stats(false, true);
        onWifi = true;
        assertFalse(state().showMeteredNudge);
        join = State.JOINED_WIFI;
        PeerCardState s = state();
        assertTrue(s.showMeteredNudge);
        assertTrue(s.meteredDismissible);
        dismissed = true;
        assertFalse(state().showMeteredNudge);
    }

    // ── Model additions ──

    @Test
    public void presenceIgnoresTheWake() {
        woken();
        in.status = new HotspotProtocol.HostStatus("S24", false, false, 0, 0, 0, 80, false,
                NOW - 1_000L, 28, "LTE", 3);
        in.reachable = true;
        PeerUiModel m = model();
        assertEquals("Live", m.presenceText);
        assertEquals("Wake sent · 2m ago", m.statusText);
        assertEquals("LTE", m.netType);
        assertEquals(3, m.signalBars);
        in.reachable = false;
        m = model();
        assertEquals("Last seen just now", m.presenceText);
        assertEquals("", m.netType);
        assertEquals(-1, m.signalBars);
    }

    // ── Helpers ──

    private void woken() {
        in.lastWakeMs = NOW - 2L * MIN;
    }

    private void joinedSession(boolean heavy) {
        session = stats(heavy, false);
        onWifi = true;
        join = State.JOINED_WIFI;
    }

    private static SessionStats stats(boolean heavy, boolean unmetered) {
        return new SessionStats(312L * MB, 24L * MIN, unmetered, heavy);
    }

    private PeerUiModel model() {
        return PeerUiModel.build(List.of(in), NOW).get(0);
    }

    private PeerCardState state() {
        return PeerCardState.of(model(), session, onWifi, join, timerMs, dismissed);
    }

    private static void assertButtons(PeerCardState s, boolean connect, boolean turnOff) {
        assertEquals(connect, s.showConnect);
        assertEquals(turnOff, s.showTurnOff);
    }
}
