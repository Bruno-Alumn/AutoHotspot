// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.junit.Test;

public final class PeerUiModelTest {
    private static final long NOW = 1_800_000_000_000L;
    private static final long MIN = 60_000L;
    private static final long DAY = DataPlanTracker.DAY_MS;

    // ── Data thresholds ──

    @Test
    public void dataToneSwitchesExactlyAtTheThresholds() {
        assertEquals(PeerUiModel.Tone.CRITICAL, PeerUiModel.dataTone(0.99, 3));
        assertEquals(PeerUiModel.Tone.NORMAL, PeerUiModel.dataTone(1.0, 3));
        assertEquals(PeerUiModel.Tone.CRITICAL, PeerUiModel.dataTone(7.9, 100));
        assertEquals(PeerUiModel.Tone.LOW, PeerUiModel.dataTone(8.0, 100));
        assertEquals(PeerUiModel.Tone.LOW, PeerUiModel.dataTone(21.9, 100));
        assertEquals(PeerUiModel.Tone.NORMAL, PeerUiModel.dataTone(22.0, 100));
        assertEquals(PeerUiModel.Tone.CRITICAL, PeerUiModel.dataTone(0, 0));
    }

    @Test
    public void lowDataGetsAChipAndHealthyCachedDataGoesNeutral() {
        assertEquals("Almost out", model(live(5, 100, 9)).chipText);
        assertEquals("Low", model(live(15, 100, 9)).chipText);
        PeerUiModel healthy = model(live(64.2, 150, 17));
        assertEquals("", healthy.chipText);
        assertEquals(PeerUiModel.Tone.NORMAL, healthy.tone);

        PeerUiModel.Input cached = live(64.2, 150, 17);
        cached.reachable = false;
        assertEquals(PeerUiModel.Tone.NEUTRAL, model(cached).tone);
        PeerUiModel.Input cachedLow = live(15, 100, 9);
        cachedLow.reachable = false;
        assertEquals(PeerUiModel.Tone.LOW, model(cachedLow).tone);
    }

    @Test
    public void missingUsageAccessIsNeverPresentedAsLiveData() {
        PeerUiModel.Input in = input();
        in.reachable = true;
        in.status = status(false, 2, 150, 17, NOW);
        PeerUiModel m = model(in);
        assertEquals("GB at last sync", m.gbLabel);
        assertEquals(PeerUiModel.Tone.NEUTRAL, m.tone);
        assertEquals("", m.chipText);
        assertEquals(-1f, m.paceFraction, 0f);
        assertEquals("Synced 2.0 GB", m.compactDetail());
        assertEquals("81% · at last sync", m.shortMeta());
        assertTrue(m.gaugeDescription.endsWith("at last sync"));
    }

    // ── Live, cached, renewed ──

    @Test
    public void liveTurnsIntoLastSeenAfterTwoMinutes() {
        PeerUiModel.Input in = live(64.2, 150, 17);
        assertEquals(PeerUiModel.Connection.LIVE, model(in, NOW + 2 * MIN - 1).connection);
        assertEquals("Live", model(in, NOW + 2 * MIN - 1).statusText);
        PeerUiModel stale = model(in, NOW + 2 * MIN);
        assertEquals(PeerUiModel.Connection.CACHED, stale.connection);
        assertEquals("Last seen 2m ago", stale.statusText);

        in.reachable = false;
        assertEquals(PeerUiModel.Connection.CACHED, model(in, NOW).connection);
        in.checking = true;
        assertEquals("Checking…", model(in, NOW).statusText);
        assertEquals("Not seen yet", model(input()).statusText);
    }

    @Test
    public void cachedDaysCountDownThenReportTheRenewal() {
        PeerUiModel.Input in = live(64.2, 150, 3);
        in.reachable = false;
        assertEquals("3 days left", model(in, NOW + DAY - 1).daysText);
        assertEquals("2 days left", model(in, NOW + DAY).daysText);
        assertEquals("1 day left", model(in, NOW + 2 * DAY).daysText);

        PeerUiModel renewed = model(in, NOW + 3 * DAY);
        assertFalse(renewed.hasData);
        assertEquals("", renewed.gbValue);
        assertEquals("Plan renewed since last update", renewed.headline);
        assertEquals("Plan renewed", renewed.compactDetail());
        assertEquals(0, PeerUiModel.adjustedDaysLeft(in.status, NOW + 40 * DAY));
    }

