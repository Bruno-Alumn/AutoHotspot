// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Immutable description of one paired phone as the UI should show it. Pure Java: every wording,
 * threshold and time rule lives here so it can be unit-tested and stays identical between the
 * app and the Quick Settings sheet.
 */
final class PeerUiModel {
    static final long LIVE_WINDOW_MS = 2L * 60L * 1000L;
    static final long WAKE_WINDOW_MS = 10L * 60L * 1000L;
    static final double CRITICAL_GB = 1.0;
    static final double CRITICAL_FRACTION = 0.08;
    static final double LOW_FRACTION = 0.22;
    private static final int LOW_BATTERY_PCT = 10;

    enum Connection { LIVE, CHECKING, CACHED, NONE }

    /** NORMAL is blue, LOW amber, CRITICAL red, NEUTRAL grey (cached or unverified numbers). */
    enum Tone { NORMAL, LOW, CRITICAL, NEUTRAL }

    /** Everything known about a phone right now, before any presentation rule is applied. */
    static final class Input {
        String address = "";
        String name = "";
        HotspotProtocol.HostStatus status;
        /** The latest poll or command reached this phone. */
        boolean reachable;
        /** How it was reached. */
        PeerRelayClient.Route route = PeerRelayClient.Route.BLUETOOTH;
        boolean checking;
        /** Command in flight to this phone, or null. */
        String busyCommand;
        /** A command is in flight to any phone, so no other action may start. */
        boolean actionsLocked;
        /** When a wake was last accepted by this phone, or 0. */
        long lastWakeMs;
        String message;
        boolean messageIsError;
    }

    final String address;
    final String name;
    final Connection connection;
    final String statusText;
    final boolean hasData;
    final boolean planRenewed;
    final String gbValue;
    final String gbLabel;
    /** The number is from the host's last manual sync; it isn't being tracked. */
    final boolean unverified;
    /** Shown in place of the GB row when there is no trustworthy number; empty otherwise. */
    final String headline;
    final double fraction;
    /** Share of the billing cycle still left, or -1 when unknown. */
    final float paceFraction;
    final String gaugeDescription;
    final int daysLeft;
    final String daysText;
    final Tone tone;
    final String chipText;
    final String batteryText;
    final boolean charging;
    final String signalText;
    /** {@link #signalText} in words for TalkBack. */
    final String signalDescription;
    /** "5G", "LTE"… while live, else empty. */
    final String netType;
    /** 0..4 while live, else -1. */
    final int signalBars;
    /** "Live", "Last seen 5m ago"…, whatever else is going on with this phone. */
    final String presenceText;
    /**
     * "Home Wi-Fi" or "Tailscale" while the phone answers from out of Bluetooth range, else empty.
     * Shown small beside {@link #presenceText}.
     */
    final String routeChip;
    /** The two in one line, "Live · Tailscale", for where there is no room for a chip. */
    final String presenceLine;
    final String signalQuality;
    final boolean busy;
    final boolean actionsEnabled;
    final boolean wakeActive;
    final boolean prominent;
    final String connectLabel;
    final String message;
    final boolean messageIsError;

