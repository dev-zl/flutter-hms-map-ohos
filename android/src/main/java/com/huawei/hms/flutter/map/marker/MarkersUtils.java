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

import android.app.Application;
import android.os.Handler;
import android.os.Looper;
import android.view.Choreographer;

import com.huawei.hms.flutter.map.constants.Method;
import com.huawei.hms.flutter.map.constants.Param;
import com.huawei.hms.flutter.map.logger.HMSLogger;
import com.huawei.hms.flutter.map.utils.Convert;
import com.huawei.hms.flutter.map.utils.ToJson;
import com.huawei.hms.maps.HuaweiMap;
import com.huawei.hms.flutter.map.map.CameraFrame;
import com.huawei.hms.maps.model.LatLng;
import com.huawei.hms.maps.model.LatLngBounds;
import com.huawei.hms.maps.model.Marker;
import com.huawei.hms.maps.model.MarkerOptions;

import io.flutter.plugin.common.BinaryMessenger;
import io.flutter.plugin.common.MethodCall;
import io.flutter.plugin.common.MethodChannel;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

public class MarkersUtils {
    private HuaweiMap huaweiMap;
    public final EmojiAnimator emojiAnimator = new EmojiAnimator();
    private final MarkerImages images = new MarkerImages();
    private final CameraFrame.Viewport viewport = new CameraFrame.Viewport();
    private final MarkerZoomIndex zoomIndex = new MarkerZoomIndex();
    private final float density;
    private int panDirection = -1;
    private boolean cameraMoving;
    private Map<LatLng, Float> newGroundOffsets = Collections.emptyMap();
    private final Map<LatLng, Float> groundOffsets = new HashMap<>();
    // 仅索引需要偏移且业务可见的标记；方向变化时按视野查询，不扫 idsOnMap。
    private static final double PAN_CELL_SIZE = 0.02;
    private final Map<String, Map<String, MarkerController>> panCells = new HashMap<>();
    private final Map<String, String> panCellById = new HashMap<>();
    private final Handler bannerHandler = new Handler(Looper.getMainLooper());
    private final List<String> autoBannerQueue = new ArrayList<>();
    private final List<String> autoBannerBatch = new ArrayList<>();
    private int autoBannerCursor;
    private final Runnable startAutoBanners = this::startAutoBannerRotation;
    private final Runnable nextAutoBannerBatch = this::advanceAutoBannerBatch;
    private final Runnable closeAutoBannerBatch = this::finishAutoBannerBatch;

    private final MethodChannel mChannel;

    private BinaryMessenger messenger;

    private final Map<String, MarkerController> idsOnMap;

    private final Map<String, String> ids;

    private final HMSLogger logger;

    public MarkersUtils(final MethodChannel mChannel, final Application application) {
        density = application.getResources().getDisplayMetrics().density;
        idsOnMap = new HashMap<>();
        ids = new HashMap<>();
        this.mChannel = mChannel;
        logger = HMSLogger.getInstance(application);
    }

    public void setMap(final HuaweiMap huaweiMap) {
        this.huaweiMap = huaweiMap;
        emojiAnimator.setMap(huaweiMap, density);
    }

    // 批量新增跨帧执行，后到的修改、删除不能越过尚未创建的标记。
    private static final long INSERT_BUDGET_NS = 5_000_000L;
    private final ArrayDeque<MarkerCommand> commands = new ArrayDeque<>();
    private final Choreographer.FrameCallback nextSlice = time -> drainCommands();
    private boolean disposed;

    private static final class MarkerCommand {
        final MethodCall call;
        final MethodChannel.Result result;
        final List<HashMap<String, Object>> inserts;
        int index;

        MarkerCommand(MethodCall call, MethodChannel.Result result) {
            this.call = call;
            this.result = result;
            inserts = call.argument(Param.MARKERS_TO_INSERT);
        }
    }

    public void submit(MethodCall call, BinaryMessenger messenger, MethodChannel.Result result) {
        if (disposed) {
            result.error("map_disposed", "Map was disposed", null);
            return;
        }
        this.messenger = messenger;
        commands.addLast(new MarkerCommand(call, result));
        if (commands.size() == 1) drainCommands();
    }

