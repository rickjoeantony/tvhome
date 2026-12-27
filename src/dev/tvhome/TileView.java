package dev.tvhome;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Matrix;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.animation.Interpolator;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;

/**
 * A rounded home-screen tile. Focused, it grows (by Prefs.focusScale, unless motion is reduced) and
 * gets a ring and a soft glow, drawn just outside its edge past a 2 dp gap of background so they
 * show on white app banners too; its ancestors must not clip children. Its art is dimmed a little at rest. It also
 * carries the text the shelf shows while it's focused.
 */
final class TileView extends FrameLayout {

    private static final long FOCUS_IN_MS = 200;
    private static final long FOCUS_OUT_MS = 250;
    /** While a D-pad key is held, focus moves every ~50 ms, so tiles snap almost at once. */
    private static final long REPEAT_MS = 90;
    private static final Interpolator EASE = new PathInterpolator(0f, 0f, 0.2f, 1f);
    /**
     * 10% darker at rest, applied by the art's own paint: a dim layer over every tile was a whole
     * extra pass of the GPU's fill rate on this box.
     */
    private static final ColorFilter REST_DIM = new PorterDuffColorFilter(0xFFE6E6E6, PorterDuff.Mode.MULTIPLY);
    /** Glow bands outside the ring, inner to outer, as fractions of the glow alpha. */
    private static final float[] GLOW_BANDS = {0.6f, 0.32f, 0.14f, 0.05f};
    /** Prefs.glowStrength that gives the theme's own glow alpha; the default (Low) is half. */
    private static final int DEFAULT_GLOW_STRENGTH = 60;

    /** Set by Home while a key repeats. */
    static boolean keyRepeating;

    /** Shelf text: a small category line, the big title and a hint under it. */
    final String kind;
    final String title;
    final String detail;

    private float focusedScale;
    private final float radius;
    private final float ringGap;
    private final float bandWidth;
    private final int glowAlpha;
    private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF edge = new RectF();
    private int glowColor;
    private boolean previewFocus;
    private ImageView art;
    /** An app banner, which the tile draws itself: one rounded draw, no child view or clip. */
    private final Paint banner = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Matrix bannerMatrix = new Matrix();
    private final RectF bannerRect = new RectF();
    private Bitmap bannerBitmap;
    private boolean bannerFills;

