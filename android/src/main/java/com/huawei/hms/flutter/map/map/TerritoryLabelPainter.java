package com.huawei.hms.flutter.map.map;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.LruCache;

import com.airbnb.lottie.LottieComposition;
import com.airbnb.lottie.LottieCompositionFactory;
import com.airbnb.lottie.LottieDrawable;
import com.airbnb.lottie.LottieTask;
import com.huawei.hms.flutter.map.map.TerritoryLabelLayout.Label;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Visible labels share a clock and icon frames. No Dart or Map Kit calls on the worker. */
final class TerritoryLabelPainter {
    private static final int ICON = 132; // 66 logical pixels at 2x
    private static final int STEP = 50;
    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable invalidate;
    private final ExecutorService downloads = Executors.newFixedThreadPool(2);
    private HandlerThread thread;
    private Handler worker;
    private volatile boolean disposed;
    private boolean active = true;
    private Label[] visible = TerritoryLabelLayout.EMPTY;
    private final Map<String, Player> players = new HashMap<>();
    private final Set<String> pending = new HashSet<>();
    private final LruCache<String, Bitmap> icons = new LruCache<String, Bitmap>(8 * 1024 * 1024) {
        @Override protected int sizeOf(String key, Bitmap bitmap) { return bitmap.getByteCount(); }
    };

    private static final class Player {
        final LottieDrawable drawable = new LottieDrawable();
        final long duration;
        final long start = SystemClock.uptimeMillis();

        Player(LottieComposition animation) {
            duration = Math.max(STEP, (long) animation.getDuration());
            drawable.setComposition(animation);
            drawable.setBounds(0, 0, ICON, ICON);
        }
    }

    TerritoryLabelPainter(Context context, Runnable invalidate) {
        this.context = context.getApplicationContext();
        this.invalidate = invalidate;
    }

    void update(Label[] labels) {
        if (disposed) return;
        if (worker == null) {
            if (labels.length == 0) return;
            thread = new HandlerThread("TerritoryLabels");
            thread.start();
            worker = new Handler(thread.getLooper());
        }
        worker.post(() -> {
            visible = labels;
            Set<String> used = new HashSet<>();
            for (int i = 0; i < labels.length; i += 2) {
                Label label = labels[i];
                String source = animation(label);
                if (source != null) used.add(source);
                if (label.bitmap != null) continue;
                drawText(label);
                label.icon.bitmap = glyph(label.content.get("emoji"));
                if (source != null) loadAnimation(source);
                else loadImage(label);
            }
            players.keySet().retainAll(used);
            render();
        });
    }

    private static String animation(Label label) {
        String asset = label.content.get("animationAsset");
        return asset != null ? "flutter_assets/" + asset : label.content.get("animationUrl");
    }

    private void loadAnimation(String source) {
        if (players.containsKey(source) || !pending.add(source)) return;
        LottieTask<LottieComposition> task = source.startsWith("flutter_assets/")
                ? LottieCompositionFactory.fromAsset(context, source)
                : LottieCompositionFactory.fromUrl(context, source);
        task.addListener(composition -> post(() -> {
            pending.remove(source);
            for (int i = 0; i < visible.length; i += 2) {
                if (!source.equals(animation(visible[i]))) continue;
                players.put(source, new Player(composition));
                render();
                break;
            }
        })).addFailureListener(error -> post(() -> {
            pending.remove(source);
            for (int i = 0; i < visible.length; i += 2) {
                if (source.equals(animation(visible[i]))) loadImage(visible[i]);
            }
        }));
    }

    private void post(Runnable action) {
        if (!disposed) worker.post(action);
    }

    private void loadImage(Label label) {
        String url = label.content.get("imageUrl");
        if (url == null || disposed) return;
        String key = "image:" + url;
        Bitmap cached = icons.get(key);
        if (cached != null) {
            label.icon.bitmap = cached;
        } else if (pending.add(key)) {
            downloads.execute(() -> {
                Bitmap image = download(url);
                post(() -> {
                    pending.remove(key);
                    if (image == null) return;
                    icons.put(key, image);
                    for (int i = 0; i < visible.length; i += 2) {
                        Label current = visible[i];
                        if (url.equals(current.content.get("imageUrl")) &&
                                !players.containsKey(animation(current))) current.icon.bitmap = image;
                    }
                    requestDraw();
                });
            });
        }
    }

