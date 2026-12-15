package com.huawei.hms.flutter.map.marker;

import android.animation.ValueAnimator;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.animation.AccelerateDecelerateInterpolator;
import com.huawei.hms.maps.HuaweiMap;
import com.huawei.hms.maps.model.BitmapDescriptorFactory;
import com.huawei.hms.maps.model.LatLng;
import com.huawei.hms.maps.model.Marker;
import com.huawei.hms.maps.model.MarkerOptions;
import java.util.List;
import java.util.Map;

/** Moves the original icon and its middle dot along the same line from the fixed ground point. */
final class MarkerAppearance {
    private final Marker marker;
    private final Marker dot;
    private final float density;
    private final int dotDiameterPx;
    private int markerXPx, markerYPx, dotXPx, dotYPx;
    private boolean anchorsApplied;
    private ValueAnimator animator;
    private float iconWidth, iconHeight, anchorX, anchorY, offsetX, offsetY;
    private float dotSize, groundOffset, direction = -1;
    private int targetDirection = -1;
    private float centerOffsetX, pairScale, lineFraction;
    private int targetYPx, middleYPx;
    private boolean sway, visible, disposed;

    static boolean enabled(Map<?, ?> data) {
        Map<?, ?> appearance = (Map<?, ?>) data.get("appearance");
        Object icon = data.get("icon");
        return appearance != null && Boolean.TRUE.equals(appearance.get("showAnchorDot"))
            && appearance.get("anchorDotColor") instanceof Number
            && icon instanceof List && "fromBytes".equals(((List<?>) icon).get(0));
    }

