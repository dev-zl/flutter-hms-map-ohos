package com.huawei.hms.flutter.map.marker;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Point;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.animation.AccelerateDecelerateInterpolator;

import com.huawei.hms.maps.HuaweiMap;
import com.huawei.hms.maps.Projection;
import com.huawei.hms.maps.model.BitmapDescriptorFactory;
import com.huawei.hms.maps.model.LatLng;
import com.huawei.hms.maps.model.Marker;
import com.huawei.hms.maps.model.MarkerOptions;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/** A native banner rendered below the business marker without changing its bitmap. */
final class MarkerBanner {
    private static final long EXPAND_DURATION = 340;
    private static final long COLLAPSE_DURATION = 240;
    private static final long DIRECTION_DURATION = 450;
    private static final float MAX_TEXT_WIDTH = 120;
    // HMS Maps 会将任一边超过 512px 的 Marker bitmap 整体等比缩小，继续加宽也会同时压低高度。
    private static final float MAX_BITMAP_WIDTH_PX = 576;
    private static final float HORIZONTAL_PADDING = 12;
    private static final float MARKER_MARGIN_PX = 4;
    private static final float EXTRA_WIDTH_PX = 30;
    private static final float RIGHT_EXTRA_WIDTH_PX = 20;
    private static final float TEXT_GAP = 6;
    private static final int CAP_ALIGNMENT_PX = 12;
    // Keep the right banner's visible connection aligned with the marker center.
    private static final float RIGHT_CAP_EXTRA_ALIGNMENT_FRACTION = .15f;

    private final HuaweiMap map;
    private final Marker marker;
    private final float density;
    private Marker leftBanner;
    private Marker rightBanner;
    private ValueAnimator positionAnimator;
    private ValueAnimator revealAnimator;
    private BannerBitmap leftArtwork;
    private BannerBitmap leftMovingArtwork;
    private BannerBitmap rightArtwork;
    private float revealProgress;
    private String title = "";
    private String subtitle = "";
    private int color;
    private int direction = -1;
    private boolean expanded;
    private boolean configured;
    private boolean disposed;
    private float iconWidth;
    private float iconHeight;
    private float anchorX;
    private float anchorY;
    private float leftWidthPx;
    private float rightWidthPx;
    private float switchProgress;
    private int previousDirection;
    private boolean switching;

    static boolean enabled(Map<?, ?> data) {
        Map<?, ?> appearance = (Map<?, ?>) data.get("appearance");
        Object icon = data.get("icon");
        if (appearance == null || !(icon instanceof List)
            || ((List<?>) icon).size() < 2 || !"fromBytes".equals(((List<?>) icon).get(0))) {
            return false;
        }
        return text(appearance.get("bannerTitle")).length() > 0
            || text(appearance.get("bannerSubtitle")).length() > 0;
    }

    MarkerBanner(HuaweiMap map, Marker marker, float density) {
        this.map = map;
        this.marker = marker;
        this.density = density;
    }

    void configure(Map<?, ?> data, int requestedDirection, boolean autoExpanded) {
        Map<?, ?> appearance = (Map<?, ?>) data.get("appearance");
        List<?> anchor = (List<?>) data.get("anchor");
        byte[] icon = (byte[]) ((List<?>) data.get("icon")).get(1);
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(icon, 0, icon.length, bounds);

        String newTitle = text(appearance.get("bannerTitle")).toUpperCase(Locale.ROOT);
        String newSubtitle = text(appearance.get("bannerSubtitle"));
        int newColor = appearance.get("bannerColor") instanceof Number
            ? ((Number) appearance.get("bannerColor")).intValue() : 0xFFFFC200;
        float newIconWidth = bounds.outWidth / density;
        float newIconHeight = bounds.outHeight / density;
        float newAnchorX = ((Number) anchor.get(0)).floatValue();
        float newAnchorY = ((Number) anchor.get(1)).floatValue();
        boolean artworkChanged = !newTitle.equals(title) || !newSubtitle.equals(subtitle)
            || newColor != color || newIconWidth != iconWidth || newIconHeight != iconHeight
            || newAnchorX != anchorX || newAnchorY != anchorY;

        title = newTitle;
        subtitle = newSubtitle;
        color = newColor;
        iconWidth = newIconWidth;
        iconHeight = newIconHeight;
        anchorX = newAnchorX;
        anchorY = newAnchorY;
        direction = requestedDirection;

        if (leftBanner == null || rightBanner == null) {
            createMarkers();
            artworkChanged = true;
        }
        if (artworkChanged) updateArtwork();
        syncVisibility(requestedDirection, autoExpanded || Boolean.TRUE.equals(appearance.get("bannerExpanded")));
    }

