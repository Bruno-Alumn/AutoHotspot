// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.Manifest;
import android.app.Activity;
import android.app.StatusBarManager;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Icon;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.core.content.ContextCompat;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Clean, fast, human-friendly Material 3 screen for AutoHotspot.
 * Install the same APK across your OPPO Find N5, Galaxy S24 Ultra, and Galaxy Z Flip5.
 */
public final class MainActivity extends Activity {
    private static final int REQ_PERMS = 2001;
    private static final String SAMSUNG_ROUTINES_PKG = "com.samsung.android.app.routines";

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private Runnable clearBannerRunnable;

    private LinearLayout rootContent;
    private LinearLayout alertBanner;
    private TextView alertTitle;
    private TextView alertSubtitle;
    private MaterialButton alertAction;

    private LinearLayout feedbackPill;
    private TextView feedbackText;

    private LinearLayout updateBanner;
    private TextView updateTitle;
    private TextView updateSubtitle;
    private MaterialButton updateAction;
    private AppUpdater.ReleaseInfo pendingRelease;
    private boolean downloadingUpdate;
    private TextView checkUpdateBtn;

    private LinearLayout peerListContainer;
    private TextView hostBadge;
    private ImageView hostIcon;
    private FrameLayout hostIconBg;
    private TextView hostStatus;
    private MaterialSwitch hostSwitch;

    private LinearLayout guideContent;
    private ImageView guideChevron;
    private boolean guideExpanded;

