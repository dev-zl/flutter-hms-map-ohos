package com.huawei.hms.flutter.map.map;

import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;

/** GLES 2 has no core VAOs. Use a private context on the same unswapped map surface. */
final class NewMassPointGl2Batch implements NewMassPointIndex.Sink {
    private final TerritoryLabelBatch labelBatch = new TerritoryLabelBatch(true);
    private static final int CAPACITY = 1024, STRIDE = 24;
    private final ByteBuffer vertices = ByteBuffer.allocateDirect(CAPACITY * 4 * STRIDE).order(ByteOrder.nativeOrder());
    private final ShortBuffer indices = ByteBuffer.allocateDirect(CAPACITY * 6 * 2).order(ByteOrder.nativeOrder()).asShortBuffer();
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private int program, uViewport, count;

    NewMassPointGl2Batch() {
        for (int i = 0; i < CAPACITY; i++) {
            int v = 4 * i;
            indices.put((short) v).put((short) (v+1)).put((short) (v+2));
            indices.put((short) (v+2)).put((short) (v+1)).put((short) (v+3));
        }
        indices.flip();
    }

    private boolean create(EGLDisplay display, EGLContext host) {
        int[] configId = new int[1], found = new int[1];
        EGLConfig[] configs = new EGLConfig[1];
        if (!EGL14.eglQueryContext(display, host, EGL14.EGL_CONFIG_ID, configId, 0)
                || !EGL14.eglChooseConfig(display, new int[]{EGL14.EGL_CONFIG_ID, configId[0], EGL14.EGL_NONE},
                0, configs, 0, 1, found, 0) || found[0] == 0) return false;
        context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        return !context.equals(EGL14.EGL_NO_CONTEXT);
    }

    boolean draw(NewMassPointIndex index, NewMassPointProjection frame, int width, int height,
                 TerritoryLabelLayout.Label[] labels) {
        EGLDisplay display = EGL14.eglGetCurrentDisplay();
        EGLContext host = EGL14.eglGetCurrentContext();
        EGLSurface draw = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW);
        EGLSurface read = EGL14.eglGetCurrentSurface(EGL14.EGL_READ);
        if (context.equals(EGL14.EGL_NO_CONTEXT) && !create(display, host)) return false;
        // ES2 exposes no Java getter for saved vertex attribute pointers. A private EGL context
        // keeps the map renderer's vertex state intact. The map performs the single buffer swap.
        if (!EGL14.eglWaitClient() || !EGL14.eglMakeCurrent(display, draw, draw, context)) return false;
        try {
            if (program == 0 && !initialize()) return false;
            GLES20.glViewport(0, 0, width, height);
            GLES20.glUniform2f(uViewport, width, height);
            if (!labelBatch.draw(labels, frame, width, height)) return false;
            if (index != null) {
                index.draw(frame, this);
                flush();
            }
            return true;
        } finally {
            vertices.clear();
            count = 0;
            EGL14.eglWaitClient();
            EGL14.eglMakeCurrent(display, draw, read, host);
        }
    }

    private boolean initialize() {
        String vs = "attribute vec4 geom; attribute float radius; attribute vec4 tint; uniform vec2 viewport;"
                + "varying vec2 corner; varying float r; varying vec4 color; void main(){"
                + "vec2 p=geom.xy/viewport; gl_Position=vec4(2.0*p.x-1.0,1.0-2.0*p.y,0.0,1.0);"
                + "corner=geom.zw; color=tint; r=radius;}";
        String fs = "precision mediump float; varying vec2 corner; varying float r; varying vec4 color;"
                + "void main(){float a=color.a*clamp((1.0-length(corner))*r,0.0,1.0); gl_FragColor=vec4(color.rgb*a,a);}";
        int vert = NewMassPointGlBatch.shader(GLES20.GL_VERTEX_SHADER, vs);
        int frag = NewMassPointGlBatch.shader(GLES20.GL_FRAGMENT_SHADER, fs);
        program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, vert);
        GLES20.glAttachShader(program, frag);
        GLES20.glBindAttribLocation(program, 0, "geom");
        GLES20.glBindAttribLocation(program, 1, "radius");
        GLES20.glBindAttribLocation(program, 2, "tint");
        GLES20.glLinkProgram(program);
        GLES20.glDeleteShader(vert);
        GLES20.glDeleteShader(frag);
        int[] linked = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
        if (linked[0] == 0) return false;
        GLES20.glUseProgram(program);
        uViewport = GLES20.glGetUniformLocation(program, "viewport");
        for (int i = 0; i < 3; i++) GLES20.glEnableVertexAttribArray(i);
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        return true;
    }

    @Override public void dot(float x, float y, float radius, int color) {
        for (int i = 0; i < 4; i++) {
            int u = (i & 1) == 0 ? -1 : 1, v = (i & 2) == 0 ? -1 : 1;
            vertices.putFloat(x + u * radius).putFloat(y + v * radius);
            vertices.putFloat(u).putFloat(v).putFloat(radius);
            vertices.put((byte)(color >> 16)).put((byte)(color >> 8)).put((byte)color).put((byte)(color >>> 24));
        }
        if (++count == CAPACITY) flush();
    }

    private void flush() {
        if (count == 0) return;
        vertices.flip();
        GLES20.glVertexAttribPointer(0, 4, GLES20.GL_FLOAT, false, STRIDE, vertices);
        vertices.position(16);
        GLES20.glVertexAttribPointer(1, 1, GLES20.GL_FLOAT, false, STRIDE, vertices);
        vertices.position(20);
        GLES20.glVertexAttribPointer(2, 4, GLES20.GL_UNSIGNED_BYTE, true, STRIDE, vertices);
        GLES20.glDrawElements(GLES20.GL_TRIANGLES, count * 6, GLES20.GL_UNSIGNED_SHORT, indices);
        vertices.clear();
        count = 0;
    }

    void release(EGLDisplay display) {
        if (!context.equals(EGL14.EGL_NO_CONTEXT)) EGL14.eglDestroyContext(display, context);
        context = EGL14.EGL_NO_CONTEXT;
    }
}