    private PeerUiModel(Input in, boolean recommended, long nowMs) {
        HotspotProtocol.HostStatus s = in.status;
        boolean live = isLive(s, in.reachable, nowMs);
        address = in.address;
        name = in.name;
        busy = in.busyCommand != null;
        actionsEnabled = !busy && !in.actionsLocked;
        wakeActive = isWakeActive(in.lastWakeMs, nowMs);
        prominent = recommended && !wakeActive;
        connectLabel = busy ? busyLabel(in.busyCommand) : wakeActive ? "Connect again" : "Connect";
        message = in.message == null ? "" : in.message;
        messageIsError = in.messageIsError;

        connection = in.checking || busy ? Connection.CHECKING
                : live ? Connection.LIVE
                : s != null ? Connection.CACHED
                : Connection.NONE;
        boolean showsLive = live && !in.checking;
        // Over Bluetooth the phone is simply near, which needs no saying.
        routeChip = showsLive && in.route.isWifi() ? in.route.label() : "";
        if (in.checking) {
            presenceText = "Checking…";
        } else if (live) {
            presenceText = "Live";
        } else if (s != null) {
            presenceText = s.updatedAtMs > 0L
                    ? "Last seen " + ago(nowMs - s.updatedAtMs) : "Not nearby";
        } else {
            presenceText = "Not seen yet";
        }
        presenceLine = showsLive ? liveLabel(in.route) : presenceText;
        statusText = busy ? busyLabel(in.busyCommand)
                : wakeActive ? "Wake sent · " + ago(nowMs - in.lastWakeMs) : presenceLine;

        batteryText = s != null && s.batteryPct >= 0 ? s.batteryPct + "%" : "";
        charging = s != null && s.batteryPct >= 0 && s.charging;
        CellularSignalReader.SignalInfo sig = live
                ? new CellularSignalReader.SignalInfo(s.netType, s.signalBars) : null;
        signalText = live ? CellularSignalReader.formatBadge(sig) : "";
        signalDescription = live ? CellularSignalReader.spokenBadge(sig) : "";
        netType = live ? s.netType : "";
        signalBars = live ? s.signalBars : CellularSignalReader.BARS_UNKNOWN;
        signalQuality = live ? CellularSignalReader.signalQualityLabel(s.signalBars) : "";

        boolean plan = s != null && s.planEnabled && s.totalGb > 0.0;
        boolean renewed = plan && !live && hasRenewedSince(s, nowMs);
        hasData = plan && !renewed;
        planRenewed = renewed;
        unverified = hasData && !s.usageAccessGranted;
        if (!hasData) {
            gbValue = "";
            gbLabel = "";
            fraction = 0.0;
            paceFraction = -1f;
            gaugeDescription = "";
            daysLeft = 0;
            daysText = "";
            tone = Tone.NEUTRAL;
            chipText = "";
            headline = renewed ? "Plan renewed since last update"
                    : s != null ? "No data plan set up on this phone"
                    : in.checking || busy ? "Looking for this phone…"
                    : "Keep it nearby with Bluetooth on.";
            return;
        }
        headline = "";
        gbValue = formatGb(s.remainingGb);
        gbLabel = s.usageAccessGranted ? "GB left" : "GB at last sync";
        fraction = s.remainingFraction();
        daysLeft = adjustedDaysLeft(s, nowMs);
        daysText = daysLeft <= 0 ? "" : daysLeft == 1 ? "1 day left" : daysLeft + " days left";
        paceFraction = daysLeft > 0 && s.usageAccessGranted
                ? Math.min(1f, daysLeft / (float) s.cycleDays) : -1f;
        gaugeDescription = gaugeDescription(s.remainingGb, s.totalGb)
                + (unverified ? " at last sync" : "");

        Tone data = s.usageAccessGranted ? dataTone(s.remainingGb, s.totalGb) : Tone.NEUTRAL;
        // While a phone is being re-checked its fresh numbers stay fresh; only age greys them out.
        tone = data == Tone.NORMAL && !live ? Tone.NEUTRAL : data;
        chipText = data == Tone.CRITICAL ? "Almost out" : data == Tone.LOW ? "Low" : "";
    }

    static List<PeerUiModel> build(List<Input> inputs, long nowMs) {
        String recommended = recommendedAddress(inputs, nowMs);
        List<PeerUiModel> out = new ArrayList<>(inputs.size());
        for (Input in : inputs) {
            out.add(new PeerUiModel(in, in.address.equalsIgnoreCase(recommended), nowMs));
        }
        return out;
    }

    /**
     * The one phone to steer towards: a phone woken in the last 10 minutes, else the best live
     * phone (enough data and battery first, then most GB), else the first phone. Its Connect
     * button is filled, except right after a wake, when joining the Wi-Fi is the next step.
     */
    static String recommendedAddress(List<Input> inputs, long nowMs) {
        Input best = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (Input in : inputs) {
            double score = score(in, nowMs);
            if (score > bestScore) {
                best = in;
                bestScore = score;
            }
        }
        return best == null ? "" : best.address;
    }

    private static double score(Input in, long nowMs) {
        if (isWakeActive(in.lastWakeMs, nowMs)) return 1e9;
        HotspotProtocol.HostStatus s = in.status;
        if (!isLive(s, in.reachable, nowMs)) return 0.0;
        // A hotspot is no use from another building, so phones near enough for Bluetooth win.
        double score = in.route.isWifi() ? 1e7 : 1e8;
        if (s.batteryPct >= 0 && s.batteryPct < LOW_BATTERY_PCT && !s.charging) score -= 2e7;
        if (s.hasLivePlanData()) {
            if (dataTone(s.remainingGb, s.totalGb) == Tone.CRITICAL) score -= 4e7;
            else score += 1.0 + Math.min(1e6, s.remainingGb);
        }
        return score;
    }

