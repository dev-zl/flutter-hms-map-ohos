package com.huawei.hms.flutter.map.map;

import com.huawei.hms.maps.HuaweiMap;
import com.huawei.hms.maps.Projection;
import com.huawei.hms.maps.model.CameraPosition;
import com.huawei.hms.maps.model.LatLng;
import com.huawei.hms.maps.model.LatLngBounds;

/** Lazily shares SDK reads for one synchronous camera callback. Never retained across frames. */
public final class CameraFrame {
    private final HuaweiMap map;
    final boolean moving;
    private CameraPosition position;
    private Projection projection;

    public CameraFrame(HuaweiMap map, boolean moving) {
        this.map = map;
        this.moving = moving;
    }

    public CameraPosition position() {
        if (position == null) position = map.getCameraPosition();
        return position;
    }

    // Samples taken on either side of a native camera update must not become the reference.
    boolean positionUnchanged() {
        return position != null && position.equals(map.getCameraPosition());
    }

    public Projection projection() {
        if (projection == null) projection = map.getProjection();
        return projection;
    }

    /** Geographic offsets from the SDK target at rest, including asymmetric padding. */
    public static final class Viewport {
        private float bearing = Float.NaN;
        private double zoom, west, east, south, north;

        public void reset() {
            bearing = Float.NaN;
        }

        private void calibrate(CameraPosition camera, LatLngBounds bounds) {
            reset();
            if (camera == null || camera.tilt != 0 || bounds == null) return;
            LatLng sw = bounds.southwest, ne = bounds.northeast;
            if (sw.latitude <= -85 || ne.latitude >= 85 || !bounds.contains(camera.target)
                    || ne.longitude <= sw.longitude || ne.longitude - sw.longitude >= 180) return;
            double y = NewMassPointIndex.worldY(camera.target.latitude);
            west = sw.longitude - camera.target.longitude;
            east = ne.longitude - camera.target.longitude;
            south = NewMassPointIndex.worldY(sw.latitude) - y;
            north = NewMassPointIndex.worldY(ne.latitude) - y;
            zoom = camera.zoom;
            bearing = camera.bearing;
        }

        private static double latitude(double worldY) {
            return Math.toDegrees(Math.atan(Math.sinh((1 - 2 * worldY) * Math.PI)));
        }

        public LatLngBounds bounds(CameraFrame frame) {
            CameraPosition camera = frame.position();
            if (frame.moving && camera != null && camera.tilt == 0 && camera.bearing == bearing) {
                double factor = Math.pow(2, zoom - camera.zoom);
                double left = camera.target.longitude + west * factor;
                double right = camera.target.longitude + east * factor;
                double y = NewMassPointIndex.worldY(camera.target.latitude);
                double bottom = y + south * factor;
                double top = y + north * factor;
                // Wraps, polar clipping and tilted views need the SDK's exact bounds.
                if (left > -180 && right < 180 && right - left < 180 && top > 0 && bottom < 1) {
                    return new LatLngBounds(new LatLng(latitude(bottom), left), new LatLng(latitude(top), right));
                }
            }
            LatLngBounds bounds = frame.projection().getVisibleRegion().latLngBounds;
            // The first gesture can come directly after a layout or padding change.
            // Capture only if the camera stayed unchanged throughout the native read.
            if (!frame.moving) reset();
            if (Float.isNaN(bearing) && frame.positionUnchanged()) calibrate(camera, bounds);
            return bounds;
        }
    }
}
