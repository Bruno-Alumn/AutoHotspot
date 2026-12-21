// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import java.util.Locale;
import org.junit.Test;

public final class TileActionModeTest {
    @Test
    public void knownModesAreKept() {
        assertEquals("picker", TileActionMode.normalizeMode(TileActionMode.MODE_PICKER));
        assertEquals("smart_wake", TileActionMode.normalizeMode(TileActionMode.MODE_SMART_WAKE));
    }

    @Test
    public void missingOrUnknownModesFallBackToPicker() {
        for (String raw : new String[] {null, "", "   ", "smart", "smart-wake", "smart_wake2"}) {
            assertEquals(TileActionMode.MODE_PICKER, TileActionMode.normalizeMode(raw));
        }
    }

    @Test
    public void caseAndSurroundingSpaceAreIgnored() {
        assertEquals(TileActionMode.MODE_SMART_WAKE,
                TileActionMode.normalizeMode("  Smart_Wake\n"));
        assertEquals(TileActionMode.MODE_PICKER, TileActionMode.normalizeMode(" PICKER "));
    }

    @Test
    public void normalizingDoesNotDependOnTheDeviceLanguage() {
        Locale original = Locale.getDefault();
        try {
            Locale.setDefault(new Locale("tr", "TR"));
            assertEquals(TileActionMode.MODE_SMART_WAKE,
                    TileActionMode.normalizeMode("SMART_WAKE"));
        } finally {
            Locale.setDefault(original);
        }
    }

    @Test
    public void labelsNameEachMode() {
        assertEquals("Open picker", TileActionMode.labelForMode(TileActionMode.MODE_PICKER));
        assertEquals("Instant Smart-Wake",
                TileActionMode.labelForMode(TileActionMode.MODE_SMART_WAKE));
        assertEquals("Open picker", TileActionMode.labelForMode(null));
        assertEquals("Open picker", TileActionMode.labelForMode("unknown"));
    }

    @Test
    public void descriptionsExplainEachMode() {
        String picker = TileActionMode.descriptionForMode(TileActionMode.MODE_PICKER);
        String smart = TileActionMode.descriptionForMode(TileActionMode.MODE_SMART_WAKE);
        assertEquals("Tap the tile to choose which phone to wake", picker);
        assertEquals("Tap the tile to wake the best phone right away", smart);
        assertNotEquals(picker, smart);
        assertEquals(picker, TileActionMode.descriptionForMode(null));
        assertEquals(picker, TileActionMode.descriptionForMode("unknown"));
    }
}
