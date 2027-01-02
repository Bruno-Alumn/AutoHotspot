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

    @Test
    public void rejectsPrereleasesAndUntrustedUrls() {
        String prerelease = "{"
                + "\"tag_name\":\"v9.0.0-beta.1\",\"prerelease\":true,"
                + "\"assets\":[{\"name\":\"AutoHotspot-v9.0.0-beta.1.apk\","
                + "\"browser_download_url\":\"https://github.com/Bruno-Alumn/AutoHotspot/releases/download/v9.0.0-beta.1/AutoHotspot-v9.0.0-beta.1.apk\"}]}";
        assertNull(AppUpdater.parseLatestRelease(prerelease));

        String evilHost = "{"
                + "\"tag_name\":\"v2.2.0\",\"draft\":false,\"prerelease\":false,"
                + "\"assets\":[{\"name\":\"AutoHotspot-v2.2.0.apk\","
                + "\"browser_download_url\":\"https://evil.example/AutoHotspot-v2.2.0.apk\"}]}";
        assertNull(AppUpdater.parseLatestRelease(evilHost));

        String badHtml = "{"
                + "\"tag_name\":\"v2.2.0\",\"draft\":false,\"prerelease\":false,"
                + "\"html_url\":\"https://evil.example/phish\","
                + "\"assets\":[{\"name\":\"AutoHotspot-v2.2.0.apk\","
                + "\"browser_download_url\":\"https://github.com/Bruno-Alumn/AutoHotspot/releases/download/v2.2.0/AutoHotspot-v2.2.0.apk\"}]}";
        AppUpdater.ReleaseInfo info = AppUpdater.parseLatestRelease(badHtml);
        assertNotNull(info);
        assertEquals(AppUpdater.RELEASES_PAGE, info.htmlUrl);

        assertTrue(AppUpdater.isTrustedReleaseUrl(
                "https://github.com/Bruno-Alumn/AutoHotspot/releases/download/v2.1.1/AutoHotspot-v2.1.1.apk"));
        for (String bad : new String[] {null, "", "http://github.com/Bruno-Alumn/AutoHotspot/releases/x.apk",
                "https://github.com/Other/AutoHotspot/releases/x.apk",
                "https://github.com/Bruno-Alumn/AutoHotspot/releases/../../../evil/repo",
                "https://user:pass@github.com/Bruno-Alumn/AutoHotspot/releases/x.apk",
                "https://github.com:8443/Bruno-Alumn/AutoHotspot/releases/x.apk"}) {
            assertFalse(String.valueOf(bad), AppUpdater.isTrustedReleaseUrl(bad));
        }
        assertNull(AppUpdater.parseLatestRelease("not json"));
        assertEquals("0.0.0", AppUpdater.normalizeVersion(null));
        assertEquals("2.1.1", AppUpdater.normalizeVersion(" V2.1.1 "));
    }

    @Test
    public void handlesJsonNullFieldsSafely() {
        String nullBody = "{"
                + "\"tag_name\":\"v2.2.0\",\"draft\":false,\"prerelease\":false,"
                + "\"body\":null,\"html_url\":null,"
                + "\"assets\":["
                + "  {\"name\":null,\"browser_download_url\":null},"
                + "  {\"name\":\"AutoHotspot-v2.2.0.apk\","
                + "   \"browser_download_url\":\"https://github.com/Bruno-Alumn/AutoHotspot/releases/download/v2.2.0/AutoHotspot-v2.2.0.apk\"}"
                + "]}";
        AppUpdater.ReleaseInfo info = AppUpdater.parseLatestRelease(nullBody);
        assertNotNull(info);
        assertEquals("", info.releaseNotes);
        assertEquals(AppUpdater.RELEASES_PAGE, info.htmlUrl);

        String nullTag = "{"
                + "\"tag_name\":null,"
                + "\"assets\":[{\"name\":\"AutoHotspot-v2.2.0.apk\","
                + "\"browser_download_url\":\"https://github.com/Bruno-Alumn/AutoHotspot/releases/download/v2.2.0/AutoHotspot-v2.2.0.apk\"}]}";
        assertNull(AppUpdater.parseLatestRelease(nullTag));
    }

    @Test
    public void redirectHostAllowlistAcceptsOnlyGithubHttpsHosts() {
        for (String ok : new String[] {
                "https://github.com/Bruno-Alumn/AutoHotspot/releases/download/v2.1.1/app.apk",
                "https://api.github.com/repos/Bruno-Alumn/AutoHotspot/releases/latest",
                "https://objects.githubusercontent.com/github-production-release-asset-123/app.apk",
                "https://release-assets.githubusercontent.com/foo.apk"}) {
            assertTrue(ok, AppUpdater.isTrustedDownloadHost(ok));
        }
        for (String bad : new String[] {
                null, "", "http://github.com/a", "https://evil.example/app.apk",
                "https://github.com.evil.example/app.apk",
                "https://evilgithubusercontent.com/app.apk",
                "https://user:pass@github.com/app.apk",
                "https://github.com:8443/app.apk"}) {
            assertFalse(String.valueOf(bad), AppUpdater.isTrustedDownloadHost(bad));
        }
    }
}