    void syncVisibility(int requestedDirection, boolean shouldExpand) {
        direction = requestedDirection;
        syncMarkerProperties();
        updatePositions();

        if (!configured) {
            expanded = shouldExpand;
            otherBanner(direction).setVisible(false);
            configured = true;
            if (expanded && marker.isVisible()) {
                animateReveal(1, EXPAND_DURATION);
            } else {
                revealProgress = expanded ? 1 : 0;
            }
        } else if (shouldExpand != expanded) {
            expanded = shouldExpand;
            if (marker.isVisible()) {
                animateReveal(expanded ? 1 : 0,
                    expanded ? EXPAND_DURATION : COLLAPSE_DURATION);
            } else {
                revealProgress = expanded ? 1 : 0;
            }
        } else {
            banner(direction).setVisible(expanded && marker.isVisible());
            otherBanner(direction).setVisible(false);
        }
    }

    void setAutoExpanded(boolean value) {
        if (disposed || expanded == value) return;
        // 自动轮播不承接上一次左右切换的中间位置；先停止旧动画，
        // 避免旧回调继续移动横幅，或把另一侧横幅重新显示出来。
        if (positionAnimator != null) {
            positionAnimator.removeAllUpdateListeners();
            positionAnimator.removeAllListeners();
            positionAnimator.cancel();
            positionAnimator = null;
        }
        if (revealAnimator != null) {
            ValueAnimator previous = revealAnimator;
            revealAnimator = null;
            previous.cancel();
        }
        switching = false;
        otherBanner(direction).setVisible(false);
        restoreArtwork(otherBanner(direction), -direction);
        // 每次自动展开都从头像处重新揭开，并恢复当前方向的图片锚点。
        // 只更新位置不足以清除旧的切换状态和展开进度。
        if (value) revealProgress = 0;
        restoreArtwork(banner(direction), direction);
        syncMarkerProperties();
        updatePositions();
        expanded = value;
        if (marker.isVisible()) {
            animateReveal(value ? 1 : 0, value ? EXPAND_DURATION : COLLAPSE_DURATION, true);
        } else {
            revealProgress = value ? 1 : 0;
        }
    }

    void pan(int requestedDirection, boolean animated) {
        if (disposed || requestedDirection == direction) return;
        if (revealAnimator != null) {
            ValueAnimator animator = revealAnimator;
            revealAnimator = null;
            animator.cancel();
            revealProgress = expanded ? 1 : 0;
            restoreArtwork(banner(direction), direction);
            if (!expanded) banner(direction).setVisible(false);
        }
        if (positionAnimator != null) positionAnimator.cancel();
        Marker outgoing = banner(direction);
        previousDirection = direction;
        direction = requestedDirection;
        Marker incoming = banner(direction);

        if (expanded && marker.isVisible()) {
            if (animated) {
                switching = true;
                switchProgress = 0;
                applyArtwork(leftBanner, leftMovingArtwork);
                outgoing.setVisible(true);
                incoming.setVisible(false);
                outgoing.setAlpha(marker.getAlpha());
                incoming.setAlpha(marker.getAlpha());
                updatePositions();
                positionAnimator = ValueAnimator.ofFloat(0, 1);
                positionAnimator.setDuration(DIRECTION_DURATION);
                positionAnimator.setInterpolator(new AccelerateDecelerateInterpolator());
                positionAnimator.addUpdateListener(value -> {
                    switchProgress = (float) value.getAnimatedValue();
                    updatePositions();
                    outgoing.setVisible(switchProgress < .5f);
                    incoming.setVisible(switchProgress >= .5f);
                });
                positionAnimator.addListener(new AnimatorListenerAdapter() {
                    @Override public void onAnimationEnd(Animator animation) {
                        if (disposed) return;
                        switching = false;
                        outgoing.setVisible(false);
                        outgoing.setAlpha(marker.getAlpha());
                        incoming.setAlpha(marker.getAlpha());
                        restoreArtwork(leftBanner, -1);
                        updatePositions();
                    }
                });
                positionAnimator.start();
            } else {
                switching = false;
                outgoing.setVisible(false);
                incoming.setVisible(true);
                updatePositions();
            }
        } else {
            switching = false;
            updatePositions();
        }
    }

