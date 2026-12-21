// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.app.Activity;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import androidx.core.content.ContextCompat;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Adaptive floating sheet launched from the Quick Settings tile.
 *  - Compact cover / split screens (< 360dp wide or short height): scrollable & tight padding
 *  - Standard phones (S24 Ultra, Z Flip5 inner, Find N5 cover): native edge-inset bottom sheet
 *  - Unfolded foldables & tablets (>= 520dp wide): centered 440dp floating card
 */
public final class HotspotPickerActivity extends Activity {
    private TextView statusLine;
    private LinearLayout peersContainer;
    private MaterialCardView sheet;
    private String busyAddress;
    private String wokenAddress;
    private String lastStatusMessage;
    private int lastStatusColor;
    private final Map<String, HotspotProtocol.HostStatus> peerStatuses = new HashMap<>();
    private final Set<String> liveAddresses = new HashSet<>();
    private boolean isCompact;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setDecorFitsSystemWindows(false);
        mountSheet(true);
        pollStatuses();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        mountSheet(false);
    }

    private void mountSheet(boolean animate) {
        Configuration cfg = getResources().getConfiguration();
        int widthDp = cfg.screenWidthDp;
        int heightDp = cfg.screenHeightDp;
        isCompact = widthDp < 330 || heightDp < 480;
        boolean isWide = widthDp >= 520;

        int surfaceCard = c(R.color.surface_card);
        int surfaceHigh = c(R.color.surface_high);
        int primaryContainer = c(R.color.primary_container);
        int onPrimaryContainer = c(R.color.on_primary_container);
        int onSurface = c(R.color.on_surface);
        int onSurfaceVariant = c(R.color.on_surface_variant);
        int outline = c(R.color.outline);

        FrameLayout backdrop = new FrameLayout(this);
        backdrop.setBackgroundColor(Color.TRANSPARENT);
        backdrop.setOnClickListener(v -> dismissSheet());

        sheet = new MaterialCardView(this);
        sheet.setCardBackgroundColor(surfaceCard);
        sheet.setRadius(dp(isCompact ? 22 : 28));
        sheet.setCardElevation(dp(10));
        sheet.setStrokeColor(Color.argb(56, Color.red(outline), Color.green(outline), Color.blue(outline)));
        sheet.setStrokeWidth(Math.max(1, dp(0.75f)));
        sheet.setClickable(true);

        ScrollView sheetScroll = new ScrollView(this);
        sheetScroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);

        LinearLayout body = col();
        int padH = isCompact ? 14 : 20;
        body.setPadding(dp(padH), dp(12), dp(padH), dp(isCompact ? 14 : 18));

        // Drag handle pill
        View handle = new View(this);
        handle.setBackground(pillBg(Color.argb(120, Color.red(outline), Color.green(outline), Color.blue(outline)), 3));
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(dp(36), dp(4));
        hlp.gravity = Gravity.CENTER_HORIZONTAL;
        hlp.bottomMargin = dp(isCompact ? 10 : 14);
        body.addView(handle, hlp);

        // Header row with inline refresh button
        LinearLayout headerRow = new LinearLayout(this);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout titleGroup = col();
        TextView title = txt("Auto Hotspot", isCompact ? 18f : 20f, onSurface, Typeface.BOLD);
        title.setLetterSpacing(-0.02f);
        titleGroup.addView(title);

        statusLine = txt(
                lastStatusMessage != null ? lastStatusMessage : "Choose a phone to wake its hotspot",
                isCompact ? 12.5f : 13.5f,
                lastStatusMessage != null ? lastStatusColor : onSurfaceVariant,
                Typeface.NORMAL);
        statusLine.setLineSpacing(dp(1), 1.15f);
        titleGroup.addView(statusLine, margins(0, 2, 8, 0));
        headerRow.addView(titleGroup, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        FrameLayout refreshBtn = new FrameLayout(this);
        refreshBtn.setBackground(rippleBg(surfaceHigh, c(R.color.surface_subtle), 18));
        refreshBtn.setContentDescription("Refresh phone status");
        refreshBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
            setStatus("Refreshing nearby phones…", c(R.color.primary));
            pollStatuses();
        });
        ImageView rfIcon = new ImageView(this);
        rfIcon.setImageResource(R.drawable.ic_refresh);
        rfIcon.setColorFilter(onSurfaceVariant);
        refreshBtn.addView(rfIcon, new FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER));
        headerRow.addView(refreshBtn, new LinearLayout.LayoutParams(dp(36), dp(36)));
        body.addView(headerRow, margins(0, 0, 0, isCompact ? 10 : 14));

        peersContainer = col();
        body.addView(peersContainer, matchWrap());
        renderPeers();

        // Subtle divider + footer
        View divider = new View(this);
        divider.setBackgroundColor(Color.argb(56, Color.red(outline), Color.green(outline), Color.blue(outline)));
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.75f)));
        dlp.topMargin = dp(isCompact ? 10 : 14);
        dlp.bottomMargin = dp(isCompact ? 10 : 12);
        body.addView(divider, dlp);

        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);

        MaterialButton wifiBtn = btn("Wi-Fi", primaryContainer, onPrimaryContainer);
        wifiBtn.setSingleLine(true);
        wifiBtn.setIconResource(R.drawable.ic_wifi);
        wifiBtn.setIconSize(dp(16));
        wifiBtn.setIconTint(ColorStateList.valueOf(onPrimaryContainer));
        wifiBtn.setIconPadding(dp(6));
        wifiBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
            openWifiPanel();
        });
        LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(0, dp(isCompact ? 38 : 40), 1f);
        wlp.setMarginEnd(dp(8));
        footer.addView(wifiBtn, wlp);

        MaterialButton manageBtn = btn("Settings", surfaceHigh, onSurface);
        manageBtn.setSingleLine(true);
        manageBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
            startActivity(new Intent(this, MainActivity.class));
            finish();
        });
        footer.addView(manageBtn, new LinearLayout.LayoutParams(0, dp(isCompact ? 38 : 40), 1f));
        body.addView(footer, matchWrap());

        sheetScroll.addView(body);
        sheet.addView(sheetScroll);

        int sheetWidth = isWide ? dp(440) : ViewGroup.LayoutParams.MATCH_PARENT;
        int sheetGravity = isWide ? (Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL) : Gravity.BOTTOM;
        FrameLayout.LayoutParams sheetLp = new FrameLayout.LayoutParams(
                sheetWidth, ViewGroup.LayoutParams.WRAP_CONTENT, sheetGravity);
        int sideMargin = isCompact ? dp(8) : dp(12);
        sheetLp.setMargins(sideMargin, dp(12), sideMargin, dp(14));
        backdrop.addView(sheet, sheetLp);

        backdrop.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
            sheetLp.topMargin = bars.top + dp(12);
            sheetLp.bottomMargin = bars.bottom + dp(isCompact ? 8 : 14);
            sheet.setLayoutParams(sheetLp);
            return insets;
        });

        setContentView(backdrop);

        if (animate) {
            sheet.setAlpha(0f);
            sheet.setTranslationY(dp(32));
            sheet.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(200)
                    .setInterpolator(new DecelerateInterpolator())
                    .start();
        }
    }

    private void renderPeers() {
        if (peersContainer == null) return;
        peersContainer.removeAllViews();
        List<HotspotPeerStore.Peer> peers = HotspotPeerStore.loadPeers(this);

        if (peers.isEmpty()) {
            LinearLayout empty = col();
            empty.setGravity(Gravity.CENTER_HORIZONTAL);
            empty.setPadding(dp(16), dp(16), dp(16), dp(14));
            empty.setBackground(pillBg(c(R.color.surface_high), 18));

            TextView msg = txt("No phones added yet", 15, c(R.color.on_surface), Typeface.BOLD);
            empty.addView(msg);
            TextView sub = txt("Open AutoHotspot to add your paired phone.",
                    13, c(R.color.on_surface_variant), Typeface.NORMAL);
            sub.setGravity(Gravity.CENTER);
            empty.addView(sub, wrapMargins(0, 3, 0, 12));

            MaterialButton openApp = btn("Set up now", c(R.color.primary), c(R.color.on_primary));
            openApp.setSingleLine(true);
            openApp.setPadding(dp(20), 0, dp(20), 0);
            openApp.setOnClickListener(v -> {
                startActivity(new Intent(this, MainActivity.class));
                finish();
            });
            empty.addView(openApp, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)));
            peersContainer.addView(empty, matchWrap());
            return;
        }

        for (int i = 0; i < peers.size(); i++) {
            HotspotPeerStore.Peer peer = peers.get(i);
            boolean isBusy = peer.btAddress.equalsIgnoreCase(busyAddress);
            boolean isWoken = peer.btAddress.equalsIgnoreCase(wokenAddress);

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(isCompact ? 10 : 12), dp(10), dp(8), dp(10));
            row.setBackground(pillBg(c(R.color.surface_high), 18));

            if (!isCompact) {
                FrameLayout avatar = new FrameLayout(this);
                avatar.setBackground(pillBg(
                        c(isWoken ? R.color.success_container : R.color.primary_container), 20));
                ImageView icon = new ImageView(this);
                icon.setImageResource(R.drawable.ic_hotspot_tile);
                icon.setColorFilter(c(isWoken ? R.color.success : R.color.primary));
                avatar.addView(icon, new FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER));
                LinearLayout.LayoutParams avLp = new LinearLayout.LayoutParams(dp(40), dp(40));
                avLp.setMarginEnd(dp(12));
                row.addView(avatar, avLp);
            }

            LinearLayout info = col();
            TextView nameTv = txt(peer.name, isCompact ? 14.5f : 15.5f, c(R.color.on_surface), Typeface.BOLD);
            nameTv.setSingleLine(true);
            nameTv.setEllipsize(TextUtils.TruncateAt.END);
            info.addView(nameTv);

            String key = peer.btAddress.toUpperCase(Locale.US);
            HotspotProtocol.HostStatus st = peerStatuses.get(key);
            if (st == null) {
                st = HotspotPeerStore.loadPeerStatus(this, peer.btAddress);
                if (st != null) peerStatuses.put(key, st);
            }
            boolean isLive = liveAddresses.contains(key);

            String subText;
            int subColor;
            if (isBusy) {
                subText = "Waking hotspot…";
                subColor = c(R.color.primary);
            } else if (st != null) {
                subText = formatTelemetry(st, isLive);
                subColor = isLive && st.hasLivePlanData()
                        ? dataToneColor(st)
                        : c(isWoken ? R.color.success : R.color.on_surface_variant);
            } else {
                subText = peer.ssid.isEmpty() ? "Paired via Bluetooth" : "Wi-Fi · " + peer.ssid;
                subColor = c(isWoken ? R.color.success : R.color.on_surface_variant);
            }

            LinearLayout subRow = new LinearLayout(this);
            subRow.setOrientation(LinearLayout.HORIZONTAL);
            subRow.setGravity(Gravity.CENTER_VERTICAL);
            if (isLive && !isBusy) {
                View liveDot = new View(this);
                liveDot.setBackground(pillBg(c(R.color.success), 3));
                LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(6), dp(6));
                dotLp.setMarginEnd(dp(5));
                subRow.addView(liveDot, dotLp);
            }
            TextView subTv = txt(subText, 12.2f, subColor,
                    st != null && st.hasLivePlanData() && isLive ? Typeface.BOLD : Typeface.NORMAL);
            subTv.setSingleLine(true);
            subTv.setEllipsize(TextUtils.TruncateAt.END);
            subRow.addView(subTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            info.addView(subRow, margins(0, 1, 8, 0));

            if (!isBusy && st != null && st.hasLivePlanData()) {
                int barColor = isLive ? dataToneColor(st) : c(R.color.outline);
                LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(3.5f));
                barLp.setMargins(0, dp(5), dp(10), 0);
                info.addView(progressBar(st.remainingFraction(), barColor, 3.5f), barLp);
            }
            row.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            // Compact circular "Turn off" icon button
            int btnH = isCompact ? 34 : 38;
            FrameLayout offBtn = new FrameLayout(this);
            offBtn.setBackground(rippleBg(c(R.color.surface_card), c(R.color.surface_subtle), btnH / 2f));
            offBtn.setContentDescription("Turn off " + peer.name + " hotspot");
            offBtn.setEnabled(!isBusy);
            offBtn.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
                sendCommand(peer, HotspotProtocol.CMD_OFF);
            });
            ImageView offIcon = new ImageView(this);
            offIcon.setImageResource(R.drawable.ic_power);
            offIcon.setColorFilter(c(R.color.on_surface_variant));
            offBtn.addView(offIcon, new FrameLayout.LayoutParams(dp(17), dp(17), Gravity.CENTER));
            LinearLayout.LayoutParams offLp = new LinearLayout.LayoutParams(dp(btnH), dp(btnH));
            offLp.setMarginEnd(dp(6));
            row.addView(offBtn, offLp);

            // Primary Connect button
            MaterialButton startBtn = btn(
                    isBusy ? "Waking…" : "Connect",
                    c(isBusy ? R.color.primary_container : R.color.primary),
                    c(isBusy ? R.color.on_primary_container : R.color.on_primary));
            startBtn.setEnabled(!isBusy);
            startBtn.setSingleLine(true);
            startBtn.setTextSize(isCompact ? 12f : 13f);
            startBtn.setMinWidth(dp(isCompact ? 70 : 84));
            startBtn.setPadding(dp(isCompact ? 11 : 14), 0, dp(isCompact ? 11 : 14), 0);
            startBtn.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
                sendCommand(peer, HotspotProtocol.CMD_ON);
            });
            row.addView(startBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(btnH)));

            peersContainer.addView(row, margins(0, i == 0 ? 0 : 8, 0, 0));
        }
    }

    private void pollStatuses() {
        List<HotspotPeerStore.Peer> peers = HotspotPeerStore.loadPeers(this);
        for (HotspotPeerStore.Peer p : peers) {
            String key = p.btAddress.toUpperCase(Locale.US);
            HotspotClient.queryStatus(this, p, (status, live) -> {
                if (isFinishing() || isDestroyed()) return;
                if (status != null) peerStatuses.put(key, status);
                if (live) liveAddresses.add(key);
                else liveAddresses.remove(key);
                if ("Refreshing nearby phones…".equals(lastStatusMessage)) {
                    setStatus("Choose a phone to wake its hotspot", c(R.color.on_surface_variant));
                }
                renderPeers();
            });
        }
    }

    private void setStatus(String message, int color) {
        lastStatusMessage = message;
        lastStatusColor = color;
        if (statusLine != null) {
            statusLine.setText(message);
            statusLine.setTextColor(color);
        }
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

    private String formatTelemetry(HotspotProtocol.HostStatus s, boolean live) {
        StringBuilder sb = new StringBuilder();
        if (s.hasLivePlanData()) {
            sb.append(s.formattedGbLeft()).append(" left");
            if (s.daysLeft > 0) sb.append(" · ").append(s.daysLeft).append("d");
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
        return sb.length() == 0 ? (live ? "Nearby & ready" : "Paired via Bluetooth") : sb.toString();
    }

    private View progressBar(double fraction, int fillColor, float heightDp) {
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

    private void sendCommand(HotspotPeerStore.Peer peer, String cmd) {
        busyAddress = peer.btAddress;
        renderPeers();
        setStatus(HotspotProtocol.CMD_ON.equals(cmd)
                ? "Waking " + peer.name + "…"
                : "Turning off " + peer.name + "'s hotspot…", c(R.color.primary));

        HotspotClient.sendCommand(this, peer, cmd, (ok, msg) -> {
            busyAddress = null;
            if (ok && HotspotProtocol.CMD_ON.equals(cmd)) {
                wokenAddress = peer.btAddress;
            } else if (ok && HotspotProtocol.CMD_OFF.equals(cmd)
                    && peer.btAddress.equalsIgnoreCase(wokenAddress)) {
                wokenAddress = null;
            }
            renderPeers();
            setStatus(msg, c(ok ? R.color.success : R.color.error));
        });
    }

    private void openWifiPanel() {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startActivity(new Intent(Settings.Panel.ACTION_WIFI));
            } else {
                startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));
            }
        } catch (Throwable ignored) {
            startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));
        }
        finish();
    }

    private void dismissSheet() {
        if (sheet == null) {
            finish();
            return;
        }
        sheet.animate()
                .alpha(0f)
                .translationY(dp(24))
                .setDuration(140)
                .withEndAction(() -> {
                    finish();
                    overridePendingTransition(0, 0);
                })
                .start();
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
        b.setCornerRadius(dp(19));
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
        return new RippleDrawable(ColorStateList.valueOf(rippleColor),
                pillBg(normalColor, radiusDp), pillBg(Color.WHITE, radiusDp));
    }

    private LinearLayout col() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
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
