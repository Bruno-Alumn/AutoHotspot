// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.annotation.SuppressLint;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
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
    }

    private final UiKit kit;
    private final Mode mode;

    private TextView name;
    private LiveDotView dot;
    private TextView status;
    private LinearLayout battery;
    private ImageView batteryIcon;
    private TextView batteryText;
    private TextView signalText;
    private LinearLayout dataRow;
    private TextView gb;
    private TextView gbLabel;
    private View stackedMeta;
    private TextView days;
    private TextView chip;
    private TextView headline;
    private DataGaugeView gauge;
    private TextView message;
    private TextView session;
    private MaterialButton meteredFix;
    private MaterialButton connect;
    private MaterialButton offButton;
    private ImageButton offIcon;
    private ImageButton more;
    private boolean spinning;
    private UiKit.Style connectStyle;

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
        top.addView(identity(17f), kit.weighted(1f, 0));

        battery = kit.row();
        signalText = kit.number("", 12f, R.color.on_surface_variant, UiKit.MEDIUM);
        signalText.setVisibility(GONE);
        battery.addView(signalText, kit.wrap(0));
        batteryIcon = kit.icon(R.drawable.ic_battery, R.color.on_surface_variant);
        battery.addView(batteryIcon, kit.square(16, 6));
        batteryText = kit.number("", 13f, R.color.on_surface_variant, UiKit.MEDIUM);
        battery.addView(batteryText, kit.wrap(3));
        battery.setScreenReaderFocusable(true);
        top.addView(battery, kit.wrap(8));
        more = kit.iconButton(R.drawable.ic_more_vert, "More options",
                v -> actions.onMore(address, v));
        top.addView(more, kit.square(48, 0));
        addView(top, kit.fullWidth(0));

        boolean stackMeta = kit.compact || kit.largeText;
        dataRow = kit.baselineRow();
        gb = kit.hero(kit.compact ? 32f : 40f, -0.02f);
        dataRow.addView(gb, kit.wrap(0));
        gbLabel = kit.text("", kit.compact ? 14f : 16f, R.color.on_surface_variant, UiKit.MEDIUM);
        gbLabel.setMaxLines(2);
        dataRow.addView(gbLabel, kit.weighted(1f, 6));

        days = kit.number("", 14f, R.color.on_surface_variant, UiKit.MEDIUM);
        chip = kit.chip("", R.color.warning, R.color.warning_container);
        addInset(dataRow, 6);
        if (stackMeta) {
            LinearLayout meta = kit.row();
            meta.addView(days, kit.weighted(1f, 0));
            meta.addView(chip, kit.wrap(8));
            addInset(meta, 2);
            stackedMeta = meta;
        } else {
            LinearLayout meta = kit.column();
            meta.setGravity(Gravity.END);
            meta.addView(chip, kit.wrap(0));
            // LinearLayout keeps a stale baseline if the child just before the baseline one is
            // GONE, as the chip usually is; this empty view is always there instead.
            meta.addView(new View(kit.ctx), new LayoutParams(0, 0));
            LayoutParams daysLp = kit.wrap(0);
            daysLp.topMargin = kit.dp(2);
            meta.addView(days, daysLp);
            meta.setBaselineAlignedChildIndex(2);
            dataRow.addView(meta, kit.wrap(8));
        }

        headline = kit.body("", R.color.on_surface_variant);
        addInset(headline, 6);
        gauge = new DataGaugeView(kit.ctx, kit.dp(10));
        addInset(gauge, 10);

        message = kit.text("", 13f, R.color.on_surface, UiKit.MEDIUM);
        message.setPadding(kit.dp(12), kit.dp(9), kit.dp(12), kit.dp(9));
        message.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        addInset(message, 12);

        session = kit.number("", 13f, R.color.on_surface_variant, UiKit.MEDIUM);
        addInset(session, 10);
        meteredFix = kit.button("Set Wi-Fi as metered", UiKit.Style.TEXT,
                v -> SessionUsageTracker.openWifiDetails(getContext()));
        addInset(meteredFix, 4);
        session.setVisibility(GONE);
        meteredFix.setVisibility(GONE);

        connect.setMinHeight(kit.dp(52));
        connect.setMinimumHeight(kit.dp(52));
        connect.setCornerRadius(kit.dp(26));
        offButton = turnOffButton(actions);
        offButton.setMinHeight(kit.dp(52));
        offButton.setMinimumHeight(kit.dp(52));
        offButton.setCornerRadius(kit.dp(26));
        addInset(kit.buttonPair(connect, 1.3f, offButton, 1f), 14);
    }

    private void buildSheet(Actions actions) {
        setBackground(kit.shape(R.color.surface_high, 20));
        int pad = kit.dp(12);
        setPadding(pad, pad, pad, pad);

        LinearLayout top = kit.row();
        top.setScreenReaderFocusable(true);
        top.addView(identity(16f), kit.weighted(1f, 0));
        LinearLayout numbers = kit.column();
        numbers.setGravity(Gravity.END);
        gb = kit.number("", 22f, R.color.on_surface, UiKit.BOLD);
        gb.setIncludeFontPadding(false);
        numbers.addView(gb, kit.wrap(0));
        batteryText = kit.number("", 13f, R.color.on_surface_variant, UiKit.MEDIUM);
        LayoutParams metaLp = kit.wrap(0);
        metaLp.topMargin = kit.dp(2);
        numbers.addView(batteryText, metaLp);
        top.addView(numbers, kit.wrap(10));
        addView(top, kit.fullWidth(0));

        headline = kit.text("", 13f, R.color.on_surface_variant, UiKit.REGULAR);
        addView(headline, kit.fullWidth(6));
        gauge = new DataGaugeView(kit.ctx, kit.dp(6));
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
    private View identity(float nameSp) {
        LinearLayout col = kit.column();
        name = UiKit.singleLine(kit.heading("", nameSp, UiKit.SEMIBOLD));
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
        bindStatus(m);
        boolean hasSignal = !m.signalText.isEmpty();
        boolean hasBattery = !m.batteryText.isEmpty();
        battery.setVisibility(hasSignal || hasBattery ? VISIBLE : GONE);
        UiKit.setTextOrGone(signalText, m.signalText);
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
        if (stackedMeta != null) stackedMeta.setVisibility(m.hasData ? VISIBLE : GONE);
        gb.setText(m.gbValue);
        gb.setTextColor(kit.c(toneText(m.tone)));
        gbLabel.setText(m.gbLabel);
        // Never GONE: the row aligns to this view's baseline.
        days.setText(m.daysText);
        bindChip(m);
        UiKit.setTextOrGone(headline, m.headline);
        bindGauge(m);

        if (!m.message.isEmpty()) {
            message.setTextColor(kit.c(m.messageIsError ? R.color.error : R.color.success));
            message.setBackground(kit.shape(m.messageIsError
                    ? R.color.error_container : R.color.success_container, 12));
        }
        UiKit.setTextOrGone(message, m.message);
        bindOff(offButton, m, m.wakeActive);
    }

    void bindSession(SessionUsageTracker.SessionStats s) {
        if (session == null) return;
        UiKit.setTextOrGone(session, s == null ? "" : SessionUsageTracker.formatSummary(s));
        session.setTextColor(kit.c(s != null && s.highBurnRate
                ? R.color.warning : R.color.on_surface_variant));
        meteredFix.setVisibility(s != null && s.activeWifiUnmetered ? VISIBLE : GONE);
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
        UiKit.Style style = m.prominent ? UiKit.Style.FILLED : UiKit.Style.TONAL;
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
