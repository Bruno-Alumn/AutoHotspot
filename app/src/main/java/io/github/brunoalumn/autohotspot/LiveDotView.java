// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

/** 8dp status dot in a 16dp box; the text beside it carries the meaning for TalkBack. */
final class LiveDotView extends View {
    enum State { LIVE, CHECKING, CACHED, HIDDEN }

    private static final long PULSE_MS = 900L;
    private static final int LIVE_PULSES = 3;

    private final float density;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private State state = State.HIDDEN;
    private float pulse = 1f;
    private ValueAnimator animator;

    LiveDotView(Context context) {
        super(context);
        density = getResources().getDisplayMetrics().density;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        setVisibility(GONE);
    }

    void setState(State next) {
        if (next == state) return;
        state = next;
        setVisibility(next == State.HIDDEN ? GONE : VISIBLE);
        restartPulse();
        invalidate();
    }

    private void restartPulse() {
        stopPulse();
        if (state != State.LIVE && state != State.CHECKING) return;
        if (!isAttachedToWindow() || !ValueAnimator.areAnimatorsEnabled()) return;
        animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(PULSE_MS);
        animator.setRepeatCount(state == State.LIVE ? LIVE_PULSES - 1 : ValueAnimator.INFINITE);
        animator.setInterpolator(new DecelerateInterpolator());
        animator.addUpdateListener(a -> {
            pulse = (float) a.getAnimatedValue();
            invalidate();
        });
        animator.start();
    }

    private void stopPulse() {
        if (animator != null) {
            animator.cancel();
            animator = null;
        }
        pulse = 1f;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int size = Math.round(16f * density);
        setMeasuredDimension(size, size);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float cx = getWidth() / 2f;
        float cy = getHeight() / 2f;
        float r = 4f * density;
        if (state == State.CACHED) {
            float stroke = 1.5f * density;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(stroke);
            paint.setColor(getContext().getColor(R.color.outline));
            canvas.drawCircle(cx, cy, r - stroke / 2f, paint);
            return;
        }
        if (state == State.HIDDEN) return;
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(getContext().getColor(
                state == State.LIVE ? R.color.success : R.color.primary));
        if (pulse < 1f) {
            paint.setAlpha(Math.round(110f * (1f - pulse)));
            canvas.drawCircle(cx, cy, r + 4f * density * pulse, paint);
            paint.setAlpha(255);
        }
        canvas.drawCircle(cx, cy, r, paint);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        restartPulse();
    }

    @Override
    public void onVisibilityAggregated(boolean isVisible) {
        super.onVisibilityAggregated(isVisible);
        if (isVisible) restartPulse();
        else stopPulse();
    }

    @Override
    protected void onDetachedFromWindow() {
        stopPulse();
        super.onDetachedFromWindow();
    }
}
