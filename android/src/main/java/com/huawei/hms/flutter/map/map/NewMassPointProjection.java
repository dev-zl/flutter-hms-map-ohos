package com.huawei.hms.flutter.map.map;

import android.graphics.Matrix;
import android.graphics.Point;
import android.graphics.PointF;

import com.huawei.hms.maps.HuaweiMap;
import com.huawei.hms.maps.Projection;
import com.huawei.hms.maps.model.CameraPosition;
import com.huawei.hms.maps.model.LatLng;
import com.huawei.hms.maps.model.VisibleRegion;

/** Mercator-to-screen projection calibrated to this native map and viewport. */
final class NewMassPointProjection {
    private final Matrix transform = new Matrix();
    private final Matrix inverse = new Matrix();
    private final float[] clip = new float[8];
    private boolean bounded;
    private double left, right, top, bottom, cellWidth;
    private final LatLng[] corners = new LatLng[4];
    private final double[] x = new double[4], y = new double[4];
    private final PointF sample = new PointF();
    private final float[] ground = new float[8], screen = new float[8], m = new float[9];
    private double originX, originY, scale;
    private float width, height, density;
    private boolean flatCalibrated;
    private double baseZoom, baseScale, bearingAdjustment, anchorX, anchorY;
    int firstWorld, lastWorld;

    void invalidateCalibration() {
        flatCalibrated = false;
    }

    // Called immediately after the SDK renders its base map, on that same GL thread.
    // Sample the ground plane of this frame, including the current gesture pivot and map padding.
    boolean updateRendered(com.huawei.map.MapController controller, int width, int height, float density) {
        if (width < 4 || height < 4) return false;
        this.width = width;
        this.height = height;
        this.density = density;
        int dx = Math.min(256, width / 4), dy = Math.min(256, height / 4);
        for (int i = 0; i < 4; i++) {
            float screenY = height / 2f + ((i & 2) == 0 ? -dy : dy);
            // The engine's native ground lookup uses the GL bottom-left origin.
            sample.set(width / 2f + ((i & 1) == 0 ? -dx : dx), height - screenY);
            com.huawei.map.mapapi.model.LatLng ll = controller.screenPositionToLngLat(sample);
            if (ll == null || !(ll.latitude >= -90 && ll.latitude <= 90)) return false;
            double worldX = (ll.longitude + 180) / 360;
            x[i] = i == 0 ? worldX : worldX + Math.rint(x[0] - worldX);
            y[i] = NewMassPointIndex.worldY(ll.latitude);
            screen[2 * i] = sample.x;
            screen[2 * i + 1] = screenY;
        }
        return fitGroundPlane();
    }

    boolean update(HuaweiMap map, int width, int height, float density) {
        if (width < 4 || height < 4) return false;
        if (this.width != width || this.height != height || this.density != density) flatCalibrated = false;
        this.width = width;
        this.height = height;
        this.density = density;
        CameraPosition camera = map.getCameraPosition();
        if (camera == null) return false;
        if (camera.tilt == 0) {
            if (!flatCalibrated && !calibrateFlat(map.getProjection(), camera)) return false;
            // Pan, bearing and fractional zoom are a similarity transform on the Mercator plane.
            // No screen-to-ground SDK calls are needed on this hot path.
            originX = (camera.target.longitude + 180) / 360;
            originY = NewMassPointIndex.worldY(camera.target.latitude);
            scale = baseScale * Math.pow(2, camera.zoom - baseZoom);
            double angle = Math.toRadians(camera.bearing) + bearingAdjustment;
            m[0] = m[4] = (float) Math.cos(angle);
            m[3] = (float) Math.sin(angle);
            m[1] = -m[3];
            m[2] = (float) anchorX;
            m[5] = (float) anchorY;
            m[6] = m[7] = 0;
            m[8] = 1;
            transform.setValues(m);
            double extent = (Math.max(Math.abs(anchorX), Math.abs(width - anchorX))
                    + Math.max(Math.abs(anchorY), Math.abs(height - anchorY))) / scale;
            firstWorld = (int) Math.floor(originX - extent) - 1;
            lastWorld = (int) Math.floor(originX + extent) + 1;
            return true;
        }
        Projection projection = map.getProjection();
        if (projection == null) return false;
        VisibleRegion region = projection.getVisibleRegion();
        if (region == null) return false;
        corners[0] = region.farLeft;
        corners[1] = region.farRight;
        corners[2] = region.nearLeft;
        corners[3] = region.nearRight;
        for (int i = 0; i < 4; i++) {
            LatLng ll = corners[i];
            if (ll == null) return false;
            double worldX = (ll.longitude + 180) / 360;
            x[i] = worldX + Math.rint((camera.target.longitude + 180) / 360 - worldX);
            y[i] = NewMassPointIndex.worldY(ll.latitude);
            screen[2 * i] = (i & 1) == 0 ? 0 : width;
            screen[2 * i + 1] = (i & 2) == 0 ? 0 : height;
        }
        return fitGroundPlane();
    }