    @Test
    public void paceMarkerUsesTheHostsCycleLength() {
        PeerUiModel.Input in = live(64.2, 150, 15);
        assertEquals(15 / 28f, model(in).paceFraction, 0.0001f);
        in.status = new HotspotProtocol.HostStatus(
                "", true, true, 64.2, 150, 15, 81, false, NOW, 30);
        assertEquals(0.5f, model(in).paceFraction, 0.0001f);
    }

    // ── Wake and busy ──

    @Test
    public void wakeStateExpiresAfterTenMinutes() {
        PeerUiModel.Input in = live(64.2, 150, 17);
        in.lastWakeMs = NOW;
        PeerUiModel active = model(in, NOW + 2 * MIN);
        assertTrue(active.wakeActive);
        assertEquals("Wake sent · 2m ago", active.statusText);
        assertEquals("Connect again", active.connectLabel);
        assertTrue(model(in, NOW + 10 * MIN - 1).wakeActive);

        PeerUiModel expired = model(in, NOW + 10 * MIN);
        assertFalse(expired.wakeActive);
        assertEquals("Connect", expired.connectLabel);
        assertFalse(PeerUiModel.isWakeActive(0, NOW));
        assertFalse(PeerUiModel.isWakeActive(NOW + 1, NOW));
    }

    @Test
    public void eachCommandHasItsOwnBusyLabelAndLocksEveryPhone() {
        assertEquals("Waking…", PeerUiModel.busyLabel(HotspotProtocol.CMD_ON));
        assertEquals("Turning off…", PeerUiModel.busyLabel(HotspotProtocol.CMD_OFF));
        assertEquals("Checking…", PeerUiModel.busyLabel(HotspotProtocol.CMD_PING));

        PeerUiModel.Input busy = live(64.2, 150, 17);
        busy.busyCommand = HotspotProtocol.CMD_OFF;
        busy.actionsLocked = true;
        assertEquals("Turning off…", model(busy).connectLabel);
        assertFalse(model(busy).actionsEnabled);

        PeerUiModel.Input other = live(20, 100, 5);
        other.actionsLocked = true;
        assertFalse(model(other).actionsEnabled);
        assertEquals("Connect", model(other).connectLabel);
    }

    @Test
    public void recommendsWokenThenBestLivePhone() {
        PeerUiModel.Input offline = live(140, 150, 20);
        offline.address = "OFFLINE";
        offline.reachable = false;
        PeerUiModel.Input nearlyOut = live(0.5, 150, 20);
        nearlyOut.address = "EMPTY";
        PeerUiModel.Input good = live(40, 150, 20);
        good.address = "GOOD";
        assertEquals("GOOD", PeerUiModel.recommendedAddress(
                Arrays.asList(offline, nearlyOut, good), NOW));
        assertEquals("OFFLINE", PeerUiModel.recommendedAddress(
                Collections.singletonList(offline), NOW));
        nearlyOut.lastWakeMs = NOW;
        assertEquals("EMPTY", PeerUiModel.recommendedAddress(
                Arrays.asList(offline, nearlyOut, good), NOW));
        assertEquals("", PeerUiModel.recommendedAddress(
                Collections.<PeerUiModel.Input>emptyList(), NOW));
    }

    // ── Formatting ──

