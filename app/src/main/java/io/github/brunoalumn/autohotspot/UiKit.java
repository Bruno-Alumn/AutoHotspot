// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import androidx.core.content.ContextCompat;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.progressindicator.CircularProgressIndicatorSpec;
import com.google.android.material.progressindicator.IndeterminateDrawable;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

/** Shared tokens, type styles and view factories for every screen. */
final class UiKit {
    static final int REGULAR = 400;
    static final int MEDIUM = 500;
    static final int SEMIBOLD = 600;
    static final int BOLD = 700;

    static final int COMPACT_WIDTH_DP = 330;
    static final int COMPACT_SHEET_HEIGHT_DP = 480;
    static final int WIDE_WIDTH_DP = 600;

    enum Style { FILLED, TONAL, NEUTRAL, WARNING, TEXT }

    final Context ctx;
    final boolean compact;
    final boolean wide;
    final int widthDp;
    final float fontScale;
    /** Side-by-side buttons stack from here up. */
    final boolean largeText;
    private final float density;

    UiKit(Context ctx, boolean compact) {
        Configuration cfg = ctx.getResources().getConfiguration();
        this.ctx = ctx;
        this.compact = compact;
        this.widthDp = cfg.screenWidthDp;
        this.wide = widthDp >= WIDE_WIDTH_DP;
        this.fontScale = cfg.fontScale;
        this.largeText = fontScale >= 1.3f;
        this.density = ctx.getResources().getDisplayMetrics().density;
    }

    int c(int colorRes) {
        return ContextCompat.getColor(ctx, colorRes);
    }

    int dp(float v) {
        return Math.round(v * density);
    }

    int hairlinePx() {
        return Math.max(1, dp(1));
    }

    // ── Text ──

    TextView text(CharSequence s, float sp, int colorRes, int weight) {
        TextView tv = new TextView(ctx);
        tv.setText(s);
        tv.setTextSize(sp);
        tv.setTextColor(c(colorRes));
        tv.setTypeface(font(weight));
        return tv;
    }

    TextView body(CharSequence s, int colorRes) {
        TextView tv = text(s, 14f, colorRes, REGULAR);
        tv.setLineSpacing(0f, 1.15f);
        return tv;
    }

    /** Tabular digits, so numbers don't shuffle sideways as they update. */
    TextView number(CharSequence s, float sp, int colorRes, int weight) {
        TextView tv = text(s, sp, colorRes, weight);
        tv.setFontFeatureSettings("tnum");
        return tv;
    }

    TextView hero(float sp, float letterSpacing) {
        TextView tv = number("", sp, R.color.on_surface, BOLD);
        tv.setIncludeFontPadding(false);
        tv.setLetterSpacing(letterSpacing);
        tv.setMaxLines(1);
        return tv;
    }

    TextView heading(CharSequence s, float sp, int weight) {
        TextView tv = text(s, sp, R.color.on_surface, weight);
        tv.setAccessibilityHeading(true);
        return tv;
    }

    static TextView singleLine(TextView tv) {
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        return tv;
    }

    static Typeface font(int weight) {
        return Typeface.create(Typeface.DEFAULT, weight, false);
    }

    static void setTextOrGone(TextView tv, CharSequence s) {
        if (!TextUtils.equals(tv.getText(), s)) tv.setText(s);
        tv.setVisibility(TextUtils.isEmpty(s) ? View.GONE : View.VISIBLE);
    }

    TextView chip(CharSequence s, int fgRes, int bgRes) {
        TextView tv = singleLine(text(s, 12f, fgRes, SEMIBOLD));
        tv.setPadding(dp(8), dp(3), dp(8), dp(3));
        tv.setBackground(shape(bgRes, 10));
        return tv;
    }

    // ── Surfaces ──

    GradientDrawable shape(int colorRes, float radiusDp) {
        return fill(c(colorRes), radiusDp);
    }

