package dev.tvhome;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.view.View;

/**
 * Ambient light behind the home screen, coloured after whatever is focused. The soft radial glow is
 * rendered once into a small bitmap and stretched over the view; recolouring only swaps the paint's
 * colour filter, so nothing is re-rendered or uploaded again.
 *
 * The view covers only the top-left of its parent, where the light is, and the glow fades to nothing
 * at its right and bottom edges: a full-screen second layer cost the GPU a whole screen of fill on
 * every frame.
 *
 * The light sits behind the shelf text, so each colour is drawn only as strongly as keeps that text
 * readable on the theme's background; on light themes it is a pale tint, so it brightens.
 */
final class GlowView extends View {

    /** The share of the parent's width and height the light covers, from its top-left corner. */
    private static final float WIDTH = 0.75f;
    private static final float HEIGHT = 0.6f;
    private static final int MASK = 256;
    private static final long FADE_MS = 150;
    private static final int SAMPLE = 24;
    /** Prefs.glowStrength that gives the light its designed brightness. */
    private static final int DEFAULT_STRENGTH = 60;

    private final Bitmap mask = Bitmap.createBitmap(MASK, MASK, Bitmap.Config.ARGB_8888);
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Rect bounds = new Rect();
    private final Theme theme;
    /** The mask's alpha at its centre, the brightest point. */
    private final int peak;
    private ValueAnimator fade;
    private int color;

    /** strength: Prefs.glowStrength, 1 to 100. */
    GlowView(Context context, int strength, Theme theme) {
        super(context);
        this.theme = theme;
        float scale = strength / (float) DEFAULT_STRENGTH;
        peak = white(0x4A * scale) >>> 24;
        // Centred where the shelf is; stretched to the view, the circle becomes an ellipse that ends
        // at the view's right and bottom edges.
        Paint light = new Paint();
        light.setDither(true);
        light.setShader(new RadialGradient(0.37f * MASK, 0.37f * MASK, 0.63f * MASK,
                new int[]{white(0x4A * scale), white(0x20 * scale), 0x00FFFFFF}, new float[]{0f, 0.45f, 1f},
                Shader.TileMode.CLAMP));
        new Canvas(mask).drawPaint(light);
    }

    private static int white(float alpha) {
        return Math.min(255, Math.round(alpha)) << 24 | 0xFFFFFF;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        setMeasuredDimension(Math.round(MeasureSpec.getSize(widthMeasureSpec) * WIDTH),
                Math.round(MeasureSpec.getSize(heightMeasureSpec) * HEIGHT));
    }

    /** Changes the light's colour, fading over FADE_MS when animate is set. */
    void setColor(int target, boolean animate) {
        target = glowable(target, theme.light);
        if (fade != null) {
            fade.cancel();
        }
        if (target == color) {
            return;
        }
        if (!animate || color == 0) {
            apply(target);
            return;
        }
        fade = ValueAnimator.ofArgb(color, target);
        fade.setDuration(FADE_MS);
        fade.addUpdateListener(animation -> apply((int) animation.getAnimatedValue()));
        fade.start();
    }

    private void apply(int target) {
        color = target;
        paint.setColorFilter(new PorterDuffColorFilter(target, PorterDuff.Mode.SRC_IN));
        paint.setAlpha(readableAlpha(target));
        invalidate();
    }

    /**
     * The paint alpha, 255 for the mask's own, at which the light's centre over the background keeps
     * text at 4.5:1 and secondary text at 3:1.
     */
    private int readableAlpha(int colour) {
        int alpha = 255;
        while (alpha > 0) {
            int lit = Theme.blend(theme.backgroundTop, colour, peak * alpha / (255f * 255f));
            if (Theme.contrast(theme.text, lit) >= 4.5 && Theme.contrast(theme.textSecondary, lit) >= 3) {
                break;
            }
            alpha -= 15;
        }
        return alpha;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        bounds.set(0, 0, getWidth(), getHeight());
        canvas.drawBitmap(mask, null, bounds, paint);
    }

    /**
     * The most prominent vivid colour in a banner or icon, at glow brightness; 0 when the art is
     * mostly grey. Hues are binned in 30° steps, weighted by
     * saturation times brightness, and the heaviest bin's pixels are averaged.
     */
    static int colourOf(Drawable art) {
        Bitmap small = Bitmap.createBitmap(SAMPLE, SAMPLE, Bitmap.Config.ARGB_8888);
        Rect bounds = art.copyBounds();
        try {
            art.setBounds(0, 0, SAMPLE, SAMPLE);
            art.draw(new Canvas(small));
        } catch (RuntimeException e) {
            return 0; // e.g. a hardware bitmap, which a software canvas can't draw
        } finally {
            art.setBounds(bounds);
        }
        int[] pixels = new int[SAMPLE * SAMPLE];
        small.getPixels(pixels, 0, SAMPLE, 0, 0, SAMPLE, SAMPLE);
        small.recycle();

        float[] weight = new float[12];
        float[][] sum = new float[12][3];
        float[] hsv = new float[3];
        float total = 0;
        for (int pixel : pixels) {
            Color.colorToHSV(pixel, hsv);
            if (Color.alpha(pixel) < 128 || hsv[1] < 0.3f || hsv[2] < 0.25f) {
                continue;
            }
            int bin = (int) (hsv[0] / 30) % 12;
            float w = hsv[1] * hsv[2];
            weight[bin] += w;
            sum[bin][0] += Color.red(pixel) * w;
            sum[bin][1] += Color.green(pixel) * w;
            sum[bin][2] += Color.blue(pixel) * w;
            total += w;
        }
        int best = 0;
        for (int bin = 1; bin < 12; bin++) {
            if (weight[bin] > weight[best]) {
                best = bin;
            }
        }
        if (total < 0.03f * pixels.length) {
            return 0;
        }
        return glowable(Color.rgb(Math.round(sum[best][0] / weight[best]),
                Math.round(sum[best][1] / weight[best]), Math.round(sum[best][2] / weight[best])), false);
    }

    /**
     * The colour at between half and 80% brightness, so it glows without glaring; for a light
     * theme, a pale tint of it at 85% or more, which lightens the background instead of dirtying it.
     */
    private static int glowable(int color, boolean light) {
        float[] hsv = new float[3];
        Color.colorToHSV(color, hsv);
        if (light) {
            hsv[1] = Math.min(hsv[1], 0.4f);
            hsv[2] = Math.max(0.85f, hsv[2]);
        } else {
            hsv[2] = Math.max(0.5f, Math.min(0.8f, hsv[2]));
        }
        return Color.HSVToColor(hsv);
    }
}
