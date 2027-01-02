// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.ColorStateList;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.text.format.DateUtils;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.widget.PopupMenu;
import androidx.core.content.ContextCompat;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.textfield.TextInputLayout;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Home. The role decides the content: Receiver shows other phones' data and wakes them, Sender
 * shares this phone's hotspot, Both shows the two. Everything set once lives in Settings.
 */
public final class MainActivity extends KitActivity
        implements PeerSession.Listener, PeerCardView.Actions {
    /** Opens the add-phone sheet right away. */
    static final String EXTRA_ADD_PHONE = "io.github.brunoalumn.autohotspot.extra.ADD_PHONE";
    /** Prompts for missing permissions right away (e.g. from the Quick Settings picker). */
    static final String EXTRA_REQUEST_PERMISSIONS =
            "io.github.brunoalumn.autohotspot.extra.REQUEST_PERMISSIONS";

    private static final long TICK_MS = 30_000L;
    /** The new default network isn't readable the moment its callback runs. */
    private static final long NETWORK_SETTLE_MS = 300L;
    private static final int PLAN_SPLIT_WIDTH_DP = 560;
    private static final String STATE_ADD_PENDING = "add_pending";
    private static final ExecutorService DAILY_BURN_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "daily-burn");
        t.setDaemon(true);
        return t;
    });

    private enum HostState { OFF, PERMISSION_NEEDED, BLUETOOTH_OFF, READY }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            refresh();
            handler.postDelayed(this, TICK_MS);
        }
    };
    private final Runnable refreshPeers = this::refreshPeers;
    private final BroadcastReceiver bluetoothReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refresh();
            if (intent != null && intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)
                    == BluetoothAdapter.STATE_ON) {
                pollPeers();
            }
        }
    };
    private boolean bluetoothRegistered;
    /** Joining or leaving Wi-Fi changes what a woken phone's card should offer. */
    private final ConnectivityManager.NetworkCallback networkCallback =
            new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(@NonNull Network network) {
                    settle();
                }

                @Override
                public void onLost(@NonNull Network network) {
                    settle();
                }

                private void settle() {
                    handler.removeCallbacks(refreshPeers);
                    handler.postDelayed(refreshPeers, NETWORK_SETTLE_MS);
                }
            };
    private boolean watchingNetwork;
    private final Map<String, PeerCardView> peerCards = new LinkedHashMap<>();
    private final SmsComposeDialog compose = new SmsComposeDialog(this);

    private String mountedRole = "";
    private boolean firstBind;
    /** The add-phone sheet is waiting for the Nearby devices permission. */
    private boolean addPending;

    private View gearDot;
    private ImageButton gear;
    private LinearLayout attentionSlot;
    private String attentionKey;
    private MaterialButton attentionPrimary;
    private HomeAttention attention;

    private LinearLayout peersContainer;
    private boolean peersMounted;
    private MaterialButton bestButton;
    private boolean bestDocked;
    private boolean bestShown;
    private boolean bestSpinnerShown;
    private boolean pickingBest;

    private LinearLayout hostPanel;
    private LiveDotView hostDot;
    private TextView hostStatus;
    private MaterialSwitch hostSwitch;
    private MaterialButton hostFix;
    private boolean bindingHost;
    private LinearLayout planCard;
    private String planShape = "";
    private Consumer<HotspotProtocol.HostStatus> planBinder;
    private int dailyBurnGeneration;

    // ── Lifecycle ──

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        PeerSession.addListener(this);
        mount();
        if (state != null) {
            addPending = state.getBoolean(STATE_ADD_PENDING);
            handleRequestPermissions(getIntent());
        } else if (!handleAddPhone(getIntent())
                && !handleRequestPermissions(getIntent())
                && !HotspotPeerStore.ROLE_UNSET.equals(role()) && !missingPermissions().isEmpty()) {
            requestMissingPermissions();
        }
        UpdateFlow.check(this, false);
    }

    @Override
    protected void onNewIntent(@NonNull Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (!handleAddPhone(intent)) handleRequestPermissions(intent);
    }

    private boolean handleRequestPermissions(Intent intent) {
        if (intent == null || !intent.getBooleanExtra(EXTRA_REQUEST_PERMISSIONS, false)) {
            return false;
        }
        intent.removeExtra(EXTRA_REQUEST_PERMISSIONS);
        if (!missingPermissions().isEmpty()) handler.post(this::requestMissingPermissions);
        return true;
    }

    private boolean handleAddPhone(Intent intent) {
        if (intent == null || !intent.getBooleanExtra(EXTRA_ADD_PHONE, false)) return false;
        intent.removeExtra(EXTRA_ADD_PHONE);
        if (!isReceiver()) return false;
        // The window has to be on screen before it can hold a sheet.
        handler.post(this::showAddPhoneSheet);
        return true;
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!bluetoothRegistered) {
            ContextCompat.registerReceiver(this, bluetoothReceiver,
                    new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                    ContextCompat.RECEIVER_EXPORTED);
            bluetoothRegistered = true;
        }
        watchNetwork();
        HotspotSleepTimer.restoreIfPending(this, PeerSession::onSleepTimerFired);
        startHostServiceIfAllowed();
        // Settings may have changed the role behind this screen.
        if (!role().equals(mountedRole)) mount();
        else refresh();
        if (addPending) {
            boolean add = granted(Manifest.permission.BLUETOOTH_CONNECT);
            addPending = false;
            if (add && isReceiver()) handler.post(this::showAddPhoneSheet);
        }
        pollPeers();
        handler.postDelayed(tick, TICK_MS);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(tick);
        handler.removeCallbacks(refreshPeers);
        if (bluetoothRegistered) {
            bluetoothRegistered = false;
            try {
                unregisterReceiver(bluetoothReceiver);
            } catch (IllegalArgumentException ignored) {}
        }
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        if (watchingNetwork && cm != null) {
            try {
                cm.unregisterNetworkCallback(networkCallback);
            } catch (RuntimeException ignored) {}
        }
        watchingNetwork = false;
        super.onPause();
    }

    private void watchNetwork() {
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        if (cm == null) return;
        try {
            cm.registerDefaultNetworkCallback(networkCallback, handler);
            watchingNetwork = true;
        } catch (RuntimeException ignored) {
            // Too many callbacks in use; the 30-second tick still catches the change.
        }
    }

    @Override
    protected void onDestroy() {
        PeerSession.removeListener(this);
        super.onDestroy();
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle out) {
        super.onSaveInstanceState(out);
        out.putBoolean(STATE_ADD_PENDING, addPending);
    }

    @Override
    void onRoleChanged() {
        pollPeers();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                           @NonNull int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        boolean add = addPending && granted(Manifest.permission.BLUETOOTH_CONNECT);
        addPending = false;
        if (add) showAddPhoneSheet();
        pollPeers();
    }

    // ── Page ──

    @Override
    void mount() {
        newKit();
        gear = null;
        gearDot = null;
        attentionKey = null;
        attentionPrimary = null;
        peersContainer = null;
        peersMounted = false;
        peerCards.clear();
        bestButton = null;
        bestDocked = false;
        bestSpinnerShown = false;
        hostPanel = null;
        planCard = null;
        planShape = "";
        planBinder = null;
        dailyBurnGeneration++;
        firstBind = true;

        String role = role();
        mountedRole = role;
        boolean unset = HotspotPeerStore.ROLE_UNSET.equals(role);
        boolean both = HotspotPeerStore.ROLE_BOTH.equals(role);
        LinearLayout body = kit.column();
        attentionSlot = kit.column();
        attentionSlot.setVisibility(View.GONE);
        LinearLayout.LayoutParams slotLp = kit.fullWidth(0);
        slotLp.bottomMargin = kit.dp(12);
        body.addView(attentionSlot, slotLp);

        if (unset) {
            body.addView(buildOnboarding(), kit.fullWidth(20));
            setPage(null, body, 760, null);
            refresh();
            firstBind = false;
            return;
        }

        // Before the bar, which holds the button on wide screens unless large text needs full width.
        boolean bestInTopBar = kit.wide && !kit.largeText;
        MaterialButton dockButton = null;
        if (isReceiver()) {
            if (bestInTopBar || kit.wide || isShortWindow()) {
                bestButton = kit.button("Connect best phone", UiKit.Style.FILLED, v -> connectBest());
            } else {
                bestButton = kit.dockButton("Connect best phone", v -> connectBest());
                bestDocked = true;
                dockButton = bestButton;
            }
            bestButton.setIconResource(R.drawable.ic_bolt);
            if (!bestDocked) bestButton.setVisibility(View.GONE);
        }
        View bar = buildTopBar(role, bestInTopBar);
        if (bestButton != null && !bestDocked && !bestInTopBar) {
            LinearLayout.LayoutParams lp = kit.fullWidth(0);
            lp.bottomMargin = kit.dp(12);
            body.addView(bestButton, lp);
        }

        if (both && kit.wide && !kit.largeText) {
            LinearLayout columns = kit.row();
            columns.setBaselineAligned(false);
            columns.setGravity(Gravity.TOP);
            LinearLayout phones = kit.column();
            phones.addView(sectionHeading("Your phones"), kit.fullWidth(4));
            phones.addView(buildPeers(), kit.fullWidth(10));
            LinearLayout self = kit.column();
            self.addView(sectionHeading("This phone"), kit.fullWidth(4));
            self.addView(buildSenderSection(), kit.fullWidth(10));
            columns.addView(phones, kit.weighted(1f, 0));
            columns.addView(self, kit.weighted(1f, 16));
            body.addView(columns, kit.fullWidth(0));
        } else {
            if (isReceiver()) body.addView(buildPeers(), kit.fullWidth(0));
            if (both) body.addView(sectionHeading("This phone"), kit.fullWidth(24));
            if (isSender()) body.addView(buildSenderSection(), kit.fullWidth(both ? 10 : 0));
        }
        setPage(bar, body, isReceiver() ? 920 : 560, dockButton);
        refresh();
        firstBind = false;
    }

    private TextView sectionHeading(String text) {
        return kit.heading(text, 17f, UiKit.SEMIBOLD);
    }

    private View buildTopBar(String role, boolean bestInTopBar) {
        LinearLayout bar = topBar(false, true);
        bar.addView(barTitle(HotspotPeerStore.ROLE_CLIENT.equals(role) ? "Your phones"
                : HotspotPeerStore.ROLE_HOST.equals(role) ? "This phone" : "AutoHotspot"),
                kit.weighted(1f, 0));
        if (bestButton != null && bestInTopBar) bar.addView(bestButton, kit.wrap(12));
        if (isReceiver()) {
            bar.addView(kit.iconButton(R.drawable.ic_refresh, "Refresh phones", v -> {
                if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
                    v.animate().cancel();
                    v.setRotation(0f);
                    v.animate().rotation(360f).setDuration(500).start();
                }
                pollPeers();
            }), kit.square(48, 4));
        }
        FrameLayout box = new FrameLayout(this);
        gear = kit.iconButton(R.drawable.ic_settings, "Settings",
                v -> startActivity(new Intent(this, SettingsActivity.class)));
        box.addView(gear, new FrameLayout.LayoutParams(kit.dp(48), kit.dp(48)));
        gearDot = new View(this);
        gearDot.setBackground(kit.shape(R.color.primary, 4));
        gearDot.setVisibility(View.GONE);
        FrameLayout.LayoutParams dotLp = new FrameLayout.LayoutParams(
                kit.dp(8), kit.dp(8), Gravity.TOP | Gravity.END);
        dotLp.setMargins(0, kit.dp(9), 0, 0);
        dotLp.setMarginEnd(kit.dp(9));
        box.addView(gearDot, dotLp);
        bar.addView(box, kit.square(48, 0));
        return bar;
    }

    @Override
    void refresh() {
        refreshAttention();
        refreshPeers();
        refreshHost();
        refreshPlan();
    }

    @Override
    public void onUpdateChanged() {
        refreshAttention();
    }

    // ── Attention slot ──

    private HomeAttention currentAttention() {
        HomeAttention.Input in = new HomeAttention.Input();
        AppUpdater.ReleaseInfo release = UpdateFlow.pending(this);
        if (release != null) {
            in.updateVersion = release.versionName;
            in.updateNote = UpdateFlow.firstLine(release.releaseNotes);
            in.updateDismissed = UpdateFlow.isDismissed(this, release);
            in.downloading = UpdateFlow.isDownloading();
            in.downloadPercent = UpdateFlow.downloadPercent();
        }
        if (HotspotPeerStore.ROLE_UNSET.equals(role())) {
            // Nothing to unblock or set up before a role is chosen.
            in.setupDone = true;
            return HomeAttention.of(in);
        }
        in.receiver = isReceiver();
        in.sender = isSender();
        in.permissionMissing = blockedByPermission();
        in.permissionBlocked = promptBlocked();
        in.bluetoothOff = !isBluetoothOn();
        in.hostEnabled = HotspotPeerStore.isHostEnabled(this);
        in.blockerOnHostCard = !in.receiver && in.hostEnabled;
        in.setupDone = UiPrefs.isSetupDone(this);
        in.hasRoutines = hasRoutines();
        in.routineVerified = UiPrefs.isRoutineVerified(this);
        DataPlanTracker.PlanConfig plan = DataPlanTracker.loadConfig(this);
        in.planEnabled = plan.enabled && plan.totalGb > 0.0;
        in.planSkipped = UiPrefs.isPlanSetupSkipped(this);
        in.phones = HotspotPeerStore.loadPeers(this).size();
        in.tileAdded = UiPrefs.isQsTileAdded(this);
        in.tileTipDismissed = UiPrefs.isTileTipDismissed(this);
        return HomeAttention.of(in);
    }

    private void refreshAttention() {
        attention = currentAttention();
        if (attention.setupComplete && !UiPrefs.isSetupDone(this)) UiPrefs.setSetupDone(this, true);
        boolean show = attention.kind != HomeAttention.Kind.NONE;
        // The button's label changes with every downloaded percent; the rest rarely does.
        String key = attention.kind + "|" + attention.title + "|" + attention.body
                + "|" + attention.secondary;
        if (!key.equals(attentionKey)) {
            attentionKey = key;
            attentionSlot.removeAllViews();
            attentionPrimary = null;
            if (show) attentionSlot.addView(buildAttention(attention), kit.fullWidth(0));
        }
        if (attentionPrimary != null) {
            attentionPrimary.setText(attention.primary);
            attentionPrimary.setEnabled(attention.primaryEnabled);
        }
        kit.setShown(attentionSlot, show, show && !firstBind);

        if (gear != null) {
            AppUpdater.ReleaseInfo release = UpdateFlow.pending(this);
            boolean dot = UpdateFlow.isDismissed(this, release) && !UpdateFlow.isDownloading();
            gearDot.setVisibility(dot ? View.VISIBLE : View.GONE);
            gear.setContentDescription(dot ? "Settings, update available" : "Settings");
        }
    }

    private View buildAttention(HomeAttention a) {
        boolean blocker = a.kind.isBlocker();
        boolean update = a.kind == HomeAttention.Kind.UPDATE;
        int titleColor = blocker ? R.color.warning
                : update ? R.color.on_primary_container : R.color.on_surface;
        int bodyColor = update ? R.color.on_primary_container
                : blocker ? R.color.on_surface : R.color.on_surface_variant;

        LinearLayout copy = kit.column();
        if (!a.overline.isEmpty()) {
            copy.addView(kit.number(a.overline, 13f, R.color.on_surface_variant, UiKit.SEMIBOLD),
                    kit.fullWidth(0));
        }
        copy.addView(kit.number(a.title, blocker ? 15f : 17f, titleColor, UiKit.SEMIBOLD),
                kit.fullWidth(a.overline.isEmpty() ? 0 : 2));
        TextView body = kit.body(a.body, bodyColor);
        if (update) {
            body.setMaxLines(6);
            body.setEllipsize(TextUtils.TruncateAt.END);
        }
        copy.addView(body, kit.fullWidth(2));

        // Receivers already have a filled Connect on screen, and one is enough.
        UiKit.Style style = blocker ? UiKit.Style.WARNING
                : update || !isReceiver() ? UiKit.Style.FILLED : UiKit.Style.TONAL;
        attentionPrimary = kit.button(a.primary, style, v -> onAttentionPrimary());
        MaterialButton later = a.secondary.isEmpty() ? null
                : kit.button(a.secondary, UiKit.Style.TEXT, v -> onAttentionSecondary());
        if (later != null && update) later.setTextColor(kit.c(R.color.on_primary_container));

        boolean inline = blocker && !kit.largeText && !kit.compact;
        LinearLayout card = inline ? kit.row() : kit.column();
        int pad = kit.dp(kit.cardPadDp());
        card.setPaddingRelative(pad, inline ? kit.dp(12) : pad, inline ? kit.dp(12) : pad,
                kit.dp(inline ? 12 : kit.cardPadDp() - 4));
        float radius = kit.cardRadius();
        card.setBackground(blocker ? kit.shape(R.color.warning_container, radius)
                : update ? kit.shape(R.color.primary_container, radius)
                : kit.cardShape(R.color.surface_card, radius));
        if (inline) {
            card.addView(copy, kit.weighted(1f, 0));
            card.addView(attentionPrimary, kit.wrap(12));
        } else {
            card.addView(copy, kit.fullWidth(0));
            card.addView(later == null ? attentionPrimary
                    : kit.buttonPair(later, 1f, attentionPrimary, 1f), kit.fullWidth(12));
        }
        return card;
    }

    private void onAttentionPrimary() {
        switch (attention.kind) {
            case PERMISSION:
                requestBlockingPermissions();
                break;
            case BLUETOOTH:
                openBluetoothSettings();
                break;
            case UPDATE:
                UpdateFlow.download(this);
                break;
            case SETUP_REMOTE_WAKE:
                setHostEnabled(true);
                break;
            case SETUP_ROUTINE:
                openRoutinePage();
                break;
            case SETUP_PLAN:
                PlanDialogs.showEdit(this, this::refresh);
                break;
            case TILE_TIP:
                requestAddTile();
                break;
            case NONE:
            default:
                break;
        }
    }

    private void onAttentionSecondary() {
        switch (attention.kind) {
            case UPDATE:
                UpdateFlow.dismiss(this);
                break;
            case SETUP_ROUTINE:
                UiPrefs.setRoutineVerified(this, true);
                break;
            case SETUP_PLAN:
                UiPrefs.setPlanSetupSkipped(this, true);
                break;
            case TILE_TIP:
                UiPrefs.setTileTipDismissed(this, true);
                break;
            default:
                break;
        }
        refresh();
    }

    // ── Onboarding ──

    private View buildOnboarding() {
        LinearLayout wrap = kit.column();
        TextView title = kit.heading("How will you use this phone?", kit.compact ? 20f : 24f, UiKit.BOLD);
        title.setLetterSpacing(-0.015f);
        wrap.addView(title, kit.fullWidth(0));
        wrap.addView(kit.body("You can change this anytime in Settings.", R.color.on_surface_variant),
                kit.fullWidth(4));

        boolean suggestSender = isSamsungDevice();
        View receiver = roleCard(HotspotPeerStore.ROLE_CLIENT, !suggestSender, false);
        View sender = roleCard(HotspotPeerStore.ROLE_HOST, suggestSender, false);
        if (kit.wide && !kit.largeText) {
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

    // ── Phones ──

    private View buildPeers() {
        peersContainer = kit.column();
        return peersContainer;
    }

    private void connectBest() {
        List<HotspotPeerStore.Peer> peers = HotspotPeerStore.loadPeers(this);
        if (peers.isEmpty() || PeerSession.isBusy() || pickingBest) return;
        Context app = getApplicationContext();
        boolean started = SmartHostPicker.pick(app, peers, best -> {
            pickingBest = false;
            if (isFinishing() || isDestroyed()) return;
            refreshPeers();
            if (best == null) return;
            if (PeerSession.send(app, best.peer, HotspotProtocol.CMD_ON)) {
                showFeedback("Best phone · " + best.reason, false);
            }
        });
        if (started) {
            pickingBest = true;
            refreshPeers();
        } else {
            showFeedback("Already finding the best phone…", false);
        }
    }

    private void pollPeers() {
        if (isReceiver()) PeerSession.poll(this);
    }

    private void refreshPeers() {
        if (peersContainer == null) return;
        long now = System.currentTimeMillis();
        List<HotspotPeerStore.Peer> peers = HotspotPeerStore.loadPeers(this);
        List<PeerUiModel> models = PeerSession.models(this, peers, now);
        List<String> wanted = new ArrayList<>();
        for (PeerUiModel m : models) wanted.add(m.address);
        if (!peersMounted || !wanted.equals(new ArrayList<>(peerCards.keySet()))) layoutPeers(wanted);

        boolean onWifi = SessionUsageTracker.isOnWifi(this);
        boolean inUse = false;
        List<PeerCardState> states = new ArrayList<>(models.size());
        for (PeerUiModel m : models) {
            PeerCardState state = PeerCardState.of(m,
                    SessionUsageTracker.getActiveSession(this, m.address), onWifi,
                    PeerSession.getJoinState(m.address),
                    HotspotSleepTimer.getActiveTimerForPeer(this, m.address, now),
                    UiPrefs.isMeteredNudgeDismissed(this, m.address));
            states.add(state);
            inUse |= state.inUse();
        }

        boolean blocked = nearbyMissing() || !isBluetoothOn()
                || (attention != null && attention.kind.isBlocker());
        boolean best = models.size() >= 2 && !blocked && !inUse;
        // A command in flight disables the button but shouldn't make it come or go.
        if (PeerSession.isBusy() && !firstBind) best &= bestShown;
        bestShown = best;
        for (int i = 0; i < models.size(); i++) {
            PeerCardView card = peerCards.get(models.get(i).address);
            if (card == null) continue;
            // Nor should another phone's Connect stand out while one is in use or none can answer.
            card.setBestActionShown(best || inUse || (blocked && models.size() >= 2));
            card.bind(models.get(i));
            card.bindState(states.get(i));
        }

        bestButton.setEnabled(!pickingBest && !PeerSession.isBusy());
        bestButton.setText(pickingBest ? "Finding best phone…" : "Connect best phone");
        if (pickingBest && !bestSpinnerShown) {
            bestSpinnerShown = true;
            kit.showSpinner(bestButton);
        } else if (!pickingBest && bestSpinnerShown) {
            bestSpinnerShown = false;
            kit.restyle(bestButton, UiKit.Style.FILLED);
            bestButton.setIconResource(R.drawable.ic_bolt);
        }
        if (bestDocked) setDockShown(best, !firstBind);
        else kit.setShown(bestButton, best, !firstBind);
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
        if (cells.size() == 1) {
            MaxWidthColumn single = new MaxWidthColumn(this, kit.dp(480));
            single.addView(cells.get(0), kit.fullWidth(0));
            single.addView(addPhoneButton("Add another phone", UiKit.Style.TEXT), kit.fullWidth(8));
            LinearLayout.LayoutParams lp = kit.fullWidth(0);
            lp.gravity = Gravity.CENTER_HORIZONTAL;
            peersContainer.addView(single, lp);
        } else if (kit.wide && !kit.largeText && HotspotPeerStore.ROLE_CLIENT.equals(role())) {
            for (int i = 0; i < cells.size(); i += 2) {
                LinearLayout row = kit.row();
                row.setBaselineAligned(false);
                row.setGravity(Gravity.TOP);
                row.addView(cells.get(i), kit.weighted(1f, 0));
                row.addView(i + 1 < cells.size() ? cells.get(i + 1) : new View(this),
                        kit.weighted(1f, 16));
                peersContainer.addView(row, kit.fullWidth(i == 0 ? 0 : 16));
            }
        } else {
            for (int i = 0; i < cells.size(); i++) {
                peersContainer.addView(cells.get(i), kit.fullWidth(i == 0 ? 0 : 12));
            }
        }
    }

    private MaterialButton addPhoneButton(String label, UiKit.Style style) {
        MaterialButton b = kit.button(label, style, v -> showAddPhoneSheet());
        b.setIconResource(R.drawable.ic_add);
        return b;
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
        empty.addView(addPhoneButton("Add phone", UiKit.Style.FILLED), kit.fullWidth(16));
        return empty;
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
    public void onTimer(String address) {
        HotspotPeerStore.Peer peer = findPeer(address);
        if (peer != null) showTimerSheet(peer);
    }

    @Override
    public void onOpenWifi() {
        openWifiPanel();
    }

    @Override
    public void onDismissMetered(String address) {
        UiPrefs.setMeteredNudgeDismissed(this, address, true);
        refreshPeers();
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
                    R.drawable.ic_timer, R.color.on_surface_variant, this::cancelTimer)
                    .setContentDescription(
                            "Cancel timer, " + HotspotSleepTimer.spokenRemaining(offIn));
        } else {
            addMenuItem(menu, "Turn-off timer…", R.drawable.ic_timer, R.color.on_surface_variant,
                    () -> showTimerSheet(peer));
        }
        addMenuItem(menu, "Ring phone", R.drawable.ic_phone, R.color.on_surface_variant,
                () -> send(address, PhoneRinger.CMD_RING));
        if (SmsCompose.isOffered(CallRelayManager.isRelayEnabled(this),
                WifiPeerStore.mayRelay(this, address))) {
            addMenuItem(menu, "Send text", R.drawable.ic_sms, R.color.on_surface_variant,
                    () -> compose.show(peer.btAddress, peer.name));
        }
        addMenuItem(menu, "Edit details", R.drawable.ic_edit, R.color.on_surface_variant,
                () -> showEditPhoneDialog(peer, false));
        addMenuItem(menu, "Remove phone", R.drawable.ic_delete, R.color.error,
                () -> confirmRemove(peer));
        menu.show();
    }

    private void showTimerSheet(HotspotPeerStore.Peer peer) {
        BottomSheetDialog sheet = new BottomSheetDialog(this);
        LinearLayout list = sheetList("Turn-off timer");
        long offIn = HotspotSleepTimer.getActiveTimerForPeer(
                this, peer.btAddress, System.currentTimeMillis());
        String late = "May run late if Android pauses the app.";
        TextView note = sheetNote((offIn > 0L
                ? peer.name + ": " + HotspotSleepTimer.formatRemaining(offIn).toLowerCase(Locale.ROOT) + ". "
                : "Turns off the hotspot on " + peer.name + ". ") + late);
        if (offIn > 0L) {
            note.setContentDescription(peer.name + ": "
                    + HotspotSleepTimer.spokenRemaining(offIn).toLowerCase(Locale.ROOT) + ". " + late);
        }
        list.addView(note, kit.fullWidth(0));
        for (int minutes : HotspotSleepTimer.PRESET_MINUTES) {
            String label = "In " + (minutes < 60 ? minutes + " minutes"
                    : minutes == 60 ? "1 hour" : "1 hour " + (minutes - 60) + " minutes");
            list.addView(sheetRow(R.drawable.ic_timer, label, null, 0, 56, () -> {
                sheet.dismiss();
                HotspotSleepTimer.schedule(this, peer, minutes, PeerSession::onSleepTimerFired);
                refreshPeers();
                showFeedback(peer.name + ": hotspot turns off " + label.toLowerCase(Locale.ROOT), false);
            }), kit.fullWidth(0));
        }
        if (offIn > 0L) {
            list.addView(sheetRow(R.drawable.ic_close, "Cancel timer", null, 0, 56, () -> {
                sheet.dismiss();
                cancelTimer();
            }), kit.fullWidth(0));
        }
        showSheet(sheet, list);
    }

    private void cancelTimer() {
        HotspotSleepTimer.cancel(this);
        refreshPeers();
        showFeedback("Turn-off timer cancelled", false);
    }

    private MenuItem addMenuItem(PopupMenu menu, String title, int iconRes, int tintRes,
                                 Runnable action) {
        MenuItem item = menu.getMenu().add(Menu.NONE, Menu.NONE, Menu.NONE, title);
        item.setIcon(iconRes);
        item.setIconTintList(ColorStateList.valueOf(kit.c(tintRes)));
        item.setOnMenuItemClickListener(i -> {
            action.run();
            return true;
        });
        return item;
    }

    private void confirmRemove(HotspotPeerStore.Peer peer) {
        show(new MaterialAlertDialogBuilder(this)
                .setTitle("Remove " + peer.name + "?")
                .setMessage("Its saved Wi-Fi details and last known data are deleted from this phone. "
                        + "The Bluetooth pairing stays.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Remove", (d, w) -> {
                    HotspotPeerStore.removePeer(this, peer.btAddress);
                    PeerSession.forget(this, peer.btAddress);
                    AutoHotspotWidgetProvider.updateAllWidgets(this);
                    refresh();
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
        if (isFinishing() || isDestroyed()) return;
        if (!granted(Manifest.permission.BLUETOOTH_CONNECT)) {
            addPending = true;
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
            list.addView(sheetNote(others.isEmpty()
                    ? "Nothing is paired yet. Pair your other phone in Bluetooth settings first."
                    : "No paired phones found. If yours is listed as another device, pick it below."),
                    kit.fullWidth(0));
        }
        if (!others.isEmpty()) {
            LinearLayout otherList = kit.column();
            for (BluetoothDevice d : others) {
                otherList.addView(deviceRow(sheet, d, R.drawable.ic_bluetooth), kit.fullWidth(0));
            }
            list.addView(disclosure("Other Bluetooth devices", 20, phones.isEmpty(), otherList,
                    isOpen -> {}), kit.fullWidth(0));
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
            refresh();
            pollPeers();
            showFeedback((adding ? "Added " : "Saved ") + newName, false);
            return true;
        });
        submitOnDone(dialog, password, false);
    }

    // ── This phone ──

    private View buildSenderSection() {
        LinearLayout section = kit.column();
        section.addView(buildHostPanel(), kit.fullWidth(0));
        planCard = kit.card();
        section.addView(planCard, kit.fullWidth(12));
        return section;
    }

    private View buildHostPanel() {
        hostPanel = kit.column();
        hostPanel.setClipToOutline(true);
        LinearLayout row = kit.row();
        row.setMinimumHeight(kit.dp(72));
        int pad = kit.cardPadDp();
        row.setPadding(kit.dp(pad), kit.dp(10), kit.dp(pad), kit.dp(10));
        LinearLayout copy = kit.column();
        LinearLayout title = kit.row();
        hostDot = new LiveDotView(this);
        LinearLayout.LayoutParams dotLp = kit.wrap(0);
        dotLp.setMarginStart(-kit.dp(4)); // The dot is centred in a 16dp box; align it to the card.
        title.addView(hostDot, dotLp);
        title.addView(kit.text("Remote wake", 17f, R.color.on_surface, UiKit.SEMIBOLD),
                kit.weighted(1f, 4));
        copy.addView(title, kit.fullWidth(0));
        hostStatus = kit.body("", R.color.on_surface_variant);
        hostStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        copy.addView(hostStatus, kit.fullWidth(2));
        row.addView(copy, kit.weighted(1f, 0));

        hostSwitch = kit.rowSwitch(row);
        hostSwitch.setOnCheckedChangeListener((b, checked) -> {
            if (bindingHost) return;
            UiKit.toggle(b, checked);
            setHostEnabled(checked);
        });
        hostPanel.addView(row, kit.fullWidth(0));

        hostFix = kit.button("Fix", UiKit.Style.WARNING, v -> {
            if (hostState() == HostState.BLUETOOTH_OFF) openBluetoothSettings();
            else requestMissingPermissions();
        });
        LinearLayout.LayoutParams fixLp = kit.fullWidth(0);
        fixLp.setMargins(kit.dp(pad), 0, kit.dp(pad), kit.dp(pad));
        hostPanel.addView(hostFix, fixLp);
        return hostPanel;
    }

    private HostState hostState() {
        if (!HotspotPeerStore.isHostEnabled(this)) return HostState.OFF;
        if (blockedByPermission()) return HostState.PERMISSION_NEEDED;
        return isBluetoothOn() ? HostState.READY : HostState.BLUETOOTH_OFF;
    }

    private void setHostEnabled(boolean enabled) {
        HotspotPeerStore.setHostEnabled(this, enabled);
        if (enabled) {
            startHostServiceIfAllowed();
            requestMissingPermissions();
        } else {
            stopHostServiceIfUnused();
        }
        refresh();
    }

    private void refreshHost() {
        if (hostPanel == null) return;
        HostState state = hostState();
        bindingHost = true;
        hostSwitch.setChecked(state != HostState.OFF);
        bindingHost = false;

        boolean fault = state == HostState.BLUETOOTH_OFF || state == HostState.PERMISSION_NEEDED;
        String text = state == HostState.READY ? "Ready for your paired phones"
                : state == HostState.OFF ? "Off. Paired phones can't wake this hotspot."
                : state == HostState.BLUETOOTH_OFF ? "Bluetooth is off" : "Permission needed";
        hostPanel.setBackground(fault ? kit.shape(R.color.warning_container, kit.cardRadius())
                : kit.cardShape(R.color.surface_card, kit.cardRadius()));
        hostDot.setState(state == HostState.READY ? LiveDotView.State.LIVE : LiveDotView.State.CACHED);
        if (!TextUtils.equals(hostStatus.getText(), text)) hostStatus.setText(text);
        hostStatus.setTextColor(kit.c(fault ? R.color.warning : R.color.on_surface_variant));
        // In Both mode the slot at the top of the screen already offers the same fix.
        hostFix.setVisibility(fault && !isReceiver() ? View.VISIBLE : View.GONE);
        String fixLabel = state == HostState.BLUETOOTH_OFF ? "Turn on Bluetooth"
                : promptBlocked() ? "Open settings" : "Allow";
        hostFix.setText(fixLabel);
        hostFix.setContentDescription(fixLabel + ": " + text);
    }

    // ── Mobile data ──

    private void refreshPlan() {
        if (planCard == null) return;
        DataPlanTracker.PlanConfig cfg = DataPlanTracker.loadConfig(this);
        if (!cfg.enabled || cfg.totalGb <= 0.0) {
            if (!"setup".equals(planShape)) buildPlanSetup();
            planShape = "setup";
            // Until setup is over, the card at the top gets to this step by itself.
            planCard.setVisibility(UiPrefs.isSetupDone(this) ? View.VISIBLE : View.GONE);
            return;
        }
        planCard.setVisibility(View.VISIBLE);
        HotspotProtocol.HostStatus status = DataPlanTracker.buildLiveStatus(this, "");
        // Rebuild only when the card's structure changes, so the gauge can animate between values.
        String shape = status.usageAccessGranted ? "live" : usageRequested ? "blocked" : "no-access";
        if (!shape.equals(planShape)) buildPlanHero(status.usageAccessGranted);
        planShape = shape;
        planBinder.accept(status);
    }

    private void buildPlanSetup() {
        planCard.removeAllViews();
        int pad = kit.dp(kit.cardPadDp());
        planCard.setPadding(pad, pad, pad, pad);
        planCard.addView(kit.text("Mobile data", 17f, R.color.on_surface, UiKit.SEMIBOLD), kit.fullWidth(0));
        planCard.addView(kit.body("Track the GB left on this SIM and show it on your other phones.",
                R.color.on_surface_variant), kit.fullWidth(4));
        planCard.addView(kit.button("Set up data plan", UiKit.Style.TONAL,
                v -> PlanDialogs.showEdit(this, this::refresh)), kit.fullWidth(14));
    }

    private void showPlanMenu(View anchor) {
        PopupMenu menu = new PopupMenu(this, anchor, Gravity.END);
        menu.setForceShowIcon(true);
        addMenuItem(menu, "Sync GB left…", R.drawable.ic_refresh, R.color.on_surface_variant,
                () -> PlanDialogs.showSync(this, this::refresh));
        addMenuItem(menu, "Edit plan…", R.drawable.ic_edit, R.color.on_surface_variant,
                () -> PlanDialogs.showEdit(this, this::refresh));
        menu.show();
    }

    private void buildPlanHero(boolean usageOk) {
        planCard.removeAllViews();
        int padDp = kit.cardPadDp();
        planCard.setPadding(kit.dp(padDp), kit.dp(4), kit.dp(padDp), kit.dp(padDp));

        LinearLayout header = kit.row();
        header.addView(kit.text("Mobile data", 17f, R.color.on_surface, UiKit.SEMIBOLD),
                kit.weighted(1f, 0));
        LinearLayout.LayoutParams moreLp = kit.square(48, 0);
        moreLp.setMarginEnd(-kit.dp(12));
        header.addView(kit.iconButton(R.drawable.ic_more_vert, "Mobile data options",
                this::showPlanMenu), moreLp);
        planCard.setClipToPadding(false);
        header.setClipToPadding(false);
        planCard.addView(header, kit.fullWidth(0));

        LinearLayout numbers = kit.column();
        TextView hero = kit.hero(kit.largeText ? 38f : kit.compact ? 42f : 56f, -0.03f);
        TextView of = kit.number("", kit.compact ? 14f : 16f, R.color.on_surface_variant, UiKit.MEDIUM);
        of.setMaxLines(2);
        of.setEllipsize(TextUtils.TruncateAt.END);
        if (kit.largeText) {
            numbers.addView(hero, kit.fullWidth(0));
            numbers.addView(of, kit.fullWidth(2));
        } else {
            LinearLayout heroRow = kit.baselineRow();
            heroRow.addView(hero, kit.wrap(0));
            heroRow.addView(of, kit.weighted(1f, 8));
            numbers.addView(heroRow, kit.fullWidth(0));
        }
        DataGaugeView gauge = new DataGaugeView(this, kit.dp(12));
        numbers.addView(gauge, kit.fullWidth(12));

        TextView days = kit.number("", 14f, R.color.on_surface, UiKit.SEMIBOLD);
        TextView renews = kit.number("", 14f, R.color.on_surface_variant, UiKit.REGULAR);
        LinearLayout cycle = kit.largeText ? kit.column() : kit.row();
        cycle.addView(days, kit.largeText ? kit.fullWidth(0) : kit.weighted(1f, 0));
        cycle.addView(renews, kit.largeText ? kit.fullWidth(2) : kit.wrap(8));
        numbers.addView(cycle, kit.fullWidth(10));
        TextView pace = kit.number("", 14f, R.color.on_surface_variant, UiKit.REGULAR);
        pace.setVisibility(View.GONE);
        numbers.addView(pace, kit.fullWidth(4));

        LinearLayout burn = kit.column();
        burn.setVisibility(View.GONE);
        DailyBurnChartView chart = new DailyBurnChartView(this);
        burn.addView(chart, kit.fullWidth(0));
        TextView caption = kit.number("", 13f, R.color.on_surface_variant, UiKit.REGULAR);
        burn.addView(caption, kit.fullWidth(6));

        // In Both mode a wide screen gives this card only half its width; avoid splitting at 2x text.
        boolean split = kit.widthDp >= PLAN_SPLIT_WIDTH_DP && !(isReceiver() && kit.wide)
                && !kit.largeText;
        if (split) {
            LinearLayout columns = kit.row();
            columns.setBaselineAligned(false);
            columns.addView(numbers, kit.weighted(1f, 0));
            columns.addView(burn, kit.weighted(1f, 24));
            planCard.addView(columns, kit.fullWidth(0));
        } else {
            planCard.addView(numbers, kit.fullWidth(0));
            planCard.addView(burn, kit.fullWidth(16));
        }
        if (!usageOk) planCard.addView(buildUsageAccessBanner(), kit.fullWidth(12));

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
                    : (atRenewal ? "GB at renewal · " : "GB at last sync · ")
                            + PeerUiModel.ago(now - snapshot.effectiveAnchorTimeMs));
            gauge.setData(s.remainingFraction(), kit.c(PeerCardView.gaugeColor(tone)),
                    PeerUiModel.gaugeDescription(s.remainingGb, s.totalGb));
            gauge.setPaceMarker(usageOk ? s.daysLeft / (float) s.cycleDays : -1f);
            days.setText(s.daysLeft == 1 ? "1 day left" : s.daysLeft + " days left");
            renews.setText(getString(R.string.renews_on, DateUtils.formatDateTime(
                    this, snapshot.nextRenewalMs, DateUtils.FORMAT_SHOW_DATE
                            | DateUtils.FORMAT_ABBREV_MONTH | DateUtils.FORMAT_NO_YEAR)));
            if (!usageOk) return;
            int burnGen = ++dailyBurnGeneration;
            Context app = getApplicationContext();
            DAILY_BURN_EXECUTOR.execute(() -> {
                DailyBurnStore.BurnSummary week =
                        DailyBurnStore.queryLast7Days(app, s.remainingGb, s.daysLeft, now);
                handler.post(() -> {
                    if (isDestroyed() || burnGen != dailyBurnGeneration) return;
                    boolean known = !week.days.isEmpty();
                    if (known) {
                        chart.setData(week);
                        caption.setText(DailyBurnStore.formatCaption(week));
                    }
                    burn.setVisibility(known ? View.VISIBLE : View.GONE);
                    UiKit.setTextOrGone(pace, s.daysLeft > 0
                            ? "Daily budget " + PeerUiModel.formatGb(s.remainingGb / s.daysLeft)
                            + " GB/day until renewal" : "");
                });
            });
        };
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
            banner.addView(kit.button("Open App info", UiKit.Style.NEUTRAL, v -> openAppInfo()),
                    kit.fullWidth(10));
        }
        return banner;
    }
}
