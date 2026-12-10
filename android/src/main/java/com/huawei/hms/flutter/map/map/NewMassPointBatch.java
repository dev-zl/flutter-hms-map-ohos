package com.huawei.hms.flutter.map.map;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Shader;
import android.os.Build;

/** Four screen-space vertices and six indices per dot; all ARGB styles share one alpha mask. */
final class NewMassPointBatch implements NewMassPointIndex.Sink {
    private static final int CAPACITY = 1024;
    private static final int TEXTURE_SIZE = 64;
    private final float[] vertices = new float[CAPACITY * 8];
    private final float[] uv = new float[CAPACITY * 8];
    private final int[] colors = new int[CAPACITY * 4];
    private final short[] indices = new short[CAPACITY * 6];
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint legacyPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private Canvas canvas;
    private int count;
    private boolean useMesh;

    NewMassPointBatch() {
        Bitmap mask = Bitmap.createBitmap(TEXTURE_SIZE, TEXTURE_SIZE, Bitmap.Config.ARGB_8888);
        Paint circle = new Paint(Paint.ANTI_ALIAS_FLAG);
        circle.setColor(Color.WHITE);
        int half = TEXTURE_SIZE / 2;
        new Canvas(mask).drawCircle(half, half, half, circle);
        paint.setShader(new BitmapShader(mask, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP));
        legacyPaint.setStrokeCap(Paint.Cap.ROUND);
        for (int i = 0; i < CAPACITY; i++) {
            int u = i * 8, k = i * 6;
            short v = (short) (i * 4);
            uv[u + 2] = uv[u + 4] = uv[u + 5] = uv[u + 7] = TEXTURE_SIZE;
            indices[k] = indices[k + 3] = v;
            indices[k + 1] = (short) (v + 1);
            indices[k + 2] = indices[k + 4] = (short) (v + 2);
            indices[k + 5] = (short) (v + 3);
        }
    }

    void draw(Canvas target, NewMassPointIndex index, NewMassPointProjection frame) {
        canvas = target;
        useMesh = Build.VERSION.SDK_INT >= 29 || !target.isHardwareAccelerated();
        try {
            index.draw(frame, this);
            flush();
        } finally {
            count = 0;
            canvas = null;
        }
    }

    @Override public void dot(float x, float y, float radius, int color) {
        if (useMesh) {
            int i = count * 8, c = count * 4;
            vertices[i] = vertices[i + 6] = x - radius;
            vertices[i + 1] = vertices[i + 3] = y - radius;
            vertices[i + 2] = vertices[i + 4] = x + radius;
            vertices[i + 5] = vertices[i + 7] = y + radius;
            colors[c] = colors[c + 1] = colors[c + 2] = colors[c + 3] = color;
        } else {
            // Older HWUI versions support drawPoints, grouped by radius and color.
            if (legacyPaint.getColor() != color || legacyPaint.getStrokeWidth() != radius * 2) {
                flush();
                legacyPaint.setColor(color);
                legacyPaint.setStrokeWidth(radius * 2);
            }
            vertices[count * 2] = x;
            vertices[count * 2 + 1] = y;
        }
        if (++count == CAPACITY) flush();
    }

    private void flush() {
        if (count == 0) return;
        if (useMesh) {
            canvas.drawVertices(Canvas.VertexMode.TRIANGLES, count * 8, vertices, 0, uv, 0,
                    colors, 0, indices, 0, count * 6, paint);
        } else {
            canvas.drawPoints(vertices, 0, count * 2, legacyPaint);
        }
        count = 0;
    }
}
