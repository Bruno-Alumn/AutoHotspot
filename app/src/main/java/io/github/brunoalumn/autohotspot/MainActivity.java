// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Dialog;
import android.app.NotificationManager;
import android.app.StatusBarManager;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.format.DateUtils;
import android.text.method.DigitsKeyListener;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.widget.PopupMenu;
import androidx.core.content.ContextCompat;
import androidx.core.widget.NestedScrollView;
import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Main screen. The role decides the content: Receiver shows other phones' data and wakes them,
 * Sender shares this phone's hotspot, Both shows the two side by side on wide displays.
 */
public final class MainActivity extends Activity
        implements PeerSession.Listener, PeerCardView.Actions {
    private static final int REQ_PERMS = 2001;
    private static final int REQ_SMS_VODAFONE = 2002;
    private static final int REQ_SMS_OTP = 2003;
    private static final String SAMSUNG_ROUTINES_PKG = "com.samsung.android.app.routines";
    private static final long TICK_MS = 30_000L;
    private static final long NO_PROMPT_MS = 300L;
    private static final long COPY_CONFIRM_MS = 1500L;
    private static final long FEEDBACK_MS = 6_000L;
    private static final long FEEDBACK_ACTION_MS = 10_000L;

    private static final String STATE_SCROLL = "scroll";
    private static final String STATE_ROUTINE_OPEN = "routine_open";
    private static final String STATE_OFF_KEYWORD_OPEN = "off_keyword_open";
    private static final String STATE_AWAITING_VERIFY = "awaiting_verify";
    private static final String STATE_TEST_FAILED = "test_failed";
    private static final String STATE_USAGE_REQUESTED = "usage_requested";
    private static final String STATE_PERMS_BLOCKED = "perms_blocked";

    private enum HostState { OFF, PERMISSION_NEEDED, BLUETOOTH_OFF, READY }

    /** A download outlives the activity that started it, so its progress can't live in one. */
    private static WeakReference<MainActivity> current = new WeakReference<>(null);
    private static boolean downloading;
    private static int downloadPercent;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable hideFeedback = this::hideFeedback;
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            refreshAll();
            handler.postDelayed(this, TICK_MS);
        }
    };
    private final BroadcastReceiver bluetoothReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refreshAll();
            if (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1) == BluetoothAdapter.STATE_ON) {
                pollPeers();
            }
        }
    };
    private final List<Dialog> dialogs = new ArrayList<>();
    private final Map<String, PeerCardView> peerCards = new LinkedHashMap<>();

    private UiKit kit;
    private ScrollView scroll;

    private LinearLayout readinessBanner;
    private TextView readinessTitle;
    private TextView readinessBody;
    private MaterialButton readinessAction;
    private LinearLayout feedbackBanner;
    private TextView feedbackText;
    private MaterialButton feedbackAction;
    private LinearLayout updateCard;
    private TextView updateTitle;
    private TextView updateNotes;
    private MaterialButton updateLater;
    private MaterialButton updateAction;
    private MaterialButton checkUpdateButton;

    private LinearLayout peersContainer;
    private MaterialButton smartPickButton;
    private boolean pickingBest;
    private View tileAddButton;
    private boolean peersMounted;

    private LinearLayout hostPanel;
    private ImageView hostIcon;
    private TextView hostStatus;
    private MaterialSwitch hostSwitch;
    private MaterialButton hostFix;
    private boolean bindingHost;
    private LinearLayout planCard;
    private DataGaugeView planGauge;
    private String planShape = "";
    private Consumer<HotspotProtocol.HostStatus> planBinder;
    private LinearLayout routineCard;
    private MaterialSwitch smsSwitch;
    private TextView smsStatus;
    private boolean bindingSms;
    private MaterialSwitch otpSenderSwitch;
    private MaterialSwitch otpReceiverSwitch;
    private boolean bindingOtp;
    private boolean receiverAutoOpen;
    private boolean senderAutoOpen;

    private int restoredScroll;
    private boolean routineOpen;
    private boolean offKeywordOpen;
    private boolean awaitingVerify;
    private boolean testFailed;
    /** The user went to the Usage Access screen; if it is still off, explain why it may be greyed out. */
    private boolean usageRequested;
    /** Android stopped showing the permission prompt, so only App Info can grant it. */
    private boolean permissionsBlocked;
    private final Set<String> rationaleBefore = new HashSet<>();
    private long permissionsAskedAt;

    // ── Lifecycle ──

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setDecorFitsSystemWindows(false);
        current = new WeakReference<>(this);
        if (state != null) {
            restoredScroll = state.getInt(STATE_SCROLL);
            routineOpen = state.getBoolean(STATE_ROUTINE_OPEN);
            offKeywordOpen = state.getBoolean(STATE_OFF_KEYWORD_OPEN);
            awaitingVerify = state.getBoolean(STATE_AWAITING_VERIFY);
            testFailed = state.getBoolean(STATE_TEST_FAILED);
            usageRequested = state.getBoolean(STATE_USAGE_REQUESTED);
            permissionsBlocked = state.getBoolean(STATE_PERMS_BLOCKED);
        } else {
            routineOpen = !UiPrefs.isRoutineVerified(this);
        }
        PeerSession.addListener(this);
        mount();
        if (state == null && !HotspotPeerStore.ROLE_UNSET.equals(role())) {
            requestMissingPermissions();
        }
        checkForUpdates(false);
    }

    @Override
    protected void onResume() {
        super.onResume();
        ContextCompat.registerReceiver(this, bluetoothReceiver,
                new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED);
        if (missingPermissions().isEmpty()) permissionsBlocked = false;
        if (DataPlanTracker.hasUsageAccess(this)) usageRequested = false;
        HotspotSleepTimer.restoreIfPending(this, MainActivity::onSleepTimerFired);
        startHostServiceIfAllowed();
        refreshAll();
        pollPeers();
        handler.postDelayed(tick, TICK_MS);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(tick);
        unregisterReceiver(bluetoothReceiver);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        PeerSession.removeListener(this);
        handler.removeCallbacksAndMessages(null);
        for (Dialog d : new ArrayList<>(dialogs)) {
            if (d.isShowing()) d.dismiss();
        }
        dialogs.clear();
        if (current.get() == this) current.clear();
        super.onDestroy();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt(STATE_SCROLL, scroll == null ? 0 : scroll.getScrollY());
        out.putBoolean(STATE_ROUTINE_OPEN, routineOpen);
        out.putBoolean(STATE_OFF_KEYWORD_OPEN, offKeywordOpen);
        out.putBoolean(STATE_AWAITING_VERIFY, awaitingVerify);
        out.putBoolean(STATE_TEST_FAILED, testFailed);
        out.putBoolean(STATE_USAGE_REQUESTED, usageRequested);
        out.putBoolean(STATE_PERMS_BLOCKED, permissionsBlocked);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        restoredScroll = scroll == null ? 0 : scroll.getScrollY();
        mount();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == REQ_SMS_VODAFONE) {
            boolean ok = results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED;
            VodafoneSmsReceiver.setSmsSyncEnabled(this, ok);
            if (!ok && !shouldShowRequestPermissionRationale(Manifest.permission.RECEIVE_SMS)) {
                openAppInfo();
            }
            refreshSmsSync();
            return;
        }
        if (requestCode == REQ_SMS_OTP) {
            boolean ok = results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED;
            OtpForwarder.setOtpForwardEnabled(this, ok);
            if (ok) startHostServiceIfAllowed();
            else if (!shouldShowRequestPermissionRationale(Manifest.permission.RECEIVE_SMS)) {
                openAppInfo();
            }
            refreshOtpSwitches();
            return;
        }
        if (requestCode != REQ_PERMS || results.length == 0) return;
        for (int i = 0; i < permissions.length; i++) {
            if (results[i] == PackageManager.PERMISSION_GRANTED
                    || shouldShowRequestPermissionRationale(permissions[i])) continue;
            // Dismissing the prompt looks the same as "Don't allow" for good, so only trust a
            // rationale that just disappeared or an answer too quick to have shown a prompt.
            if (rationaleBefore.contains(permissions[i])
                    || (permissionsAskedAt > 0L
                    && SystemClock.elapsedRealtime() - permissionsAskedAt < NO_PROMPT_MS)) {
                permissionsBlocked = true;
            }
        }
        startHostServiceIfAllowed();
        refreshAll();
        pollPeers();
    }

    // ── Device state ──

    private String role() {
        return HotspotPeerStore.getDeviceRole(this);
    }

    private boolean isReceiver() {
        String role = role();
        return HotspotPeerStore.ROLE_CLIENT.equals(role) || HotspotPeerStore.ROLE_BOTH.equals(role);
    }

    private boolean isSender() {
        String role = role();
        return HotspotPeerStore.ROLE_HOST.equals(role) || HotspotPeerStore.ROLE_BOTH.equals(role);
    }

    private boolean granted(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private List<String> missingPermissions() {
        List<String> needed = new ArrayList<>();
        if (!granted(Manifest.permission.BLUETOOTH_CONNECT)) {
            needed.add(Manifest.permission.BLUETOOTH_CONNECT);
        }
        if (!granted(Manifest.permission.BLUETOOTH_SCAN)) {
            needed.add(Manifest.permission.BLUETOOTH_SCAN);
        }
        // Notifications are needed for Sender triggers, OTP copy alerts, and multi-phone switch/battery nudges.
        boolean needsNotifs = isSender() || OtpForwarder.isOtpForwardEnabled(this)
                || HotspotPeerStore.loadPeers(this).size() > 1;
        if (Build.VERSION.SDK_INT >= 33 && needsNotifs
                && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        return needed;
    }

    private void requestMissingPermissions() {
        List<String> needed = missingPermissions();
        if (needed.isEmpty()) {
            if (notificationsBlocked()) {
                open(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName()));
            }
            return;
        }
        if (permissionsBlocked) {
            openAppInfo();
        } else {
            rationaleBefore.clear();
            for (String p : needed) {
                if (shouldShowRequestPermissionRationale(p)) rationaleBefore.add(p);
            }
            permissionsAskedAt = SystemClock.elapsedRealtime();
            requestPermissions(needed.toArray(new String[0]), REQ_PERMS);
        }
    }

    /** Android 12 has no notification permission, but notifications can still be switched off. */
    private boolean notificationsBlocked() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        return isSender() && nm != null && !nm.areNotificationsEnabled();
    }

    private boolean needsPermission() {
        return !missingPermissions().isEmpty() || notificationsBlocked();
    }

    private BluetoothAdapter bluetoothAdapter() {
        BluetoothManager bm = getSystemService(BluetoothManager.class);
        return bm != null ? bm.getAdapter() : null;
    }

    private boolean isBluetoothOn() {
        BluetoothAdapter adapter = bluetoothAdapter();
        return adapter != null && adapter.isEnabled();
    }

    private HostState hostState() {
        if (!HotspotPeerStore.isHostEnabled(this)) return HostState.OFF;
        if (needsPermission()) return HostState.PERMISSION_NEEDED;
        return isBluetoothOn() ? HostState.READY : HostState.BLUETOOTH_OFF;
    }

    private void startHostServiceIfAllowed() {
        if (!HotspotHostService.shouldListen(this)
                || !granted(Manifest.permission.BLUETOOTH_CONNECT)) return;
        try {
            HotspotHostService.start(this);
        } catch (RuntimeException e) {
            showFeedback("Android didn't let remote wake start. Turn it off and on again.", true);
        }
    }

    private static boolean isSamsungDevice() {
        return "samsung".equalsIgnoreCase(Build.MANUFACTURER);
    }

    private boolean isRoutinesInstalled() {
        try {
            getPackageManager().getPackageInfo(SAMSUNG_ROUTINES_PKG, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private void open(Intent intent) {
        try {
            startActivity(intent);
        } catch (RuntimeException e) {
            startActivity(new Intent(Settings.ACTION_SETTINGS));
        }
    }

    private void openBluetoothSettings() {
        open(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
    }

    private void openAppInfo() {
        open(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", getPackageName(), null)));
    }

    // ── Shell ──

    private void mount() {
        kit = new UiKit(this, getResources().getConfiguration().screenWidthDp
                < UiKit.COMPACT_WIDTH_DP);
        peersContainer = null;
        smartPickButton = null;
        peersMounted = false;
        peerCards.clear();
        tileAddButton = null;
        hostPanel = null;
        planCard = null;
        planGauge = null;
        planShape = "";
        planBinder = null;
        routineCard = null;
        smsSwitch = null;
        smsStatus = null;
        otpSenderSwitch = null;
        otpReceiverSwitch = null;

        String role = role();
        boolean unset = HotspotPeerStore.ROLE_UNSET.equals(role);
        boolean both = HotspotPeerStore.ROLE_BOTH.equals(role);
        int maxDp = unset ? 760 : isReceiver() ? 920 : 560;
        int pagePad = kit.wide ? 24 : kit.compact ? 12 : kit.widthDp >= 400 ? 20 : 16;

        MaxWidthColumn content = new MaxWidthColumn(this, kit.dp(maxDp + 2 * pagePad));
        if (!unset) content.addView(buildHeader(role), kit.fullWidth(0));
        content.addView(buildReadinessBanner(), kit.fullWidth(8));
        content.addView(buildFeedbackBanner(), kit.fullWidth(8));
        content.addView(buildUpdateCard(), kit.fullWidth(8));

        if (unset) {
            content.addView(buildOnboarding(), kit.fullWidth(0));
        } else if (both && kit.wide) {
            LinearLayout bento = kit.row();
            bento.setBaselineAligned(false);
            bento.setGravity(Gravity.TOP);
            bento.addView(buildReceiverSection(true), kit.weighted(1f, 0));
            bento.addView(buildSenderSection(true), kit.weighted(1f, 16));
            content.addView(bento, kit.fullWidth(8));
        } else {
            if (isReceiver()) content.addView(buildReceiverSection(both), kit.fullWidth(8));
            if (isSender()) content.addView(buildSenderSection(both), kit.fullWidth(both ? 24 : 8));
        }
        content.addView(buildFooter(), kit.fullWidth(16));

        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(kit.c(R.color.surface));
        FrameLayout center = new FrameLayout(this);
        center.addView(content, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL));
        scroll.addView(center);
        int topPad = unset ? 24 : kit.compact ? 4 : 8;
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets safe = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            center.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return insets;
        });
        content.setPadding(kit.dp(pagePad), kit.dp(topPad), kit.dp(pagePad), kit.dp(16));
        setContentView(scroll);
        refreshAll();
        if (restoredScroll > 0) {
            int y = restoredScroll;
            restoredScroll = 0;
            scroll.post(() -> scroll.scrollTo(0, y));
        }
    }

    private View buildHeader(String role) {
        LinearLayout header = kit.row();
        header.setMinimumHeight(kit.dp(56));
        String title = HotspotPeerStore.ROLE_CLIENT.equals(role) ? "Your phones"
                : HotspotPeerStore.ROLE_HOST.equals(role) ? "Share hotspot" : "AutoHotspot";
        TextView titleView = kit.heading(title, kit.compact ? 20f : 24f, UiKit.BOLD);
        titleView.setLetterSpacing(-0.015f);
        header.addView(UiKit.singleLine(titleView), kit.weighted(1f, 0));
        if (isReceiver()) {
            ImageButton refresh = kit.iconButton(R.drawable.ic_refresh, "Refresh phones", v -> {
                v.animate().rotationBy(360f).setDuration(500).start();
                pollPeers();
            });
            header.addView(refresh, kit.square(48, 0));
        }

        LinearLayout pill = kit.row();
        pill.setMinimumHeight(kit.dp(36));
        pill.setPaddingRelative(kit.dp(10), kit.dp(6), kit.dp(8), kit.dp(6));
        pill.setBackground(kit.shape(R.color.surface_high, 18));
        pill.addView(kit.icon(roleIcon(role), R.color.on_surface), kit.square(18, 0));
        // The label goes first when space runs out: the icon and description still name the role.
        if (kit.widthDp / kit.fontScale >= 340f) {
            pill.addView(kit.text(roleName(role), 14f, R.color.on_surface, UiKit.SEMIBOLD), kit.wrap(6));
        }
        pill.addView(kit.icon(R.drawable.ic_chevron_down, R.color.on_surface_variant), kit.square(18, 2));

        FrameLayout target = new FrameLayout(this);
        target.setMinimumHeight(kit.dp(48));
        target.setMinimumWidth(kit.dp(48));
        target.addView(pill, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        target.setForeground(kit.ripple(null, 24));
        target.setContentDescription("Phone role: " + roleName(role) + ". Change role");
        asButton(target);
        target.setOnClickListener(v -> {
            UiKit.tick(v);
            showRoleSheet();
        });
        header.addView(target, kit.wrap(4));
        return header;
    }

    private static int roleIcon(String role) {
        return HotspotPeerStore.ROLE_CLIENT.equals(role) ? R.drawable.ic_receiver
                : HotspotPeerStore.ROLE_HOST.equals(role) ? R.drawable.ic_sender : R.drawable.ic_both;
    }

    private static String roleName(String role) {
        return HotspotPeerStore.ROLE_CLIENT.equals(role) ? "Receiver"
                : HotspotPeerStore.ROLE_HOST.equals(role) ? "Sender" : "Both";
    }

    private static String roleSummary(String role) {
        return HotspotPeerStore.ROLE_CLIENT.equals(role) ? "Wake other phones' hotspots and see their data"
                : HotspotPeerStore.ROLE_HOST.equals(role) ? "Let paired phones wake this phone's hotspot"
                : "Wake other phones and share this one";
    }

    private View buildFooter() {
        LinearLayout footer = kit.column();
        footer.setGravity(Gravity.CENTER_HORIZONTAL);
        checkUpdateButton = kit.button("Check for updates", UiKit.Style.TEXT, v -> checkForUpdates(true));
        footer.addView(checkUpdateButton, kit.wrap(0));
        TextView version = kit.number("Version " + AppUpdater.installedVersionName(this), 12f,
                R.color.on_surface_variant, UiKit.REGULAR);
        footer.addView(version, kit.wrap(0));
        return footer;
    }

    private void refreshAll() {
        refreshReadiness();
        refreshUpdateCard();
        refreshPeers();
        refreshHost();
        refreshPlan();
    }

    // ── Banners ──

    private View buildReadinessBanner() {
        readinessBanner = kit.largeText ? kit.column() : kit.row();
        readinessBanner.setPadding(kit.dp(14), kit.dp(10), kit.dp(10), kit.dp(10));
        readinessBanner.setBackground(kit.shape(R.color.warning_container, 18));
        readinessBanner.setVisibility(View.GONE);
        LinearLayout copy = kit.column();
        readinessTitle = kit.text("", 14f, R.color.warning, UiKit.SEMIBOLD);
        copy.addView(readinessTitle, kit.fullWidth(0));
        readinessBody = kit.text("", 13f, R.color.on_surface, UiKit.REGULAR);
        copy.addView(readinessBody, kit.fullWidth(1));
        readinessAction = kit.button("", UiKit.Style.WARNING, v -> {
            if (needsPermission()) requestMissingPermissions();
            else openBluetoothSettings();
        });
        if (kit.largeText) {
            readinessBanner.addView(copy, kit.fullWidth(0));
            readinessBanner.addView(readinessAction, kit.fullWidth(8));
        } else {
            readinessBanner.addView(copy, kit.weighted(1f, 0));
            readinessBanner.addView(readinessAction, kit.wrap(10));
        }
        return readinessBanner;
    }

    private void refreshReadiness() {
        boolean missing = needsPermission();
        // A Sender-only phone reports the same problem on its Remote wake panel instead.
        boolean show = isReceiver() && (missing || !isBluetoothOn());
        readinessBanner.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) return;
        readinessTitle.setText(missing ? "Permission needed" : "Bluetooth is off");
        readinessBody.setText(missing
                ? isSender() ? "Allow Nearby devices and Notifications to wake and share hotspots."
                : "Allow Nearby devices to reach your other phones."
                : "Turn it on to reach your other phones.");
        readinessAction.setText(fixLabel(missing));
    }

    private String fixLabel(boolean permissionMissing) {
        return permissionMissing ? permissionsBlocked ? "Open settings" : "Allow" : "Turn on";
    }

    private View buildFeedbackBanner() {
        feedbackBanner = kit.row();
        feedbackBanner.setMinimumHeight(kit.dp(48));
        feedbackBanner.setPaddingRelative(kit.dp(14), 0, kit.dp(4), 0);
        feedbackBanner.setVisibility(View.GONE);
        feedbackText = kit.text("", 14f, R.color.on_surface, UiKit.MEDIUM);
        feedbackText.setPadding(0, kit.dp(10), 0, kit.dp(10));
        feedbackText.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        feedbackBanner.addView(feedbackText, kit.weighted(1f, 0));
        feedbackAction = kit.button("", UiKit.Style.TEXT, v -> {});
        feedbackBanner.addView(feedbackAction, kit.wrap(4));
        return feedbackBanner;
    }

    private void showFeedback(String message, boolean error) {
        showFeedback(message, error, null, null);
    }

    private void showFeedback(String message, boolean error, String action, Runnable onAction) {
        handler.removeCallbacks(hideFeedback);
        feedbackBanner.animate().cancel();
        feedbackBanner.setAlpha(1f);
        feedbackBanner.setBackground(kit.shape(error ? R.color.error_container
                : R.color.primary_container, 16));
        feedbackText.setText(message);
        feedbackText.setTextColor(kit.c(error ? R.color.error : R.color.on_primary_container));
        feedbackAction.setVisibility(action == null ? View.GONE : View.VISIBLE);
        if (action != null) {
            feedbackAction.setText(action);
            feedbackAction.setTextColor(kit.c(R.color.on_primary_container));
            feedbackAction.setOnClickListener(v -> {
                UiKit.tick(v);
                hideFeedback();
                onAction.run();
            });
        }
        feedbackBanner.setVisibility(View.VISIBLE);
        // The banner sits under the header; bring it into view if the user acted further down.
        scroll.post(() -> scroll.smoothScrollTo(0, 0));
        handler.postDelayed(hideFeedback, action == null ? FEEDBACK_MS : FEEDBACK_ACTION_MS);
    }

    private void hideFeedback() {
        handler.removeCallbacks(hideFeedback);
        View banner = feedbackBanner;
        banner.animate().alpha(0f).setDuration(150)
                .withEndAction(() -> banner.setVisibility(View.GONE)).start();
    }

    // ── Updates ──

    private View buildUpdateCard() {
        updateCard = kit.column();
        updateCard.setPadding(kit.dp(16), kit.dp(14), kit.dp(16), kit.dp(12));
        updateCard.setBackground(kit.shape(R.color.primary_container, kit.cardRadius()));
        updateCard.setVisibility(View.GONE);
        LinearLayout top = kit.row();
        top.addView(kit.icon(R.drawable.ic_download, R.color.on_primary_container), kit.square(20, 0));
        updateTitle = kit.number("", 16f, R.color.on_primary_container, UiKit.SEMIBOLD);
        top.addView(updateTitle, kit.weighted(1f, 10));
        updateCard.addView(top, kit.fullWidth(0));
        updateNotes = kit.body("", R.color.on_primary_container);
        updateNotes.setMaxLines(2);
        updateNotes.setEllipsize(TextUtils.TruncateAt.END);
        updateCard.addView(updateNotes, kit.fullWidth(4));
        updateLater = kit.button("Not now", UiKit.Style.TEXT, v -> {
            AppUpdater.ReleaseInfo r = pendingRelease();
            if (r != null) UiPrefs.setDismissedTag(this, r.tagName);
            refreshUpdateCard();
        });
        updateLater.setTextColor(kit.c(R.color.on_primary_container));
        updateAction = kit.button("Update", UiKit.Style.FILLED, v -> startUpdate());
        updateCard.addView(kit.buttonPair(updateLater, 1f, updateAction, 1f), kit.fullWidth(10));
        return updateCard;
    }

    private AppUpdater.ReleaseInfo pendingRelease() {
        return UiPrefs.pendingRelease(this, AppUpdater.installedVersionName(this));
    }

    private void refreshUpdateCard() {
        AppUpdater.ReleaseInfo r = pendingRelease();
        boolean show = r != null
                && (downloading || !r.tagName.equals(UiPrefs.dismissedTag(this)));
        updateCard.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) return;
        updateTitle.setText("Update to " + r.versionName);
        String note = firstLine(r.releaseNotes);
        updateNotes.setText(note.isEmpty() ? "A new version is ready on GitHub." : note);
        updateLater.setEnabled(!downloading);
        updateAction.setEnabled(!downloading);
        updateAction.setText(downloading ? "Downloading " + downloadPercent + "%" : "Update");
    }

    private void checkForUpdates(boolean manual) {
        if (manual) {
            checkUpdateButton.setText("Checking…");
            checkUpdateButton.setEnabled(false);
        }
        Context app = getApplicationContext();
        AppUpdater.checkForUpdate(this, manual, new AppUpdater.CheckCallback() {
            @Override
            public void onUpdateAvailable(AppUpdater.ReleaseInfo release) {
                UiPrefs.savePendingRelease(app, release);
                if (manual) UiPrefs.setDismissedTag(app, "");
                withCurrent(a -> {
                    a.resetCheckButton();
                    a.refreshUpdateCard();
                    if (manual) a.scroll.smoothScrollTo(0, 0);
                });
            }

            @Override
            public void onUpToDate(String currentVersion) {
                UiPrefs.savePendingRelease(app, null);
                withCurrent(a -> {
                    a.resetCheckButton();
                    a.refreshUpdateCard();
                    if (manual) a.showFeedback("You have the latest version, " + currentVersion + ".", false);
                });
            }

            @Override
            public void onError(String message) {
                withCurrent(a -> {
                    a.resetCheckButton();
                    if (manual) a.showFeedback(message, true);
                });
            }
        });
    }

    private void resetCheckButton() {
        checkUpdateButton.setText("Check for updates");
        checkUpdateButton.setEnabled(true);
    }

    private static void withCurrent(Consumer<MainActivity> action) {
        MainActivity a = current.get();
        if (a != null && !a.isDestroyed()) action.accept(a);
    }

    private void startUpdate() {
        AppUpdater.ReleaseInfo release = pendingRelease();
        if (release == null || downloading) return;
        downloading = true;
        downloadPercent = 0;
        refreshUpdateCard();
        AppUpdater.downloadAndInstall(this, release, new AppUpdater.DownloadCallback() {
            @Override
            public void onProgress(int percent) {
                downloadPercent = percent;
                withCurrent(MainActivity::refreshUpdateCard);
            }

            @Override
            public void onReadyToInstall() {
                downloading = false;
                withCurrent(MainActivity::refreshUpdateCard);
            }

            @Override
            public void onPermissionRequired() {
                downloading = false;
                withCurrent(a -> {
                    a.refreshUpdateCard();
                    a.showFeedback("Allow AutoHotspot to install apps, then tap Update again.", false);
                });
            }

            @Override
            public void onError(String message) {
                downloading = false;
                withCurrent(a -> {
                    a.refreshUpdateCard();
                    a.showFeedback(message, true);
                });
            }
        });
    }

    private static String firstLine(String notes) {
        if (notes == null) return "";
        for (String line : notes.split("\\r?\\n")) {
            String trimmed = line.replaceAll("^[#*\\-\\s]+", "").replace("**", "").trim();
            if (!trimmed.isEmpty()) return trimmed;
        }
        return "";
    }

    // ── Roles ──

    private View buildOnboarding() {
        LinearLayout wrap = kit.column();
        TextView title = kit.heading("How will you use this phone?", kit.compact ? 20f : 24f, UiKit.BOLD);
        title.setLetterSpacing(-0.015f);
        wrap.addView(title, kit.fullWidth(0));
        wrap.addView(kit.body("You can change this anytime.", R.color.on_surface_variant), kit.fullWidth(4));

        boolean suggestSender = isSamsungDevice();
        View receiver = roleCard(HotspotPeerStore.ROLE_CLIENT, !suggestSender, false);
        View sender = roleCard(HotspotPeerStore.ROLE_HOST, suggestSender, false);
        if (kit.wide) {
            LinearLayout pair = kit.row();
            pair.setBaselineAligned(false);
            LinearLayout.LayoutParams left = kit.weighted(1f, 0);
            LinearLayout.LayoutParams right = kit.weighted(1f, 16);
            left.height = ViewGroup.LayoutParams.MATCH_PARENT;
            right.height = ViewGroup.LayoutParams.MATCH_PARENT;
            pair.addView(receiver, left);
            pair.addView(sender, right);
            wrap.addView(pair, kit.fullWidth(20));
        } else {
            wrap.addView(receiver, kit.fullWidth(20));
            wrap.addView(sender, kit.fullWidth(12));
        }
        wrap.addView(roleCard(HotspotPeerStore.ROLE_BOTH, false, true), kit.fullWidth(kit.wide ? 16 : 12));
        return wrap;
    }

    private View roleCard(String role, boolean suggested, boolean small) {
        LinearLayout card = small ? kit.row() : kit.column();
        float radius = kit.cardRadius();
        card.setBackground(kit.ripple(kit.cardShape(R.color.surface_card, radius), radius));
        int pad = kit.dp(small ? 14 : kit.compact ? 14 : 18);
        card.setPadding(pad, pad, pad, pad);
        card.setMinimumHeight(kit.dp(72));

        FrameLayout badge = iconBadge(roleIcon(role), small ? 40 : 48,
                R.color.primary_container, R.color.on_primary_container);
        LinearLayout copy = kit.column();
        copy.addView(kit.text(roleName(role), 17f, R.color.on_surface, UiKit.SEMIBOLD), kit.fullWidth(0));
        copy.addView(kit.body(roleSummary(role), R.color.on_surface_variant), kit.fullWidth(2));
        if (small) {
            card.addView(badge, kit.square(40, 0));
            card.addView(copy, kit.weighted(1f, 12));
        } else {
            LinearLayout top = kit.row();
            top.addView(badge, kit.square(48, 0));
            top.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
            if (suggested) {
                top.addView(kit.chip("Suggested", R.color.on_surface_variant, R.color.surface_high),
                        kit.wrap(8));
            }
            card.addView(top, kit.fullWidth(0));
            card.addView(copy, kit.fullWidth(12));
        }
        card.setContentDescription(roleName(role) + ". " + roleSummary(role)
                + (suggested ? ". Suggested for this phone" : ""));
        asButton(card);
        card.setOnClickListener(v -> {
            UiKit.tick(v);
            selectRole(role);
        });
        return card;
    }

    private void showRoleSheet() {
        BottomSheetDialog sheet = new BottomSheetDialog(this);
        LinearLayout list = sheetList("Use this phone as");
        String selected = role();
        for (String role : new String[] {HotspotPeerStore.ROLE_CLIENT,
                HotspotPeerStore.ROLE_HOST, HotspotPeerStore.ROLE_BOTH}) {
            boolean isSelected = role.equals(selected);
            View row = sheetRow(roleIcon(role), roleName(role), roleSummary(role),
                    isSelected ? R.drawable.ic_check : 0, 72, () -> {
                        sheet.dismiss();
                        if (!isSelected) selectRole(role);
                    });
            row.setSelected(isSelected);
            list.addView(row, kit.fullWidth(0));
        }
        showSheet(sheet, list);
    }

    private void selectRole(String role) {
        String previous = role();
        boolean wasSharing = HotspotPeerStore.isHostEnabled(this);
        boolean stopsSharing = HotspotPeerStore.ROLE_CLIENT.equals(role) && wasSharing;
        HotspotPeerStore.setDeviceRole(this, role);
        if (stopsSharing) {
            HotspotPeerStore.setHostEnabled(this, false);
            if (!OtpForwarder.isOtpForwardEnabled(this)) {
                HotspotHostService.stop(this);
            }
        }
        restoredScroll = 0;
        mount();
        requestMissingPermissions();
        pollPeers();
        if (stopsSharing) {
            showFeedback("Remote wake turned off", false, "Undo", () -> {
                HotspotPeerStore.setDeviceRole(this, previous);
                HotspotPeerStore.setHostEnabled(this, true);
                mount();
                startHostServiceIfAllowed();
                pollPeers();
            });
        }
    }

    // ── Receiver ──

    private View buildReceiverSection(boolean titled) {
        LinearLayout section = kit.column();
        if (titled) {
            section.addView(kit.heading("Your phones", 17f, UiKit.SEMIBOLD), kit.fullWidth(0));
        }
        smartPickButton = kit.button("Smart pick best phone", UiKit.Style.TONAL, v -> smartPick());
        smartPickButton.setIconResource(R.drawable.ic_bolt);
        smartPickButton.setVisibility(View.GONE);
        section.addView(smartPickButton, kit.fullWidth(titled ? 10 : 0));

        peersContainer = kit.column();
        section.addView(peersContainer, kit.fullWidth(10));
        section.addView(buildTileCard(), kit.fullWidth(12));
        section.addView(buildReceiverAutomationCard(), kit.fullWidth(12));
        return section;
    }

    private void smartPick() {
        List<HotspotPeerStore.Peer> peers = HotspotPeerStore.loadPeers(this);
        if (peers.isEmpty() || PeerSession.isBusy() || pickingBest) return;
        Context app = getApplicationContext();
        boolean started = SmartHostPicker.pick(app, peers, best -> {
            pickingBest = false;
            if (isDestroyed()) return;
            refreshPeers();
            if (best == null) return;
            if (PeerSession.send(app, best.peer, HotspotProtocol.CMD_ON)) {
                showFeedback("Smart pick · " + best.reason, false);
            }
        });
        if (started) {
            pickingBest = true;
            refreshPeers();
        }
    }

    private View buildReceiverAutomationCard() {
        LinearLayout card = kit.card();
        int pad = kit.cardPadDp();
        card.setPadding(0, kit.dp(4), 0, kit.dp(4));

        LinearLayout body = kit.column();
        body.setPadding(kit.dp(pad), 0, kit.dp(pad), kit.dp(pad - 4));
        body.setVisibility(receiverAutoOpen ? View.VISIBLE : View.GONE);
        card.addView(disclosure("Automation & alerts", pad, receiverAutoOpen, body,
                open -> receiverAutoOpen = open), kit.fullWidth(0));
        card.addView(body, kit.fullWidth(0));

        MaterialSwitch autoOff = new MaterialSwitch(this);
        autoOff.setText("Auto-off on home or café Wi-Fi");
        autoOff.setChecked(AutoOffController.isAutoOffEnabled(this));
        autoOff.setOnCheckedChangeListener((b, on) -> {
            UiKit.toggle(b, on);
            AutoOffController.setAutoOffEnabled(this, on);
            if (!on) AutoOffController.stopMonitoring();
        });
        body.addView(autoOff, kit.fullWidth(0));
        body.addView(kit.text("Automatically turns off your host phone's hotspot once this phone joins regular Wi-Fi.",
                13f, R.color.on_surface_variant, UiKit.REGULAR), kit.fullWidth(2));

        MaterialSwitch batAlert = new MaterialSwitch(this);
        batAlert.setText("Battery & power-bank alerts");
        batAlert.setChecked(BatteryAlertManager.isAlertsEnabled(this));
        batAlert.setOnCheckedChangeListener((b, on) -> {
            UiKit.toggle(b, on);
            BatteryAlertManager.setAlertsEnabled(this, on);
        });
        body.addView(batAlert, kit.fullWidth(12));
        body.addView(kit.text("Notify when a charging host reaches "
                + BatteryAlertManager.getChargeTargetPct(this) + "% or drops below "
                + BatteryAlertManager.getLowBatteryPct(this) + "%.",
                13f, R.color.on_surface_variant, UiKit.REGULAR), kit.fullWidth(2));

        otpReceiverSwitch = new MaterialSwitch(this);
        otpReceiverSwitch.setText("Receive SMS 2FA codes over Bluetooth");
        otpReceiverSwitch.setChecked(OtpForwarder.isOtpForwardEnabled(this));
        otpReceiverSwitch.setOnCheckedChangeListener((b, on) -> {
            if (bindingOtp) return;
            UiKit.toggle(b, on);
            toggleOtpForwarding(on, false);
        });
        body.addView(otpReceiverSwitch, kit.fullWidth(12));
        body.addView(kit.text("Lets your Sender phones beam login verification codes here with a 1-tap Copy button.",
                13f, R.color.on_surface_variant, UiKit.REGULAR), kit.fullWidth(2));

        return card;
    }

    private void pollPeers() {
        if (isReceiver()) PeerSession.poll(this);
    }

    private void refreshPeers() {
        if (peersContainer == null) return;
        if (tileAddButton != null) {
            tileAddButton.setVisibility(UiPrefs.isQsTileAdded(this) ? View.GONE : View.VISIBLE);
        }
        List<HotspotPeerStore.Peer> peers = HotspotPeerStore.loadPeers(this);
        List<PeerUiModel> models = PeerSession.models(this, peers, System.currentTimeMillis());
        if (smartPickButton != null) {
            smartPickButton.setVisibility(models.size() >= 2 ? View.VISIBLE : View.GONE);
            smartPickButton.setEnabled(!pickingBest && !PeerSession.isBusy());
            smartPickButton.setText(pickingBest ? "Finding best phone…" : "Smart pick best phone");
        }
        List<String> wanted = new ArrayList<>();
        for (PeerUiModel m : models) wanted.add(m.address);
        if (!peersMounted || !wanted.equals(new ArrayList<>(peerCards.keySet()))) layoutPeers(wanted);
        for (PeerUiModel m : models) {
            PeerCardView card = peerCards.get(m.address);
            card.bind(m);
            card.bindSession(SessionUsageTracker.getActiveSession(this, m.address));
        }
    }

    /** Runs only when phones are added or removed; polls rebind the existing cards. */
    private void layoutPeers(List<String> addresses) {
        peersMounted = true;
        for (PeerCardView card : peerCards.values()) {
            if (card.getParent() != null) ((ViewGroup) card.getParent()).removeView(card);
        }
        peersContainer.removeAllViews();
        Map<String, PeerCardView> next = new LinkedHashMap<>();
        for (String address : addresses) {
            PeerCardView card = peerCards.get(address);
            next.put(address, card != null ? card
                    : new PeerCardView(kit, PeerCardView.Mode.FULL, this));
        }
        peerCards.clear();
        peerCards.putAll(next);

        if (addresses.isEmpty()) {
            peersContainer.addView(buildNoPhonesCard(), kit.fullWidth(0));
            return;
        }
        List<View> cells = new ArrayList<>(next.values());
        if (kit.wide && HotspotPeerStore.ROLE_CLIENT.equals(role())) {
            boolean odd = cells.size() % 2 == 1;
            if (odd) cells.add(buildAddPhoneCell());
            for (int i = 0; i < cells.size(); i += 2) {
                LinearLayout row = kit.row();
                row.setBaselineAligned(false);
                row.setGravity(Gravity.TOP);
                row.addView(cells.get(i), kit.weighted(1f, 0));
                row.addView(cells.get(i + 1), kit.weighted(1f, 16));
                peersContainer.addView(row, kit.fullWidth(i == 0 ? 0 : 16));
            }
            if (odd) return;
        } else {
            for (int i = 0; i < cells.size(); i++) {
                peersContainer.addView(cells.get(i), kit.fullWidth(i == 0 ? 0 : 12));
            }
        }
        peersContainer.addView(addPhoneButton(UiKit.Style.TEXT), kit.fullWidth(8));
    }

    private MaterialButton addPhoneButton(UiKit.Style style) {
        MaterialButton b = kit.button("Add phone", style, v -> showAddPhoneSheet());
        b.setIconResource(R.drawable.ic_add);
        return b;
    }

    private View buildAddPhoneCell() {
        LinearLayout cell = kit.card();
        cell.setGravity(Gravity.CENTER_HORIZONTAL);
        cell.addView(kit.text("Have another phone?", 17f, R.color.on_surface, UiKit.SEMIBOLD),
                kit.fullWidth(0));
        cell.addView(kit.body("Add it to compare data and wake whichever has more left.",
                R.color.on_surface_variant), kit.fullWidth(4));
        cell.addView(addPhoneButton(UiKit.Style.TONAL), kit.fullWidth(14));
        return cell;
    }

    private View buildNoPhonesCard() {
        LinearLayout empty = kit.card();
        empty.setGravity(Gravity.CENTER_HORIZONTAL);
        empty.addView(iconBadge(R.drawable.ic_phone, 56, R.color.primary_container,
                R.color.on_primary_container), kit.square(56, 0));
        TextView title = kit.heading("Add your first phone", 18f, UiKit.BOLD);
        title.setGravity(Gravity.CENTER);
        empty.addView(title, kit.fullWidth(14));
        TextView body = kit.body("Pair it in Bluetooth settings, then add it here. "
                + "Install AutoHotspot on it too, as a Sender.", R.color.on_surface_variant);
        body.setGravity(Gravity.CENTER);
        empty.addView(body, kit.fullWidth(4));
        empty.addView(addPhoneButton(UiKit.Style.FILLED), kit.fullWidth(16));
        return empty;
    }

    private View buildTileCard() {
        LinearLayout card = kit.column();
        float radius = kit.cardRadius();
        card.setBackground(kit.cardShape(R.color.surface_card, radius));
        int pad = kit.cardPadDp();
        card.setPadding(kit.dp(pad), kit.dp(12), kit.dp(pad), kit.dp(12));

        LinearLayout top = kit.row();
        top.addView(kit.icon(R.drawable.ic_tile, R.color.on_surface_variant), kit.square(24, 0));
        LinearLayout copy = kit.column();
        copy.addView(kit.text("Quick Settings tile", 15f, R.color.on_surface, UiKit.SEMIBOLD),
                kit.fullWidth(0));
        copy.addView(kit.text("Wake a phone from any screen", 13f, R.color.on_surface_variant,
                UiKit.REGULAR), kit.fullWidth(1));
        top.addView(copy, kit.weighted(1f, 12));
        MaterialButton add = kit.button("Add", UiKit.Style.TONAL, v -> requestAddTile());
        add.setContentDescription("Add Quick Settings tile");
        top.addView(add, kit.wrap(8));
        tileAddButton = add;
        card.addView(top, kit.fullWidth(0));

        TextView modeHint = kit.text(TileActionMode.descriptionForMode(
                TileActionMode.getMode(this)), 13f, R.color.on_surface_variant, UiKit.REGULAR);
        MaterialSwitch smartWake = new MaterialSwitch(this);
        smartWake.setText(TileActionMode.labelForMode(TileActionMode.MODE_SMART_WAKE));
        smartWake.setChecked(TileActionMode.isInstantSmartWake(this));
        smartWake.setOnCheckedChangeListener((b, checked) -> {
            UiKit.toggle(b, checked);
            String mode = checked ? TileActionMode.MODE_SMART_WAKE : TileActionMode.MODE_PICKER;
            TileActionMode.setMode(this, mode);
            modeHint.setText(TileActionMode.descriptionForMode(mode));
        });
        card.addView(smartWake, kit.fullWidth(8));
        card.addView(modeHint, kit.fullWidth(2));
        return card;
    }

    private void requestAddTile() {
        if (Build.VERSION.SDK_INT >= 33) {
            StatusBarManager sbm = getSystemService(StatusBarManager.class);
            if (sbm != null) {
                try {
                    sbm.requestAddTileService(
                            new ComponentName(this, AutoHotspotTileService.class),
                            "Auto Hotspot",
                            Icon.createWithResource(this, R.drawable.ic_hotspot_tile),
                            getMainExecutor(),
                            this::onTileRequestResult);
                    return;
                } catch (RuntimeException ignored) {}
            }
        }
        showFeedback("Swipe down twice, tap Edit, then drag Auto Hotspot into your tiles.", false);
    }

    private void onTileRequestResult(int result) {
        if (isDestroyed() || Build.VERSION.SDK_INT < 33) return;
        if (result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED
                || result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED) {
            UiPrefs.setQsTileAdded(this, true);
            refreshPeers();
            showFeedback("Auto Hotspot is in Quick Settings", false);
        }
    }

    private HotspotPeerStore.Peer findPeer(String address) {
        for (HotspotPeerStore.Peer p : HotspotPeerStore.loadPeers(this)) {
            if (p.btAddress.equalsIgnoreCase(address)) return p;
        }
        return null;
    }

    private void send(String address, String command) {
        HotspotPeerStore.Peer peer = findPeer(address);
        if (peer != null) PeerSession.send(this, peer, command);
    }

    @Override
    public void onConnect(String address) {
        send(address, HotspotProtocol.CMD_ON);
    }

    @Override
    public void onTurnOff(String address) {
        send(address, HotspotProtocol.CMD_OFF);
    }

    @Override
    public void onMore(String address, View anchor) {
        HotspotPeerStore.Peer peer = findPeer(address);
        if (peer == null) return;
        PopupMenu menu = new PopupMenu(this, anchor, Gravity.END);
        menu.setForceShowIcon(true);
        addMenuItem(menu, "Turn off hotspot", R.drawable.ic_power, R.color.on_surface_variant,
                () -> send(address, HotspotProtocol.CMD_OFF));
        long offIn = HotspotSleepTimer.getActiveTimerForPeer(this, address, System.currentTimeMillis());
        if (offIn > 0L) {
            addMenuItem(menu, "Cancel timer (" + HotspotSleepTimer.formatRemaining(offIn) + ")",
                    R.drawable.ic_power, R.color.warning, () -> {
                        HotspotSleepTimer.cancel(this);
                        showFeedback("Auto-off timer cancelled", false);
                    });
        } else {
            addMenuItem(menu, "Auto-off timer…", R.drawable.ic_power, R.color.on_surface_variant,
                    () -> showSleepTimerDialog(peer));
        }
        addMenuItem(menu, "Ring phone", R.drawable.ic_phone, R.color.on_surface_variant,
                () -> send(address, PhoneRinger.CMD_RING));
        addMenuItem(menu, "Check connection", R.drawable.ic_bluetooth, R.color.on_surface_variant,
                () -> send(address, HotspotProtocol.CMD_PING));
        addMenuItem(menu, "Edit details", R.drawable.ic_edit, R.color.on_surface_variant,
                () -> showEditPhoneDialog(peer, false));
        addMenuItem(menu, "Remove phone", R.drawable.ic_delete, R.color.error,
                () -> confirmRemove(peer));
        menu.show();
    }

    private void showSleepTimerDialog(HotspotPeerStore.Peer peer) {
        int[] presets = HotspotSleepTimer.PRESET_MINUTES;
        String[] labels = new String[presets.length];
        for (int i = 0; i < presets.length; i++) labels[i] = "Turn off in " + presets[i] + "m";
        show(new MaterialAlertDialogBuilder(this)
                .setTitle("Auto-off timer")
                .setItems(labels, (d, which) -> {
                    HotspotSleepTimer.schedule(this, peer, presets[which],
                            MainActivity::onSleepTimerFired);
                    showFeedback(peer.name + ": hotspot turns off in " + presets[which] + "m", false);
                })
                .setNegativeButton("Cancel", null)
                .create());
    }

    private static void onSleepTimerFired(HotspotPeerStore.Peer peer, boolean ok, String message) {
        MainActivity a = current.get();
        if (a == null || a.isDestroyed()) return;
        a.refreshPeers();
        a.showFeedback(message, !ok);
    }

    private void addMenuItem(PopupMenu menu, String title, int iconRes, int tintRes, Runnable action) {
        MenuItem item = menu.getMenu().add(Menu.NONE, Menu.NONE, Menu.NONE, title);
        item.setIcon(iconRes);
        item.setIconTintList(ColorStateList.valueOf(kit.c(tintRes)));
        item.setOnMenuItemClickListener(i -> {
            action.run();
            return true;
        });
    }

    private void confirmRemove(HotspotPeerStore.Peer peer) {
        show(new MaterialAlertDialogBuilder(this)
                .setTitle("Remove " + peer.name + "?")
                .setMessage("Its saved Wi-Fi details and last known data are deleted from this phone. "
                        + "The Bluetooth pairing stays.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Remove", (d, w) -> {
                    if (HotspotSleepTimer.getActiveTimerForPeer(this, peer.btAddress,
                            System.currentTimeMillis()) > 0L) {
                        HotspotSleepTimer.cancel(this);
                    }
                    HotspotPeerStore.removePeer(this, peer.btAddress);
                    PeerSession.forget(this, peer.btAddress);
                    AutoHotspotWidgetProvider.updateAllWidgets(this);
                    refreshPeers();
                    showFeedback("Removed " + peer.name, false);
                })
                .create());
    }

    @Override
    public void onPeersChanged() {
        refreshPeers();
    }

    @Override
    public void onCommandFinished(boolean ok) {
        if (hasWindowFocus()) UiKit.result(scroll, ok);
    }

    // ── Add and edit phones ──

    @SuppressLint("MissingPermission") // Checked on the first line.
    private void showAddPhoneSheet() {
        if (!granted(Manifest.permission.BLUETOOTH_CONNECT)) {
            requestMissingPermissions();
            return;
        }
        BluetoothAdapter adapter = bluetoothAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            showFeedback("Turn on Bluetooth to see your paired phones.", true, "Turn on",
                    this::openBluetoothSettings);
            return;
        }
        Set<BluetoothDevice> bonded = adapter.getBondedDevices();
        List<BluetoothDevice> phones = new ArrayList<>();
        List<BluetoothDevice> others = new ArrayList<>();
        for (BluetoothDevice d : bonded == null ? Collections.<BluetoothDevice>emptySet() : bonded) {
            BluetoothClass cls = d.getBluetoothClass();
            boolean isPhone = cls != null
                    && cls.getMajorDeviceClass() == BluetoothClass.Device.Major.PHONE;
            // A saved device was already confirmed as a phone, whatever class it reports.
            (isPhone || findPeer(d.getAddress()) != null ? phones : others).add(d);
        }
        Comparator<BluetoothDevice> byName =
                Comparator.comparing(d -> deviceName(d).toLowerCase(Locale.getDefault()));
        phones.sort(byName);
        others.sort(byName);

        BottomSheetDialog sheet = new BottomSheetDialog(this);
        LinearLayout list = sheetList("Add a paired phone");
        for (BluetoothDevice d : phones) {
            list.addView(deviceRow(sheet, d, R.drawable.ic_phone), kit.fullWidth(0));
        }
        if (phones.isEmpty()) {
            TextView none = kit.body(others.isEmpty()
                    ? "Nothing is paired yet. Pair your other phone in Bluetooth settings first."
                    : "No paired phones found. If yours is listed as another device, pick it below.",
                    R.color.on_surface_variant);
            none.setPadding(kit.dp(20), 0, kit.dp(20), kit.dp(8));
            list.addView(none, kit.fullWidth(0));
        }
        if (!others.isEmpty()) {
            LinearLayout otherList = kit.column();
            for (BluetoothDevice d : others) {
                otherList.addView(deviceRow(sheet, d, R.drawable.ic_bluetooth), kit.fullWidth(0));
            }
            boolean open = phones.isEmpty();
            otherList.setVisibility(open ? View.VISIBLE : View.GONE);
            list.addView(disclosure("Other Bluetooth devices", 20, open, otherList, isOpen -> {}),
                    kit.fullWidth(0));
            list.addView(otherList, kit.fullWidth(0));
        }
        LinearLayout.LayoutParams pairLp = kit.fullWidth(8);
        pairLp.setMarginStart(kit.dp(20));
        pairLp.setMarginEnd(kit.dp(20));
        list.addView(kit.button("Pair a new phone", UiKit.Style.TONAL, v -> {
            sheet.dismiss();
            openBluetoothSettings();
        }), pairLp);
        showSheet(sheet, list);
    }

    @SuppressLint("MissingPermission") // Only reached with BLUETOOTH_CONNECT granted.
    private static String deviceName(BluetoothDevice d) {
        String name = d.getName();
        return TextUtils.isEmpty(name) ? d.getAddress() : name;
    }

    private View deviceRow(BottomSheetDialog sheet, BluetoothDevice device, int iconRes) {
        String deviceName = deviceName(device);
        HotspotPeerStore.Peer saved = findPeer(device.getAddress());
        return sheetRow(iconRes, saved != null ? saved.name : deviceName,
                saved != null ? "Added. Tap to edit" : null,
                saved != null ? R.drawable.ic_check : 0, 56, () -> {
                    sheet.dismiss();
                    // An added phone opens with everything saved, so Save can't blank its password.
                    showEditPhoneDialog(saved != null ? saved : new HotspotPeerStore.Peer(
                            deviceName, device.getAddress(), deviceName, ""), saved == null);
                });
    }

    private void showEditPhoneDialog(HotspotPeerStore.Peer peer, boolean adding) {
        LinearLayout form = dialogForm();
        TextInputLayout name = textField("Name", peer.name, null);
        TextInputLayout ssid = textField("Hotspot Wi-Fi name (optional)", peer.ssid,
                "Lets this phone join by itself after waking it");
        TextInputLayout password = textField("Hotspot password (optional)", "",
                "Leave blank if this phone already knows it");
        EditText passwordEdit = password.getEditText();
        passwordEdit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        passwordEdit.setText(peer.password);
        passwordEdit.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        password.setEndIconMode(TextInputLayout.END_ICON_PASSWORD_TOGGLE);
        form.addView(name, kit.fullWidth(4));
        form.addView(ssid, kit.fullWidth(10));
        form.addView(password, kit.fullWidth(10));

        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle(adding ? "Add " + peer.name : "Edit " + peer.name)
                .setView(scrolling(form))
                .setNegativeButton("Cancel", null)
                .setPositiveButton(adding ? "Add" : "Save", null)
                .create();
        showValidated(dialog, () -> {
            String newName = fieldText(name).trim();
            String newSsid = fieldText(ssid).trim();
            String newPassword = fieldText(password);
            name.setError(newName.isEmpty() ? "Enter a name" : null);
            ssid.setError(UiKit.ssidError(newSsid));
            password.setError(UiKit.passwordError(newPassword));
            if (focusFirstError(name, ssid, password)) return false;
            HotspotPeerStore.savePeer(this, new HotspotPeerStore.Peer(
                    newName, peer.btAddress, newSsid, newPassword));
            AutoHotspotWidgetProvider.updateAllWidgets(this);
            refreshPeers();
            pollPeers();
            showFeedback((adding ? "Added " : "Saved ") + newName, false);
            return true;
        });
    }

    // ── Sender ──

    private View buildSenderSection(boolean titled) {
        LinearLayout section = kit.column();
        if (titled) {
            section.addView(kit.heading("Share this phone", 17f, UiKit.SEMIBOLD), kit.fullWidth(0));
        }
        section.addView(buildHostPanel(), kit.fullWidth(titled ? 10 : 0));
        planCard = kit.card();
        section.addView(planCard, kit.fullWidth(12));
        section.addView(buildSenderAutomationCard(), kit.fullWidth(12));
        if (isSamsungDevice() || isRoutinesInstalled()) {
            routineCard = kit.card();
            section.addView(routineCard, kit.fullWidth(12));
            rebuildRoutineCard();
        } else {
            section.addView(kit.text("Turning the hotspot on needs an automation that reacts to "
                    + "AutoHotspot's HOTSPOT_ON notification. Samsung phones have one built in: "
                    + "Modes and Routines.", 13f, R.color.on_surface_variant, UiKit.REGULAR),
                    kit.fullWidth(12));
        }
        return section;
    }

    private View buildHostPanel() {
        hostPanel = kit.column();
        LinearLayout row = kit.row();
        row.setMinimumHeight(kit.dp(88));
        int pad = kit.cardPadDp();
        row.setPadding(kit.dp(pad), kit.dp(12), kit.dp(pad), kit.dp(12));
        row.setBackground(kit.ripple(null, kit.cardRadius()));
        hostIcon = kit.icon(R.drawable.ic_hotspot_tile, R.color.on_surface_variant);
        if (!kit.compact) row.addView(hostIcon, kit.square(28, 0));
        LinearLayout copy = kit.column();
        copy.addView(kit.text("Remote wake", 18f, R.color.on_surface, UiKit.BOLD), kit.fullWidth(0));
        hostStatus = kit.body("", R.color.on_surface_variant);
        copy.addView(hostStatus, kit.fullWidth(2));
        row.addView(copy, kit.weighted(1f, kit.compact ? 0 : 14));

        hostSwitch = new MaterialSwitch(this);
        hostSwitch.setClickable(false); // The whole row is the control.
        hostSwitch.setFocusable(false);
        hostSwitch.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        hostSwitch.setOnCheckedChangeListener((b, checked) -> {
            if (bindingHost) return;
            UiKit.toggle(b, checked);
            setHostEnabled(checked);
        });
        row.addView(hostSwitch, kit.wrap(12));
        row.setOnClickListener(v -> hostSwitch.toggle());
        row.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(android.widget.Switch.class.getName());
                info.setCheckable(true);
                info.setChecked(HotspotPeerStore.isHostEnabled(MainActivity.this));
            }
        });
        hostPanel.addView(row, kit.fullWidth(0));

        hostFix = kit.button("", UiKit.Style.WARNING, v -> {
            if (hostState() == HostState.BLUETOOTH_OFF) openBluetoothSettings();
            else requestMissingPermissions();
        });
        LinearLayout.LayoutParams fixLp = kit.fullWidth(0);
        fixLp.setMargins(kit.dp(pad), 0, kit.dp(pad), kit.dp(pad));
        hostPanel.addView(hostFix, fixLp);
        return hostPanel;
    }

    private void setHostEnabled(boolean enabled) {
        HotspotPeerStore.setHostEnabled(this, enabled);
        if (enabled) {
            startHostServiceIfAllowed();
            requestMissingPermissions();
        } else {
            if (!OtpForwarder.isOtpForwardEnabled(this)) {
                HotspotHostService.stop(this);
            }
        }
        refreshHost();
    }

    private View buildSenderAutomationCard() {
        LinearLayout card = kit.card();
        int pad = kit.cardPadDp();
        card.setPadding(0, kit.dp(4), 0, kit.dp(4));

        LinearLayout body = kit.column();
        body.setPadding(kit.dp(pad), 0, kit.dp(pad), kit.dp(pad - 4));
        body.setVisibility(senderAutoOpen ? View.VISIBLE : View.GONE);
        card.addView(disclosure("Guardrails & SMS sync", pad, senderAutoOpen, body,
                open -> senderAutoOpen = open), kit.fullWidth(0));
        card.addView(body, kit.fullWidth(0));

        MaterialSwitch batGuard = new MaterialSwitch(this);
        batGuard.setText("Battery floor (" + HostGuardrailManager.getMinBatteryPct(this) + "%)");
        batGuard.setChecked(HostGuardrailManager.isBatteryGuardEnabled(this));
        batGuard.setOnCheckedChangeListener((b, on) -> {
            UiKit.toggle(b, on);
            HostGuardrailManager.setBatteryGuard(this, on, HostGuardrailManager.getMinBatteryPct(this));
        });
        body.addView(batGuard, kit.fullWidth(0));
        body.addView(kit.text("Refuses remote wake below this level unless charging.",
                13f, R.color.on_surface_variant, UiKit.REGULAR), kit.fullWidth(2));

        MaterialSwitch dataGuard = new MaterialSwitch(this);
        dataGuard.setText("Data floor (" + PeerUiModel.trimZero(HostGuardrailManager.getMinRemainingGb(this)) + " GB)");
        dataGuard.setChecked(HostGuardrailManager.isDataGuardEnabled(this));
        dataGuard.setOnCheckedChangeListener((b, on) -> {
            UiKit.toggle(b, on);
            HostGuardrailManager.setDataGuard(this, on, HostGuardrailManager.getMinRemainingGb(this));
        });
        body.addView(dataGuard, kit.fullWidth(12));
        body.addView(kit.text("Refuses remote wake when remaining GB drops below this limit.",
                13f, R.color.on_surface_variant, UiKit.REGULAR), kit.fullWidth(2));

        smsSwitch = new MaterialSwitch(this);
        smsSwitch.setText("Auto-sync from Vodafone SMS");
        smsSwitch.setOnCheckedChangeListener((b, checked) -> {
            if (bindingSms) return;
            UiKit.toggle(b, checked);
            if (checked && !granted(Manifest.permission.RECEIVE_SMS)) {
                requestPermissions(new String[] {Manifest.permission.RECEIVE_SMS}, REQ_SMS_VODAFONE);
            } else {
                VodafoneSmsReceiver.setSmsSyncEnabled(this, checked);
            }
            refreshSmsSync();
        });
        body.addView(smsSwitch, kit.fullWidth(12));
        smsStatus = kit.text("", 13f, R.color.on_surface_variant, UiKit.REGULAR);
        body.addView(smsStatus, kit.fullWidth(2));
        refreshSmsSync();

        otpSenderSwitch = new MaterialSwitch(this);
        otpSenderSwitch.setText("Forward SMS 2FA codes to paired phones");
        otpSenderSwitch.setChecked(OtpForwarder.isOtpForwardEnabled(this));
        otpSenderSwitch.setOnCheckedChangeListener((b, on) -> {
            if (bindingOtp) return;
            UiKit.toggle(b, on);
            toggleOtpForwarding(on, true);
        });
        body.addView(otpSenderSwitch, kit.fullWidth(12));
        body.addView(kit.text("Beams incoming login codes over Bluetooth to phones saved in AutoHotspot.",
                13f, R.color.on_surface_variant, UiKit.REGULAR), kit.fullWidth(2));

        return card;
    }

    private void refreshSmsSync() {
        if (smsSwitch == null || smsStatus == null) return;
        boolean on = VodafoneSmsReceiver.isSmsSyncEnabled(this)
                && granted(Manifest.permission.RECEIVE_SMS);
        bindingSms = true;
        smsSwitch.setChecked(on);
        bindingSms = false;
        String last = VodafoneSmsReceiver.getLastSyncSummary(this);
        smsStatus.setText(!on
                ? "Off. Turn on to update GB left and renewals from Vodafone's texts."
                : !DataPlanTracker.loadConfig(this).enabled
                ? "Set up a data plan first."
                : last.isEmpty() ? "On. Waiting for the next Vodafone SMS." : last);
    }

    private void toggleOtpForwarding(boolean on, boolean needsSmsPermission) {
        if (on && needsSmsPermission && !granted(Manifest.permission.RECEIVE_SMS)) {
            requestPermissions(new String[] {Manifest.permission.RECEIVE_SMS}, REQ_SMS_OTP);
            refreshOtpSwitches();
            return;
        }
        OtpForwarder.setOtpForwardEnabled(this, on);
        if (on) {
            requestMissingPermissions();
            startHostServiceIfAllowed();
        } else if (!HotspotPeerStore.isHostEnabled(this)) {
            HotspotHostService.stop(this);
        }
        refreshOtpSwitches();
    }

    private void refreshOtpSwitches() {
        boolean on = OtpForwarder.isOtpForwardEnabled(this);
        bindingOtp = true;
        if (otpSenderSwitch != null) {
            otpSenderSwitch.setChecked(on && granted(Manifest.permission.RECEIVE_SMS));
        }
        if (otpReceiverSwitch != null) {
            otpReceiverSwitch.setChecked(on);
        }
        bindingOtp = false;
    }

    private void refreshHost() {
        if (hostPanel == null) return;
        HostState state = hostState();
        bindingHost = true;
        hostSwitch.setChecked(state != HostState.OFF);
        bindingHost = false;

        int bg = R.color.surface_card;
        int fg = R.color.on_surface_variant;
        String text = "Off. Turn on so paired phones can wake this hotspot.";
        if (state == HostState.READY) {
            bg = R.color.success_container;
            fg = R.color.success;
            text = "Ready. Paired phones can wake this hotspot.";
        } else if (state != HostState.OFF) {
            bg = R.color.warning_container;
            fg = R.color.warning;
            text = state == HostState.BLUETOOTH_OFF ? "Bluetooth is off" : "Permission needed";
        }
        hostPanel.setBackground(state == HostState.OFF
                ? kit.cardShape(bg, kit.cardRadius()) : kit.shape(bg, kit.cardRadius()));
        kit.setIcon(hostIcon, R.drawable.ic_hotspot_tile, fg);
        if (!TextUtils.equals(hostStatus.getText(), text)) hostStatus.setText(text);
        hostStatus.setTextColor(kit.c(fg));
        boolean broken = state == HostState.BLUETOOTH_OFF || state == HostState.PERMISSION_NEEDED;
        // In Both mode the banner at the top of the screen already offers the same fix.
        hostFix.setVisibility(broken && !isReceiver() ? View.VISIBLE : View.GONE);
        hostFix.setText(fixLabel(state == HostState.PERMISSION_NEEDED));
    }

    // ── Data plan ──

    private void refreshPlan() {
        if (planCard == null) return;
        DataPlanTracker.PlanConfig cfg = DataPlanTracker.loadConfig(this);
        if (!cfg.enabled || cfg.totalGb <= 0.0) {
            if (!"setup".equals(planShape)) buildPlanSetup();
            planShape = "setup";
            refreshSmsSync();
            return;
        }
        HotspotProtocol.HostStatus status = DataPlanTracker.buildLiveStatus(this, "");
        // Rebuild only when the card's structure changes, so the gauge can animate between values.
        String shape = status.usageAccessGranted ? "live" : usageRequested ? "blocked" : "no-access";
        if (!shape.equals(planShape)) buildPlanHero(status.usageAccessGranted);
        planShape = shape;
        planBinder.accept(status);
        refreshSmsSync();
    }

    private void buildPlanSetup() {
        planCard.removeAllViews();
        planCard.addView(kit.text("Mobile data", 17f, R.color.on_surface, UiKit.SEMIBOLD), kit.fullWidth(0));
        planCard.addView(kit.body("Track the GB left on this SIM and show it on your other phones.",
                R.color.on_surface_variant), kit.fullWidth(4));
        planCard.addView(kit.button("Set up data plan", UiKit.Style.TONAL, v -> showPlanDialog()),
                kit.fullWidth(14));
    }

    private void buildPlanHero(boolean usageOk) {
        planCard.removeAllViews();
        planCard.addView(kit.text("Mobile data", 17f, R.color.on_surface, UiKit.SEMIBOLD), kit.fullWidth(0));

        LinearLayout numbers = kit.baselineRow();
        TextView hero = kit.hero(kit.compact ? 42f : 56f, -0.03f);
        numbers.addView(hero, kit.wrap(0));
        TextView of = kit.number("", kit.compact ? 14f : 16f, R.color.on_surface_variant, UiKit.MEDIUM);
        of.setMaxLines(2);
        numbers.addView(of, kit.weighted(1f, 8));
        planCard.addView(numbers, kit.fullWidth(8));

        planGauge = new DataGaugeView(this, kit.dp(14));
        planCard.addView(planGauge, kit.fullWidth(12));

        TextView days = kit.number("", 14f, R.color.on_surface, UiKit.SEMIBOLD);
        TextView renews = kit.number("", 14f, R.color.on_surface_variant, UiKit.REGULAR);
        LinearLayout cycle = kit.largeText ? kit.column() : kit.row();
        cycle.addView(days, kit.largeText ? kit.fullWidth(0) : kit.weighted(1f, 0));
        cycle.addView(renews, kit.largeText ? kit.fullWidth(2) : kit.wrap(8));
        planCard.addView(cycle, kit.fullWidth(10));
        TextView detail = kit.number("", 14f, R.color.on_surface_variant, UiKit.REGULAR);
        planCard.addView(detail, kit.fullWidth(4));

        DailyBurnChartView burnChart = new DailyBurnChartView(this);
        burnChart.setVisibility(View.GONE);
        planCard.addView(burnChart, kit.fullWidth(14));
        TextView burnCaption = kit.number("", 13f, R.color.on_surface_variant, UiKit.REGULAR);
        burnCaption.setVisibility(View.GONE);
        planCard.addView(burnCaption, kit.fullWidth(6));

        if (!usageOk) planCard.addView(buildUsageAccessBanner(), kit.fullWidth(12));

        MaterialButton sync = kit.button("Sync GB", UiKit.Style.TONAL, v -> showSyncDialog());
        MaterialButton details = kit.button("Plan details", UiKit.Style.NEUTRAL, v -> showPlanDialog());
        planCard.addView(kit.buttonPair(sync, 1f, details, 1f), kit.fullWidth(14));

        planBinder = s -> {
            long now = System.currentTimeMillis();
            DataPlanTracker.PlanConfig cfg = DataPlanTracker.loadConfig(this);
            DataPlanTracker.CycleSnapshot snapshot = DataPlanTracker.computeCycle(cfg, now);
            PeerUiModel.Tone tone = usageOk ? PeerUiModel.dataTone(s.remainingGb, s.totalGb)
                    : PeerUiModel.Tone.NEUTRAL;
            // After a renewal the number is the assumed full allowance, not something synced.
            boolean atRenewal = snapshot.effectiveAnchorTimeMs
                    == snapshot.nextRenewalMs - cfg.cycleDays * DataPlanTracker.DAY_MS;
            hero.setText(PeerUiModel.formatGb(s.remainingGb));
            hero.setTextColor(kit.c(PeerCardView.toneText(tone)));
            hero.setContentDescription(PeerUiModel.formatGb(s.remainingGb) + " gigabytes");
            of.setText(usageOk ? "of " + PeerUiModel.trimZero(s.totalGb) + " GB left"
                    : (atRenewal ? "GB at renewal · " : "GB at last sync · ") + PeerUiModel.ago(now - snapshot.effectiveAnchorTimeMs));
            planGauge.setData(s.remainingFraction(), kit.c(PeerCardView.gaugeColor(tone)),
                    PeerUiModel.gaugeDescription(s.remainingGb, s.totalGb));
            planGauge.setPaceMarker(usageOk ? s.daysLeft / (float) s.cycleDays : -1f);
            days.setText(s.daysLeft == 1 ? "1 day left" : s.daysLeft + " days left");
            renews.setText("Renews " + DateUtils.formatDateTime(this, snapshot.nextRenewalMs,
                    DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_ABBREV_MONTH
                            | DateUtils.FORMAT_NO_YEAR));
            UiKit.setTextOrGone(detail, usageOk && s.daysLeft > 0
                    ? "About " + PeerUiModel.formatGb(s.remainingGb / s.daysLeft)
                    + " GB/day until then" : "");
            if (usageOk) refreshBurn(burnChart, burnCaption, s.remainingGb, s.daysLeft, now);
        };
    }

    private void refreshBurn(DailyBurnChartView chart, TextView caption,
                             double remainingGb, int daysLeft, long now) {
        Context app = getApplicationContext();
        new Thread(() -> {
            DailyBurnStore.BurnSummary burn =
                    DailyBurnStore.queryLast7Days(app, remainingGb, daysLeft, now);
            handler.post(() -> {
                boolean known = !burn.days.isEmpty();
                chart.setVisibility(known ? View.VISIBLE : View.GONE);
                if (known) chart.setData(burn);
                UiKit.setTextOrGone(caption, known ? DailyBurnStore.formatCaption(burn) : "");
            });
        }, "daily-burn").start();
    }

    private View buildUsageAccessBanner() {
        LinearLayout banner = kit.column();
        banner.setPadding(kit.dp(14), kit.dp(12), kit.dp(14), kit.dp(12));
        banner.setBackground(kit.shape(R.color.warning_container, 16));
        LinearLayout top = kit.row();
        top.addView(kit.icon(R.drawable.ic_warning, R.color.warning), kit.square(20, 0));
        top.addView(kit.text("Usage Access is off", 14f, R.color.warning, UiKit.SEMIBOLD),
                kit.weighted(1f, 8));
        banner.addView(top, kit.fullWidth(0));
        banner.addView(kit.text("Without it, GB left can't update as you use data.", 13f,
                R.color.on_surface, UiKit.REGULAR), kit.fullWidth(2));
        banner.addView(kit.button("Allow Usage Access", UiKit.Style.WARNING, v -> openUsageAccess()),
                kit.fullWidth(10));
        if (usageRequested) {
            banner.addView(kit.text("Switch greyed out?", 14f, R.color.warning, UiKit.SEMIBOLD),
                    kit.fullWidth(12));
            banner.addView(kit.text("Open App info, tap ⋮ → Allow restricted settings, then try again.",
                    13f, R.color.on_surface, UiKit.REGULAR), kit.fullWidth(2));
            MaterialButton info = kit.button("Open App info", UiKit.Style.NEUTRAL, v -> openAppInfo());
            banner.addView(info, kit.fullWidth(10));
        }
        return banner;
    }

    private void openUsageAccess() {
        usageRequested = true;
        try {
            startActivity(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS,
                    Uri.fromParts("package", getPackageName(), null)));
        } catch (RuntimeException e) {
            open(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS));
        }
    }

    private void showSyncDialog() {
        HotspotProtocol.HostStatus now = DataPlanTracker.buildLiveStatus(this, "");
        LinearLayout form = dialogForm();
        TextInputLayout gb = numberField("GB left", PeerUiModel.trimZero(now.remainingGb),
                "Copy it from your carrier's app. Your renewal date stays the same.", true);
        form.addView(gb, kit.fullWidth(4));
        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle("Sync GB left")
                .setView(scrolling(form))
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Sync", null)
                .create();
        showValidated(dialog, () -> {
            double value = UiKit.parseDecimal(fieldText(gb));
            gb.setError(remainingError(value));
            if (focusFirstError(gb)) return false;
            DataPlanTracker.syncRemaining(this, value, System.currentTimeMillis());
            refreshPlan();
            return true;
        });
        gb.getEditText().selectAll();
    }

    /** More than the plan size is fine: carriers add bonus and carried-over GB. */
    private static String remainingError(double value) {
        return Double.isNaN(value) ? "Enter a number, like 64.2" : null;
    }

    private void showPlanDialog() {
        DataPlanTracker.PlanConfig cfg = DataPlanTracker.loadConfig(this);
        boolean existing = cfg.enabled && cfg.totalGb > 0.0;
        HotspotProtocol.HostStatus live = DataPlanTracker.buildLiveStatus(this, "");

        LinearLayout form = dialogForm();
        TextInputLayout total = numberField("Plan size (GB)",
                cfg.totalGb > 0.0 ? PeerUiModel.trimZero(cfg.totalGb) : "",
                "What you get each renewal", true);
        TextInputLayout left = numberField("GB left now",
                existing ? PeerUiModel.trimZero(live.remainingGb) : "",
                "From your carrier's app", true);
        TextInputLayout days = numberField("Days until renewal",
                existing ? String.valueOf(live.daysLeft) : "", null, false);
        TextInputLayout cycle = numberField("Cycle length (days)",
                String.valueOf(cfg.cycleDays), "Vodafone Prepago renews every 28 days", false);
        form.addView(total, kit.fullWidth(4));
        form.addView(left, kit.fullWidth(10));
        form.addView(days, kit.fullWidth(10));
        form.addView(cycle, kit.fullWidth(10));

        MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(this)
                .setTitle(existing ? "Plan details" : "Set up data plan")
                .setView(scrolling(form))
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save", null);
        if (existing) {
            builder.setNeutralButton("Stop tracking", (d, w) -> confirmStopTracking());
        }
        showValidated(builder.create(), () -> {
            double totalGb = UiKit.parseDecimal(fieldText(total));
            double leftGb = UiKit.parseDecimal(fieldText(left));
            double cycleDays = UiKit.parseDecimal(fieldText(cycle));
            double daysLeft = UiKit.parseDecimal(fieldText(days));
            boolean totalOk = totalGb >= 0.1;
            boolean cycleOk = cycleDays >= 1 && cycleDays <= 365;
            total.setError(totalOk ? null : "Enter your plan size in GB");
            left.setError(remainingError(leftGb));
            cycle.setError(cycleOk ? null : "Enter 1 to 365 days");
            int maxDays = cycleOk ? (int) cycleDays : 365;
            days.setError(daysLeft >= 1 && daysLeft <= maxDays ? null
                    : "Enter 1 to " + maxDays + " days");
            if (focusFirstError(total, left, days, cycle)) return false;
            long now = System.currentTimeMillis();
            if (existing && (int) daysLeft == live.daysLeft) {
                // "Days left" is rounded up, so re-deriving the renewal from an unchanged value
                // would push it later.
                DataPlanTracker.updateKeepingRenewal(this, totalGb, leftGb, (int) cycleDays, now);
            } else {
                DataPlanTracker.saveConfig(this, totalGb, leftGb, (int) daysLeft, (int) cycleDays, now);
            }
            refreshPlan();
            showFeedback("Data plan saved", false);
            return true;
        });
    }

    private void confirmStopTracking() {
        show(new MaterialAlertDialogBuilder(this)
                .setTitle("Stop tracking data?")
                .setMessage("Your other phones will no longer see the GB left on this one.")
                .setNegativeButton("Keep tracking", null)
                .setPositiveButton("Stop tracking", (d, w) -> {
                    DataPlanTracker.clearConfig(this);
                    refreshPlan();
                })
                .create());
    }

    // ── Samsung Routine ──

    private void rebuildRoutineCard() {
        boolean verified = UiPrefs.isRoutineVerified(this);
        routineCard.removeAllViews();
        routineCard.setPadding(0, kit.dp(4), 0, kit.dp(4));
        int pad = kit.cardPadDp();

        LinearLayout body = kit.column();
        body.setPadding(kit.dp(pad), 0, kit.dp(pad), kit.dp(pad - 4));
        body.setVisibility(routineOpen ? View.VISIBLE : View.GONE);
        routineCard.addView(disclosure(verified ? "Samsung Routine works" : "Set up the Samsung Routine",
                pad, routineOpen, body, open -> routineOpen = open), kit.fullWidth(0));
        routineCard.addView(body, kit.fullWidth(0));

        body.addView(kit.body("A Routine turns Mobile Hotspot on when AutoHotspot posts a notification.",
                R.color.on_surface_variant), kit.fullWidth(0));
        body.addView(step(1, "In Modes and Routines, open Routines and tap +"), kit.fullWidth(12));
        body.addView(step(2, "If: Notification received from AutoHotspot, with this keyword"),
                kit.fullWidth(10));
        body.addView(copyRow(HotspotProtocol.CMD_ON), kit.fullWidth(8));
        body.addView(step(3, "Then: Connections, Mobile Hotspot, On"), kit.fullWidth(12));

        LinearLayout off = kit.column();
        off.setVisibility(offKeywordOpen ? View.VISIBLE : View.GONE);
        off.addView(kit.body("Add a second Routine with this keyword that sets Mobile Hotspot to Off.",
                R.color.on_surface_variant), kit.fullWidth(0));
        off.addView(copyRow(HotspotProtocol.CMD_OFF), kit.fullWidth(8));
        body.addView(disclosure("Turn off remotely too (optional)", 0, offKeywordOpen, off,
                open -> offKeywordOpen = open), kit.fullWidth(6));
        body.addView(off, kit.fullWidth(0));

        MaterialButton openRoutines = kit.button("Open Routines", UiKit.Style.TONAL, v -> openRoutines());
        MaterialButton test = kit.button("Test hotspot", UiKit.Style.NEUTRAL, v -> testHotspot());
        body.addView(kit.buttonPair(openRoutines, 1f, test, 1f), kit.fullWidth(14));

        if (awaitingVerify) {
            LinearLayout ask = kit.column();
            ask.setPadding(kit.dp(14), kit.dp(12), kit.dp(14), kit.dp(12));
            ask.setBackground(kit.shape(R.color.surface_high, 16));
            TextView question = kit.text("Did Mobile Hotspot turn on?", 15f, R.color.on_surface,
                    UiKit.SEMIBOLD);
            question.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            ask.addView(question, kit.fullWidth(0));
            ask.addView(kit.buttonPair(
                    kit.button("Yes", UiKit.Style.FILLED, v -> onTestAnswered(true)), 1f,
                    kit.button("No", UiKit.Style.NEUTRAL, v -> onTestAnswered(false)), 1f),
                    kit.fullWidth(10));
            body.addView(ask, kit.fullWidth(12));
        } else if (testFailed) {
            TextView tip = kit.text("Check that the Routine is on, listens to AutoHotspot, and uses "
                    + "HOTSPOT_ON exactly as the keyword. Then test again.", 13f,
                    R.color.on_surface, UiKit.REGULAR);
            tip.setPadding(kit.dp(14), kit.dp(12), kit.dp(14), kit.dp(12));
            tip.setBackground(kit.shape(R.color.warning_container, 16));
            tip.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            body.addView(tip, kit.fullWidth(12));
        }
    }

    private void testHotspot() {
        // Without notification access the trigger is dropped silently and the test can't work.
        if (notificationsBlocked()) {
            requestMissingPermissions();
            return;
        }
        HotspotHostService.postTriggerNotification(this, HotspotProtocol.CMD_ON, "Test");
        awaitingVerify = true;
        testFailed = false;
        rebuildRoutineCard();
    }

    private void onTestAnswered(boolean worked) {
        awaitingVerify = false;
        testFailed = !worked;
        UiPrefs.setRoutineVerified(this, worked);
        routineOpen = !worked;
        rebuildRoutineCard();
        UiKit.result(routineCard, worked);
    }

    private void openRoutines() {
        Intent launch = getPackageManager().getLaunchIntentForPackage(SAMSUNG_ROUTINES_PKG);
        if (launch != null) {
            open(launch);
        } else {
            open(new Intent(Settings.ACTION_SETTINGS));
        }
    }

    private View step(int number, String text) {
        LinearLayout row = kit.row();
        row.setGravity(Gravity.TOP);
        row.setBaselineAligned(false);
        TextView badge = kit.number(String.valueOf(number), 13f, R.color.on_surface, UiKit.SEMIBOLD);
        badge.setGravity(Gravity.CENTER);
        badge.setBackground(kit.shape(R.color.surface_high, 12));
        badge.setMinHeight(kit.dp(24));
        badge.setMinWidth(kit.dp(24));
        row.addView(badge, kit.wrap(0));
        TextView body = kit.body(text, R.color.on_surface);
        body.setMinHeight(kit.dp(24));
        body.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(body, kit.weighted(1f, 10));
        return row;
    }

    private View copyRow(String keyword) {
        LinearLayout row = kit.row();
        row.setMinimumHeight(kit.dp(48));
        row.setPaddingRelative(kit.dp(14), 0, kit.dp(14), 0);
        row.setBackground(kit.ripple(kit.shape(R.color.surface_high, 14), 14));
        TextView code = kit.text(keyword, 15f, R.color.on_surface, UiKit.SEMIBOLD);
        code.setTypeface(android.graphics.Typeface.MONOSPACE);
        row.addView(code, kit.weighted(1f, 0));
        ImageView icon = kit.icon(R.drawable.ic_copy, R.color.on_surface_variant);
        row.addView(icon, kit.square(20, 8));
        row.setContentDescription("Copy keyword " + keyword);
        asButton(row);
        Runnable restore = () -> {
            kit.setIcon(icon, R.drawable.ic_copy, R.color.on_surface_variant);
            row.setStateDescription(null);
        };
        row.setOnClickListener(v -> {
            UiKit.tick(v);
            ClipboardManager cm = getSystemService(ClipboardManager.class);
            if (cm == null) return;
            cm.setPrimaryClip(ClipData.newPlainText("AutoHotspot keyword", keyword));
            kit.setIcon(icon, R.drawable.ic_check, R.color.success);
            row.setStateDescription("Copied");
            row.removeCallbacks(restore);
            row.postDelayed(restore, COPY_CONFIRM_MS);
        });
        return row;
    }

    // ── Shared pieces ──

    private FrameLayout iconBadge(int iconRes, int sizeDp, int bgRes, int fgRes) {
        FrameLayout box = new FrameLayout(this);
        box.setBackground(kit.shape(bgRes, sizeDp / 2f));
        int icon = kit.dp(sizeDp / 2f);
        box.addView(kit.icon(iconRes, fgRes), new FrameLayout.LayoutParams(icon, icon, Gravity.CENTER));
        return box;
    }

    /** A 48dp row whose chevron shows and hides {@code content}. */
    private View disclosure(String title, int padDp, boolean open, View content, Consumer<Boolean> onToggle) {
        LinearLayout row = kit.row();
        row.setMinimumHeight(kit.dp(48));
        row.setPadding(kit.dp(padDp), kit.dp(4), kit.dp(padDp), kit.dp(4));
        row.setBackground(kit.ripple(null, 12));
        TextView label = kit.text(title, padDp == 0 ? 14f : 17f, R.color.on_surface, UiKit.SEMIBOLD);
        row.addView(label, kit.weighted(1f, 0));
        ImageView chevron = kit.icon(R.drawable.ic_chevron_down, R.color.on_surface_variant);
        chevron.setRotation(open ? 180f : 0f);
        row.addView(chevron, kit.square(24, 8));
        row.setStateDescription(open ? "Expanded" : "Collapsed");
        asButton(row);
        row.setOnClickListener(v -> {
            boolean nowOpen = content.getVisibility() != View.VISIBLE;
            UiKit.tick(v);
            content.setVisibility(nowOpen ? View.VISIBLE : View.GONE);
            chevron.animate().rotation(nowOpen ? 180f : 0f).setDuration(180).start();
            row.setStateDescription(nowOpen ? "Expanded" : "Collapsed");
            onToggle.accept(nowOpen);
        });
        return row;
    }

    private static void asButton(View v) {
        v.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(Button.class.getName());
            }
        });
    }

    private LinearLayout sheetList(String title) {
        LinearLayout list = kit.column();
        list.setPadding(0, kit.dp(20), 0, kit.dp(16));
        TextView heading = kit.heading(title, 20f, UiKit.BOLD);
        heading.setPadding(kit.dp(20), 0, kit.dp(20), kit.dp(8));
        list.addView(heading, kit.fullWidth(0));
        return list;
    }

    private View sheetRow(int iconRes, String title, String subtitle, int endIconRes, int minHeightDp,
                          Runnable action) {
        LinearLayout row = kit.row();
        row.setMinimumHeight(kit.dp(minHeightDp));
        row.setPadding(kit.dp(20), kit.dp(8), kit.dp(20), kit.dp(8));
        row.setBackground(kit.ripple(null, 0));
        row.addView(kit.icon(iconRes, R.color.on_surface_variant), kit.square(24, 0));
        LinearLayout copy = kit.column();
        copy.addView(kit.text(title, 16f, R.color.on_surface, UiKit.SEMIBOLD), kit.fullWidth(0));
        if (subtitle != null) {
            copy.addView(kit.text(subtitle, 13f, R.color.on_surface_variant, UiKit.REGULAR), kit.fullWidth(1));
        }
        row.addView(copy, kit.weighted(1f, 16));
        if (endIconRes != 0) {
            row.addView(kit.icon(endIconRes, R.color.primary), kit.square(24, 12));
        }
        asButton(row);
        row.setOnClickListener(v -> {
            UiKit.tick(v);
            action.run();
        });
        return row;
    }

    private void showSheet(BottomSheetDialog sheet, View content) {
        NestedScrollView scroller = new NestedScrollView(this);
        scroller.addView(content);
        sheet.setContentView(scroller);
        BottomSheetBehavior<FrameLayout> behavior = sheet.getBehavior();
        behavior.setMaxWidth(kit.dp(560));
        behavior.setSkipCollapsed(true);
        behavior.setState(BottomSheetBehavior.STATE_EXPANDED);
        show(sheet);
    }

    private void show(Dialog dialog) {
        dialogs.removeIf(d -> !d.isShowing());
        dialogs.add(dialog);
        dialog.show();
    }

    private interface Submit {
        /** Returns true once saved; false keeps the dialog open with its inline errors. */
        boolean run();
    }

    private void showValidated(AlertDialog dialog, Submit submit) {
        show(dialog);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            if (submit.run()) {
                UiKit.result(v, true);
                dialog.dismiss();
            } else {
                UiKit.result(v, false);
            }
        });
    }

    private LinearLayout dialogForm() {
        LinearLayout form = kit.column();
        form.setPadding(kit.dp(24), kit.dp(8), kit.dp(24), kit.dp(4));
        return form;
    }

    private ScrollView scrolling(View form) {
        ScrollView s = new ScrollView(this);
        s.addView(form);
        return s;
    }

    private TextInputLayout textField(String hint, String value, String helper) {
        TextInputLayout til = new TextInputLayout(this, null,
                com.google.android.material.R.attr.textInputOutlinedStyle);
        til.setBoxBackgroundMode(TextInputLayout.BOX_BACKGROUND_OUTLINE);
        til.setBoxCornerRadii(kit.dp(14), kit.dp(14), kit.dp(14), kit.dp(14));
        til.setHint(hint);
        if (helper != null) til.setHelperText(helper);
        TextInputEditText edit = new TextInputEditText(til.getContext());
        edit.setSingleLine(true);
        edit.setText(value);
        edit.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
                if (til.getError() != null) til.setError(null);
            }
        });
        til.addView(edit);
        return til;
    }

    private TextInputLayout numberField(String hint, String value, String helper, boolean decimal) {
        TextInputLayout til = textField(hint, value, helper);
        EditText edit = til.getEditText();
        // Android's decimal keyboard rejects the comma, which is the decimal key in Spanish.
        edit.setKeyListener(DigitsKeyListener.getInstance(decimal ? "0123456789.," : "0123456789"));
        edit.setRawInputType(InputType.TYPE_CLASS_NUMBER
                | (decimal ? InputType.TYPE_NUMBER_FLAG_DECIMAL : 0));
        edit.setFontFeatureSettings("tnum");
        return til;
    }

    private static String fieldText(TextInputLayout til) {
        return til.getEditText().getText().toString();
    }

    private static boolean focusFirstError(TextInputLayout... fields) {
        for (TextInputLayout f : fields) {
            if (f.getError() != null) {
                f.requestFocus();
                return true;
            }
        }
        return false;
    }

    /** Column that fills its parent up to a maximum width. */
    @SuppressLint("ViewConstructor")
    private static final class MaxWidthColumn extends LinearLayout {
        private final int maxWidthPx;

        MaxWidthColumn(Context context, int maxWidthPx) {
            super(context);
            this.maxWidthPx = maxWidthPx;
            setOrientation(VERTICAL);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int width = Math.min(MeasureSpec.getSize(widthMeasureSpec), maxWidthPx);
            super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), heightMeasureSpec);
        }
    }
}
