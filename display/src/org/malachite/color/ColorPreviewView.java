/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.malachite.color;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.view.View;

/** Rounded colour-wheel / swatch preview banner at the top of Advanced settings. */
final class ColorPreviewView extends View {
    private static final int[] WHEEL_COLORS = {
            0xFFFF3B30, // red
            0xFFFF9500, // orange
            0xFFFFCC00, // yellow
            0xFF34C759, // green
            0xFF00C7BE, // teal
            0xFF007AFF, // blue
            0xFF5856D6, // indigo
            0xFFAF52DE, // purple
            0xFFFF2D55, // pink
            0xFFFF3B30, // back to red
    };

    private static final int[] SWATCH_COLORS = {
            0xFFE53935, 0xFFFB8C00, 0xFFFDD835, 0xFF43A047,
            0xFF00ACC1, 0xFF1E88E5, 0xFF5E35B1, 0xFFD81B60,
            0xFFF1C6A8, 0xFFD7A07B, 0xFFA36B49, 0xFF5E3A24,
    };

    private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path mClip = new Path();
    private final RectF mBounds = new RectF();
    private final float mCornerRadius;

    ColorPreviewView(Context context) {
        super(context);
        mCornerRadius = 20f * context.getResources().getDisplayMetrics().density;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        if (w <= 0 || h <= 0) return;

        mBounds.set(0, 0, w, h);
        mClip.reset();
        mClip.addRoundRect(mBounds, mCornerRadius, mCornerRadius, Path.Direction.CW);
        canvas.save();
        canvas.clipPath(mClip);

        // Background neutral gradient
        mPaint.setShader(new LinearGradient(
                0, 0, w, h, 0xFF1A1A1F, 0xFF2B2B32, Shader.TileMode.CLAMP));
        canvas.drawRect(mBounds, mPaint);

        // Radial colour-pencil style fan (18 wedges around centre)
        float cx = w * 0.5f;
        float cy = h * 0.5f;
        float radius = Math.max(w, h) * 0.72f;
        mPaint.setShader(new SweepGradient(cx, cy, WHEEL_COLORS, null));
        canvas.drawCircle(cx, cy, radius, mPaint);

        // Soft bright center highlight
        mPaint.setShader(null);
        mPaint.setColor(0x28FFFFFF);
        canvas.drawCircle(cx, cy, Math.min(w, h) * 0.22f, mPaint);

        // Crisp radial wedge dividers
        mPaint.setColor(0x38000000);
        mPaint.setStrokeWidth(2f);
        int wedges = 18;
        for (int i = 0; i < wedges; i++) {
            double ang = (2.0 * Math.PI * i) / wedges;
            canvas.drawLine(cx, cy,
                    cx + (float) Math.cos(ang) * radius,
                    cy + (float) Math.sin(ang) * radius, mPaint);
        }

        // Bottom strip of primary + skin-tone swatches for visual calibration check
        float stripH = h * 0.22f;
        float sw = w / SWATCH_COLORS.length;
        for (int i = 0; i < SWATCH_COLORS.length; i++) {
            mPaint.setColor(SWATCH_COLORS[i]);
            canvas.drawRect(i * sw, h - stripH, (i + 1) * sw + 1f, h, mPaint);
        }

        // Hairline white border on bottom strip
        mPaint.setColor(Color.argb(60, 255, 255, 255));
        mPaint.setStrokeWidth(1.5f);
        canvas.drawLine(0, h - stripH, w, h - stripH, mPaint);

        canvas.restore();
    }
}
