package com.huawei.hms.flutter.map.marker;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.LruCache;

import com.huawei.hms.maps.model.BitmapDescriptor;
import com.huawei.hms.maps.model.BitmapDescriptorFactory;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;

/** Per-map cache. Only static avatar markers participate, never animation frames. */
final class MarkerImages {
    static final class Avatar {
        final BitmapDescriptor icon;
        final int width, height, bytes;
        final byte[] source;

        Avatar(Bitmap bitmap, byte[] source) {
            this.source = source;
            icon = BitmapDescriptorFactory.fromBitmap(bitmap);
            width = bitmap.getWidth();
            height = bitmap.getHeight();
            bytes = bitmap.getAllocationByteCount();
        }
    }

    private final LruCache<Long, Avatar> avatars =
        new LruCache<Long, Avatar>(4 * 1024 * 1024) {
            @Override protected int sizeOf(Long key, Avatar value) {
                return value.source.length + value.bytes;
            }
        };
    private final LruCache<Long, BitmapDescriptor> dots = new LruCache<>(16);

    Avatar avatar(Map<?, ?> data) {
        if (!MarkerAppearance.enabled(data)) return null;
        byte[] bytes = (byte[]) ((List<?>) data.get("icon")).get(1);
        // The channel owns a new array for each call. Compare contents, including on hash collisions.
        CRC32 checksum = new CRC32();
        checksum.update(bytes);
        long key = checksum.getValue();
        Avatar cached = avatars.get(key);
        if (cached != null && Arrays.equals(cached.source, bytes)) return cached;
        Bitmap bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
        if (bitmap == null) throw new IllegalArgumentException("Invalid avatar image");
        Avatar avatar = new Avatar(bitmap, bytes);
        avatars.put(key, avatar);
        return avatar;
    }

    BitmapDescriptor dot(int diameter, int color) {
        long key = ((long) diameter << 32) | (color & 0xffffffffL);
        BitmapDescriptor cached = dots.get(key);
        if (cached != null) return cached;
        Bitmap bitmap = Bitmap.createBitmap(diameter, diameter, Bitmap.Config.ARGB_8888);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(color);
        float radius = diameter / 2f;
        new Canvas(bitmap).drawCircle(radius, radius, radius, paint);
        BitmapDescriptor icon = BitmapDescriptorFactory.fromBitmap(bitmap);
        dots.put(key, icon);
        return icon;
    }

    void clear() {
        avatars.evictAll();
        dots.evictAll();
    }
}
