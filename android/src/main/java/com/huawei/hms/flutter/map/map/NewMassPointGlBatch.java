package com.huawei.hms.flutter.map.map;

import android.opengl.GLES30;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** One instanced quad per dot in the map's current framebuffer. Owned by the map GL thread. */
final class NewMassPointGlBatch implements NewMassPointIndex.Sink {
    private final TerritoryLabelBatch labelBatch = new TerritoryLabelBatch(false);
    private static final int CAPACITY = 1024;
    private static final int STRIDE = 16;
    private static final String VERTEX = "#version 300 es\n"
            + "layout(location=0) in vec3 dotData; layout(location=1) in vec4 tint;\n"
            + "uniform vec2 viewport; out vec2 corner; out vec4 color;\n"
            + "void main() { corner = vec2(float(gl_VertexID & 1), float(gl_VertexID >> 1))*2.0-1.0;\n"
            + "vec2 p = (dotData.xy + corner * dotData.z) / viewport;\n"
            + "gl_Position = vec4(p.x*2.0-1.0, 1.0-p.y*2.0, 0.0, 1.0); color=tint; }";
    private static final String FRAGMENT = "#version 300 es\nprecision highp float;\n"
            + "in vec2 corner; in vec4 color; out vec4 outColor;\n"
            + "void main() { float d=length(corner); float aa=max(fwidth(d),0.0001);\n"
            + "float a=color.a*(1.0-smoothstep(1.0-aa,1.0,d)); outColor=vec4(color.rgb*a,a); }";

    private final ByteBuffer data = ByteBuffer.allocateDirect(CAPACITY * STRIDE).order(ByteOrder.nativeOrder());
    private final int[] state = new int[20];
    private final boolean[] mask = new boolean[4];
    private static final int[] SWITCHES = {GLES30.GL_BLEND, GLES30.GL_DEPTH_TEST, GLES30.GL_STENCIL_TEST,
            GLES30.GL_SCISSOR_TEST, GLES30.GL_CULL_FACE, GLES30.GL_RASTERIZER_DISCARD,
            GLES30.GL_SAMPLE_ALPHA_TO_COVERAGE, GLES30.GL_SAMPLE_COVERAGE};
    private final boolean[] enabled = new boolean[SWITCHES.length];
    private int program, vao, buffer, viewport, count;

    static int shader(int type, String text) {
        int id = GLES30.glCreateShader(type);
        GLES30.glShaderSource(id, text);
        GLES30.glCompileShader(id);
        return id;
    }