    /** colors: the fill gradient, top left to bottom right. */
    TileView(Context context, Theme theme, int[] colors, String kind, String title, String detail) {
        super(context);
        this.kind = kind;
        this.title = title;
        this.detail = detail;
        focusedScale = Prefs.reducedMotion(context) ? 1f : Prefs.focusScale(context);
        float dp = context.getResources().getDisplayMetrics().density;
        radius = theme.cornerRadiusDp * dp;
        ringGap = 2 * dp;
        bandWidth = 2 * dp;
        glowAlpha = Math.min(255, Color.alpha(theme.glow) * Prefs.glowStrength(context) / DEFAULT_GLOW_STRENGTH);
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeWidth(2 * dp);
        ring.setColor(theme.focusRing);
        glow.setStyle(Paint.Style.STROKE);
        glow.setStrokeWidth(bandWidth);
        setGlow(theme.accent);

        GradientDrawable background = new GradientDrawable(GradientDrawable.Orientation.TL_BR, colors);
        background.setCornerRadius(radius);
        background.setStroke(Math.round(dp), 0x14000000 | (theme.text & 0xFFFFFF)); // faint edge
        setBackground(background);
        // A transparent outline: the focused tile's pixel of Z keeps it on top without casting a shadow.
        setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radius);
                outline.setAlpha(0f);
            }
        });
        setWillNotDraw(false);
        setFocusable(true);
        setDefaultFocusHighlightEnabled(false);
        setContentDescription(title);
    }

    /** Caps the focus zoom, for wide, short tiles such as Home's suggestion chips. */
    void limitZoom(float max) {
        focusedScale = Math.min(focusedScale, max);
    }

    /** Draws the ring and glow (and no actual focus) for the Appearance preview card. */
    void setPreviewFocus(boolean on) {
        previewFocus = on;
        invalidate();
    }

    /** The colour of this tile's glow, and of the ambient light while it's focused. */
    int glowColor() {
        return glowColor;
    }

    void setGlow(int color) {
        glowColor = color;
        glow.setColor(color);
        invalidate();
    }

    /** The tile's banner, icon or logo, which is dimmed a little while the tile isn't focused. */
    void setArt(ImageView art) {
        this.art = art;
        art.setColorFilter(isFocused() ? null : REST_DIM);
    }

    /**
     * Draws an app banner with the tile's rounded corners, through a shader rather than a clip.
     * fill stretches it over the whole tile (for art within a few percent of 16:9); otherwise it's
     * fitted inside, so nothing is cropped.
     */
    void setBanner(Bitmap bitmap, boolean fill) {
        bannerBitmap = bitmap;
        bannerFills = fill;
        banner.setShader(new BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP));
        banner.setColorFilter(isFocused() ? null : REST_DIM);
        placeBanner();
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        placeBanner();
    }

    private void placeBanner() {
        if (bannerBitmap == null || getWidth() == 0) {
            return;
        }
        float scaleX = getWidth() / (float) bannerBitmap.getWidth();
        float scaleY = getHeight() / (float) bannerBitmap.getHeight();
        if (!bannerFills) {
            scaleX = scaleY = Math.min(scaleX, scaleY);
        }
        float width = bannerBitmap.getWidth() * scaleX;
        float height = bannerBitmap.getHeight() * scaleY;
        bannerRect.set((getWidth() - width) / 2, (getHeight() - height) / 2,
                (getWidth() + width) / 2, (getHeight() + height) / 2);
        bannerMatrix.setScale(scaleX, scaleY);
        bannerMatrix.postTranslate(bannerRect.left, bannerRect.top);
        banner.getShader().setLocalMatrix(bannerMatrix);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (bannerBitmap != null) {
            canvas.drawRoundRect(bannerRect, radius, radius, banner);
        }
    }

    @Override
    protected void onFocusChanged(boolean gainFocus, int direction, Rect previouslyFocusedRect) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect);
        invalidate();
        if (art != null) {
            art.setColorFilter(gainFocus ? null : REST_DIM);
        }
        banner.setColorFilter(gainFocus ? null : REST_DIM);
        if (focusedScale != 1f) {
            float scale = gainFocus ? focusedScale : 1f;
            // A pixel of Z keeps the focused tile and its glow above its neighbours.
            animate().scaleX(scale).scaleY(scale).translationZ(gainFocus ? 1 : 0).setInterpolator(EASE)
                    .setDuration(keyRepeating ? REPEAT_MS : gainFocus ? FOCUS_IN_MS : FOCUS_OUT_MS).start();
        } else {
            setTranslationZ(gainFocus ? 1 : 0);
        }
    }

    @Override
    public void onDrawForeground(Canvas canvas) {
        super.onDrawForeground(canvas);
        if (!isFocused() && !previewFocus) {
            return;
        }
        float out = ringGap + ring.getStrokeWidth() / 2;
        stroke(canvas, out, ring);
        if (glowAlpha == 0) {
            return;
        }
        out += (ring.getStrokeWidth() + bandWidth) / 2;
        for (float band : GLOW_BANDS) {
            glow.setAlpha(Math.round(glowAlpha * band));
            stroke(canvas, out, glow);
            out += bandWidth;
        }
    }

    /** Strokes the tile's rounded outline grown by out on every side. */
    private void stroke(Canvas canvas, float out, Paint paint) {
        edge.set(-out, -out, getWidth() + out, getHeight() + out);
        canvas.drawRoundRect(edge, radius + out, radius + out, paint);
    }
}
