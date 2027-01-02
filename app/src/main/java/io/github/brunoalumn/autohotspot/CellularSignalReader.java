// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.telephony.SignalStrength;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;

/**
 * Best-effort snapshot of this phone's mobile connection: network generation and signal bars.
 * Bars need no permission; the generation is only read when READ_PHONE_STATE is already granted.
 */
final class CellularSignalReader {
    static final int BARS_UNKNOWN = -1;
    static final int MAX_BARS = 4;

    static final class SignalInfo {
        static final SignalInfo UNKNOWN = new SignalInfo("", BARS_UNKNOWN);

        /** "5G", "LTE", "3G", "2G", or empty when unknown. */
        final String netType;
        /** 0..4, or -1 when unknown. */
        final int bars;

        SignalInfo(String netType, int bars) {
            this.netType = netType == null ? "" : netType.trim();
            this.bars = clampBars(bars);
        }
    }

    private CellularSignalReader() {}

    /** Never throws and never returns null; whatever can't be read is left unknown. */
    static SignalInfo read(Context context) {
        if (context == null) return SignalInfo.UNKNOWN;
        try {
            TelephonyManager tm = context.getSystemService(TelephonyManager.class);
            if (tm == null) return SignalInfo.UNKNOWN;
            // On dual-SIM phones the hotspot runs over the data SIM, not the default voice SIM.
            int dataSubId = SubscriptionManager.getDefaultDataSubscriptionId();
            if (SubscriptionManager.isValidSubscriptionId(dataSubId)) {
                TelephonyManager dataTm = tm.createForSubscriptionId(dataSubId);
                if (dataTm != null) tm = dataTm;
            }
            return new SignalInfo(readNetworkType(context, tm), readBars(tm));
        } catch (Throwable ignored) {
            return SignalInfo.UNKNOWN;
        }
    }

    private static int readBars(TelephonyManager tm) {
        try {
            SignalStrength strength = tm.getSignalStrength();
            return strength == null ? BARS_UNKNOWN : clampBars(strength.getLevel());
        } catch (Throwable ignored) {
            return BARS_UNKNOWN;
        }
    }

    private static String readNetworkType(Context context, TelephonyManager tm) {
        try {
            boolean hasPhone = context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE)
                    == PackageManager.PERMISSION_GRANTED;
            boolean hasBasic = android.os.Build.VERSION.SDK_INT >= 33
                    && context.checkSelfPermission(Manifest.permission.READ_BASIC_PHONE_STATE)
                    == PackageManager.PERMISSION_GRANTED;
            if (!hasPhone && !hasBasic) {
                return "";
            }
            return mapNetworkType(tm.getDataNetworkType());
        } catch (Throwable ignored) {
            return "";
        }
    }

    static String mapNetworkType(int telephonyNetworkType) {
        switch (telephonyNetworkType) {
            case TelephonyManager.NETWORK_TYPE_NR:
                return "5G";
            case TelephonyManager.NETWORK_TYPE_LTE:
                return "LTE";
            case TelephonyManager.NETWORK_TYPE_HSPAP:
            case TelephonyManager.NETWORK_TYPE_HSPA:
            case TelephonyManager.NETWORK_TYPE_HSDPA:
            case TelephonyManager.NETWORK_TYPE_HSUPA:
            case TelephonyManager.NETWORK_TYPE_UMTS:
                return "3G";
            case TelephonyManager.NETWORK_TYPE_EDGE:
            case TelephonyManager.NETWORK_TYPE_GPRS:
                return "2G";
            default:
                return "";
        }
    }

    static int clampBars(int rawLevel) {
        return rawLevel < 0 ? BARS_UNKNOWN : Math.min(MAX_BARS, rawLevel);
    }

    /** "5G · 4/4", "3/4 bars" without a network type, "5G" without bars, or empty. */
    static String formatBadge(SignalInfo info) {
        if (info == null) return "";
        if (info.bars < 0) return info.netType;
        String level = info.bars + "/" + MAX_BARS;
        return info.netType.isEmpty() ? level + " bars" : info.netType + " · " + level;
    }

    /** {@link #formatBadge} in words for TalkBack, which reads "3/4" as three quarters. */
    static String spokenBadge(SignalInfo info) {
        if (info == null) return "";
        if (info.bars < 0) return info.netType;
        String level = info.bars + " of " + MAX_BARS + " bars";
        return info.netType.isEmpty() ? level : info.netType + ", " + level;
    }

    static String signalQualityLabel(int bars) {
        if (bars < 0) return "";
        if (bars >= 3) return "Strong";
        return bars == 2 ? "Fair" : "Weak";
    }
}