    MarkerAppearance(HuaweiMap map, Marker marker, float density, LatLng position, Map<?, ?> data) {
        this.marker = marker;
        this.density = density;
        Map<?, ?> appearance = (Map<?, ?>) data.get("appearance");
        dotSize = ((Number) appearance.get("anchorDotSize")).floatValue();
        int color = ((Number) appearance.get("anchorDotColor")).intValue();
        dotDiameterPx = Math.max(1, Math.round(dotSize * density));
        Bitmap bitmap = Bitmap.createBitmap(dotDiameterPx, dotDiameterPx, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(color);
        canvas.drawCircle(dotDiameterPx / 2f, dotDiameterPx / 2f, dotDiameterPx / 2f, paint);
        dot = map.addMarker(new MarkerOptions().position(position)
            .icon(BitmapDescriptorFactory.fromBitmap(bitmap))
            .anchorMarker(.5f, .5f).clickable(false).clusterable(false)
            .visible(marker.isVisible()).zIndex(marker.getZIndex() - .01f));
    }

    void configure(Map<?, ?> data, float groundOffset, int requestedDirection) {
        Map<?, ?> appearance = (Map<?, ?>) data.get("appearance");
        List<?> anchor = (List<?>) data.get("anchor");
        List<?> offset = (List<?>) appearance.get("anchorDotOffset");
        byte[] icon = (byte[]) ((List<?>) data.get("icon")).get(1);
        android.graphics.BitmapFactory.Options bounds = new android.graphics.BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        android.graphics.BitmapFactory.decodeByteArray(icon, 0, icon.length, bounds);
        iconWidth = Math.max(1, bounds.outWidth) / density;
        iconHeight = Math.max(1, bounds.outHeight) / density;
        anchorX = ((Number) anchor.get(0)).floatValue();
        anchorY = ((Number) anchor.get(1)).floatValue();
        offsetX = ((Number) offset.get(0)).floatValue();
        offsetY = ((Number) offset.get(1)).floatValue();
        dotSize = ((Number) appearance.get("anchorDotSize")).floatValue();
        // 业务标记开启中点后自动随拖图左右偏移，不再要求额外设置 swayOnPan。
        sway = Boolean.TRUE.equals(appearance.get("swayOnPan"))
            || Boolean.TRUE.equals(appearance.get("showAnchorDot"));
        // 更新图标时，SDK 会先写回业务锚点，即使偏移相同也要重新应用一次。
        anchorsApplied = false;
        updateGeometry(groundOffset);
        dot.setZIndex(marker.getZIndex() - .01f);
        syncVisibility(!Boolean.FALSE.equals(data.get("visible")), requestedDirection, groundOffset);
    }

    void syncVisibility(boolean visible, int requestedDirection, float groundOffset) {
        this.visible = visible;
        if (this.groundOffset != groundOffset) updateGeometry(groundOffset);
        dot.setVisible(visible);
        dot.setAlpha(marker.getAlpha());
        if (!visible || animator == null || !animator.isRunning() || targetDirection != requestedDirection) {
            if (animator != null) animator.cancel();
            direction = requestedDirection;
        }
        targetDirection = requestedDirection;
        updateAnchors();
    }

    void pan(int requestedDirection, boolean animated) {
        if (targetDirection == requestedDirection || disposed) return;
        targetDirection = requestedDirection;
        if (animator != null) animator.cancel();
        if (!animated || !visible || !sway) {
            direction = requestedDirection;
            updateAnchors();
            return;
        }
        float start = direction;
        animator = ValueAnimator.ofFloat(start, requestedDirection);
        animator.setDuration(450);
        animator.setInterpolator(new AccelerateDecelerateInterpolator());
        animator.addUpdateListener(value -> {
            direction = (float) value.getAnimatedValue();
            updateAnchors();
        });
        animator.start();
    }

    void setPosition(LatLng position) {
        dot.setPosition(position);
    }

    float iconWidth() { return iconWidth; }
    float iconHeight() { return iconHeight; }
    int offsetXPx() { return markerXPx; }
    int offsetYPx() { return markerYPx; }

    void setGroundOffset(float offset) {
        if (groundOffset == offset) return;
        updateGeometry(offset);
        updateAnchors();
    }

    // 换向只改变 X。两次距离计算和固定的 Y 坐标只在样式或落点高度变化时更新。
    private void updateGeometry(float offset) {
        groundOffset = offset;
        float markerRadius = Math.min(iconWidth, iconHeight) / 2;
        centerOffsetX = (0.5f - anchorX) * iconWidth;
        float centerOffsetY = (1 - anchorY) * iconHeight - markerRadius;
        float centerY = -offsetY + centerOffsetY;
        float fromGroundY = centerY - groundOffset;
        float contactDistance = markerRadius + dotSize / 2 - dotSize * .11f;
        // Derive one scale from the end position, then keep it unchanged for the
        // whole transition. This makes the marker travel on a horizontal line.
        float endpointX = Math.abs(centerOffsetX - offsetX) + (sway ? iconWidth * .9f : 0);
        float endpointLength = (float) Math.hypot(endpointX, fromGroundY);
        float targetLength = Math.min(endpointLength, contactDistance + dotSize * 1.05f);
        pairScale = endpointLength > 0 ? targetLength / endpointLength : 1;
        centerY = groundOffset + fromGroundY * pairScale - 2;
        targetYPx = Math.round((centerY - centerOffsetY) * density);

        // Use the endpoint to choose a fixed Y for the middle dot. X remains an
        // interpolation on the same line, matching the iOS horizontal motion.
        float adjustedEndpointLength = (float) Math.hypot(endpointX * pairScale, groundOffset - centerY);
        float contactFraction = adjustedEndpointLength > 0
            ? Math.min(1, contactDistance / adjustedEndpointLength) : 0;
        float middleY = centerY + (groundOffset - centerY) * contactFraction;
        lineFraction = groundOffset != centerY
            ? (groundOffset - middleY) / (groundOffset - centerY) : 0;
        middleYPx = Math.round(middleY * density);
    }

    private void updateAnchors() {
        if (disposed || !visible) return;
        float shift = sway ? direction * iconWidth * .9f : 0;
        float centerX = (shift - offsetX + centerOffsetX) * pairScale;
        float markerX = centerX - centerOffsetX;
        float middleX = centerX * lineFraction;

        // 锚点与位图左上角的距离决定显示位置。保持真实经纬度不变，
        // 沿屏幕移动 dx 像素等价于将锚点往反方向移动 dx / 位图宽度。
        int x = Math.round(markerX * density);
        int y = targetYPx;
        if (!anchorsApplied || markerXPx != x || markerYPx != y) {
            markerXPx = x;
            markerYPx = y;
            marker.setMarkerAnchor(anchorX - x / (iconWidth * density), anchorY - y / (iconHeight * density));
        }
        int dx = Math.round(middleX * density);
        int dy = middleYPx;
        if (!anchorsApplied || dotXPx != dx || dotYPx != dy) {
            dotXPx = dx;
            dotYPx = dy;
            dot.setMarkerAnchor(.5f - (float) dx / dotDiameterPx, .5f - (float) dy / dotDiameterPx);
        }
        anchorsApplied = true;
    }

    void dispose() {
        if (disposed) return;
        disposed = true;
        if (animator != null) animator.cancel();
        dot.remove();
    }
}
