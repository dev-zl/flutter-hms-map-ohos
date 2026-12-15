package com.huawei.hms.flutter.map.map;

import android.graphics.Bitmap;
import android.graphics.Point;
import android.util.SparseArray;
import com.huawei.hms.maps.model.CameraPosition;
import com.huawei.hms.maps.HuaweiMap;
import com.huawei.hms.maps.Projection;
import com.huawei.hms.maps.model.LatLng;
import io.flutter.plugin.common.MethodChannel;
import java.nio.ByteBuffer;

/** Non-interactive map textures. Map Kit moves them with the polygon in the same frame. */
final class TerritoryLabelLayout {
    private final MethodChannel channel;
    private final double density;
    private double[] layout = new double[0];
    private final SparseArray<Label> visible = new SparseArray<>();
    private int generation;

    private final NewMassPointOverlay compositor;
    static final Label[] EMPTY = new Label[0];

    // Main thread publishes the bitmap and scale. The map's rendering thread
    // projects just the anchor, never the corners of the screen-aligned quad.
    static final class Label {
        final double worldX, worldY;
        final float width, height;
        volatile Bitmap bitmap;
        volatile float scale;
        float x, y; // Main thread Canvas fallback.
        int seen;

        Label(double x, double y, double width, double height) {
            worldX = x + 0.5;
            worldY = y + 0.5;
            this.width = (float) width;
            this.height = (float) height;
        }
    }

    TerritoryLabelLayout(MethodChannel channel, double density, NewMassPointOverlay compositor) {
        this.channel = channel;
        this.density = density;
        this.compositor = compositor;
    }

    void replace(double[] data, HuaweiMap map) {
        dispose();
        if (data == null || data.length < 9 || (data.length - 5) % 4 != 0) return;
        layout = data;
        cameraChanged(map);
    }

    void dispose() {
        if (visible.size() != 0) compositor.setTerritoryLabels(EMPTY);
        visible.clear();
        layout = new double[0];
    }

    void updateImage(HuaweiMap map, int revision, int index, int width, int height, byte[] rgba) {
        if (map == null || layout.length == 0 || layout[0] != revision || rgba == null
                || width <= 0 || height <= 0 || width > 2048 || height > 2048 || rgba.length != width * height * 4) return;
        Label label = visible.get(index);
        if (label == null) return;
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        bitmap.setDensity(Bitmap.DENSITY_NONE);
        bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(rgba));
        label.bitmap = bitmap;
        compositor.invalidateLabels();
    }

    void cameraChanged(HuaweiMap map) {
        if (map == null || layout.length < 9) return;
        CameraPosition camera = map.getCameraPosition();
        if (camera == null) return;
        float zoom = camera.zoom;
        Projection projection = map.getProjection();
        if (projection == null || Float.isNaN(zoom) || Float.isInfinite(zoom)) return;
        // Tilt is disabled. Two samples give the true bearing and scale including map padding.
        int cx = (int) Math.round(layout[1] * density / 2);
        int cy = (int) Math.round(layout[2] * density / 2);
        int halfSpan = Math.max(1, cx / 2);
        LatLng a = projection.fromScreenLocation(new Point(cx - halfSpan, cy));
        LatLng b = projection.fromScreenLocation(new Point(cx + halfSpan, cy));
        if (a == null || b == null) return;
        double x0 = a.longitude / 360;
        double y0 = NewMassPointIndex.worldY(a.latitude) - 0.5;
        double vx = b.longitude / 360 - x0;
        vx -= Math.rint(vx);
        double vy = NewMassPointIndex.worldY(b.latitude) - 0.5 - y0;
        double length = Math.hypot(vx, vy);
        if (!(length > 0)) return;
        double pixels = 2.0 * halfSpan / density / length;
        double ux = vx / length * pixels, uy = vy / length * pixels;
        generation++;
        boolean changed = false;
        boolean resized = false;
        for (int i = 5; i + 3 < layout.length; i += 4) {
            // HuaweiMap exposes a float zoom; compare both values at the SDK's precision.
            double delta = zoom - (float) layout[i + 2];
            if (delta < 0) continue;
            double dx = layout[i] - x0, dy = layout[i + 1] - y0;
            dx -= Math.rint(dx);
            double x = (cx - halfSpan) / density + dx * ux + dy * uy;
            double y = cy / density + dy * ux - dx * uy;
            // Half size at this territory's threshold, capped by the polygon's clearance.
            double scale = Math.min(delta >= 1 ? 1 : Math.pow(2, delta - 1), layout[i + 3] * pixels);
            if (!(scale > 0) || Math.abs(x - layout[1] / 2) * 2 >= layout[1] + layout[3] * scale
                    || Math.abs(y - layout[2] / 2) * 2 >= layout[2] + layout[4] * scale) continue;
            int index = (i - 5) / 4;
            Label label = visible.get(index);
            if (label == null) {
                label = new Label(layout[i], layout[i + 1], layout[3], layout[4]);
                visible.put(index, label);
                changed = true;
            }
            label.seen = generation;
            float size = (float) (scale * density);
            if (Math.abs(size - label.scale) > label.scale * 0.0001f) {
                label.scale = size;
                resized = true;
            }
            label.x = (float) (x * density);
            label.y = (float) (y * density);
        }
        for (int i = visible.size() - 1; i >= 0; i--) {
            Label label = visible.valueAt(i);
            if (label.seen != generation) {
                visible.removeAt(i);
                changed = true;
            }
        }
        if (!changed) {
            // A static label also needs the final size after the last camera callback.
            if (resized) compositor.invalidateLabels();
            return;
        }
        Label[] labels = new Label[visible.size()];
        int[] membership = new int[labels.length + 1];
        membership[0] = (int) layout[0];
        for (int i = 0; i < labels.length; i++) {
            labels[i] = visible.valueAt(i);
            membership[i + 1] = visible.keyAt(i);
        }
        compositor.setTerritoryLabels(labels);
        channel.invokeMethod("territoryLabels#visible", membership);
    }
}
