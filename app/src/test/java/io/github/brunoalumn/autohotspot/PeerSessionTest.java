// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import io.github.brunoalumn.autohotspot.WifiJoinMonitor.State;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.junit.After;
import org.junit.Test;

/** The state a wake leaves behind, and that turning a phone off clears all of it, for it alone. */
public final class PeerSessionTest {
    private static final String A = "AA:BB:CC:DD:EE:01";
    private static final String B = "AA:BB:CC:DD:EE:02";

    private final Map<String, FakePrefs> files = new HashMap<>();
    private final Context context = new ContextWrapper(null) {
        @Override
        public SharedPreferences getSharedPreferences(String name, int mode) {
            return files.computeIfAbsent(name, n -> new FakePrefs());
        }
    };

    @After
    public void resetJoin() {
        PeerSession.setJoinState("", State.IDLE);
    }

    @Test
    public void joinStateBelongsToOnePhone() {
        PeerSession.setJoinState(A, State.WAITING_FOR_WIFI);
        assertTrue(PeerSession.isJoining(A));
        assertTrue(PeerSession.isJoining(A.toLowerCase()));
        assertFalse(PeerSession.isJoined(A));
        assertFalse(PeerSession.isJoining(B));

        PeerSession.setJoinState(A, State.JOINED_WIFI);
        assertFalse(PeerSession.isJoining(A));
        assertTrue(PeerSession.isJoined(A));

        PeerSession.setJoinState(B, State.STILL_TRYING);
        assertEquals(State.IDLE, PeerSession.getJoinState(A));
        assertTrue(PeerSession.isJoining(B));

        PeerSession.setJoinState(B, State.TIMED_OUT);
        assertFalse(PeerSession.isJoining(B));
        assertFalse(PeerSession.isJoined(B));
    }

    @Test
    public void turningOffClearsTheWholeWake() {
        wake(A);
        PeerSession.clearWakeState(context, A.toLowerCase());
        assertEquals(State.IDLE, PeerSession.getJoinState(A));
        assertEquals(0L, UiPrefs.activeWakeMs(context, A, System.currentTimeMillis()));
        assertTrue(files.get("autohotspot_session").values.isEmpty());
        assertTrue(files.get("autohotspot_sleep_timer").values.isEmpty());
    }

    @Test
    public void turningOffAnotherPhoneKeepsThisOne() {
        // Switching phones wakes the new one first, then turns the old one off.
        wake(A);
        PeerSession.clearWakeState(context, B);
        assertTrue(PeerSession.isJoined(A));
        assertTrue(UiPrefs.activeWakeMs(context, A, System.currentTimeMillis()) > 0L);
        assertEquals(A, files.get("autohotspot_session").values.get("peerAddress"));
        assertTrue(HotspotSleepTimer.getActiveTimerForPeer(
                context, A, System.currentTimeMillis()) > 0L);
    }

    @Test
    public void newFlagsDefaultToOffAndKeepExistingOnes() {
        UiPrefs.setRoutineVerified(context, true);
        assertFalse(UiPrefs.isSetupDone(context));
        assertFalse(UiPrefs.isPlanSetupSkipped(context));
        assertFalse(UiPrefs.isTileTipDismissed(context));
        UiPrefs.setSetupDone(context, true);
        UiPrefs.setPlanSetupSkipped(context, true);
        UiPrefs.setTileTipDismissed(context, true);
        assertTrue(UiPrefs.isSetupDone(context));
        assertTrue(UiPrefs.isPlanSetupSkipped(context));
        assertTrue(UiPrefs.isTileTipDismissed(context));
        assertTrue(UiPrefs.isRoutineVerified(context));
    }

    @Test
    public void meteredNudgeIsDismissedPerPhone() {
        UiPrefs.setMeteredNudgeDismissed(context, A.toLowerCase(), true);
        assertTrue(UiPrefs.isMeteredNudgeDismissed(context, A));
        assertFalse(UiPrefs.isMeteredNudgeDismissed(context, B));
        assertTrue(files.get("autohotspot_ui").contains("metered_nudge_dismissed_" + A));
        UiPrefs.setMeteredNudgeDismissed(context, A, false);
        assertFalse(UiPrefs.isMeteredNudgeDismissed(context, A));
    }

    private void wake(String address) {
        long now = System.currentTimeMillis();
        UiPrefs.recordWake(context, address, now);
        context.getSharedPreferences("autohotspot_session", 0).edit()
                .putString("peerAddress", address).putLong("startTimeMs", now).apply();
        context.getSharedPreferences("autohotspot_sleep_timer", 0).edit()
                .putString("peerAddress", address).putLong("fireAtMs", now + 60_000L).apply();
        PeerSession.setJoinState(address, State.JOINED_WIFI);
    }

    private static final class FakePrefs implements SharedPreferences, SharedPreferences.Editor {
        final Map<String, Object> values = new HashMap<>();

        @SuppressWarnings("unchecked")
        private <T> T get(String key, T fallback) {
            return values.containsKey(key) ? (T) values.get(key) : fallback;
        }

        private Editor put(String key, Object value) {
            values.put(key, value);
            return this;
        }

        @Override public Map<String, ?> getAll() { return values; }
        @Override public String getString(String k, String d) { return get(k, d); }
        @Override public Set<String> getStringSet(String k, Set<String> d) { return get(k, d); }
        @Override public int getInt(String k, int d) { return get(k, d); }
        @Override public long getLong(String k, long d) { return get(k, d); }
        @Override public float getFloat(String k, float d) { return get(k, d); }
        @Override public boolean getBoolean(String k, boolean d) { return get(k, d); }
        @Override public boolean contains(String k) { return values.containsKey(k); }
        @Override public Editor edit() { return this; }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
        @Override public Editor putString(String k, String v) { return put(k, v); }
        @Override public Editor putStringSet(String k, Set<String> v) { return put(k, v); }
        @Override public Editor putInt(String k, int v) { return put(k, v); }
        @Override public Editor putLong(String k, long v) { return put(k, v); }
        @Override public Editor putFloat(String k, float v) { return put(k, v); }
        @Override public Editor putBoolean(String k, boolean v) { return put(k, v); }
        @Override public Editor remove(String k) { values.remove(k); return this; }
        @Override public Editor clear() { values.clear(); return this; }
        @Override public boolean commit() { return true; }
        @Override public void apply() {}
    }
}
