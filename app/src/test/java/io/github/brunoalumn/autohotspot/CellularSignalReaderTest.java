// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;

import android.telephony.TelephonyManager;
import org.junit.Test;

public final class CellularSignalReaderTest {

    @Test
    public void mapsEachGeneration() {
        assertEquals("5G", CellularSignalReader.mapNetworkType(TelephonyManager.NETWORK_TYPE_NR));
        assertEquals("LTE", CellularSignalReader.mapNetworkType(TelephonyManager.NETWORK_TYPE_LTE));
        int[] threeG = {
                TelephonyManager.NETWORK_TYPE_HSPAP, TelephonyManager.NETWORK_TYPE_HSPA,
                TelephonyManager.NETWORK_TYPE_HSDPA, TelephonyManager.NETWORK_TYPE_HSUPA,
                TelephonyManager.NETWORK_TYPE_UMTS};
        for (int type : threeG) assertEquals("3G", CellularSignalReader.mapNetworkType(type));
        assertEquals("2G", CellularSignalReader.mapNetworkType(TelephonyManager.NETWORK_TYPE_EDGE));
        assertEquals("2G", CellularSignalReader.mapNetworkType(TelephonyManager.NETWORK_TYPE_GPRS));
    }

    @Test
    public void unrecognisedNetworkTypesAreEmpty() {
        assertEquals("", CellularSignalReader.mapNetworkType(TelephonyManager.NETWORK_TYPE_UNKNOWN));
        assertEquals("", CellularSignalReader.mapNetworkType(TelephonyManager.NETWORK_TYPE_IWLAN));
        assertEquals("", CellularSignalReader.mapNetworkType(-1));
        assertEquals("", CellularSignalReader.mapNetworkType(999));
    }

    @Test
    public void clampsBars() {
        assertEquals(-1, CellularSignalReader.clampBars(Integer.MIN_VALUE));
        assertEquals(-1, CellularSignalReader.clampBars(-1));
        for (int bars = 0; bars <= 4; bars++) {
            assertEquals(bars, CellularSignalReader.clampBars(bars));
        }
        assertEquals(4, CellularSignalReader.clampBars(5));
        assertEquals(4, CellularSignalReader.clampBars(Integer.MAX_VALUE));
    }

    @Test
    public void formatsBadgeFromWhateverIsKnown() {
        assertEquals("5G · 4/4", badge("5G", 4));
        assertEquals("LTE · 2/4", badge("LTE", 2));
        assertEquals("LTE · 0/4", badge("LTE", 0));
        assertEquals("3/4 bars", badge("", 3));
        assertEquals("3/4 bars", badge(null, 3));
        assertEquals("5G", badge("5G", -1));
    }

    @Test
    public void speaksBadgeInWordsForTalkBack() {
        assertEquals("5G, 4 of 4 bars",
                CellularSignalReader.spokenBadge(new CellularSignalReader.SignalInfo("5G", 4)));
        assertEquals("3 of 4 bars",
                CellularSignalReader.spokenBadge(new CellularSignalReader.SignalInfo("", 3)));
        assertEquals("LTE",
                CellularSignalReader.spokenBadge(new CellularSignalReader.SignalInfo("LTE", -1)));
        assertEquals("", CellularSignalReader.spokenBadge(null));
        assertEquals("", CellularSignalReader.spokenBadge(CellularSignalReader.SignalInfo.UNKNOWN));
    }

    @Test
    public void unknownBadgeIsEmpty() {
        assertEquals("", CellularSignalReader.formatBadge(null));
        assertEquals("", CellularSignalReader.formatBadge(CellularSignalReader.SignalInfo.UNKNOWN));
        assertEquals("", badge(null, -7));
    }

    @Test
    public void badgeNeverShowsOutOfRangeBars() {
        assertEquals("5G · 4/4", badge("5G", 9));
    }

    @Test
    public void labelsSignalQuality() {
        assertEquals("", CellularSignalReader.signalQualityLabel(-1));
        assertEquals("Weak", CellularSignalReader.signalQualityLabel(0));
        assertEquals("Weak", CellularSignalReader.signalQualityLabel(1));
        assertEquals("Fair", CellularSignalReader.signalQualityLabel(2));
        assertEquals("Strong", CellularSignalReader.signalQualityLabel(3));
        assertEquals("Strong", CellularSignalReader.signalQualityLabel(4));
    }

    private static String badge(String netType, int bars) {
        return CellularSignalReader.formatBadge(new CellularSignalReader.SignalInfo(netType, bars));
    }
}
