package com.huawei.hms.flutter.map.map;

import android.graphics.Bitmap;
import android.opengl.GLUtils;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Iterator;
import java.util.IdentityHashMap;

import static android.opengl.GLES30.*;

/** Screen-aligned native textures in the map's framebuffer, before its buffer swap. */
final class TerritoryLabelBatch {
    private static final class Texture {
        int id;
        boolean retained;
        Bitmap uploaded;
    }

    private final IdentityHashMap<TerritoryLabelLayout.Label, Texture> textures = new IdentityHashMap<>();
    private TerritoryLabelLayout.Label[] previous = TerritoryLabelLayout.EMPTY;
    private final int[] state = new int[10];
    private final int[] id = new int[1];
    private final float[] center = new float[2];
    private final FloatBuffer corners;
    private int program, box;

    TerritoryLabelBatch(boolean es2) {
        corners = es2 ? ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer() : null;
        if (es2) corners.put(new float[]{0, 0, 1, 0, 0, 1, 1, 1}).rewind();
    }

    private boolean init() {
        String vs = corners == null
                ? "#version 300 es\nout vec2 uv; uniform vec4 box; void main(){"
                    + "uv=vec2(float(gl_VertexID & 1),float(gl_VertexID >> 1));"
                : "attribute vec2 corner; varying vec2 uv; uniform vec4 box; void main(){uv=corner;";
        vs += "gl_Position=vec4(box.xy+(uv*2.0-1.0)*box.zw,0.,1.);}";
        String fs = corners == null
                ? "#version 300 es\nprecision mediump float; in vec2 uv; uniform sampler2D tex;"
                    + "out vec4 color; void main(){color=texture(tex,uv);}"
                : "precision mediump float; varying vec2 uv; uniform sampler2D tex;"
                    + "void main(){gl_FragColor=texture2D(tex,uv);}";
        int vert = NewMassPointGlBatch.shader(GL_VERTEX_SHADER, vs);
        int frag = NewMassPointGlBatch.shader(GL_FRAGMENT_SHADER, fs);
        program = glCreateProgram();
        glAttachShader(program, vert);
        glAttachShader(program, frag);
        if (corners != null) glBindAttribLocation(program, 0, "corner");
        glLinkProgram(program);
        glDeleteShader(vert);
        glDeleteShader(frag);
        glGetProgramiv(program, GL_LINK_STATUS, id, 0);
        box = glGetUniformLocation(program, "box");
        return id[0] != 0 && box >= 0;
    }

    boolean draw(TerritoryLabelLayout.Label[] labels, NewMassPointProjection frame, int width, int height) {
        if (previous != labels) {
            // Only the membership callback changes the array. Pans and rotations reuse its textures.
            if (!textures.isEmpty()) {
                for (TerritoryLabelLayout.Label label : labels) {
                    Texture texture = textures.get(label);
                    if (texture != null) texture.retained = true;
                }
                Iterator<Texture> it = textures.values().iterator();
                while (it.hasNext()) {
                    Texture texture = it.next();
                    if (!texture.retained) {
                        delete(texture);
                        it.remove();
                    }
                    texture.retained = false;
                }
            }
            previous = labels;
        }
        if (labels.length == 0) return true;
        if (program == 0 && !init()) return false;
        glGetIntegerv(GL_CURRENT_PROGRAM, state, 0);
        glGetIntegerv(GL_ACTIVE_TEXTURE, state, 1);
        glActiveTexture(GL_TEXTURE0);
        glGetIntegerv(GL_TEXTURE_BINDING_2D, state, 2);
        glGetIntegerv(GL_UNPACK_ALIGNMENT, state, 3);
        glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
        if (corners == null) {
            glGetIntegerv(GL_SAMPLER_BINDING, state, 4);
            glGetIntegerv(GL_PIXEL_UNPACK_BUFFER_BINDING, state, 5);
            glGetIntegerv(GL_UNPACK_ROW_LENGTH, state, 6);
            glGetIntegerv(GL_UNPACK_SKIP_ROWS, state, 7);
            glGetIntegerv(GL_UNPACK_SKIP_PIXELS, state, 8);
            glBindSampler(0, 0);
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
            glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
            glPixelStorei(GL_UNPACK_SKIP_ROWS, 0);
            glPixelStorei(GL_UNPACK_SKIP_PIXELS, 0);
        } else {
            // ES2 runs in the point batch's private context. Its next flush rebinds all pointers.
            glDisableVertexAttribArray(1);
            glDisableVertexAttribArray(2);
            glVertexAttribPointer(0, 2, GL_FLOAT, false, 0, corners);
        }
        try {
            glUseProgram(program);
            for (TerritoryLabelLayout.Label label : labels) {
                Bitmap image = label.bitmap;
                if (image == null || !frame.labelCenter(label.worldX, label.worldY, center)) continue;
                Texture texture = textures.get(label);
                if (texture == null) {
                    texture = new Texture();
                    glGenTextures(1, id, 0);
                    texture.id = id[0];
                    textures.put(label, texture);
                    glBindTexture(GL_TEXTURE_2D, texture.id);
                    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
                    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
                    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
                    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
                } else {
                    glBindTexture(GL_TEXTURE_2D, texture.id);
                }
                Bitmap last = texture.uploaded;
                if (last != image) {
                    if (last != null && last.getWidth() == image.getWidth() && last.getHeight() == image.getHeight()) {
                        GLUtils.texSubImage2D(GL_TEXTURE_2D, 0, 0, 0, image);
                    } else {
                        GLUtils.texImage2D(GL_TEXTURE_2D, 0, image, 0);
                    }
                    texture.uploaded = image;
                }
                float scale = label.scale;
                glUniform4f(box, 2 * center[0] / width - 1, 1 - 2 * (center[1] + label.offsetY * scale) / height,
                        label.width * scale / width, -label.height * scale / height);
                glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
            }
            return true;
        } finally {
            if (corners == null) {
                glBindSampler(0, state[4]);
                glBindBuffer(GL_PIXEL_UNPACK_BUFFER, state[5]);
                glPixelStorei(GL_UNPACK_ROW_LENGTH, state[6]);
                glPixelStorei(GL_UNPACK_SKIP_ROWS, state[7]);
                glPixelStorei(GL_UNPACK_SKIP_PIXELS, state[8]);
            } else {
                glEnableVertexAttribArray(1);
                glEnableVertexAttribArray(2);
            }
            glPixelStorei(GL_UNPACK_ALIGNMENT, state[3]);
            glBindTexture(GL_TEXTURE_2D, state[2]);
            glActiveTexture(state[1]);
            glUseProgram(state[0]);
        }
    }

    private void delete(Texture texture) {
        id[0] = texture.id;
        glDeleteTextures(1, id, 0);
    }

    void release() {
        for (Texture texture : textures.values()) delete(texture);
        textures.clear();
        previous = TerritoryLabelLayout.EMPTY;
        if (program != 0) glDeleteProgram(program);
        program = 0;
    }
}
