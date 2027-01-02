// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.annotation.SuppressLint;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.google.android.material.button.MaterialButton;

/** One paired phone. Built once per layout, then only rebound as telemetry changes. */
@SuppressLint("ViewConstructor")
final class PeerCardView extends LinearLayout {
    enum Mode { FULL, SHEET, COMPACT }

    interface Actions {
        void onConnect(String address);
        void onTurnOff(String address);
        void onMore(String address, View anchor);
        default void onTimer(String address) {}
        default void onOpenWifi() {}
        default void onDismissMetered(String address) {}
    }

    private final UiKit kit;
    private final Mode mode;

    private TextView name;
    private LiveDotView dot;
    private TextView status;
    private LinearLayout battery;
    private ImageView batteryIcon;
    private TextView batteryText;
    private TextView netType;
    private SignalBarsView signalBars;
    private LinearLayout dataRow;
    private TextView gb;
    private TextView gbLabel;
    private View stackedMeta;
    private TextView days;
    private TextView chip;
    private TextView routeChip;
    private TextView headline;
    private DataGaugeView gauge;
    private LinearLayout live;
    private TextView liveText;
    private View timer;
    private LinearLayout timerPill;
    private ImageView timerIcon;
    private TextView timerText;
    private MaterialButton openWifi;
    private View metered;
    private View meteredDismiss;
    private MaterialButton connect;
    private MaterialButton offButton;
    private ImageButton offIcon;
    private ImageButton more;
    private boolean spinning;
    private UiKit.Style connectStyle;
    private boolean bestActionShown;
    private boolean stateBound;

    private String address = "";

    PeerCardView(UiKit kit, Mode mode, Actions actions) {
        super(kit.ctx);
        this.kit = kit;
        this.mode = mode;
        setOrientation(VERTICAL);
        connect = kit.button("Connect", UiKit.Style.TONAL, v -> actions.onConnect(address));
        connectStyle = UiKit.Style.TONAL;
        switch (mode) {
            case FULL:
                buildFull(actions);
                break;
            case SHEET:
                buildSheet(actions);
                break;
            case COMPACT:
            default:
                buildCompact(actions);
                break;
        }
    }

