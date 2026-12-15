package com.huawei.hms.flutter.map.map;

import android.graphics.Bitmap;
import android.graphics.Point;
import android.util.SparseArray;
import com.huawei.hms.maps.model.CameraPosition;
import com.huawei.hms.maps.HuaweiMap;
import com.huawei.hms.maps.Projection;
import com.huawei.hms.maps.model.LatLng;
import android.view.View;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** Non-interactive map textures. Map Kit moves them with the polygon in the same frame. */
final class TerritoryLabelLayout {
    private final View view;
    private final TerritoryLabelPainter painter;
    private List<Map<String, String>> content = Collections.emptyList();
    private final double density;
    private double[] layout = new double[0];
    private final SparseArray<Label> visible = new SparseArray<>();
    private int generation;
    // The GL compositor still locates each label on the ground plane of the rendered frame.
    // This transform only computes membership, scale and the Canvas fallback on the UI thread.
    private float referenceBearing = Float.NaN;
    private double referenceZoom, referencePixels, referenceUx, referenceUy;
    private double targetX, targetY;

    private final NewMassPointOverlay compositor;
    static final Label[] EMPTY = new Label[0];

    // The painter publishes immutable bitmaps. The main thread publishes scale. The map's rendering thread
    // projects just the anchor, never the corners of the screen-aligned quad.
    static final class Label {
        final double worldX, worldY;
        final float width, height;
        final Map<String, String> content;
        final Label icon;
        volatile float offsetY;
        volatile Bitmap bitmap;
        volatile float scale;
        float x, y; // Main thread Canvas fallback.
        int seen;

        Label(double x, double y, double width, double height, Map<String, String> content) {
            this.content = content;
            icon = content == null ? null : new Label(x, y, 66, 66, null);
            worldX = x + 0.5;
            worldY = y + 0.5;
            this.width = (float) width;
            this.height = (float) height;
        }
    }

    TerritoryLabelLayout(View view, double density, NewMassPointOverlay compositor) {
        this.view = view;
        this.density = density;
        this.compositor = compositor;
        this.painter = new TerritoryLabelPainter(view.getContext(), compositor::invalidateLabels);
    }

    void replace(double[] data, List<Map<String, String>> labels, HuaweiMap map) {
        if (data == null || labels == null || data.length < 6 || data.length != 2 + 4 * labels.size()) {
            if (visible.size() != 0) publishEmpty();
            content = Collections.emptyList();
            layout = new double[0];
            return;
        }
        layout = data;
        content = labels;
        // Retain existing textures for unchanged labels on a nearby-list refresh.
        for (int i = visible.size() - 1; i >= 0; i--) {
            int index = visible.keyAt(i);
            Label label = visible.valueAt(i);
            if (index >= labels.size() || label.worldX != data[2 + 4 * index] + 0.5
                    || label.worldY != data[3 + 4 * index] + 0.5 || label.width != data[0]
                    || label.height != data[1] || !label.content.equals(labels.get(index))) {
                visible.removeAt(i);
                membershipDirty = true;
            }
        }
        cameraChanged(map);
    }

    private boolean membershipDirty;

    private void publishEmpty() {
        visible.clear();
        compositor.setTerritoryLabels(EMPTY);
        painter.update(EMPTY);
        membershipDirty = false;
    }

    void setActive(boolean active) { painter.setActive(active); }

    void dispose() {
        if (visible.size() != 0) publishEmpty();
        painter.dispose();
        layout = new double[0];
        content = Collections.emptyList();
        invalidateProjection();
    }

    void invalidateProjection() {
        referenceBearing = Float.NaN;
    }

    void cameraChanged(HuaweiMap map) {
        if (map == null || layout.length < 6) return;
        cameraChanged(new CameraFrame(map, false));
    }

