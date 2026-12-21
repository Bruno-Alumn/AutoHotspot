// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class AppUpdaterTest {
    @Test
    public void versionComparisonHandlesSemverAndPrefix() {
        assertTrue(AppUpdater.isNewerVersion("v1.2.0", "1.1.0"));
        assertTrue(AppUpdater.isNewerVersion("v1.10.0", "1.2.0"));
        assertTrue(AppUpdater.isNewerVersion("2.0.0", "1.9.9"));
        assertFalse(AppUpdater.isNewerVersion("v1.2.0", "1.2.0"));
        assertFalse(AppUpdater.isNewerVersion("v1.1.9", "1.2.0"));
        assertFalse(AppUpdater.isNewerVersion("1.2.0-beta", "1.2.0"));
    }

    @Test
    public void parsesLatestReleaseAndSelectsApkAsset() {
        String json = "{"
                + "\"tag_name\":\"v1.3.0\","
                + "\"draft\":false,"
                + "\"html_url\":\"https://github.com/Bruno-Alumn/AutoHotspot/releases/tag/v1.3.0\","
                + "\"body\":\"Faster Bluetooth wake\","
                + "\"assets\":["
                + "  {\"name\":\"AutoHotspot-v1.3.0.apk.idsig\",\"browser_download_url\":\"https://github.com/Bruno-Alumn/AutoHotspot/releases/download/v1.3.0/AutoHotspot-v1.3.0.apk.idsig\"},"
                + "  {\"name\":\"AutoHotspot-v1.3.0.apk\",\"browser_download_url\":\"https://github.com/Bruno-Alumn/AutoHotspot/releases/download/v1.3.0/AutoHotspot-v1.3.0.apk\"}"
                + "]}";

        AppUpdater.ReleaseInfo info = AppUpdater.parseLatestRelease(json);
        assertNotNull(info);
        assertEquals("v1.3.0", info.tagName);
        assertEquals("1.3.0", info.versionName);
        assertEquals("AutoHotspot-v1.3.0.apk", info.assetName);
        assertEquals("https://github.com/Bruno-Alumn/AutoHotspot/releases/download/v1.3.0/AutoHotspot-v1.3.0.apk", info.downloadUrl);
        assertEquals("Faster Bluetooth wake", info.releaseNotes);
    }

    @Test
    public void ignoresDraftOrMissingApk() {
        assertNull(AppUpdater.parseLatestRelease("{\"tag_name\":\"v1.3.0\",\"draft\":true,\"assets\":[]}"));
        assertNull(AppUpdater.parseLatestRelease("{\"tag_name\":\"v1.3.0\",\"assets\":[{\"name\":\"notes.txt\",\"browser_download_url\":\"https://example.com/notes.txt\"}]}"));
    }
}
