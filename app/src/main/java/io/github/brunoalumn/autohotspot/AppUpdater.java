// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import androidx.core.content.FileProvider;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Checks GitHub Releases for Bruno-Alumn/AutoHotspot and downloads/installs newer signed APKs.
 */
final class AppUpdater {
    private static final String TAG = "AutoHotspotUpdater";
    static final String REPO = "Bruno-Alumn/AutoHotspot";
    static final String RELEASES_PAGE = "https://github.com/" + REPO + "/releases";
    private static final String LATEST_RELEASE_API =
            "https://api.github.com/repos/" + REPO + "/releases/latest";

    private static final String PREFS = "autohotspot_updater";
    private static final String KEY_LAST_CHECK_MS = "last_check_ms";
    private static final long AUTO_CHECK_COOLDOWN_MS = 2L * 60L * 60L * 1000L; // 2 hours
    static final int MAX_JSON_BYTES = 1024 * 1024;
    static final long MAX_APK_BYTES = 50L * 1024 * 1024;

    private static final ExecutorService NET = Executors.newSingleThreadExecutor();
    private static volatile Handler mainHandler;

    private static Handler main() {
        Handler h = mainHandler;
        if (h == null) {
            h = new Handler(Looper.getMainLooper());
            mainHandler = h;
        }
        return h;
    }

    static final class ReleaseInfo {
        final String tagName;
        final String versionName;
        final String assetName;
        final String downloadUrl;
        final String releaseNotes;
        final String htmlUrl;

        ReleaseInfo(String tagName, String versionName, String assetName,
                    String downloadUrl, String releaseNotes, String htmlUrl) {
            this.tagName = tagName;
            this.versionName = versionName;
            this.assetName = assetName;
            this.downloadUrl = downloadUrl;
            this.releaseNotes = releaseNotes;
            this.htmlUrl = htmlUrl;
        }
    }

    interface CheckCallback {
        void onUpdateAvailable(ReleaseInfo release);
        void onUpToDate(String currentVersion);
        void onError(String message);
    }

    interface DownloadCallback {
        void onProgress(int percent);
        void onReadyToInstall(Intent installIntent);
        void onPermissionRequired();
        void onError(String message);
    }

    private AppUpdater() {}

    static String installedVersionName(Context context) {
        try {
            PackageInfo pi = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            return pi.versionName == null ? "0.0.0" : pi.versionName;
        } catch (Throwable ignored) {
            return "0.0.0";
        }
    }

    static void checkForUpdate(Context context, boolean force, CheckCallback callback) {
        Context app = context.getApplicationContext();
        SharedPreferences prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();
        long since = now - prefs.getLong(KEY_LAST_CHECK_MS, 0L);
        if (!force && since >= 0L && since < AUTO_CHECK_COOLDOWN_MS) {
            return;
        }
        String currentVersion = installedVersionName(app);
        NET.execute(() -> {
            try {
                String json = fetchText(LATEST_RELEASE_API);
                ReleaseInfo latest = parseLatestRelease(json);
                prefs.edit().putLong(KEY_LAST_CHECK_MS, System.currentTimeMillis()).apply();
                if (latest != null && isNewerVersion(latest.versionName, currentVersion)) {
                    main().post(() -> callback.onUpdateAvailable(latest));
                } else {
                    main().post(() -> callback.onUpToDate(currentVersion));
                }
            } catch (Exception e) {
                Log.w(TAG, "Update check failed", e);
                main().post(() -> callback.onError("Couldn't reach GitHub right now."));
            }
        });
    }