    private GradientDrawable fill(int color, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    GradientDrawable cardShape(int colorRes, float radiusDp) {
        GradientDrawable d = shape(colorRes, radiusDp);
        d.setStroke(hairlinePx(), c(R.color.outline_variant));
        return d;
    }

    Drawable ripple(Drawable content, float radiusDp) {
        return new RippleDrawable(ColorStateList.valueOf(rippleColor()), content,
                fill(Color.WHITE, radiusDp));
    }

    private int rippleColor() {
        int on = c(R.color.on_surface);
        return Color.argb(31, Color.red(on), Color.green(on), Color.blue(on));
    }

    float cardRadius() {
        return compact ? 20 : 24;
    }

    int cardPadDp() {
        return compact ? 14 : 16;
    }

    LinearLayout card() {
        LinearLayout l = column();
        l.setBackground(cardShape(R.color.surface_card, cardRadius()));
        l.setPadding(dp(cardPadDp()), dp(cardPadDp()), dp(cardPadDp()), dp(cardPadDp()));
        return l;
    }

    View hairline() {
        View v = new View(ctx);
        v.setBackgroundColor(c(R.color.outline_variant));
        return v;
    }

    LinearLayout.LayoutParams hairlineLp(int topDp, int bottomDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, hairlinePx());
        lp.setMargins(0, dp(topDp), 0, dp(bottomDp));
        return lp;
    }

    // ── Layout ──

    LinearLayout column() {
        LinearLayout l = new LinearLayout(ctx);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    LinearLayout row() {
        LinearLayout l = new LinearLayout(ctx);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    /**
     * Top-aligned row whose texts share a baseline. LinearLayout sizes such a row from its
     * tallest child, which clips labels that wrap or sit below the big number's baseline.
     */
    LinearLayout baselineRow() {
        LinearLayout l = new LinearLayout(ctx) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                super.onMeasure(widthMeasureSpec, heightMeasureSpec);
                int above = 0;
                int below = 0;
                for (int i = 0; i < getChildCount(); i++) {
                    View child = getChildAt(i);
                    if (child.getVisibility() == GONE) continue;
                    int baseline = child.getBaseline();
                    above = Math.max(above, baseline);
                    below = Math.max(below, child.getMeasuredHeight() - baseline);
                }
                int needed = above + below + getPaddingTop() + getPaddingBottom();
                if (needed > getMeasuredHeight()) {
                    setMeasuredDimension(getMeasuredWidth(), needed);
                }
            }
        };
        l.setGravity(Gravity.TOP);
        l.setBaselineAligned(true);
        return l;
    }

    LinearLayout.LayoutParams fullWidth(int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(topDp);
        return lp;
    }

    LinearLayout.LayoutParams wrap(int startDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMarginStart(dp(startDp));
        return lp;
    }