    private boolean initialize() {
        int vert = shader(GLES30.GL_VERTEX_SHADER, VERTEX);
        int frag = shader(GLES30.GL_FRAGMENT_SHADER, FRAGMENT);
        program = GLES30.glCreateProgram();
        GLES30.glAttachShader(program, vert);
        GLES30.glAttachShader(program, frag);
        GLES30.glLinkProgram(program);
        GLES30.glDeleteShader(vert);
        GLES30.glDeleteShader(frag);
        int[] id = new int[1];
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, id, 0);
        if (id[0] == 0) {
            release();
            return false;
        }
        viewport = GLES30.glGetUniformLocation(program, "viewport");
        GLES30.glGenVertexArrays(1, id, 0);
        vao = id[0];
        GLES30.glBindVertexArray(vao);
        GLES30.glGenBuffers(1, id, 0);
        buffer = id[0];
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, buffer);
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, CAPACITY * STRIDE, null, GLES30.GL_STREAM_DRAW);
        GLES30.glEnableVertexAttribArray(0);
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, STRIDE, 0);
        GLES30.glVertexAttribDivisor(0, 1);
        GLES30.glEnableVertexAttribArray(1);
        GLES30.glVertexAttribPointer(1, 4, GLES30.GL_UNSIGNED_BYTE, true, STRIDE, 12);
        GLES30.glVertexAttribDivisor(1, 1);
        return true;
    }

    boolean draw(NewMassPointIndex index, NewMassPointProjection frame, int width, int height,
                 TerritoryLabelLayout.Label[] labels) {
        // The host map keeps its own GL state cache. Restore every binding and switch touched here.
        GLES30.glGetIntegerv(GLES30.GL_CURRENT_PROGRAM, state, 0);
        GLES30.glGetIntegerv(GLES30.GL_VERTEX_ARRAY_BINDING, state, 1);
        GLES30.glGetIntegerv(GLES30.GL_ARRAY_BUFFER_BINDING, state, 2);
        GLES30.glGetIntegerv(GLES30.GL_DRAW_FRAMEBUFFER_BINDING, state, 3);
        GLES30.glGetIntegerv(GLES30.GL_VIEWPORT, state, 4);
        GLES30.glGetIntegerv(GLES30.GL_BLEND_SRC_RGB, state, 8);
        GLES30.glGetIntegerv(GLES30.GL_BLEND_DST_RGB, state, 9);
        GLES30.glGetIntegerv(GLES30.GL_BLEND_SRC_ALPHA, state, 10);
        GLES30.glGetIntegerv(GLES30.GL_BLEND_DST_ALPHA, state, 11);
        GLES30.glGetIntegerv(GLES30.GL_BLEND_EQUATION_RGB, state, 12);
        GLES30.glGetIntegerv(GLES30.GL_BLEND_EQUATION_ALPHA, state, 13);
        GLES30.glGetBooleanv(GLES30.GL_COLOR_WRITEMASK, mask, 0);
        for (int i = 0; i < SWITCHES.length; i++) enabled[i] = GLES30.glIsEnabled(SWITCHES[i]);
        try {
            if (program == 0 && !initialize()) return false;
            GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, 0);
            GLES30.glViewport(0, 0, width, height);
            GLES30.glColorMask(true, true, true, true);
            for (int i = 1; i < SWITCHES.length; i++) GLES30.glDisable(SWITCHES[i]);
            GLES30.glEnable(GLES30.GL_BLEND);
            GLES30.glBlendEquation(GLES30.GL_FUNC_ADD);
            GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA);
            GLES30.glUseProgram(program);
            GLES30.glUniform2f(viewport, width, height);
            GLES30.glBindVertexArray(vao);
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, buffer);
            if (!labelBatch.draw(labels, frame, width, height)) return false;
            if (index != null) {
                index.draw(frame, this);
                flush();
            }
            return true;
        } finally {
            data.clear();
            count = 0;
            GLES30.glUseProgram(state[0]);
            GLES30.glBindVertexArray(state[1]);
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, state[2]);
            GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, state[3]);
            GLES30.glViewport(state[4], state[5], state[6], state[7]);
            GLES30.glBlendFuncSeparate(state[8], state[9], state[10], state[11]);
            GLES30.glBlendEquationSeparate(state[12], state[13]);
            GLES30.glColorMask(mask[0], mask[1], mask[2], mask[3]);
            for (int i = 0; i < SWITCHES.length; i++) {
                if (enabled[i]) GLES30.glEnable(SWITCHES[i]); else GLES30.glDisable(SWITCHES[i]);
            }
        }
    }

    @Override public void dot(float x, float y, float radius, int color) {
        data.putFloat(x).putFloat(y).putFloat(radius);
        data.put((byte) (color >> 16)).put((byte) (color >> 8)).put((byte) color).put((byte) (color >>> 24));
        if (++count == CAPACITY) flush();
    }

    private void flush() {
        if (count == 0) return;
        data.flip();
        GLES30.glBufferSubData(GLES30.GL_ARRAY_BUFFER, 0, count * STRIDE, data);
        GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLE_STRIP, 0, 4, count);
        data.clear();
        count = 0;
    }

    void release() {
        labelBatch.release();
        if (buffer != 0) GLES30.glDeleteBuffers(1, new int[]{buffer}, 0);
        if (vao != 0) GLES30.glDeleteVertexArrays(1, new int[]{vao}, 0);
        if (program != 0) GLES30.glDeleteProgram(program);
        buffer = vao = program = 0;
    }
}