    static boolean isLive(HotspotProtocol.HostStatus status, boolean reachable, long nowMs) {
        return status != null && reachable
                && Math.max(0L, nowMs - status.updatedAtMs) < LIVE_WINDOW_MS;
    }

    static boolean isWakeActive(long lastWakeMs, long nowMs) {
        return lastWakeMs > 0L && nowMs >= lastWakeMs && nowMs - lastWakeMs < WAKE_WINDOW_MS;
    }

    static Tone dataTone(double remainingGb, double totalGb) {
        double fraction = totalGb <= 0.0 ? 0.0 : remainingGb / totalGb;
        if (remainingGb < CRITICAL_GB || fraction < CRITICAL_FRACTION) return Tone.CRITICAL;
        if (fraction < LOW_FRACTION) return Tone.LOW;
        return Tone.NORMAL;
    }

    static int adjustedDaysLeft(HotspotProtocol.HostStatus status, long nowMs) {
        long ageDays = Math.max(0L, nowMs - status.updatedAtMs) / DataPlanTracker.DAY_MS;
        return (int) Math.max(0L, status.daysLeft - ageDays);
    }

    /** daysLeft is rounded up on the host, so reaching zero means the renewal really passed. */
    static boolean hasRenewedSince(HotspotProtocol.HostStatus status, long nowMs) {
        return status.daysLeft > 0 && status.updatedAtMs > 0L
                && adjustedDaysLeft(status, nowMs) == 0;
    }

    /** Out of Bluetooth range, but still answering. */
    static String liveLabel(PeerRelayClient.Route route) {
        return route == PeerRelayClient.Route.LAN ? "At home · Wi-Fi"
                : route == PeerRelayClient.Route.TAILSCALE ? "Live · Tailscale" : "Live";
    }

    static String busyLabel(String command) {
        if (HotspotProtocol.CMD_ON.equals(command)) return "Waking…";
        if (HotspotProtocol.CMD_OFF.equals(command)) return "Turning off…";
        if (PhoneRinger.CMD_RING.equals(command)) return "Ringing…";
        return "Checking…";
    }

    static String ago(long ageMs) {
        long min = Math.max(0L, ageMs) / 60_000L;
        if (min < 1L) return "just now";
        if (min < 60L) return min + "m ago";
        long hours = min / 60L;
        if (hours < 24L) return hours + "h ago";
        return (hours / 24L) + "d ago";
    }

    static String formatGb(double gb) {
        double safe = Math.max(0.0, gb);
        return String.format(Locale.US, safe >= 99.95 ? "%.0f" : "%.1f", safe);
    }

    /** "150", "12.5", "12.25": for allowances and pre-filled fields. */
    static String trimZero(double v) {
        return String.format(Locale.US, "%.2f", v).replaceAll("\\.?0+$", "");
    }

    static String gaugeDescription(double remainingGb, double totalGb) {
        return formatGb(remainingGb) + " of " + trimZero(totalGb) + " gigabytes left";
    }

    /** Drops the brand prefix that eats most of a cover screen's width. */
    static String compactName(String name) {
        String n = name == null ? "" : name.trim();
        String prefix = "Galaxy ";
        return n.length() > prefix.length() && n.regionMatches(true, 0, prefix, 0, prefix.length())
                ? n.substring(prefix.length()).trim() : n;
    }

    /** "81% · 17d", or whichever half is known. */
    String shortMeta() {
        String days = unverified ? "at last sync" : daysLeft > 0 ? daysLeft + "d" : "";
        return batteryText.isEmpty() ? days : days.isEmpty() ? batteryText : batteryText + " · " + days;
    }

    /** One-line telemetry for the cover-screen row. */
    String compactDetail() {
        if (busy) return statusText;
        if (wakeActive) return "Wake sent";
        if (planRenewed) return "Plan renewed";
        if (unverified) return "Synced " + gbValue + " GB";
        String data = hasData ? gbValue + " GB" : "";
        String detail = data.isEmpty() ? batteryText
                : batteryText.isEmpty() ? data : data + " · " + batteryText;
        return detail.isEmpty() ? statusText : detail;
    }

    String metaDescription() {
        StringBuilder sb = new StringBuilder();
        if (!batteryText.isEmpty()) {
            sb.append("Battery ").append(batteryText);
            if (charging) sb.append(", charging");
        }
        if (unverified) {
            if (sb.length() > 0) sb.append(", ");
            sb.append("GB at last sync");
        }
        if (!daysText.isEmpty()) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(daysText);
        }
        return sb.toString();
    }
}