    private boolean fitGroundPlane() {
        originX = x[0];
        originY = y[0];
        double span = 0;
        for (int i = 1; i < 4; i++) {
            span = Math.max(span, Math.max(Math.abs(x[i] - originX), Math.abs(y[i] - originY)));
        }
        if (!(span > 0)) return false;
        scale = 1 / span;
        for (int i = 0; i < 4; i++) {
            ground[2 * i] = (float) ((x[i] - originX) * scale);
            ground[2 * i + 1] = (float) ((y[i] - originY) * scale);
        }
        if (!transform.setPolyToPoly(ground, 0, screen, 0, 4)) return false;
        transform.getValues(m);
        // Include adjacent worlds for wraps. A wide, low-zoom viewport can show more than one.
        firstWorld = (int) Math.floor(Math.min(Math.min(x[0], x[1]), Math.min(x[2], x[3]))) - 1;
        lastWorld = (int) Math.floor(Math.max(Math.max(x[0], x[1]), Math.max(x[2], x[3]))) + 1;
        return true;
    }

    private boolean calibrateFlat(Projection projection, CameraPosition camera) {
        if (projection == null) return false;
        int cx = (int) width / 2, cy = (int) height / 2;
        int dx = Math.min(128, (int) width / 3);
        LatLng west = projection.fromScreenLocation(new Point(cx - dx, cy));
        LatLng east = projection.fromScreenLocation(new Point(cx + dx, cy));
        if (west == null || east == null) return false;
        double vx = (east.longitude - west.longitude) / 360;
        vx -= Math.rint(vx);
        double vy = NewMassPointIndex.worldY(east.latitude) - NewMassPointIndex.worldY(west.latitude);
        double length = Math.hypot(vx, vy);
        if (!(length > 0)) return false;
        baseScale = (2.0 * dx) / length;
        baseZoom = camera.zoom;
        double angle = Math.atan2(-vy, vx);
        bearingAdjustment = angle - Math.toRadians(camera.bearing);
        double tx = (camera.target.longitude - west.longitude) / 360;
        tx -= Math.rint(tx);
        double ty = NewMassPointIndex.worldY(camera.target.latitude) - NewMassPointIndex.worldY(west.latitude);
        anchorX = cx - dx + baseScale * (Math.cos(angle) * tx - Math.sin(angle) * ty);
        anchorY = cy + baseScale * (Math.sin(angle) * tx + Math.cos(angle) * ty);
        flatCalibrated = true;
        return true;
    }

