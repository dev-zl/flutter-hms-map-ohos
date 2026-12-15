package com.huawei.hms.flutter.map.marker;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import com.huawei.hms.maps.HuaweiMap;
import com.huawei.hms.maps.model.BitmapDescriptor;
import com.huawei.hms.maps.model.BitmapDescriptorFactory;
import com.huawei.hms.maps.model.LatLngBounds;
import com.huawei.hms.maps.model.Marker;
import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 一张地图共用一个调度器。同一表情和尺寸的标记共享已解码的图标帧。 */
public final class EmojiAnimator {
    // 同一资源目录只保留一组 BitmapDescriptor，引用数归零时从缓存移除。
    private static final class Sequence {
        final String key;
        final int count, duration, pixels, sourcePixels;
        final ArrayList<BitmapDescriptor> frames = new ArrayList<>();
        int references;
        Sequence(String key, int count, int duration, int pixels, int sourcePixels) {
            this.key = key; this.count = count; this.duration = duration; this.pixels = pixels; this.sourcePixels = sourcePixels;
        }
    }
    // 每个 Marker 只记录播放状态和上一帧序号，地图坐标与点击仍由 SDK 管理。
    private static final class Entry {
        final Marker marker;
        final Sequence sequence;
        boolean playing, inViewport;
        int lastFrame = -1;
        Entry(Marker marker, Sequence sequence, boolean playing) {
            this.marker = marker; this.sequence = sequence; this.playing = playing;
        }
    }
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService decoder = Executors.newSingleThreadExecutor();
    private final Map<String, Sequence> sequences = new HashMap<>();
    private final Map<String, Entry> entries = new HashMap<>();
    private final Runnable tick = this::render;
    private HuaweiMap map;
    private float density = 1;
    private boolean active = true, disposed, scheduled;
    private LatLngBounds bounds;
    private long nextBoundsCheck, boundsTime, updates;
    private int visibleCount;
    private double tickMs;
    private String lastError = "";

    public void setMap(HuaweiMap map, float density) { this.map = map; this.density = density; }

    void invalidateViewport() { nextBoundsCheck = 0; }

    // Reuse a camera callback from the last animation tick, never an old viewport after a pause.
    void onCameraBounds(LatLngBounds value) {
        if (entries.isEmpty()) return;
        bounds = value;
        boundsTime = SystemClock.uptimeMillis();
    }