    private void buildFull(Actions actions) {
        int pad = kit.cardPadDp();
        setBackground(kit.cardShape(R.color.surface_card, kit.cardRadius()));
        setPadding(0, kit.dp(8), 0, kit.dp(pad));

        LinearLayout top = kit.row();
        top.setMinimumHeight(kit.dp(48));
        top.setPaddingRelative(kit.dp(pad), 0, kit.dp(4), 0);
        name = UiKit.singleLine(kit.heading("", 17f, UiKit.SEMIBOLD));
        top.addView(name, kit.weighted(1f, 0));

        battery = kit.row();
        netType = kit.number("", 12f, R.color.on_surface_variant, UiKit.MEDIUM);
        netType.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        battery.addView(netType, kit.wrap(0));
        signalBars = new SignalBarsView(kit.ctx);
        battery.addView(signalBars, kit.wrap(4));
        batteryIcon = kit.icon(R.drawable.ic_battery, R.color.on_surface_variant);
        battery.addView(batteryIcon, kit.square(16, 6));
        batteryText = kit.number("", 13f, R.color.on_surface_variant, UiKit.MEDIUM);
        batteryText.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        battery.addView(batteryText, kit.wrap(3));
        battery.setScreenReaderFocusable(true);
        if (!kit.largeText) top.addView(battery, kit.wrap(8));
        more = kit.iconButton(R.drawable.ic_more_vert, "More options",
                v -> actions.onMore(address, v));
        top.addView(more, kit.square(48, 0));
        addView(top, kit.fullWidth(0));
        if (kit.largeText) {
            addInset(battery, 0);
            battery.getLayoutParams().width = LayoutParams.WRAP_CONTENT;
        }

        boolean narrowCard = kit.compact || kit.largeText || kit.widthDp < 380 || kit.wide;
        LinearLayout statusRow = kit.row();
        dot = new LiveDotView(kit.ctx);
        LayoutParams dotLp = kit.wrap(0);
        dotLp.setMarginStart(-kit.dp(4)); // The dot is centred in a 16dp box; align it to the name.
        statusRow.addView(dot, dotLp);
        status = UiKit.singleLine(kit.number("", 13f, R.color.on_surface_variant, UiKit.MEDIUM));
        statusRow.addView(status, narrowCard ? kit.weighted(1f, 2) : kit.wrap(2));
        // Quieter than the warning beside it: how the phone was reached is only good to know.
        routeChip = kit.chip("", R.color.on_surface_variant, R.color.surface_high);
        routeChip.setVisibility(GONE);
        if (!kit.largeText) statusRow.addView(routeChip, kit.wrap(8));
        chip = kit.chip("", R.color.warning, R.color.warning_container);
        if (!narrowCard) statusRow.addView(chip, kit.wrap(8));
        addInset(statusRow, kit.largeText ? 2 : -8); // Closes the slack the 48dp header leaves under the name.
        if (narrowCard) {
            addInset(chip, 4);
            chip.getLayoutParams().width = LayoutParams.WRAP_CONTENT;
        }

        boolean stackMeta = kit.compact || kit.largeText || kit.wide;
        gb = kit.hero(kit.largeText ? 32f : kit.compact ? 32f : 40f, -0.02f);
        gbLabel = kit.text("", kit.compact ? 14f : 16f, R.color.on_surface_variant, UiKit.MEDIUM);
        gbLabel.setMaxLines(2);
        gbLabel.setEllipsize(TextUtils.TruncateAt.END);
        gbLabel.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        if (kit.largeText) {
            dataRow = kit.column();
            dataRow.addView(gb, kit.fullWidth(0));
            dataRow.addView(gbLabel, kit.fullWidth(2));
        } else {
            dataRow = kit.baselineRow();
            dataRow.addView(gb, kit.wrap(0));
            dataRow.addView(gbLabel, kit.weighted(1f, 6));
        }

        days = kit.number("", 14f, R.color.on_surface_variant, UiKit.MEDIUM);
        addInset(dataRow, 6);
        if (stackMeta) {
            stackedMeta = days;
            addInset(days, 2);
        } else {
            dataRow.addView(days, kit.wrap(8));
        }

        headline = kit.body("", R.color.on_surface_variant);
        addInset(headline, 6);
        gauge = new DataGaugeView(kit.ctx, kit.dp(8));
        addInset(gauge, 10);

        addInset(buildLiveLine(actions), 12);
        addInset(buildMeteredNudge(actions), 4);

        offButton = turnOffButton(actions);
        for (MaterialButton b : new MaterialButton[] {connect, offButton}) {
            b.setMinHeight(kit.dp(52));
            b.setMinimumHeight(kit.dp(52));
            b.setCornerRadius(kit.dp(26));
        }
        addInset(kit.buttonPair(connect, 1.3f, offButton, 1f), 14);
    }

