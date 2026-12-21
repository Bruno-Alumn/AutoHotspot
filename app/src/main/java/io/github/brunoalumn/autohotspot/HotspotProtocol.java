// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import java.util.UUID;

/**
 * Unicast Bluetooth RFCOMM protocol for targeted remote hotspot waking.
 * Every request is addressed strictly to one paired peer's Bluetooth MAC address,
 * so nearby third devices are never awakened redundantly.
 */
final class HotspotProtocol {
    static final String SERVICE_NAME = "AutoHotspot";
    static final UUID SERVICE_UUID = UUID.fromString("e9d4f2a0-7b1c-4a3e-9f5d-2c8b1e4a6d90");

    static final String CMD_ON = "HOTSPOT_ON";
    static final String CMD_OFF = "HOTSPOT_OFF";
    static final String CMD_PING = "PING";

    static final String RESP_OK_ON = "OK:HOTSPOT_ON";
    static final String RESP_OK_OFF = "OK:HOTSPOT_OFF";
    static final String RESP_PONG_PREFIX = "PONG:";
    static final String RESP_ERR_PREFIX = "ERR:";

    private HotspotProtocol() {}

    static String normalizeCommand(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        if (CMD_ON.equals(trimmed) || CMD_OFF.equals(trimmed) || CMD_PING.equals(trimmed)) {
            return trimmed;
        }
        return "";
    }

    static String responseFor(String command, String deviceName) {
        if (CMD_ON.equals(command)) return RESP_OK_ON;
        if (CMD_OFF.equals(command)) return RESP_OK_OFF;
        if (CMD_PING.equals(command)) {
            String safe = deviceName == null ? "Host" : deviceName.replace('\n', ' ').trim();
            return RESP_PONG_PREFIX + (safe.isEmpty() ? "Host" : safe);
        }
        return RESP_ERR_PREFIX + "UNKNOWN";
    }

    static boolean isSuccessResponse(String command, String response) {
        if (response == null) return false;
        String trimmed = response.trim();
        if (CMD_ON.equals(command)) return RESP_OK_ON.equals(trimmed);
        if (CMD_OFF.equals(command)) return RESP_OK_OFF.equals(trimmed);
        if (CMD_PING.equals(command)) return trimmed.startsWith(RESP_PONG_PREFIX);
        return false;
    }
}