    @Test
    public void formatsNumbersNamesAndCompactRows() {
        assertEquals("64.2", PeerUiModel.formatGb(64.2));
        assertEquals("99.9", PeerUiModel.formatGb(99.94));
        assertEquals("100", PeerUiModel.formatGb(99.96));
        assertEquals("150", PeerUiModel.trimZero(150));
        assertEquals("0", PeerUiModel.trimZero(0));
        assertEquals("12.25", PeerUiModel.trimZero(12.25));
        assertEquals("12.5", PeerUiModel.trimZero(12.5));
        assertEquals("64.2 of 150 gigabytes left", PeerUiModel.gaugeDescription(64.2, 150));
        assertEquals("Z Flip5", PeerUiModel.compactName("Galaxy Z Flip5"));
        assertEquals("Galaxy", PeerUiModel.compactName("Galaxy"));
        assertEquals("64.2 GB · 81%", model(live(64.2, 150, 17)).compactDetail());
        assertEquals("81% · 17d", model(live(64.2, 150, 17)).shortMeta());
        assertEquals("just now", PeerUiModel.ago(-5));
        assertEquals("3h ago", PeerUiModel.ago(200 * MIN));
        assertEquals("2d ago", PeerUiModel.ago(2 * DAY));
    }

    @Test
    public void formRulesAcceptCommaDecimalsAndRejectBadWifiDetails() {
        assertEquals(64.2, UiKit.parseDecimal(" 64,2 "), 0.0001);
        assertEquals(64.2, UiKit.parseDecimal("64.2"), 0.0001);
        assertTrue(Double.isNaN(UiKit.parseDecimal("")));
        assertTrue(Double.isNaN(UiKit.parseDecimal("1.2.3")));
        assertNull(UiKit.passwordError(""));
        assertNotNull(UiKit.passwordError("1234567"));
        assertNull(UiKit.passwordError("12345678"));
        assertNotNull(UiKit.passwordError(new String(new char[64]).replace('\0', 'x')));
        assertNull(UiKit.ssidError("12345678901234567890123456789012"));
        assertNotNull(UiKit.ssidError("ñññññññññññññññññ")); // 17 letters, 34 bytes
    }

    // ── Wire compatibility ──

    @Test
    public void cycleLengthIsOptionalOnTheWire() {
        HotspotProtocol.HostStatus old = HotspotProtocol.parseStatusResponse(
                "STATUS:{\"host\":\"S24\",\"plan\":true,\"usage\":true,\"remGb\":5,\"totGb\":10,"
                        + "\"days\":4,\"bat\":50,\"chg\":false}", NOW);
        assertNotNull(old);
        assertEquals(28, old.cycleDays);
        HotspotProtocol.HostStatus sent = new HotspotProtocol.HostStatus(
                "S24", true, true, 5, 10, 4, 50, false, NOW, 30);
        assertEquals(30, HotspotProtocol.parseStatusResponse(
                HotspotProtocol.formatStatusResponse(sent), NOW).cycleDays);
    }

    // ── DataPlanTracker.syncRemaining ──

    @Test
    public void syncRemainingMovesOnlyTheAnchor() {
        Context ctx = new FakeContext();
        DataPlanTracker.saveConfig(ctx, 150, 80, 17, 28, NOW);
        DataPlanTracker.PlanConfig before = DataPlanTracker.loadConfig(ctx);
        long renewal = DataPlanTracker.computeCycle(before, NOW).nextRenewalMs;

        long later = NOW + 5 * DAY + 7 * MIN;
        DataPlanTracker.syncRemaining(ctx, 64.2, later);
        DataPlanTracker.PlanConfig after = DataPlanTracker.loadConfig(ctx);
        assertEquals(64.2, after.anchorRemainingGb, 0.0001);
        assertEquals(later, after.anchorTimeMs);
        assertEquals(before.cycleStartMs, after.cycleStartMs);
        assertEquals(before.cycleDays, after.cycleDays);
        assertEquals(before.totalGb, after.totalGb, 0);
        assertEquals(renewal, DataPlanTracker.computeCycle(after, later).nextRenewalMs);
    }

    @Test
    public void syncRemainingSurvivesAnUnrecordedRenewal() {
        Context ctx = new FakeContext();
        DataPlanTracker.saveConfig(ctx, 150, 80, 2, 28, NOW);
        long later = NOW + 5 * DAY;
        long renewal = DataPlanTracker.computeCycle(DataPlanTracker.loadConfig(ctx), later).nextRenewalMs;
        DataPlanTracker.syncRemaining(ctx, 140, later);
        DataPlanTracker.CycleSnapshot cycle =
                DataPlanTracker.computeCycle(DataPlanTracker.loadConfig(ctx), later + DAY);
        assertEquals(140, cycle.effectiveAnchorGb, 0.0001);
        assertEquals(later, cycle.effectiveAnchorTimeMs);
        assertEquals(renewal, cycle.nextRenewalMs);
    }