    private void drainCommands() {
        long deadline = System.nanoTime() + INSERT_BUDGET_NS;
        while (!commands.isEmpty()) {
            MarkerCommand command = commands.getFirst();
            try {
                if (command.index == 0) setMarkerVisibility(command.call.argument("markerVisibility"));
                while (command.inserts != null && command.index < command.inserts.size()) {
                    insert(command.inserts.get(command.index++), messenger);
                    if (command.index < command.inserts.size() && System.nanoTime() >= deadline) {
                        Choreographer.getInstance().postFrameCallback(nextSlice);
                        return;
                    }
                }
                updateMulti(command.call.argument(Param.MARKERS_TO_UPDATE));
                deleteMulti(command.call.argument(Param.MARKERS_TO_DELETE));
            } catch (RuntimeException error) {
                commands.removeFirst();
                command.result.error("marker_update_failed", error.toString(), null);
                continue;
            }
            commands.removeFirst();
            command.result.success(true);
            if (!commands.isEmpty() && System.nanoTime() >= deadline) {
                Choreographer.getInstance().postFrameCallback(nextSlice);
                return;
            }
        }
    }

    public void insertMulti(final List<HashMap<String, Object>> markerList, final BinaryMessenger messenger) {
        this.messenger = messenger;
        if (markerList == null) {
            return;
        }

        for (final HashMap<String, Object> markerToAdd : markerList) {
            insert(markerToAdd, messenger);
        }
    }

    private void insert(final HashMap<String, Object> marker, final BinaryMessenger messenger) {
        if (huaweiMap == null) {
            return;
        }
        if (marker == null) {
            return;
        }

        final MarkerBuilder markerBuilder = new MarkerBuilder();
        MarkerImages.Avatar avatar = images.avatar(marker);
        final String id = Convert.processMarkerOptions(marker, markerBuilder, messenger,
            avatar == null ? null : avatar.icon);
        final MarkerOptions options = markerBuilder.build();

        Double minimum = minZoom(marker);
        boolean visible = !Boolean.FALSE.equals(marker.get("visible"));
        if (visible && minimum != null && zoomIndex.isEmpty()) refreshZoom();
        boolean eligible = zoomIndex.eligible(minimum, options.getPosition());
        if (!eligible) options.visible(false);
        logger.startMethodExecutionTimer("addMarker");
        final Marker newMarker = huaweiMap.addMarker(options);
        logger.sendSingleEvent("addMarker");

        final MarkerController controller = new MarkerController(
            newMarker, markerBuilder.isClusterable(), huaweiMap, density);
        controller.minShowMapZoom = minimum;
        Map<String, Object> display = withVisibility(marker, visible && eligible);
        if (markerBuilder.getAnimationSet() != null) controller.setAnimationSet(markerBuilder.getAnimationSet());
        controller.configureAppearance(display, images, avatar,
            groundOffsetAt(controller.position()), panDirection);

        MarkerController previous = idsOnMap.remove(id);
        if (previous != null) {
            if (previous.minShowMapZoom != null) zoomIndex.remove(id, previous.minShowMapZoom, previous.position());
            ids.remove(previous.getMapMarkerId());
            emojiAnimator.remove(id);
            previous.delete();
        }
        if (visible && minimum != null) zoomIndex.insert(id, minimum, controller.position());
        idsOnMap.put(id, controller);
        // 标记交给原生地图管理，动画调度器只负责更新其图标。
        emojiAnimator.configure(id, newMarker, display);
        ids.put(newMarker.getId(), id);
        reindexPanMarker(id, controller);
    }

    private void update(final HashMap<String, Object> marker) {
        if (marker == null) {
            return;
        }
        final String markerId = getId(marker);
        final MarkerController markerController = idsOnMap.get(markerId);
        if (markerController != null) {
            Double minimum = minZoom(marker);
            boolean visible = !Boolean.FALSE.equals(marker.get("visible"));
            if (markerController.minShowMapZoom != null) zoomIndex.remove(markerId, markerController.minShowMapZoom, markerController.position());
            markerController.minShowMapZoom = minimum;
            LatLng position = marker.containsKey(Param.POSITION)
                    ? Convert.toLatLng(marker.get(Param.POSITION)) : markerController.position();
            if (visible && minimum != null) {
                if (zoomIndex.isEmpty()) refreshZoom();
                zoomIndex.insert(markerId, minimum, position);
            }
            Map<String, Object> display = withVisibility(marker, visible && zoomIndex.eligible(minimum, position));
            MarkerImages.Avatar avatar = images.avatar(display);
            Convert.processMarkerOptions(display, markerController, messenger,
                avatar == null ? null : avatar.icon);
            markerController.configureAppearance(display, images, avatar,
                groundOffsetAt(markerController.position()), panDirection);
            emojiAnimator.configure(markerId, markerController.nativeMarker(), display);
            reindexPanMarker(markerId, markerController);
        }
    }

