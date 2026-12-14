package com.huawei.hms.flutter.map.map;

import android.graphics.Point;
import com.huawei.hms.maps.HuaweiMap;
import com.huawei.hms.maps.Projection;
import com.huawei.hms.maps.model.LatLng;
import io.flutter.plugin.common.MethodChannel;
import java.util.Arrays;

/** One layout per map. Flutter keeps the live widgets and the polygon geometry. */
final class TerritoryLabelLayout {
    private final MethodChannel channel;
    private final double density;
    private double[] layout = new double[0];
    private double[] frame = new double[0];
    private int previousSize;

    TerritoryLabelLayout(MethodChannel channel, double density) {
        this.channel = channel;
        this.density = density;
    }

    void replace(double[] data, HuaweiMap map) {
        layout = data;
        frame = new double[data.length];
        previousSize = 0;
        cameraChanged(map);
    }

    void cameraChanged(HuaweiMap map) {
        if (map == null || layout.length < 9) return;
        float zoom = map.getCameraPosition().zoom;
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
        int n = 1;
        frame[0] = layout[0];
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
            frame[n++] = (i - 5) / 4;
            frame[n++] = x;
            frame[n++] = y;
            frame[n++] = scale;
        }
        if (n == 1 && previousSize == 1) return;
        previousSize = n;
        channel.invokeMethod("territoryLabels#frame", Arrays.copyOf(frame, n));
    }
}
