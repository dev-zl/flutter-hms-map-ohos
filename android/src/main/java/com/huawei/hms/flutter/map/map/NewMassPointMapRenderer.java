package com.huawei.hms.flutter.map.map;

import android.opengl.EGL14;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.view.View;
import android.view.ViewGroup;

import com.huawei.hms.maps.bcn;
import com.huawei.hms.maps.bco;
import com.huawei.hms.maps.bft;
import com.huawei.hms.maps.bfu;
import com.huawei.map.MapController;

/** Runs on this map's GL thread after nativeRender and before buffer swap, including during flings. */
final class NewMassPointMapRenderer implements Runnable {
    interface Unavailable {
        void fallback(NewMassPointMapRenderer source);
    }
    private final View surface;
    private final MapController mapRenderer;
    private final Unavailable unsupported;
    private final NewMassPointProjection frame = new NewMassPointProjection();
    private final int[] dimension = new int[1];
    private volatile NewMassPointIndex index;
    private volatile TerritoryLabelLayout.Label[] labels = TerritoryLabelLayout.EMPTY;
    private EGLContext context;
    private NewMassPointGlBatch batch;
    private NewMassPointGl2Batch compatibilityBatch;
    private EGLDisplay display;
    private boolean usable;

    private NewMassPointMapRenderer(View surface, MapController mapRenderer, Unavailable unsupported) {
        this.surface = surface;
        this.mapRenderer = mapRenderer;
        this.unsupported = unsupported;
    }

    static NewMassPointMapRenderer attach(View root, Unavailable unsupported) {
        // These provider types belong to the project's pinned maps-basic AAR. Both native
        // SurfaceView and TextureView maps use the same per-instance MapController hook.
        if (root instanceof bft && ((bft) root).a instanceof bfu) {
            bfu provider = (bfu) ((bft) root).a;
            if (!(provider.s instanceof View) || provider.t == null) return null;
            NewMassPointMapRenderer renderer = new NewMassPointMapRenderer((View) provider.s, provider.t, unsupported);
            provider.t.newMassPointFrame = renderer;
            return renderer;
        }
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                NewMassPointMapRenderer hook = attach(group.getChildAt(i), unsupported);
                if (hook != null) return hook;
            }
        }
        return null;
    }

    void setContent(NewMassPointIndex value, TerritoryLabelLayout.Label[] labels) {
        index = value;
        this.labels = labels;
        requestRender();
    }

    void requestRender() {
        mapRenderer.requestRender();
    }

    void detach() {
        index = null;
        labels = TerritoryLabelLayout.EMPTY;
        if (mapRenderer.newMassPointFrame == this) mapRenderer.newMassPointFrame = null;
        Runnable cleanup = () -> {
            if (batch != null && EGL14.eglGetCurrentContext().equals(context)) batch.release();
            if (compatibilityBatch != null) compatibilityBatch.release(display);
            batch = null;
            compatibilityBatch = null;
        };
        if (surface instanceof GLSurfaceView) {
            ((GLSurfaceView) surface).queueEvent(cleanup);
        } else if (surface instanceof bcn) {
            bco thread = ((bcn) surface).a;
            if (thread != null) thread.a(cleanup);
        }
        mapRenderer.requestRender();
    }

    @Override public void run() {
        NewMassPointIndex current = index;
        TerritoryLabelLayout.Label[] currentLabels = labels;
        if (current == null && currentLabels.length == 0) return;
        EGLContext active = EGL14.eglGetCurrentContext();
        if (!active.equals(context)) {
            if (compatibilityBatch != null) compatibilityBatch.release(display);
            context = active;
            batch = null;
            compatibilityBatch = null;
            display = EGL14.eglGetCurrentDisplay();
            String version = GLES20.glGetString(GLES20.GL_VERSION);
            usable = version != null;
            if (usable && version.startsWith("OpenGL ES 3.")) batch = new NewMassPointGlBatch();
            else if (usable) compatibilityBatch = new NewMassPointGl2Batch();
            else surface.post(() -> unsupported.fallback(this));
        }
        if (!usable) return;
        EGLSurface target = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW);
        EGL14.eglQuerySurface(display, target, EGL14.EGL_WIDTH, dimension, 0);
        int width = dimension[0];
        EGL14.eglQuerySurface(display, target, EGL14.EGL_HEIGHT, dimension, 0);
        int height = dimension[0];
        if (!frame.updateRendered(mapRenderer, width, height, surface.getResources().getDisplayMetrics().density)) return;
        boolean drawn = batch != null ? batch.draw(current, frame, width, height, currentLabels)
                : compatibilityBatch.draw(current, frame, width, height, currentLabels);
        if (!drawn) {
            usable = false;
            surface.post(() -> unsupported.fallback(this));
        }
    }
}
