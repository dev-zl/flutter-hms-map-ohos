package com.huawei.hms.flutter.map.map;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.FrameLayout;

import com.huawei.hms.flutter.map.constants.Channel;
import com.huawei.hms.maps.HuaweiMap;

import java.util.Collections;
import java.util.Map;

import io.flutter.plugin.common.BinaryMessenger;
import io.flutter.plugin.common.MethodCall;
import io.flutter.plugin.common.MethodChannel;
import io.flutter.plugin.common.StandardMethodCodec;

/** Map-scoped channel and fixed-size dots. The underlying MapView owns all gestures. */
final class NewMassPointOverlay {
    private final MethodChannel channel;
    private final FrameLayout container;
    private final Handler main = new Handler(Looper.getMainLooper());
    private HuaweiMap map;
    private PointView view;
    private NewMassPointIndex dataset;
    private TerritoryLabelLayout.Label[] labels = TerritoryLabelLayout.EMPTY;
    // Builds are ordered by the channel's serial background queue; disposal may run on main.
    private volatile NewMassPointIndex latest;
    private final MapUtils mapUtils;
    private NewMassPointMapRenderer renderer;
    private boolean useCanvas;
    private volatile boolean disposed;

    NewMassPointOverlay(FrameLayout container, BinaryMessenger messenger, int mapId, MapUtils mapUtils) {
        this.mapUtils = mapUtils;
        this.container = container;
        // Serial decoding and indexing preserve set/clear order without blocking Android's UI thread.
        channel = new MethodChannel(messenger, Channel.CHANNEL + "_" + mapId + "/NewMassPointOverlay",
                StandardMethodCodec.INSTANCE, messenger.makeBackgroundTaskQueue());
        channel.setMethodCallHandler(this::handle);
    }

    private void handle(MethodCall call, MethodChannel.Result result) {
        boolean append = "addPoints".equals(call.method);
        if (!append && !"setPoints".equals(call.method)) {
            result.notImplemented();
            return;
        }
        if (append && !(call.arguments instanceof Map)) {
            result.error("invalid_points", "Expected points and verticalOffset", null);
            return;
        }
        Object payload = append ? call.argument("points") : call.arguments;
        Object offset = append ? call.argument("verticalOffset") : Integer.valueOf(0);
        if (!(payload instanceof double[]) || !(offset instanceof Number)) {
            result.error("invalid_points", "Expected a Float64List", null);
            return;
        }
        double[] values = (double[]) payload;
        if (append && values.length == 0) { result.success(null); return; }
        final NewMassPointIndex index;
        try {
            index = values.length == 0 || disposed ? null
                    : new NewMassPointIndex(values, append ? latest : null, ((Number) offset).doubleValue());
            latest = index;
            if (disposed) latest = null;
        } catch (IllegalArgumentException ex) {
            result.error("invalid_points", ex.getMessage(), null);
            return;
        }
        main.post(() -> {
            if (disposed) {
                result.error("map_disposed", "The map was disposed", null);
                return;
            }
            mapUtils.setNewGroundOffsets(index == null ? Collections.emptyMap() : index.groundOffsets);
            dataset = index;
            applyDataset();
            result.success(null);
        });
    }

    void setMap(HuaweiMap map) {
        if (disposed) return;
        this.map = map;
        applyDataset();
    }

    // This map has a single pre-swap hook. Share it so points and labels use
    // the exact same native camera frame without competing for the hook.
    void setTerritoryLabels(TerritoryLabelLayout.Label[] labels) {
        if (disposed) return;
        this.labels = labels;
        applyDataset();
    }

    void invalidateLabels() {
        if (renderer != null) renderer.requestRender();
        if (view != null) view.invalidate();
    }

    private void applyDataset() {
        if (dataset == null && labels.length == 0) {
            removeRenderer();
            removeView();
            return;
        }
        if (map == null) return;
        if (renderer == null && !useCanvas) {
            renderer = NewMassPointMapRenderer.attach(container.getChildAt(0), this::fallback);
        }
        if (renderer != null) {
            removeView();
            renderer.setContent(dataset, labels);
        } else {
            if (view == null) {
                view = new PointView(container.getContext());
                container.addView(view, 1, new FrameLayout.LayoutParams(-1, -1));
            }
            view.index = dataset;
            view.invalidate();
        }
    }

    private void fallback(NewMassPointMapRenderer source) {
        if (renderer != source || disposed) return;
        useCanvas = true;
        removeRenderer();
        applyDataset();
    }

    private void removeRenderer() {
        if (renderer != null) {
            renderer.detach();
            renderer = null;
        }
    }

    void cameraChanged() {
        if (view != null) view.invalidate();
    }

    void geometryChanged() {
        if (view != null) {
            view.frame.invalidateCalibration();
            cameraChanged();
        }
    }

    private void removeView() {
        if (view != null) {
            view.index = null;
            container.removeView(view);
            view = null;
        }
    }

    void dispose() {
        if (disposed) return;
        disposed = true;
        latest = null;
        channel.setMethodCallHandler(null);
        dataset = null;
        labels = TerritoryLabelLayout.EMPTY;
        removeRenderer();
        removeView();
        map = null;
    }

    private final class PointView extends View {
        final NewMassPointProjection frame = new NewMassPointProjection();
        final NewMassPointBatch batch = new NewMassPointBatch();
        NewMassPointIndex index;
        final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        final RectF rect = new RectF();

        PointView(Context context) {
            super(context);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override protected void onDraw(Canvas canvas) {
            if (map == null) return;
            for (TerritoryLabelLayout.Label label : labels) {
                if (label.bitmap == null) continue;
                float w = label.width * label.scale / 2, h = label.height * label.scale / 2;
                float y = label.y + label.offsetY * label.scale;
                rect.set(label.x - w, y - h, label.x + w, y + h);
                canvas.drawBitmap(label.bitmap, null, rect, paint);
            }
            if (index == null) return;
            if (!frame.update(map, getWidth(), getHeight(),
                    getResources().getDisplayMetrics().density)) {
                // The SDK may be ready before its first valid camera projection.
                postInvalidateDelayed(100);
                return;
            }
            batch.draw(canvas, index, frame);
        }
    }
}
