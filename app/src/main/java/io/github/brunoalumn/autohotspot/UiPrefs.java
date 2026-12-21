// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONObject;

/** UI-only state that must survive theme changes, folds and process death. */
final class UiPrefs {
    private static final String PREFS = "autohotspot_ui";
    private static final String KEY_PENDING_RELEASE = "pending_release";
    private static final String KEY_DISMISSED_TAG = "dismissed_tag";
    private static final String KEY_ROUTINE_VERIFIED = "routine_verified";
    private static final String KEY_LAST_WAKE_ADDRESS = "last_wake_address";
    private static final String KEY_LAST_WAKE_TIME_MS = "last_wake_time_ms";
    private static final String KEY_QS_TILE_ADDED = "qs_tile_added";

    private UiPrefs() {}

    static void savePendingRelease(Context context, AppUpdater.ReleaseInfo r) {
        if (r == null) {
            prefs(context).edit().remove(KEY_PENDING_RELEASE).apply();
            return;
        }
        try {
            JSONObject o = new JSONObject();
            o.put("tag", r.tagName);
            o.put("version", r.versionName);
            o.put("asset", r.assetName);
            o.put("url", r.downloadUrl);
            o.put("notes", r.releaseNotes);
            o.put("html", r.htmlUrl);
            prefs(context).edit().putString(KEY_PENDING_RELEASE, o.toString()).apply();
        } catch (Throwable ignored) {}
    }

    /** The cached release, or null once this version (or a newer one) is installed. */
    static AppUpdater.ReleaseInfo pendingRelease(Context context, String installedVersion) {
        String raw = prefs(context).getString(KEY_PENDING_RELEASE, null);
        if (raw == null) return null;
        try {
            JSONObject o = new JSONObject(raw);
            AppUpdater.ReleaseInfo r = new AppUpdater.ReleaseInfo(
                    o.optString("tag"), o.optString("version"), o.optString("asset"),
                    o.optString("url"), o.optString("notes"), o.optString("html"));
            return AppUpdater.isNewerVersion(r.versionName, installedVersion) ? r : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    static String dismissedTag(Context context) {
        return prefs(context).getString(KEY_DISMISSED_TAG, "");
    }

    static void setDismissedTag(Context context, String tag) {
        prefs(context).edit().putString(KEY_DISMISSED_TAG, tag).apply();
    }

    static boolean isRoutineVerified(Context context) {
        return prefs(context).getBoolean(KEY_ROUTINE_VERIFIED, false);
    }

    static void setRoutineVerified(Context context, boolean verified) {
        prefs(context).edit().putBoolean(KEY_ROUTINE_VERIFIED, verified).apply();
    }

    static void recordWake(Context context, String btAddress, long nowMs) {
        prefs(context).edit()
                .putString(KEY_LAST_WAKE_ADDRESS, btAddress)
                .putLong(KEY_LAST_WAKE_TIME_MS, nowMs)
                .apply();
    }

    static void clearWake(Context context, String btAddress) {
        if (!btAddress.equalsIgnoreCase(prefs(context).getString(KEY_LAST_WAKE_ADDRESS, ""))) return;
        prefs(context).edit().remove(KEY_LAST_WAKE_ADDRESS).remove(KEY_LAST_WAKE_TIME_MS).apply();
    }

    /** When this phone last accepted a wake inside the 10-minute window, or 0. */
    static long activeWakeMs(Context context, String btAddress, long nowMs) {
        SharedPreferences p = prefs(context);
        if (!btAddress.equalsIgnoreCase(p.getString(KEY_LAST_WAKE_ADDRESS, ""))) return 0L;
        long at = p.getLong(KEY_LAST_WAKE_TIME_MS, 0L);
        return PeerUiModel.isWakeActive(at, nowMs) ? at : 0L;
    }

    static boolean isQsTileAdded(Context context) {
        return prefs(context).getBoolean(KEY_QS_TILE_ADDED, false);
    }

    static void setQsTileAdded(Context context, boolean added) {
        if (isQsTileAdded(context) == added) return;
        prefs(context).edit().putBoolean(KEY_QS_TILE_ADDED, added).apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
