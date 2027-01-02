// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.appwidget.AppWidgetManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.text.format.DateUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.TextInputLayout;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Everything set once and left alone, grouped by what the role uses, plus the Routine guide. */
public final class SettingsActivity extends KitActivity {
    static final String EXTRA_PAGE = "io.github.brunoalumn.autohotspot.extra.PAGE";
    static final String PAGE_ROUTINE = "routine";

    private static final String MAC_COMPANION_URL =
            "https://github.com/" + AppUpdater.REPO + "/tree/main/mac-companion";
    private static final int MAX_WIDTH_DP = 560;
    private static final int[] BATTERY_LIMITS = {10, 15, 20, 30};
    private static final double[] DATA_LIMITS_GB = {0.5, 1.0, 2.0, 5.0};
    private static final int[] CHARGE_TARGETS = {80, 85, 90, 100};
    private static final int[] LOW_LEVELS = {10, 15, 20, 30};
    private static final long COPY_CONFIRM_MS = 1500L;

    private static final String STATE_OFF_KEYWORD_OPEN = "off_keyword_open";
    private static final String STATE_AWAITING_VERIFY = "awaiting_verify";
    private static final String STATE_TEST_FAILED = "test_failed";
    private static final String STATE_ACCESS_OPEN = "access_open";

    private boolean routinePage;
    private boolean offKeywordOpen;
    private boolean awaitingVerify;
    private boolean testFailed;
    private boolean accessOpen;

    private LinearLayout tileSlot;
    private Boolean tileShown;
    private LinearLayout widgetSlot;
    private Boolean widgetShown;
    private UiKit.Row routineRow;
    private UiKit.Row planRow;
    private UiKit.Row vodafoneRow;
    private UiKit.Row otpRow;
    private UiKit.Row relayRow;
    private UiKit.Row quickRow;
    private UiKit.Row wifiRow;
    private UiKit.Row testRow;
    private UiKit.Row activityRow;
    private AlertDialog shareQuestion;
    private boolean activityLogSubscribed;
    private UiKit.Row tileModeRow;
    private UiKit.Row batteryLimitRow;
    private UiKit.Row dataLimitRow;
    private UiKit.Row chargeTargetRow;
    private UiKit.Row lowBatteryRow;
    private UiKit.Row updateRow;
    private LinearLayout accessSlot;
    private String accessKey;
    private LinearLayout routineResult;