    private static Map<String, Object> withVisibility(Map<String, Object> data, boolean visible) {
        if (Boolean.valueOf(visible).equals(data.get(Param.VISIBLE))) return data;
        Map<String, Object> copy = new HashMap<>(data);
        copy.put(Param.VISIBLE, visible);
        return copy;
    }

    private static Double minZoom(Map<String, Object> marker) {
        Object value = marker.get("minShowMapZoom");
        if (!(value instanceof Number)) return null;
        double level = ((Number) value).doubleValue();
        return Double.isNaN(level) || Double.isInfinite(level) ? null : level;
    }

    public void invalidateProjection() {
        viewport.reset();
    }

    private void refreshZoom() {
        CameraFrame frame = new CameraFrame(huaweiMap, cameraMoving);
        zoomIndex.move(frame.position().zoom, viewport.bounds(frame), this::applyZoom);
    }

    private void applyZoom(String id, boolean eligible) {
        MarkerController controller = idsOnMap.get(id);
        if (controller == null) return;
        emojiAnimator.invalidateViewport();
        controller.applyVisibility(eligible, panDirection, groundOffsetAt(controller.position()));
        reindexPanMarker(id, controller);
    }

    public void updateMulti(final List<HashMap<String, Object>> marker) {
        if (marker == null) {
            return;
        }

        for (final HashMap<String, Object> markerToChange : marker) {
            update(markerToChange);
        }
    }

    public void setMarkerVisibility(Map<String, Boolean> changes) {
        if (changes == null || changes.isEmpty()) return;
        for (Map.Entry<String, Boolean> entry : changes.entrySet()) {
            MarkerController controller = idsOnMap.get(entry.getKey());
            if (controller == null) continue;
            if (controller.minShowMapZoom != null) {
                if (entry.getValue()) {
                    if (zoomIndex.isEmpty()) refreshZoom();
                    zoomIndex.insert(entry.getKey(), controller.minShowMapZoom, controller.position());
                } else {
                    zoomIndex.remove(entry.getKey(), controller.minShowMapZoom, controller.position());
                }
            }
            controller.setAlpha(entry.getValue() ? 1f : 0f);
            controller.applyVisibility(entry.getValue() && zoomIndex.eligible(controller.minShowMapZoom, controller.position()), panDirection,
                    groundOffsetAt(controller.position()));
            reindexPanMarker(entry.getKey(), controller);
        }
        emojiAnimator.invalidateViewport();
    }

    public void deleteMulti(final List<String> markerList) {
        if (markerList == null) {
            return;
        }

        for (final String id : markerList) {
            if (id == null) {
                continue;
            }

            // 先注销换帧任务，再移除原生标记。
            emojiAnimator.remove(id);
            final MarkerController markerController = idsOnMap.remove(id);
            removePanMarker(id);
            if (markerController != null) {

                if (markerController.minShowMapZoom != null) zoomIndex.remove(id, markerController.minShowMapZoom, markerController.position());
                logger.startMethodExecutionTimer("removeMarker");
                markerController.delete();
                logger.sendSingleEvent("removeMarker");

                ids.remove(markerController.getMapMarkerId());
            }
        }
    }

    public void isMarkerClusterable(final String id, final MethodChannel.Result result) {
        final MarkerController markerController = idsOnMap.get(id);
        if (markerController == null) {
            return;
        }
        result.success(markerController.isClusterable());
    }

    public void showInfoWindow(final String id, final MethodChannel.Result result) {
        final MarkerController markerController = idsOnMap.get(id);
        if (markerController == null) {
            return;
        }

        markerController.showInfoWindow();
        result.success(null);
    }

    public void hideInfoWindow(final String id, final MethodChannel.Result result) {
        final MarkerController markerController = idsOnMap.get(id);
        if (markerController == null) {
            return;
        }

        markerController.hideInfoWindow();
        result.success(null);
    }

    public void isInfoWindowShown(final String id, final MethodChannel.Result result) {
        final MarkerController markerController = idsOnMap.get(id);
        if (markerController == null) {
            return;
        }
        result.success(markerController.isInfoWindowShown());
    }

