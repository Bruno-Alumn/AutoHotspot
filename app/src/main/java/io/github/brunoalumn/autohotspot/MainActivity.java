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
import android.content.res.Configuration;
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
import android.text.InputType;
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Adaptive Material 3 screen for AutoHotspot.
 * Scales seamlessly across:
 *  - Compact / Flip cover screens (< 360dp wide)
 *  - Tall candybar & folded screens (S24 Ultra, Z Flip5 inner, Find N5 cover)
 *  - Wide / unfolded foldable & tablet screens (>= 620dp wide -> 2-column Bento layout)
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
    private LinearLayout hostPlanContainer;

    private LinearLayout guideContent;
    private ImageView guideChevron;
    private boolean guideExpanded;

    private String busyPeerAddress;
    private String lastAwakenedAddress;
    private final Map<String, HotspotProtocol.HostStatus> peerStatuses = new HashMap<>();
    private final Set<String> livePeerAddresses = new HashSet<>();

    private boolean isCompactWidth;
    private boolean isWideLayout;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setDecorFitsSystemWindows(false);
        guideExpanded = isSamsungRoutinesInstalled() && !HotspotPeerStore.isHostEnabled(this);
        requestMissingPermissions();
        mountAdaptiveUi();
        checkForUpdates(false);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        mountAdaptiveUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshUi();
        pollAllPeerStatuses(false);
    }

    @Override
    protected void onDestroy() {
        if (clearBannerRunnable != null) mainHandler.removeCallbacks(clearBannerRunnable);
        super.onDestroy();
    }

    private void mountAdaptiveUi() {
        int widthDp = getResources().getConfiguration().screenWidthDp;
        isCompactWidth = widthDp < 330;
        isWideLayout = widthDp >= 600;
        setContentView(buildUi());
        refreshUi();
        if (pendingRelease != null) {
            bindUpdateBanner(pendingRelease);
        }
    }

    private void selectRole(String role) {
        HotspotPeerStore.setDeviceRole(this, role);
        if (HotspotPeerStore.ROLE_CLIENT.equals(role) && HotspotPeerStore.isHostEnabled(this)) {
            HotspotPeerStore.setHostEnabled(this, false);
            HotspotHostService.stop(this);
        }
        mountAdaptiveUi();
        if (!HotspotPeerStore.ROLE_HOST.equals(role)) {
            pollAllPeerStatuses(false);
        }
    }

    private void showRolePickerMenu(View anchor) {
        String current = HotspotPeerStore.getDeviceRole(this);
        PopupMenu menu = new PopupMenu(this, anchor, Gravity.END);
        menu.getMenu().add(0, 1, 0,
                (HotspotPeerStore.ROLE_CLIENT.equals(current) ? "✓ " : "") + "Receiver · Use hotspots");
        menu.getMenu().add(0, 2, 1,
                (HotspotPeerStore.ROLE_HOST.equals(current) ? "✓ " : "") + "Sender · Share hotspot");
        menu.getMenu().add(0, 3, 2,
                (HotspotPeerStore.ROLE_BOTH.equals(current) ? "✓ " : "") + "Both · Send & receive");
        menu.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 1:
                    selectRole(HotspotPeerStore.ROLE_CLIENT);
                    return true;
                case 2:
                    selectRole(HotspotPeerStore.ROLE_HOST);
                    return true;
                case 3:
                    selectRole(HotspotPeerStore.ROLE_BOTH);
                    return true;
                default:
                    return false;
            }
        });
        menu.show();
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

        int horizontalPad = isCompactWidth ? 14 : (isWideLayout ? 28 : 20);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setOverScrollMode(View.OVER_SCROLL_ALWAYS);
        scroll.setBackgroundColor(surface);

        FrameLayout outer = new FrameLayout(this);
        outer.setBackgroundColor(surface);

        rootContent = col();
        rootContent.setPadding(dp(horizontalPad), dp(18), dp(horizontalPad), dp(28));

        String role = HotspotPeerStore.getDeviceRole(this);
        boolean isRoleChosen = !HotspotPeerStore.ROLE_UNSET.equals(role);
        boolean useTwoColumn = isWideLayout && HotspotPeerStore.ROLE_BOTH.equals(role);
        int maxContentWidthDp = useTwoColumn ? 920 : 560;

        FrameLayout.LayoutParams centerLp = new FrameLayout.LayoutParams(
                isWideLayout ? Math.min(dp(maxContentWidthDp), getResources().getDisplayMetrics().widthPixels)
                        : ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL);
        outer.addView(rootContent, centerLp);

        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
            rootContent.setPadding(
                    dp(horizontalPad) + bars.left,
                    bars.top + dp(isCompactWidth ? 12 : 18),
                    dp(horizontalPad) + bars.right,
                    bars.bottom + dp(24));
            return insets;
        });

        // ── Hero Header ──
        LinearLayout header = row(Gravity.CENTER_VERTICAL);
        int badgeSize = isCompactWidth ? 38 : 44;
        FrameLayout brandBadge = iconCircle(R.drawable.ic_hotspot_tile, badgeSize,
                isCompactWidth ? 19 : 22, primary, onPrimary, isCompactWidth ? 12 : 14);
        LinearLayout.LayoutParams brandLp = new LinearLayout.LayoutParams(dp(badgeSize), dp(badgeSize));
        brandLp.setMarginEnd(dp(isCompactWidth ? 10 : 14));
        header.addView(brandBadge, brandLp);

        LinearLayout titleCol = col();
        TextView title = txt("AutoHotspot", isCompactWidth ? 19.5f : (isRoleChosen ? 21.5f : 24f), onSurface, Typeface.BOLD);
        title.setLetterSpacing(-0.025f);
        title.setSingleLine(true);
        titleCol.addView(title);
        String headerSub = isRoleChosen ? "One-tap hotspot" : "Instant hotspot across your phones";
        TextView subtitle = txt(headerSub, isCompactWidth ? 12f : 13f, onSurfaceVariant, Typeface.NORMAL);
        subtitle.setSingleLine(true);
        subtitle.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(subtitle, margins(0, 1, 6, 0));
        header.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (isRoleChosen) {
            String roleLabel = HotspotPeerStore.ROLE_CLIENT.equals(role)
                    ? "Receiver ▾"
                    : HotspotPeerStore.ROLE_HOST.equals(role)
                    ? "Sender ▾"
                    : "Both ▾";
            int roleBg = HotspotPeerStore.ROLE_HOST.equals(role)
                    ? c(R.color.success_container)
                    : primaryContainer;
            int roleFg = HotspotPeerStore.ROLE_HOST.equals(role)
                    ? c(R.color.success)
                    : onPrimaryContainer;
            TextView rolePill = txt(roleLabel, 12.5f, roleFg, Typeface.BOLD);
            rolePill.setSingleLine(true);
            rolePill.setPadding(dp(12), dp(8), dp(12), dp(8));
            rolePill.setBackground(rippleBg(roleBg, c(R.color.surface_subtle), 18));
            rolePill.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
                showRolePickerMenu(v);
            });
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.setMarginEnd(dp(8));
            header.addView(rolePill, rlp);
        }

        FrameLayout btIconBtn = circleActionButton(R.drawable.ic_bluetooth, c(R.color.surface_high), onSurfaceVariant,
                "Bluetooth settings", v -> startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)));
        header.addView(btIconBtn, new LinearLayout.LayoutParams(dp(40), dp(40)));
        rootContent.addView(header, margins(0, 0, 0, isCompactWidth ? 14 : 20));

        // ── Contextual Readiness Banner (hidden when ready) ──
        alertBanner = row(Gravity.CENTER_VERTICAL);
        alertBanner.setPadding(dp(14), dp(11), dp(10), dp(11));
        alertBanner.setBackground(pillBg(c(R.color.warning_container), 18));
        alertBanner.setVisibility(View.GONE);
        LinearLayout alertCopy = col();
        alertTitle = txt("", 13.5f, c(R.color.warning), Typeface.BOLD);
        alertSubtitle = txt("", 12f, onSurfaceVariant, Typeface.NORMAL);
        alertCopy.addView(alertTitle);
        alertCopy.addView(alertSubtitle, margins(0, 1, 8, 0));
        alertBanner.addView(alertCopy, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        alertAction = btn("Fix", c(R.color.warning), Color.WHITE);
        alertAction.setTextSize(12.5f);
        alertAction.setSingleLine(true);
        alertAction.setPadding(dp(12), 0, dp(12), 0);
        alertBanner.addView(alertAction, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)));
        rootContent.addView(alertBanner, margins(0, 0, 0, 12));

        // ── Live Feedback Pill (only shown during / after actions) ──
        feedbackPill = row(Gravity.CENTER_VERTICAL);
        feedbackPill.setPadding(dp(15), dp(11), dp(15), dp(11));
        feedbackPill.setVisibility(View.GONE);
        feedbackPill.setOnClickListener(v -> hideFeedback());
        feedbackText = txt("", 13f, onPrimaryContainer, Typeface.BOLD);
        feedbackText.setLineSpacing(dp(1.5f), 1.15f);
        feedbackPill.addView(feedbackText, matchWrap());
        rootContent.addView(feedbackPill, margins(0, 0, 0, 12));

        // ── Update Available Card ──
        updateBanner = row(Gravity.CENTER_VERTICAL);
        updateBanner.setPadding(dp(15), dp(12), dp(11), dp(12));
        updateBanner.setBackground(pillBg(primaryContainer, 20));
        updateBanner.setVisibility(View.GONE);
        LinearLayout updateCopy = col();
        updateTitle = txt("", 14f, onPrimaryContainer, Typeface.BOLD);
        updateSubtitle = txt("", 12.5f, onPrimaryContainer, Typeface.NORMAL);
        updateSubtitle.setAlpha(0.84f);
        updateSubtitle.setMaxLines(2);
        updateSubtitle.setEllipsize(TextUtils.TruncateAt.END);
        updateCopy.addView(updateTitle);
        updateCopy.addView(updateSubtitle, margins(0, 2, 10, 0));
        updateBanner.addView(updateCopy, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        updateAction = btn("Update", primary, onPrimary);
        updateAction.setTextSize(12.5f);
        updateAction.setSingleLine(true);
        updateAction.setCornerRadius(dp(18));
        updateAction.setPadding(dp(14), 0, dp(14), 0);
        updateAction.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
            startPendingUpdate();
        });
        updateBanner.addView(updateAction, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)));
        rootContent.addView(updateBanner, margins(0, 0, 0, 14));

        // ── Role-tailored Main Body ──
        peerListContainer = null;
        hostBadge = null;
        hostIcon = null;
        hostIconBg = null;
        hostStatus = null;
        hostSwitch = null;
        hostPlanContainer = null;
        guideContent = null;
        guideChevron = null;

        if (!isRoleChosen) {
            rootContent.addView(buildRoleOnboarding(onSurface, onSurfaceVariant, primary, primaryContainer), matchWrap());
        } else if (HotspotPeerStore.ROLE_CLIENT.equals(role)) {
            rootContent.addView(
                    buildClientSection(onSurface, onSurfaceVariant, primary, primaryContainer, onPrimaryContainer),
                    matchWrap());
        } else if (HotspotPeerStore.ROLE_HOST.equals(role)) {
            rootContent.addView(
                    buildHostSection(onSurface, onSurfaceVariant, primaryContainer, onPrimaryContainer),
                    matchWrap());
        } else {
            View clientColumn = buildClientSection(onSurface, onSurfaceVariant, primary, primaryContainer, onPrimaryContainer);
            View hostColumn = buildHostSection(onSurface, onSurfaceVariant, primaryContainer, onPrimaryContainer);
            if (useTwoColumn) {
                LinearLayout bento = row(Gravity.TOP);
                LinearLayout.LayoutParams leftLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.05f);
                leftLp.setMarginEnd(dp(18));
                LinearLayout.LayoutParams rightLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.95f);
                bento.addView(clientColumn, leftLp);
                bento.addView(hostColumn, rightLp);
                rootContent.addView(bento, matchWrap());
            } else {
                rootContent.addView(clientColumn, margins(0, 0, 0, isCompactWidth ? 16 : 22));
                rootContent.addView(hostColumn, matchWrap());
            }
        }

        // ── Calm Footer with Version & Update Check ──
        TextView footer = txt("Direct encrypted Bluetooth between your paired phones.",
                12, onSurfaceVariant, Typeface.NORMAL);
        footer.setGravity(Gravity.CENTER);
        footer.setAlpha(0.72f);
        rootContent.addView(footer, margins(8, isWideLayout ? 20 : 12, 8, 6));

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

        scroll.addView(outer);
        return scroll;
    }

    private View buildRoleOnboarding(int onSurface, int onSurfaceVariant, int primary, int primaryContainer) {
        LinearLayout wrap = col();
        TextView heading = txt("How will you use this phone?", isCompactWidth ? 18f : 20f, onSurface, Typeface.BOLD);
        heading.setLetterSpacing(-0.015f);
        wrap.addView(heading, margins(4, 4, 4, 4));
        TextView sub = txt("Pick a role to tailor the screen — you can switch anytime.",
                13.5f, onSurfaceVariant, Typeface.NORMAL);
        sub.setLineSpacing(dp(1.5f), 1.15f);
        wrap.addView(sub, margins(4, 0, 4, 16));

        wrap.addView(roleChoiceCard(
                R.drawable.ic_wifi,
                primaryContainer,
                primary,
                "Receiver · Use hotspots",
                "Wake your other phones' hotspots over Bluetooth and see their remaining GB.",
                () -> selectRole(HotspotPeerStore.ROLE_CLIENT)),
                margins(0, 0, 0, 12));

        wrap.addView(roleChoiceCard(
                R.drawable.ic_bolt,
                c(R.color.success_container),
                c(R.color.success),
                "Sender · Share hotspot",
                "Let your paired phones wake this phone's hotspot and track your data plan.",
                () -> selectRole(HotspotPeerStore.ROLE_HOST)),
                margins(0, 0, 0, 14));

        TextView bothLink = txt("Use this phone for both", 13.5f, primary, Typeface.BOLD);
        bothLink.setGravity(Gravity.CENTER);
        bothLink.setPadding(dp(16), dp(10), dp(16), dp(10));
        bothLink.setBackground(rippleBg(Color.TRANSPARENT, primaryContainer, 16));
        bothLink.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
            selectRole(HotspotPeerStore.ROLE_BOTH);
        });
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.gravity = Gravity.CENTER_HORIZONTAL;
        wrap.addView(bothLink, blp);

        return wrap;
    }

    private View roleChoiceCard(int iconRes, int iconBg, int iconFg, String title,
                                String description, Runnable onPick) {
        MaterialCardView cv = card();
        LinearLayout row = row(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(16), dp(16), dp(16));
        row.setBackground(rippleBg(Color.TRANSPARENT, c(R.color.surface_high), isCompactWidth ? 20 : 26));
        row.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
            onPick.run();
        });

        FrameLayout badge = iconCircle(iconRes, 46, 22, iconBg, iconFg, 15);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(dp(46), dp(46));
        blp.setMarginEnd(dp(14));
        row.addView(badge, blp);

        LinearLayout copy = col();
        copy.addView(txt(title, 16f, c(R.color.on_surface), Typeface.BOLD));
        TextView desc = txt(description, 13f, c(R.color.on_surface_variant), Typeface.NORMAL);
        desc.setLineSpacing(dp(1.5f), 1.18f);
        copy.addView(desc, margins(0, 3, 0, 0));
        row.addView(copy, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        cv.addView(row);
        return cv;
    }

    private View buildClientSection(int onSurface, int onSurfaceVariant, int primary,
                                    int primaryContainer, int onPrimaryContainer) {
        LinearLayout section = col();

        LinearLayout phonesHeader = row(Gravity.CENTER_VERTICAL);
        TextView phonesTitle = txt("Your phones", 15, onSurface, Typeface.BOLD);
        phonesHeader.addView(phonesTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        FrameLayout refreshBtn = circleActionButton(R.drawable.ic_refresh, Color.TRANSPARENT, onSurfaceVariant,
                "Refresh phone status", v -> {
                    v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
                    pollAllPeerStatuses(true);
                });
        LinearLayout.LayoutParams rfLp = new LinearLayout.LayoutParams(dp(34), dp(34));
        rfLp.setMarginEnd(dp(4));
        phonesHeader.addView(refreshBtn, rfLp);

        MaterialButton addPhoneMini = btn(isCompactWidth ? "+ Add" : "+ Add phone",
                primaryContainer, onPrimaryContainer);
        addPhoneMini.setTextSize(12.5f);
        addPhoneMini.setSingleLine(true);
        addPhoneMini.setCornerRadius(dp(18));
        addPhoneMini.setPadding(dp(13), 0, dp(13), 0);
        addPhoneMini.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
            showPairedBluetoothPicker();
        });
        phonesHeader.addView(addPhoneMini, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)));
        section.addView(phonesHeader, margins(4, 2, 2, 10));

        MaterialCardView peersCard = card();
        peerListContainer = col();
        peersCard.addView(peerListContainer, matchWrap());
        section.addView(peersCard, margins(0, 0, 0, 12));

        // Compact Quick Settings Tile Card
        MaterialCardView tileCard = card();
        LinearLayout tileRow = row(Gravity.CENTER_VERTICAL);
        tileRow.setPadding(dp(isCompactWidth ? 12 : 16), dp(12), dp(12), dp(12));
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
        TextView tileSub = txt("Wake a phone from your shade", 12.5f, onSurfaceVariant, Typeface.NORMAL);
        tileSub.setSingleLine(true);
        tileSub.setEllipsize(TextUtils.TruncateAt.END);
        tileCopy.addView(tileSub, margins(0, 1, 8, 0));
        tileRow.addView(tileCopy, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView addTag = txt("Add", 12.5f, primary, Typeface.BOLD);
        addTag.setPadding(dp(12), dp(6), dp(12), dp(6));
        addTag.setBackground(pillBg(primaryContainer, 14));
        tileRow.addView(addTag);
        tileCard.addView(tileRow);
        section.addView(tileCard, matchWrap());

        return section;
    }

    private View buildHostSection(int onSurface, int onSurfaceVariant,
                                  int primaryContainer, int onPrimaryContainer) {
        LinearLayout section = col();

        LinearLayout shareHeader = row(Gravity.CENTER_VERTICAL);
        shareHeader.addView(txt("Share this phone", 15, onSurface, Typeface.BOLD),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        hostBadge = txt("Off", 11.5f, onSurfaceVariant, Typeface.BOLD);
        hostBadge.setPadding(dp(10), dp(4), dp(10), dp(4));
        hostBadge.setBackground(pillBg(c(R.color.surface_high), 12));
        shareHeader.addView(hostBadge);
        section.addView(shareHeader, margins(4, 2, 2, 10));

        MaterialCardView hostCard = card();
        LinearLayout hostBody = col();
        int pad = isCompactWidth ? 13 : 16;
        hostBody.setPadding(dp(pad), dp(pad), dp(pad), dp(pad));

        LinearLayout hostRow = row(Gravity.CENTER_VERTICAL);
        hostIconBg = new FrameLayout(this);
        hostIconBg.setBackground(pillBg(c(R.color.surface_high), 21));
        hostIcon = new ImageView(this);
        hostIcon.setImageResource(R.drawable.ic_bolt);
        hostIcon.setColorFilter(onSurfaceVariant);
        hostIconBg.addView(hostIcon, new FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER));
        LinearLayout.LayoutParams hIconLp = new LinearLayout.LayoutParams(dp(40), dp(40));
        hIconLp.setMarginEnd(dp(12));
        hostRow.addView(hostIconBg, hIconLp);

        LinearLayout hostCopy = col();
        hostCopy.addView(txt("Allow remote wake", 15f, onSurface, Typeface.BOLD));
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

        // Host Mobile Data Plan
        hostBody.addView(hairline(), heightMargins(Math.max(1, dp(0.75f)), 0, 14, 0, 12));
        hostPlanContainer = col();
        hostBody.addView(hostPlanContainer, matchWrap());

        // Collapsible Samsung Routine Guide
        hostBody.addView(hairline(), heightMargins(Math.max(1, dp(0.75f)), 0, 14, 0, 10));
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

        guideContent.addView(stepRow("1", "Open Modes & Routines → Routines → +"), margins(0, 0, 0, 9));
        guideContent.addView(stepRow("2", "If: Notification received from AutoHotspot with keyword below"), margins(0, 0, 0, 9));
        guideContent.addView(stepRow("3", "Then: Connections → Mobile Hotspot → Turn on"), margins(0, 0, 0, 12));

        // Responsive copy chips (stack vertically on ultra-compact Flip cover screen)
        LinearLayout chipsContainer = isCompactWidth ? col() : row(Gravity.CENTER_VERTICAL);
        chipsContainer.addView(copyChip(HotspotProtocol.CMD_ON, "Turn on"),
                isCompactWidth ? wrapMargins(0, 0, 0, 6) : wrapMargins(0, 0, 8, 0));
        chipsContainer.addView(copyChip(HotspotProtocol.CMD_OFF, "Turn off (optional)"),
                wrapMargins(0, 0, 0, 0));
        guideContent.addView(chipsContainer, matchWrap());

        hostBody.addView(guideContent, margins(0, 8, 0, 0));

        // Host Action Buttons
        boolean hasRoutines = isSamsungRoutinesInstalled();
        LinearLayout hostActions = isCompactWidth && hasRoutines ? col() : row(Gravity.CENTER_VERTICAL);
        if (hasRoutines) {
            MaterialButton openRoutines = btn("Open Routines", primaryContainer, onPrimaryContainer);
            openRoutines.setSingleLine(true);
            openRoutines.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
                openSamsungRoutines();
            });
            if (isCompactWidth) {
                hostActions.addView(openRoutines, margins(0, 0, 0, 8));
            } else {
                LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, dp(42), 1.1f);
                lp1.setMarginEnd(dp(8));
                hostActions.addView(openRoutines, lp1);
            }
        }

        MaterialButton testTrigger = btn("Test hotspot",
                hasRoutines ? c(R.color.surface_high) : primaryContainer,
                hasRoutines ? onSurface : onPrimaryContainer);
        testTrigger.setSingleLine(true);
        testTrigger.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
            HotspotHostService.postTriggerNotification(this, HotspotProtocol.CMD_ON, "Test");
            showFeedback("Test signal sent — your Mobile Hotspot should switch on now.", true, false);
        });
        hostActions.addView(testTrigger, isCompactWidth && hasRoutines
                ? new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40))
                : new LinearLayout.LayoutParams(0, dp(42), 1f));
        hostBody.addView(hostActions, margins(0, 14, 0, 0));

        hostCard.addView(hostBody);
        section.addView(hostCard, matchWrap());
        return section;
    }

    private void checkForUpdates(boolean manual) {
        if (manual && checkUpdateBtn != null) {
            checkUpdateBtn.setText("Checking…");
            checkUpdateBtn.setEnabled(false);
        }
        AppUpdater.checkForUpdate(this, manual, new AppUpdater.CheckCallback() {
            @Override
            public void onUpdateAvailable(AppUpdater.ReleaseInfo release) {
                resetCheckButton();
                pendingRelease = release;
                bindUpdateBanner(release);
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

    private void bindUpdateBanner(AppUpdater.ReleaseInfo release) {
        if (updateBanner == null || updateTitle == null || updateSubtitle == null) return;
        updateTitle.setText("Update available · " + release.tagName);
        String firstNote = firstLine(release.releaseNotes);
        updateSubtitle.setText(firstNote.isEmpty()
                ? "Download and install the latest release from GitHub."
                : firstNote);
        updateBanner.setVisibility(View.VISIBLE);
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
                if (updateAction != null) updateAction.setText(percent + "%");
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
            hostIconBg.setBackground(pillBg(c(hostOn ? R.color.success_container : R.color.surface_high), 21));
            hostIcon.setColorFilter(c(hostOn ? R.color.success : R.color.on_surface_variant));
        }
        refreshHostPlanUi();
    }

    private void refreshHostPlanUi() {
        if (hostPlanContainer == null) return;
        hostPlanContainer.removeAllViews();

        DataPlanTracker.PlanConfig cfg = DataPlanTracker.loadConfig(this);
        boolean usageOk = DataPlanTracker.hasUsageAccess(this);

        if (!cfg.enabled || cfg.totalGb <= 0.0) {
            LinearLayout setupRow = row(Gravity.CENTER_VERTICAL);
            LinearLayout copy = col();
            copy.addView(txt("Mobile data plan", 14.5f, c(R.color.on_surface), Typeface.BOLD));
            copy.addView(txt("Share remaining GB with your other phone", 12.5f,
                    c(R.color.on_surface_variant), Typeface.NORMAL), margins(0, 2, 8, 0));
            setupRow.addView(copy, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            MaterialButton setupBtn = btn("Set up", c(R.color.surface_high), c(R.color.on_surface));
            setupBtn.setTextSize(12.5f);
            setupBtn.setSingleLine(true);
            setupBtn.setCornerRadius(dp(18));
            setupBtn.setPadding(dp(14), 0, dp(14), 0);
            setupBtn.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
                showDataPlanDialog();
            });
            setupRow.addView(setupBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)));
            hostPlanContainer.addView(setupRow, matchWrap());
            return;
        }

        HotspotProtocol.HostStatus live = DataPlanTracker.buildLiveStatus(this, "");
        int tone = dataToneColor(live);

        // Sleek recessed telemetry card for instant readability
        LinearLayout planBox = col();
        planBox.setPadding(dp(14), dp(13), dp(14), dp(13));
        planBox.setBackground(pillBg(c(R.color.surface_high), 18));

        LinearLayout top = row(Gravity.CENTER_VERTICAL);
        LinearLayout info = col();
        TextView bigGb = txt(live.formattedGbLeft() + " left", isCompactWidth ? 18f : 20f, tone, Typeface.BOLD);
        bigGb.setLetterSpacing(-0.02f);
        info.addView(bigGb);
        String meta = String.format(Locale.US, "of %.0f GB · %dd left · %d-day cycle",
                cfg.totalGb, live.daysLeft, cfg.cycleDays);
        info.addView(txt(meta, 12f, c(R.color.on_surface_variant), Typeface.NORMAL), margins(0, 2, 8, 0));
        top.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        MaterialButton syncBtn = btn("Sync GB", c(R.color.primary_container), c(R.color.on_primary_container));
        syncBtn.setTextSize(12.5f);
        syncBtn.setSingleLine(true);
        syncBtn.setCornerRadius(dp(17));
        syncBtn.setPadding(dp(12), 0, dp(12), 0);
        syncBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
            showDataPlanDialog();
        });
        top.addView(syncBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)));
        planBox.addView(top, matchWrap());

        planBox.addView(progressBar(live.remainingFraction(), tone, 6), heightMargins(dp(6), 0, 10, 0, 0));
        hostPlanContainer.addView(planBox, matchWrap());

        if (!usageOk) {
            LinearLayout permRow = row(Gravity.CENTER_VERTICAL);
            permRow.setPadding(dp(12), dp(9), dp(10), dp(9));
            permRow.setBackground(pillBg(c(R.color.warning_container), 14));
            TextView warn = txt("Allow Usage Access so Android counts hotspot GB automatically.",
                    12f, c(R.color.warning), Typeface.BOLD);
            warn.setLineSpacing(dp(1), 1.15f);
            permRow.addView(warn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            MaterialButton grant = btn("Allow", c(R.color.warning), Color.WHITE);
            grant.setTextSize(12f);
            grant.setSingleLine(true);
            grant.setCornerRadius(dp(16));
            grant.setPadding(dp(12), 0, dp(12), 0);
            grant.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)));
            permRow.addView(grant, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)));
            hostPlanContainer.addView(permRow, margins(0, 10, 0, 0));
        }
    }

    private void showDataPlanDialog() {
        DataPlanTracker.PlanConfig cur = DataPlanTracker.loadConfig(this);
        HotspotProtocol.HostStatus currentLive = DataPlanTracker.buildLiveStatus(this, "");

        String defaultTotal = cur.totalGb > 0 ? trimZero(cur.totalGb) : "150";
        String defaultRem = cur.enabled && cur.totalGb > 0
                ? trimZero(Math.round(currentLive.remainingGb * 10.0) / 10.0)
                : defaultTotal;
        String defaultDays = cur.enabled && currentLive.daysLeft > 0
                ? String.valueOf(currentLive.daysLeft)
                : String.valueOf(cur.cycleDays > 0 ? cur.cycleDays : DataPlanTracker.DEFAULT_CYCLE_DAYS);
        String defaultCycle = String.valueOf(cur.cycleDays > 0 ? cur.cycleDays : DataPlanTracker.DEFAULT_CYCLE_DAYS);

        ScrollView scroller = new ScrollView(this);
        LinearLayout form = col();
        form.setPadding(dp(22), dp(12), dp(22), dp(4));

        TextInputLayout totalField = numericField("Plan allowance (GB)", defaultTotal,
                "Total GB included each renewal", true);
        TextInputLayout remField = numericField("GB left right now", defaultRem,
                "Check Mi Vodafone once — tracks automatically from here", true);
        TextInputLayout daysField = numericField("Days until renewal", defaultDays,
                "Days remaining in this cycle", false);
        TextInputLayout cycleField = numericField("Cycle length (days)", defaultCycle,
                "Vodafone ES Prepago renews every 28 days", false);

        form.addView(totalField, margins(0, 0, 0, 10));
        form.addView(remField, margins(0, 0, 0, 10));
        form.addView(daysField, margins(0, 0, 0, 10));
        form.addView(cycleField, matchWrap());
        scroller.addView(form);

        MaterialAlertDialogBuilder dlg = new MaterialAlertDialogBuilder(this)
                .setTitle(cur.enabled ? "Sync mobile data plan" : "Set up mobile data plan")
                .setView(scroller)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save", (d, w) -> {
                    double total = parseDoubleOr(fieldText(totalField), 150.0);
                    double rem = parseDoubleOr(fieldText(remField), total);
                    int cycle = Math.max(1, (int) Math.round(parseDoubleOr(fieldText(cycleField), 28.0)));
                    int days = Math.max(1, (int) Math.round(parseDoubleOr(fieldText(daysField), cycle)));
                    DataPlanTracker.saveConfig(this, total, rem, days, cycle, System.currentTimeMillis());
                    refreshHostPlanUi();
                    if (!DataPlanTracker.hasUsageAccess(this)) {
                        showFeedback("Plan saved — tap Allow Usage Access so GB updates automatically.", true, false);
                    } else {
                        showFeedback("Synced data plan (" + trimZero(rem) + " GB left).", true, false);
                    }
                });
        if (cur.enabled) {
            dlg.setNeutralButton("Turn off", (d, w) -> {
                DataPlanTracker.clearConfig(this);
                refreshHostPlanUi();
                showFeedback("Mobile data tracking turned off.", true, false);
            });
        }
        dlg.show();
    }

    private TextInputLayout numericField(String hint, String value, String helper, boolean decimal) {
        TextInputLayout til = textField(hint, value, helper);
        if (til.getEditText() != null) {
            til.getEditText().setInputType(decimal
                    ? (InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL)
                    : InputType.TYPE_CLASS_NUMBER);
        }
        return til;
    }

    private void pollAllPeerStatuses(boolean manual) {
        if (HotspotPeerStore.ROLE_HOST.equals(HotspotPeerStore.getDeviceRole(this))) return;
        List<HotspotPeerStore.Peer> peers = HotspotPeerStore.loadPeers(this);
        if (peers.isEmpty()) return;
        for (HotspotPeerStore.Peer p : peers) {
            String key = p.btAddress.toUpperCase(Locale.US);
            HotspotProtocol.HostStatus cached = HotspotPeerStore.loadPeerStatus(this, p.btAddress);
            if (cached != null && !peerStatuses.containsKey(key)) {
                peerStatuses.put(key, cached);
            }
            HotspotClient.queryStatus(this, p, (status, live) -> {
                if (status != null) peerStatuses.put(key, status);
                if (live) livePeerAddresses.add(key);
                else livePeerAddresses.remove(key);
                refreshPeersUi();
            });
        }
        refreshPeersUi();
        if (manual) {
            showFeedback("Refreshing nearby phones over Bluetooth…", true, true);
            mainHandler.postDelayed(() -> {
                if (feedbackPill != null && feedbackPill.getVisibility() == View.VISIBLE
                        && feedbackText != null
                        && feedbackText.getText().toString().startsWith("Refreshing")) {
                    hideFeedback();
                }
            }, 2600L);
        }
    }

    private void refreshPeersUi() {
        if (peerListContainer == null) return;
        peerListContainer.removeAllViews();
        List<HotspotPeerStore.Peer> peers = HotspotPeerStore.loadPeers(this);

        if (peers.isEmpty()) {
            LinearLayout empty = col();
            empty.setGravity(Gravity.CENTER_HORIZONTAL);
            empty.setPadding(dp(20), dp(isCompactWidth ? 20 : 28), dp(20), dp(isCompactWidth ? 18 : 26));

            FrameLayout emptyIcon = iconCircle(R.drawable.ic_phone, 50, 23,
                    c(R.color.primary_container), c(R.color.primary), 25);
            empty.addView(emptyIcon, new LinearLayout.LayoutParams(dp(50), dp(50)));

            TextView emptyTitle = txt("No phones added yet", 16, c(R.color.on_surface), Typeface.BOLD);
            emptyTitle.setGravity(Gravity.CENTER);
            empty.addView(emptyTitle, wrapMargins(0, 13, 0, 4));

            TextView emptyBody = txt(
                    "Pair another phone in Bluetooth, then add it here for one-tap hotspot.",
                    13.5f, c(R.color.on_surface_variant), Typeface.NORMAL);
            emptyBody.setGravity(Gravity.CENTER);
            emptyBody.setLineSpacing(dp(2), 1.18f);
            empty.addView(emptyBody, margins(6, 0, 6, 15));

            MaterialButton addBtn = btn("Add paired phone", c(R.color.primary), c(R.color.on_primary));
            addBtn.setSingleLine(true);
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
                peerListContainer.addView(hairline(),
                        heightMargins(Math.max(1, dp(0.75f)), isCompactWidth ? 16 : 70, 0, 16, 0));
            }
            peerListContainer.addView(buildPeerRow(peers.get(i)), matchWrap());
        }
    }

    private View buildPeerRow(HotspotPeerStore.Peer peer) {
        boolean isBusy = peer.btAddress.equalsIgnoreCase(busyPeerAddress);
        boolean isWoken = peer.btAddress.equalsIgnoreCase(lastAwakenedAddress);

        String key = peer.btAddress.toUpperCase(Locale.US);
        HotspotProtocol.HostStatus status = peerStatuses.get(key);
        if (status == null) {
            status = HotspotPeerStore.loadPeerStatus(this, peer.btAddress);
            if (status != null) peerStatuses.put(key, status);
        }
        boolean isLive = livePeerAddresses.contains(key);

        LinearLayout row = row(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(isCompactWidth ? 12 : 14), dp(13), dp(6), dp(13));

        if (!isCompactWidth) {
            int badgeBg = c(isWoken ? R.color.success_container : R.color.primary_container);
            int badgeFg = c(isWoken ? R.color.success : R.color.primary);
            FrameLayout avatar = iconCircle(R.drawable.ic_hotspot_tile, 38, 19, badgeBg, badgeFg, 19);
            LinearLayout.LayoutParams avLp = new LinearLayout.LayoutParams(dp(38), dp(38));
            avLp.setMarginEnd(dp(10));
            row.addView(avatar, avLp);
        }

        LinearLayout info = col();
        TextView nameTv = txt(peer.name, isCompactWidth ? 14.5f : 15f, c(R.color.on_surface), Typeface.BOLD);
        nameTv.setSingleLine(true);
        nameTv.setEllipsize(TextUtils.TruncateAt.END);
        info.addView(nameTv);

        String sub;
        int subColor;
        if (isBusy) {
            sub = "Waking hotspot…";
            subColor = c(R.color.primary);
        } else if (status != null) {
            sub = formatPeerTelemetry(status, isLive);
            subColor = isLive && status.hasLivePlanData()
                    ? dataToneColor(status)
                    : c(isWoken ? R.color.success : R.color.on_surface_variant);
        } else {
            sub = peer.ssid.isEmpty() ? "Paired via Bluetooth" : "Wi-Fi · " + peer.ssid;
            subColor = c(isWoken ? R.color.success : R.color.on_surface_variant);
        }

        LinearLayout subRow = row(Gravity.CENTER_VERTICAL);
        if (isLive && !isBusy) {
            View liveDot = new View(this);
            liveDot.setBackground(pillBg(c(R.color.success), 3));
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(6), dp(6));
            dlp.setMarginEnd(dp(6));
            subRow.addView(liveDot, dlp);
        }
        TextView subTv = txt(sub, 12.2f, subColor,
                status != null && status.hasLivePlanData() && isLive ? Typeface.BOLD : Typeface.NORMAL);
        subTv.setSingleLine(true);
        subTv.setEllipsize(TextUtils.TruncateAt.END);
        subRow.addView(subTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        info.addView(subRow, margins(0, 2, 8, 0));

        if (!isBusy && status != null && status.hasLivePlanData()) {
            int barColor = isLive ? dataToneColor(status) : c(R.color.outline);
            info.addView(progressBar(status.remainingFraction(), barColor, 4), heightMargins(dp(4), 0, 6, 12, 0));
        }
        row.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        MaterialButton connectBtn = btn(
                isBusy ? "Waking…" : "Connect",
                c(isBusy ? R.color.primary_container : R.color.primary),
                c(isBusy ? R.color.on_primary_container : R.color.on_primary));
        connectBtn.setEnabled(!isBusy);
        connectBtn.setSingleLine(true);
        connectBtn.setTextSize(isCompactWidth ? 12f : 12.8f);
        connectBtn.setCornerRadius(dp(19));
        connectBtn.setMinWidth(dp(isCompactWidth ? 70 : 76));
        connectBtn.setPadding(dp(isCompactWidth ? 10 : 12), 0, dp(isCompactWidth ? 10 : 12), 0);
        connectBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
            sendPeerCmd(peer, HotspotProtocol.CMD_ON);
        });
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(isCompactWidth ? 35 : 37));
        cLp.setMarginEnd(dp(2));
        row.addView(connectBtn, cLp);

        FrameLayout moreBtn = circleActionButton(R.drawable.ic_more_vert, Color.TRANSPARENT,
                c(R.color.on_surface_variant), "More options", v -> showPeerMenu(v, peer));
        row.addView(moreBtn, new LinearLayout.LayoutParams(dp(32), dp(36)));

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
                    HotspotPeerStore.clearPeerStatus(this, peer.btAddress);
                    peerStatuses.remove(peer.btAddress.toUpperCase(Locale.US));
                    livePeerAddresses.remove(peer.btAddress.toUpperCase(Locale.US));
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
            alreadySaved.add(p.btAddress.toUpperCase(Locale.US));
        }

        List<BluetoothDevice> devices = new ArrayList<>(bonded);
        Collections.sort(devices, Comparator.comparing(d -> {
            String n = d.getName();
            return n == null ? "" : n.toLowerCase(Locale.US);
        }));

        String[] labels = new String[devices.size()];
        for (int i = 0; i < devices.size(); i++) {
            BluetoothDevice d = devices.get(i);
            String n = d.getName();
            String display = (n == null || n.isEmpty()) ? d.getAddress() : n;
            labels[i] = alreadySaved.contains(d.getAddress().toUpperCase(Locale.US))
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
        ScrollView scroller = new ScrollView(this);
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
        scroller.addView(form);

        new MaterialAlertDialogBuilder(this)
                .setTitle(initial.name.isEmpty() ? "Phone details" : initial.name)
                .setView(scroller)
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
                    pollAllPeerStatuses(false);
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
        cv.setRadius(dp(isCompactWidth ? 20 : 26));
        cv.setCardElevation(0f);
        int outline = c(R.color.outline);
        cv.setStrokeColor(Color.argb(60, Color.red(outline), Color.green(outline), Color.blue(outline)));
        cv.setStrokeWidth(Math.max(1, dp(0.75f)));
        return cv;
    }

    private View hairline() {
        View v = new View(this);
        int outline = c(R.color.outline);
        v.setBackgroundColor(Color.argb(56, Color.red(outline), Color.green(outline), Color.blue(outline)));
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

    private LinearLayout.LayoutParams heightMargins(int heightPx, int l, int t, int r, int b) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, heightPx);
        lp.setMargins(dp(l), dp(t), dp(r), dp(b));
        return lp;
    }

    private LinearLayout.LayoutParams wrapMargins(int l, int t, int r, int b) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(l), dp(t), dp(r), dp(b));
        return lp;
    }

    private int dataToneColor(HotspotProtocol.HostStatus status) {
        if (status.remainingGb < 1.0 || status.remainingFraction() < 0.08) {
            return c(R.color.error);
        }
        if (status.remainingFraction() < 0.22) {
            return c(R.color.warning);
        }
        return c(R.color.success);
    }

    private String formatPeerTelemetry(HotspotProtocol.HostStatus s, boolean live) {
        StringBuilder sb = new StringBuilder();
        if (s.hasLivePlanData()) {
            sb.append(s.formattedGbLeft()).append(" left");
            if (s.daysLeft > 0) sb.append(" · ").append(s.daysLeft).append("d");
        } else if (s.planEnabled && !s.usageAccessGranted) {
            sb.append("Allow Usage Access on host");
        }
        if (s.batteryPct >= 0) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(s.batteryPct).append("%");
            if (s.charging) sb.append("⚡");
        }
        if (!live && s.updatedAtMs > 0L) {
            long ageMin = Math.max(0L, (System.currentTimeMillis() - s.updatedAtMs) / 60000L);
            if (ageMin >= 1L) {
                if (sb.length() > 0) sb.append(" · ");
                sb.append(ageMin < 60L ? ageMin + "m ago" : (ageMin / 60L) + "h ago");
            }
        }
        if (sb.length() == 0) {
            return live ? "Nearby & ready" : "Paired via Bluetooth";
        }
        return sb.toString();
    }

    private View progressBar(double fraction, int fillColor, int heightDp) {
        double clamped = Math.max(0.0, Math.min(1.0, fraction));
        LinearLayout track = new LinearLayout(this);
        track.setOrientation(LinearLayout.HORIZONTAL);
        track.setBackground(pillBg(c(R.color.surface_subtle), heightDp / 2f));
        track.setClipToOutline(true);
        track.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(heightDp)));

        float fillWeight = (float) Math.max(0.02, clamped);
        float restWeight = (float) Math.max(0.0, 1.0 - fillWeight);
        View fill = new View(this);
        fill.setBackground(pillBg(fillColor, heightDp / 2f));
        track.addView(fill, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, fillWeight));
        if (restWeight > 0.001f) {
            View rest = new View(this);
            track.addView(rest, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, restWeight));
        }
        return track;
    }

    private static double parseDoubleOr(String raw, double fallback) {
        if (raw == null || raw.trim().isEmpty()) return fallback;
        try {
            return Double.parseDouble(raw.trim().replace(',', '.'));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static String trimZero(double v) {
        if (Math.abs(v - Math.rint(v)) < 0.001) {
            return String.format(Locale.US, "%.0f", v);
        }
        return String.format(Locale.US, "%.1f", v);
    }

    private int c(int res) {
        return ContextCompat.getColor(this, res);
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
