// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import java.util.Locale;
import java.util.UUID;
import org.json.JSONObject;

/**
 * Minimal, strictly unicast Bluetooth RFCOMM wire protocol between paired devices.
 *
 * Client connects directly to one chosen bonded device's MAC address and sends a single
 * newline-terminated command (HOTSPOT_ON, HOTSPOT_OFF, PING, or STATUS). Because RFCOMM
 * is point-to-point to one MAC, choosing Z Flip5 vs S24 Ultra can never wake the other phone.
 */
final class HotspotProtocol {
    static final String SERVICE_NAME = "AutoHotspot";
    static final UUID SERVICE_UUID = UUID.fromString("e9d4f2a0-7b1c-4a3e-9f5d-2c8b1e4a6d90");

    static final String CMD_ON = "HOTSPOT_ON";
    static final String CMD_OFF = "HOTSPOT_OFF";
    static final String CMD_PING = "PING";
    static final String CMD_STATUS = "STATUS";

    static final String RESP_OK_ON = "OK:" + CMD_ON;
    static final String RESP_OK_OFF = "OK:" + CMD_OFF;
    static final String RESP_PONG_PREFIX = "PONG:";
    static final String RESP_STATUS_PREFIX = "STATUS:";
    static final String RESP_ERR_PREFIX = "ERR:";
    /** In a STATUS reply when this phone holds no Wi-Fi key for the one asking. */
    static final String STATUS_NO_KEY = "\"nokey\":true";

    /** Assumed when a phone running v1.5 or older doesn't send the optional "cyc" key. */
    static final int DEFAULT_CYCLE_DAYS = 28;

    static final class HostStatus {
        static final long HOTSPOT_ON_AGE_UNKNOWN = -1L;

        final String hostName;
        final boolean planEnabled;
        final boolean usageAccessGranted;
        final double remainingGb;
        final double totalGb;
        final int daysLeft;
        final int batteryPct;
        final boolean charging;
        final long updatedAtMs;
        final int cycleDays;
        final String netType;
        final int signalBars;
        /** Milliseconds since this phone's hotspot was last enabled, or -1 when unknown. */
        final long hotspotOnAgeMs;

        HostStatus(String hostName, boolean planEnabled, boolean usageAccessGranted,
                   double remainingGb, double totalGb, int daysLeft,
                   int batteryPct, boolean charging, long updatedAtMs) {
            this(hostName, planEnabled, usageAccessGranted, remainingGb, totalGb, daysLeft,
                    batteryPct, charging, updatedAtMs, DEFAULT_CYCLE_DAYS, "", -1);
        }

        HostStatus(String hostName, boolean planEnabled, boolean usageAccessGranted,
                   double remainingGb, double totalGb, int daysLeft,
                   int batteryPct, boolean charging, long updatedAtMs, int cycleDays) {
            this(hostName, planEnabled, usageAccessGranted, remainingGb, totalGb, daysLeft,
                    batteryPct, charging, updatedAtMs, cycleDays, "", -1);
        }

        HostStatus(String hostName, boolean planEnabled, boolean usageAccessGranted,
                   double remainingGb, double totalGb, int daysLeft,
                   int batteryPct, boolean charging, long updatedAtMs, int cycleDays,
                   String netType, int signalBars) {
            this(hostName, planEnabled, usageAccessGranted, remainingGb, totalGb, daysLeft,
                    batteryPct, charging, updatedAtMs, cycleDays, netType, signalBars,
                    HOTSPOT_ON_AGE_UNKNOWN);
        }

        HostStatus(String hostName, boolean planEnabled, boolean usageAccessGranted,
                   double remainingGb, double totalGb, int daysLeft,
                   int batteryPct, boolean charging, long updatedAtMs, int cycleDays,
                   String netType, int signalBars, long hotspotOnAgeMs) {
            this.hostName = hostName == null ? "" : hostName;
            this.planEnabled = planEnabled;
            this.usageAccessGranted = usageAccessGranted;
            this.remainingGb = Double.isFinite(remainingGb) ? Math.max(0.0, remainingGb) : 0.0;
            this.totalGb = Double.isFinite(totalGb) ? Math.max(0.0, totalGb) : 0.0;
            this.daysLeft = Math.max(0, daysLeft);
            this.batteryPct = batteryPct;
            this.charging = charging;
            this.updatedAtMs = updatedAtMs;
            this.cycleDays = cycleDays > 0 ? cycleDays : DEFAULT_CYCLE_DAYS;
            this.netType = netType == null ? "" : netType.trim();
            this.signalBars = CellularSignalReader.clampBars(signalBars);
            this.hotspotOnAgeMs = hotspotOnAgeMs < 0L ? HOTSPOT_ON_AGE_UNKNOWN : hotspotOnAgeMs;
        }