    private String busyPeerAddress;
    private String lastAwakenedAddress;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setDecorFitsSystemWindows(false);
        guideExpanded = isSamsungRoutinesInstalled() && !HotspotPeerStore.isHostEnabled(this);
        requestMissingPermissions();
        setContentView(buildUi());
        refreshUi();
        checkForUpdates(false);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshUi();
    }

    @Override
    protected void onDestroy() {
        if (clearBannerRunnable != null) mainHandler.removeCallbacks(clearBannerRunnable);
        super.onDestroy();
    }

    private void requestMissingPermissions() {
        List<String> needed = missingPermissions();
        if (!needed.isEmpty()) {
            requestPermissions(needed.toArray(new String[0]), REQ_PERMS);
        }
    }

    private List<String> missingPermissions() {
        List<String> needed = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.BLUETOOTH_CONNECT);
        }
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.BLUETOOTH_SCAN);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        return needed;
    }

    private boolean isBluetoothEnabled() {
        BluetoothManager bm = getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
        return adapter != null && adapter.isEnabled();
    }

    private boolean isSamsungRoutinesInstalled() {
        try {
            return getPackageManager().getLaunchIntentForPackage(SAMSUNG_ROUTINES_PKG) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private View buildUi() {
        int surface = c(R.color.surface);
        int onSurface = c(R.color.on_surface);
        int onSurfaceVariant = c(R.color.on_surface_variant);
        int primary = c(R.color.primary);
        int onPrimary = c(R.color.on_primary);
        int primaryContainer = c(R.color.primary_container);
        int onPrimaryContainer = c(R.color.on_primary_container);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setOverScrollMode(View.OVER_SCROLL_ALWAYS);
        scroll.setBackgroundColor(surface);

        rootContent = col();
        rootContent.setPadding(dp(20), dp(20), dp(20), dp(32));
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
            rootContent.setPadding(dp(20), bars.top + dp(18), dp(20), bars.bottom + dp(28));
            return insets;
        });

        // ── Top Header ──
        LinearLayout header = row(Gravity.CENTER_VERTICAL);
        FrameLayout brandBadge = iconCircle(R.drawable.ic_hotspot_tile, 44, 22, primary, onPrimary, 14);
        LinearLayout.LayoutParams brandLp = new LinearLayout.LayoutParams(dp(44), dp(44));
        brandLp.setMarginEnd(dp(14));
        header.addView(brandBadge, brandLp);

        LinearLayout titleCol = col();
        TextView title = txt("AutoHotspot", 24, onSurface, Typeface.BOLD);
        title.setLetterSpacing(-0.025f);
        titleCol.addView(title);
        TextView subtitle = txt("Instant hotspot across your phones", 13.5f, onSurfaceVariant, Typeface.NORMAL);
        titleCol.addView(subtitle, margins(0, 1, 0, 0));
        header.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        FrameLayout btIconBtn = circleActionButton(R.drawable.ic_bluetooth, c(R.color.surface_high), onSurfaceVariant,
                "Bluetooth settings", v -> startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)));
        header.addView(btIconBtn, new LinearLayout.LayoutParams(dp(40), dp(40)));
        rootContent.addView(header, margins(0, 0, 0, 20));

        // ── Contextual Readiness Banner (hidden when everything is ready) ──
        alertBanner = row(Gravity.CENTER_VERTICAL);
        alertBanner.setPadding(dp(16), dp(12), dp(12), dp(12));
        alertBanner.setBackground(pillBg(c(R.color.warning_container), 18));
        alertBanner.setVisibility(View.GONE);
        LinearLayout alertCopy = col();
        alertTitle = txt("", 14, c(R.color.warning), Typeface.BOLD);
        alertSubtitle = txt("", 12.5f, onSurfaceVariant, Typeface.NORMAL);
        alertCopy.addView(alertTitle);
        alertCopy.addView(alertSubtitle, margins(0, 1, 0, 0));
        alertBanner.addView(alertCopy, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        alertAction = btn("Fix", c(R.color.warning), Color.WHITE);
        alertAction.setTextSize(13f);
        alertAction.setPadding(dp(14), 0, dp(14), 0);
        alertBanner.addView(alertAction, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)));
        rootContent.addView(alertBanner, margins(0, 0, 0, 14));

        // ── Live Feedback Pill (only shown during / after actions) ──
        feedbackPill = row(Gravity.CENTER_VERTICAL);
        feedbackPill.setPadding(dp(16), dp(12), dp(16), dp(12));
        feedbackPill.setVisibility(View.GONE);
        feedbackPill.setOnClickListener(v -> hideFeedback());
        feedbackText = txt("", 13.5f, onPrimaryContainer, Typeface.BOLD);
        feedbackText.setLineSpacing(dp(1.5f), 1.15f);
        feedbackPill.addView(feedbackText, matchWrap());
        rootContent.addView(feedbackPill, margins(0, 0, 0, 14));

        // ── Update Available Card (only shown when a newer GitHub release exists) ──
        updateBanner = row(Gravity.CENTER_VERTICAL);
        updateBanner.setPadding(dp(16), dp(13), dp(12), dp(13));
        updateBanner.setBackground(pillBg(primaryContainer, 20));
        updateBanner.setVisibility(View.GONE);
        LinearLayout updateCopy = col();
        updateTitle = txt("", 14.5f, onPrimaryContainer, Typeface.BOLD);
        updateSubtitle = txt("", 12.5f, onPrimaryContainer, Typeface.NORMAL);
        updateSubtitle.setAlpha(0.82f);
        updateSubtitle.setMaxLines(2);
        updateSubtitle.setEllipsize(TextUtils.TruncateAt.END);
        updateCopy.addView(updateTitle);
        updateCopy.addView(updateSubtitle, margins(0, 2, 10, 0));
        updateBanner.addView(updateCopy, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        updateAction = btn("Update", primary, onPrimary);
        updateAction.setTextSize(13f);
        updateAction.setCornerRadius(dp(18));
        updateAction.setPadding(dp(14), 0, dp(14), 0);
        updateAction.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
            startPendingUpdate();
        });
        updateBanner.addView(updateAction, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)));
        rootContent.addView(updateBanner, margins(0, 0, 0, 14));

        // ── Section 1: Your phones ──
        LinearLayout phonesHeader = row(Gravity.CENTER_VERTICAL);
        TextView phonesTitle = txt("Your phones", 15, onSurface, Typeface.BOLD);
        phonesHeader.addView(phonesTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        MaterialButton addPhoneMini = btn("+ Add phone", primaryContainer, onPrimaryContainer);
        addPhoneMini.setTextSize(13f);
        addPhoneMini.setCornerRadius(dp(18));
        addPhoneMini.setPadding(dp(14), 0, dp(14), 0);
        addPhoneMini.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
            showPairedBluetoothPicker();
        });
        phonesHeader.addView(addPhoneMini, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)));
        rootContent.addView(phonesHeader, margins(4, 2, 2, 10));

        MaterialCardView peersCard = card();
        peerListContainer = col();
        peersCard.addView(peerListContainer, matchWrap());
        rootContent.addView(peersCard, margins(0, 0, 0, 12));

        // ── Compact Quick Settings Tile Card ──
        MaterialCardView tileCard = card();
        LinearLayout tileRow = row(Gravity.CENTER_VERTICAL);
        tileRow.setPadding(dp(16), dp(13), dp(14), dp(13));
        tileRow.setBackground(rippleBg(Color.TRANSPARENT, c(R.color.surface_high), 24));
        tileRow.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
            requestAddTile();
        });

        FrameLayout tileIcon = iconCircle(R.drawable.ic_tile, 38, 19, c(R.color.surface_high), primary, 12);
        LinearLayout.LayoutParams tilp = new LinearLayout.LayoutParams(dp(38), dp(38));
        tilp.setMarginEnd(dp(12));
        tileRow.addView(tileIcon, tilp);

        LinearLayout tileCopy = col();
        tileCopy.addView(txt("Quick Settings tile", 14.5f, onSurface, Typeface.BOLD));
        tileCopy.addView(txt("Wake a phone right from your shade", 12.5f, onSurfaceVariant, Typeface.NORMAL),
                margins(0, 1, 0, 0));
        tileRow.addView(tileCopy, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView addTag = txt("Add", 13, primary, Typeface.BOLD);
        addTag.setPadding(dp(12), dp(6), dp(12), dp(6));
        addTag.setBackground(pillBg(primaryContainer, 14));
        tileRow.addView(addTag);
        tileCard.addView(tileRow);
        rootContent.addView(tileCard, margins(0, 0, 0, 24));

        // ── Section 2: Share this phone (Host Mode) ──
        LinearLayout shareHeader = row(Gravity.CENTER_VERTICAL);
        shareHeader.addView(txt("Share this phone", 15, onSurface, Typeface.BOLD),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        hostBadge = txt("Off", 11.5f, onSurfaceVariant, Typeface.BOLD);
        hostBadge.setPadding(dp(10), dp(4), dp(10), dp(4));
        hostBadge.setBackground(pillBg(c(R.color.surface_high), 12));
        shareHeader.addView(hostBadge);
        rootContent.addView(shareHeader, margins(4, 0, 2, 10));

        MaterialCardView hostCard = card();
        LinearLayout hostBody = col();
        hostBody.setPadding(dp(16), dp(16), dp(16), dp(16));

        LinearLayout hostRow = row(Gravity.CENTER_VERTICAL);
        hostIconBg = new FrameLayout(this);
        hostIconBg.setBackground(pillBg(c(R.color.surface_high), 22));
        hostIcon = new ImageView(this);
        hostIcon.setImageResource(R.drawable.ic_bolt);
        hostIcon.setColorFilter(onSurfaceVariant);
        FrameLayout.LayoutParams iconLp = new FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER);
        hostIconBg.addView(hostIcon, iconLp);
        LinearLayout.LayoutParams hIconLp = new LinearLayout.LayoutParams(dp(42), dp(42));
        hIconLp.setMarginEnd(dp(13));
        hostRow.addView(hostIconBg, hIconLp);

        LinearLayout hostCopy = col();
        hostCopy.addView(txt("Allow remote wake", 15.5f, onSurface, Typeface.BOLD));
        hostStatus = txt("Turn on for phones that share mobile data", 12.5f, onSurfaceVariant, Typeface.NORMAL);
        hostStatus.setLineSpacing(dp(1), 1.15f);
        hostCopy.addView(hostStatus, margins(0, 2, 8, 0));
        hostRow.addView(hostCopy, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        hostSwitch = new MaterialSwitch(this);
        hostSwitch.setChecked(HotspotPeerStore.isHostEnabled(this));
        hostSwitch.setOnCheckedChangeListener((b, checked) -> {
            b.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
            HotspotPeerStore.setHostEnabled(this, checked);
            if (checked) {
                if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                        != PackageManager.PERMISSION_GRANTED) {
                    requestMissingPermissions();
                    showFeedback("Allow Bluetooth first, then turn this back on.", false, false);
                    HotspotPeerStore.setHostEnabled(this, false);
                    b.setChecked(false);
                    return;
                }
                HotspotHostService.start(this);
            } else {
                HotspotHostService.stop(this);
            }
            refreshHostUi();
        });
        hostRow.addView(hostSwitch);
        hostBody.addView(hostRow, matchWrap());

        // ── Divider ──
        hostBody.addView(hairline(), margins(0, 14, 0, 10));

        // ── Collapsible Samsung Routine Guide ──
        LinearLayout guideToggle = row(Gravity.CENTER_VERTICAL);
        guideToggle.setPadding(dp(4), dp(4), dp(4), dp(4));
        guideToggle.setBackground(rippleBg(Color.TRANSPARENT, c(R.color.surface_high), 12));
        TextView guideTitle = txt("Samsung Routine setup", 13.5f, onSurface, Typeface.BOLD);
        guideToggle.addView(guideTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        guideChevron = new ImageView(this);
        guideChevron.setImageResource(R.drawable.ic_chevron_down);
        guideChevron.setColorFilter(onSurfaceVariant);
        guideChevron.setRotation(guideExpanded ? 180f : 0f);
        guideToggle.addView(guideChevron, new LinearLayout.LayoutParams(dp(20), dp(20)));
        guideToggle.setOnClickListener(v -> {
            guideExpanded = !guideExpanded;
            guideContent.setVisibility(guideExpanded ? View.VISIBLE : View.GONE);
            guideChevron.animate().rotation(guideExpanded ? 180f : 0f).setDuration(180).start();
        });
        hostBody.addView(guideToggle, matchWrap());

        guideContent = col();
        guideContent.setPadding(dp(12), dp(12), dp(12), dp(12));
        guideContent.setBackground(pillBg(c(R.color.surface_high), 16));
        guideContent.setVisibility(guideExpanded ? View.VISIBLE : View.GONE);

        guideContent.addView(stepRow("1", "Open Modes & Routines → Routines → +"), margins(0, 0, 0, 10));
        guideContent.addView(stepRow("2", "If: Notification received from AutoHotspot with keyword below"), margins(0, 0, 0, 10));
        guideContent.addView(stepRow("3", "Then: Connections → Mobile Hotspot → Turn on"), margins(0, 0, 0, 12));

        // Tap-to-copy keyword chips
        LinearLayout chipsRow = row(Gravity.CENTER_VERTICAL);
        chipsRow.addView(copyChip(HotspotProtocol.CMD_ON, "Turn on"), wrapMargins(0, 0, 8, 0));
        chipsRow.addView(copyChip(HotspotProtocol.CMD_OFF, "Turn off (optional)"), wrapMargins(0, 0, 0, 0));
        guideContent.addView(chipsRow, matchWrap());

        hostBody.addView(guideContent, margins(0, 8, 0, 0));

        // ── Host Action Buttons ──
        LinearLayout hostActions = row(Gravity.CENTER_VERTICAL);
        boolean hasRoutines = isSamsungRoutinesInstalled();
        if (hasRoutines) {
            MaterialButton openRoutines = btn("Open Routines", primaryContainer, onPrimaryContainer);
            openRoutines.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
                openSamsungRoutines();
            });
            LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, dp(42), 1.1f);
            lp1.setMarginEnd(dp(8));
            hostActions.addView(openRoutines, lp1);
        }

        MaterialButton testTrigger = btn("Test hotspot",
                hasRoutines ? c(R.color.surface_high) : primaryContainer,
                hasRoutines ? onSurface : onPrimaryContainer);
        testTrigger.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
            HotspotHostService.postTriggerNotification(this, HotspotProtocol.CMD_ON, "Test");
            showFeedback("Test signal sent — your Mobile Hotspot should switch on now.", true, false);
        });
        hostActions.addView(testTrigger, new LinearLayout.LayoutParams(0, dp(42), 1f));
        hostBody.addView(hostActions, margins(0, 14, 0, 0));

        hostCard.addView(hostBody);
        rootContent.addView(hostCard, margins(0, 0, 0, 12));

        // Subtle calm footer with version & manual update check
        TextView footer = txt("Works over direct encrypted Bluetooth between your paired phones.",
                12, onSurfaceVariant, Typeface.NORMAL);
        footer.setGravity(Gravity.CENTER);
        footer.setAlpha(0.75f);
        rootContent.addView(footer, margins(8, 6, 8, 8));

        LinearLayout versionRow = row(Gravity.CENTER);
        TextView verLabel = txt("v" + AppUpdater.installedVersionName(this),
                12, onSurfaceVariant, Typeface.NORMAL);
        verLabel.setAlpha(0.75f);
        versionRow.addView(verLabel);

        TextView dot = txt("  ·  ", 12, onSurfaceVariant, Typeface.NORMAL);
        dot.setAlpha(0.55f);
        versionRow.addView(dot);

        checkUpdateBtn = txt("Check for updates", 12.5f, primary, Typeface.BOLD);
        checkUpdateBtn.setPadding(dp(8), dp(6), dp(8), dp(6));
        checkUpdateBtn.setBackground(rippleBg(Color.TRANSPARENT, primaryContainer, 12));
        checkUpdateBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
            checkForUpdates(true);
        });
        versionRow.addView(checkUpdateBtn);
        rootContent.addView(versionRow, margins(0, 0, 0, 4));

        scroll.addView(rootContent);
        return scroll;
    }

    private void checkForUpdates(boolean manual) {
        if (manual) {
            if (checkUpdateBtn != null) {
                checkUpdateBtn.setText("Checking…");
                checkUpdateBtn.setEnabled(false);
            }
        }
        AppUpdater.checkForUpdate(this, manual, new AppUpdater.CheckCallback() {
            @Override
            public void onUpdateAvailable(AppUpdater.ReleaseInfo release) {
                resetCheckButton();
                pendingRelease = release;
                if (updateBanner != null && updateTitle != null && updateSubtitle != null) {
                    updateTitle.setText("Update available · " + release.tagName);
                    String firstNote = firstLine(release.releaseNotes);
                    updateSubtitle.setText(firstNote.isEmpty()
                            ? "Download and install the latest release from GitHub."
                            : firstNote);
                    updateBanner.setVisibility(View.VISIBLE);
                }
                if (manual) {
                    showFeedback("Found " + release.tagName + " — tap Update above.", true, false);
                }
            }

            @Override
            public void onUpToDate(String currentVersion) {
                resetCheckButton();
                if (manual) {
                    showFeedback("You're up to date (v" + currentVersion + ").", true, false);
                }
            }

            @Override
            public void onError(String message) {
                resetCheckButton();
                if (manual) {
                    showFeedback(message, false, false);
                }
            }
        });
    }

    private void resetCheckButton() {
        if (checkUpdateBtn != null) {
            checkUpdateBtn.setText("Check for updates");
            checkUpdateBtn.setEnabled(true);
        }
    }

    private void startPendingUpdate() {
        if (pendingRelease == null || downloadingUpdate) return;
        downloadingUpdate = true;
        if (updateAction != null) {
            updateAction.setEnabled(false);
            updateAction.setText("Starting…");
        }
        AppUpdater.downloadAndInstall(this, pendingRelease, new AppUpdater.DownloadCallback() {
            @Override
            public void onProgress(int percent) {
                if (updateAction != null) {
                    updateAction.setText(percent + "%");
                }
            }

            @Override
            public void onReadyToInstall() {
                downloadingUpdate = false;
                if (updateAction != null) {
                    updateAction.setEnabled(true);
                    updateAction.setText("Install");
                }
            }

            @Override
            public void onPermissionRequired() {
                downloadingUpdate = false;
                if (updateAction != null) {
                    updateAction.setEnabled(true);
                    updateAction.setText("Update");
                }
                showFeedback("Allow AutoHotspot to install apps, then tap Update again.", false, false);
            }

            @Override
            public void onError(String message) {
                downloadingUpdate = false;
                if (updateAction != null) {
                    updateAction.setEnabled(true);
                    updateAction.setText("Retry");
                }
                showFeedback(message, false, false);
            }
        });
    }

    private static String firstLine(String notes) {
        if (notes == null) return "";
        for (String line : notes.split("\\r?\\n")) {
            String trimmed = line.replaceAll("^[#*\\-\\s]+", "").trim();
            if (!trimmed.isEmpty()) return trimmed;
        }
        return "";
    }

    private void refreshUi() {
        refreshReadinessBanner();
        refreshHostUi();
        refreshPeersUi();
    }

    private void refreshReadinessBanner() {
        if (alertBanner == null) return;
        List<String> missing = missingPermissions();
        if (!missing.isEmpty()) {
            alertBanner.setVisibility(View.VISIBLE);
            alertTitle.setText("Permissions needed");
            alertSubtitle.setText("Allow Bluetooth & notifications so phones can wake each other.");
            alertAction.setText("Allow");
            alertAction.setOnClickListener(v -> requestMissingPermissions());
        } else if (!isBluetoothEnabled()) {
            alertBanner.setVisibility(View.VISIBLE);
            alertTitle.setText("Bluetooth is off");
            alertSubtitle.setText("Turn on Bluetooth to wake or share a hotspot.");
            alertAction.setText("Open");
            alertAction.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)));
        } else {
            alertBanner.setVisibility(View.GONE);
        }
    }

    private void refreshHostUi() {
        boolean hostOn = HotspotPeerStore.isHostEnabled(this);
        if (hostSwitch != null && hostSwitch.isChecked() != hostOn) {
            hostSwitch.setChecked(hostOn);
        }
        if (hostStatus != null) {
            hostStatus.setText(hostOn
                    ? "Ready · Paired phones can turn on your hotspot"
                    : "Turn on for phones that share mobile data");
            hostStatus.setTextColor(c(hostOn ? R.color.success : R.color.on_surface_variant));
        }
        if (hostBadge != null) {
            hostBadge.setText(hostOn ? "Ready" : "Off");
            hostBadge.setTextColor(c(hostOn ? R.color.success : R.color.on_surface_variant));
            hostBadge.setBackground(pillBg(c(hostOn ? R.color.success_container : R.color.surface_high), 12));
        }
        if (hostIconBg != null && hostIcon != null) {
            hostIconBg.setBackground(pillBg(c(hostOn ? R.color.success_container : R.color.surface_high), 22));
            hostIcon.setColorFilter(c(hostOn ? R.color.success : R.color.on_surface_variant));
        }
    }

    private void refreshPeersUi() {
        if (peerListContainer == null) return;
        peerListContainer.removeAllViews();
        List<HotspotPeerStore.Peer> peers = HotspotPeerStore.loadPeers(this);

        if (peers.isEmpty()) {
            LinearLayout empty = col();
            empty.setGravity(Gravity.CENTER_HORIZONTAL);
            empty.setPadding(dp(24), dp(28), dp(24), dp(26));

            FrameLayout emptyIcon = iconCircle(R.drawable.ic_phone, 52, 24,
                    c(R.color.primary_container), c(R.color.primary), 26);
            empty.addView(emptyIcon, new LinearLayout.LayoutParams(dp(52), dp(52)));

            TextView emptyTitle = txt("No phones added yet", 16, c(R.color.on_surface), Typeface.BOLD);
            emptyTitle.setGravity(Gravity.CENTER);
            empty.addView(emptyTitle, wrapMargins(0, 14, 0, 4));

            TextView emptyBody = txt(
                    "Pair another phone in Bluetooth, then add it here for one-tap hotspot.",
                    13.5f, c(R.color.on_surface_variant), Typeface.NORMAL);
            emptyBody.setGravity(Gravity.CENTER);
            emptyBody.setLineSpacing(dp(2), 1.18f);
            empty.addView(emptyBody, margins(8, 0, 8, 16));

            MaterialButton addBtn = btn("Add paired phone", c(R.color.primary), c(R.color.on_primary));
            addBtn.setPadding(dp(22), 0, dp(22), 0);
            addBtn.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
                showPairedBluetoothPicker();
            });
            empty.addView(addBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(42)));

            peerListContainer.addView(empty, matchWrap());
            return;
        }

        for (int i = 0; i < peers.size(); i++) {
            if (i > 0) {
                peerListContainer.addView(hairline(), margins(72, 0, 16, 0));
            }
            peerListContainer.addView(buildPeerRow(peers.get(i)), matchWrap());
        }
    }

    private View buildPeerRow(HotspotPeerStore.Peer peer) {
        boolean isBusy = peer.btAddress.equalsIgnoreCase(busyPeerAddress);
        boolean isWoken = peer.btAddress.equalsIgnoreCase(lastAwakenedAddress);

        LinearLayout row = row(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(14), dp(10), dp(14));

        int badgeBg = c(isWoken ? R.color.success_container : R.color.primary_container);
        int badgeFg = c(isWoken ? R.color.success : R.color.primary);
        FrameLayout avatar = iconCircle(R.drawable.ic_hotspot_tile, 44, 21, badgeBg, badgeFg, 22);
        LinearLayout.LayoutParams avLp = new LinearLayout.LayoutParams(dp(44), dp(44));
        avLp.setMarginEnd(dp(13));
        row.addView(avatar, avLp);

        LinearLayout info = col();
        TextView nameTv = txt(peer.name, 15.5f, c(R.color.on_surface), Typeface.BOLD);
        nameTv.setSingleLine(true);
        nameTv.setEllipsize(TextUtils.TruncateAt.END);
        info.addView(nameTv);

        String sub = peer.ssid.isEmpty() ? "Paired via Bluetooth" : "Wi-Fi · " + peer.ssid;
        if (isBusy) sub = "Waking hotspot…";
        TextView subTv = txt(sub, 12.5f,
                c(isBusy ? R.color.primary : (isWoken ? R.color.success : R.color.on_surface_variant)),
                Typeface.NORMAL);
        subTv.setSingleLine(true);
        subTv.setEllipsize(TextUtils.TruncateAt.END);
        info.addView(subTv, margins(0, 2, 8, 0));
        row.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        MaterialButton connectBtn = btn(
                isBusy ? "Waking…" : "Connect",
                c(isBusy ? R.color.primary_container : R.color.primary),
                c(isBusy ? R.color.on_primary_container : R.color.on_primary));
        connectBtn.setEnabled(!isBusy);
        connectBtn.setTextSize(13f);
        connectBtn.setCornerRadius(dp(19));
        connectBtn.setMinWidth(dp(84));
        connectBtn.setPadding(dp(14), 0, dp(14), 0);
        connectBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
            sendPeerCmd(peer, HotspotProtocol.CMD_ON);
        });
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38));
        cLp.setMarginEnd(dp(4));
        row.addView(connectBtn, cLp);

        FrameLayout moreBtn = circleActionButton(R.drawable.ic_more_vert, Color.TRANSPARENT,
                c(R.color.on_surface_variant), "More options", v -> showPeerMenu(v, peer));
        row.addView(moreBtn, new LinearLayout.LayoutParams(dp(38), dp(38)));

        return row;
    }

    private void showPeerMenu(View anchor, HotspotPeerStore.Peer peer) {
        PopupMenu menu = new PopupMenu(this, anchor, Gravity.END);
        menu.getMenu().add(0, 1, 0, "Turn off hotspot");
        menu.getMenu().add(0, 2, 1, "Check connection");
        menu.getMenu().add(0, 3, 2, "Edit details");
        menu.getMenu().add(0, 4, 3, "Remove phone");
        menu.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 1:
                    sendPeerCmd(peer, HotspotProtocol.CMD_OFF);
                    return true;
                case 2:
                    sendPeerCmd(peer, HotspotProtocol.CMD_PING);
                    return true;
                case 3:
                    showEditPeerDialog(peer);
                    return true;
                case 4:
                    HotspotPeerStore.removePeer(this, peer.btAddress);
                    if (peer.btAddress.equalsIgnoreCase(lastAwakenedAddress)) {
                        lastAwakenedAddress = null;
                    }
                    refreshPeersUi();
                    showFeedback("Removed " + peer.name + ".", true, false);
                    return true;
                default:
                    return false;
            }
        });
        menu.show();
    }

    private void sendPeerCmd(HotspotPeerStore.Peer peer, String cmd) {
        busyPeerAddress = peer.btAddress;
        refreshPeersUi();

        String workingMsg = HotspotProtocol.CMD_ON.equals(cmd)
                ? "Waking " + peer.name + "…"
                : HotspotProtocol.CMD_OFF.equals(cmd)
                ? "Turning off " + peer.name + "'s hotspot…"
                : "Checking " + peer.name + "…";
        showFeedback(workingMsg, true, true);

        HotspotClient.sendCommand(this, peer, cmd, (ok, msg) -> {
            busyPeerAddress = null;
            if (ok && HotspotProtocol.CMD_ON.equals(cmd)) {
                lastAwakenedAddress = peer.btAddress;
            } else if (ok && HotspotProtocol.CMD_OFF.equals(cmd)
                    && peer.btAddress.equalsIgnoreCase(lastAwakenedAddress)) {
                lastAwakenedAddress = null;
            }
            refreshPeersUi();
            showFeedback(msg, ok, false);
        });
    }

    private void showFeedback(String message, boolean positive, boolean inProgress) {
        if (feedbackPill == null || feedbackText == null) return;
        if (clearBannerRunnable != null) mainHandler.removeCallbacks(clearBannerRunnable);

        int bg = c(inProgress
                ? R.color.primary_container
                : (positive ? R.color.success_container : R.color.error_container));
        int fg = c(inProgress
                ? R.color.on_primary_container
                : (positive ? R.color.success : R.color.error));

        feedbackPill.setBackground(pillBg(bg, 16));
        feedbackText.setText(message);
        feedbackText.setTextColor(fg);
        if (feedbackPill.getVisibility() != View.VISIBLE) {
            feedbackPill.setAlpha(0f);
            feedbackPill.setVisibility(View.VISIBLE);
            feedbackPill.animate().alpha(1f).setDuration(160).start();
        }

        if (!inProgress && positive) {
            clearBannerRunnable = this::hideFeedback;
            mainHandler.postDelayed(clearBannerRunnable, 6000L);
        }
    }

    private void hideFeedback() {
        if (feedbackPill == null || feedbackPill.getVisibility() != View.VISIBLE) return;
        feedbackPill.animate().alpha(0f).setDuration(150).withEndAction(() ->
                feedbackPill.setVisibility(View.GONE)).start();
    }

    private void showPairedBluetoothPicker() {
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            requestMissingPermissions();
            return;
        }
        BluetoothManager bm = getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
        if (adapter == null || !adapter.isEnabled()) {
            showFeedback("Turn on Bluetooth first to pick a paired phone.", false, false);
            return;
        }
        Set<BluetoothDevice> bonded = adapter.getBondedDevices();
        if (bonded == null || bonded.isEmpty()) {
            new MaterialAlertDialogBuilder(this)
                    .setTitle("No paired phones found")
                    .setMessage("Pair your other phone in Bluetooth Settings first, then come back here to add it.")
                    .setNegativeButton("Not now", null)
                    .setPositiveButton("Open Bluetooth", (d, w) ->
                            startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)))
                    .show();
            return;
        }

        Set<String> alreadySaved = new HashSet<>();
        for (HotspotPeerStore.Peer p : HotspotPeerStore.loadPeers(this)) {
            alreadySaved.add(p.btAddress.toUpperCase());
        }

        List<BluetoothDevice> devices = new ArrayList<>(bonded);
        Collections.sort(devices, Comparator.comparing(d -> {
            String n = d.getName();
            return n == null ? "" : n.toLowerCase();
        }));

        String[] labels = new String[devices.size()];
        for (int i = 0; i < devices.size(); i++) {
            BluetoothDevice d = devices.get(i);
            String n = d.getName();
            String display = (n == null || n.isEmpty()) ? d.getAddress() : n;
            labels[i] = alreadySaved.contains(d.getAddress().toUpperCase())
                    ? display + "  (Added)"
                    : display;
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle("Choose a paired phone")
                .setItems(labels, (d, which) -> {
                    BluetoothDevice chosen = devices.get(which);
                    String name = chosen.getName();
                    if (name == null || name.isEmpty()) name = chosen.getAddress();
                    showEditPeerDialog(new HotspotPeerStore.Peer(name, chosen.getAddress(), name, ""));
                })
                .setNeutralButton("Bluetooth", (d, w) ->
                        startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showEditPeerDialog(HotspotPeerStore.Peer initial) {
        LinearLayout form = col();
        form.setPadding(dp(22), dp(12), dp(22), dp(4));

        TextInputLayout nameLayout = textField("Phone name", initial.name, null);
        TextInputLayout ssidLayout = textField("Hotspot Wi-Fi name (optional)", initial.ssid,
                "Helps your phone auto-join faster once woken");
        TextInputLayout passLayout = textField("Hotspot password (optional)", initial.password,
                "Leave blank if this phone already saved the password");

        form.addView(nameLayout, margins(0, 0, 0, 10));
        form.addView(ssidLayout, margins(0, 0, 0, 10));
        form.addView(passLayout, matchWrap());

        new MaterialAlertDialogBuilder(this)
                .setTitle(initial.name.isEmpty() ? "Phone details" : initial.name)
                .setView(form)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save", (d, w) -> {
                    String n = fieldText(nameLayout);
                    if (n.isEmpty()) n = initial.name;
                    HotspotPeerStore.savePeer(this, new HotspotPeerStore.Peer(
                            n,
                            initial.btAddress,
                            fieldText(ssidLayout),
                            fieldText(passLayout)));
                    refreshPeersUi();
                    showFeedback("Saved " + n + ".", true, false);
                })
                .show();
    }

    private TextInputLayout textField(String hint, String value, String helper) {
        TextInputLayout til = new TextInputLayout(this, null,
                com.google.android.material.R.attr.textInputOutlinedStyle);
        til.setBoxBackgroundMode(TextInputLayout.BOX_BACKGROUND_OUTLINE);
        til.setBoxCornerRadii(dp(14), dp(14), dp(14), dp(14));
        til.setHint(hint);
        if (helper != null) {
            til.setHelperText(helper);
            til.setHelperTextEnabled(true);
        }
        TextInputEditText et = new TextInputEditText(til.getContext());
        et.setText(value);
        et.setSingleLine(true);
        til.addView(et);
        return til;
    }

    private String fieldText(TextInputLayout til) {
        if (til.getEditText() == null || til.getEditText().getText() == null) return "";
        return til.getEditText().getText().toString().trim();
    }

    private void openSamsungRoutines() {
        try {
            Intent i = getPackageManager().getLaunchIntentForPackage(SAMSUNG_ROUTINES_PKG);
            if (i != null) {
                startActivity(i);
                return;
            }
        } catch (Throwable ignored) {}
        startActivity(new Intent(Settings.ACTION_SETTINGS));
    }

    private void requestAddTile() {
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                StatusBarManager sbm = getSystemService(StatusBarManager.class);
                if (sbm != null) {
                    sbm.requestAddTileService(
                            new ComponentName(this, AutoHotspotTileService.class),
                            "Auto Hotspot",
                            Icon.createWithResource(this, R.drawable.ic_hotspot_tile),
                            getMainExecutor(),
                            result -> {
                                if (result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED) {
                                    showFeedback("Added Auto Hotspot to Quick Settings.", true, false);
                                }
                            });
                    return;
                }
            } catch (Throwable ignored) {}
        }
        Toast.makeText(this, "Swipe down Quick Settings → Edit to add Auto Hotspot.", Toast.LENGTH_LONG).show();
    }

    private LinearLayout stepRow(String number, String text) {
        LinearLayout r = row(Gravity.TOP);
        TextView num = txt(number, 11.5f, c(R.color.on_primary_container), Typeface.BOLD);
        num.setGravity(Gravity.CENTER);
        num.setBackground(pillBg(c(R.color.primary_container), 11));
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(dp(22), dp(22));
        nlp.setMarginEnd(dp(10));
        nlp.topMargin = dp(1);
        r.addView(num, nlp);

        TextView body = txt(text, 13f, c(R.color.on_surface), Typeface.NORMAL);
        body.setLineSpacing(dp(1.5f), 1.15f);
        r.addView(body, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return r;
    }

    private View copyChip(String keyword, String label) {
        LinearLayout chip = row(Gravity.CENTER_VERTICAL);
        chip.setPadding(dp(11), dp(7), dp(11), dp(7));
        chip.setBackground(rippleBg(c(R.color.surface_card), c(R.color.primary_container), 12));
        chip.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
            ClipboardManager cm = getSystemService(ClipboardManager.class);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("AutoHotspot keyword", keyword));
            }
            showFeedback("Copied \"" + keyword + "\" — paste it in your Routine.", true, false);
        });

        TextView code = txt(keyword, 12f, c(R.color.primary), Typeface.BOLD);
        code.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        chip.addView(code);

        ImageView copyIcon = new ImageView(this);
        copyIcon.setImageResource(R.drawable.ic_copy);
        copyIcon.setColorFilter(c(R.color.on_surface_variant));
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(14), dp(14));
        ilp.setMarginStart(dp(6));
        chip.addView(copyIcon, ilp);
        chip.setContentDescription("Copy " + keyword + " for " + label);
        return chip;
    }

    private FrameLayout iconCircle(int drawableRes, int sizeDp, int iconDp, int bgColor, int fgColor, float radiusDp) {
        FrameLayout box = new FrameLayout(this);
        box.setBackground(pillBg(bgColor, radiusDp));
        ImageView iv = new ImageView(this);
        iv.setImageResource(drawableRes);
        iv.setColorFilter(fgColor);
        box.addView(iv, new FrameLayout.LayoutParams(dp(iconDp), dp(iconDp), Gravity.CENTER));
        return box;
    }

    private FrameLayout circleActionButton(int drawableRes, int bgColor, int fgColor,
                                           String description, View.OnClickListener listener) {
        FrameLayout box = new FrameLayout(this);
        box.setBackground(rippleBg(bgColor, c(R.color.surface_subtle), 20));
        box.setContentDescription(description);
        box.setOnClickListener(listener);
        ImageView iv = new ImageView(this);
        iv.setImageResource(drawableRes);
        iv.setColorFilter(fgColor);
        box.addView(iv, new FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER));
        return box;
    }

    private MaterialCardView card() {
        MaterialCardView cv = new MaterialCardView(this);
        cv.setCardBackgroundColor(c(R.color.surface_card));
        cv.setRadius(dp(24));
        cv.setCardElevation(0f);
        int outline = c(R.color.outline);
        cv.setStrokeColor(Color.argb(64, Color.red(outline), Color.green(outline), Color.blue(outline)));
        cv.setStrokeWidth(Math.max(1, dp(0.75f)));
        return cv;
    }

    private View hairline() {
        View v = new View(this);
        int outline = c(R.color.outline);
        v.setBackgroundColor(Color.argb(60, Color.red(outline), Color.green(outline), Color.blue(outline)));
        v.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.75f))));
        return v;
    }

    private TextView txt(String s, float sp, int color, int style) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextSize(sp);
        tv.setTextColor(color);
        tv.setTypeface(Typeface.create("sans-serif", style));
        return tv;
    }

    private MaterialButton btn(String label, int bg, int fg) {
        MaterialButton b = new MaterialButton(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(13.5f);
        b.setLetterSpacing(0f);
        b.setCornerRadius(dp(20));
        b.setInsetTop(0);
        b.setInsetBottom(0);
        b.setBackgroundTintList(ColorStateList.valueOf(bg));
        b.setTextColor(fg);
        b.setElevation(0f);
        return b;
    }

    private GradientDrawable pillBg(int color, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private Drawable rippleBg(int normalColor, int rippleColor, float radiusDp) {
        GradientDrawable content = pillBg(normalColor, radiusDp);
        GradientDrawable mask = pillBg(Color.WHITE, radiusDp);
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask);
    }

    private LinearLayout col() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    private LinearLayout row(int gravity) {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(gravity);
        return l;
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams margins(int l, int t, int r, int b) {
        LinearLayout.LayoutParams lp = matchWrap();
        lp.setMargins(dp(l), dp(t), dp(r), dp(b));
        return lp;
    }

    private LinearLayout.LayoutParams wrapMargins(int l, int t, int r, int b) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(l), dp(t), dp(r), dp(b));
        return lp;
    }

    private int c(int res) {
        return ContextCompat.getColor(this, res);
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