    void updatePosition() {
        if (disposed) return;
        updatePositions();
    }

    void dispose() {
        if (disposed) return;
        disposed = true;
        if (positionAnimator != null) positionAnimator.cancel();
        if (revealAnimator != null) revealAnimator.cancel();
        if (leftBanner != null) leftBanner.remove();
        if (rightBanner != null) rightBanner.remove();
    }

    private void createMarkers() {
        LatLng position = marker.getPosition();
        leftBanner = map.addMarker(new MarkerOptions().position(position)
            .anchorMarker(.5f, .5f).clickable(false).clusterable(false).visible(false));
        rightBanner = map.addMarker(new MarkerOptions().position(position)
            .anchorMarker(.5f, .5f).clickable(false).clusterable(false).visible(false));
    }

    private void updateArtwork() {
        leftArtwork = drawBanner(false, 1);
        leftMovingArtwork = drawBanner(false, 1, false);
        rightArtwork = drawBanner(true, 1);
        restoreArtwork(leftBanner, -1);
        restoreArtwork(rightBanner, 1);
        if (switching) applyArtwork(leftBanner, leftMovingArtwork);
        leftWidthPx = leftArtwork.capsuleWidthPx;
        rightWidthPx = rightArtwork.capsuleWidthPx;
        if (revealAnimator != null) {
            applyArtwork(banner(direction), drawBanner(direction > 0, revealProgress));
        }
    }

    private void restoreArtwork(Marker target, int value) {
        BannerBitmap artwork = value > 0 ? rightArtwork : leftArtwork;
        applyArtwork(target, artwork);
    }

    private void applyArtwork(Marker target, BannerBitmap artwork) {
        target.setIcon(BitmapDescriptorFactory.fromBitmap(artwork.bitmap));
        target.setMarkerAnchor(artwork.anchorX, artwork.anchorY);
    }

    private BannerBitmap drawBanner(boolean toRight, float progress) {
        return drawBanner(toRight, progress, true);
    }

