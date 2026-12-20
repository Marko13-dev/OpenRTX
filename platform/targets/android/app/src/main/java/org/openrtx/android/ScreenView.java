/*
 * SPDX-FileCopyrightText: Copyright 2020-2026 OpenRTX Contributors
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.openrtx.android;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.util.AttributeSet;
import android.view.View;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Shows the OpenRTX framebuffer, scaled up without smoothing. */
public final class ScreenView extends View {
    private final int width = NativeBridge.nativeScreenWidth();
    private final int height = NativeBridge.nativeScreenHeight();
    private final Bitmap bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565);
    private final ByteBuffer frame =
        ByteBuffer.allocateDirect(width * height * 2)
            .order(ByteOrder.nativeOrder());
    private final Paint paint = new Paint();
    private final Rect src = new Rect(0, 0, width, height);
    private final Rect dst = new Rect();
    private int backlight = 100;

    public ScreenView(Context context, AttributeSet attrs) {
        super(context, attrs);
        paint.setFilterBitmap(false);
    }

    /** Fetch the current frame; call on the UI thread. */
    public void update(OpenRtxService service) {
        frame.rewind();
        if (service.getFrame(frame)) {
            frame.rewind();
            bitmap.copyPixelsFromBuffer(frame);
            invalidate();
        }
    }

    public void setBacklight(int level) {
        backlight = level;
        invalidate();
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec);
        setMeasuredDimension(w, (w * height) / width);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        dst.set(0, 0, getWidth(), getHeight());
        canvas.drawBitmap(bitmap, src, dst, paint);
        // Dim the screen as the radio backlight would.
        int shade = 255 - (Math.max(10, backlight) * 255) / 100;
        canvas.drawColor(Color.argb(shade, 0, 0, 0));
    }
}
