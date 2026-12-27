package dev.tvhome;

import android.content.ComponentCallbacks2;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.LruCache;
import android.widget.ImageView;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Channel logos, downloaded once from Airtel's CDN and cached on disk and in memory.
 *
 * Two background threads fetch, newest request first, so the rows on screen load before rows
 * already scrolled past. Logos are decoded at about tile size, not the CDN's full size. Offline,
 * views just stay empty and the caller's text shows.
 */
final class LogoCache {

    /** Airtel's image folders: a transparent logo, and the portrait poster the provider lists. */
    static final String LOGO_HD = "/LOGO_HD/";
    static final String PORTRAIT_HD = "/PORTRAIT_HD/";

    /** A 160x90 dp tile at this box's density; decoded logos are just big enough to fit it. */
    private static final int TARGET_WIDTH = 320;
    private static final int TARGET_HEIGHT = 180;
    private static final int TIMEOUT_MS = 8000;
    private static final int MAX_DOWNLOAD = 2 << 20;
    private static final long DISK_LIMIT = 20L << 20;
    private static final long DISK_TRIM_TO = 15L << 20;
    private static final int TRIM_EVERY = 50;
    private static final long TOUCH_AFTER_MS = 24 * 60 * 60 * 1000;
    /** After a network error, no downloads for this long, rather than one timeout per logo. */
    private static final long OFFLINE_PAUSE_MS = 30 * 1000;
    private static final long FADE_MS = 150;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final LruCache<String, Bitmap> MEMORY =
            new LruCache<String, Bitmap>((int) (Runtime.getRuntime().maxMemory() / 1024 / 16)) {
                @Override
                protected int sizeOf(String url, Bitmap bitmap) {
                    return bitmap.getByteCount() / 1024;
                }
            };
    /** The url each view should show now; a late result for an older url is dropped. */
    private static final Map<ImageView, String> WANTED = Collections.synchronizedMap(new WeakHashMap<>());
    /** Urls the CDN has no image for, under either folder; not asked again until restart. */
    private static final Set<String> MISSING = ConcurrentHashMap.newKeySet();
    private static final AtomicInteger WRITES = new AtomicInteger();
    private static final ThreadPoolExecutor POOL = new ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS,
            new LinkedBlockingDeque<Runnable>() {
                @Override
                public boolean offer(Runnable task) {
                    return offerFirst(task);
                }
            },
            task -> new Thread(() -> {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
                task.run();
            }, "logos"));

    static {
        POOL.allowCoreThreadTimeOut(true);
    }

    /** Hosts that just failed, with when to try them again: one dead IPTV logo host can't stall the rest. */
    private static final Map<String, Long> PAUSED = new ConcurrentHashMap<>();
    private static File directory;

    private LogoCache() {
    }

    /** Shows the logo at url in view when it's ready; a view reused for another url drops the old one. */
    static void into(ImageView view, String url) {
        into(view, url, null);
    }

    /**
     * As into(view, url); onShown runs on the main thread once the logo is in the view (at once if
     * it's in memory), e.g. to hide a text placeholder. LogoCache owns the view's alpha: it fades
     * logos in unless motion is reduced.
     */
    static void into(ImageView view, String url, Runnable onShown) {
        view.animate().cancel();
        view.setAlpha(1f);
        if (url == null || url.isEmpty()) {
            WANTED.remove(view);
            view.setImageDrawable(null);
            return;
        }
        WANTED.put(view, url);
        Bitmap cached = MEMORY.get(url);
        if (cached != null) {
            show(view, cached, onShown);
            return;
        }
        view.setImageDrawable(null);
        if (MISSING.contains(url)) {
            return;
        }
        Context app = view.getContext().getApplicationContext();
        boolean fade = !Prefs.reducedMotion(app);
        WeakReference<ImageView> target = new WeakReference<>(view);
        background(() -> {
            if (!wants(target.get(), url)) {
                return; // rebound or gone before its turn
            }
            Bitmap bitmap = load(app, url);
            if (bitmap == null) {
                return;
            }
            MAIN.post(() -> {
                ImageView waiting = target.get();
                if (wants(waiting, url)) {
                    show(waiting, bitmap, onShown);
                    if (fade) {
                        waiting.setAlpha(0f);
                        waiting.animate().alpha(1f).setDuration(FADE_MS).start();
                    }
                }
            });
        });
    }

    /** Loads logos into memory ahead of time, e.g. the favourite channels' for Home. */
    static void prefetch(Context context, Collection<String> urls) {
        Context app = context.getApplicationContext();
        for (String url : urls) {
            if (url != null && !url.isEmpty() && MEMORY.get(url) == null && !MISSING.contains(url)) {
                background(() -> load(app, url));
            }
        }
    }

    /**
     * Frees decoded logos once the UI hides (Android 14 sends no lower levels); pass onTrimMemory's
     * level. The disk copies stay, so they come back in a few milliseconds.
     */
    static void trimMemory(int level) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            MEMORY.evictAll();
        }
    }

    private static void background(Runnable task) {
        POOL.execute(() -> {
            try {
                task.run();
            } catch (RuntimeException e) {
                // A logo is never worth a crash: the tile keeps its text.
            }
        });
    }

    private static boolean wants(ImageView view, String url) {
        return view != null && url.equals(WANTED.get(view));
    }

    private static void show(ImageView view, Bitmap bitmap, Runnable onShown) {
        view.setImageBitmap(bitmap);
        if (onShown != null) {
            onShown.run();
        }
    }

    /** The logo decoded for display, from memory, disk or the CDN; null if there's none for now. */
    private static Bitmap load(Context context, String url) {
        Bitmap bitmap = MEMORY.get(url);
        if (bitmap != null) {
            return bitmap;
        }
        File file = new File(directory(context), name(url));
        byte[] bytes = read(file);
        if (bytes == null) {
            bytes = fetch(url);
            if (bytes == null) {
                return null;
            }
            write(file, bytes);
        }
        bitmap = decode(bytes);
        if (bitmap == null) {
            file.delete();
            MISSING.add(url); // not an image
            return null;
        }
        MEMORY.put(url, bitmap);
        return bitmap;
    }

    /** Decodes at the smallest power-of-two size that still fills TARGET_WIDTH x TARGET_HEIGHT. */
    private static Bitmap decode(byte[] bytes) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        if (options.outWidth <= 0 || options.outHeight <= 0) {
            return null;
        }
        float fit = Math.min((float) TARGET_WIDTH / options.outWidth, (float) TARGET_HEIGHT / options.outHeight);
        int sample = 1;
        while (fit * sample * 2 <= 1) {
            sample *= 2;
        }
        options.inJustDecodeBounds = false;
        options.inSampleSize = sample;
        try {
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        } catch (OutOfMemoryError e) {
            return null;
        }
    }

    /** The image bytes, trying the portrait poster when there's no logo; null if offline or missing. */
    private static byte[] fetch(String url) {
        String host = host(url);
        Long paused = PAUSED.get(host);
        if (MISSING.contains(url) || paused != null && SystemClock.elapsedRealtime() < paused) {
            return null;
        }
        try {
            byte[] bytes = download(url, 0);
            if (bytes == null && url.contains(LOGO_HD)) {
                bytes = download(url.replace(LOGO_HD, PORTRAIT_HD), 0);
            }
            if (bytes == null) {
                MISSING.add(url);
            }
            return bytes;
        } catch (IOException | RuntimeException e) {
            PAUSED.put(host, SystemClock.elapsedRealtime() + OFFLINE_PAUSE_MS);
            return null;
        }
    }

    private static String host(String url) {
        try {
            String host = new URL(url).getHost();
            return host == null ? "" : host;
        } catch (IOException e) {
            return "";
        }
    }

    /**
     * The body; null for 4xx (no such image) or an oversized one. Follows a few redirects itself,
     * since HttpURLConnection won't go from http to https and IPTV logo hosts often do.
     */
    private static byte[] download(String url, int redirects) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(TIMEOUT_MS);
        connection.setReadTimeout(TIMEOUT_MS);
        int code = connection.getResponseCode();
        String location = connection.getHeaderField("Location");
        if (code >= 300 && code < 400 && location != null && redirects < 3) {
            connection.disconnect();
            return download(new URL(new URL(url), location).toString(), redirects + 1);
        }
        if (code != HttpURLConnection.HTTP_OK) {
            // Closing rather than disconnect() keeps the connection for the next logo: no new TLS handshake.
            InputStream error = connection.getErrorStream();
            if (error != null) {
                error.close();
            }
            if (code >= 400 && code < 500) {
                return null;
            }
            throw new IOException("HTTP " + code);
        }
        try (InputStream in = connection.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(32 * 1024);
            byte[] buffer = new byte[8192];
            for (int n; (n = in.read(buffer)) != -1; ) {
                out.write(buffer, 0, n);
                if (out.size() > MAX_DOWNLOAD) {
                    return null;
                }
            }
            return out.toByteArray();
        }
    }

    // --- Disk ------------------------------------------------------------------------------------

    private static synchronized File directory(Context context) {
        if (directory == null) {
            directory = new File(context.getCacheDir(), "logos");
            directory.mkdirs();
            trimDisk();
        }
        return directory;
    }

    /** The cached bytes, or null; marks the file used so trimming keeps it. */
    private static byte[] read(File file) {
        if (!file.isFile()) {
            return null;
        }
        long now = System.currentTimeMillis();
        if (now - file.lastModified() > TOUCH_AFTER_MS) {
            file.setLastModified(now);
        }
        try {
            return Files.readAllBytes(file.toPath());
        } catch (IOException e) {
            return null;
        }
    }

    private static void write(File file, byte[] bytes) {
        try {
            // Written aside and renamed, so a reader never sees half a file.
            File temp = File.createTempFile(file.getName(), ".tmp", file.getParentFile());
            try (FileOutputStream out = new FileOutputStream(temp)) {
                out.write(bytes);
            }
            if (!temp.renameTo(file)) {
                temp.delete();
            }
        } catch (IOException e) {
            // Disk full: shown from memory this time.
        }
        if (WRITES.incrementAndGet() % TRIM_EVERY == 0) {
            trimDisk();
        }
    }

    /** Past DISK_LIMIT, deletes the least recently used files down to DISK_TRIM_TO. */
    private static synchronized void trimDisk() {
        File[] files = directory.listFiles();
        if (files == null) {
            return;
        }
        long total = 0;
        // A snapshot: another thread may touch a file mid-sort, and TimSort throws on a changing order.
        Map<File, Long> used = new HashMap<>();
        for (File file : files) {
            total += file.length();
            used.put(file, file.lastModified());
        }
        if (total <= DISK_LIMIT) {
            return;
        }
        Arrays.sort(files, Comparator.comparingLong(used::get));
        for (File file : files) {
            if (total <= DISK_TRIM_TO) {
                break;
            }
            total -= file.length();
            file.delete();
        }
    }

    private static String name(String url) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1").digest(url.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2 + 4);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return hex.append(".img").toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // every Android has SHA-1
        }
    }
}
