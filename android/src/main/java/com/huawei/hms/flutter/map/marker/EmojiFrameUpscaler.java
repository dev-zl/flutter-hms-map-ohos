package com.huawei.hms.flutter.map.marker;

import android.graphics.Bitmap;
import java.nio.ByteBuffer;

/** Catmull-Rom 放大方形表情帧。一套动画共用采样位置、权重和工作缓冲。 */
final class EmojiFrameUpscaler {
    private static final int CHANNELS = 4;
    private static final int UNIT = 256;
    private final int sourceSize, targetSize;
    private final int[] indices, weights;
    private final short[] horizontal;
    private ByteBuffer input, output;

    EmojiFrameUpscaler(int sourceSize, int targetSize) {
        this.sourceSize = sourceSize;
        this.targetSize = targetSize;
        indices = new int[targetSize * 4];
        weights = new int[targetSize * 4];
        horizontal = new short[sourceSize * targetSize * CHANNELS];
        for (int dst = 0; dst < targetSize; dst++) {
            double position = (dst + 0.5) * sourceSize / targetSize - 0.5;
            int left = (int) Math.floor(position);
            double t = position - left;
            int tap = dst * 4;
            for (int k = 0; k < 4; k++) {
                indices[tap + k] = Math.max(0, Math.min(sourceSize - 1, left + k - 1));
            }
            weights[tap] = (int) Math.round(-0.5 * t * (1 - t) * (1 - t) * UNIT);
            weights[tap + 2] = (int) Math.round(t * (0.5 + t * (2 - 1.5 * t)) * UNIT);
            weights[tap + 3] = (int) Math.round(-0.5 * t * t * (1 - t) * UNIT);
            weights[tap + 1] = UNIT - weights[tap] - weights[tap + 2] - weights[tap + 3];
        }
    }

    Bitmap resize(Bitmap source) {
        if (source.getConfig() != Bitmap.Config.ARGB_8888 ||
                (source.hasAlpha() && !source.isPremultiplied())) {
            return Bitmap.createScaledBitmap(source, targetSize, targetSize, true);
        }
        Bitmap result = Bitmap.createBitmap(targetSize, targetSize, Bitmap.Config.ARGB_8888);
        result.setDensity(source.getDensity());
        if (input == null || input.capacity() < source.getByteCount()) {
            input = ByteBuffer.allocate(source.getByteCount());
        }
        if (output == null || output.capacity() < result.getByteCount()) {
            output = ByteBuffer.allocate(result.getByteCount());
        }
        input.rewind();
        source.copyPixelsToBuffer(input);
        filterRows(input.array(), source.getRowBytes());
        filterColumns(output.array(), result.getRowBytes());
        output.rewind();
        result.copyPixelsFromBuffer(output);
        return result;
    }

    private void filterRows(byte[] rgba, int stride) {
        for (int y = 0; y < sourceSize; y++) {
            int row = y * stride;
            int out = y * targetSize * CHANNELS;
            for (int tap = 0; tap < indices.length; tap += 4) {
                int a = row + indices[tap] * CHANNELS, b = row + indices[tap + 1] * CHANNELS;
                int c = row + indices[tap + 2] * CHANNELS, d = row + indices[tap + 3] * CHANNELS;
                int wa = weights[tap], wb = weights[tap + 1], wc = weights[tap + 2], wd = weights[tap + 3];
                for (int ch = 0; ch < CHANNELS; ch++) {
                    int sum = (rgba[a + ch] & 255) * wa + (rgba[b + ch] & 255) * wb
                            + (rgba[c + ch] & 255) * wc + (rgba[d + ch] & 255) * wd;
                    // 中间值保留 4 位小数和负权重，第二次采样之后再截断。
                    horizontal[out++] = (short) ((sum + 8) >> 4);
                }
            }
        }
    }

    private void filterColumns(byte[] rgba, int stride) {
        int row = targetSize * CHANNELS;
        for (int y = 0; y < targetSize; y++) {
            int tap = y * 4;
            int a = indices[tap] * row, b = indices[tap + 1] * row;
            int c = indices[tap + 2] * row, d = indices[tap + 3] * row;
            int wa = weights[tap], wb = weights[tap + 1], wc = weights[tap + 2], wd = weights[tap + 3];
            int out = y * stride;
            for (int i = 0; i < row; i++) {
                int sum = horizontal[a + i] * wa + horizontal[b + i] * wb
                        + horizontal[c + i] * wc + horizontal[d + i] * wd;
                rgba[out + i] = (byte) Math.max(0, Math.min(255, (sum + 2048) >> 12));
            }
            // 预乘 RGBA 的每个颜色通道最多等于 alpha，修正透明轮廓的插值过冲。
            for (int i = out; i < out + row; i += CHANNELS) {
                int alpha = rgba[i + 3] & 255;
                if (alpha == 255) continue;
                rgba[i] = (byte) Math.min(alpha, rgba[i] & 255);
                rgba[i + 1] = (byte) Math.min(alpha, rgba[i + 1] & 255);
                rgba[i + 2] = (byte) Math.min(alpha, rgba[i + 2] & 255);
            }
        }
    }
}
