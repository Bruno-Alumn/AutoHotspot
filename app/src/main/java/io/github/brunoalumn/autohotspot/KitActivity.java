// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.Manifest;
import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.app.Dialog;
import android.app.NotificationManager;
import android.app.StatusBarManager;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;

import android.graphics.drawable.GradientDrawable;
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
import android.text.method.DigitsKeyListener;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.accessibility.AccessibilityManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.ColorUtils;
import androidx.core.widget.NestedScrollView;
import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * What Home and Settings share: the page shell with its insets, dock and feedback banner, dialogs
 * and sheets, permissions, the role sheet and the way into system settings.
 */
abstract class KitActivity extends AppCompatActivity implements UpdateFlow.Listener {
    /** Asked by the app itself; if Android won't show the prompt, nothing else opens. */
    static final int REQ_PERMS = 2001;
    static final int REQ_SMS_VODAFONE = 2002;
    static final int REQ_SMS_OTP = 2003;
    /** Asked by a button for one permission; a prompt Android won't show leads to App info. */
    static final int REQ_ONE = 2004;
    static final int REQ_RELAY = 2005;

    /** What a phone needs to share its calls and texts, and to answer them from elsewhere. */
    private static final String[] RELAY_PERMISSIONS = {
            Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_CALL_LOG,
            Manifest.permission.ANSWER_PHONE_CALLS, Manifest.permission.RECEIVE_SMS,
            Manifest.permission.SEND_SMS, Manifest.permission.READ_CONTACTS};

    static final String SAMSUNG_ROUTINES_PKG = "com.samsung.android.app.routines";
    static final int BAR_DP = 56;
    /** Below this window height the top bar scrolls away and nothing is docked. */
    static final int SHORT_HEIGHT_DP = 480;

    private static final int DOCK_BUTTON_DP = 56;
    private static final int DOCK_GAP_DP = 12;
    private static final int DOCK_FADE_DP = 24;
    private static final long NO_PROMPT_MS = 300L;
    private static final long FEEDBACK_MS = 6_000L;
    private static final long FEEDBACK_ACTION_MS = 10_000L;
    private static final String STATE_SCROLL = "scroll";
    private static final String STATE_USAGE_REQUESTED = "usage_requested";
    private static final String STATE_PERMS_BLOCKED = "blocked_permissions";

    final Handler handler = new Handler(Looper.getMainLooper());
    UiKit kit;
    NestedScrollView scroll;
    int restoredScroll;
    /** The user went to the Usage Access screen; if it is still off, explain why it may be greyed out. */
    boolean usageRequested;

    private final List<Dialog> dialogs = new ArrayList<>();
    /** Permissions Android stopped asking for, so only App info can grant them. */
    private final Set<String> blockedPermissions = new HashSet<>();
    private final Set<String> rationaleBefore = new HashSet<>();
    private long permissionsAskedAt;

    private View pageBody;
    private View dock;
    private MaterialButton dockAction;
    private boolean dockShown;
    private int insetBottom;

    private final Runnable hideFeedback = this::hideFeedback;
    private LinearLayout feedback;
    private Runnable showCurrentFeedback;

    /** Rebuilds the page for the current role and configuration, keeping the scroll position. */
    abstract void mount();

    /** Rebinds what is on screen to the current state. */
    abstract void refresh();

    /** After the role changed and the page was mounted again. */
    void onRoleChanged() {}

    /** The user answered for one of the REQ_SMS_ requests. */
    void onSmsPermission(int requestCode, boolean granted) {}

    /** The user answered {@link #requestRelay()}, possibly allowing only some of it. */
    void onRelayPermission() {}

