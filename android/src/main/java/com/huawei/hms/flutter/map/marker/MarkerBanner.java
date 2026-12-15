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
import android.graphics.RectF;
import android.graphics.Typeface;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.animation.AccelerateDecelerateInterpolator;

import com.huawei.hms.maps.HuaweiMap;
import com.huawei.hms.maps.model.BitmapDescriptor;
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
    private static final int LEFT_CAP_ALIGNMENT_PX = 12;

    private final HuaweiMap map;
    private final Marker marker;
    private final float density;
    private MarkerAppearance appearance;
    private Marker leftBanner;
    private Marker rightBanner;
    private ValueAnimator positionAnimator;
    private ValueAnimator revealAnimator;
    private BannerBitmap leftArtwork;
    private BannerBitmap leftMovingArtwork;
    private BannerBitmap rightArtwork;
    private BannerBitmap rightMovingArtwork;
    private BannerBitmap appliedLeft, appliedRight;
    private float revealProgress;
    private TextPaint titlePaint, subtitlePaint;
    private String[] titleLines, subtitleLines;
    private float layoutWidth = -1;
    private Paint background;
    private Path textClip;
    private final RectF capsule = new RectF();
    private String title = "";
    private String subtitle = "";
    private int color;
    private int direction = -1;
    private boolean expanded;
    private boolean disposed;
    private float iconWidth;
    private float iconHeight;
    private float anchorX;
    private float anchorY;
    private float switchDistancePx;
    private float switchProgress;
    private boolean showingIncoming;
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

    void configure(Map<?, ?> data, int requestedDirection, boolean autoExpanded, MarkerAppearance avatar) {
        this.appearance = avatar;
        Map<?, ?> appearance = (Map<?, ?>) data.get("appearance");
        List<?> anchor = (List<?>) data.get("anchor");
        float newIconWidth, newIconHeight;
        if (avatar != null) {
            // 同一张头像已经读过尺寸，避免为横幅再次解码图片头。
            newIconWidth = avatar.iconWidth();
            newIconHeight = avatar.iconHeight();
        } else {
            byte[] icon = (byte[]) ((List<?>) data.get("icon")).get(1);
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(icon, 0, icon.length, bounds);
            newIconWidth = bounds.outWidth / density;
            newIconHeight = bounds.outHeight / density;
        }

        String newTitle = text(appearance.get("bannerTitle")).toUpperCase(Locale.ROOT);
        String newSubtitle = text(appearance.get("bannerSubtitle"));
        int newColor = appearance.get("bannerColor") instanceof Number
            ? ((Number) appearance.get("bannerColor")).intValue() : 0xFFFFC200;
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
        if (artworkChanged) clearArtwork();
        syncVisibility(requestedDirection, autoExpanded || Boolean.TRUE.equals(appearance.get("bannerExpanded")));
    }

    void syncVisibility(int requestedDirection, boolean shouldExpand) {
        if (disposed) return;
        boolean changed = expanded != shouldExpand;
        expanded = shouldExpand;
        if (!expanded && leftBanner == null) {
            direction = requestedDirection;
            revealProgress = 0;
            return;
        }
        if (!marker.isVisible()) {
            direction = requestedDirection;
            revealProgress = expanded ? 1 : 0;
            // 只保留明确要求保持展开的横幅。轮播横幅在缩放隐藏时仍立即释放。
            if (expanded && leftBanner != null) {
                stopAnimations();
                leftBanner.setVisible(false);
                rightBanner.setVisible(false);
            } else {
                releaseBanners();
            }
            return;
        }
        if (changed || direction != requestedDirection) stopAnimations();
        direction = requestedDirection;
        if (leftBanner == null) createMarkers();
        syncMarkerProperties();
        if (changed) {
            animateReveal(expanded ? 1 : 0, expanded ? EXPAND_DURATION : COLLAPSE_DURATION);
        } else if (switching) {
            applyMovingArtwork();
        } else if (revealAnimator != null) {
            applyArtwork(banner(direction), drawBanner(direction > 0, revealProgress));
        } else if (expanded) {
            showSettledBanner();
        } else {
            releaseBanners();
        }
    }

    void setAutoExpanded(boolean value) {
        if (disposed || expanded == value) return;
        syncVisibility(direction, value);
    }

    private void stopAnimations() {
        if (positionAnimator != null) {
            ValueAnimator previous = positionAnimator;
            positionAnimator = null;
            previous.cancel();
        }
        if (revealAnimator != null) {
            ValueAnimator previous = revealAnimator;
            revealAnimator = null;
            previous.cancel();
        }
        switching = false;
    }

    void pan(int requestedDirection, boolean animated) {
        if (disposed || requestedDirection == direction) return;
        stopAnimations();
        direction = requestedDirection;
        revealProgress = expanded ? 1 : 0;
        if (!expanded || leftBanner == null) {
            releaseBanners();
            return;
        }
        if (!animated) {
            showSettledBanner();
            return;
        }

        switching = true;
        showingIncoming = false;
        switchProgress = 0;
        applyMovingArtwork();
        Marker outgoing = otherBanner(direction);
        Marker incoming = banner(direction);
        outgoing.setVisible(true);
        incoming.setVisible(false);
        ValueAnimator animator = ValueAnimator.ofFloat(0, 1);
        positionAnimator = animator;
        animator.setDuration(DIRECTION_DURATION);
        animator.setInterpolator(new AccelerateDecelerateInterpolator());
        animator.addUpdateListener(value -> {
            switchProgress = (float) value.getAnimatedValue();
            // 只移动正在显示的那一侧。跨过中点时先定位再切换，避免露出旧位置。
            boolean next = switchProgress >= .5f;
            if (next != showingIncoming) {
                showingIncoming = next;
                applyMovingArtwork();
                outgoing.setVisible(!next);
                incoming.setVisible(next);
            } else {
                updateMovingAnchor(next);
            }
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) {
                if (disposed || positionAnimator != animation) return;
                positionAnimator = null;
                switching = false;
                restoreArtwork(incoming, direction);
            }
        });
        animator.start();
    }

    void setPosition(LatLng position) {
        if (leftBanner == null) return;
        leftBanner.setPosition(position);
        rightBanner.setPosition(position);
    }

    void dispose() {
        disposed = true;
        releaseBanners();
    }

    // 轮播结束、手动收起或删除标记时释放位图。
    private void releaseBanners() {
        if (leftBanner == null) return;
        stopAnimations();
        leftBanner.remove();
        rightBanner.remove();
        leftBanner = rightBanner = null;
        clearArtwork();
    }

    private void clearArtwork() {
        leftArtwork = rightArtwork = null;
        leftMovingArtwork = rightMovingArtwork = null;
        appliedLeft = appliedRight = null;
        layoutWidth = -1;
        titleLines = subtitleLines = null;
        background = titlePaint = subtitlePaint = null;
        textClip = null;
    }

    private void createMarkers() {
        LatLng position = marker.getPosition();
        leftBanner = map.addMarker(new MarkerOptions().position(position)
            .anchorMarker(.5f, .5f).clickable(false).clusterable(false).visible(false));
        rightBanner = map.addMarker(new MarkerOptions().position(position)
            .anchorMarker(.5f, .5f).clickable(false).clusterable(false).visible(false));
    }

    private void showSettledBanner() {
        revealProgress = 1;
        otherBanner(direction).setVisible(false);
        restoreArtwork(banner(direction), direction);
        banner(direction).setVisible(true);
    }

    private void applyMovingArtwork() {
        if (leftMovingArtwork == null) leftMovingArtwork = drawBanner(false, 1, false);
        if (rightMovingArtwork == null) rightMovingArtwork = drawBanner(true, 1, false);
        switchDistancePx = (leftMovingArtwork.capsuleWidthPx + rightMovingArtwork.capsuleWidthPx) / 2
            - iconWidth * density;
        // 换向开始时只提交正在显示的一侧，另一侧在第一次进入时再提交。
        int side = showingIncoming ? direction : -direction;
        applyArtwork(banner(side), side > 0 ? rightMovingArtwork : leftMovingArtwork);
    }

    private void restoreArtwork(Marker target, int value) {
        if (value > 0 && rightArtwork == null) rightArtwork = drawBanner(true, 1);
        if (value < 0 && leftArtwork == null) leftArtwork = drawBanner(false, 1);
        applyArtwork(target, value > 0 ? rightArtwork : leftArtwork);
    }

    private void applyArtwork(Marker target, BannerBitmap artwork) {
        if ((target == leftBanner ? appliedLeft : appliedRight) != artwork) {
            target.setIcon(artwork.icon);
            if (target == leftBanner) appliedLeft = artwork;
            else appliedRight = artwork;
        }
        updateAnchor(target, artwork);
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
        if (background == null) {
            background = new Paint(Paint.ANTI_ALIAS_FLAG);
            background.setColor(color);
            titlePaint = textPaint(11 * density, true);
            subtitlePaint = textPaint(13 * density, false);
            textClip = new Path();
        }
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
        capsule.set(left, 0, right, capsuleHeight);
        // 展开中只上传本帧有内容的列。用整像素平移画布并同步补偿锚点。
        int origin = 0, end = bitmapWidth;
        if (clipAtMarkerCenter && progress < 1) {
            origin = Math.max(0, (int) Math.floor(toRight ? centerX : left));
            end = Math.min(bitmapWidth, (int) Math.ceil(toRight ? right : centerX));
        }
        Bitmap bitmap = Bitmap.createBitmap(Math.max(1, end - origin), bitmapHeight, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        canvas.translate(-origin, 0);
        // 静止和展开时，头像负责外侧圆边。横幅仅绘制朝文字的一侧，避免两道圆边。
        if (clipAtMarkerCenter) {
            canvas.clipRect(toRight ? centerX : 0, 0, toRight ? bitmapWidth : centerX, capsuleHeight);
        }
        canvas.drawRoundRect(capsule,
            capsuleHeight / 2, capsuleHeight / 2, background);

        float textX = toRight
            ? markerX + iconWidthPx + textGap
            : startX + horizontalPadding;
        float lineWidth = toRight
            ? Math.min(textWidth, startX + capsuleWidthPx - textX - markerMargin)
            : textWidth;
        if (layoutWidth != lineWidth) {
            layoutWidth = lineWidth;
            boolean singleText = title.isEmpty() != subtitle.isEmpty();
            titleLines = title.isEmpty() ? new String[0]
                : singleText ? wrapText(title, titlePaint, lineWidth)
                    : new String[] {ellipsize(title, titlePaint, lineWidth)};
            subtitleLines = subtitle.isEmpty() ? new String[0]
                : singleText ? wrapText(subtitle, subtitlePaint, lineWidth)
                    : new String[] {ellipsize(subtitle, subtitlePaint, lineWidth)};
        }
        float titleHeight = titleLines.length * 14 * density;
        float subtitleHeight = subtitleLines.length * 16 * density;
        float textHeight = titleHeight + subtitleHeight
            + (titleLines.length + subtitleLines.length > 1 ? 2 * density : 0);
        textHeight = Math.max(textHeight, 20 * density);
        int textAlpha = Math.round(255 * Math.max(0, Math.min(1, (progress - .3f) / .5f)));
        if (textAlpha > 0) {
            titlePaint.setAlpha(textAlpha);
            subtitlePaint.setAlpha(textAlpha);
            textClip.rewind();
            textClip.addRoundRect(capsule, capsuleHeight / 2, capsuleHeight / 2, Path.Direction.CW);
            canvas.clipPath(textClip);
            float textTop = (capsuleHeight - textHeight) / 2;
            for (String line : titleLines) {
                canvas.drawText(line, textX, textTop - titlePaint.ascent(), titlePaint);
                textTop += 14 * density + (titleLines.length + subtitleLines.length > 1 ? 2 * density : 0);
            }
            for (String line : subtitleLines) {
                canvas.drawText(line, textX, textTop - subtitlePaint.ascent(), subtitlePaint);
                textTop += 16 * density + (subtitleLines.length > 1 ? 2 * density : 0);
            }
        }

        return new BannerBitmap(bitmap,
            (markerX + anchorX * iconWidthPx - origin) / bitmap.getWidth(),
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
    }

    void updateAnchors() {
        if (disposed || leftBanner == null || !marker.isVisible()) return;
        if (switching) {
            updateMovingAnchor(showingIncoming);
        } else if (revealAnimator == null) {
            updateAnchor(banner(direction), direction > 0 ? rightArtwork : leftArtwork);
        }
    }

    private void updateMovingAnchor(boolean incoming) {
        int side = incoming ? direction : -direction;
        updateAnchor(banner(side), side > 0 ? rightMovingArtwork : leftMovingArtwork);
    }

    private void updateAnchor(Marker target, BannerBitmap artwork) {
        // 横幅和头像使用同一经纬度。切换方向及展开期间也只移动屏幕锚点。
        int x = appearance == null ? 0 : appearance.offsetXPx();
        int y = appearance == null ? 0 : appearance.offsetYPx();
        // 右展位图的圆心已经对准头像，沿用旧坐标投影的左移量会让圆底露到头像外。
        if (target == leftBanner) x -= LEFT_CAP_ALIGNMENT_PX;
        y += Math.round((.5f - anchorY) * iconHeight * density);
        if (switching) {
            float progress = target == banner(direction) ? switchProgress - 1 : switchProgress;
            x += Math.round(direction * switchDistancePx * progress);
        }
        target.setMarkerAnchor(artwork.anchorX - (float) x / artwork.width,
            artwork.anchorY - (float) y / artwork.height);
    }

    private void animateReveal(float targetProgress, long duration) {
        Marker target = banner(direction);
        otherBanner(direction).setVisible(false);
        // 进度 0 被头像完全覆盖，收起时沿用当前画面。反向打断也不重复上传首帧。
        if (revealProgress == 1) restoreArtwork(target, direction);
        target.setVisible(revealProgress > 0);
        ValueAnimator animator = ValueAnimator.ofFloat(revealProgress, targetProgress);
        revealAnimator = animator;
        animator.setDuration(duration);
        animator.setInterpolator(new AccelerateDecelerateInterpolator());
        animator.addUpdateListener(value -> {
            float next = (float) value.getAnimatedValue();
            if (next == revealProgress || next == targetProgress) return;
            boolean firstFrame = revealProgress == 0;
            revealProgress = next;
            applyArtwork(target, drawBanner(direction > 0, revealProgress));
            if (firstFrame) target.setVisible(true);
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) {
                if (disposed || revealAnimator != animation) return;
                revealAnimator = null;
                revealProgress = targetProgress;
                if (expanded && marker.isVisible()) showSettledBanner();
                else releaseBanners();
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
        final BitmapDescriptor icon;
        final int width, height;
        final float anchorX;
        final float anchorY;
        final float capsuleWidthPx;

        BannerBitmap(Bitmap bitmap, float anchorX, float anchorY, float capsuleWidthPx) {
            this.icon = BitmapDescriptorFactory.fromBitmap(bitmap);
            this.width = bitmap.getWidth();
            this.height = bitmap.getHeight();
            this.anchorX = anchorX;
            this.anchorY = anchorY;
            this.capsuleWidthPx = capsuleWidthPx;
        }
    }
}
