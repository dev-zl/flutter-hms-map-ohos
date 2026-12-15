/*
 * Copyright 2020-2024. Huawei Technologies Co., Ltd. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License")
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.huawei.hms.flutter.map.marker;

import com.huawei.hms.maps.model.BitmapDescriptor;
import com.huawei.hms.maps.model.LatLng;
import com.huawei.hms.maps.model.Marker;
import com.huawei.hms.maps.model.animation.AnimationSet;

class MarkerController implements MarkerMethods {

    Double minShowMapZoom;

    private final Marker marker;
    Marker nativeMarker() { return marker; }
    private LatLng logicalPosition;
    private MarkerAppearance appearance;
    private MarkerBanner banner;
    private boolean visible;
    private float alpha;
    private boolean panEnabled;
    private boolean showAnchorDot;
    private boolean bannerManuallyControlled;
    private boolean bannerExpanded;
    private boolean autoBannerExpanded;
    private final com.huawei.hms.maps.HuaweiMap map;
    private final float density;

    void configureAppearance(java.util.Map<?, ?> data, MarkerImages images, MarkerImages.Avatar avatar,
                             float groundOffset, int direction) {
        java.util.Map<?, ?> options = (java.util.Map<?, ?>) data.get("appearance");
        showAnchorDot = options != null && Boolean.TRUE.equals(options.get("showAnchorDot"));
        bannerManuallyControlled = options != null &&
            Boolean.TRUE.equals(options.get("bannerManuallyControlled"));
        bannerExpanded = options != null && Boolean.TRUE.equals(options.get("bannerExpanded"));
        if (bannerManuallyControlled || !visible || alpha <= 0) {
            autoBannerExpanded = false;
        }
        panEnabled = options != null &&
            (Boolean.TRUE.equals(options.get("showAnchorDot"))
                || Boolean.TRUE.equals(options.get("swayOnPan"))
                || Boolean.TRUE.equals(options.get("bannerExpanded")));
        // 动态表情和普通标记装饰共用图标，动画开启时由表情播放器接管。
        boolean emoji = data.get("emojiAnimation") instanceof java.util.Map &&
            !((java.util.Map<?, ?>) data.get("emojiAnimation")).isEmpty();
        if (!emoji && avatar != null) {
            if (appearance == null) {
                appearance = new MarkerAppearance(map, marker, density, logicalPosition, data, images);
            }
            appearance.configure(data, avatar, groundOffset, direction);
        } else if (appearance != null) {
            appearance.dispose();
            appearance = null;
        }
        if (!emoji && MarkerBanner.enabled(data)) {
            if (banner == null) banner = new MarkerBanner(map, marker, density);
            banner.configure(data, direction, autoBannerExpanded, appearance);
        } else if (banner != null) {
            banner.dispose();
            banner = null;
            autoBannerExpanded = false;
        }
    }

    void pan(int direction, boolean animated) {
        if (appearance != null) appearance.pan(direction, animated);
        if (banner != null) banner.pan(direction, animated);
    }

    void applyVisibility(boolean visible, int direction, float groundOffset) {
        setVisible(visible);
        if (!visible) autoBannerExpanded = false;
        if (appearance != null) appearance.syncVisibility(visible, direction, groundOffset);
        if (banner != null) banner.syncVisibility(direction, bannerExpanded || autoBannerExpanded);
    }

    void groundOffset(float value) {
        if (appearance == null) return;
        appearance.setGroundOffset(value);
        if (banner != null) banner.updateAnchors();
    }

    LatLng position() { return logicalPosition; }

    boolean needsPanUpdate() {
        // showAnchorDot 控制当前业务标记；其他旧标记的摇摆和展开横幅仍可沿用原配置。
        return panEnabled && visible && alpha > 0;
    }

    boolean eligibleForAutoBanner() {
        return showAnchorDot && !bannerManuallyControlled && !bannerExpanded &&
            banner != null && visible && alpha > 0;
    }

    void setAutoBannerExpanded(boolean expanded) {
        if (bannerManuallyControlled || banner == null) return;
        autoBannerExpanded = expanded;
        banner.setAutoExpanded(expanded);
    }

    void disposeAppearance() {
        if (appearance != null) {
            appearance.dispose();
            appearance = null;
        }
        if (banner != null) {
            banner.dispose();
            banner = null;
        }
    }

    private final String mapMarkerId;

    private final boolean clusterable;

    MarkerController(final Marker marker, final boolean clusterable,
                     com.huawei.hms.maps.HuaweiMap map, float density) {
        this.marker = marker;
        this.map = map;
        this.density = density;
        visible = marker.isVisible();
        alpha = marker.getAlpha();
        logicalPosition = marker.getPosition();
        mapMarkerId = marker.getId();
        this.clusterable = clusterable;
    }

    @Override
    public void delete() {
        disposeAppearance();
        marker.remove();
    }

    @Override
    public void setAlpha(final float alpha) {
        if (this.alpha == alpha) return;
        marker.setAlpha(alpha);
        this.alpha = alpha;
        if (appearance != null) appearance.setAlpha(alpha);
    }

    @Override
    public void setClusterable(final boolean isClusterable) {
    }

    @Override
    public void setAnchor(final float u, final float v) {
        marker.setMarkerAnchor(u, v);
    }

    @Override
    public void setClickable(final boolean clickable) {
        marker.setClickable(clickable);
    }

    @Override
    public void setDraggable(final boolean draggable) {
        marker.setDraggable(draggable);
    }

    @Override
    public void setFlat(final boolean flat) {
        marker.setFlat(flat);
    }

    @Override
    public void setIcon(final BitmapDescriptor bitmapDescriptor) {
        marker.setIcon(bitmapDescriptor);
    }

    @Override
    public void setInfoWindowAnchor(final float u, final float v) {
        marker.setInfoWindowAnchor(u, v);
    }

    @Override
    public void setInfoWindowText(final String title, final String snippet) {
        marker.setTitle(title);
        marker.setSnippet(snippet);
    }

    @Override
    public void setPosition(final LatLng position) {
        // 只有业务位置真正变化时才同步头像、定位点和横幅的经纬度。
        if (position.equals(logicalPosition)) return;
        logicalPosition = position;
        marker.setPosition(position);
        if (appearance != null) appearance.setPosition(position);
        if (banner != null) banner.setPosition(position);
    }

    @Override
    public void setRotation(final float rotation) {
        marker.setRotation(rotation);
    }

    @Override
    public void setVisible(final boolean visible) {
        if (this.visible == visible) return;
        marker.setVisible(visible);
        this.visible = visible;
    }

    @Override
    public void setZIndex(final float zIndex) {
        marker.setZIndex(zIndex);
    }

    @Override
    public void setAnimationSet(final AnimationSet animationSet) {
        marker.setAnimation(animationSet);
    }

    @Override
    public void startAnimation() {
        marker.startAnimation();
    }

    String getMapMarkerId() {
        return mapMarkerId;
    }

    boolean isClickable() {
        return marker.isClickable();
    }

    boolean isClusterable() {
        return clusterable;
    }

    void showInfoWindow() {
        marker.showInfoWindow();
    }

    void hideInfoWindow() {
        marker.hideInfoWindow();
    }

    boolean isInfoWindowShown() {
        return marker.isInfoWindowShown();
    }
}
