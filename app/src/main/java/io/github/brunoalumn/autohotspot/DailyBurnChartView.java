// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.TypedValue;
import android.view.View;
import androidx.core.graphics.ColorUtils;

/** Seven daily usage bars on a baseline, with the daily budget as a dashed line. */
final class DailyBurnChartView extends View {
    private static final float HEIGHT_DP = 72f;
    private static final float LABEL_SP = 11f;
    private static final float MAX_BAR_DP = 20f;
    /** Narrower columns than this only fit a single letter. */
    private static final float SHORT_LABEL_COLUMN_DP = 36f;

    private final float density;
    private final float labelSizePx;
    private final int dayColor;
    private final int todayColor;
    private final int overColor;
    private final int zeroColor;
    private final int labelColor;
    private final int todayLabelColor;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint baseline = new Paint();
    private final Paint budget = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint label = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
    private final Path bar = new Path();
    private final float[] barRadii = new float[8];
    private DailyBurnStore.BurnSummary summary;

    DailyBurnChartView(Context context) {
        super(context);
        density = getResources().getDisplayMetrics().density;
        labelSizePx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, LABEL_SP,
                getResources().getDisplayMetrics());
        todayColor = context.getColor(R.color.primary);
        // primary_container alone barely shows against the card, so mix in enough primary for >=3:1.
        dayColor = ColorUtils.blendARGB(
                context.getColor(R.color.primary_container), todayColor, 0.62f);
        overColor = context.getColor(R.color.warning);
        zeroColor = context.getColor(R.color.surface_subtle);
        labelColor = context.getColor(R.color.on_surface_variant);
        todayLabelColor = context.getColor(R.color.on_surface);
        baseline.setColor(context.getColor(R.color.outline_variant));
        budget.setColor(context.getColor(R.color.outline));
        budget.setStyle(Paint.Style.STROKE);
        budget.setStrokeWidth(density);
        budget.setPathEffect(new DashPathEffect(new float[] {4f * density, 3f * density}, 0f));
        label.setTextAlign(Paint.Align.CENTER);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
    }

    void setData(DailyBurnStore.BurnSummary summary) {
        this.summary = summary;
        setContentDescription(DailyBurnStore.describe(summary));
        invalidate();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int base = Math.round((HEIGHT_DP - LABEL_SP) * density + labelSizePx * 1.35f);
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), base);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (summary == null || summary.days.isEmpty() || w <= 0 || h <= 0) return;

        int count = summary.days.size();
        float column = w / (float) count;
        float barWidth = Math.min(MAX_BAR_DP * density, column * 0.6f);
        boolean letters = column < SHORT_LABEL_COLUMN_DP * density;
        double peak = 0.0;
        float widest = 0f;
        label.setTextSize(labelSizePx);
        label.setTypeface(UiKit.font(UiKit.BOLD));
        for (DailyBurnStore.DayBurn day : summary.days) {
            peak = Math.max(peak, day.gbUsed);
            widest = Math.max(widest, label.measureText(label(day, letters)));
        }
        // Keep the daily budget dashed line visible with headroom even on low-usage weeks.
        if (summary.dailyBudgetGb > 0.0) {
            peak = Math.max(peak, summary.dailyBudgetGb) * 1.1;
        }
        // Large system fonts shrink only as far as needed to keep neighbours apart.
        float room = column - 2f * density;
        if (room > 0f && widest > room) label.setTextSize(labelSizePx * room / widest);

        float descent = label.descent();
        float line = Math.max(1f, density);
        float barBottom = h - (descent - label.ascent()) - 4f * density - line;
        if (barBottom <= 0f) return;
        boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;

        for (int i = 0; i < count; i++) {
            DailyBurnStore.DayBurn day = summary.days.get(i);
            float center = ((rtl ? count - 1 - i : i) + 0.5f) * column;
            boolean used = day.gbUsed > 0.0;
            float barHeight = used ? Math.max(2f * density, (float) (day.gbUsed / peak) * barBottom)
                    : 2f * density;
            fill.setColor(!used ? zeroColor
                    : DailyBurnStore.isOverBudget(day, summary.dailyBudgetGb) ? overColor
                    : day.isToday ? todayColor : dayColor);
            float r = Math.min(Math.min(4f * density, barWidth / 2f), barHeight);
            barRadii[0] = r;
            barRadii[1] = r;
            barRadii[2] = r;
            barRadii[3] = r;
            bar.rewind();
            bar.addRoundRect(center - barWidth / 2f, barBottom - barHeight,
                    center + barWidth / 2f, barBottom, barRadii, Path.Direction.CW);
            canvas.drawPath(bar, fill);
            label.setColor(day.isToday ? todayLabelColor : labelColor);
            label.setTypeface(UiKit.font(day.isToday ? UiKit.BOLD : UiKit.MEDIUM));
            canvas.drawText(label(day, letters), center, h - descent, label);
        }
        canvas.drawRect(0f, barBottom, w, barBottom + line, baseline);
        if (summary.dailyBudgetGb > 0.0 && peak > 0.0 && summary.dailyBudgetGb <= peak) {
            float y = Math.max(density / 2f,
                    barBottom - (float) (summary.dailyBudgetGb / peak) * barBottom);
            canvas.drawLine(0f, y, w, y, budget);
        }
    }

    private static String label(DailyBurnStore.DayBurn day, boolean letter) {
        return letter && day.shortLabel.length() > 1 ? day.shortLabel.substring(0, 1) : day.shortLabel;
    }
}