    public boolean onMarkerClick(final String idOnMap) {
        logger.startMethodExecutionTimer("onMarkerClick");
        final String id = ids.get(idOnMap);
        if (id == null) {
            return false;
        }
        mChannel.invokeMethod(Method.MARKER_CLICK, markerIdToJson(id));
        logger.sendSingleEvent("onMarkerClick");

        final MarkerController markerController = idsOnMap.get(id);

        if (markerController != null) {
            markerController.showInfoWindow();
            return markerController.isClickable();
        }
        return false;

    }

    public void onMarkerDragEnd(final String idOnMap, final LatLng latLng) {
        final String id = ids.get(idOnMap);
        if (id == null) {
            return;
        }

        MarkerController controller = idsOnMap.get(id);
        if (controller != null && controller.minShowMapZoom != null && zoomIndex.isShown(id)) {
            zoomIndex.remove(id, controller.minShowMapZoom, controller.position());
            controller.setPosition(latLng);
            zoomIndex.insert(id, controller.minShowMapZoom, latLng);
            applyZoom(id, zoomIndex.isShown(id));
        }

        final Map<String, Object> args = new HashMap<>();
        args.put(Param.MARKER_ID, id);
        args.put(Param.POSITION, ToJson.latLng(latLng));
        mChannel.invokeMethod(Method.MARKER_ON_DRAG_END, args);
    }

    public void onMarkerDragStart(final String idOnMap, final LatLng latLng) {
        final String id = ids.get(idOnMap);
        if (id == null) {
            return;
        }

        final Map<String, Object> args = new HashMap<>();
        args.put(Param.MARKER_ID, id);
        args.put(Param.POSITION, ToJson.latLng(latLng));
        mChannel.invokeMethod(Method.MARKER_ON_DRAG_START, args);
    }

    public void onMarkerDrag(final String idOnMap, final LatLng latLng) {
        final String id = ids.get(idOnMap);
        if (id == null) {
            return;
        }

        final Map<String, Object> args = new HashMap<>();
        args.put(Param.MARKER_ID, id);
        args.put(Param.POSITION, ToJson.latLng(latLng));
        mChannel.invokeMethod(Method.MARKER_ON_DRAG, args);
    }

    public void onInfoWindowClick(final String idOnMap) {
        final String markerId = ids.get(idOnMap);
        if (markerId == null) {
            return;
        }

        mChannel.invokeMethod(Method.INFO_WINDOW_CLICK, markerIdToJson(markerId));
    }

    public void onInfoWindowLongClick(final String idOnMap) {
        final String markerId = ids.get(idOnMap);
        if (markerId == null) {
            return;
        }

        mChannel.invokeMethod(Method.INFO_WINDOW_LONG_CLICK, markerIdToJson(markerId));
    }

    public void onInfoWindowClose(final String idOnMap) {
        final String markerId = ids.get(idOnMap);
        if (markerId == null) {
            return;
        }

        mChannel.invokeMethod(Method.INFO_WINDOW_CLOSE, markerIdToJson(markerId));
    }

    private static String getId(final HashMap<String, Object> marker) {
        return (String) marker.get(Param.MARKER_ID);
    }

    private static HashMap<String, Object> markerIdToJson(final String markerId) {
        if (markerId == null) {
            return null;
        }

        final HashMap<String, Object> data = new HashMap<>();
        data.put(Param.MARKER_ID, markerId);
        return data;
    }

    public void setPanDirection(int direction) {
        if (direction == panDirection || huaweiMap == null) return;
        panDirection = direction;
        if (!panCells.isEmpty()) {
            refreshVisiblePanMarkers(true, huaweiMap.getProjection().getVisibleRegion().latLngBounds);
        }
    }

    private void refreshVisiblePanMarkers(boolean animated, LatLngBounds bounds) {
        for (String id : visiblePanMarkerIds(bounds)) {
            MarkerController controller = idsOnMap.get(id);
            if (controller != null) controller.pan(panDirection, animated);
        }
    }

