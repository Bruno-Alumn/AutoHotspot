// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public final class UpdateFlowTest {
    @Test
    public void firstLineSkipsMarkdownAndBlanks() {
        assertEquals("", UpdateFlow.firstLine(null));
        assertEquals("", UpdateFlow.firstLine("\n---\n  \n"));
        assertEquals("What's new", UpdateFlow.firstLine("\r\n## **What's new**\r\n- Settings"));
    }

    @Test
    public void tracksDismissalAndNotifiesListeners() {
        FakeContext ctx = new FakeContext();
        AppUpdater.ReleaseInfo rel = new AppUpdater.ReleaseInfo(
                "v2.2.0", "2.2.0", "AutoHotspot-v2.2.0.apk",
                "https://github.com/Bruno-Alumn/AutoHotspot/releases/download/v2.2.0/AutoHotspot-v2.2.0.apk",
                "Notes", "https://github.com/Bruno-Alumn/AutoHotspot/releases/tag/v2.2.0");
        assertFalse(UpdateFlow.isDismissed(ctx, rel));
        assertFalse(UpdateFlow.isDismissed(ctx, null));

        AtomicInteger changes = new AtomicInteger();
        UpdateFlow.Listener listener = new UpdateFlow.Listener() {
            @Override public void onUpdateChanged() { changes.incrementAndGet(); }
            @Override public void onUpdateMessage(String message, boolean error) {}
        };
        UpdateFlow.addListener(listener);
        try {
            assertEquals(1, changes.get());
            UiPrefs.setDismissedTag(ctx, "v2.2.0");
            assertTrue(UpdateFlow.isDismissed(ctx, rel));
        } finally {
            UpdateFlow.removeListener(listener);
        }
    }

    @Test
    public void pendingReleaseGatesByInstalledVersionAndIgnoresCorruptJson() {
        FakeContext ctx = new FakeContext();
        AppUpdater.ReleaseInfo rel = new AppUpdater.ReleaseInfo(
                "v2.2.0", "2.2.0", "AutoHotspot-v2.2.0.apk",
                "https://github.com/Bruno-Alumn/AutoHotspot/releases/download/v2.2.0/AutoHotspot-v2.2.0.apk",
                "Notes", "https://github.com/Bruno-Alumn/AutoHotspot/releases/tag/v2.2.0");
        UiPrefs.savePendingRelease(ctx, rel);
        org.junit.Assert.assertNotNull(UiPrefs.pendingRelease(ctx, "2.1.1"));
        org.junit.Assert.assertNull(UiPrefs.pendingRelease(ctx, "2.2.0"));
        org.junit.Assert.assertNull(UiPrefs.pendingRelease(ctx, "2.3.0"));

        ctx.getSharedPreferences("autohotspot_ui", 0).edit()
                .putString("pending_release", "{corrupt").apply();
        org.junit.Assert.assertNull(UiPrefs.pendingRelease(ctx, "2.1.1"));
    }
}