    private BannerBitmap drawBanner(boolean toRight, float progress, boolean clipAtMarkerCenter) {
        float markerMargin = MARKER_MARGIN_PX;
        float iconWidthPx = iconWidth * density;
        float iconHeightPx = iconHeight * density;
        float textGap = TEXT_GAP * density;
        float horizontalPadding = HORIZONTAL_PADDING * density;
        TextPaint titlePaint = textPaint(11 * density, true);
        TextPaint subtitlePaint = textPaint(13 * density, false);
        float availableTextWidth = MAX_BITMAP_WIDTH_PX
            - markerMargin - iconWidthPx - textGap - horizontalPadding;
        float textWidth = Math.min(Math.max(0, availableTextWidth),
            MAX_TEXT_WIDTH * density + EXTRA_WIDTH_PX
                + (toRight ? RIGHT_EXTRA_WIDTH_PX : 0));
        float capsuleHeight = iconHeightPx;
        float width = markerMargin + iconWidthPx + textGap + textWidth + horizontalPadding;
        int capsuleWidthPx = Math.max(1, Math.round(width));
        int revealOverhangPx = Math.max(0, Math.round((capsuleHeight - iconWidthPx) / 2
            - MARKER_MARGIN_PX));
        int leftPaddingPx = toRight ? revealOverhangPx : Math.round(RIGHT_EXTRA_WIDTH_PX);
        int bitmapWidth = capsuleWidthPx + leftPaddingPx + (toRight ? 0 : revealOverhangPx);
        float startX = leftPaddingPx;
        int bitmapHeight = Math.max(1, Math.round(capsuleHeight));
        Bitmap bitmap = Bitmap.createBitmap(bitmapWidth, bitmapHeight, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);

        Paint background = new Paint(Paint.ANTI_ALIAS_FLAG);
        background.setColor(color);
        float markerX = toRight
            ? startX + markerMargin
            : startX + capsuleWidthPx - markerMargin - iconWidthPx;
        float centerX = markerX + iconWidthPx / 2;
        // Start from a marker-sized circle, then extend away from the marker.
        float capLeft = centerX - capsuleHeight / 2;
        float capRight = centerX + capsuleHeight / 2;
        float left = toRight ? capLeft : capLeft + (startX - capLeft) * progress;
        float right = toRight
            ? capRight + (startX + capsuleWidthPx - capRight) * progress : capRight;
        RectF capsule = new RectF(left, 0, right, capsuleHeight);
        canvas.save();
        if (!toRight && clipAtMarkerCenter) canvas.clipRect(0, 0, centerX, capsuleHeight);
        canvas.drawRoundRect(capsule,
            capsuleHeight / 2, capsuleHeight / 2, background);
        canvas.restore();

        float textX = toRight
            ? markerX + iconWidthPx + textGap
            : startX + horizontalPadding;
        float lineWidth = toRight
            ? Math.min(textWidth, startX + capsuleWidthPx - textX - markerMargin)
            : textWidth;
        boolean singleText = title.isEmpty() != subtitle.isEmpty();
        String[] titleLines = title.isEmpty() ? new String[0]
            : singleText ? wrapText(title, titlePaint, lineWidth)
                : new String[] {ellipsize(title, titlePaint, lineWidth)};
        String[] subtitleLines = subtitle.isEmpty() ? new String[0]
            : singleText ? wrapText(subtitle, subtitlePaint, lineWidth)
                : new String[] {ellipsize(subtitle, subtitlePaint, lineWidth)};
        float titleHeight = titleLines.length * 14 * density;
        float subtitleHeight = subtitleLines.length * 16 * density;
        float textHeight = titleHeight + subtitleHeight
            + (titleLines.length + subtitleLines.length > 1 ? 2 * density : 0);
        textHeight = Math.max(textHeight, 20 * density);
        int textAlpha = Math.round(255 * Math.max(0, Math.min(1, (progress - .3f) / .5f)));
        titlePaint.setAlpha(textAlpha);
        subtitlePaint.setAlpha(textAlpha);
        Path textClip = new Path();
        textClip.addRoundRect(capsule, capsuleHeight / 2, capsuleHeight / 2, Path.Direction.CW);
        canvas.save();
        canvas.clipPath(textClip);
        if (!toRight && clipAtMarkerCenter) canvas.clipRect(0, 0, centerX, capsuleHeight);
        float textTop = (capsuleHeight - textHeight) / 2;
        for (String line : titleLines) {
            canvas.drawText(line, textX, textTop - titlePaint.ascent(), titlePaint);
            textTop += 14 * density + (titleLines.length + subtitleLines.length > 1 ? 2 * density : 0);
        }
        for (String line : subtitleLines) {
            canvas.drawText(line, textX, textTop - subtitlePaint.ascent(), subtitlePaint);
            textTop += 16 * density + (subtitleLines.length > 1 ? 2 * density : 0);
        }
        canvas.restore();

        return new BannerBitmap(bitmap,
            (markerX + anchorX * iconWidthPx) / bitmapWidth,
            .5f,
            capsuleWidthPx);
    }

    private TextPaint textPaint(float size, boolean bold) {
        TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        paint.setColor(Color.WHITE);
        paint.setTextSize(size);
        paint.setTypeface(Typeface.create(Typeface.DEFAULT, bold ? Typeface.BOLD : Typeface.NORMAL));
        return paint;
    }

    private String ellipsize(String value, TextPaint paint, float width) {
        return TextUtils.ellipsize(value, paint, width, TextUtils.TruncateAt.END).toString();
    }

    private String[] wrapText(String value, TextPaint paint, float width) {
        if (paint.measureText(value) <= width) return new String[] {value};
        int split = paint.breakText(value, true, width, null);
        int wordBreak = value.lastIndexOf(' ', split);
        if (wordBreak > split / 2) split = wordBreak;
        return new String[] {
            value.substring(0, split).trim(),
            ellipsize(value.substring(split).trim(), paint, width)
        };
    }