    private List<String> visiblePanMarkerIds(LatLngBounds bounds) {
        List<String> visible = new ArrayList<>();
        int south = cell(bounds.southwest.latitude);
        int north = cell(bounds.northeast.latitude);
        int west = cell(bounds.southwest.longitude);
        int east = cell(bounds.northeast.longitude);
        long cellCount = (long) (north - south + 1) *
            (west <= east ? east - west + 1 : cell(180) - west + east - cell(-180) + 2);
        // 大视野下遍历已有网格比枚举大量空网格更省时。
        if (cellCount > panCells.size()) {
            for (Map<String, MarkerController> bucket : panCells.values()) {
                addVisiblePanIds(bucket, bounds, visible);
            }
            return visible;
        }
        for (int lat = south; lat <= north; lat++) {
            if (west <= east) {
                for (int lon = west; lon <= east; lon++) {
                    addVisiblePanIds(panCells.get(lat + ":" + lon), bounds, visible);
                }
            } else {
                for (int lon = west; lon <= cell(180); lon++) {
                    addVisiblePanIds(panCells.get(lat + ":" + lon), bounds, visible);
                }
                for (int lon = cell(-180); lon <= east; lon++) {
                    addVisiblePanIds(panCells.get(lat + ":" + lon), bounds, visible);
                }
            }
        }
        return visible;
    }

    private static int cell(double coordinate) {
        return (int) Math.floor(coordinate / PAN_CELL_SIZE);
    }

    private static String panCell(LatLng position) {
        return cell(position.latitude) + ":" + cell(position.longitude);
    }

    private void removePanMarker(String id) {
        String key = panCellById.remove(id);
        if (key == null) return;
        Map<String, MarkerController> bucket = panCells.get(key);
        bucket.remove(id);
        if (bucket.isEmpty()) panCells.remove(key);
    }

    private void reindexPanMarker(String id, MarkerController controller) {
        // 增删、坐标变化或业务显隐变化后维护索引；隐藏标记不入索引。
        removePanMarker(id);
        if (!controller.needsPanUpdate()) return;
        String key = panCell(controller.position());
        panCells.computeIfAbsent(key, ignored -> new HashMap<>()).put(id, controller);
        panCellById.put(id, key);
    }

    private static void addVisiblePanIds(Map<String, MarkerController> bucket,
                                         LatLngBounds bounds, List<String> result) {
        if (bucket == null) return;
        for (Map.Entry<String, MarkerController> entry : bucket.entrySet()) {
            if (bounds.contains(entry.getValue().position())) result.add(entry.getKey());
        }
    }

    /** 地图移动时只清空待播放队列；视野内已展开的横幅继续计时。 */
    public void onCameraMoveStarted() {
        cameraMoving = true;
        cancelAutoBannerRotation();
    }

    private void cancelAutoBannerRotation() {
        resetAutoBannerQueue();
        if (huaweiMap != null && !autoBannerBatch.isEmpty()) {
            pruneAutoBannerBatch(huaweiMap.getProjection().getVisibleRegion().latLngBounds);
        }
    }

    private void resetAutoBannerQueue() {
        bannerHandler.removeCallbacks(startAutoBanners);
        bannerHandler.removeCallbacks(nextAutoBannerBatch);
        autoBannerQueue.clear();
        autoBannerCursor = 0;
    }

    /** 每帧只检查当前展开的最多 3 个标记；业务隐藏或离开视野才提前收起。 */
    private void pruneAutoBannerBatch(LatLngBounds bounds) {
        autoBannerBatch.removeIf(id -> {
            MarkerController controller = idsOnMap.get(id);
            boolean visible = controller != null && controller.eligibleForAutoBanner()
                && bounds.contains(controller.position());
            if (!visible && controller != null) controller.setAutoBannerExpanded(false);
            return !visible;
        });
        if (autoBannerBatch.isEmpty()) bannerHandler.removeCallbacks(closeAutoBannerBatch);
    }

    // 同一次停止回调只读取一次投影，刚进入视野的标记不补播动画。
    public void onCameraIdle(CameraFrame frame) {
        cameraMoving = false;
        resetAutoBannerQueue();
        if (huaweiMap == null) return;
        if (!zoomIndex.isEmpty() || !panCells.isEmpty() || !autoBannerBatch.isEmpty()) {
            LatLngBounds bounds = viewport.bounds(frame);
            emojiAnimator.onCameraBounds(bounds);
            if (!zoomIndex.isEmpty()) zoomIndex.move(frame.position().zoom, bounds, this::applyZoom);
            if (!panCells.isEmpty()) refreshVisiblePanMarkers(false, bounds);
            if (!autoBannerBatch.isEmpty()) pruneAutoBannerBatch(bounds);
        }
        bannerHandler.postDelayed(startAutoBanners, 500);
    }

