// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;

/** Four mobile-signal bars. The battery row beside it speaks the level for TalkBack. */
final class SignalBarsView extends View {
    private static final float BAR_DP = 3f;
    private static final float GAP_DP = 1.5f;
    private static final float[] HEIGHTS_DP = {4f, 7f, 10f, 13f};

    private final float density;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int onColor;
    private final int offColor;
    private final int weakColor;
    private int bars;

    SignalBarsView(Context context) {
        super(context);
        density = getResources().getDisplayMetrics().density;
        onColor = context.getColor(R.color.on_surface_variant);
        offColor = context.getColor(R.color.surface_subtle);
        weakColor = context.getColor(R.color.warning);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    void setBars(int bars) {
        if (this.bars == bars) return;
        this.bars = bars;
        invalidate();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int count = HEIGHTS_DP.length;
        setMeasuredDimension(
                (int) Math.ceil((count * BAR_DP + (count - 1) * GAP_DP) * density),
                (int) Math.ceil(HEIGHTS_DP[count - 1] * density));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
        if (rtl) {
            canvas.save();
            canvas.scale(-1f, 1f, getWidth() / 2f, 0f);
        }
        float radius = density;
        for (int i = 0; i < HEIGHTS_DP.length; i++) {
            float left = i * (BAR_DP + GAP_DP) * density;
            paint.setColor(i >= bars ? offColor : bars <= 1 ? weakColor : onColor);
            canvas.drawRoundRect(left, getHeight() - HEIGHTS_DP[i] * density,
                    left + BAR_DP * density, getHeight(), radius, radius, paint);
        }
        if (rtl) canvas.restore();
    }
}