    // ── Lifecycle ──

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setDecorFitsSystemWindows(false);
        if (state == null) return;
        restoredScroll = state.getInt(STATE_SCROLL);
        usageRequested = state.getBoolean(STATE_USAGE_REQUESTED);
        ArrayList<String> blocked = state.getStringArrayList(STATE_PERMS_BLOCKED);
        if (blocked != null) blockedPermissions.addAll(blocked);
    }

    @Override
    protected void onResume() {
        super.onResume();
        blockedPermissions.removeIf(this::granted);
        if (DataPlanTracker.hasUsageAccess(this)) usageRequested = false;
        UpdateFlow.addListener(this);
    }

    @Override
    protected void onPause() {
        UpdateFlow.removeListener(this);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        for (Dialog d : new ArrayList<>(dialogs)) {
            if (d.isShowing()) d.dismiss();
        }
        dialogs.clear();
        super.onDestroy();
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt(STATE_SCROLL, scroll == null ? 0 : scroll.getScrollY());
        out.putBoolean(STATE_USAGE_REQUESTED, usageRequested);
        out.putStringArrayList(STATE_PERMS_BLOCKED, new ArrayList<>(blockedPermissions));
    }

    @Override
    public void onConfigurationChanged(@NonNull android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        remount();
    }

    final void remount() {
        restoredScroll = scroll == null ? 0 : scroll.getScrollY();
        mount();
    }

    @Override
    public void onUpdateMessage(String message, boolean error) {
        showFeedback(message, error);
    }

    // ── Page shell ──

    final UiKit newKit() {
        kit = new UiKit(this, getResources().getConfiguration().screenWidthDp
                < UiKit.COMPACT_WIDTH_DP);
        return kit;
    }

    final int pagePadDp() {
        return kit.wide ? 24 : kit.compact ? 12 : kit.widthDp >= 400 ? 20 : 16;
    }

    final boolean isShortWindow() {
        return getResources().getConfiguration().screenHeightDp < SHORT_HEIGHT_DP;
    }

    /** At large text a title such as "Hotspot automation" is wider than a phone leaves it. */
    static int barTitleLines(boolean largeText) {
        return largeText ? 2 : 1;
    }

    final TextView barTitle(String text) {
        TextView title = kit.heading(text, kit.compact || kit.largeText ? 18f : 24f, UiKit.BOLD);
        title.setLetterSpacing(-0.015f);
        title.setMaxLines(barTitleLines(kit.largeText));
        title.setEllipsize(TextUtils.TruncateAt.END);
        return title;
    }

    /**
     * A bar for {@link #setPage}. Icon buttons hold their glyph 13dp in, so an edge with one gets
     * 12dp less padding and the glyph lines up with the cards below.
     */
    final LinearLayout topBar(boolean iconAtStart, boolean iconAtEnd) {
        LinearLayout bar = kit.row();
        bar.setMinimumHeight(kit.dp(BAR_DP));
        int pad = pagePadDp();
        bar.setPaddingRelative(kit.dp(iconAtStart ? pad - 12 : pad), 0,
                kit.dp(iconAtEnd ? pad - 12 : pad), 0);
        return bar;
    }

    /**
     * Shows {@code body} in a centred, scrolling column under the bar, which stays put unless the
     * window is short. The optional dock button floats over the bottom edge.
     */
    final void setPage(View bar, View body, int maxDp, MaterialButton dockButton) {
        int pad = kit.dp(pagePadDp());
        int maxPx = kit.dp(maxDp) + 2 * pad;
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(kit.c(R.color.surface));
        LinearLayout frame = kit.column();
        root.addView(frame, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        MaxWidthColumn content = new MaxWidthColumn(this, maxPx);
        boolean barScrolls = bar != null && isShortWindow();
        if (barScrolls) {
            content.addView(bar, kit.fullWidth(0));
        } else if (bar != null) {
            MaxWidthColumn pinned = new MaxWidthColumn(this, maxPx);
            pinned.addView(bar, kit.fullWidth(0));
            LinearLayout.LayoutParams lp = kit.fullWidth(0);
            lp.gravity = Gravity.CENTER_HORIZONTAL;
            frame.addView(pinned, lp);
        }
        body.setPadding(pad, kit.dp(4), pad, 0);
        content.addView(body, kit.fullWidth(0));
        pageBody = body;

        FrameLayout center = new FrameLayout(this);
        center.addView(content, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL));
        scroll = new NestedScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(center);
        frame.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        dock = null;
        dockAction = dockButton;
        dockShown = false;
        if (dockButton != null) {
            dock = buildDock(dockButton);
            dock.setVisibility(View.GONE);
            root.addView(dock, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        }

        feedback = new MaxWidthColumn(this, kit.dp(560));
        feedback.setVisibility(View.GONE);
        feedback.setElevation(kit.dp(6));
        FrameLayout.LayoutParams feedbackLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        feedbackLp.setMargins(pad, 0, pad, 0);
        root.addView(feedback, feedbackLp);

        root.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets safe = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            root.setPadding(safe.left, safe.top, safe.right, 0);
            insetBottom = safe.bottom;
            layoutBottom();
            return insets;
        });
        layoutBottom();
        setContentView(root);
        root.requestApplyInsets();
        if (showCurrentFeedback != null) showCurrentFeedback.run();

        if (restoredScroll > 0) {
            int y = restoredScroll;
            NestedScrollView target = scroll;
            target.post(() -> target.scrollTo(0, y));
        }
        restoredScroll = 0;
    }

    /** The button on a solid strip, with the content fading out above it. */
    private View buildDock(MaterialButton button) {
        LinearLayout column = kit.column();
        int surface = kit.c(R.color.surface);
        View fade = new View(this);
        fade.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[] {ColorUtils.setAlphaComponent(surface, 0), surface}));
        column.addView(fade, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, kit.dp(DOCK_FADE_DP)));
        LinearLayout strip = kit.column();
        strip.setBackgroundColor(surface);
        strip.setClickable(true);
        strip.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        strip.setPadding(kit.dp(pagePadDp()), 0, kit.dp(pagePadDp()), 0);
        strip.addView(button, kit.fullWidth(0));
        button.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if ((b - t) != (ob - ot)) layoutBottom();
        });
        column.addView(strip, kit.fullWidth(0));
        return column;
    }

    final void setDockShown(boolean shown, boolean animate) {
        if (dock == null) return;
        dockShown = shown;
        kit.setShown(dock, shown, animate);
        layoutBottom();
    }

    /** Keeps the last card, the dock and the feedback clear of each other and the system bar. */
    private void layoutBottom() {
        int above = insetBottom + kit.dp(DOCK_GAP_DP);
        int dockH = dockAction != null && dockAction.getHeight() > 0
                ? Math.max(kit.dp(DOCK_BUTTON_DP), dockAction.getHeight())
                : kit.dp(DOCK_BUTTON_DP);
        int overDock = above + (dockShown ? dockH + kit.dp(DOCK_GAP_DP) : 0);
        pageBody.setPadding(pageBody.getPaddingLeft(), pageBody.getPaddingTop(),
                pageBody.getPaddingRight(), dockShown
                        ? above + dockH + kit.dp(DOCK_FADE_DP) : insetBottom + kit.dp(24));
        if (dockAction != null) {
            View strip = (View) dockAction.getParent();
            if (strip != null) {
                strip.setPadding(strip.getPaddingLeft(), 0, strip.getPaddingRight(), above);
            }
        }
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) feedback.getLayoutParams();
        if (lp.bottomMargin != overDock) {
            lp.bottomMargin = overDock;
            feedback.setLayoutParams(lp);
        }
    }

    // ── Feedback ──

    final void showFeedback(String message, boolean error) {
        showFeedback(message, error, null, null);
    }

    /** A banner over the bottom of the page; it never moves what the user is looking at. */
    final void showFeedback(String message, boolean error, String action, Runnable onAction) {
        handler.removeCallbacks(hideFeedback);
        // Kept so a fold or a role change, which rebuild the page, don't swallow it.
        showCurrentFeedback = () -> buildFeedback(message, error, action, onAction);
        showCurrentFeedback.run();
        int baseMs = (int) (action == null ? FEEDBACK_MS : FEEDBACK_ACTION_MS);
        int flags = AccessibilityManager.FLAG_CONTENT_TEXT
                | (action != null ? AccessibilityManager.FLAG_CONTENT_CONTROLS : 0);
        AccessibilityManager am = getSystemService(AccessibilityManager.class);
        long delayMs = am != null ? am.getRecommendedTimeoutMillis(baseMs, flags) : baseMs;
        handler.postDelayed(hideFeedback, delayMs);
    }

    private void buildFeedback(String message, boolean error, String action, Runnable onAction) {
        if (feedback == null) return;
        int fg = error ? R.color.error : R.color.on_primary_container;
        feedback.removeAllViews();
        feedback.setBackground(kit.shape(error ? R.color.error_container
                : R.color.primary_container, 16));
        boolean stack = kit.largeText && action != null;
        LinearLayout box = stack ? kit.column() : kit.row();
        box.setMinimumHeight(kit.dp(48));
        box.setPaddingRelative(kit.dp(16), 0, kit.dp(stack ? 16 : 4), stack ? kit.dp(4) : 0);
        TextView text = kit.text("", 14f, fg, UiKit.MEDIUM);
        text.setPaddingRelative(0, kit.dp(12), kit.dp(stack ? 0 : 12), kit.dp(stack ? 4 : 12));
        text.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        box.addView(text, stack ? kit.fullWidth(0) : kit.weighted(1f, 0));
        if (action != null) {
            MaterialButton b = kit.button(action, UiKit.Style.TEXT, v -> {
                hideFeedback();
                onAction.run();
            });
            b.setTextColor(kit.c(fg));
            box.addView(b, kit.wrap(0));
        }
        feedback.addView(box, kit.fullWidth(0));
        kit.setShown(feedback, true, true);
        text.setText(message);
    }

    private void hideFeedback() {
        handler.removeCallbacks(hideFeedback);
        showCurrentFeedback = null;
        if (feedback != null) kit.setShown(feedback, false, true);
    }

    // ── Device state ──

    final String role() {
        return HotspotPeerStore.getDeviceRole(this);
    }

    final boolean isReceiver() {
        String role = role();
        return HotspotPeerStore.ROLE_CLIENT.equals(role) || HotspotPeerStore.ROLE_BOTH.equals(role);
    }

    final boolean isSender() {
        String role = role();
        return HotspotPeerStore.ROLE_HOST.equals(role) || HotspotPeerStore.ROLE_BOTH.equals(role);
    }

    final BluetoothAdapter bluetoothAdapter() {
        BluetoothManager bm = getSystemService(BluetoothManager.class);
        return bm != null ? bm.getAdapter() : null;
    }

    final boolean isBluetoothOn() {
        BluetoothAdapter adapter = bluetoothAdapter();
        return adapter != null && adapter.isEnabled();
    }

    static boolean isSamsungDevice() {
        return "samsung".equalsIgnoreCase(Build.MANUFACTURER);
    }

    final boolean hasRoutines() {
        if (isSamsungDevice()) return true;
        try {
            getPackageManager().getPackageInfo(SAMSUNG_ROUTINES_PKG, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    final void startHostServiceIfAllowed() {
        if (!HotspotHostService.shouldListen(this)
                || !granted(Manifest.permission.BLUETOOTH_CONNECT)) return;
        try {
            HotspotHostService.start(this);
        } catch (RuntimeException e) {
            showFeedback(HotspotPeerStore.isHostEnabled(this)
                    ? "Android didn't let Remote wake start. Turn it off and on again."
                    : "Android didn't let AutoHotspot listen in the background. Reopen the app to retry.",
                    true);
        }
    }

    final void stopHostServiceIfUnused() {
        if (!HotspotHostService.shouldListen(this)) HotspotHostService.stop(this);
    }

    // ── Permissions ──

    final boolean granted(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    final boolean nearbyMissing() {
        return !granted(Manifest.permission.BLUETOOTH_CONNECT)
                || !granted(Manifest.permission.BLUETOOTH_SCAN);
    }

    /** Android 12 has no notification permission, but notifications can still be switched off. */
    final boolean notificationsMissing() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        return (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS))
                || (nm != null && !nm.areNotificationsEnabled());
    }

    /** Something this role can't work without. Receivers only lose alerts without notifications. */
    final boolean blockedByPermission() {
        return nearbyMissing() || (isSender() && notificationsMissing());
    }

    final boolean promptBlocked() {
        return isPromptBlocked(blockingPermissions(), blockedPermissions,
                isSender() && notificationsMissing());
    }

    static boolean isPromptBlocked(List<String> missing, Set<String> blocked,
                                   boolean senderNotificationsOff) {
        if (missing.isEmpty()) return senderNotificationsOff;
        return blocked.containsAll(missing);
    }

    static List<String> askablePermissions(List<String> requested, Set<String> blocked) {
        List<String> out = new ArrayList<>(requested.size());
        for (String p : requested) {
            if (!blocked.contains(p)) out.add(p);
        }
        return out;
    }

    /** Permissions whose absence actually blocks this role from working. */
    final List<String> blockingPermissions() {
        List<String> needed = new ArrayList<>();
        for (String p : new String[] {
                Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN}) {
            if (!granted(p)) needed.add(p);
        }
        if (Build.VERSION.SDK_INT >= 33 && isSender()
                && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        return needed;
    }

    final List<String> missingPermissions() {
        List<String> needed = new ArrayList<>();
        for (String p : new String[] {
                Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN}) {
            if (!granted(p)) needed.add(p);
        }
        // Notifications are needed for Sender triggers, OTP copy alerts, and multi-phone switch/battery nudges.
        boolean needsNotifs = isSender() || OtpForwarder.isOtpForwardEnabled(this)
                || CallRelayManager.isRelayEnabled(this)
                || HotspotPeerStore.loadPeers(this).size() > 1;
        if (Build.VERSION.SDK_INT >= 33 && needsNotifs
                && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        return needed;
    }

    /** Requests only the permissions blocking this role, or opens Settings when blocked. */
    final void requestBlockingPermissions() {
        List<String> needed = blockingPermissions();
        if (!needed.isEmpty()) {
            request(REQ_PERMS, needed);
        } else if (isSender() && notificationsMissing()) {
            openNotificationSettings();
        }
    }

    /** Asks for whatever this role is missing, or opens the settings screen that can grant it. */
    final void requestMissingPermissions() {
        List<String> needed = missingPermissions();
        if (!needed.isEmpty()) {
            request(REQ_PERMS, needed);
        } else if (isSender() && notificationsMissing()) {
            openNotificationSettings();
        }
    }

    final void requestNearby() {
        request(REQ_ONE, Arrays.asList(
                Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN));
    }

    final void requestNotifications() {
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)
                && !blockedPermissions.contains(Manifest.permission.POST_NOTIFICATIONS)) {
            request(REQ_ONE, List.of(Manifest.permission.POST_NOTIFICATIONS));
        } else {
            openNotificationSettings();
        }
    }

    final void requestSms(int requestCode) {
        request(requestCode, List.of(Manifest.permission.RECEIVE_SMS));
    }

    final boolean allGranted(String... permissions) {
        for (String p : permissions) if (!granted(p)) return false;
        return true;
    }

    /** From a button about exactly these permissions. */
    final void requestThese(String... permissions) {
        List<String> needed = new ArrayList<>();
        for (String p : permissions) if (!granted(p)) needed.add(p);
        if (!needed.isEmpty()) request(REQ_ONE, needed);
    }

    /**
     * Asks for what sharing calls and texts still lacks, leaving out what Android won't ask about
     * any more. False when there is nothing left to ask, so no answer will come.
     */
    final boolean requestRelay() {
        List<String> needed = new ArrayList<>();
        for (String p : RELAY_PERMISSIONS) {
            if (!granted(p) && !blockedPermissions.contains(p)) needed.add(p);
        }
        if (needed.isEmpty()) return false;
        request(REQ_RELAY, needed);
        return true;
    }

    private void request(int requestCode, List<String> permissions) {
        List<String> askable = askablePermissions(permissions, blockedPermissions);
        if (askable.isEmpty()) {
            openAppInfo();
            return;
        }
        rationaleBefore.clear();
        for (String p : askable) {
            if (shouldShowRequestPermissionRationale(p)) rationaleBefore.add(p);
        }
        permissionsAskedAt = SystemClock.elapsedRealtime();
        requestPermissions(askable.toArray(new String[0]), requestCode);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                           @NonNull int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (results.length == 0) {
            refresh();
            return;
        }
        boolean allGranted = true;
        boolean blocked = false;
        int count = Math.min(permissions.length, results.length);
        for (int i = 0; i < count; i++) {
            if (results[i] == PackageManager.PERMISSION_GRANTED) {
                blockedPermissions.remove(permissions[i]);
                continue;
            }
            allGranted = false;
            if (shouldShowRequestPermissionRationale(permissions[i])) continue;
            // Dismissing the prompt looks the same as "Don't allow" for good, so only trust a
            // rationale that just disappeared or an answer too quick to have shown a prompt.
            if (rationaleBefore.contains(permissions[i])
                    || (permissionsAskedAt > 0L
                    && SystemClock.elapsedRealtime() - permissionsAskedAt < NO_PROMPT_MS)) {
                blockedPermissions.add(permissions[i]);
                blocked = true;
            }
        }
        startHostServiceIfAllowed();
        if (requestCode == REQ_SMS_VODAFONE || requestCode == REQ_SMS_OTP) {
            onSmsPermission(requestCode, allGranted);
        } else if (requestCode == REQ_RELAY) {
            onRelayPermission();
        }
        refresh();
        // Sharing works with part of its permissions; Settings shows what is missing.
        if (requestCode != REQ_PERMS && requestCode != REQ_RELAY && blocked) openAppInfo();
    }

    // ── System screens ──

    final void open(Intent intent) {
        try {
            startActivity(intent);
        } catch (RuntimeException e) {
            try {
                startActivity(new Intent(Settings.ACTION_SETTINGS));
            } catch (RuntimeException ignored) {
                showFeedback("Couldn't open settings.", true);
            }
        }
    }

    final void openBluetoothSettings() {
        open(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
    }

    final void openAppInfo() {
        open(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", getPackageName(), null)));
    }

    final void openNotificationSettings() {
        open(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName()));
    }

    final void openUsageAccess() {
        usageRequested = true;
        try {
            startActivity(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS,
                    Uri.fromParts("package", getPackageName(), null)));
        } catch (RuntimeException e) {
            open(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS));
        }
    }

    final void openWifiPanel() {
        try {
            startActivity(new Intent(Settings.Panel.ACTION_WIFI));
        } catch (RuntimeException e) {
            open(new Intent(Settings.ACTION_WIFI_SETTINGS));
        }
    }

    final void openRoutinePage() {
        startActivity(new Intent(this, SettingsActivity.class)
                .putExtra(SettingsActivity.EXTRA_PAGE, SettingsActivity.PAGE_ROUTINE));
    }

    final void requestAddTile() {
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
            refresh();
            showFeedback("Auto Hotspot is in Quick Settings", false);
        } else if (result != StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED) {
            showFeedback("Swipe down twice, tap Edit, then drag Auto Hotspot into your tiles.",
                    false);
        }
    }

    // ── Roles ──

    static int roleIcon(String role) {
        return HotspotPeerStore.ROLE_CLIENT.equals(role) ? R.drawable.ic_receiver
                : HotspotPeerStore.ROLE_HOST.equals(role) ? R.drawable.ic_sender : R.drawable.ic_both;
    }

    static String roleName(String role) {
        return HotspotPeerStore.ROLE_CLIENT.equals(role) ? "Receiver"
                : HotspotPeerStore.ROLE_HOST.equals(role) ? "Sender" : "Both";
    }

    static String roleSummary(String role) {
        return HotspotPeerStore.ROLE_CLIENT.equals(role) ? "Wake other phones' hotspots and see their data"
                : HotspotPeerStore.ROLE_HOST.equals(role) ? "Let paired phones wake this phone's hotspot"
                : "Wake other phones and share this one";
    }

    final void showRoleSheet() {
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
            row.setStateDescription(isSelected ? "Selected" : null);
            list.addView(row, kit.fullWidth(0));
        }
        showSheet(sheet, list);
    }

    final void selectRole(String role) {
        String previous = role();
        boolean stopsSharing = HotspotPeerStore.ROLE_CLIENT.equals(role)
                && HotspotPeerStore.isHostEnabled(this);
        HotspotPeerStore.setDeviceRole(this, role);
        if (stopsSharing) {
            HotspotPeerStore.setHostEnabled(this, false);
            stopHostServiceIfUnused();
        } else {
            startHostServiceIfAllowed();
        }
        restoredScroll = 0;
        mount();
        requestMissingPermissions();
        onRoleChanged();
        if (stopsSharing) {
            showFeedback("Remote wake turned off", false, "Undo", () -> {
                HotspotPeerStore.setDeviceRole(this, previous);
                HotspotPeerStore.setHostEnabled(this, true);
                restoredScroll = 0;
                mount();
                startHostServiceIfAllowed();
                onRoleChanged();
            });
        }
    }

    // ── Shared pieces ──

    final FrameLayout iconBadge(int iconRes, int sizeDp, int bgRes, int fgRes) {
        FrameLayout box = new FrameLayout(this);
        box.setBackground(kit.shape(bgRes, sizeDp / 2f));
        int icon = kit.dp(sizeDp / 2f);
        box.addView(kit.icon(iconRes, fgRes), new FrameLayout.LayoutParams(icon, icon, Gravity.CENTER));
        return box;
    }

    /** A 48dp row whose chevron shows and hides {@code content}. */
    final View disclosure(String title, int padDp, boolean open, View content, Consumer<Boolean> onToggle) {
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
        content.setVisibility(open ? View.VISIBLE : View.GONE);
        asButton(row);
        row.setOnClickListener(v -> {
            boolean nowOpen = content.getVisibility() != View.VISIBLE;
            UiKit.tick(v);
            kit.setShown(content, nowOpen, nowOpen);
            if (ValueAnimator.areAnimatorsEnabled()) {
                chevron.animate().rotation(nowOpen ? 180f : 0f).setDuration(180).start();
            } else {
                chevron.setRotation(nowOpen ? 180f : 0f);
            }
            row.setStateDescription(nowOpen ? "Expanded" : "Collapsed");
            onToggle.accept(nowOpen);
        });
        return row;
    }

    static void asButton(View v) {
        UiKit.setRole(v, Button.class);
    }

    final LinearLayout sheetList(String title) {
        LinearLayout list = kit.column();
        list.setPadding(0, kit.dp(20), 0, kit.dp(16));
        TextView heading = kit.heading(title, 20f, UiKit.BOLD);
        heading.setPadding(kit.dp(20), 0, kit.dp(20), kit.dp(8));
        list.addView(heading, kit.fullWidth(0));
        return list;
    }

    final TextView sheetNote(String text) {
        TextView note = kit.body(text, R.color.on_surface_variant);
        note.setPadding(kit.dp(20), 0, kit.dp(20), kit.dp(8));
        return note;
    }

    /** {@code iconRes} and {@code endIconRes} may be 0. */
    final View sheetRow(int iconRes, String title, String subtitle, int endIconRes, int minHeightDp,
                        Runnable action) {
        LinearLayout row = kit.row();
        row.setMinimumHeight(kit.dp(minHeightDp));
        row.setPadding(kit.dp(20), kit.dp(8), kit.dp(20), kit.dp(8));
        row.setBackground(kit.ripple(null, 0));
        if (iconRes != 0) {
            row.addView(kit.icon(iconRes, R.color.on_surface_variant), kit.square(24, 0));
        }
        LinearLayout copy = kit.column();
        copy.addView(kit.text(title, 16f, R.color.on_surface, UiKit.SEMIBOLD), kit.fullWidth(0));
        if (subtitle != null) {
            copy.addView(kit.text(subtitle, 13f, R.color.on_surface_variant, UiKit.REGULAR), kit.fullWidth(1));
        }
        row.addView(copy, kit.weighted(1f, iconRes != 0 ? 16 : 0));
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

    /** One choice out of a few, applied on tap. {@code selected} may be -1. */
    final void showPicker(String title, String note, List<String> labels, int selected,
                          Consumer<Integer> onPick) {
        BottomSheetDialog sheet = new BottomSheetDialog(this);
        LinearLayout list = sheetList(title);
        if (note != null) list.addView(sheetNote(note), kit.fullWidth(0));
        for (int i = 0; i < labels.size(); i++) {
            int index = i;
            View row = sheetRow(0, labels.get(i), null, i == selected ? R.drawable.ic_check : 0, 56,
                    () -> {
                        sheet.dismiss();
                        if (index != selected) onPick.accept(index);
                    });
            row.setSelected(i == selected);
            row.setStateDescription(i == selected ? "Selected" : null);
            list.addView(row, kit.fullWidth(0));
        }
        showSheet(sheet, list);
    }

    final void showSheet(BottomSheetDialog sheet, View content) {
        NestedScrollView scroller = new NestedScrollView(this);
        scroller.addView(content);
        sheet.setContentView(scroller);
        BottomSheetBehavior<FrameLayout> behavior = sheet.getBehavior();
        behavior.setMaxWidth(kit.dp(560));
        behavior.setSkipCollapsed(true);
        behavior.setState(BottomSheetBehavior.STATE_EXPANDED);
        show(sheet);
    }

    final void show(Dialog dialog) {
        if (isFinishing() || isDestroyed()) return;
        dialogs.removeIf(d -> !d.isShowing());
        dialogs.add(dialog);
        dialog.show();
    }

    interface Submit {
        /** Returns true once saved; false keeps the dialog open with its inline errors. */
        boolean run();
    }

    final void showValidated(AlertDialog dialog, Submit submit) {
        if (isFinishing() || isDestroyed()) return;
        show(dialog);
        Button positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        if (positive == null) return;
        positive.setOnClickListener(v -> {
            if (submit.run()) {
                UiKit.result(v, true);
                dialog.dismiss();
            } else {
                UiKit.result(v, false);
            }
        });
    }

    /** Wires IME Done on {@code field} to submit {@code dialog} and pops the keyboard when requested. */
    final void submitOnDone(AlertDialog dialog, TextInputLayout field, boolean focusNow) {
        android.widget.EditText edit = field.getEditText();
        if (edit == null) return;
        edit.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        edit.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) {
                Button positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
                if (positive != null && positive.isEnabled()) positive.performClick();
                return true;
            }
            return false;
        });
        if (focusNow) {
            edit.requestFocus();
            if (dialog.getWindow() != null) {
                dialog.getWindow().setSoftInputMode(
                        android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
            }
            edit.post(() -> {
                android.view.inputmethod.InputMethodManager imm =
                        getSystemService(android.view.inputmethod.InputMethodManager.class);
                if (imm != null) {
                    imm.showSoftInput(edit, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
                }
            });
        }
    }

    final LinearLayout dialogForm() {
        LinearLayout form = kit.column();
        form.setPadding(kit.dp(24), kit.dp(8), kit.dp(24), kit.dp(4));
        return form;
    }

    final ScrollView scrolling(View form) {
        ScrollView s = new ScrollView(this);
        s.addView(form);
        return s;
    }

    final TextInputLayout textField(String hint, String value, String helper) {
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

    final TextInputLayout numberField(String hint, String value, String helper, boolean decimal) {
        TextInputLayout til = textField(hint, value, helper);
        EditText edit = til.getEditText();
        // Android's decimal keyboard rejects the comma, which is the decimal key in Spanish.
        edit.setKeyListener(DigitsKeyListener.getInstance(decimal ? "0123456789.," : "0123456789"));
        edit.setRawInputType(InputType.TYPE_CLASS_NUMBER
                | (decimal ? InputType.TYPE_NUMBER_FLAG_DECIMAL : 0));
        edit.setFontFeatureSettings("tnum");
        return til;
    }

    static String fieldText(TextInputLayout til) {
        EditText edit = til.getEditText();
        Editable text = edit == null ? null : edit.getText();
        return text == null ? "" : text.toString();
    }

    static boolean focusFirstError(TextInputLayout... fields) {
        for (TextInputLayout f : fields) {
            CharSequence err = f.getError();
            if (err != null) {
                EditText edit = f.getEditText();
                View target = edit != null ? edit : f;
                target.requestFocus();
                // Re-setting error re-triggers TextInputLayout's polite live-region announcement.
                f.setError(null);
                f.setError(err);
                return true;
            }
        }
        return false;
    }

    /** Column that fills its parent up to a maximum width. */
    @SuppressLint("ViewConstructor")
    static final class MaxWidthColumn extends LinearLayout {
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
