package dev.tvhome;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ComposeShader;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.media.ExifInterface;
import android.os.Environment;
import android.util.DisplayMetrics;
import android.util.LruCache;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * The home screen background chosen in settings: the theme's gradient, a pattern drawn from the
 * theme's colours, or the user's own picture.
 *
 * Patterns and pictures are drawn once into a screen-sized bitmap with the dim baked in, so the
 * window draws a single opaque bitmap per frame. The last one is kept, keyed by everything it was
 * drawn from, so recreating Home doesn't draw it again, and Settings shows it scaled down as the
 * Appearance preview rather than drawing another. Text sits straight on the wallpaper, so a
 * picture too bright for the theme's text is dimmed more than the user asked (legibleDim).
 */
final class Wallpaper {

    static final String GRADIENT = "gradient";
    static final String AURORA = "aurora";
    static final String MESH = "mesh";
    static final String SPOTLIGHT = "spotlight";
    static final String SOLID = "solid";
    static final String STRIPES = "stripes";
    static final String DOTS = "dots";
    static final String CUSTOM = "custom";
    /** In picker order; GRADIENT is the default. */
    static final List<String> IDS = List.of(GRADIENT, AURORA, MESH, SPOTLIGHT, SOLID, STRIPES, DOTS, CUSTOM);

    private static final String[] EXTENSIONS = {"jpg", "png", "webp"};
    /** The most dim legibleDim adds; past the user's 80 % maximum, as a white photo needs ~85. */
    private static final int MAX_LEGIBLE_DIM = 90;
    private static final int SAMPLE_WIDTH = 32;
    private static final int SAMPLE_HEIGHT = 18;

    /** The last pattern or picture drawn at screen size; replaced whole, so readers need no lock. */
    private static volatile Rendered last;
    /** Picker thumbnails, for about two themes' worth of options. */
    private static final LruCache<String, Bitmap> THUMBNAILS = new LruCache<>(16);

    private Wallpaper() {
    }

    static String name(String id) {
        switch (id) {
            case AURORA: return "Aurora";
            case MESH: return "Mesh";
            case SPOTLIGHT: return "Spotlight";
            case SOLID: return "Solid";
            case STRIPES: return "Stripes";
            case DOTS: return "Dots";
            case CUSTOM: return "Custom image";
            default: return "Theme gradient";
        }
    }

    /** Whether Background blur changes wallpaper id: the gradient and solid colour have nothing to blur. */
    static boolean blurs(String id) {
        return IDS.contains(id) && !GRADIENT.equals(id) && !SOLID.equals(id);
    }

    /** A drawable for the window background, already dimmed (and blurred) as the user chose. */
    static Drawable background(Context context, Theme theme) {
        Drawable ready = backgroundIfReady(context, theme);
        return ready != null ? ready : renderBackground(context, theme);
    }

    /**
     * background() when it needs no drawing (the gradient or solid colour, or the last render
     * still fits), else null: Settings then draws it off the main thread. Each call returns a new
     * drawable, so one can go behind a window and another into a preview.
     */
    static Drawable backgroundIfReady(Context context, Theme theme) {
        if (!Prefs.wallpaperEnabled(context)) {
            return plain(theme, GRADIENT, 0);
        }
        String id = Prefs.wallpaper(context);
        int dim = Prefs.wallpaperDim(context);
        Drawable plain = plain(theme, id, dim);
        if (plain != null) {
            return plain;
        }
        File image = CUSTOM.equals(id) ? customImage(context) : null;
        if (CUSTOM.equals(id) && image == null) {
            return plain(theme, GRADIENT, dim);
        }
        Rendered rendered = last;
        if (rendered == null || !rendered.key.equals(key(context, theme, id, dim, image))) {
            return null;
        }
        // A picture that didn't decode is kept as null too, so it isn't tried again on every call.
        return rendered.bitmap != null ? new BitmapDrawable(context.getResources(), rendered.bitmap)
                : plain(theme, GRADIENT, dim);
    }