    private static Bitmap download(String source) {
        HttpURLConnection request = null;
        try {
            request = (HttpURLConnection) new URL(source).openConnection();
            request.setConnectTimeout(6000);
            request.setReadTimeout(10000);
            try (InputStream stream = request.getInputStream()) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] block = new byte[8192];
                int n;
                while ((n = stream.read(block)) != -1) {
                    if (bytes.size() + n > 8 * 1024 * 1024) return null;
                    bytes.write(block, 0, n);
                }
                byte[] data = bytes.toByteArray();
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(data, 0, data.length, opts);
                opts.inJustDecodeBounds = false;
                opts.inSampleSize = 1;
                while (Math.max(opts.outWidth, opts.outHeight) / opts.inSampleSize > 2 * ICON) {
                    opts.inSampleSize *= 2;
                }
                Bitmap original = BitmapFactory.decodeByteArray(data, 0, data.length, opts);
                if (original == null) return null;
                Bitmap result = bitmap(ICON, ICON);
                float scale = (float) ICON / Math.max(original.getWidth(), original.getHeight());
                float x = (ICON - original.getWidth() * scale) / 2;
                float y = (ICON - original.getHeight() * scale) / 2;
                new Canvas(result).drawBitmap(original, null, new RectF(x, y, ICON - x, ICON - y),
                        new Paint(Paint.FILTER_BITMAP_FLAG));
                return result;
            }
        } catch (Exception ignored) {
            return null; // Leave the static emoji visible.
        } finally {
            if (request != null) request.disconnect();
        }
    }

    private final Runnable tick = this::render;

    private void render() {
        worker.removeCallbacks(tick);
        if (disposed || !active) return;
        long now = SystemClock.uptimeMillis();
        for (int i = 0; i < visible.length; i += 2) {
            Label label = visible[i];
            String source = animation(label);
            Player player = players.get(source);
            if (player == null) continue;
            long frame = ((now - player.start) % player.duration) / STEP;
            String key = "frame:" + frame + ":" + source;
            Bitmap icon = icons.get(key);
            if (icon == null) {
                icon = bitmap(ICON, ICON);
                try {
                    player.drawable.setProgress((float) (frame * STEP) / player.duration);
                    player.drawable.draw(new Canvas(icon));
                } catch (RuntimeException badAnimation) {
                    players.remove(source);
                    continue;
                }
                icons.put(key, icon);
            }
            label.icon.bitmap = icon;
        }
        requestDraw();
        if (!players.isEmpty()) worker.postAtTime(tick, now + STEP);
    }

    private final Runnable redraw = this::redraw;
    private void redraw() {
        if (!disposed) invalidate.run();
    }

    private void requestDraw() {
        main.removeCallbacks(redraw);
        main.post(redraw);
    }

    void setActive(boolean value) {
        if (worker == null) {
            active = value;
        } else {
            post(() -> {
                active = value;
                render();
            });
        }
    }

    void dispose() {
        if (disposed) return;
        disposed = true;
        main.removeCallbacks(redraw);
        downloads.shutdownNow();
        if (worker != null) {
            worker.removeCallbacksAndMessages(null);
            thread.quitSafely();
        }
    }

    private static Bitmap bitmap(int width, int height) {
        Bitmap b = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        b.setDensity(Bitmap.DENSITY_NONE);
        return b;
    }

    private Bitmap glyph(String emoji) {
        String key = "glyph:" + emoji;
        Bitmap b = icons.get(key);
        if (b != null) return b;
        b = bitmap(ICON, ICON);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setTextSize(80);
        p.setTextAlign(Paint.Align.CENTER);
        p.setColor(Color.WHITE);
        new Canvas(b).drawText(emoji, ICON / 2f, (ICON - p.ascent() - p.descent()) / 2, p);
        icons.put(key, b);
        return b;
    }

    @SuppressWarnings("deprecation")
    private static StaticLayout titleLayout(String text, TextPaint paint, int width) {
        if (Build.VERSION.SDK_INT >= 23) {
            return StaticLayout.Builder.obtain(text, 0, text.length(), paint, width)
                    .setAlignment(Layout.Alignment.ALIGN_CENTER).setIncludePad(false)
                    .setMaxLines(2).setEllipsize(TextUtils.TruncateAt.END).build();
        }
        return new StaticLayout(TextUtils.ellipsize(text, paint, 2 * width, TextUtils.TruncateAt.END),
                paint, width, Layout.Alignment.ALIGN_CENTER, 1, 0, false);
    }

    private static void drawText(Label label) {
        Bitmap image = bitmap((int) label.width * 2, (int) label.height * 2);
        Canvas canvas = new Canvas(image);
        String caption = label.content.get("caption");
        String title = "● " + label.content.get("title");
        TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        text.setColor(0xfff4ed59);
        text.setFakeBoldText(true);
        text.setTextSize(26);
        int width = Math.min(image.getWidth() - 40, (int) Math.ceil(text.measureText(title)));
        StaticLayout lines = titleLayout(title, text, width);
        float pill = lines.getHeight() + 20;
        float top = (image.getHeight() - ICON - 6 - pill - (caption.isEmpty() ? 0 : 52)) / 2;
        label.icon.offsetY = (top + ICON / 2f - image.getHeight() / 2f) / 2;
        float y = top + ICON + 6;
        float x = (image.getWidth() - width) / 2f;
        RectF box = new RectF(x - 19, y + 1, x + width + 19, y + pill - 1);
        Paint background = new Paint(Paint.ANTI_ALIAS_FLAG);
        background.setColor(0xf0272714);
        canvas.drawRoundRect(box, pill / 2, pill / 2, background);
        background.setStyle(Paint.Style.STROKE);
        background.setStrokeWidth(2);
        background.setColor(text.getColor());
        canvas.drawRoundRect(box, pill / 2, pill / 2, background);
        canvas.save();
        canvas.translate(x, y + 10);
        lines.draw(canvas);
        canvas.restore();
        if (!caption.isEmpty()) {
            text.setTextSize(40);
            text.setTextAlign(Paint.Align.CENTER);
            text.setColor(Color.WHITE);
            text.setShadowLayer(6, 0, 2, 0xdf000000);
            String line = TextUtils.ellipsize(caption, text, image.getWidth(), TextUtils.TruncateAt.END).toString();
            canvas.drawText(line, image.getWidth() / 2f, y + pill + 29 - (text.ascent() + text.descent()) / 2, text);
        }
        label.bitmap = image;
    }
}