    @Test
    public void changingThePlanSizeKeepsTheRenewalDate() {
        Context ctx = new FakeContext();
        DataPlanTracker.saveConfig(ctx, 150, 80, 17, 28, NOW);
        long later = NOW + DAY / 2;
        long renewal = DataPlanTracker.computeCycle(DataPlanTracker.loadConfig(ctx), later).nextRenewalMs;
        DataPlanTracker.updateKeepingRenewal(ctx, 160, 90, 30, later);
        DataPlanTracker.PlanConfig cfg = DataPlanTracker.loadConfig(ctx);
        DataPlanTracker.CycleSnapshot cycle = DataPlanTracker.computeCycle(cfg, later);
        assertEquals(renewal, cycle.nextRenewalMs);
        assertEquals(90, cycle.effectiveAnchorGb, 0.0001);
        assertEquals(160, cfg.totalGb, 0.0001);
        assertEquals(30, cfg.cycleDays);
    }

    @Test
    public void syncRemainingIgnoresAMissingPlan() {
        Context ctx = new FakeContext();
        DataPlanTracker.syncRemaining(ctx, 64.2, NOW);
        assertFalse(DataPlanTracker.loadConfig(ctx).enabled);
        assertEquals(0L, DataPlanTracker.loadConfig(ctx).anchorTimeMs);
    }

    @Test
    public void wakeAndCachedReleaseArePersisted() {
        Context ctx = new FakeContext();
        UiPrefs.recordWake(ctx, "AA:BB", NOW);
        assertEquals(NOW, UiPrefs.activeWakeMs(ctx, "aa:bb", NOW + 9 * MIN));
        assertEquals(0L, UiPrefs.activeWakeMs(ctx, "aa:bb", NOW + 10 * MIN));
        assertEquals(0L, UiPrefs.activeWakeMs(ctx, "CC:DD", NOW));
        UiPrefs.clearWake(ctx, "CC:DD");
        assertEquals(NOW, UiPrefs.activeWakeMs(ctx, "AA:BB", NOW));
        UiPrefs.clearWake(ctx, "AA:BB");
        assertEquals(0L, UiPrefs.activeWakeMs(ctx, "AA:BB", NOW));

        UiPrefs.savePendingRelease(ctx, new AppUpdater.ReleaseInfo(
                "v1.7.0", "1.7.0", "a.apk", "https://example.com/a.apk", "Notes", "https://example.com"));
        assertEquals("v1.7.0", UiPrefs.pendingRelease(ctx, "1.6.0").tagName);
        assertNull(UiPrefs.pendingRelease(ctx, "1.7.0"));
    }

    @Test
    public void saysHowAPhoneOutOfBluetoothRangeAnswers() {
        PeerUiModel.Input in = live(64.2, 150, 17);
        assertEquals("Live", model(in).presenceText);
        assertEquals("", model(in).routeChip);
        assertEquals("Live", model(in).presenceLine);
        in.route = PeerRelayClient.Route.LAN;
        assertEquals("Live", model(in).presenceText);
        assertEquals("Home Wi-Fi", model(in).routeChip);
        assertEquals("At home · Wi-Fi", model(in).presenceLine);
        assertEquals("81%", model(in).batteryText);
        assertEquals("64.2", model(in).gbValue);
        assertEquals(PeerUiModel.Connection.LIVE, model(in).connection);
        in.route = PeerRelayClient.Route.TAILSCALE;
        assertEquals("Live", model(in).presenceText);
        assertEquals("Tailscale", model(in).routeChip);
        assertEquals("Live · Tailscale", model(in).presenceLine);
        assertEquals("Live · Tailscale", model(in).statusText);
        in.reachable = false;
        assertEquals("Last seen just now", model(in).presenceText);
        assertEquals("Last seen just now", model(in).presenceLine);
    }

