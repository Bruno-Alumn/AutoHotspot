// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.Manifest;
import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import com.google.android.material.button.MaterialButton;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Floating sheet launched from the Quick Settings tile. Cached telemetry is on screen in the
 * first frame while Bluetooth refreshes behind it. Cover screens and short windows get flat
 * 60dp rows; displays 520dp and wider get a centred 440dp sheet.
 */
public final class HotspotPickerActivity extends Activity
        implements PeerSession.Listener, PeerCardView.Actions {
    private static final int WIDE_SHEET_DP = 520;
    private static final int BLUR_RADIUS_PX = 48;
    private static final long TICK_MS = 30_000L;
    private static final float DISMISS_FRACTION = 0.35f;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            render();
            handler.postDelayed(this, TICK_MS);
        }
    };
    private final Consumer<Boolean> blurListener = enabled -> applyBackdrop();
    private final Map<String, PeerCardView> cards = new LinkedHashMap<>();
    private OnBackInvokedCallback backCallback;

    private UiKit kit;
    private LinearLayout sheet;
    private LinearLayout peersContainer;
    private TextView statusLine;
    private MaterialButton blockerButton;
    private MaterialButton smartPickButton;
    private MaterialButton wifiButton;
    private View emptyState;
    private boolean pickingBest;
    private boolean bestSpinnerShown;
    private String activePickReason = "";
    private boolean dismissing;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setDecorFitsSystemWindows(false);
        PeerSession.addListener(this);
        getWindowManager().addCrossWindowBlurEnabledListener(blurListener);
        if (Build.VERSION.SDK_INT >= 33) {
            backCallback = this::dismissSheet;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
        }
        applyBackdrop();
        mountSheet();
        if (savedInstanceState == null) animateIn();
    }

    @Override
    protected void onStart() {
        super.onStart();
        PeerSession.poll(this);
        handler.postDelayed(tick, TICK_MS);
    }

    @Override
    protected void onStop() {
        handler.removeCallbacks(tick);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (sheet != null) sheet.animate().cancel();
        if (Build.VERSION.SDK_INT >= 33 && backCallback != null) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
            backCallback = null;
        }
        PeerSession.removeListener(this);
        getWindowManager().removeCrossWindowBlurEnabledListener(blurListener);
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (!dismissing) mountSheet();
    }

    @Override
    @SuppressLint("GestureBackNavigation")
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        dismissSheet();
    }

    // ── Window ──

    private boolean isNight() {
        return (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
    }

    private boolean canBlur() {
        return getWindowManager().isCrossWindowBlurEnabled();
    }

    private float dimAmount() {
        return canBlur() ? 0.18f : isNight() ? 0.60f : 0.46f;
    }

    private void applyBackdrop() {
        if (dismissing) return;
        Window window = getWindow();
        WindowManager.LayoutParams lp = window.getAttributes();
        if (canBlur()) {
            lp.flags |= WindowManager.LayoutParams.FLAG_BLUR_BEHIND;
            lp.setBlurBehindRadius(BLUR_RADIUS_PX);
        } else {
            lp.flags &= ~WindowManager.LayoutParams.FLAG_BLUR_BEHIND;
            lp.setBlurBehindRadius(0);
        }
        lp.flags |= WindowManager.LayoutParams.FLAG_DIM_BEHIND;
        lp.dimAmount = dimAmount();
        window.setAttributes(lp);
        WindowInsetsController bars = window.getInsetsController();
        if (bars != null) {
            int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            bars.setSystemBarsAppearance(!isNight() && canBlur() ? light : 0, light);
        }
    }

    // ── Sheet ──

    @SuppressLint("ClickableViewAccessibility")
    private void mountSheet() {
        Configuration cfg = getResources().getConfiguration();
        boolean compact = cfg.screenWidthDp < UiKit.COMPACT_WIDTH_DP
                || cfg.screenHeightDp < UiKit.COMPACT_SHEET_HEIGHT_DP;
        boolean wideSheet = cfg.screenWidthDp >= WIDE_SHEET_DP;
        kit = new UiKit(this, compact);
        cards.clear();
        emptyState = null;
        bestSpinnerShown = false;

        FrameLayout backdrop = new FrameLayout(this);
        // A sibling behind the sheet, not its parent: TalkBack would otherwise merge the sheet's
        // text into one "Close" item.
        View scrim = new View(this);
        scrim.setContentDescription("Close");
        UiKit.setRole(scrim, Button.class);
        scrim.setOnClickListener(v -> dismissSheet());
        backdrop.addView(scrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        int padH = kit.dp(compact ? 12 : 16);
        sheet = kit.column();
        GradientDrawable bg = kit.cardShape(R.color.surface_card, compact ? 22 : 28);
        sheet.setBackground(bg);
        sheet.setElevation(kit.dp(8));
        sheet.setOnTouchListener((v, e) -> true); // Taps between controls must not reach the scrim.
        sheet.setAccessibilityPaneTitle("Auto Hotspot");
        sheet.setPadding(0, kit.dp(compact ? 4 : 8), 0, kit.dp(compact ? 6 : 12));

        LinearLayout header = buildHeader(compact);
        header.setPaddingRelative(padH, 0, kit.dp(compact ? 4 : 8), 0);
        sheet.addView(header, kit.fullWidth(0));

        blockerButton = kit.button("", UiKit.Style.WARNING, v -> onBlockerAction());
        blockerButton.setVisibility(View.GONE);
        LinearLayout.LayoutParams blkLp = kit.fullWidth(6);
        blkLp.setMargins(padH, kit.dp(6), padH, 0);
        sheet.addView(blockerButton, blkLp);

        // Wrap-content plus weight: the list only shrinks and scrolls when the sheet runs out of
        // room, so the header and the Wi-Fi / Open app row always stay on screen.
        ScrollView scroll = new ScrollView(this);
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        peersContainer = kit.column();
        peersContainer.setPadding(padH, 0, padH, 0);
        scroll.addView(peersContainer);
        LinearLayout.LayoutParams scrollLp = kit.fullWidth(compact ? 0 : 8);
        scrollLp.weight = 1f;
        sheet.addView(scroll, scrollLp);

        if (!compact) {
            smartPickButton = kit.button("Connect best phone", UiKit.Style.FILLED, v -> smartPick());
            smartPickButton.setIconResource(R.drawable.ic_bolt);
            smartPickButton.setVisibility(View.GONE);
            LinearLayout.LayoutParams spLp = kit.fullWidth(8);
            spLp.setMargins(padH, kit.dp(8), padH, 0);
            sheet.addView(smartPickButton, spLp);
        } else {
            smartPickButton = null;
        }

        sheet.addView(kit.hairline(), kit.hairlineLp(compact ? 2 : 12, compact ? 4 : 10));
        View footer = buildFooter();
        LinearLayout.LayoutParams footerLp = kit.fullWidth(0);
        footerLp.setMargins(padH, 0, padH, 0);
        sheet.addView(footer, footerLp);

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                wideSheet ? kit.dp(440) : ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        backdrop.addView(sheet, lp);
        int margin = kit.dp(8);
        backdrop.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets safe = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            lp.setMargins(safe.left + margin, safe.top + margin,
                    safe.right + margin, safe.bottom + margin);
            sheet.setLayoutParams(lp);
            return insets;
        });

        setContentView(backdrop);
        backdrop.requestApplyInsets();
        applyBackdrop();
        render();
    }

    @SuppressLint("ClickableViewAccessibility")
    private LinearLayout buildHeader(boolean compact) {
        LinearLayout header = kit.column();
        if (!compact) {
            View handle = new View(this);
            handle.setBackground(kit.shape(R.color.outline, 2));
            LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(kit.dp(36), kit.dp(4));
            hlp.gravity = Gravity.CENTER_HORIZONTAL;
            hlp.bottomMargin = kit.dp(4);
            header.addView(handle, hlp);
        }
        LinearLayout row = kit.row();
        LinearLayout copy = kit.column();
        copy.addView(UiKit.singleLine(kit.heading("Auto Hotspot", compact ? 17f : 20f, UiKit.BOLD)),
                kit.fullWidth(0));
        statusLine = kit.text("", 13f, R.color.on_surface_variant, UiKit.REGULAR);
        statusLine.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        statusLine.setMaxLines(4);
        statusLine.setEllipsize(android.text.TextUtils.TruncateAt.END);
        copy.addView(statusLine, kit.fullWidth(1));
        row.addView(copy, kit.weighted(1f, 0));
        row.addView(kit.iconButton(R.drawable.ic_refresh, "Refresh phones", v -> {
            if (ValueAnimator.areAnimatorsEnabled()) {
                v.animate().cancel();
                v.setRotation(0f);
                v.animate().rotation(360f).setDuration(500).start();
            }
            PeerSession.poll(this);
        }), kit.square(48, 4));
        header.addView(row, kit.fullWidth(0));
        header.setOnTouchListener(new DragToDismiss());
        return header;
    }

    private View buildFooter() {
        wifiButton = kit.button("Wi-Fi", UiKit.Style.NEUTRAL, v -> openWifiPanel());
        wifiButton.setIconResource(R.drawable.ic_wifi);
        MaterialButton settings = kit.button("Open app", UiKit.Style.NEUTRAL, v -> openApp());
        if (!kit.compact) return kit.buttonPair(wifiButton, 1f, settings, 1f);
        LinearLayout footer = kit.row(); // Cover screens can't spare the height to stack.
        footer.setBaselineAligned(false);
        footer.addView(wifiButton, kit.weighted(1f, 0));
        footer.addView(settings, kit.weighted(1f, 8));
        return footer;
    }

    private View buildEmptyState() {
        LinearLayout empty = kit.column();
        empty.setGravity(Gravity.CENTER_HORIZONTAL);
        empty.setPadding(kit.dp(16), kit.dp(14), kit.dp(16), kit.dp(14));
        empty.setBackground(kit.shape(R.color.surface_high, 20));
        empty.addView(kit.text("No phones added yet", 16f, R.color.on_surface, UiKit.SEMIBOLD),
                kit.wrap(0));
        TextView sub = kit.body("Add a paired phone to wake its hotspot from here.",
                R.color.on_surface_variant);
        sub.setGravity(Gravity.CENTER);
        empty.addView(sub, kit.fullWidth(2));
        empty.addView(kit.button("Add a phone", UiKit.Style.FILLED, v -> openAppToAddPhone()),
                kit.fullWidth(12));
        return empty;
    }

    private void render() {
        if (kit == null || peersContainer == null) return;
        long now = System.currentTimeMillis();
        List<PeerUiModel> models = PeerSession.models(this, HotspotPeerStore.loadPeers(this), now);

        List<String> wanted = new ArrayList<>();
        for (PeerUiModel m : models) wanted.add(m.address);
        boolean showsEmpty = emptyState != null;
        if (!wanted.equals(new ArrayList<>(cards.keySet())) || showsEmpty != models.isEmpty()) {
            layoutPeers(wanted);
        }

        boolean permMissing = checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED;
        boolean btOff = !permMissing && !isBluetoothOn();
        boolean blocked = permMissing || btOff;

        String message = "";
        boolean error = false;
        boolean wakeActive = false;
        boolean woken = false;
        for (PeerUiModel m : models) woken |= m.wakeActive;
        // After a wake the next step is joining its Wi-Fi, not waking another phone.
        boolean bestShown = smartPickButton != null && models.size() >= 2 && !woken && !blocked;
        for (PeerUiModel m : models) {
            PeerCardView card = cards.get(m.address);
            card.setBestActionShown(bestShown);
            card.bind(m);
            wakeActive |= m.wakeActive && !m.busy;
            if (!m.message.isEmpty()) {
                message = m.message;
                error = m.messageIsError;
            }
        }
        if (blocked && !models.isEmpty()) {
            message = permMissing ? "Nearby devices permission is needed to wake phones."
                    : "Bluetooth is off. Turn it on to wake your phones.";
            error = true;
            blockerButton.setText(permMissing ? "Allow permission" : "Turn on Bluetooth");
            blockerButton.setVisibility(View.VISIBLE);
        } else {
            blockerButton.setVisibility(View.GONE);
        }
        if (!PeerSession.isBusy() && !pickingBest) activePickReason = "";
        if (!blocked && !activePickReason.isEmpty() && PeerSession.isBusy()) {
            message = "Best phone · " + activePickReason;
            error = false;
        }
        if (!blocked && pickingBest && smartPickButton == null) {
            message = "Finding best phone…";
            error = false;
        }
        if (message.isEmpty() && !kit.compact && !models.isEmpty()) {
            message = wakeActive ? "Wake sent. Open Wi-Fi if it doesn't join by itself."
                    : "Choose a phone to wake its hotspot";
        }
        UiKit.setTextOrGone(statusLine, message);
        statusLine.setTextColor(kit.c(error ? R.color.error : R.color.on_surface_variant));
        kit.restyle(wifiButton, wakeActive ? UiKit.Style.FILLED : UiKit.Style.NEUTRAL);
        if (smartPickButton != null) {
            smartPickButton.setVisibility(bestShown ? View.VISIBLE : View.GONE);
            smartPickButton.setEnabled(!pickingBest && !PeerSession.isBusy());
            smartPickButton.setText(pickingBest ? "Finding best phone…" : "Connect best phone");
            if (pickingBest && !bestSpinnerShown) {
                bestSpinnerShown = true;
                kit.showSpinner(smartPickButton);
            } else if (!pickingBest && bestSpinnerShown) {
                bestSpinnerShown = false;
                kit.restyle(smartPickButton, UiKit.Style.FILLED);
                smartPickButton.setIconResource(R.drawable.ic_bolt);
            }
        }
    }

    private boolean isBluetoothOn() {
        BluetoothManager bm = getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
        return adapter != null && adapter.isEnabled();
    }

    private void onBlockerAction() {
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) {
            startActivity(new Intent(this, MainActivity.class)
                    .putExtra(MainActivity.EXTRA_REQUEST_PERMISSIONS, true));
            finish();
            return;
        }
        try {
            startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
        } catch (RuntimeException ignored) {
            openApp();
        }
        finish();
    }

    private void smartPick() {
        List<HotspotPeerStore.Peer> peers = HotspotPeerStore.loadPeers(this);
        if (peers.isEmpty() || PeerSession.isBusy() || pickingBest) return;
        android.content.Context app = getApplicationContext();
        boolean started = SmartHostPicker.pick(app, peers, best -> {
            pickingBest = false;
            if (isFinishing() || isDestroyed()) return;
            if (best != null && PeerSession.send(app, best.peer, HotspotProtocol.CMD_ON)) {
                activePickReason = best.reason;
            }
            render();
        });
        if (started) {
            pickingBest = true;
            render();
        } else if (statusLine != null) {
            UiKit.setTextOrGone(statusLine, "Already finding the best phone…");
            statusLine.setTextColor(kit.c(R.color.on_surface_variant));
        }
    }

    private void layoutPeers(List<String> addresses) {
        peersContainer.removeAllViews();
        cards.keySet().retainAll(addresses);
        emptyState = null;
        if (addresses.isEmpty()) {
            emptyState = buildEmptyState();
            peersContainer.addView(emptyState, kit.fullWidth(0));
            return;
        }
        Map<String, PeerCardView> ordered = new LinkedHashMap<>();
        for (String address : addresses) {
            PeerCardView card = cards.get(address);
            if (card == null) {
                card = new PeerCardView(kit, kit.compact
                        ? PeerCardView.Mode.COMPACT : PeerCardView.Mode.SHEET, this);
            }
            if (!ordered.isEmpty() && kit.compact) {
                peersContainer.addView(kit.hairline(), kit.hairlineLp(0, 0));
            }
            peersContainer.addView(card, kit.fullWidth(ordered.isEmpty() || kit.compact ? 0 : 8));
            ordered.put(address, card);
        }
        cards.clear();
        cards.putAll(ordered);
    }

    // ── Commands ──

    @Override
    public void onConnect(String address) {
        send(address, HotspotProtocol.CMD_ON);
    }

    @Override
    public void onTurnOff(String address) {
        send(address, HotspotProtocol.CMD_OFF);
    }

    @Override
    public void onMore(String address, View anchor) {}

    private void send(String address, String command) {
        for (HotspotPeerStore.Peer p : HotspotPeerStore.loadPeers(this)) {
            if (p.btAddress.equalsIgnoreCase(address)) {
                PeerSession.send(this, p, command);
                return;
            }
        }
    }

    @Override
    public void onPeersChanged() {
        render();
    }

    @Override
    public void onCommandFinished(boolean ok) {
        activePickReason = "";
        if (sheet != null) UiKit.result(sheet, ok);
    }

    private void openApp() {
        startActivity(new Intent(this, MainActivity.class));
        finish();
    }

    private void openAppToAddPhone() {
        startActivity(new Intent(this, MainActivity.class)
                .putExtra(MainActivity.EXTRA_ADD_PHONE, true));
        finish();
    }

    private void openWifiPanel() {
        try {
            startActivity(new Intent(Settings.Panel.ACTION_WIFI));
        } catch (RuntimeException ignored) {
            try {
                startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));
            } catch (RuntimeException ignoredAgain) {
                try {
                    startActivity(new Intent(Settings.ACTION_SETTINGS));
                } catch (RuntimeException ignoredLast) {}
            }
        }
        finish();
    }

    // ── Motion ──

    private void animateIn() {
        if (!ValueAnimator.areAnimatorsEnabled()) return;
        sheet.setAlpha(0f);
        sheet.setTranslationY(kit.dp(48));
        sheet.animate().alpha(1f).translationY(0f).setDuration(240)
                .setInterpolator(new DecelerateInterpolator(2f)).start();
    }

    private void dismissSheet() {
        if (dismissing) return;
        dismissing = true;
        if (sheet == null || !ValueAnimator.areAnimatorsEnabled()) {
            finishQuietly();
            return;
        }
        float distance = sheet.getHeight() + kit.dp(48) - sheet.getTranslationY();
        float dim = getWindow().getAttributes().dimAmount;
        sheet.animate().translationYBy(Math.max(0f, distance)).setDuration(200)
                .setInterpolator(new AccelerateInterpolator())
                .setUpdateListener(a -> {
                    if (!isDestroyed()) {
                        getWindow().setDimAmount(dim * (1f - a.getAnimatedFraction()));
                    }
                })
                .withEndAction(this::finishQuietly)
                .start();
    }

    @SuppressWarnings("deprecation")
    private void finishQuietly() {
        finish();
        overridePendingTransition(0, 0);
    }

    /** The header follows the finger 1:1 and dismisses past 35% of the sheet or on a fling. */
    private final class DragToDismiss implements View.OnTouchListener {
        private final int flingVelocity =
                ViewConfiguration.get(HotspotPickerActivity.this).getScaledMinimumFlingVelocity() * 12;
        private VelocityTracker velocity;
        private float downY;

        @Override
        @SuppressLint("ClickableViewAccessibility") // Back and the scrim dismiss without a drag.
        public boolean onTouch(View v, MotionEvent e) {
            if (dismissing) return true;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    sheet.animate().cancel();
                    sheet.setAlpha(1f);
                    downY = e.getRawY() - sheet.getTranslationY();
                    if (velocity != null) velocity.recycle();
                    velocity = VelocityTracker.obtain();
                    track(e);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    track(e);
                    sheet.setTranslationY(Math.max(0f, e.getRawY() - downY));
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    float vy = 0f;
                    if (velocity != null) {
                        velocity.computeCurrentVelocity(1000);
                        vy = velocity.getYVelocity();
                        velocity.recycle();
                        velocity = null;
                    }
                    float moved = sheet.getTranslationY();
                    int height = sheet.getHeight();
                    boolean dismiss = e.getActionMasked() == MotionEvent.ACTION_UP
                            && ((height > 0 && moved > height * DISMISS_FRACTION)
                            || (moved > 0f && vy > flingVelocity));
                    if (dismiss) {
                        dismissSheet();
                    } else if (moved > 0f) {
                        if (ValueAnimator.areAnimatorsEnabled()) {
                            sheet.animate().translationY(0f).setDuration(260)
                                    .setInterpolator(new OvershootInterpolator(0.8f)).start();
                        } else {
                            sheet.setTranslationY(0f);
                        }
                    }
                    return true;
                default:
                    return true;
            }
        }

        /** The header moves with the finger, so velocity must be read in screen coordinates. */
        private void track(MotionEvent e) {
            if (velocity == null) return;
            MotionEvent raw = MotionEvent.obtain(e);
            raw.setLocation(e.getRawX(), e.getRawY());
            velocity.addMovement(raw);
            raw.recycle();
        }
    }
}
