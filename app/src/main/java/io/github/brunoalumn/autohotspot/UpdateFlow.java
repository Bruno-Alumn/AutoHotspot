// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Process-wide, main-thread-only state of the update check and download. It outlives the screens,
 * so folding, a theme change or moving between Home and Settings mid-download loses nothing.
 */
final class UpdateFlow {
    interface Listener {
        void onUpdateChanged();
        void onUpdateMessage(String message, boolean error);
    }

    private static final List<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    private static boolean checking;
    private static boolean downloading;
    private static int percent;
    /** A result that arrived while no screen was in front; the next one shows it. */
    private static String heldMessage;
    private static boolean heldIsError;
    /** An APK installer intent deferred while the app was backgrounded (avoids Android BAL block). */
    private static Intent pendingInstall;

    private UpdateFlow() {}

    /** Register only while in front, so a message never lands on a screen nobody sees. */
    static void addListener(Listener listener) {
        if (!LISTENERS.contains(listener)) LISTENERS.add(listener);
        listener.onUpdateChanged();
        String message = heldMessage;
        heldMessage = null;
        if (message != null) listener.onUpdateMessage(message, heldIsError);
        if (pendingInstall != null && listener instanceof Activity) {
            Intent install = pendingInstall;
            pendingInstall = null;
            launchInstaller((Activity) listener, install);
        }
    }

    static void removeListener(Listener listener) {
        LISTENERS.remove(listener);
    }

    /** A check the user asked for is running; automatic ones stay silent. */
    static boolean isChecking() {
        return checking;
    }

    static boolean isDownloading() {
        return downloading;
    }

    static int downloadPercent() {
        return percent;
    }

    static AppUpdater.ReleaseInfo pending(Context context) {
        return UiPrefs.pendingRelease(context, AppUpdater.installedVersionName(context));
    }

    static boolean isDismissed(Context context, AppUpdater.ReleaseInfo release) {
        return release != null && release.tagName.equals(UiPrefs.dismissedTag(context));
    }

    static void dismiss(Context context) {
        AppUpdater.ReleaseInfo release = pending(context);
        if (release != null) UiPrefs.setDismissedTag(context, release.tagName);
        notifyChanged();
    }

    static void check(Context context, boolean manual) {
        if (manual) {
            if (checking) return;
            checking = true;
            notifyChanged();
        }
        Context app = context.getApplicationContext();
        AppUpdater.checkForUpdate(app, manual, new AppUpdater.CheckCallback() {
            @Override
            public void onUpdateAvailable(AppUpdater.ReleaseInfo release) {
                if (manual) checking = false;
                UiPrefs.savePendingRelease(app, release);
                if (manual) UiPrefs.setDismissedTag(app, "");
                notifyChanged();
            }

            @Override
            public void onUpToDate(String currentVersion) {
                if (manual) checking = false;
                UiPrefs.savePendingRelease(app, null);
                notifyChanged();
                if (manual) say("You have the latest version, " + currentVersion + ".", false);
            }

            @Override
            public void onError(String message) {
                if (manual) checking = false;
                notifyChanged();
                if (manual) say(message, true);
            }
        });
    }

    static void download(Activity activity) {
        AppUpdater.ReleaseInfo release = pending(activity);
        if (release == null || downloading) return;
        downloading = true;
        percent = 0;
        notifyChanged();
        try {
            AppUpdater.downloadAndInstall(activity, release, new AppUpdater.DownloadCallback() {
                @Override
                public void onProgress(int value) {
                    percent = value;
                    notifyChanged();
                }

                @Override
                public void onReadyToInstall(Intent installIntent) {
                    downloading = false;
                    notifyChanged();
                    Activity foreground = activeActivity();
                    if (foreground != null) {
                        launchInstaller(foreground, installIntent);
                    } else {
                        pendingInstall = installIntent;
                    }
                }

                @Override
                public void onPermissionRequired() {
                    downloading = false;
                    notifyChanged();
                    say("Allow AutoHotspot to install apps, then tap Update again.", false);
                }

                @Override
                public void onError(String message) {
                    downloading = false;
                    notifyChanged();
                    say(message, true);
                }
            });
        } catch (RuntimeException e) {
            downloading = false;
            notifyChanged();
            say("Couldn't start update download.", true);
        }
    }

    /** The first line of the release notes that says something, without its Markdown. */
    static String firstLine(String notes) {
        if (notes == null) return "";
        for (String line : notes.split("\\r?\\n")) {
            String trimmed = line.replaceAll("^[#*\\-\\s]+", "").replace("**", "").trim();
            if (!trimmed.isEmpty()) return trimmed;
        }
        return "";
    }

    private static Activity activeActivity() {
        for (Listener l : LISTENERS) {
            if (l instanceof Activity) {
                Activity a = (Activity) l;
                if (!a.isFinishing() && !a.isDestroyed()) return a;
            }
        }
        return null;
    }

    private static void launchInstaller(Activity activity, Intent install) {
        try {
            activity.startActivity(install);
        } catch (Throwable t) {
            say("Downloaded update, but couldn't open the installer.", true);
        }
    }

    private static void say(String message, boolean error) {
        if (LISTENERS.isEmpty()) {
            heldMessage = message;
            heldIsError = error;
            return;
        }
        for (Listener l : LISTENERS) l.onUpdateMessage(message, error);
    }

    private static void notifyChanged() {
        for (Listener l : LISTENERS) l.onUpdateChanged();
    }
}