    static void downloadAndInstall(Activity activity, ReleaseInfo release, DownloadCallback callback) {
        if (!activity.getPackageManager().canRequestPackageInstalls()) {
            Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + activity.getPackageName()));
            activity.startActivity(intent);
            main().post(callback::onPermissionRequired);
            return;
        }
        Context app = activity.getApplicationContext();
        if (!isTrustedReleaseUrl(release.downloadUrl)) {
            main().post(() -> callback.onError("Untrusted update download link."));
            return;
        }
        NET.execute(() -> {
            HttpURLConnection conn = null;
            File target = null;
            try {
                File dir = new File(app.getCacheDir(), "updates");
                if (!dir.exists() && !dir.mkdirs()) {
                    throw new IOException("Could not create updates cache folder");
                }
                File[] oldFiles = dir.listFiles();
                if (oldFiles != null) {
                    for (File f : oldFiles) {
                        //noinspection ResultOfMethodCallIgnored
                        f.delete();
                    }
                }
                String safeName = release.assetName.replaceAll("[^A-Za-z0-9._-]", "_");
                if (!safeName.endsWith(".apk")) safeName = "AutoHotspot-update.apk";
                target = new File(dir, safeName);

                conn = openFollowingRedirects(release.downloadUrl, "application/octet-stream");
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    throw new IOException("HTTP " + code);
                }
                long total = conn.getContentLengthLong();
                if (total > MAX_APK_BYTES) {
                    throw new IOException("APK exceeds maximum allowed size");
                }
                long downloaded = 0L;
                int lastPct = -1;
                byte[] buf = new byte[16384];
                try (InputStream in = new BufferedInputStream(conn.getInputStream());
                     FileOutputStream out = new FileOutputStream(target)) {
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        downloaded += n;
                        if (downloaded > MAX_APK_BYTES) {
                            throw new IOException("APK exceeds maximum allowed size");
                        }
                        out.write(buf, 0, n);
                        if (total > 0) {
                            int pct = (int) Math.min(100, (downloaded * 100L) / total);
                            if (pct != lastPct) {
                                lastPct = pct;
                                final int report = pct;
                                main().post(() -> callback.onProgress(report));
                            }
                        }
                    }
                    out.flush();
                }
                if (downloaded <= 0L || (total > 0L && downloaded != total)) {
                    throw new IOException("Incomplete download (" + downloaded + "/" + total + ")");
                }

                Uri apkUri = FileProvider.getUriForFile(
                        app, app.getPackageName() + ".fileprovider", target);
                Intent install = new Intent(Intent.ACTION_VIEW);
                install.setDataAndType(apkUri, "application/vnd.android.package-archive");
                install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                main().post(() -> callback.onReadyToInstall(install));
            } catch (Exception e) {
                if (target != null && target.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    target.delete();
                }
                Log.w(TAG, "Update download failed", e);
                main().post(() -> callback.onError("Download failed — try again when online."));
            } finally {
                if (conn != null) conn.disconnect();
            }
        });
    }

    /** True only for https://github.com/Bruno-Alumn/AutoHotspot/releases[/*] without traversal. */
    static boolean isTrustedReleaseUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) return false;
        try {
            URI uri = URI.create(rawUrl.trim());
            if (!"https".equalsIgnoreCase(uri.getScheme())) return false;
            if (!"github.com".equalsIgnoreCase(uri.getHost())) return false;
            if (uri.getUserInfo() != null || uri.getPort() != -1) return false;
            String path = uri.getPath();
            if (path == null) return false;
            for (String segment : path.split("/")) {
                if ("..".equals(segment)) return false;
            }
            String lower = path.toLowerCase(Locale.ROOT);
            String allowed = "/" + REPO.toLowerCase(Locale.ROOT) + "/releases";
            return lower.equals(allowed) || lower.startsWith(allowed + "/");
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    static ReleaseInfo parseLatestRelease(String rawJson) {
        if (rawJson == null || rawJson.trim().isEmpty()) return null;
        try {
            JSONObject obj = new JSONObject(rawJson);
            if (obj.optBoolean("draft", false) || obj.optBoolean("prerelease", false)) return null;
            String tag = RelayWire.optString(obj, "tag_name").trim();
            if (tag.isEmpty()) return null;
            String version = normalizeVersion(tag);
            String notes = RelayWire.optString(obj, "body").trim();
            String rawHtmlUrl = RelayWire.optString(obj, "html_url").trim();
            String htmlUrl = isTrustedReleaseUrl(rawHtmlUrl) ? rawHtmlUrl : RELEASES_PAGE;

            JSONArray assets = obj.optJSONArray("assets");
            if (assets == null) return null;
            for (int i = 0; i < assets.length(); i++) {
                JSONObject asset = assets.optJSONObject(i);
                if (asset == null) continue;
                String name = RelayWire.optString(asset, "name").trim();
                String url = RelayWire.optString(asset, "browser_download_url").trim();
                if (name.toLowerCase(Locale.ROOT).endsWith(".apk") && isTrustedReleaseUrl(url)) {
                    return new ReleaseInfo(tag, version, name, url, notes, htmlUrl);
                }
            }
            return null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    static String normalizeVersion(String raw) {
        if (raw == null) return "0.0.0";
        String s = raw.trim();
        if (s.startsWith("v") || s.startsWith("V")) {
            s = s.substring(1);
        }
        return s.trim();
    }

    static boolean isNewerVersion(String candidate, String current) {
        int[] a = parseVersionParts(candidate);
        int[] b = parseVersionParts(current);
        int len = Math.max(a.length, b.length);
        for (int i = 0; i < len; i++) {
            int av = i < a.length ? a[i] : 0;
            int bv = i < b.length ? b[i] : 0;
            if (av != bv) return av > bv;
        }
        return false;
    }

    private static int[] parseVersionParts(String version) {
        String clean = normalizeVersion(version);
        int dash = clean.indexOf('-');
        if (dash >= 0) clean = clean.substring(0, dash);
        int plus = clean.indexOf('+');
        if (plus >= 0) clean = clean.substring(0, plus);
        if (clean.isEmpty()) return new int[] {0};
        String[] rawParts = clean.split("\\.");
        int[] out = new int[rawParts.length];
        for (int i = 0; i < rawParts.length; i++) {
            try {
                out[i] = Integer.parseInt(rawParts[i].replaceAll("[^0-9]", ""));
            } catch (NumberFormatException ignored) {
                out[i] = 0;
            }
        }
        return out;
    }

    /** True only for HTTPS GitHub / GitHub CDN hosts used by release API & asset redirects. */
    static boolean isTrustedDownloadHost(String rawUrl) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) return false;
        try {
            URI uri = URI.create(rawUrl.trim());
            if (!"https".equalsIgnoreCase(uri.getScheme())) return false;
            if (uri.getUserInfo() != null) return false;
            int port = uri.getPort();
            if (port != -1 && port != 443) return false;
            String host = uri.getHost();
            if (host == null) return false;
            String lower = host.toLowerCase(Locale.ROOT);
            return lower.equals("github.com")
                    || lower.endsWith(".github.com")
                    || lower.endsWith(".githubusercontent.com");
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String fetchText(String url) throws IOException {
        HttpURLConnection conn = openFollowingRedirects(url, "application/vnd.github+json");
        try {
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP " + code);
            }
            try (InputStream in = new BufferedInputStream(conn.getInputStream());
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                int total = 0;
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    if (total > MAX_JSON_BYTES) {
                        throw new IOException("Release metadata exceeds size limit");
                    }
                    out.write(buf, 0, n);
                }
                return out.toString(StandardCharsets.UTF_8.name());
            }
        } finally {
            conn.disconnect();
        }
    }

    private static HttpURLConnection openFollowingRedirects(String startUrl, String accept) throws IOException {
        String current = startUrl;
        for (int hop = 0; hop < 5; hop++) {
            if (!isTrustedDownloadHost(current)) {
                throw new IOException("Untrusted update host");
            }
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(15000);
            conn.setRequestProperty("Accept", accept);
            conn.setRequestProperty("User-Agent", "AutoHotspot-Android");
            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) {
                    throw new IOException("Redirect without Location");
                }
                String resolved = new URL(new URL(current), loc).toString();
                if (!isTrustedDownloadHost(resolved)) {
                    throw new IOException("Untrusted redirect host");
                }
                current = resolved;
                continue;
            }
            return conn;
        }
        throw new IOException("Too many redirects");
    }
}