    private void startAutoBannerRotation() {
        if (huaweiMap == null) return;
        autoBannerQueue.addAll(visiblePanMarkerIds(
            huaweiMap.getProjection().getVisibleRegion().latLngBounds));
        autoBannerQueue.removeAll(autoBannerBatch);
        Collections.sort(autoBannerQueue);
        if (autoBannerBatch.isEmpty()) advanceAutoBannerBatch();
    }

    private void advanceAutoBannerBatch() {
        LatLngBounds bounds = huaweiMap.getProjection().getVisibleRegion().latLngBounds;
        while (autoBannerBatch.size() < 3 && autoBannerCursor < autoBannerQueue.size()) {
            String id = autoBannerQueue.get(autoBannerCursor++);
            MarkerController controller = idsOnMap.get(id);
            if (controller == null || !controller.eligibleForAutoBanner()
                || !bounds.contains(controller.position())) continue;
            controller.setAutoBannerExpanded(true);
            autoBannerBatch.add(id);
        }
        if (!autoBannerBatch.isEmpty()) {
            bannerHandler.postDelayed(closeAutoBannerBatch, 4000);
        }
    }

    private void finishAutoBannerBatch() {
        for (String id : autoBannerBatch) {
            MarkerController controller = idsOnMap.get(id);
            if (controller != null) controller.setAutoBannerExpanded(false);
        }
        autoBannerBatch.clear();
        if (autoBannerCursor < autoBannerQueue.size()) {
            // 留出收起动画时间，保证屏幕上同时展开的横幅不超过 3 个。
            bannerHandler.postDelayed(nextAutoBannerBatch, 500);
        }
    }

    private float groundOffsetAt(LatLng position) {
        Float offset = newGroundOffsets.get(position);
        return offset != null ? offset : groundOffsets.getOrDefault(position, 0f);
    }

    public void setNewGroundOffsets(Map<LatLng, Float> offsets) {
        if (newGroundOffsets.isEmpty() && offsets.isEmpty()) return;
        Map<LatLng, Float> previous = newGroundOffsets;
        newGroundOffsets = offsets;
        for (MarkerController controller : idsOnMap.values()) {
            LatLng position = controller.position();
            if (!java.util.Objects.equals(previous.get(position), offsets.get(position))) {
                controller.groundOffset(groundOffsetAt(position));
            }
        }
    }

    public void setGroundPoints(List<?> points, float offset) {
        if (points == null) return;
        for (Object value : points) {
            List<?> center = (List<?>) ((Map<?, ?>) value).get("center");
            groundOffsets.put(new LatLng(
                ((Number) center.get(0)).doubleValue(),
                ((Number) center.get(1)).doubleValue()), offset);
        }
        for (MarkerController controller : idsOnMap.values()) {
            controller.groundOffset(groundOffsetAt(controller.position()));
        }
    }

    public void onCameraMove(CameraFrame frame) {
        if (huaweiMap == null || (zoomIndex.isEmpty() && autoBannerBatch.isEmpty())) return;
        LatLngBounds bounds = viewport.bounds(frame);
        emojiAnimator.onCameraBounds(bounds);
        if (!zoomIndex.isEmpty()) {
            float zoom = frame.position().zoom;
            zoomIndex.move(zoom, bounds, this::applyZoom);
        }
        if (!autoBannerBatch.isEmpty()) pruneAutoBannerBatch(bounds);
    }

    public void disposeAppearances() {
        disposed = true;
        if (!commands.isEmpty()) Choreographer.getInstance().removeFrameCallback(nextSlice);
        while (!commands.isEmpty()) {
            commands.removeFirst().result.error("map_disposed", "Map was disposed", null);
        }
        images.clear();
        emojiAnimator.dispose();
        cancelAutoBannerRotation();
        bannerHandler.removeCallbacks(closeAutoBannerBatch);
        autoBannerBatch.clear();
        for (MarkerController controller : idsOnMap.values()) controller.disposeAppearance();
        panCells.clear();
        panCellById.clear();
        groundOffsets.clear();
        newGroundOffsets = Collections.emptyMap();
    }

    public void startAnimation(final String id) {
        final MarkerController markerController = idsOnMap.get(id);
        if (markerController != null) {
            markerController.startAnimation();
        }
    }

}
