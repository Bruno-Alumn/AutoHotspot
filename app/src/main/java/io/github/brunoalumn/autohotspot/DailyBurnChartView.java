// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.TypedValue;
import android.view.View;
import androidx.core.graphics.ColorUtils;

/** Seven daily usage bars with weekday labels, at a fixed height. */
final class DailyBurnChartView extends View {
    private static final float HEIGHT_DP = 68f;
    private static final float LABEL_SP = 11f;

    private final float density;
    private final int fixedHeightPx;
    private final float labelSizePx;
    private final int dayColor;
    private final int todayColor;
    private final int overColor;
    private final int labelColor;
    private final int todayLabelColor;
    private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint label = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
    private DailyBurnStore.BurnSummary summary;

    DailyBurnChartView(Context context) {
        super(context);
        density = getResources().getDisplayMetrics().density;
        fixedHeightPx = Math.round(HEIGHT_DP * density);
        labelSizePx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, LABEL_SP,
                getResources().getDisplayMetrics());
        todayColor = context.getColor(R.color.primary);
        // primary_container alone is almost the same shade as the track, so mix in some primary.
        dayColor = ColorUtils.blendARGB(
                context.getColor(R.color.primary_container), todayColor, 0.45f);
        overColor = context.getColor(R.color.warning);
        labelColor = context.getColor(R.color.on_surface_variant);
        todayLabelColor = context.getColor(R.color.on_surface);
        track.setColor(context.getColor(R.color.surface_subtle));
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
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), fixedHeightPx);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (summary == null || summary.days.isEmpty() || w <= 0 || h <= 0) return;

        int count = summary.days.size();
        float column = w / (float) count;
        float barWidth = Math.min(28f * density, column * 0.6f);
        double peak = 0.0;
        float widest = 0f;
        label.setTextSize(labelSizePx);
        label.setTypeface(UiKit.font(UiKit.BOLD));
        for (DailyBurnStore.DayBurn day : summary.days) {
            peak = Math.max(peak, day.gbUsed);
            widest = Math.max(widest, label.measureText(day.shortLabel));
        }
        // Large system fonts shrink only as far as needed to keep neighbours apart.
        float room = column - 2f * density;
        if (widest > room) label.setTextSize(labelSizePx * room / widest);

        float descent = label.descent();
        float barBottom = h - (descent - label.ascent()) - 4f * density;
        if (barBottom <= 0f) return;
        float radius = Math.min(4f * density, barWidth / 2f);
        boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;

        for (int i = 0; i < count; i++) {
            DailyBurnStore.DayBurn day = summary.days.get(i);
            float center = ((rtl ? count - 1 - i : i) + 0.5f) * column;
            float left = center - barWidth / 2f;
            float right = center + barWidth / 2f;
            canvas.drawRoundRect(left, 0f, right, barBottom, radius, radius, track);
            if (day.gbUsed > 0.0) {
                float barHeight = Math.max(2f * density, (float) (day.gbUsed / peak) * barBottom);
                fill.setColor(DailyBurnStore.isOverBudget(day, summary.dailyBudgetGb) ? overColor
                        : day.isToday ? todayColor : dayColor);
                float r = Math.min(radius, barHeight / 2f);
                canvas.drawRoundRect(left, barBottom - barHeight, right, barBottom, r, r, fill);
            }
            label.setColor(day.isToday ? todayLabelColor : labelColor);
            label.setTypeface(UiKit.font(day.isToday ? UiKit.BOLD : UiKit.MEDIUM));
            canvas.drawText(day.shortLabel, center, h - descent, label);
        }
    }
}
