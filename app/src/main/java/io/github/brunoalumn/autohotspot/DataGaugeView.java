// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

/** Segmented data gauge with a partial boundary segment and an optional billing-cycle marker. */
final class DataGaugeView extends View {
    private static final long ANIM_MS = 350L;

    private final int fixedHeightPx;
    private final float density;
    private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint marker = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float target = -1f;
    private float shown;
    private float pace = -1f;
    private ValueAnimator animator;

    DataGaugeView(Context context) {
        this(context, Math.round(8f * context.getResources().getDisplayMetrics().density));
    }

    DataGaugeView(Context context, int fixedHeightPx) {
        super(context);
        this.fixedHeightPx = Math.max(1, fixedHeightPx);
        density = getResources().getDisplayMetrics().density;
        track.setColor(context.getColor(R.color.surface_subtle));
        marker.setColor(context.getColor(R.color.on_surface));
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
    }

    void setTrackColor(int color) {
        track.setColor(color);
        invalidate();
    }

    void setData(double fraction, int fillColor, String description) {
        fill.setColor(fillColor);
        setContentDescription(description);
        invalidate();
        float next = (float) Math.max(0.0, Math.min(1.0, fraction));
        if (next == target) return;
        boolean first = target < 0f;
        target = next;
        if (animator != null) animator.cancel();
        // The first value appears in place: cached numbers must be right on frame one.
        if (first || !isAttachedToWindow() || !ValueAnimator.areAnimatorsEnabled()) {
            shown = next;
            return;
        }
        animator = ValueAnimator.ofFloat(shown, next);
        animator.setDuration(ANIM_MS);
        animator.setInterpolator(new DecelerateInterpolator());
        animator.addUpdateListener(a -> {
            shown = (float) a.getAnimatedValue();
            invalidate();
        });
        animator.start();
    }

    /** Share of the billing cycle left (0..1); a negative value hides the marker. */
    void setPaceMarker(float cycleFraction) {
        float next = cycleFraction < 0f ? -1f : Math.min(1f, cycleFraction);
        if (next == pace) return;
        pace = next;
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
        if (w <= 0 || h <= 0) return;
        boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
        if (rtl) {
            canvas.save();
            canvas.scale(-1f, 1f, w / 2f, 0f);
        }

        int count = w < 260f * density ? 12 : 20;
        float gap = 3f * density;
        float segment = (w - gap * (count - 1)) / count;
        float radius = Math.min(3f * density, h / 2f);
        float filled = shown * count;
        for (int i = 0; i < count; i++) {
            float left = i * (segment + gap);
            canvas.drawRoundRect(left, 0, left + segment, h, radius, radius, track);
            float part = Math.min(1f, filled - i);
            // The epsilon only absorbs float error between segments, never real remaining data.
            if (part <= (i == 0 ? 0f : 0.0005f)) continue;
            float width = Math.min(segment, Math.max(2f * density, part * segment));
            canvas.save();
            canvas.clipRect(left, 0, left + width, h);
            canvas.drawRoundRect(left, 0, left + segment, h, radius, radius, fill);
            canvas.restore();
        }
        if (pace >= 0f) {
            float tick = 2f * density;
            float x = Math.max(0f, Math.min(w - tick, pace * w - tick / 2f));
            canvas.drawRect(x, 0, x + tick, h, marker);
        }
        if (rtl) canvas.restore();
    }

    @Override
    protected void onDetachedFromWindow() {
        if (animator != null) animator.cancel();
        shown = Math.max(0f, target);
        super.onDetachedFromWindow();
    }
}
