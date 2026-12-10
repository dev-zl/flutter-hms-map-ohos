package com.huawei.hms.flutter.map.map;

import android.content.Context;
import android.graphics.Canvas;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.FrameLayout;

import com.huawei.hms.flutter.map.constants.Channel;
import com.huawei.hms.maps.HuaweiMap;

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
    private NewMassPointMapRenderer renderer;
    private boolean useCanvas;
    private volatile boolean disposed;

    NewMassPointOverlay(FrameLayout container, BinaryMessenger messenger, int mapId) {
        this.container = container;
        // Serial decoding and indexing preserve set/clear order without blocking Android's UI thread.
        channel = new MethodChannel(messenger, Channel.CHANNEL + "_" + mapId + "/NewMassPointOverlay",
                StandardMethodCodec.INSTANCE, messenger.makeBackgroundTaskQueue());
        channel.setMethodCallHandler(this::handle);
    }

    private void handle(MethodCall call, MethodChannel.Result result) {
        if (!"setPoints".equals(call.method)) {
            result.notImplemented();
            return;
        }
        if (!(call.arguments instanceof double[])) {
            result.error("invalid_points", "Expected a Float64List", null);
            return;
        }
        double[] values = (double[]) call.arguments;
        final NewMassPointIndex index;
        try {
            index = values.length == 0 || disposed ? null : new NewMassPointIndex(values);
        } catch (IllegalArgumentException ex) {
            result.error("invalid_points", ex.getMessage(), null);
            return;
        }
        main.post(() -> {
            if (disposed) {
                result.error("map_disposed", "The map was disposed", null);
                return;
            }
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

    private void applyDataset() {
        if (dataset == null) {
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
            renderer.setIndex(dataset);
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
        channel.setMethodCallHandler(null);
        dataset = null;
        removeRenderer();
        removeView();
        map = null;
    }

    private final class PointView extends View {
        final NewMassPointProjection frame = new NewMassPointProjection();
        final NewMassPointBatch batch = new NewMassPointBatch();
        NewMassPointIndex index;

        PointView(Context context) {
            super(context);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override protected void onDraw(Canvas canvas) {
            if (map == null || index == null) return;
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