    private void syncMarkerProperties() {
        float zIndex = marker.getZIndex() - .01f;
        leftBanner.setZIndex(zIndex);
        rightBanner.setZIndex(zIndex);
        leftBanner.setAlpha(marker.getAlpha());
        rightBanner.setAlpha(marker.getAlpha());
        if (!marker.isVisible()) {
            leftBanner.setVisible(false);
            rightBanner.setVisible(false);
        }
    }

    private void updatePositions() {
        LatLng position = marker.getPosition();
        Projection projection = map.getProjection();
        Point base = projection.toScreenLocation(position);
        int rightAlignmentPx = CAP_ALIGNMENT_PX
            + Math.round(iconWidth * density * RIGHT_CAP_EXTRA_ALIGNMENT_FRACTION);
        // 横幅按头像锚点定位，再校正圆头在屏幕上的接合位置。
        int bannerY = Math.round(base.y + (.5f - anchorY) * iconHeight * density);
        if (!switching) {
            leftBanner.setPosition(projection.fromScreenLocation(new Point(
                base.x - CAP_ALIGNMENT_PX, bannerY)));
            rightBanner.setPosition(projection.fromScreenLocation(new Point(
                base.x - rightAlignmentPx, bannerY)));
            return;
        }
        float distance = (leftWidthPx + rightWidthPx) / 2 - iconWidth * density;
        int side = direction > 0 ? 1 : -1;
        banner(previousDirection).setPosition(projection.fromScreenLocation(new Point(
            Math.round(base.x + side * distance * switchProgress)
                - (previousDirection > 0 ? rightAlignmentPx : CAP_ALIGNMENT_PX),
            bannerY)));
        banner(direction).setPosition(projection.fromScreenLocation(new Point(
            Math.round(base.x - side * distance * (1 - switchProgress))
                - (direction > 0 ? rightAlignmentPx : CAP_ALIGNMENT_PX),
            bannerY)));
    }

    private void animateReveal(float targetProgress, long duration) {
        animateReveal(targetProgress, duration, false);
    }

    private void animateReveal(float targetProgress, long duration, boolean followMarker) {
        if (revealAnimator != null) {
            ValueAnimator previous = revealAnimator;
            revealAnimator = null;
            previous.cancel();
        }
        Marker target = banner(direction);
        applyArtwork(target, drawBanner(direction > 0, revealProgress));
        target.setVisible(marker.isVisible());
        ValueAnimator animator = ValueAnimator.ofFloat(revealProgress, targetProgress);
        revealAnimator = animator;
        animator.setDuration(duration);
        animator.setInterpolator(new AccelerateDecelerateInterpolator());
        animator.addUpdateListener(value -> {
            // 自动收起可能与头像的 450ms 左右偏移动画重叠，逐帧跟随真实头像位置。
            // 仅作用于当前自动横幅，不扫描标记集合；手动展开沿用原行为。
            if (followMarker) updatePositions();
            revealProgress = (float) value.getAnimatedValue();
            applyArtwork(target, drawBanner(direction > 0, revealProgress));
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) {
                if (disposed || revealAnimator != animation) return;
                revealAnimator = null;
                revealProgress = targetProgress;
                restoreArtwork(target, direction);
                if (!expanded || !marker.isVisible()) target.setVisible(false);
            }
        });
        animator.start();
    }

    private Marker banner(int value) {
        return value > 0 ? rightBanner : leftBanner;
    }

    private Marker otherBanner(int value) {
        return value > 0 ? leftBanner : rightBanner;
    }

    private static String text(Object value) {
        return value instanceof String ? ((String) value).trim() : "";
    }

    private static final class BannerBitmap {
        final Bitmap bitmap;
        final float anchorX;
        final float anchorY;
        final float capsuleWidthPx;

        BannerBitmap(Bitmap bitmap, float anchorX, float anchorY, float capsuleWidthPx) {
            this.bitmap = bitmap;
            this.anchorX = anchorX;
            this.anchorY = anchorY;
            this.capsuleWidthPx = capsuleWidthPx;
        }
    }
}