    @Test
    public void aNearbyPhoneGetsNoRouteChip() {
        PeerUiModel.Input in = live(64.2, 150, 17);
        for (PeerRelayClient.Route near : new PeerRelayClient.Route[] {
                PeerRelayClient.Route.BLUETOOTH, PeerRelayClient.Route.NONE}) {
            in.route = near;
            assertEquals(near.name(), "", model(in).routeChip);
            assertEquals(near.name(), "Live", model(in).statusText);
        }
    }

    @Test
    public void theRouteChipOnlyShowsWhileThePhoneAnswers() {
        PeerUiModel.Input in = live(64.2, 150, 17);
        in.route = PeerRelayClient.Route.TAILSCALE;
        in.checking = true;
        assertEquals("", model(in).routeChip);
        assertEquals("Checking…", model(in).presenceText);
        assertEquals("Checking…", model(in).presenceLine);
        in.checking = false;
        in.reachable = false;
        assertEquals("", model(in).routeChip);
        // How it was last reached says nothing about a phone that was never seen.
        PeerUiModel.Input unseen = new PeerUiModel.Input();
        unseen.address = "AA:BB";
        unseen.name = "S24";
        unseen.route = PeerRelayClient.Route.LAN;
        assertEquals("", model(unseen).routeChip);
        assertEquals("Not seen yet", model(unseen).presenceText);
    }

    @Test
    public void aBusyOrWokenPhoneKeepsItsRouteChip() {
        PeerUiModel.Input in = live(64.2, 150, 17);
        in.route = PeerRelayClient.Route.LAN;
        in.lastWakeMs = NOW - 5_000L;
        assertEquals("Home Wi-Fi", model(in).routeChip);
        assertTrue(model(in).statusText, model(in).statusText.startsWith("Wake sent"));
    }

    @Test
    public void recommendsANearbyPhoneOverABetterOneAtHome() {
        PeerUiModel.Input home = live(140, 150, 20);
        home.address = "HOME";
        home.route = PeerRelayClient.Route.TAILSCALE;
        PeerUiModel.Input near = live(5, 150, 20);
        near.address = "NEAR";
        assertEquals("NEAR", PeerUiModel.recommendedAddress(java.util.List.of(home, near), NOW));
        near.reachable = false;
        assertEquals("HOME", PeerUiModel.recommendedAddress(java.util.List.of(home, near), NOW));
    }

    // ── Helpers ──

    private static PeerUiModel.Input input() {
        PeerUiModel.Input in = new PeerUiModel.Input();
        in.address = "AA:BB";
        in.name = "Galaxy S24 Ultra";
        return in;
    }

    private static PeerUiModel.Input live(double remaining, double total, int days) {
        PeerUiModel.Input in = input();
        in.reachable = true;
        in.status = status(true, remaining, total, days, NOW);
        return in;
    }

    private static HotspotProtocol.HostStatus status(
            boolean usage, double remaining, double total, int days, long at) {
        return new HotspotProtocol.HostStatus("", true, usage, remaining, total, days, 81, false, at);
    }

    private static PeerUiModel model(PeerUiModel.Input in) {
        return model(in, NOW);
    }

    private static PeerUiModel model(PeerUiModel.Input in, long now) {
        return PeerUiModel.build(Collections.singletonList(in), now).get(0);
    }

    /** Just enough Context for code that only touches SharedPreferences. */
    private static final class FakeContext extends ContextWrapper {
        private final Map<String, SharedPreferences> files = new HashMap<>();

        FakeContext() {
            super(null);
        }

        @Override
        public SharedPreferences getSharedPreferences(String name, int mode) {
            return files.computeIfAbsent(name, n -> new FakePrefs());
        }
    }

    private static final class FakePrefs implements SharedPreferences, SharedPreferences.Editor {
        private final Map<String, Object> values = new HashMap<>();

        @SuppressWarnings("unchecked")
        private <T> T get(String key, T fallback) {
            Object v = values.get(key);
            return v == null ? fallback : (T) v;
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