    /** Draws a pattern or picture wallpaper and keeps it in last; one at a time, on any thread. */
    private static synchronized Drawable renderBackground(Context context, Theme theme) {
        Drawable ready = backgroundIfReady(context, theme); // drawn by another thread while this one waited
        if (ready != null) {
            return ready;
        }
        String id = Prefs.wallpaper(context);
        int dim = Prefs.wallpaperDim(context);
        int blur = Prefs.backgroundBlur(context);
        File image = CUSTOM.equals(id) ? customImage(context) : null;
        DisplayMetrics metrics = context.getResources().getDisplayMetrics();
        int width = Math.max(metrics.widthPixels, metrics.heightPixels);
        int height = Math.min(metrics.widthPixels, metrics.heightPixels);
        last = null; // let the old one go before drawing the new one
        Bitmap bitmap = blur > 0 ? renderBlurred(theme, id, dim, image, width, height, blur)
                : render(theme, id, dim, image, width, height, true);
        if (bitmap != null) {
            bitmap.prepareToDraw(); // upload to the GPU now, not on the first frame
        }
        last = new Rendered(key(context, theme, id, dim, image), bitmap);
        return bitmap != null ? new BitmapDrawable(context.getResources(), bitmap) : plain(theme, GRADIENT, dim);
    }

    /** Everything a rendered wallpaper depends on. */
    private static String key(Context context, Theme theme, String id, int dim, File image) {
        DisplayMetrics metrics = context.getResources().getDisplayMetrics();
        return id + '|' + dim + '|' + Prefs.backgroundBlur(context) + '|' + metrics.widthPixels + 'x'
                + metrics.heightPixels + '|' + themeKey(theme) + imageKey(image);
    }

    private static String themeKey(Theme theme) {
        return theme.backgroundTop + "," + theme.backgroundBottom + ',' + theme.surface + ',' + theme.accent + ','
                + theme.live + ',' + theme.text + ',' + theme.textSecondary;
    }

    private static String imageKey(File image) {
        return image == null ? "" : "|" + image.getPath() + ',' + image.lastModified() + ',' + image.length();
    }

    /**
     * A picker thumbnail: the option at its own full strength, without the user's dim or blur, so
     * all choices stay distinguishable in the list. Null when the custom image is missing. Kept,
     * so redrawing the picker after each choice draws nothing again.
     */
    static Bitmap optionPreview(Context context, Theme theme, String id, int width, int height) {
        File image = CUSTOM.equals(id) ? customImage(context) : null;
        String key = id + '|' + width + 'x' + height + '|' + themeKey(theme) + imageKey(image);
        Bitmap kept = THUMBNAILS.get(key);
        if (kept != null) {
            return kept;
        }
        Bitmap bitmap;
        Drawable plain = plain(theme, id, 0);
        if (plain != null) {
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            plain.setBounds(0, 0, width, height);
            plain.draw(new Canvas(bitmap));
        } else if (CUSTOM.equals(id) && image == null) {
            return null;
        } else {
            bitmap = render(theme, id, 0, image, width, height, false);
        }
        if (bitmap != null) {
            THUMBNAILS.put(key, bitmap);
        }
        return bitmap;
    }

    /** The user's picture: the first of customImagePlaces() that can be read, or null. */
    static File customImage(Context context) {
        for (File file : customImagePlaces(context)) {
            if (file.isFile() && file.canRead()) {
                return file;
            }
        }
        return null;
    }

    /**
     * Where the custom picture is looked for, in order. The app's own folder needs no permission;
     * Pictures and Download need READ_MEDIA_IMAGES granted over adb.
     */
    static List<File> customImagePlaces(Context context) {
        List<File> places = new ArrayList<>();
        File own = context.getExternalFilesDir(null);
        for (String extension : EXTENSIONS) {
            if (own != null) {
                places.add(new File(own, "wallpaper." + extension));
            }
        }
        for (String folder : new String[]{Environment.DIRECTORY_PICTURES, Environment.DIRECTORY_DOWNLOADS}) {
            File shared = Environment.getExternalStoragePublicDirectory(folder);
            for (String extension : EXTENSIONS) {
                places.add(new File(shared, "tvhome-wallpaper." + extension));
            }
        }
        return places;
    }

    // --- Drawing ---------------------------------------------------------------------------------