        HostStatus withHotspotOnAgeMs(long ageMs) {
            return new HostStatus(hostName, planEnabled, usageAccessGranted, remainingGb, totalGb,
                    daysLeft, batteryPct, charging, updatedAtMs, cycleDays, netType, signalBars,
                    ageMs);
        }

        boolean hasLivePlanData() {
            return planEnabled && usageAccessGranted && totalGb > 0.0;
        }

        double remainingFraction() {
            if (totalGb <= 0.0) return 0.0;
            return Math.max(0.0, Math.min(1.0, remainingGb / totalGb));
        }

        String formattedGbLeft() {
            if (remainingGb >= 100.0) {
                return String.format(Locale.US, "%.0f GB", remainingGb);
            }
            return String.format(Locale.US, "%.1f GB", remainingGb);
        }
    }

    private HotspotProtocol() {}

    static String normalizeCommand(String raw) {
        if (raw == null) return "";
        String cleaned = raw.trim().toUpperCase(Locale.US);
        if (PhoneRinger.isRingCommand(cleaned)) return PhoneRinger.CMD_RING;
        if (CMD_ON.equals(cleaned) || CMD_OFF.equals(cleaned)
                || CMD_PING.equals(cleaned) || CMD_STATUS.equals(cleaned)) {
            return cleaned;
        }
        return "";
    }

    /** Whether a normalized command makes the phone do something, so that a repeat is noticed. */
    static boolean isAction(String cmd) {
        return CMD_ON.equals(cmd) || CMD_OFF.equals(cmd) || PhoneRinger.CMD_RING.equals(cmd);
    }

    static String responseFor(String rawCommand, String hostName) {
        String cmd = normalizeCommand(rawCommand);
        String safeHost = (hostName == null || hostName.trim().isEmpty()) ? "Host" : hostName.trim();
        switch (cmd) {
            case CMD_ON:
                return RESP_OK_ON;
            case CMD_OFF:
                return RESP_OK_OFF;
            case CMD_PING:
                return RESP_PONG_PREFIX + safeHost;
            case PhoneRinger.CMD_RING:
                return PhoneRinger.RESP_OK_RING;
            default:
                return RESP_ERR_PREFIX + "UNKNOWN_COMMAND";
        }
    }

    static String formatStatusResponse(HostStatus status) {
        try {
            JSONObject o = new JSONObject();
            o.put("host", status.hostName);
            o.put("plan", status.planEnabled);
            o.put("usage", status.usageAccessGranted);
            o.put("remGb", Math.round(status.remainingGb * 100.0) / 100.0);
            o.put("totGb", Math.round(status.totalGb * 100.0) / 100.0);
            o.put("days", status.daysLeft);
            o.put("bat", status.batteryPct);
            o.put("chg", status.charging);
            o.put("cyc", status.cycleDays);
            if (!status.netType.isEmpty()) o.put("net", status.netType);
            if (status.signalBars >= 0) o.put("sig", status.signalBars);
            if (status.hotspotOnAgeMs >= 0L) o.put("onAge", status.hotspotOnAgeMs);
            return RESP_STATUS_PREFIX + o.toString();
        } catch (Throwable ignored) {
            return RESP_ERR_PREFIX + "STATUS_ENCODE";
        }
    }

    static HostStatus parseStatusResponse(String line, long nowMs) {
        if (line == null) return null;
        String t = line.trim();
        if (!t.startsWith(RESP_STATUS_PREFIX)) return null;
        try {
            JSONObject o = new JSONObject(t.substring(RESP_STATUS_PREFIX.length()).trim());
            return new HostStatus(
                    RelayWire.optString(o, "host"),
                    o.optBoolean("plan", false),
                    o.optBoolean("usage", false),
                    o.optDouble("remGb", 0.0),
                    o.optDouble("totGb", 0.0),
                    o.optInt("days", 0),
                    o.optInt("bat", -1),
                    o.optBoolean("chg", false),
                    nowMs,
                    o.optInt("cyc", DEFAULT_CYCLE_DAYS),
                    RelayWire.optString(o, "net"),
                    o.optInt("sig", -1),
                    o.optLong("onAge", HostStatus.HOTSPOT_ON_AGE_UNKNOWN));
        } catch (Throwable ignored) {
            return null;
        }
    }

    static boolean isSuccessResponse(String command, String response) {
        if (response == null) return false;
        String r = response.trim();
        String c = normalizeCommand(command);
        if (CMD_ON.equals(c)) return RESP_OK_ON.equals(r);
        if (CMD_OFF.equals(c)) return RESP_OK_OFF.equals(r);
        if (CMD_PING.equals(c)) return r.startsWith(RESP_PONG_PREFIX);
        if (CMD_STATUS.equals(c)) return r.startsWith(RESP_STATUS_PREFIX);
        if (PhoneRinger.CMD_RING.equals(c)) return PhoneRinger.RESP_OK_RING.equals(r);
        return false;
    }
}
