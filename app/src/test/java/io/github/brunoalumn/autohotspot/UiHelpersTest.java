// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Set;
import org.junit.Test;

public final class UiHelpersTest {
    // ── Permission prompt filtering ──

    @Test
    public void askablePermissionsSkipsOnlyBlockedOnes() {
        List<String> requested = List.of("BT_CONNECT", "BT_SCAN", "POST_NOTIFICATIONS");
        assertEquals(List.of("BT_CONNECT", "BT_SCAN"),
                KitActivity.askablePermissions(requested, Set.of("POST_NOTIFICATIONS")));
        assertTrue(KitActivity.askablePermissions(requested,
                Set.of("BT_CONNECT", "BT_SCAN", "POST_NOTIFICATIONS")).isEmpty());
        assertEquals(requested, KitActivity.askablePermissions(requested, Set.of()));
    }

    @Test
    public void promptBlockedRequiresEveryMissingPermissionToBeBlockedOrSenderNotifsOff() {
        List<String> missing = List.of("BT_CONNECT", "POST_NOTIFICATIONS");
        assertFalse(KitActivity.isPromptBlocked(missing, Set.of("POST_NOTIFICATIONS"), false));
        assertTrue(KitActivity.isPromptBlocked(missing,
                Set.of("BT_CONNECT", "POST_NOTIFICATIONS"), false));
        // Android 12 or notifications disabled in system settings: no runtime permission missing.
        assertTrue(KitActivity.isPromptBlocked(List.of(), Set.of(), true));
        assertFalse(KitActivity.isPromptBlocked(List.of(), Set.of(), false));
    }

    // ── Wi-Fi / Tailscale sheet summaries ──

    @Test
    public void formatsSyncSummaryForEachOutcome() {
        assertEquals("Synced", SettingsActivity.syncSummary(1, List.of(), List.of()));
        assertEquals("Synced 2 phones", SettingsActivity.syncSummary(2, List.of(), List.of()));
        assertEquals("Update AutoHotspot on S24 Ultra.",
                SettingsActivity.syncSummary(1, List.of(), List.of("S24 Ultra")));
        assertTrue(SettingsActivity.syncSummary(2, List.of("Z Flip5"), List.of("S24 Ultra"))
                .startsWith("Couldn't reach Z Flip5."));
    }

    @Test
    public void formatsLinkAddressesAndSharingState() {
        assertEquals("", SettingsActivity.addressText("", "", ""));
        assertEquals("phone.ts.net · Tailscale 100.64.0.1 · Wi-Fi 192.168.1.5",
                SettingsActivity.addressText("phone.ts.net", "100.64.0.1", "192.168.1.5"));
        assertEquals("Not synced yet", SettingsActivity.linkSummary(null, true));

        WifiPeerStore.Link unsynced = new WifiPeerStore.Link("AA:BB:CC:DD:EE:FF");
        assertEquals("Not synced yet", SettingsActivity.linkSummary(unsynced, true));

        WifiPeerStore.Link syncedNoAddr = new WifiPeerStore.Link("AA:BB:CC:DD:EE:FF");
        syncedNoAddr.key = WifiCrypto.encodeKey(WifiCrypto.newKey());
        syncedNoAddr.syncedAtMs = 1_800_000_000_000L;
        assertEquals("Synced, but it had no Wi-Fi or Tailscale",
                SettingsActivity.linkSummary(syncedNoAddr, true));
        assertEquals("Synced, but it had no Wi-Fi or Tailscale\nCalls, texts and codes are off",
                SettingsActivity.linkSummary(syncedNoAddr, false));

        WifiPeerStore.Link syncedTailscale = new WifiPeerStore.Link("AA:BB:CC:DD:EE:FF");
        syncedTailscale.key = WifiCrypto.encodeKey(WifiCrypto.newKey());
        syncedTailscale.syncedAtMs = 1_800_000_000_000L;
        syncedTailscale.tailscaleIp = "100.101.102.103";
        assertEquals("Tailscale 100.101.102.103",
                SettingsActivity.linkSummary(syncedTailscale, true));
    }

    // ── UiPrefs null safety ──

    @Test
    public void uiPrefsHandlesNullAddressesSafely() {
        FakeContext ctx = new FakeContext();
        long now = 1_800_000_000_000L;
        UiPrefs.recordWake(ctx, "AA:BB:CC:DD:EE:FF", now);
        assertEquals(0L, UiPrefs.activeWakeMs(ctx, null, now));
        UiPrefs.clearWake(ctx, null);
        assertEquals(now, UiPrefs.activeWakeMs(ctx, "aa:bb:cc:dd:ee:ff", now));
        assertFalse(UiPrefs.isMeteredNudgeDismissed(ctx, null));
        UiPrefs.setMeteredNudgeDismissed(ctx, null, true);
        assertTrue(UiPrefs.isMeteredNudgeDismissed(ctx, null));
    }

    // ── Decimal & Wi-Fi form edge cases ──

    @Test
    public void parseDecimalRejectsMalformedInputsAndAcceptsEdgeFormats() {
        assertTrue(Double.isNaN(UiKit.parseDecimal(null)));
        assertTrue(Double.isNaN(UiKit.parseDecimal(".")));
        assertTrue(Double.isNaN(UiKit.parseDecimal("-5")));
        assertTrue(Double.isNaN(UiKit.parseDecimal("1234567")));
        assertEquals(0.5, UiKit.parseDecimal(".5"), 0.0001);
        assertEquals(0.5, UiKit.parseDecimal(",5"), 0.0001);
        assertEquals(100.0, UiKit.parseDecimal("100."), 0.0001);
        assertNull(UiKit.ssidError(""));
        assertNotNull(UiKit.passwordError("short"));
    }

    @Test
    public void receiverPromptBlockedChecksOnlyBlockingBluetoothPermissions() {
        // Receiver-only has Bluetooth permanently blocked while Notifications is still askable:
        // checking only blocking permissions (Bluetooth) must report promptBlocked == true.
        java.util.List<String> btMissing = java.util.Arrays.asList(
                android.Manifest.permission.BLUETOOTH_CONNECT,
                android.Manifest.permission.BLUETOOTH_SCAN);
        java.util.Set<String> blocked = new java.util.HashSet<>(btMissing);
        assertTrue(KitActivity.isPromptBlocked(btMissing, blocked, false));
        // Role display metadata covers all roles safely.
        assertEquals("Receiver", KitActivity.roleName(HotspotPeerStore.ROLE_CLIENT));
        assertEquals("Sender", KitActivity.roleName(HotspotPeerStore.ROLE_HOST));
        assertEquals("Both", KitActivity.roleName(HotspotPeerStore.ROLE_BOTH));
        assertNotNull(KitActivity.roleSummary(HotspotPeerStore.ROLE_UNSET));
    }

    @Test
    public void onlyACompleteSyncCountsAsSuccess() {
        assertTrue(SettingsActivity.syncReport(2, List.of(), List.of()).ok);
        assertFalse(SettingsActivity.syncReport(1, List.of("S24"), List.of()).ok);
        SettingsActivity.SyncReport old =
                SettingsActivity.syncReport(1, List.of(), List.of("S24 Ultra"));
        assertFalse("a phone that needs an update did not sync", old.ok);
        assertEquals("Update AutoHotspot on S24 Ultra.", old.text);
    }

    @Test
    public void aBarTitleMayWrapAtLargeTextInsteadOfBeingCutOff() {
        // "Hotspot automation" is wider than a small phone leaves it at the largest text size.
        assertEquals(2, KitActivity.barTitleLines(true));
        assertEquals(1, KitActivity.barTitleLines(false));
    }
}