    /** The gradient and solid wallpapers as plain drawables, with no bitmap; null for the others. */
    private static Drawable plain(Theme theme, String id, int dim) {
        float amount = dim / 100f;
        int top = Theme.blend(theme.backgroundTop, theme.backgroundBottom, amount);
        int bottom = theme.backgroundBottom;
        if (SOLID.equals(id)) {
            // Its undimmed colour is the halfway blend; dimming takes that towards the bottom.
            int base = Theme.blend(theme.backgroundTop, bottom, 0.5f);
            return new ColorDrawable(Theme.blend(base, bottom, amount));
        }
        if (IDS.contains(id) && !GRADIENT.equals(id)) {
            return null;
        }
        GradientDrawable gradient = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{top, bottom});
        gradient.setDither(true);
        return gradient;
    }

    /** legible: dim more than asked where the picture is too bright (or dark) for the theme's text. */
    private static Bitmap render(Theme theme, String id, int dim, File image, int width, int height,
            boolean legible) {
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        if (image != null) {
            if (!drawImage(canvas, image)) {
                return null;
            }
        } else {
            drawPattern(canvas, theme, id);
        }
        if (legible) {
            dim = legibleDim(bitmap, theme, dim);
        }
        // Dimmed towards the theme's darkest colour: black on dark themes, so text stays readable.
        canvas.drawColor((Math.round(dim * 2.55f) << 24) | (theme.backgroundBottom & 0xFFFFFF));
        // Every wallpaper fills the screen: marked opaque, the window isn't blended as translucent.
        bitmap.setHasAlpha(false);
        return bitmap;
    }

    /**
     * The least dim, from the user's own up to MAX_LEGIBLE_DIM, at which nine in ten points of the
     * picture keep the theme's text at 4.5:1 and its secondary text at 3:1. A bright photo is
     * darkened (on a light theme, a dark one is washed out) only as far as the text needs.
     */
    private static int legibleDim(Bitmap bitmap, Theme theme, int dim) {
        Bitmap sample = Bitmap.createScaledBitmap(bitmap, SAMPLE_WIDTH, SAMPLE_HEIGHT, true);
        int[] pixels = new int[SAMPLE_WIDTH * SAMPLE_HEIGHT];
        sample.getPixels(pixels, 0, SAMPLE_WIDTH, 0, 0, SAMPLE_WIDTH, SAMPLE_HEIGHT);
        if (sample != bitmap) {
            sample.recycle();
        }
        while (dim < MAX_LEGIBLE_DIM && !readable(pixels, theme, dim)) {
            dim += 5;
        }
        return Math.min(dim, MAX_LEGIBLE_DIM);
    }

    private static boolean readable(int[] pixels, Theme theme, int dim) {
        int unreadable = 0;
        for (int pixel : pixels) {
            int shown = Theme.blend(pixel | 0xFF000000, theme.backgroundBottom, dim / 100f);
            if (Theme.contrast(theme.text, shown) < 4.5 || Theme.contrast(theme.textSecondary, shown) < 3) {
                unreadable++;
            }
        }
        return unreadable * 10 <= pixels.length;
    }

    /**
     * A frosted version of the wallpaper, baked once: draw the wallpaper small, soften it with a
     * few box-blur passes, then stretch it back up with bilinear filtering. No RenderEffect or
     * per-frame blur, so it costs the GPU one bitmap draw like the plain wallpaper.
     */
    private static Bitmap renderBlurred(Theme theme, String id, int dim, File image, int width, int height,
            int strength) {
        int factor = strength >= 2 ? 16 : 8;
        int smallWidth = Math.max(8, width / factor);
        int smallHeight = Math.max(8, height / factor);
        Bitmap small = render(theme, id, dim, image, smallWidth, smallHeight, true);
        if (small == null) {
            return null;
        }
        int[] pixels = new int[smallWidth * smallHeight];
        small.getPixels(pixels, 0, smallWidth, 0, 0, smallWidth, smallHeight);
        small.recycle();
        int radius = strength >= 2 ? 3 : 2;
        int passes = strength >= 2 ? 2 : 1;
        for (int pass = 0; pass < passes; pass++) {
            pixels = boxBlur(pixels, smallWidth, smallHeight, radius, true);
            pixels = boxBlur(pixels, smallWidth, smallHeight, radius, false);
        }
        Bitmap softened = Bitmap.createBitmap(smallWidth, smallHeight, Bitmap.Config.ARGB_8888);
        softened.setPixels(pixels, 0, smallWidth, 0, 0, smallWidth, smallHeight);
        Bitmap full = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(full);
        Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
        canvas.drawBitmap(softened, null, new android.graphics.Rect(0, 0, width, height), paint);
        softened.recycle();
        full.setHasAlpha(false);
        return full;
    }

    /** One separable box-blur pass over ARGB pixels, horizontal or vertical, clamped at the edges. */
    private static int[] boxBlur(int[] source, int width, int height, int radius, boolean horizontal) {
        int[] output = new int[source.length];
        int outer = horizontal ? height : width;
        int inner = horizontal ? width : height;
        int window = radius * 2 + 1;
        for (int o = 0; o < outer; o++) {
            int a = 0;
            int r = 0;
            int g = 0;
            int b = 0;
            for (int i = -radius; i <= radius; i++) {
                int colour = source[pixelIndex(o, i, width, height, horizontal)];
                a += (colour >>> 24) & 0xFF;
                r += (colour >>> 16) & 0xFF;
                g += (colour >>> 8) & 0xFF;
                b += colour & 0xFF;
            }
            for (int i = 0; i < inner; i++) {
                output[pixelIndex(o, i, width, height, horizontal)] =
                        ((a / window) << 24) | ((r / window) << 16) | ((g / window) << 8) | (b / window);
                int out = source[pixelIndex(o, i - radius, width, height, horizontal)];
                int in = source[pixelIndex(o, i + radius + 1, width, height, horizontal)];
                a += ((in >>> 24) & 0xFF) - ((out >>> 24) & 0xFF);
                r += ((in >>> 16) & 0xFF) - ((out >>> 16) & 0xFF);
                g += ((in >>> 8) & 0xFF) - ((out >>> 8) & 0xFF);
                b += (in & 0xFF) - (out & 0xFF);
            }
        }
        return output;
    }

    private static int pixelIndex(int outer, int inner, int width, int height, boolean horizontal) {
        if (horizontal) {
            return outer * width + Math.max(0, Math.min(width - 1, inner));
        }
        return Math.max(0, Math.min(height - 1, inner)) * width + outer;
    }

    private static void drawPattern(Canvas canvas, Theme theme, String id) {
        float w = canvas.getWidth();
        float h = canvas.getHeight();
        // One dp of the full screen, but no finer, so patterns still show in the small previews.
        float u = Math.max(w / 960f, 0.5f);
        int top = theme.backgroundTop;
        int bottom = theme.backgroundBottom;
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
        switch (id) {
            case AURORA:
                fill(canvas, paint, new LinearGradient(0, 0, 0, h, top, bottom, Shader.TileMode.CLAMP));
                blob(canvas, paint, 0.18f * w, 0.05f * h, 0.55f * w, theme.accent, 0x5C);
                blob(canvas, paint, 0.90f * w, 0.30f * h, 0.45f * w, theme.live, 0x38);
                blob(canvas, paint, 0.55f * w, 1.05f * h, 0.60f * w, shiftHue(theme.accent, -50), 0x40);
                break;
            case MESH:
                fill(canvas, paint, new LinearGradient(0, 0, w, h,
                        new int[]{Theme.blend(top, theme.accent, 0.22f), top, bottom}, new float[]{0, 0.5f, 1},
                        Shader.TileMode.CLAMP));
                fill(canvas, paint, new LinearGradient(w, 0, 0, h,
                        new int[]{alpha(theme.live, 0x24), alpha(theme.live, 0)}, new float[]{0, 0.6f},
                        Shader.TileMode.CLAMP));
                fill(canvas, paint, new RadialGradient(w / 2, h / 2, (float) Math.hypot(w, h) / 2,
                        new int[]{alpha(bottom, 0), alpha(bottom, 0), alpha(bottom, 0xB3)},
                        new float[]{0, 0.55f, 1}, Shader.TileMode.CLAMP));
                break;
            case SPOTLIGHT:
                fill(canvas, paint, new RadialGradient(0.5f * w, -0.1f * h, 0.85f * w,
                        new int[]{Theme.blend(top, theme.accent, 0.25f), top, bottom}, new float[]{0, 0.5f, 1},
                        Shader.TileMode.CLAMP));
                break;
            case STRIPES:
                fill(canvas, paint, new LinearGradient(0, 0, 0, h, top, bottom, Shader.TileMode.CLAMP));
                int stripe = alpha(theme.accent, 0x16);
                int gap = alpha(theme.accent, 0);
                // Hard-ish stops repeated along the diagonal: 45° stripes with soft edges.
                fadeOut(canvas, paint, h, new LinearGradient(0, 0, 18 * u, 18 * u,
                        new int[]{gap, stripe, stripe, gap, gap}, new float[]{0, 0.08f, 0.32f, 0.4f, 1},
                        Shader.TileMode.REPEAT));
                break;
            case DOTS:
                fill(canvas, paint, new LinearGradient(0, 0, 0, h, top, bottom, Shader.TileMode.CLAMP));
                int cell = Math.max(4, Math.round(22 * u));
                Bitmap tile = Bitmap.createBitmap(cell, cell, Bitmap.Config.ARGB_8888);
                Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
                dot.setColor(alpha(theme.text, 0x38));
                new Canvas(tile).drawCircle(cell / 2f, cell / 2f, Math.max(0.8f, 1.6f * u), dot);
                fadeOut(canvas, paint, h, new BitmapShader(tile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT));
                break;
            default:
                fill(canvas, paint, new LinearGradient(0, 0, 0, h, top, bottom, Shader.TileMode.CLAMP));
        }
    }

    private static void fill(Canvas canvas, Paint paint, Shader shader) {
        paint.setShader(shader);
        canvas.drawPaint(paint);
    }

    /** A pattern at full strength at the top, gone by 85% of the way down, leaving the rows clear. */
    private static void fadeOut(Canvas canvas, Paint paint, float h, Shader pattern) {
        Shader fade = new LinearGradient(0, 0, 0, 0.85f * h, 0xFF000000, 0, Shader.TileMode.CLAMP);
        fill(canvas, paint, new ComposeShader(pattern, fade, PorterDuff.Mode.DST_IN));
    }

    /** A soft circle of light, colour at alpha in the middle fading to nothing at radius. */
    private static void blob(Canvas canvas, Paint paint, float x, float y, float radius, int colour, int alpha) {
        paint.setShader(new RadialGradient(x, y, radius,
                new int[]{alpha(colour, alpha), alpha(colour, alpha * 45 / 100), alpha(colour, 0)},
                new float[]{0, 0.45f, 1}, Shader.TileMode.CLAMP));
        canvas.drawCircle(x, y, radius, paint);
    }

    /** Draws the picture over the whole canvas, upright and cropped to fill it. */
    private static boolean drawImage(Canvas canvas, File file) {
        int width = canvas.getWidth();
        int height = canvas.getHeight();
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), options);
        if (options.outWidth <= 0 || options.outHeight <= 0) {
            return false;
        }
        int rotation = rotation(file);
        boolean sideways = rotation % 180 != 0;
        int imageWidth = sideways ? options.outHeight : options.outWidth;
        int imageHeight = sideways ? options.outWidth : options.outHeight;
        // Decode at the smallest power-of-two size that still covers the screen.
        options.inSampleSize = 1;
        while (imageWidth / (options.inSampleSize * 2) >= width
                && imageHeight / (options.inSampleSize * 2) >= height) {
            options.inSampleSize *= 2;
        }
        options.inJustDecodeBounds = false;
        Bitmap decoded = BitmapFactory.decodeFile(file.getPath(), options);
        if (decoded == null) {
            return false;
        }
        int decodedWidth = sideways ? decoded.getHeight() : decoded.getWidth();
        int decodedHeight = sideways ? decoded.getWidth() : decoded.getHeight();
        float scale = Math.max((float) width / decodedWidth, (float) height / decodedHeight);
        Matrix matrix = new Matrix();
        matrix.postTranslate(-decoded.getWidth() / 2f, -decoded.getHeight() / 2f);
        matrix.postRotate(rotation);
        matrix.postScale(scale, scale);
        matrix.postTranslate(width / 2f, height / 2f);
        canvas.drawBitmap(decoded, matrix, new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG));
        decoded.recycle();
        return true;
    }

    /** Clockwise degrees from the photo's EXIF orientation; phones save sideways shots that way. */
    private static int rotation(File file) {
        try {
            switch (new ExifInterface(file.getPath()).getAttributeInt(ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL)) {
                case ExifInterface.ORIENTATION_ROTATE_90: return 90;
                case ExifInterface.ORIENTATION_ROTATE_180: return 180;
                case ExifInterface.ORIENTATION_ROTATE_270: return 270;
                default: return 0;
            }
        } catch (IOException e) {
            return 0; // unreadable metadata: draw it as stored
        }
    }

    /** A screen-sized wallpaper and the key it was drawn for; bitmap is null when the picture didn't decode. */
    private static final class Rendered {

        final String key;
        final Bitmap bitmap;

        Rendered(String key, Bitmap bitmap) {
            this.key = key;
            this.bitmap = bitmap;
        }
    }

    private static int alpha(int colour, int alpha) {
        return (alpha << 24) | (colour & 0xFFFFFF);
    }

    private static int shiftHue(int colour, float degrees) {
        float[] hsv = new float[3];
        Color.colorToHSV(colour, hsv);
        hsv[0] = (hsv[0] + degrees + 360) % 360;
        return Color.HSVToColor(hsv);
    }
}