    // ── Lifecycle ──

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        routinePage = PAGE_ROUTINE.equals(getIntent().getStringExtra(EXTRA_PAGE));
        if (state != null) {
            offKeywordOpen = state.getBoolean(STATE_OFF_KEYWORD_OPEN);
            awaitingVerify = state.getBoolean(STATE_AWAITING_VERIFY);
            testFailed = state.getBoolean(STATE_TEST_FAILED);
            accessOpen = state.getBoolean(STATE_ACCESS_OPEN);
        }
        mount();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle out) {
        super.onSaveInstanceState(out);
        out.putBoolean(STATE_OFF_KEYWORD_OPEN, offKeywordOpen);
        out.putBoolean(STATE_AWAITING_VERIFY, awaitingVerify);
        out.putBoolean(STATE_TEST_FAILED, testFailed);
        out.putBoolean(STATE_ACCESS_OPEN, accessOpen);
    }

    // ── Page ──

    @Override
    void mount() {
        newKit();
        tileSlot = null;
        tileShown = null;
        tileModeRow = null;
        widgetSlot = null;
        widgetShown = null;
        routineRow = null;
        planRow = null;
        vodafoneRow = null;
        batteryLimitRow = null;
        dataLimitRow = null;
        chargeTargetRow = null;
        lowBatteryRow = null;
        otpRow = null;
        relayRow = null;
        quickRow = null;
        wifiRow = null;
        testRow = null;
        activityRow = null;
        updateRow = null;
        accessSlot = null;
        accessKey = null;
        routineResult = null;

        String title = routinePage
                ? (hasRoutines() ? "Samsung Routine" : "Hotspot automation") : "Settings";
        setTitle(title); // Spoken when the screen opens.
        LinearLayout bar = topBar(true, false);
        bar.addView(kit.iconButton(R.drawable.ic_back, "Back", v -> finish()), kit.square(48, 0));
        bar.addView(barTitle(title), kit.weighted(1f, 4));
        LinearLayout body = kit.column();
        if (routinePage) buildRoutinePage(body);
        else buildGroups(body);
        setPage(bar, body, MAX_WIDTH_DP, null);
        refresh();
    }

    private void addGroup(LinearLayout body, String title, View... rows) {
        body.addView(kit.settingsGroup(title, rows),
                kit.fullWidth(body.getChildCount() == 0 ? 8 : 24));
    }

    private void buildGroups(LinearLayout body) {
        boolean receiver = isReceiver();
        boolean sender = isSender();

        addGroup(body, "This phone", kit.valueRow("Use this phone as", null,
                HotspotPeerStore.ROLE_UNSET.equals(role()) ? "Not set" : roleName(role()),
                this::showRoleSheet).root);
        if (receiver) {
            addGroup(body, "Phones", kit.actionRow("Add a phone", null,
                    R.drawable.ic_chevron_right, this::addPhone).root);
            addGroup(body, "Connecting", connectingRows());
        }
        if (sender) {
            routineRow = kit.valueRow(hasRoutines() ? "Samsung Routine" : "Hotspot automation",
                    "Switches the hotspot on when a wake arrives",
                    "", this::openRoutinePage);
            addGroup(body, "Sharing", routineRow.root);

            planRow = kit.valueRow("Data plan", null, "",
                    () -> PlanDialogs.showEdit(this, this::refresh));
            vodafoneRow = kit.switchRow("Update from Vodafone texts", null, false, this::setVodafoneSync);
            addGroup(body, "Mobile data", planRow.root, vodafoneRow.root);
        }
        addGroup(body, "Limits", batteryLimitRow(), dataLimitRow());
        if (receiver) addGroup(body, "Battery alerts", batteryAlertRows());

        otpRow = kit.switchRow(receiver && sender ? "Share login codes"
                : sender ? "Send login codes" : "Receive login codes", null, false, this::setOtp);
        relayRow = kit.switchRow("Share calls & texts", null, false, this::setRelay);
        quickRow = kit.valueRow("Quick replies",
                "Decline another phone's call with a text in one tap", "",
                this::showQuickReplies);
        wifiRow = kit.actionRow("Wi-Fi / Tailscale link", null, R.drawable.ic_chevron_right,
                this::showWifiSheet);
        testRow = kit.actionRow("Send test alert", null, R.drawable.ic_chevron_right,
                this::showTestSheet);
        activityRow = kit.valueRow("Recent activity", "Which link each call, text and code took",
                "", this::showActivitySheet);
        addGroup(body, "Calls & texts", otpRow.root, relayRow.root, quickRow.root, wifiRow.root,
                testRow.root, activityRow.root);

        accessSlot = kit.column();
        addGroup(body, "Access", accessSlot);

        updateRow = kit.actionRow("Check for updates", null, 0, this::onUpdateTapped);
        addGroup(body, "About", updateRow.root,
                kit.actionRow("Mac companion", "See and wake your phones from a Mac's menu bar",
                        R.drawable.ic_chevron_right, () -> open(new Intent(Intent.ACTION_VIEW,
                                Uri.parse(MAC_COMPANION_URL)))).root,
                kit.valueRow("Version", null, AppUpdater.installedVersionName(this), null).root);
    }

    @Override
    void refresh() {
        if (routinePage || accessSlot == null) return;
        if (tileSlot != null) refreshTile();
        if (tileModeRow != null) {
            tileModeRow.setValue(TileActionMode.isInstantSmartWake(this)
                    ? "Connect best phone" : "Choose a phone");
        }
        if (widgetSlot != null) refreshWidget();
        if (routineRow != null) {
            routineRow.setValue(UiPrefs.isRoutineVerified(this) ? "Working" : "Set up");
        }
        if (planRow != null) {
            DataPlanTracker.PlanConfig plan = DataPlanTracker.loadConfig(this);
            boolean tracked = plan.enabled && plan.totalGb > 0.0;
            planRow.setValue(tracked ? PeerUiModel.trimZero(plan.totalGb) + " GB · "
                    + plan.cycleDays + (plan.cycleDays == 1 ? " day" : " days") : "Set up");
            refreshVodafone(tracked);
        }
        if (batteryLimitRow != null) batteryLimitRow.setValue(batteryLimitValue());
        if (dataLimitRow != null) dataLimitRow.setValue(dataLimitValue());
        if (chargeTargetRow != null) {
            chargeTargetRow.setValue(BatteryAlertManager.getChargeTargetPct(this) + "%");
        }
        if (lowBatteryRow != null) {
            lowBatteryRow.setValue(BatteryAlertManager.getLowBatteryPct(this) + "%");
        }
        refreshOtp();
        refreshRelay();
        quickRow.setValue(QuickReplies.summary(QuickReplies.load(this)));
        refreshWifi();
        testRow.setSubtitle(CallRelayManager.isRelayEnabled(this)
                ? "Hear the sound and try the buttons without a real call"
                : "Preview an alert. Turn on Share calls & texts to send one.");
        activityRow.setValue(RelayLog.summary(RelayLog.shared().size()));
        refreshAccess();
        refreshUpdate();
        askToShare();
    }

    // ── Phones and connecting ──

    private void addPhone() {
        startActivity(new Intent(this, MainActivity.class)
                .putExtra(MainActivity.EXTRA_ADD_PHONE, true)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
    }

    private View[] connectingRows() {
        List<View> rows = new ArrayList<>();
        rows.add(kit.switchRow("Turn off hotspot on other Wi-Fi",
                "When this phone joins another Wi-Fi, the phone you woke stops sharing",
                AutoOffController.isAutoOffEnabled(this), on -> {
                    AutoOffController.setAutoOffEnabled(this, on);
                    if (!on) AutoOffController.stopMonitoring();
                }).root);

        List<String> modes = List.of("Choose a phone", "Connect best phone");
        tileModeRow = kit.valueRow("When you tap the tile", null,
                modes.get(TileActionMode.isInstantSmartWake(this) ? 1 : 0),
                () -> showPicker("When you tap the tile", null, modes,
                        TileActionMode.isInstantSmartWake(this) ? 1 : 0, i -> {
                            TileActionMode.setMode(this, i == 1
                                    ? TileActionMode.MODE_SMART_WAKE : TileActionMode.MODE_PICKER);
                            refresh();
                        }));
        rows.add(tileModeRow.root);

        tileSlot = kit.column();
        rows.add(tileSlot);

        AppWidgetManager widgets = AppWidgetManager.getInstance(this);
        if (widgets != null && widgets.isRequestPinAppWidgetSupported()) {
            widgetSlot = kit.column();
            rows.add(widgetSlot);
        }
        return rows.toArray(new View[0]);
    }

    private void refreshTile() {
        boolean added = UiPrefs.isQsTileAdded(this);
        if (tileShown != null && tileShown == added) return;
        tileShown = added;
        tileSlot.removeAllViews();
        tileSlot.addView(kit.statusRow("Quick Settings tile", null, added, "Added", "Add",
                UiKit.Style.TONAL, this::requestAddTile).root, kit.fullWidth(0));
    }

    private void refreshWidget() {
        AppWidgetManager widgets = AppWidgetManager.getInstance(this);
        if (widgets == null) return;
        int[] ids = widgets.getAppWidgetIds(
                new ComponentName(this, AutoHotspotWidgetProvider.class));
        boolean placed = ids != null && ids.length > 0;
        if (widgetShown != null && widgetShown == placed) return;
        widgetShown = placed;
        widgetSlot.removeAllViews();
        widgetSlot.addView(kit.statusRow("Home screen widget",
                placed ? "Placed on your home screen" : null, placed, "Added", "Add",
                UiKit.Style.TONAL, () -> widgets.requestPinAppWidget(
                        new ComponentName(this, AutoHotspotWidgetProvider.class), null, null))
                .root, kit.fullWidth(0));
    }

    // ── Sharing and mobile data ──

    private void setVodafoneSync(boolean on) {
        if (on && !granted(android.Manifest.permission.RECEIVE_SMS)) {
            requestSms(REQ_SMS_VODAFONE);
        } else {
            VodafoneSmsReceiver.setSmsSyncEnabled(this, on);
        }
        refresh();
    }

    private void refreshVodafone(boolean tracked) {
        boolean on = VodafoneSmsReceiver.isSmsSyncEnabled(this);
        boolean allowed = granted(android.Manifest.permission.RECEIVE_SMS);
        String last = VodafoneSmsReceiver.getLastSyncSummary(this);
        vodafoneRow.setChecked(on && allowed);
        vodafoneRow.setSubtitle(on && !allowed ? "SMS permission needed"
                : !on ? "Keeps GB left and the renewal date current"
                : !tracked ? "Set up a data plan first"
                : last.isEmpty() ? "Waiting for the next Vodafone text" : last);
    }

    // ── Limits ──

    private String limitSubtitle(String what) {
        return !isSender() ? "Suggests another phone when the one in use has less " + what
                : !isReceiver() ? "Refuses Remote wake when this phone has less " + what
                : "Refuses Remote wake, or suggests another phone, with less " + what;
    }

    private View batteryLimitRow() {
        String subtitle = limitSubtitle("battery") + ", unless it's charging";
        batteryLimitRow = kit.valueRow("Battery limit", subtitle, batteryLimitValue(), () -> {
            int saved = HostGuardrailManager.getMinBatteryPct(this);
            boolean enabled = HostGuardrailManager.isBatteryGuardEnabled(this);
            List<Integer> levels = withSaved(BATTERY_LIMITS, saved);
            List<String> labels = percentLabels(levels);
            labels.add(0, "Off");
            showPicker("Battery limit", subtitle + ".", labels,
                    enabled ? levels.indexOf(saved) + 1 : 0, i -> {
                        // Off keeps the level, so turning the limit back on can offer it again.
                        HostGuardrailManager.setBatteryGuard(this, i > 0,
                                i > 0 ? levels.get(i - 1) : saved);
                        refresh();
                    });
        });
        return batteryLimitRow.root;
    }

    private String batteryLimitValue() {
        return HostGuardrailManager.isBatteryGuardEnabled(this)
                ? HostGuardrailManager.getMinBatteryPct(this) + "%" : "Off";
    }

    private View dataLimitRow() {
        String subtitle = limitSubtitle("data");
        dataLimitRow = kit.valueRow("Data limit", subtitle, dataLimitValue(), () -> {
            double saved = HostGuardrailManager.getMinRemainingGb(this);
            boolean enabled = HostGuardrailManager.isDataGuardEnabled(this);
            List<Double> levels = new ArrayList<>();
            for (double gb : DATA_LIMITS_GB) levels.add(gb);
            if (!levels.contains(saved)) {
                levels.add(saved);
                levels.sort(null);
            }
            List<String> labels = new ArrayList<>();
            labels.add("Off");
            for (double gb : levels) labels.add(PeerUiModel.trimZero(gb) + " GB");
            showPicker("Data limit", subtitle + ".", labels,
                    enabled ? levels.indexOf(saved) + 1 : 0, i -> {
                        HostGuardrailManager.setDataGuard(this, i > 0,
                                i > 0 ? levels.get(i - 1) : saved);
                        refresh();
                    });
        });
        return dataLimitRow.root;
    }

    private String dataLimitValue() {
        return HostGuardrailManager.isDataGuardEnabled(this)
                ? PeerUiModel.trimZero(HostGuardrailManager.getMinRemainingGb(this)) + " GB" : "Off";
    }

    /** The choices, plus the current value if an earlier version saved a different one. */
    private static List<Integer> withSaved(int[] choices, int saved) {
        List<Integer> out = new ArrayList<>();
        for (int c : choices) out.add(c);
        if (!out.contains(saved)) {
            out.add(saved);
            out.sort(null);
        }
        return out;
    }

    private static List<String> percentLabels(List<Integer> levels) {
        List<String> out = new ArrayList<>();
        for (int level : levels) out.add(level + "%");
        return out;
    }

    // ── Battery alerts ──

    private View batteryAlertRows() {
        LinearLayout rows = kit.column();
        LinearLayout levels = kit.column();
        boolean enabled = BatteryAlertManager.isAlertsEnabled(this);
        rows.addView(kit.switchRow("Alert me about my phones' batteries", null, enabled, on -> {
            BatteryAlertManager.setAlertsEnabled(this, on);
            kit.setShown(levels, on, on);
        }).root, kit.fullWidth(0));
        rows.addView(levels, kit.fullWidth(0));
        levels.setVisibility(enabled ? View.VISIBLE : View.GONE);

        chargeTargetRow = kit.valueRow("When charged to", null,
                BatteryAlertManager.getChargeTargetPct(this) + "%", () -> {
                    int saved = BatteryAlertManager.getChargeTargetPct(this);
                    List<Integer> choices = withSaved(CHARGE_TARGETS, saved);
                    showPicker("When charged to", null, percentLabels(choices),
                            choices.indexOf(saved), i -> {
                                BatteryAlertManager.setChargeTargetPct(this, choices.get(i));
                                refresh();
                            });
                });
        lowBatteryRow = kit.valueRow("When it drops below", null,
                BatteryAlertManager.getLowBatteryPct(this) + "%", () -> {
                    int saved = BatteryAlertManager.getLowBatteryPct(this);
                    List<Integer> choices = withSaved(LOW_LEVELS, saved);
                    showPicker("When it drops below", null, percentLabels(choices),
                            choices.indexOf(saved), i -> {
                                BatteryAlertManager.setLowBatteryPct(this, choices.get(i));
                                refresh();
                            });
                });
        for (UiKit.Row row : new UiKit.Row[] {chargeTargetRow, lowBatteryRow}) {
            levels.addView(kit.hairline(), kit.insetHairlineLp());
            levels.addView(row.root, kit.fullWidth(0));
        }
        return rows;
    }

    // ── Calls and texts ──

    private void setOtp(boolean on) {
        boolean needsSms = on && isSender() && !granted(android.Manifest.permission.RECEIVE_SMS);
        // A phone that only sends can do nothing without SMS, so wait for the answer.
        if (!needsSms || isReceiver()) applyOtp(on, !needsSms);
        if (needsSms) requestSms(REQ_SMS_OTP);
        refresh();
    }

    private void applyOtp(boolean on, boolean askForRest) {
        OtpForwarder.setOtpForwardEnabled(this, on);
        if (on) {
            startHostServiceIfAllowed();
            // Android shows one permission request at a time; the SMS one goes first.
            if (askForRest && !missingPermissions().isEmpty()) requestMissingPermissions();
        } else {
            updateHostService();
        }
    }

    /** Stops it, or starts it again so its notification says what is still on. */
    private void updateHostService() {
        stopHostServiceIfUnused();
        startHostServiceIfAllowed();
    }

    @Override
    void onSmsPermission(int requestCode, boolean ok) {
        if (requestCode == REQ_SMS_VODAFONE) {
            VodafoneSmsReceiver.setSmsSyncEnabled(this, ok);
        } else {
            // In Both mode codes can still arrive from the other phones without it.
            applyOtp(ok || isReceiver(), true);
        }
        if (!ok) showFeedback("SMS permission needed to read incoming texts.", true);
    }

    private void refreshOtp() {
        boolean on = OtpForwarder.isOtpForwardEnabled(this);
        boolean smsMissing = isSender() && !granted(android.Manifest.permission.RECEIVE_SMS);
        otpRow.setChecked(on && (isReceiver() || !smsMissing));
        otpRow.setSubtitle(on && smsMissing
                ? isReceiver() ? "Receiving only. Allow SMS to send codes too." : "SMS permission needed"
                : isReceiver() && isSender() ? "Codes texted to one of your phones show up on the others"
                : isSender() ? "Codes texted to this phone show up on your other phones"
                : "Codes texted to your other phones show up here");
    }

    private void setRelay(boolean on) {
        if (!on) {
            CallRelayManager.setRelayEnabled(this, false);
            updateHostService();
        } else if (!isSender() || !requestRelay()) {
            onRelayPermission();
        }
        refresh();
    }

    @Override
    void onRelayPermission() {
        // Showing the other phones' calls and texts takes none of these permissions.
        if (!isReceiver() && !canShareCalls() && !canShareTexts()) {
            showFeedback("Phone or SMS permission needed to share calls and texts.", true,
                    "Open settings", this::openAppInfo);
            return;
        }
        CallRelayManager.setRelayEnabled(this, true);
        startHostServiceIfAllowed();
        if (!missingPermissions().isEmpty()) requestMissingPermissions();
        syncPhones(null);
    }

    /** One phone at a time; answering refreshes the page, which asks about the next. */
    private void askToShare() {
        if (shareQuestion != null || isFinishing() || isDestroyed()) return;
        WifiPeerStore.Link link = RelayApproval.next(this);
        if (link == null) return;
        RelayApproval.cancel(this);
        String name = WifiPeerStore.displayName(this, link.mac, link.name);
        shareQuestion = new MaterialAlertDialogBuilder(this)
                .setTitle("Share with " + name + "?")
                .setMessage("It would see the calls, texts and login codes you share, and could "
                        + "answer calls and send texts from this phone. Only say yes to your own "
                        + "phones.")
                .setNegativeButton("Don't share", (d, w) ->
                        WifiPeerStore.setRelayAllowed(this, link.mac, false))
                .setPositiveButton("Share", (d, w) ->
                        WifiPeerStore.setRelayAllowed(this, link.mac, true))
                .setCancelable(false)
                .create();
        shareQuestion.setOnDismissListener(d -> {
            shareQuestion = null;
            if (!isDestroyed()) refresh();
        });
        shareQuestion.show();
    }

    @Override
    protected void onDestroy() {
        if (activityLogSubscribed) {
            activityLogSubscribed = false;
            RelayLog.shared().setListener(null);
        }
        if (shareQuestion != null) {
            // Asked again when the page is back.
            shareQuestion.setOnDismissListener(null);
            shareQuestion.dismiss();
        }
        super.onDestroy();
    }

    private boolean canShareCalls() {
        return allGranted(android.Manifest.permission.READ_PHONE_STATE);
    }

    private boolean canShareTexts() {
        return allGranted(android.Manifest.permission.RECEIVE_SMS);
    }

    private void refreshRelay() {
        boolean on = CallRelayManager.isRelayEnabled(this);
        boolean calls = canShareCalls();
        boolean texts = canShareTexts();
        relayRow.setChecked(on); // It is on even when Android took a permission away.
        relayRow.setSubtitle(on && isSender() && !(calls && texts)
                ? calls ? "Sharing calls only. Allow SMS to share texts too."
                : texts ? "Sharing texts only. Allow phone calls to share them too."
                : isReceiver() ? "Receiving only. Allow phone calls and SMS to share this phone's."
                : "Phone and SMS permission needed"
                : isReceiver() && isSender() ? "Answer calls and reply to texts from any of your phones"
                : isSender() ? "Answer this phone's calls and texts from your other phones"
                : "Answer your other phones' calls and texts here");
    }

    // ── Quick replies ──

    private void showQuickReplies() {
        BottomSheetDialog sheet = new BottomSheetDialog(this);
        LinearLayout list = sheetList("Quick replies");
        list.addView(sheetNote("Shown below a call that rings on another of your phones. One tap "
                + "declines the call and sends the text from that phone. Android shows as many as "
                + "fit, starting from the top."), kit.fullWidth(0));
        LinearLayout rows = kit.column();
        list.addView(rows, kit.fullWidth(4));
        fillQuickReplies(rows);
        showSheet(sheet, list);
    }

    private void fillQuickReplies(LinearLayout rows) {
        rows.removeAllViews();
        List<String> replies = QuickReplies.load(this);
        for (int i = 0; i < replies.size(); i++) {
            int index = i;
            View row = sheetRow(0, replies.get(i), null, R.drawable.ic_edit, 56,
                    () -> editQuickReply(rows, index));
            row.setContentDescription("Edit reply: " + replies.get(i));
            rows.addView(row, kit.fullWidth(0));
        }
        if (replies.isEmpty()) {
            rows.addView(sheetNote("None. You can still type a text when a call comes in."),
                    kit.fullWidth(0));
        }
        LinearLayout foot = kit.column();
        foot.setPadding(kit.dp(20), kit.dp(8), kit.dp(20), 0);
        if (replies.size() < QuickReplies.MAX_COUNT) {
            foot.addView(kit.button("Add a reply", UiKit.Style.TONAL,
                    v -> editQuickReply(rows, -1)), kit.fullWidth(0));
        } else {
            foot.addView(kit.body("That's as many as fit. Remove one to add another.",
                    R.color.on_surface_variant), kit.fullWidth(0));
        }
        if (!QuickReplies.isDefault(this)) {
            foot.addView(kit.button("Reset to defaults", UiKit.Style.TEXT, v -> {
                QuickReplies.reset(this);
                fillQuickReplies(rows);
                refresh();
            }), kit.fullWidth(4));
        }
        rows.addView(foot, kit.fullWidth(0));
    }

    /** {@code index} is the reply to change, or -1 for a new one. */
    private void editQuickReply(LinearLayout rows, int index) {
        List<String> replies = QuickReplies.load(this);
        int editing = index >= 0 && index < replies.size() ? index : -1;
        LinearLayout form = dialogForm();
        TextInputLayout field = textField("Reply", editing < 0 ? "" : replies.get(editing),
                "Short replies fit on a button");
        field.setCounterEnabled(true);
        field.setCounterMaxLength(QuickReplies.MAX_LENGTH);
        field.getEditText().setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        form.addView(field, kit.fullWidth(0));
        MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(this)
                .setTitle(editing < 0 ? "New quick reply" : "Edit quick reply")
                .setView(scrolling(form))
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save", null);
        if (editing >= 0) {
            builder.setNeutralButton("Remove", (d, w) -> {
                QuickReplies.save(this, QuickReplies.without(replies, editing));
                fillQuickReplies(rows);
                refresh();
            });
        }
        AlertDialog dialog = builder.create();
        showValidated(dialog, () -> {
            String typed = fieldText(field);
            field.setError(QuickReplies.error(typed, replies, editing));
            if (focusFirstError(field)) return false;
            QuickReplies.save(this, QuickReplies.with(replies, typed, editing));
            fillQuickReplies(rows);
            refresh();
            return true;
        });
        submitOnDone(dialog, field, true);
    }

    // ── Wi-Fi / Tailscale link ──

    /** Phones added here plus phones that synced with this one, by address. */
    private Map<String, String> linkablePhones() {
        Map<String, String> phones = new LinkedHashMap<>();
        for (HotspotPeerStore.Peer peer : HotspotPeerStore.loadPeers(this)) {
            phones.put(peer.btAddress, peer.name);
        }
        for (WifiPeerStore.Link link : WifiPeerStore.loadLinks(this)) {
            phones.putIfAbsent(link.mac, WifiPeerStore.displayName(this, link.mac, link.name));
        }
        return phones;
    }

    private void refreshWifi() {
        int synced = 0;
        for (WifiPeerStore.Link link : WifiPeerStore.loadLinks(this)) if (link.isSynced()) synced++;
        wifiRow.setSubtitle(synced == 0 ? "Tap to sync over Bluetooth"
                : "Ready · " + synced + (synced == 1 ? " phone synced" : " phones synced"));
    }

    private void showWifiSheet() {
        BottomSheetDialog sheet = new BottomSheetDialog(this);
        LinearLayout list = sheetList("Wi-Fi / Tailscale link");
        list.addView(sheetNote("Your phones use this encrypted link when Bluetooth can't reach. "
                + "They set it up over Bluetooth, so sync once while they are close."), kit.fullWidth(0));
        LinearLayout rows = kit.column();
        list.addView(rows, kit.fullWidth(4));
        fillWifiRows(sheet, rows);

        LinearLayout foot = kit.column();
        foot.setPadding(kit.dp(20), kit.dp(8), kit.dp(20), 0);
        TextView result = kit.body("", R.color.on_surface_variant);
        result.setVisibility(View.GONE);
        result.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        MaterialButton sync = kit.button(getString(R.string.wifi_sync_bluetooth),
                UiKit.Style.TONAL, null);
        sync.setEnabled(!linkablePhones().isEmpty());
        sync.setOnClickListener(v -> {
            UiKit.tick(v);
            if (nearbyMissing()) {
                requestNearby();
                return;
            }
            if (!isBluetoothOn()) {
                result.setTextColor(kit.c(R.color.error));
                UiKit.setTextOrGone(result, "Turn on Bluetooth to sync your phones.");
                showFeedback("Turn on Bluetooth to sync your phones.", true, "Turn on",
                        this::openBluetoothSettings);
                return;
            }
            sync.setEnabled(false);
            sync.setText(R.string.wifi_syncing);
            result.setTextColor(kit.c(R.color.on_surface_variant));
            syncPhones(report -> {
                if (!sheet.isShowing()) return;
                sync.setEnabled(!linkablePhones().isEmpty());
                sync.setText(R.string.wifi_sync_bluetooth);
                result.setTextColor(kit.c(report.ok ? R.color.success : R.color.error));
                UiKit.setTextOrGone(result, report.text);
                fillWifiRows(sheet, rows);
            });
        });
        foot.addView(result, kit.fullWidth(0));
        foot.addView(sync, kit.fullWidth(8));
        list.addView(foot, kit.fullWidth(0));
        showSheet(sheet, list);
    }

    private void fillWifiRows(BottomSheetDialog sheet, LinearLayout rows) {
        rows.removeAllViews();
        Map<String, String> phones = linkablePhones();
        if (phones.isEmpty()) {
            rows.addView(sheetNote(isReceiver() ? "Add a phone first."
                    : "Open AutoHotspot on the phone you use as Receiver and refresh it next to "
                            + "this one. It shows up here."), kit.fullWidth(0));
            return;
        }
        for (Map.Entry<String, String> phone : phones.entrySet()) {
            String mac = phone.getKey();
            WifiPeerStore.Link link = WifiPeerStore.find(this, mac);
            View phoneRow = sheetRow(R.drawable.ic_phone, phone.getValue(), linkSummary(
                    link, WifiPeerStore.mayRelay(this, mac)),
                    R.drawable.ic_edit, 72, () -> {
                        sheet.dismiss();
                        showLinkEditor(mac, phone.getValue());
                    });
            phoneRow.setContentDescription("Edit link for " + phone.getValue() + ". "
                    + linkSummary(link, WifiPeerStore.mayRelay(this, mac)));
            rows.addView(phoneRow, kit.fullWidth(0));
            if (link != null && link.isSynced()) {
                rows.addView(linkTestRow(mac, phone.getValue()), kit.fullWidth(0));
            }
        }
        WifiPeerStore.Addresses own = WifiPeerStore.localAddresses();
        String here = addressText("", own.tailscaleIp, own.lanIp);
        rows.addView(sheetNote("This phone: " + (here.isEmpty() ? "no Wi-Fi or Tailscale" : here)),
                kit.fullWidth(8));
    }

    /**
     * Asks the phone a real question over Wi-Fi or Tailscale alone, and shows how long the answer
     * took or what stood in its way. Bluetooth would answer for a link that doesn't work.
     */
    private View linkTestRow(String mac, String name) {
        LinearLayout row = kit.largeText ? kit.column() : kit.row();
        // The button's label lines up with the phone's name above it.
        row.setPaddingRelative(kit.dp(46), 0, kit.dp(20), kit.dp(4));
        TextView result = kit.text("", 13f, R.color.on_surface_variant, UiKit.MEDIUM);
        result.setVisibility(View.GONE);
        result.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        MaterialButton test = kit.button("Test link", UiKit.Style.TEXT, null);
        test.setContentDescription("Test link to " + name);
        test.setOnClickListener(v -> {
            UiKit.tick(v);
            test.setEnabled(false);
            result.setTextColor(kit.c(R.color.on_surface_variant));
            UiKit.setTextOrGone(result, "Testing…");
            Context app = getApplicationContext();
            PeerRelayClient.execute(() -> {
                WifiLinkTest.Result found;
                try {
                    found = WifiLinkTest.run(app, mac);
                } catch (RuntimeException e) {
                    found = WifiLinkTest.judge(WifiPeerTransport.Probe.silent(null));
                }
                WifiLinkTest.Result shown = found;
                handler.post(() -> {
                    if (isDestroyed() || !test.isAttachedToWindow()) return;
                    test.setEnabled(true);
                    result.setTextColor(kit.c(shown.isReachable()
                            ? R.color.success : R.color.error));
                    UiKit.setTextOrGone(result, shown.text);
                });
            });
        });
        if (kit.largeText) {
            row.addView(test, kit.wrap(0));
            result.setPaddingRelative(kit.dp(14), 0, 0, kit.dp(8));
            row.addView(result, kit.fullWidth(0));
        } else {
            row.addView(test, kit.wrap(0));
            row.addView(result, kit.weighted(1f, 4));
        }
        return row;
    }

    static String linkSummary(WifiPeerStore.Link link, boolean shares) {
        if (link == null || !link.isSynced()) return "Not synced yet";
        String text = addressText(link.customHost, link.tailscaleIp, link.lanIp);
        if (text.isEmpty()) text = "Synced, but it had no Wi-Fi or Tailscale";
        return shares ? text : text + "\nCalls, texts and codes are off";
    }

    static String addressText(String custom, String tailscale, String lan) {
        List<String> parts = new ArrayList<>();
        if (!custom.isEmpty()) parts.add(custom);
        if (!tailscale.isEmpty()) parts.add("Tailscale " + tailscale);
        if (!lan.isEmpty()) parts.add("Wi-Fi " + lan);
        return String.join(" · ", parts);
    }

    private void showLinkEditor(String mac, String name) {
        WifiPeerStore.Link link = WifiPeerStore.find(this, mac);
        LinearLayout form = dialogForm();
        TextInputLayout host = textField("Host name or IP address",
                link == null ? "" : link.customHost, "Leave blank to use the synced addresses");
        host.getEditText().setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        form.addView(host, kit.fullWidth(0));
        boolean shared = WifiPeerStore.mayRelay(this, mac);
        boolean[] share = {shared};
        LinearLayout shareRow = kit.switchRow("Share calls, texts and codes",
                "With this phone, both ways", shared, on -> share[0] = on).root;
        shareRow.setPadding(0, kit.dp(8), 0, kit.dp(8)); // The form is already inset.
        form.addView(shareRow, kit.fullWidth(8));
        MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(this)
                .setTitle(name)
                .setView(scrolling(form))
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save", null);
        if (link != null) {
            builder.setNeutralButton("Forget link", (d, w) -> show(
                    new MaterialAlertDialogBuilder(this)
                            .setTitle("Forget link for " + name + "?")
                            .setMessage("This removes the shared Wi-Fi/Tailscale key and addresses "
                                    + "for " + name + ". Sync again over Bluetooth to restore it.")
                            .setNegativeButton("Cancel", null)
                            .setPositiveButton("Forget", (d2, w2) -> {
                                WifiPeerStore.remove(this, mac);
                                refresh();
                                showFeedback("Forgot link for " + name, false);
                            })
                            .create()));
        }
        AlertDialog dialog = builder.create();
        showValidated(dialog, () -> {
            String typed = fieldText(host).trim();
            host.setError(WifiPeerStore.hostError(typed));
            if (focusFirstError(host)) return false;
            WifiPeerStore.update(this, mac, l -> l.customHost = typed);
            if (share[0] != shared) WifiPeerStore.setRelayAllowed(this, mac, share[0]);
            refresh();
            return true;
        });
        submitOnDone(dialog, host, false);
    }

    /** Syncs every phone, then reports in one sentence. {@code onDone} may be null. */
    private void syncPhones(Consumer<SyncReport> onDone) {
        Map<String, String> phones = linkablePhones();
        if (phones.isEmpty()) {
            if (onDone != null) onDone.accept(new SyncReport(false, "No phones to sync."));
            return;
        }
        AtomicInteger left = new AtomicInteger(phones.size());
        List<String> unreachable = Collections.synchronizedList(new ArrayList<>());
        List<String> outdated = Collections.synchronizedList(new ArrayList<>());
        for (Map.Entry<String, String> phone : phones.entrySet()) {
            PeerRelayClient.execute(() -> {
                PeerRelayClient.SyncResult r = PeerRelayClient.SyncResult.UNREACHABLE;
                try {
                    r = PeerRelayClient.sync(getApplicationContext(), phone.getKey());
                } finally {
                    if (r == PeerRelayClient.SyncResult.UNREACHABLE) unreachable.add(phone.getValue());
                    if (r == PeerRelayClient.SyncResult.UNSUPPORTED) outdated.add(phone.getValue());
                    if (left.decrementAndGet() == 0) {
                        handler.post(() -> {
                            if (isDestroyed()) return;
                            refresh();
                            if (onDone != null) onDone.accept(syncReport(phones.size(),
                                    unreachable, outdated));
                        });
                    }
                }
            });
        }
    }

    static final class SyncReport {
        /** Every phone synced. */
        final boolean ok;
        final String text;

        SyncReport(boolean ok, String text) {
            this.ok = ok;
            this.text = text;
        }
    }

    static SyncReport syncReport(int total, List<String> unreachable, List<String> outdated) {
        return new SyncReport(unreachable.isEmpty() && outdated.isEmpty(),
                syncSummary(total, unreachable, outdated));
    }

    static String syncSummary(int total, List<String> unreachable, List<String> outdated) {
        if (!unreachable.isEmpty()) {
            return "Couldn't reach " + String.join(" or ", unreachable)
                    + ". Keep it close, with Bluetooth on and AutoHotspot listening.";
        }
        if (!outdated.isEmpty()) return "Update AutoHotspot on " + String.join(" and ", outdated) + ".";
        return total == 1 ? "Synced" : "Synced " + total + " phones";
    }

    // ── Test alert ──

    private void showTestSheet() {
        BottomSheetDialog sheet = new BottomSheetDialog(this);
        LinearLayout list = sheetList("Send test alert");
        boolean sharing = CallRelayManager.isRelayEnabled(this);
        // On a phone that shows other phones' calls, the alert worth testing is its own.
        boolean echo = isReceiver();
        Map<String, String> phones = new LinkedHashMap<>();
        if (sharing) {
            for (String mac : WifiPeerStore.relayTargets(this)) {
                phones.put(mac, WifiPeerStore.displayName(this, mac, ""));
            }
        }
        list.addView(sheetNote(!sharing
                ? "Turn on Share calls & texts to test with your other phones. A preview works "
                        + "without it."
                : phones.isEmpty() ? "No phone shares calls and texts with this one yet."
                : echo ? "Asks a phone to alert this one over the link its calls and texts take. "
                        + "Nobody is called or texted."
                : "Alerts another of your phones over the link this phone's calls and texts "
                        + "take. Nobody is called or texted."), kit.fullWidth(0));
        for (Map.Entry<String, String> phone : phones.entrySet()) {
            String mac = phone.getKey();
            String name = phone.getValue();
            list.addView(testAlertRow(echo ? "From " + name : "To " + name,
                    echo ? "Asking " + name + "…" : "Sending to " + name + "…",
                    (kind, onDone) -> runTest(mac, name, kind, echo, onDone)), kit.fullWidth(4));
        }
        list.addView(testAlertRow("Preview on this phone", "", (kind, onDone) -> {
            RelayTest.show(getApplicationContext(), kind, "this phone", "",
                    PeerRelayClient.Route.NONE);
            onDone.accept(new RelayTest.Outcome(true, "Shown. Check the sound and the buttons."));
        }), kit.fullWidth(4));
        showSheet(sheet, list);
    }

    private interface TestRun {
        /** Tells {@code onDone} on the main thread how it went, at once if there is no wait. */
        void start(String kind, Consumer<RelayTest.Outcome> onDone);
    }

    private void runTest(String mac, String name, String kind, boolean echo,
                         Consumer<RelayTest.Outcome> onDone) {
        Context app = getApplicationContext();
        PeerRelayClient.execute(() -> {
            RelayTest.Outcome outcome;
            try {
                outcome = RelayTest.run(app, mac, name, kind, echo);
            } catch (RuntimeException e) {
                outcome = new RelayTest.Outcome(false, RelayTest.describeError(name, null));
            }
            RelayTest.Outcome shown = outcome;
            handler.post(() -> {
                if (!isDestroyed()) onDone.accept(shown);
            });
        });
    }

    /** A title, "Test call" and "Test text", and a line that says how the last one went. */
    private View testAlertRow(String title, String waiting, TestRun run) {
        LinearLayout box = kit.column();
        box.setPadding(kit.dp(20), kit.dp(4), kit.dp(20), kit.dp(4));
        box.addView(kit.text(title, 16f, R.color.on_surface, UiKit.SEMIBOLD), kit.fullWidth(0));
        TextView result = kit.text("", 13f, R.color.on_surface_variant, UiKit.MEDIUM);
        result.setVisibility(View.GONE);
        result.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        MaterialButton call = kit.button("Test call", UiKit.Style.TONAL, null);
        MaterialButton text = kit.button("Test text", UiKit.Style.TONAL, null);
        call.setContentDescription("Test call, " + title);
        text.setContentDescription("Test text, " + title);
        MaterialButton[] buttons = {call, text};
        for (MaterialButton button : buttons) {
            String kind = button == call ? RelayTest.KIND_CALL : RelayTest.KIND_SMS;
            button.setOnClickListener(v -> {
                // An alert nobody can see or hear tests nothing.
                if (notificationsMissing()) {
                    requestNotifications();
                    return;
                }
                UiKit.tick(v);
                for (MaterialButton b : buttons) b.setEnabled(false);
                result.setTextColor(kit.c(R.color.on_surface_variant));
                UiKit.setTextOrGone(result, waiting);
                run.start(kind, outcome -> {
                    for (MaterialButton b : buttons) b.setEnabled(true);
                    result.setTextColor(kit.c(outcome.ok ? R.color.success : R.color.error));
                    UiKit.setTextOrGone(result, outcome.text);
                    refresh();
                });
            });
        }
        box.addView(kit.buttonPair(call, 1f, text, 1f), kit.fullWidth(6));
        box.addView(result, kit.fullWidth(6));
        return box;
    }

    // ── Recent activity ──

    private void showActivitySheet() {
        BottomSheetDialog sheet = new BottomSheetDialog(this);
        LinearLayout list = sheetList("Recent activity");
        list.addView(sheetNote("The last " + RelayLog.MAX_ENTRIES + " calls, texts and codes "
                + "this phone passed on or received, and the link each took. Kept in memory "
                + "until AutoHotspot restarts, never with a number or a message."),
                kit.fullWidth(0));
        LinearLayout rows = kit.column();
        list.addView(rows, kit.fullWidth(4));
        fillActivity(rows);
        // New entries show up while the sheet is open, as when a test alert arrives.
        Runnable refill = () -> {
            if (!isDestroyed() && sheet.isShowing()) fillActivity(rows);
        };
        RelayLog log = RelayLog.shared();
        sheet.setOnDismissListener(d -> {
            if (activityLogSubscribed) {
                activityLogSubscribed = false;
                log.setListener(null);
            }
            if (!isDestroyed()) refresh();
        });
        showSheet(sheet, list);
        if (sheet.isShowing()) {
            activityLogSubscribed = true;
            log.setListener(() -> handler.post(refill));
        }
    }

    private void fillActivity(LinearLayout rows) {
        rows.removeAllViews();
        List<RelayLog.Entry> entries = RelayLog.shared().recent();
        if (entries.isEmpty()) {
            rows.addView(sheetNote("Nothing yet. Send a test alert to see how it arrives."),
                    kit.fullWidth(8));
            return;
        }
        for (RelayLog.Entry entry : entries) rows.addView(activityRow(entry), kit.fullWidth(0));
        LinearLayout foot = kit.column();
        foot.setPadding(kit.dp(20), kit.dp(8), kit.dp(20), 0);
        foot.addView(kit.button("Clear", UiKit.Style.TEXT, v -> RelayLog.shared().clear()),
                kit.fullWidth(0));
        rows.addView(foot, kit.fullWidth(0));
    }

    private View activityRow(RelayLog.Entry entry) {
        int tint = entry.isOk() ? R.color.on_surface_variant : R.color.error;
        LinearLayout row = kit.row();
        row.setMinimumHeight(kit.dp(56));
        row.setPadding(kit.dp(20), kit.dp(8), kit.dp(20), kit.dp(8));
        row.addView(kit.icon(activityIcon(entry.kind), tint), kit.square(24, 0));
        String when = DateUtils.formatDateTime(this, entry.atMs, DateUtils.FORMAT_SHOW_TIME
                | (DateUtils.isToday(entry.atMs) ? 0
                : DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_ABBREV_MONTH));
        String detail = entry.routeLabel() + " · " + when + " · " + entry.outcome;
        LinearLayout copy = kit.column();
        copy.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        copy.addView(kit.text(entry.title(), 16f, R.color.on_surface, UiKit.SEMIBOLD),
                kit.fullWidth(0));
        copy.addView(kit.number(detail, 13f, tint, UiKit.REGULAR), kit.fullWidth(1));
        row.addView(copy, kit.weighted(1f, 16));
        // Read as one sentence rather than two fragments.
        row.setScreenReaderFocusable(true);
        row.setContentDescription(entry.title() + ", " + detail);
        return row;
    }

    private static int activityIcon(RelayLog.Kind kind) {
        switch (kind) {
            case CALL:
                return R.drawable.ic_phone;
            case OTP:
                return R.drawable.ic_copy;
            case TEST:
                return R.drawable.ic_bolt;
            default:
                return R.drawable.ic_sms;
        }
    }

    // ── Access ──

    private static final class Access {
        final String title;
        final String reason;
        final boolean allowed;
        final Runnable fix;

        Access(String title, String reason, boolean allowed, Runnable fix) {
            this.title = title;
            this.reason = reason;
            this.allowed = allowed;
            this.fix = fix;
        }
    }

    private void refreshAccess() {
        List<Access> all = new ArrayList<>();
        all.add(new Access("Nearby devices", "Reaches your other phones over Bluetooth",
                !nearbyMissing(), this::requestNearby));
        all.add(new Access("Notifications", isSender()
                ? "Starts the Routine that switches the hotspot on" : "Shows alerts and login codes",
                !notificationsMissing(), this::requestNotifications));
        DataPlanTracker.PlanConfig plan = DataPlanTracker.loadConfig(this);
        boolean restrictable = false;
        if (isSender() && plan.enabled && plan.totalGb > 0.0) {
            boolean ok = DataPlanTracker.hasUsageAccess(this);
            restrictable = !ok;
            all.add(new Access("Usage Access", "Keeps GB left up to date", ok, this::openUsageAccess));
        }
        boolean relay = CallRelayManager.isRelayEnabled(this);
        if (isSender() && (VodafoneSmsReceiver.isSmsSyncEnabled(this)
                || OtpForwarder.isOtpForwardEnabled(this) || relay)) {
            String[] sms = relay ? new String[] {android.Manifest.permission.RECEIVE_SMS,
                    android.Manifest.permission.SEND_SMS}
                    : new String[] {android.Manifest.permission.RECEIVE_SMS};
            boolean ok = allGranted(sms);
            restrictable |= !ok;
            all.add(new Access("SMS", relay ? "Shares texts and sends your replies"
                    : "Reads login codes and Vodafone texts", ok, () -> requestThese(sms)));
        }
        if (isSender() && relay) {
            String[] phone = {android.Manifest.permission.READ_PHONE_STATE,
                    android.Manifest.permission.READ_CALL_LOG,
                    android.Manifest.permission.ANSWER_PHONE_CALLS};
            boolean ok = allGranted(phone);
            restrictable |= !ok;
            all.add(new Access("Phone calls", "Shows who is calling and answers from your other phones",
                    ok, () -> requestThese(phone)));
            String contacts = android.Manifest.permission.READ_CONTACTS;
            all.add(new Access("Contacts", "Shows names instead of numbers", granted(contacts),
                    () -> requestThese(contacts)));
        }
        if (HotspotHostService.shouldListen(this)) {
            PowerManager pm = getSystemService(PowerManager.class);
            all.add(new Access("Background battery use", isSender()
                    ? "Set to unrestricted so wakes always arrive"
                    : "Set to unrestricted so calls and texts always arrive",
                    pm == null || pm.isIgnoringBatteryOptimizations(getPackageName()),
                    () -> open(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))));
        }

        List<Access> ordered = new ArrayList<>();
        for (Access a : all) if (!a.allowed) ordered.add(a);
        boolean allAllowed = ordered.isEmpty();
        for (Access a : all) if (a.allowed) ordered.add(a);

        StringBuilder key = new StringBuilder(allAllowed ? "all" : "some");
        for (Access a : ordered) key.append('|').append(a.title).append(a.allowed);
        if (key.toString().equals(accessKey)) return;
        accessKey = key.toString();

        accessSlot.removeAllViews();
        LinearLayout target = accessSlot;
        if (allAllowed) {
            LinearLayout details = kit.column();
            details.setVisibility(accessOpen ? View.VISIBLE : View.GONE);
            UiKit.Row row = kit.actionRow("All access allowed", null, R.drawable.ic_chevron_down,
                    () -> {});
            row.root.setOnClickListener(v -> {
                UiKit.tick(v);
                accessOpen = !accessOpen;
                details.setVisibility(accessOpen ? View.VISIBLE : View.GONE);
                row.root.setStateDescription(accessOpen ? "Expanded" : "Collapsed");
                row.root.getChildAt(1).setRotation(accessOpen ? 180f : 0f);
            });
            row.root.setStateDescription(accessOpen ? "Expanded" : "Collapsed");
            row.root.getChildAt(1).setRotation(accessOpen ? 180f : 0f);
            accessSlot.addView(row.root, kit.fullWidth(0));
            accessSlot.addView(details, kit.fullWidth(0));
            target = details;
        }
        for (Access a : ordered) {
            addAccessRow(target, kit.statusRow(a.title, a.allowed ? null : a.reason, a.allowed,
                    "Allowed", "Allow", UiKit.Style.WARNING, a.fix).root);
        }
        if (restrictable) {
            addAccessRow(target, kit.actionRow("Switch greyed out? Allow restricted settings",
                    "In App info, tap ⋮ → Allow restricted settings, then try again",
                    R.drawable.ic_chevron_right, this::openAppInfo).root);
        }
    }

    private void addAccessRow(LinearLayout container, View row) {
        if (container != accessSlot || container.getChildCount() > 0) {
            container.addView(kit.hairline(), kit.insetHairlineLp());
        }
        container.addView(row, kit.fullWidth(0));
    }

    // ── About ──

    private void onUpdateTapped() {
        if (UpdateFlow.isChecking() || UpdateFlow.isDownloading()) return;
        if (UpdateFlow.pending(this) != null) UpdateFlow.download(this);
        else UpdateFlow.check(this, true);
    }

    @Override
    public void onUpdateChanged() {
        refreshUpdate();
    }

    private void refreshUpdate() {
        if (updateRow == null) return;
        AppUpdater.ReleaseInfo release = UpdateFlow.pending(this);
        updateRow.title.setText(release == null ? "Check for updates"
                : "Update to " + release.versionName);
        updateRow.setSubtitle(UpdateFlow.isDownloading()
                ? "Downloading " + UpdateFlow.downloadPercent() + "%"
                : UpdateFlow.isChecking() ? "Checking…"
                : release != null ? "Tap to download and install" : null);
        updateRow.root.setEnabled(!UpdateFlow.isDownloading() && !UpdateFlow.isChecking());
    }

    // ── Samsung Routine ──

    private void buildRoutinePage(LinearLayout body) {
        LinearLayout card = kit.card();
        body.addView(card, kit.fullWidth(4));
        boolean samsungRoutines = hasRoutines();
        if (!samsungRoutines) {
            card.addView(kit.body("Turning the hotspot on needs an automation app (such as "
                    + "MacroDroid or Tasker) that reacts to AutoHotspot's notification with this "
                    + "keyword.", R.color.on_surface), kit.fullWidth(0));
            card.addView(copyRow(HotspotProtocol.CMD_ON), kit.fullWidth(12));
        } else {
            card.addView(kit.body("A Routine turns Mobile Hotspot on when AutoHotspot posts a notification.",
                    R.color.on_surface_variant), kit.fullWidth(0));
            card.addView(step(1, "In Modes and Routines, open Routines and tap +"), kit.fullWidth(16));
            card.addView(step(2, "If: Notification received from AutoHotspot, with this keyword"),
                    kit.fullWidth(12));
            card.addView(copyRow(HotspotProtocol.CMD_ON), kit.fullWidth(8));
            card.addView(step(3, "Then: Connections, Mobile Hotspot, On"), kit.fullWidth(12));
        }

        LinearLayout off = kit.column();
        off.addView(kit.body(samsungRoutines
                ? "Add a second Routine with this keyword that sets Mobile Hotspot to Off."
                : "Add a second automation with this keyword that turns Mobile Hotspot off.",
                R.color.on_surface_variant), kit.fullWidth(0));
        off.addView(copyRow(HotspotProtocol.CMD_OFF), kit.fullWidth(8));
        card.addView(disclosure("Turn off remotely too (optional)", 0, offKeywordOpen, off,
                open -> offKeywordOpen = open), kit.fullWidth(8));
        card.addView(off, kit.fullWidth(0));

        MaterialButton test = kit.button("Test hotspot",
                samsungRoutines ? UiKit.Style.NEUTRAL : UiKit.Style.TONAL, v -> testHotspot());
        if (samsungRoutines) {
            MaterialButton openRoutines = kit.button("Open Routines", UiKit.Style.TONAL,
                    v -> openRoutines());
            card.addView(kit.buttonPair(openRoutines, 1f, test, 1f), kit.fullWidth(16));
        } else {
            card.addView(test, kit.fullWidth(16));
        }
        routineResult = kit.column();
        card.addView(routineResult, kit.fullWidth(0));
        showRoutineResult();
    }

    private void showRoutineResult() {
        routineResult.removeAllViews();
        if (awaitingVerify) {
            LinearLayout ask = kit.column();
            ask.setPadding(kit.dp(14), kit.dp(12), kit.dp(14), kit.dp(12));
            ask.setBackground(kit.shape(R.color.surface_high, 16));
            TextView question = kit.text("Did Mobile Hotspot turn on?", 15f, R.color.on_surface,
                    UiKit.SEMIBOLD);
            question.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            ask.addView(question, kit.fullWidth(0));
            ask.addView(kit.buttonPair(
                    kit.button("No", UiKit.Style.NEUTRAL, v -> onTestAnswered(v, false)), 1f,
                    kit.button("Yes", UiKit.Style.FILLED, v -> onTestAnswered(v, true)), 1f),
                    kit.fullWidth(10));
            routineResult.addView(ask, kit.fullWidth(12));
        } else if (testFailed) {
            TextView tip = kit.text("Check that the Routine is on, listens to AutoHotspot, and uses "
                    + "HOTSPOT_ON exactly as the keyword. Then test again.", 13f,
                    R.color.on_surface, UiKit.REGULAR);
            tip.setPadding(kit.dp(14), kit.dp(12), kit.dp(14), kit.dp(12));
            tip.setBackground(kit.shape(R.color.warning_container, 16));
            tip.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            routineResult.addView(tip, kit.fullWidth(12));
        }
    }

    private void testHotspot() {
        // Without notification access the trigger is dropped silently and the test can't work.
        if (notificationsMissing()) {
            requestNotifications();
            return;
        }
        HotspotHostService.postTriggerNotification(this, HotspotProtocol.CMD_ON, "Test");
        awaitingVerify = true;
        testFailed = false;
        showRoutineResult();
        // The question appears below the button that was just tapped.
        androidx.core.widget.NestedScrollView target = scroll;
        target.post(() -> {
            if (target.getChildCount() > 0) {
                int y = target.getChildAt(0).getHeight();
                if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
                    target.smoothScrollTo(0, y);
                } else {
                    target.scrollTo(0, y);
                }
            }
        });
    }

    private void onTestAnswered(View button, boolean worked) {
        UiKit.result(button, worked);
        UiPrefs.setRoutineVerified(this, worked);
        awaitingVerify = false;
        testFailed = !worked;
        if (worked) finish();
        else showRoutineResult();
    }

    private void openRoutines() {
        Intent launch = getPackageManager().getLaunchIntentForPackage(SAMSUNG_ROUTINES_PKG);
        open(launch != null ? launch : new Intent(Settings.ACTION_SETTINGS));
    }

    private View step(int number, String text) {
        LinearLayout row = kit.row();
        row.setGravity(Gravity.TOP);
        row.setBaselineAligned(false);
        TextView badge = kit.number(String.valueOf(number), 13f, R.color.on_surface, UiKit.SEMIBOLD);
        badge.setGravity(Gravity.CENTER);
        badge.setBackground(kit.shape(R.color.surface_high, 16));
        badge.setPadding(kit.dp(6), kit.dp(2), kit.dp(6), kit.dp(2));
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
        row.setPaddingRelative(kit.dp(14), kit.dp(10), kit.dp(14), kit.dp(10));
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
}