    void cameraChanged(CameraFrame frame) {
        if (layout.length < 6) return;
        double width = view.getWidth() / density, height = view.getHeight() / density;
        if (width <= 0 || height <= 0) return;
        CameraPosition camera = frame.position();
        if (camera == null) return;
        float zoom = camera.zoom;
        if (Float.isNaN(zoom) || Float.isInfinite(zoom)) return;
        double x0, y0, screenX, screenY, pixels, ux, uy;
        if (frame.moving && camera.tilt == 0 && camera.bearing == referenceBearing) {
            // A flat Mercator view with fixed bearing changes only by translation and 2^deltaZoom.
            // Always start from the current SDK target, including for an off-centre pinch.
            double factor = Math.pow(2, zoom - referenceZoom);
            x0 = camera.target.longitude / 360;
            y0 = NewMassPointIndex.worldY(camera.target.latitude) - 0.5;
            screenX = targetX;
            screenY = targetY;
            pixels = referencePixels * factor;
            ux = referenceUx * factor;
            uy = referenceUy * factor;
        } else {
            invalidateProjection();
            Projection projection = frame.projection();
            if (projection == null) return;
            int cx = (int) Math.round(width * density / 2);
            int cy = (int) Math.round(height * density / 2);
            int halfSpan = Math.max(1, cx / 2);
            LatLng a = projection.fromScreenLocation(new Point(cx - halfSpan, cy));
            LatLng b = projection.fromScreenLocation(new Point(cx + halfSpan, cy));
            if (a == null || b == null) return;
            x0 = a.longitude / 360;
            y0 = NewMassPointIndex.worldY(a.latitude) - 0.5;
            screenX = (cx - halfSpan) / density;
            screenY = cy / density;
            double vx = b.longitude / 360 - x0;
            vx -= Math.rint(vx);
            double vy = NewMassPointIndex.worldY(b.latitude) - 0.5 - y0;
            double length = Math.hypot(vx, vy);
            if (!(length > 0)) return;
            pixels = 2.0 * halfSpan / density / length;
            ux = vx / length * pixels;
            uy = vy / length * pixels;
            if (camera.tilt == 0 && length < 0.5 && !frame.moving && frame.positionUnchanged()) {
                double dx = camera.target.longitude / 360 - x0;
                dx -= Math.rint(dx);
                double dy = NewMassPointIndex.worldY(camera.target.latitude) - 0.5 - y0;
                targetX = screenX + dx * ux + dy * uy;
                targetY = screenY + dy * ux - dx * uy;
                referenceZoom = zoom;
                referencePixels = pixels;
                referenceUx = ux;
                referenceUy = uy;
                referenceBearing = camera.bearing;
            }
        }
        generation++;
        boolean changed = membershipDirty;
        boolean resized = false;
        for (int i = 2; i + 3 < layout.length; i += 4) {
            // HuaweiMap exposes a float zoom; compare both values at the SDK's precision.
            double delta = zoom - (float) layout[i + 2];
            if (delta < 0) continue;
            double dx = layout[i] - x0, dy = layout[i + 1] - y0;
            dx -= Math.rint(dx);
            double x = screenX + dx * ux + dy * uy;
            double y = screenY + dy * ux - dx * uy;
            // Half size at this territory's threshold, capped by the polygon's clearance.
            double scale = Math.min(delta >= 1 ? 1 : Math.pow(2, delta - 1), layout[i + 3] * pixels);
            if (!(scale > 0) || Math.abs(x - width / 2) * 2 >= width + layout[0] * scale
                    || Math.abs(y - height / 2) * 2 >= height + layout[1] * scale) continue;
            int index = (i - 2) / 4;
            Label label = visible.get(index);
            if (label == null) {
                label = new Label(layout[i], layout[i + 1], layout[0], layout[1], content.get(index));
                visible.put(index, label);
                changed = true;
            }
            label.seen = generation;
            float size = (float) (scale * density);
            if (Math.abs(size - label.scale) > label.scale * 0.0001f) {
                label.scale = label.icon.scale = size;
                resized = true;
            }
            label.x = label.icon.x = (float) (x * density);
            label.y = label.icon.y = (float) (y * density);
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
        membershipDirty = false;
        // Text stays in its own texture. Only the 66 dp icon changes between animation frames.
        Label[] labels = new Label[2 * visible.size()];
        for (int i = 0; i < visible.size(); i++) {
            labels[2 * i] = visible.valueAt(i);
            labels[2 * i + 1] = visible.valueAt(i).icon;
        }
        compositor.setTerritoryLabels(labels);
        painter.update(labels);
    }
}