    LinearLayout.LayoutParams weighted(float weight, int startDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, weight);
        lp.setMarginStart(dp(startDp));
        return lp;
    }

    LinearLayout.LayoutParams square(float sizeDp, int startDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp));
        lp.setMarginStart(dp(startDp));
        return lp;
    }

    /** Two buttons side by side, or stacked when the user's font size needs the full width. */
    LinearLayout buttonPair(View first, float firstWeight, View second, float secondWeight) {
        LinearLayout l = largeText ? column() : row();
        if (largeText) {
            l.addView(first, fullWidth(0));
            l.addView(second, fullWidth(8));
        } else {
            l.setBaselineAligned(false);
            l.addView(first, weighted(firstWeight, 0));
            l.addView(second, weighted(secondWeight, 8));
        }
        return l;
    }

    // ── Icons and buttons ──

    ImageView icon(int drawableRes, int colorRes) {
        ImageView iv = new ImageView(ctx);
        iv.setImageResource(drawableRes);
        iv.setImageTintList(ColorStateList.valueOf(c(colorRes)));
        iv.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return iv;
    }

    void setIcon(ImageView iv, int drawableRes, int colorRes) {
        iv.setImageResource(drawableRes);
        iv.setImageTintList(ColorStateList.valueOf(c(colorRes)));
    }

    /** 48dp touch target with a 22dp glyph. */
    ImageButton iconButton(int drawableRes, String description, View.OnClickListener listener) {
        ImageButton b = new ImageButton(ctx);
        b.setImageResource(drawableRes);
        b.setImageTintList(new ColorStateList(
                new int[][] {{-android.R.attr.state_enabled}, {}},
                new int[] {c(R.color.outline), c(R.color.on_surface_variant)}));
        b.setScaleType(ImageView.ScaleType.FIT_CENTER);
        b.setPadding(dp(13), dp(13), dp(13), dp(13));
        b.setMinimumWidth(dp(48));
        b.setMinimumHeight(dp(48));
        b.setBackground(ripple(fill(Color.TRANSPARENT, 24), 24));
        b.setContentDescription(description);
        b.setTooltipText(description);
        b.setOnClickListener(v -> {
            tick(v);
            listener.onClick(v);
        });
        return b;
    }

    MaterialButton button(String label, Style style, View.OnClickListener listener) {
        MaterialButton b = new MaterialButton(ctx);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(14.5f);
        b.setTypeface(font(SEMIBOLD));
        b.setLetterSpacing(0f);
        b.setInsetTop(0);
        b.setInsetBottom(0);
        b.setMinWidth(0);
        b.setMinimumWidth(dp(48));
        b.setMinHeight(dp(48));
        b.setMinimumHeight(dp(48));
        b.setPadding(dp(14), dp(6), dp(14), dp(6));
        b.setCornerRadius(dp(24));
        b.setMaxLines(2);
        b.setGravity(Gravity.CENTER);
        b.setIconGravity(MaterialButton.ICON_GRAVITY_TEXT_START);
        b.setIconSize(dp(18));
        b.setIconPadding(dp(8));
        b.setStateListAnimator(null);
        b.setElevation(0f);
        restyle(b, style);
        b.setOnClickListener(v -> {
            tick(v);
            listener.onClick(v);
        });
        return b;
    }

    void restyle(MaterialButton b, Style style) {
        int bg;
        int fg;
        switch (style) {
            case FILLED:
                bg = c(R.color.primary);
                fg = c(R.color.on_primary);
                break;
            case TONAL:
                bg = c(R.color.primary_container);
                fg = c(R.color.on_primary_container);
                break;
            case WARNING:
                bg = c(R.color.warning);
                fg = c(R.color.on_warning);
                break;
            case TEXT:
                bg = Color.TRANSPARENT;
                fg = c(R.color.primary);
                break;
            case NEUTRAL:
            default:
                bg = c(R.color.surface_subtle);
                fg = c(R.color.on_surface);
                break;
        }
        int[][] states = {{-android.R.attr.state_enabled}, {}};
        int disabledBg = style == Style.TEXT ? Color.TRANSPARENT : c(R.color.surface_subtle);
        ColorStateList content = new ColorStateList(states,
                new int[] {c(R.color.on_surface_variant), fg});
        b.setBackgroundTintList(new ColorStateList(states, new int[] {disabledBg, bg}));
        b.setTextColor(content);
        b.setIconTint(content);
    }

    /** Turns a button into its in-progress state; {@link #restyle} plus setIcon(null) undoes it. */
    void showSpinner(MaterialButton b) {
        int fg = c(R.color.on_primary_container);
        CircularProgressIndicatorSpec spec = new CircularProgressIndicatorSpec(ctx, null, 0,
                com.google.android.material.R.style.Widget_Material3_CircularProgressIndicator_ExtraSmall);
        spec.indicatorSize = dp(16);
        spec.indicatorInset = dp(1);
        spec.trackThickness = dp(2);
        spec.indicatorColors = new int[] {fg};
        b.setIconTint(null);
        b.setIcon(IndeterminateDrawable.createCircularDrawable(ctx, spec));
        // Per state even though both match: a stateless background isn't told when the button is
        // enabled again, and would keep its disabled colour after restyle.
        int bg = c(R.color.primary_container);
        b.setBackgroundTintList(new ColorStateList(
                new int[][] {{-android.R.attr.state_enabled}, {}}, new int[] {bg, bg}));
        b.setTextColor(fg);
    }

    // ── Settings rows ──

    /** One settings row. Setters skip the listener, so rebinding never acts like a tap. */
    static final class Row {
        final LinearLayout root;
        final TextView title;
        private final UiKit kit;
        private final TextView subtitle;
        private TextView value;
        private MaterialSwitch toggle;
        private boolean binding;

        private Row(UiKit kit, String title, String subtitle) {
            this.kit = kit;
            root = kit.row();
            root.setBaselineAligned(false);
            root.setPadding(kit.dp(16), kit.dp(8), kit.dp(16), kit.dp(8));
            LinearLayout copy = kit.column();
            this.title = kit.text(title, 16f, R.color.on_surface, MEDIUM);
            copy.addView(this.title, kit.fullWidth(0));
            this.subtitle = kit.text("", 13f, R.color.on_surface_variant, REGULAR);
            copy.addView(this.subtitle, kit.fullWidth(1));
            root.addView(copy, kit.weighted(1f, 0));
            setSubtitle(subtitle);
        }

        void setSubtitle(String text) {
            setTextOrGone(subtitle, text == null ? "" : text);
            root.setMinimumHeight(kit.dp(subtitle.getVisibility() == View.VISIBLE ? 72 : 56));
        }

        void setValue(String text) {
            setTextOrGone(value, text == null ? "" : text);
        }

        void setChecked(boolean on) {
            binding = true;
            toggle.setChecked(on);
            binding = false;
        }

        private void addValue(String text) {
            value = kit.number("", 14f, R.color.on_surface_variant, MEDIUM);
            if (kit.largeText) {
                ((LinearLayout) root.getChildAt(0)).addView(value, 1, kit.fullWidth(2));
            } else {
                value.setMaxWidth(kit.dp(180));
                value.setGravity(Gravity.END);
                root.addView(value, kit.wrap(12));
            }
            setValue(text);
        }

        private void onTap(Runnable action) {
            if (action == null) return;
            root.setBackground(kit.ripple(null, 0));
            root.setOnClickListener(v -> {
                tick(v);
                action.run();
            });
            setRole(root, Button.class);
        }
    }

    /** A titled card of rows with inset dividers between them. */
    LinearLayout settingsGroup(String title, View... rows) {
        LinearLayout group = column();
        TextView header = heading(title, 13f, SEMIBOLD);
        header.setTextColor(c(R.color.on_surface_variant));
        header.setPadding(dp(16), 0, dp(16), dp(8));
        group.addView(header, fullWidth(0));
        LinearLayout card = column();
        card.setBackground(cardShape(R.color.surface_card, cardRadius()));
        card.setClipToOutline(true); // Ripples of the first and last row follow the corners.
        for (View row : rows) {
            if (card.getChildCount() > 0) card.addView(hairline(), insetHairlineLp());
            card.addView(row, fullWidth(0));
        }
        group.addView(card, fullWidth(0));
        return group;
    }

    LinearLayout.LayoutParams insetHairlineLp() {
        LinearLayout.LayoutParams lp = hairlineLp(0, 0);
        lp.setMarginStart(dp(16));
        return lp;
    }

    Row switchRow(String title, String subtitle, boolean checked, Consumer<Boolean> onChange) {
        Row row = new Row(this, title, subtitle);
        row.toggle = rowSwitch(row.root);
        row.setChecked(checked);
        row.toggle.setOnCheckedChangeListener((b, on) -> {
            if (row.binding) return;
            toggle(b, on);
            onChange.accept(on);
        });
        return row;
    }

    /** Adds a switch that the whole row operates and speaks for. */
    MaterialSwitch rowSwitch(LinearLayout row) {
        MaterialSwitch toggle = new MaterialSwitch(ctx);
        toggle.setClickable(false);
        toggle.setFocusable(false);
        toggle.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(toggle, wrap(12));
        row.setBackground(ripple(null, 0));
        row.setOnClickListener(v -> toggle.toggle());
        row.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(Switch.class.getName());
                info.setCheckable(true);
                info.setChecked(toggle.isChecked());
            }
        });
        return toggle;
    }

    /** Current value at the end; tapping changes it. A null action makes it plain information. */
    Row valueRow(String title, String subtitle, String value, Runnable action) {
        Row row = new Row(this, title, subtitle);
        row.addValue(value);
        row.onTap(action);
        return row;
    }

    /** Leads somewhere else, or acts at once when {@code endIconRes} is 0. */
    Row actionRow(String title, String subtitle, int endIconRes, Runnable action) {
        Row row = new Row(this, title, subtitle);
        if (endIconRes != 0) {
            row.root.addView(icon(endIconRes, R.color.on_surface_variant), square(24, 12));
        }
        row.onTap(action);
        return row;
    }

    /** Something that is either done, shown as {@code doneLabel}, or fixed with a button. */
    Row statusRow(String title, String subtitle, boolean done, String doneLabel,
                  String actionLabel, Style actionStyle, Runnable action) {
        Row row = new Row(this, title, subtitle);
        if (done) {
            row.addValue(doneLabel);
        } else {
            MaterialButton b = button(actionLabel, actionStyle, v -> action.run());
            b.setContentDescription(actionLabel + " " + title);
            if (largeText && row.root.getChildAt(0) instanceof LinearLayout) {
                LinearLayout.LayoutParams lp = wrap(0);
                lp.topMargin = dp(8);
                ((LinearLayout) row.root.getChildAt(0)).addView(b, lp);
            } else {
                row.root.addView(b, wrap(12));
            }
        }
        return row;
    }

    /** The screen's one main action, 56dp high. */
    MaterialButton dockButton(String label, View.OnClickListener listener) {
        MaterialButton b = button(label, Style.FILLED, listener);
        b.setTextSize(16f);
        b.setMinHeight(dp(56));
        b.setMinimumHeight(dp(56));
        b.setCornerRadius(dp(28));
        return b;
    }

    static void setRole(View v, Class<?> widget) {
        v.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(widget.getName());
            }
        });
    }

    // ── Motion ──

    private static final long FADE_MS = 180L;

    /** Shows with a short fade and slide, hides with a fade; at once when not animating. */
    void setShown(View v, boolean shown, boolean animate) {
        boolean target = v.getTag(R.id.kit_shown) instanceof Boolean
                ? (Boolean) v.getTag(R.id.kit_shown) : v.getVisibility() == View.VISIBLE;
        if (target == shown && animate) return;
        v.setTag(R.id.kit_shown, shown);
        v.animate().cancel();
        if (!animate || !ValueAnimator.areAnimatorsEnabled()) {
            v.setAlpha(1f);
            v.setTranslationY(0f);
            v.setVisibility(shown ? View.VISIBLE : View.GONE);
        } else if (shown) {
            if (v.getVisibility() != View.VISIBLE) {
                v.setAlpha(0f);
                v.setTranslationY(dp(8));
                v.setVisibility(View.VISIBLE);
            }
            v.animate().alpha(1f).translationY(0f).setDuration(FADE_MS).withEndAction(null).start();
        } else {
            v.animate().alpha(0f).setDuration(FADE_MS).withEndAction(() -> {
                v.setVisibility(View.GONE);
                v.setAlpha(1f);
            }).start();
        }
    }

    // ── Haptics ──

    static void tick(View v) {
        v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
    }

    static void result(View v, boolean ok) {
        v.performHapticFeedback(ok ? HapticFeedbackConstants.CONFIRM : HapticFeedbackConstants.REJECT);
    }

    static void toggle(View v, boolean on) {
        if (Build.VERSION.SDK_INT >= 34) {
            v.performHapticFeedback(on ? HapticFeedbackConstants.TOGGLE_ON
                    : HapticFeedbackConstants.TOGGLE_OFF);
        } else {
            tick(v);
        }
    }

    // ── Form rules (pure) ──

    /** Accepts "64.2" and "64,2"; NaN when it isn't a number. */
    static double parseDecimal(String raw) {
        if (raw == null) return Double.NaN;
        String s = raw.trim().replace(',', '.');
        if (!s.matches("\\d{1,6}(\\.\\d*)?|\\.\\d+")) return Double.NaN;
        return Double.parseDouble(s);
    }

    static String ssidError(String ssid) {
        return ssid.getBytes(StandardCharsets.UTF_8).length > 32
                ? "Wi-Fi names can be 32 characters at most" : null;
    }

    static String passwordError(String password) {
        int n = password.length();
        return n == 0 || (n >= 8 && n <= 63) ? null : "Use 8 to 63 characters, or leave it blank";
    }
}