    void configure(String id, Marker marker, Map<?, ?> data) {
        if (disposed) return;
        Object raw = data.get("emojiAnimation");
        if (!(raw instanceof Map) || ((Map<?, ?>) raw).isEmpty()) { remove(id); return; }
        Map<?, ?> spec = (Map<?, ?>) raw;
        String directory = String.valueOf(spec.get("directory"));
        int count = number(spec, "frameCount"), duration = number(spec, "durationMs");
        int pixels = number(spec, "pixelSize");
        if (!new File(directory).isAbsolute() || count < 2 || count > 72 || duration < 1 || pixels < 16 || pixels > 128) {
            lastError = "Invalid emoji sequence"; remove(id); return;
        }
        boolean playing = !Boolean.FALSE.equals(spec.get("playing"));
        nextBoundsCheck = 0;
        Entry old = entries.get(id);
        if (old != null && old.sequence.key.equals(directory) && old.marker == marker) {
            old.playing = playing; old.lastFrame = -1; schedule(); return;
        }
        remove(id);
        Sequence sequence = sequences.get(directory);
        boolean load = sequence == null;
        if (load) {
            Object logicalSize = spec.get("logicalSize");
            if (!(logicalSize instanceof Number)) return;
            float size = ((Number) logicalSize).floatValue();
            if ((Float.isNaN(size) || Float.isInfinite(size)) || size <= 0 || size > 128) return;
            // 将 Flutter 逻辑尺寸转换成设备像素尺寸，保证不同密度下的显示大小。
            sequence = new Sequence(directory, count, duration, Math.max(1, Math.round(size * density)), pixels);
            sequences.put(directory, sequence);
        }
        sequence.references++;
        entries.put(id, new Entry(marker, sequence, playing));
        if (load) load(sequence);
        schedule();
    }
    private static int number(Map<?, ?> spec, String key) {
        Object value = spec.get(key); return value instanceof Number ? ((Number) value).intValue() : 0;
    }
    private void load(Sequence sequence) {
        // 磁盘读取、解码和缩放在后台执行，避免阻塞地图手势。
        decoder.execute(() -> {
            ArrayList<Bitmap> bitmaps = new ArrayList<>();
            String error = null;
            try {
                EmojiFrameUpscaler upscaler = sequence.pixels > sequence.sourcePixels
                        ? new EmojiFrameUpscaler(sequence.sourcePixels, sequence.pixels) : null;
                for (int i = 0; i < sequence.count; i++) {
                    Bitmap bitmap = BitmapFactory.decodeFile(sequence.key + "/" + i + ".png");
                    if (bitmap == null || bitmap.getWidth() != sequence.sourcePixels || bitmap.getHeight() != sequence.sourcePixels) {
                        throw new IllegalArgumentException("Invalid emoji frame " + i);
                    }
                    if (bitmap.getWidth() != sequence.pixels) {
                        Bitmap scaled = upscaler != null ? upscaler.resize(bitmap)
                                : Bitmap.createScaledBitmap(bitmap, sequence.pixels, sequence.pixels, true);
                        bitmap.recycle(); bitmap = scaled;
                    }
                    bitmaps.add(bitmap);
                }
            } catch (Exception e) { error = e.toString(); }
            final String failure = error;
            // 回主线程发布地图图标。缓存已被替换或地图已销毁时丢弃旧结果。
            handler.post(() -> {
                if (disposed || sequences.get(sequence.key) != sequence) return;
                if (failure != null) { lastError = failure; return; }
                try {
                    for (Bitmap bitmap : bitmaps) sequence.frames.add(BitmapDescriptorFactory.fromBitmap(bitmap));
                } catch (Exception e) { lastError = e.toString(); sequence.frames.clear(); }
                schedule();
            });
        });
    }
    void remove(String id) {
        Entry entry = entries.remove(id);
        if (entry != null && --entry.sequence.references == 0) sequences.remove(entry.sequence.key);
        if (entries.isEmpty()) { handler.removeCallbacks(tick); scheduled = false; visibleCount = 0; bounds = null; }
    }
    public void setActive(boolean value) {
        active = value;
        handler.removeCallbacks(tick); scheduled = false;
        if (active) { nextBoundsCheck = 0; schedule(); }
    }
    private void schedule() {
        if (!disposed && active && !scheduled && !entries.isEmpty()) {
            scheduled = true; handler.post(tick);
        }
    }
    private void render() {
        scheduled = false;
        if (disposed || !active || entries.isEmpty() || map == null) return;
        long start = SystemClock.uptimeMillis();
        // 每 250 ms 刷新一次可见性，减少高频读取投影和原生 Marker 属性的成本。
        if (start >= nextBoundsCheck) {
            if (bounds == null || start - boundsTime > 40) {
                try { bounds = map.getProjection().getVisibleRegion().latLngBounds; }
                catch (Exception e) { bounds = null; }
            }
            for (Entry entry : entries.values()) {
                try {
                    entry.inViewport = entry.marker.isVisible() && entry.marker.getAlpha() > 0 &&
                        (bounds == null || bounds.contains(entry.marker.getPosition()));
                } catch (Exception e) { entry.inViewport = false; lastError = e.toString(); }
            }
            nextBoundsCheck = start + 250;
        }
        visibleCount = 0;
        for (Entry entry : entries.values()) {
            try {
                if (!entry.inViewport) continue;
                visibleCount++;
                Sequence sequence = entry.sequence;
                if (sequence.frames.size() != sequence.count) continue;
                // 根据当前时间定位动画帧，调度延迟时直接跳到当前帧。
                int frame = entry.playing ? (int) ((start % sequence.duration) * sequence.count / sequence.duration) : 0;
                if (frame == entry.lastFrame) continue;
                entry.marker.setIcon(sequence.frames.get(frame));
                entry.lastFrame = frame; updates++;
            } catch (Exception e) { lastError = e.toString(); }
        }
        tickMs = SystemClock.uptimeMillis() - start;
        scheduled = true;
        // 统一调度，频率上限约为 25 Hz，帧号未变时跳过 setIcon。
        handler.postDelayed(tick, Math.max(1, 40 - (long) tickMs));
    }
    // 缓存按共享资源组估算，iconUpdates 为所有标记实际换帧次数的总和。
    public Map<String, Object> stats() {
        Map<String, Object> stats = new HashMap<>();
        int frames = 0, ready = 0;
        long bytes = 0;
        for (Sequence sequence : sequences.values()) {
            frames += sequence.frames.size(); bytes += (long) sequence.frames.size() * sequence.pixels * sequence.pixels * 4;
            if (sequence.frames.size() == sequence.count) ready++;
        }
        stats.put("markers", entries.size()); stats.put("visible", visibleCount);
        stats.put("groups", sequences.size()); stats.put("readyGroups", ready);
        stats.put("frames", frames); stats.put("pixelBytes", bytes);
        stats.put("iconUpdates", updates); stats.put("lastTickMs", tickMs);
        stats.put("active", active); stats.put("lastError", lastError);
        stats.put("renderer", "shared-bitmap-clock"); return stats;
    }
    // 地图解绑时取消调度和解码任务，释放对原生标记与缓存的引用。
    public void dispose() {
        disposed = true; handler.removeCallbacksAndMessages(null); decoder.shutdownNow();
        entries.clear(); sequences.clear(); map = null; bounds = null;
    }
}