    // Invert once per frame. Most queries then need only an AABB and a world-space
    // LOD cutoff. The final sprite center is always projected with the exact matrix.
    void prepare(double radius) {
        bounded = false;
        if (!transform.invert(inverse)) return;
        float pad = (float) (radius * density);
        clip[0] = clip[4] = -pad;
        clip[1] = clip[3] = -pad;
        clip[2] = clip[6] = width + pad;
        clip[5] = clip[7] = height + pad;
        inverse.mapPoints(clip);
        left = top = Double.POSITIVE_INFINITY;
        right = bottom = Double.NEGATIVE_INFINITY;
        double minW = Double.POSITIVE_INFINITY;
        for (int i = 0; i < 8; i += 2) {
            double u = clip[i], v = clip[i + 1];
            double w = m[6] * u + m[7] * v + m[8];
            if (!(w > 0)) return;  // Expanded frustum crosses the horizon.
            minW = Math.min(minW, w);
            double px = originX + u / scale, py = originY + v / scale;
            left = Math.min(left, px);
            right = Math.max(right, px);
            top = Math.min(top, py);
            bottom = Math.max(bottom, py);
        }
        // Bound the screen-space derivative throughout the visible ground plane.
        double dx = Math.max(derivative(0, -pad), derivative(0, width + pad));
        double dy = Math.max(derivative(3, -pad), derivative(3, height + pad));
        cellWidth = 16 * density * minW / (scale * Math.max(dx, dy));
        bounded = true;
    }

    private double derivative(int row, float screenCoordinate) {
        return Math.abs(m[row] - screenCoordinate * m[6]) + Math.abs(m[row + 1] - screenCoordinate * m[7]);
    }

    // 0 outside the frame, 1 use the representative, 2 descend into the node.
    int detail(double worldX, double worldY, double size, double radius) {
        if (bounded) {
            if (worldX > right || worldY > bottom || worldX + size < left || worldY + size < top) return 0;
            return size <= cellWidth ? 1 : 2;
        }
        double half = size * scale * 0.5;
        double u = (worldX - originX) * scale + half;
        double v = (worldY - originY) * scale + half;
        double w = m[6] * u + m[7] * v + m[8];
        double rw = (Math.abs(m[6]) + Math.abs(m[7])) * half;
        if (w + rw <= 0) return 0;
        if (w - rw <= 0) return 2;
        double cx = (m[0] * u + m[1] * v + m[2]) / w;
        double cy = (m[3] * u + m[4] * v + m[5]) / w;
        // Bound the perspective displacement from the projected center using the
        // minimum homogeneous denominator anywhere inside this square.
        double k = half / (w - rw);
        double rx = (Math.abs(m[0] - cx * m[6]) + Math.abs(m[1] - cx * m[7])) * k;
        double ry = (Math.abs(m[3] - cy * m[6]) + Math.abs(m[4] - cy * m[7])) * k;
        double pad = radius * density;
        if (cx + rx < -pad || cy + ry < -pad || cx - rx > width + pad || cy - ry > height + pad) return 0;
        return Math.max(rx, ry) <= 8 * density ? 1 : 2;
    }

    // The label quad remains horizontal even when the ground plane rotates.
    boolean labelCenter(double worldX, double worldY, float[] center) {
        double dx = worldX - originX;
        double u = (dx - Math.rint(dx)) * scale, v = (worldY - originY) * scale;
        double w = m[6] * u + m[7] * v + m[8];
        if (w <= 0) return false;
        center[0] = (float) ((m[0] * u + m[1] * v + m[2]) / w);
        center[1] = (float) ((m[3] * u + m[4] * v + m[5]) / w);
        return true;
    }

    void emit(double worldX, double worldY, double radius, int color, double verticalOffset, NewMassPointIndex.Sink sink) {
        double u = (worldX - originX) * scale, v = (worldY - originY) * scale;
        double w = m[6] * u + m[7] * v + m[8];
        if (w <= 0) return;
        float px = (float) ((m[0] * u + m[1] * v + m[2]) / w);
        float py = (float) ((m[3] * u + m[4] * v + m[5]) / w + verticalOffset * density);
        float r = (float) (radius * density);
        if (px >= -r && py >= -r && px <= width + r && py <= height + r) sink.dot(px, py, r, color);
    }
}