    /** One line for whatever matters now, with the timer or the Wi-Fi shortcut at its end. */
    private View buildLiveLine(Actions actions) {
        live = kit.largeText ? kit.column() : kit.row();
        live.setMinimumHeight(kit.dp(48));
        live.setGravity(Gravity.CENTER_VERTICAL);
        live.setPaddingRelative(kit.dp(14), 0, kit.dp(6), 0);
        live.setVisibility(GONE);
        liveText = kit.number("", 13f, R.color.on_surface, UiKit.MEDIUM);
        liveText.setPaddingRelative(0, kit.dp(8), kit.dp(8), kit.dp(8));
        liveText.setMaxLines(3);
        liveText.setEllipsize(TextUtils.TruncateAt.END);
        live.addView(liveText, kit.largeText ? kit.fullWidth(0) : kit.weighted(1f, 0));

        timerPill = kit.row();
        timerPill.setPaddingRelative(kit.dp(10), 0, kit.dp(12), 0);
        timerPill.setMinimumHeight(kit.dp(32));
        timerIcon = kit.icon(R.drawable.ic_timer, R.color.on_surface);
        timerPill.addView(timerIcon, kit.square(16, 0));
        timerText = kit.number("", 13f, R.color.on_surface, UiKit.SEMIBOLD);
        timerPill.addView(timerText, kit.wrap(6));
        FrameLayout target = new FrameLayout(kit.ctx);
        target.setMinimumHeight(kit.dp(48));
        target.setMinimumWidth(kit.dp(48));
        target.addView(timerPill, new FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        target.setForeground(kit.ripple(null, 24));
        target.setOnClickListener(v -> {
            UiKit.tick(v);
            actions.onTimer(address);
        });
        UiKit.setRole(target, Button.class);
        timer = target;
        live.addView(timer, kit.wrap(0));

        openWifi = kit.button("Open Wi-Fi", UiKit.Style.TEXT, v -> actions.onOpenWifi());
        if (!kit.largeText) openWifi.setMaxLines(1);
        live.addView(openWifi, kit.wrap(0));
        return live;
    }

    private View buildMeteredNudge(Actions actions) {
        LinearLayout box = kit.largeText ? kit.column() : kit.row();
        TextView text = kit.text("Android treats this Wi-Fi as unlimited", 13f,
                R.color.on_surface_variant, UiKit.REGULAR);
        text.setPaddingRelative(kit.dp(14), 0, 0, 0);
        LinearLayout buttons = kit.row();
        MaterialButton fix = kit.button("Fix", UiKit.Style.TEXT,
                v -> SessionUsageTracker.openWifiDetails(getContext()));
        fix.setContentDescription("Fix: set this Wi-Fi as metered in Wi-Fi settings");
        buttons.addView(fix, kit.wrap(0));
        meteredDismiss = kit.iconButton(R.drawable.ic_close, "Dismiss unmetered Wi-Fi warning",
                v -> actions.onDismissMetered(address));
        buttons.addView(meteredDismiss, kit.square(48, 0));
        if (kit.largeText) {
            box.addView(text, kit.fullWidth(4));
            box.addView(buttons, kit.wrap(0));
        } else {
            box.addView(text, kit.weighted(1f, 0));
            box.addView(buttons, kit.wrap(4));
        }
        box.setVisibility(GONE);
        metered = box;
        return box;
    }

    private void buildSheet(Actions actions) {
        setBackground(kit.shape(R.color.surface_high, 20));
        int pad = kit.dp(12);
        setPadding(pad, pad, pad, pad);

        LinearLayout top = kit.largeText ? kit.column() : kit.row();
        top.setScreenReaderFocusable(true);
        top.addView(identity(16f, false), kit.largeText ? kit.fullWidth(0) : kit.weighted(1f, 0));
        LinearLayout numbers = kit.column();
        numbers.setGravity(kit.largeText ? Gravity.START : Gravity.END);
        gb = kit.number("", 22f, R.color.on_surface, UiKit.BOLD);
        gb.setIncludeFontPadding(false);
        numbers.addView(gb, kit.wrap(0));
        batteryText = kit.number("", 13f, R.color.on_surface_variant, UiKit.MEDIUM);
        LayoutParams metaLp = kit.wrap(0);
        metaLp.topMargin = kit.dp(2);
        numbers.addView(batteryText, metaLp);
        top.addView(numbers, kit.largeText ? kit.fullWidth(6) : kit.wrap(10));
        addView(top, kit.fullWidth(0));

        headline = kit.text("", 13f, R.color.on_surface_variant, UiKit.REGULAR);
        addView(headline, kit.fullWidth(6));
        gauge = new DataGaugeView(kit.ctx, kit.dp(6));
        // On surface_high cards, surface_subtle blends in; outline preserves >=3:1 track contrast.
        gauge.setTrackColor(kit.c(R.color.outline));
        addView(gauge, kit.fullWidth(10));

        LinearLayout buttons = kit.row();
        buttons.setBaselineAligned(false);
        buttons.addView(connect, kit.weighted(1f, 0));
        offButton = turnOffButton(actions);
        if (!kit.largeText) buttons.addView(offButton, kit.wrap(8));
        offIcon = turnOffIcon(actions, R.color.surface_card);
        buttons.addView(offIcon, kit.square(48, 8));
        addView(buttons, kit.fullWidth(12));
        if (kit.largeText) addView(offButton, kit.fullWidth(8));
    }

    private void buildCompact(Actions actions) {
        boolean stacked = kit.fontScale > 1.15f;
        setMinimumHeight(kit.dp(60));
        setGravity(Gravity.CENTER_VERTICAL);
        setPadding(0, kit.dp(4), 0, kit.dp(4));

        LinearLayout copy = kit.column();
        copy.setScreenReaderFocusable(true);
        LinearLayout nameRow = kit.row();
        dot = new LiveDotView(kit.ctx);
        nameRow.addView(dot, kit.wrap(0));
        name = UiKit.singleLine(kit.text("", 15f, R.color.on_surface, UiKit.SEMIBOLD));
        nameRow.addView(name, kit.weighted(1f, 4));
        copy.addView(nameRow, kit.fullWidth(0));
        status = UiKit.singleLine(kit.number("", 13f, R.color.on_surface_variant, UiKit.MEDIUM));
        LayoutParams statusLp = kit.fullWidth(1);
        statusLp.setMarginStart(kit.dp(20));
        copy.addView(status, statusLp);

        offIcon = turnOffIcon(actions, R.color.surface_high);
        connect.setMinWidth(kit.dp(84));
        connect.setMinimumWidth(kit.dp(84));
        connect.setTextSize(14f);
        connect.setPadding(kit.dp(10), 0, kit.dp(10), 0);
        LinearLayout row = kit.row();
        if (stacked) {
            addView(copy, kit.fullWidth(0));
            row.addView(offIcon, kit.square(48, 0));
            row.addView(connect, kit.weighted(1f, 8));
            addView(row, kit.fullWidth(4));
        } else {
            row.addView(copy, kit.weighted(1f, 0));
            row.addView(offIcon, kit.square(48, 6));
            row.addView(connect, kit.wrap(6));
            addView(row, kit.fullWidth(0));
        }
    }

    /** Name over "● Live". */
    private View identity(float nameSp, boolean asHeading) {
        LinearLayout col = kit.column();
        TextView nameView = asHeading
                ? kit.heading("", nameSp, UiKit.SEMIBOLD)
                : kit.text("", nameSp, R.color.on_surface, UiKit.SEMIBOLD);
        name = UiKit.singleLine(nameView);
        col.addView(name, kit.fullWidth(0));
        LinearLayout line = kit.row();
        dot = new LiveDotView(kit.ctx);
        LayoutParams dotLp = kit.wrap(0);
        dotLp.setMarginStart(-kit.dp(4)); // The dot is centred in a 16dp box; align it to the name.
        line.addView(dot, dotLp);
        status = UiKit.singleLine(kit.number("", 13f, R.color.on_surface_variant, UiKit.MEDIUM));
        line.addView(status, kit.weighted(1f, 2));
        col.addView(line, kit.fullWidth(1));
        return col;
    }

    private MaterialButton turnOffButton(Actions actions) {
        return kit.button("Turn off", UiKit.Style.NEUTRAL, v -> actions.onTurnOff(address));
    }

    private ImageButton turnOffIcon(Actions actions, int bgRes) {
        ImageButton b = kit.iconButton(R.drawable.ic_power, "Turn off hotspot",
                v -> actions.onTurnOff(address));
        b.setBackground(kit.ripple(kit.shape(bgRes, 24), 24));
        return b;
    }

    private void addInset(View child, int topDp) {
        LayoutParams lp = kit.fullWidth(topDp);
        lp.setMarginStart(kit.dp(kit.cardPadDp()));
        lp.setMarginEnd(kit.dp(kit.cardPadDp()));
        addView(child, lp);
    }

    /** While "Connect best phone" is on screen it is the only filled button. Set before binding. */
    void setBestActionShown(boolean shown) {
        bestActionShown = shown;
    }

    void bind(PeerUiModel m) {
        address = m.address;
        name.setText(mode == Mode.COMPACT ? PeerUiModel.compactName(m.name) : m.name);
        bindDot(m);
        bindConnect(m);
        switch (mode) {
            case FULL:
                bindFull(m);
                break;
            case SHEET:
                bindSheet(m);
                break;
            case COMPACT:
            default:
                status.setText(m.compactDetail());
                status.setTextColor(kit.c(m.busy || m.wakeActive ? statusColor(m)
                        : m.hasData ? toneText(m.tone) : R.color.on_surface_variant));
                status.setContentDescription(m.statusText
                        + (m.hasData ? ", " + m.gaugeDescription : ", " + m.headline)
                        + (m.batteryText.isEmpty() ? "" : ", battery " + m.batteryText));
                bindOff(offIcon, m, true);
                break;
        }
    }

    private void bindFull(PeerUiModel m) {
        // Large text leaves no room beside the status, so the route joins it in words.
        status.setText(kit.largeText ? m.presenceLine : m.presenceText);
        if (!kit.largeText) {
            UiKit.setTextOrGone(routeChip, m.routeChip);
            routeChip.setContentDescription(m.routeChip.isEmpty() ? null
                    : "Reached over " + m.routeChip);
        }
        status.setTextColor(kit.c(m.connection == PeerUiModel.Connection.LIVE
                ? R.color.success : R.color.on_surface_variant));
        boolean hasBars = m.signalBars >= 0;
        boolean hasSignal = hasBars || !m.netType.isEmpty();
        boolean hasBattery = !m.batteryText.isEmpty();
        battery.setVisibility(hasSignal || hasBattery ? VISIBLE : GONE);
        UiKit.setTextOrGone(netType, (kit.compact || kit.wide || kit.largeText) ? "" : m.netType);
        signalBars.setVisibility(hasBars ? VISIBLE : GONE);
        signalBars.setBars(m.signalBars);
        batteryIcon.setVisibility(hasBattery ? VISIBLE : GONE);
        batteryText.setVisibility(hasBattery ? VISIBLE : GONE);
        kit.setIcon(batteryIcon, m.charging ? R.drawable.ic_battery_charging : R.drawable.ic_battery,
                m.charging ? R.color.success : R.color.on_surface_variant);
        batteryText.setText(m.batteryText);
        battery.setContentDescription((hasSignal ? "Signal " + m.signalText + (hasBattery ? ", " : "") : "")
                + (hasBattery ? "Battery " + m.batteryText + (m.charging ? ", charging" : "") : ""));
        more.setContentDescription("More options for " + m.name);
        more.setEnabled(m.actionsEnabled);

        dataRow.setVisibility(m.hasData ? VISIBLE : GONE);
        gb.setText(m.gbValue);
        gb.setTextColor(kit.c(toneText(m.tone)));
        gb.setContentDescription(m.hasData ? m.gbValue + " " + m.gbLabel : null);
        gbLabel.setText(m.gbLabel);
        days.setText(m.daysText);
        if (stackedMeta != null) {
            stackedMeta.setVisibility(m.daysText.isEmpty() ? GONE : VISIBLE);
        }
        bindChip(m);
        UiKit.setTextOrGone(headline, m.headline);
        bindGauge(m);
        offButton.setEnabled(m.actionsEnabled);
        offButton.setContentDescription("Turn off hotspot on " + m.name);
        timer.setEnabled(m.actionsEnabled);
        timer.setAlpha(m.actionsEnabled ? 1f : 0.45f);
    }

    /** Full cards only: the live line, the nudge under it and the buttons. */
    void bindState(PeerCardState s) {
        if (live == null) return;
        boolean animate = stateBound;
        stateBound = true;

        boolean hasLine = s.line != PeerCardState.Line.NONE;
        if (hasLine) {
            boolean error = s.line == PeerCardState.Line.ERROR;
            boolean session = s.line == PeerCardState.Line.SESSION;
            // States and errors are announced; the session's running total is not.
            liveText.setAccessibilityLiveRegion(session ? ACCESSIBILITY_LIVE_REGION_NONE
                    : ACCESSIBILITY_LIVE_REGION_POLITE);
            live.setBackground(kit.shape(error ? R.color.error_container : R.color.surface_high, 14));
            liveText.setTextColor(kit.c(error ? R.color.error
                    : s.heavyUse ? R.color.warning : R.color.on_surface));
            if (!TextUtils.equals(liveText.getText(), s.lineText)) liveText.setText(s.lineText);
            liveText.setContentDescription(session ? s.lineDescription : null);
        } else {
            // Clear stale text so retrying and hitting the same error re-triggers TalkBack.
            liveText.setText("");
            liveText.setContentDescription(null);
        }
        timer.setVisibility(s.timerLabel.isEmpty() ? GONE : VISIBLE);
        timerPill.setBackground(kit.shape(s.timerActive
                ? R.color.primary_container : R.color.surface_subtle, 16));
        int timerColor = s.timerActive ? R.color.on_primary_container : R.color.on_surface;
        kit.setIcon(timerIcon, R.drawable.ic_timer, timerColor);
        timerText.setTextColor(kit.c(timerColor));
        timerText.setText(s.timerLabel);
        timer.setContentDescription(s.timerActive
                ? "Turn-off timer. " + s.timerLabel : "Set a turn-off timer");
        openWifi.setVisibility(s.showOpenWifi ? VISIBLE : GONE);
        // A line that ends leaves at once, so the card never holds an emptied box.
        kit.setShown(live, hasLine, animate && hasLine);

        kit.setShown(metered, s.showMeteredNudge, animate && s.showMeteredNudge);
        meteredDismiss.setVisibility(s.meteredDismissible ? VISIBLE : GONE);

        connect.setVisibility(s.showConnect ? VISIBLE : GONE);
        offButton.setVisibility(s.showTurnOff ? VISIBLE : GONE);
        LayoutParams offLp = (LayoutParams) offButton.getLayoutParams();
        int gap = s.showConnect ? kit.dp(8) : 0;
        if (kit.largeText) offLp.topMargin = gap;
        else offLp.setMarginStart(gap);
        offButton.setLayoutParams(offLp);
    }

    private void bindSheet(PeerUiModel m) {
        bindStatus(m);
        UiKit.setTextOrGone(gb, m.hasData ? m.gbValue + " GB" : "");
        gb.setTextColor(kit.c(toneText(m.tone)));
        UiKit.setTextOrGone(batteryText, m.shortMeta());
        batteryText.setContentDescription(m.metaDescription());
        UiKit.setTextOrGone(headline, m.headline);
        bindGauge(m);
        bindOff(offButton, m, m.wakeActive);
        bindOff(offIcon, m, !m.wakeActive);
    }

    private void bindDot(PeerUiModel m) {
        switch (m.connection) {
            case LIVE:
                dot.setState(LiveDotView.State.LIVE);
                break;
            case CHECKING:
                dot.setState(LiveDotView.State.CHECKING);
                break;
            case CACHED:
            case NONE:
            default:
                dot.setState(LiveDotView.State.CACHED);
                break;
        }
    }

    private void bindStatus(PeerUiModel m) {
        status.setText(m.statusText);
        status.setTextColor(kit.c(statusColor(m)));
    }

    private void bindChip(PeerUiModel m) {
        boolean critical = m.tone == PeerUiModel.Tone.CRITICAL;
        chip.setTextColor(kit.c(critical ? R.color.error : R.color.warning));
        chip.setBackground(kit.shape(critical ? R.color.error_container
                : R.color.warning_container, 10));
        UiKit.setTextOrGone(chip, m.chipText);
    }

    private void bindGauge(PeerUiModel m) {
        gauge.setVisibility(m.hasData ? VISIBLE : GONE);
        if (!m.hasData) return;
        gauge.setData(m.fraction, kit.c(gaugeColor(m.tone)), m.gaugeDescription);
        gauge.setPaceMarker(m.paceFraction);
    }

    private void bindConnect(PeerUiModel m) {
        connect.setText(mode == Mode.COMPACT && !m.busy ? "Connect" : m.connectLabel);
        connect.setContentDescription(m.busy ? m.connectLabel + " " + m.name
                : m.connectLabel + " to " + m.name);
        connect.setEnabled(m.actionsEnabled);
        if (m.busy) {
            // Cover screens have no room for a spinner beside the label; the dot pulses instead.
            if (!spinning && mode != Mode.COMPACT) kit.showSpinner(connect);
            spinning = true;
            return;
        }
        UiKit.Style style = m.prominent && !bestActionShown ? UiKit.Style.FILLED : UiKit.Style.TONAL;
        if (spinning) {
            connect.setIcon(null);
            spinning = false;
        } else if (style == connectStyle) {
            return;
        }
        connectStyle = style;
        kit.restyle(connect, style);
    }

    private void bindOff(View button, PeerUiModel m, boolean visible) {
        button.setVisibility(visible ? VISIBLE : GONE);
        button.setEnabled(m.actionsEnabled);
        button.setContentDescription("Turn off hotspot on " + m.name);
    }

    private int statusColor(PeerUiModel m) {
        if (m.busy) return R.color.primary;
        if (m.wakeActive || m.connection == PeerUiModel.Connection.LIVE) return R.color.success;
        return R.color.on_surface_variant;
    }

    /** Healthy numbers stay ink-coloured; only low and critical data take a warning colour. */
    static int toneText(PeerUiModel.Tone tone) {
        switch (tone) {
            case CRITICAL:
                return R.color.error;
            case LOW:
                return R.color.warning;
            default:
                return R.color.on_surface;
        }
    }

    static int gaugeColor(PeerUiModel.Tone tone) {
        switch (tone) {
            case CRITICAL:
                return R.color.error;
            case LOW:
                return R.color.warning;
            case NORMAL:
                return R.color.primary;
            case NEUTRAL:
            default:
                return R.color.outline;
        }
    }
}
