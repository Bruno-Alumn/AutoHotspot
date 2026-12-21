// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.github.brunoalumn.autohotspot.HomeAttention.Kind;
import org.junit.Test;

public final class HomeAttentionTest {
    private final HomeAttention.Input in = new HomeAttention.Input();

    @Test
    public void settledPhonesAreLeftAlone() {
        receiver();
        in.tileAdded = true;
        assertKind(Kind.NONE);
        in.sender = true;
        in.setupDone = true;
        in.hostEnabled = true;
        assertKind(Kind.NONE);
    }

    @Test
    public void everythingAtOnceShowsInOrder() {
        receiver();
        in.sender = true;
        in.permissionMissing = true;
        in.bluetoothOff = true;
        in.updateVersion = "1.9.0";
        assertKind(Kind.PERMISSION);
        in.permissionMissing = false;
        assertKind(Kind.BLUETOOTH);
        in.bluetoothOff = false;
        assertKind(Kind.UPDATE);
        in.updateDismissed = true;
        assertKind(Kind.SETUP_REMOTE_WAKE);
        in.hostEnabled = true;
        assertKind(Kind.SETUP_ROUTINE);
        in.routineVerified = true;
        assertKind(Kind.SETUP_PLAN);
        in.planSkipped = true;
        assertKind(Kind.TILE_TIP);
        in.tileTipDismissed = true;
        assertKind(Kind.NONE);
    }

    // ── Blockers ──

    @Test
    public void permissionWordingFollowsTheRole() {
        receiver();
        in.permissionMissing = true;
        HomeAttention a = HomeAttention.of(in);
        assertEquals("Allow Nearby devices to reach your other phones.", a.body);
        assertEquals("Allow", a.primary);
        in.sender = true;
        assertTrue(HomeAttention.of(in).body.contains("wake and share"));
        in.permissionBlocked = true;
        assertEquals("Open settings", HomeAttention.of(in).primary);
    }

    @Test
    public void hostCardKeepsItsOwnBlocker() {
        sender();
        in.hostEnabled = true;
        in.bluetoothOff = true;
        assertKind(Kind.BLUETOOTH);
        in.blockerOnHostCard = true;
        assertKind(Kind.SETUP_ROUTINE);
    }

    @Test
    public void senderWhoStoppedSharingIsNotAskedForBluetooth() {
        sender();
        in.setupDone = true;
        in.bluetoothOff = true;
        assertKind(Kind.NONE);
    }

    // ── Updates ──

    @Test
    public void downloadShowsProgressEvenIfDismissedBefore() {
        receiver();
        in.updateVersion = "1.9.0";
        in.updateDismissed = true;
        in.downloading = true;
        in.downloadPercent = 40;
        HomeAttention a = HomeAttention.of(in);
        assertEquals(Kind.UPDATE, a.kind);
        assertEquals("Downloading 40%", a.primary);
        assertFalse(a.primaryEnabled);
        assertEquals("", a.secondary);
    }

    @Test
    public void updateCanBePutOff() {
        receiver();
        in.updateVersion = "1.9.0";
        in.updateNote = "Faster wakes";
        HomeAttention a = HomeAttention.of(in);
        assertEquals("Update to 1.9.0", a.title);
        assertEquals("Faster wakes", a.body);
        assertEquals("Not now", a.secondary);
        assertTrue(a.primaryEnabled);
    }

    // ── Sender setup ──

    @Test
    public void setupStepsAreNumbered() {
        sender();
        assertEquals("Finish setup · 1 of 3", HomeAttention.of(in).overline);
        in.hostEnabled = true;
        HomeAttention routine = HomeAttention.of(in);
        assertEquals("Finish setup · 2 of 3", routine.overline);
        assertEquals("Already works", routine.secondary);
        in.routineVerified = true;
        HomeAttention plan = HomeAttention.of(in);
        assertEquals("Finish setup · 3 of 3", plan.overline);
        assertEquals("Not now", plan.secondary);
        assertFalse(plan.setupComplete);
    }

    @Test
    public void setupCompletesWithOrWithoutAPlan() {
        sender();
        in.hostEnabled = true;
        in.routineVerified = true;
        in.planSkipped = true;
        assertTrue(HomeAttention.of(in).setupComplete);
        in.planSkipped = false;
        in.planEnabled = true;
        assertTrue(HomeAttention.of(in).setupComplete);
        assertKind(Kind.NONE);
    }

    @Test
    public void upgradedSenderWithEverythingSetUpIsDoneAtOnceEvenBehindABlocker() {
        sender();
        in.hostEnabled = true;
        in.routineVerified = true;
        in.planEnabled = true;
        in.permissionMissing = true;
        HomeAttention a = HomeAttention.of(in);
        assertEquals(Kind.PERMISSION, a.kind);
        assertTrue(a.setupComplete);
    }

    @Test
    public void turningRemoteWakeOffLaterDoesNotReopenSetup() {
        sender();
        in.setupDone = true;
        in.hostEnabled = false;
        in.routineVerified = false;
        assertKind(Kind.NONE);
    }

    @Test
    public void receiversNeverSeeOrCompleteSetup() {
        receiver();
        in.tileAdded = true;
        HomeAttention a = HomeAttention.of(in);
        assertEquals(Kind.NONE, a.kind);
        assertFalse(a.setupComplete);
    }

    @Test
    public void phonesWithoutRoutinesGetNeutralWording() {
        sender();
        in.hostEnabled = true;
        assertEquals("Set up Samsung Routine", HomeAttention.of(in).title);
        in.hasRoutines = false;
        assertEquals("Set up an automation", HomeAttention.of(in).title);
    }

    // ── Tile tip ──

    @Test
    public void tileTipNeedsAReceiverWithAPhone() {
        receiver();
        assertKind(Kind.TILE_TIP);
        in.phones = 0;
        assertKind(Kind.NONE);
        in.phones = 1;
        in.receiver = false;
        in.sender = true;
        in.setupDone = true;
        assertKind(Kind.NONE);
    }

    // ── Helpers ──

    private void receiver() {
        in.receiver = true;
        in.phones = 1;
    }

    private void sender() {
        in.sender = true;
    }

    private void assertKind(Kind kind) {
        assertEquals(kind, HomeAttention.of(in).kind);
    }
}
