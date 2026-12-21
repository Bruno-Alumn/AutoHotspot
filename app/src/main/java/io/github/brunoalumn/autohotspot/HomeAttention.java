// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

/**
 * The one thing the home screen asks for, if anything: a blocker, then an update, then the next
 * setup step, then the tile tip. Pure Java, so the order and the wording are unit-tested.
 */
final class HomeAttention {
    enum Kind {
        NONE, PERMISSION, BLUETOOTH, UPDATE,
        SETUP_REMOTE_WAKE, SETUP_ROUTINE, SETUP_PLAN, TILE_TIP;

        boolean isBlocker() {
            return this == PERMISSION || this == BLUETOOTH;
        }

        boolean isSetup() {
            return this == SETUP_REMOTE_WAKE || this == SETUP_ROUTINE || this == SETUP_PLAN;
        }
    }

    static final int SETUP_STEPS = 3;

    static final class Input {
        boolean receiver;
        boolean sender;

        boolean permissionMissing;
        /** Android no longer shows the prompt, so only its settings can grant the permission. */
        boolean permissionBlocked;
        boolean bluetoothOff;
        /** The Remote wake card already reports the blocker with its own Fix button. */
        boolean blockerOnHostCard;

        /** Version of an available update, or empty. */
        String updateVersion = "";
        String updateNote = "";
        boolean updateDismissed;
        boolean downloading;
        int downloadPercent;

        boolean setupDone;
        boolean hostEnabled;
        /** Samsung's Modes and Routines exists here. */
        boolean hasRoutines = true;
        boolean routineVerified;
        boolean planEnabled;
        boolean planSkipped;

        int phones;
        boolean tileAdded;
        boolean tileTipDismissed;
    }

    final Kind kind;
    /** "Finish setup · 1 of 3" on setup steps, else empty. */
    final String overline;
    final String title;
    final String body;
    final String primary;
    final boolean primaryEnabled;
    /** Empty when there is nothing to put off. */
    final String secondary;
    /** Every setup step is done or skipped; store it so the card never comes back. */
    final boolean setupComplete;

    private HomeAttention(Kind kind, String title, String body, String primary,
                          boolean primaryEnabled, String secondary, boolean setupComplete) {
        this.kind = kind;
        this.overline = kind.isSetup() ? "Finish setup · "
                + (kind.ordinal() - Kind.SETUP_REMOTE_WAKE.ordinal() + 1) + " of " + SETUP_STEPS : "";
        this.title = title;
        this.body = body;
        this.primary = primary;
        this.primaryEnabled = primaryEnabled;
        this.secondary = secondary;
        this.setupComplete = setupComplete;
    }

    static HomeAttention of(Input in) {
        Kind kind = kind(in);
        boolean done = in.sender && (in.setupDone || nextSetupStep(in) == Kind.NONE);
        switch (kind) {
            case PERMISSION:
                return new HomeAttention(kind, "Permission needed", !in.sender
                        ? "Allow Nearby devices to reach your other phones."
                        : in.receiver
                        ? "Allow Nearby devices and Notifications to wake and share hotspots."
                        : "Allow Nearby devices and Notifications to share this hotspot.",
                        in.permissionBlocked ? "Open settings" : "Allow", true, "", done);
            case BLUETOOTH:
                return new HomeAttention(kind, "Bluetooth is off", in.receiver
                        ? "Turn it on to reach your other phones."
                        : "Turn it on so your other phones can reach this one.",
                        "Turn on", true, "", done);
            case UPDATE:
                return new HomeAttention(kind, "Update to " + in.updateVersion,
                        in.updateNote.isEmpty() ? "A new version is ready on GitHub." : in.updateNote,
                        in.downloading ? "Downloading " + in.downloadPercent + "%" : "Update",
                        !in.downloading, in.downloading ? "" : "Not now", done);
            case SETUP_REMOTE_WAKE:
                return new HomeAttention(kind, "Turn on Remote wake",
                        "Your paired phones can then ask this one for its hotspot.",
                        "Turn on", true, "", done);
            case SETUP_ROUTINE:
                return new HomeAttention(kind,
                        in.hasRoutines ? "Set up Samsung Routine" : "Set up an automation",
                        "It switches Mobile Hotspot on when a wake arrives.",
                        "Set up", true, "Already works", done);
            case SETUP_PLAN:
                return new HomeAttention(kind, "Set up data plan",
                        "See the GB left here and on your other phones.",
                        "Set up", true, "Not now", done);
            case TILE_TIP:
                return new HomeAttention(kind, "Wake a phone from any screen",
                        "Add the Auto Hotspot tile to Quick Settings.",
                        "Add", true, "Not now", done);
            case NONE:
            default:
                return new HomeAttention(kind, "", "", "", false, "", done);
        }
    }

    private static Kind kind(Input in) {
        // Someone who only shares, and turned sharing off after setup, needs neither of these.
        boolean needsBluetooth = in.receiver || in.hostEnabled || !in.setupDone;
        if (needsBluetooth && !in.blockerOnHostCard) {
            if (in.permissionMissing) return Kind.PERMISSION;
            if (in.bluetoothOff) return Kind.BLUETOOTH;
        }
        if (in.downloading || (!in.updateVersion.isEmpty() && !in.updateDismissed)) {
            return Kind.UPDATE;
        }
        if (in.sender && !in.setupDone) {
            Kind step = nextSetupStep(in);
            if (step != Kind.NONE) return step;
        }
        if (in.receiver && in.phones >= 1 && !in.tileAdded && !in.tileTipDismissed) {
            return Kind.TILE_TIP;
        }
        return Kind.NONE;
    }

    private static Kind nextSetupStep(Input in) {
        if (!in.hostEnabled) return Kind.SETUP_REMOTE_WAKE;
        if (!in.routineVerified) return Kind.SETUP_ROUTINE;
        if (!in.planEnabled && !in.planSkipped) return Kind.SETUP_PLAN;
        return Kind.NONE;
    }
}
