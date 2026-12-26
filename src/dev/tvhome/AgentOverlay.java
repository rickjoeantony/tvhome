package dev.tvhome;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Locale;

/**
 * A status card in the bottom-right corner while the assistant works on another app's screen, so
 * the user can see what it is doing and read its answer. It is an accessibility overlay, so it
 * needs no overlay permission, and being neither focusable nor touchable it never takes the
 * remote's keys or focus from the app underneath. Every method may be called from any thread.
 */
final class AgentOverlay {

    private static final int STATUS_WIDTH_DP = 360;
    private static final int REPLY_WIDTH_DP = 520;
    private static final int FADE_MS = 250;

    private final Context context;
    private final WindowManager windows;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final float dp;
    private final Runnable fadeOut = this::fade;
    private LinearLayout card;
    private View dot;
    private TextView kicker;
    private TextView message;
    private ObjectAnimator pulse;
    private boolean attached;

    /** service must be the AccessibilityService: its WindowManager carries the overlay token. */
    AgentOverlay(Context service) {
        context = service;
        windows = (WindowManager) service.getSystemService(Context.WINDOW_SERVICE);
        dp = service.getResources().getDisplayMetrics().density;
    }

    /** A working status, e.g. ("Assistant", "Pressing DOWN"), with a pulsing dot. */
    void show(String kickerText, String text) {
        main.post(() -> present(kickerText, text, false));
    }

    /** The final answer in a wider card, faded out after holdMs. */
    void reply(String text, long holdMs) {
        main.post(() -> {
            present(null, text, true);
            main.postDelayed(fadeOut, holdMs);
        });
    }

    void hide() {
        main.post(fadeOut);
    }

    /** Removes the card at once; for the service's onDestroy, on the main thread. */
    void release() {
        main.removeCallbacks(fadeOut);
        remove();
    }

    private void present(String kickerText, String text, boolean reply) {
        main.removeCallbacks(fadeOut);
        if (card == null) {
            build();
        }
        Theme theme = Theme.current(context);
        boolean motion = !Prefs.reducedMotion(context);
        GradientDrawable background = new GradientDrawable();
        background.setCornerRadius(Math.min(theme.cornerRadiusDp, 20) * dp);
        // Opaque whatever the panel setting: the card sits over arbitrary video.
        background.setColor(theme.panel | 0xFF000000);
        background.setStroke(Math.max(1, Math.round(dp)), theme.outline);
        card.setBackground(background);
        ((GradientDrawable) dot.getBackground()).setColor(theme.accent);
        kicker.setTextColor(theme.accentText);
        kicker.setText((TextUtils.isEmpty(kickerText) ? "Assistant" : kickerText).toUpperCase(Locale.ROOT));
        message.setText(text);
        message.setTextColor(reply ? theme.text : theme.textSecondary);
        message.setTextSize(TypedValue.COMPLEX_UNIT_SP, reply ? 18 : 16);
        message.setMaxLines(reply ? 10 : 2);
        message.setMaxWidth(px(reply ? REPLY_WIDTH_DP : STATUS_WIDTH_DP));

        dot.setVisibility(reply ? View.GONE : View.VISIBLE);
        pulse.cancel();
        dot.setAlpha(1f);
        if (!reply && motion) {
            pulse.start();
        }

        card.animate().cancel();
        if (attached) {
            card.setAlpha(1f);
            card.requestLayout();
            return;
        }
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        // Inside the TV safe area: 48 dp from the right edge, 27 dp from the bottom.
        params.gravity = Gravity.BOTTOM | Gravity.END;
        params.x = px(48);
        params.y = px(27);
        params.setTitle("TV Home assistant");
        card.setAlpha(motion ? 0f : 1f);
        windows.addView(card, params);
        attached = true;
        if (motion) {
            card.animate().alpha(1f).setDuration(FADE_MS).start();
        }
    }

    private void fade() {
        if (!attached) {
            return;
        }
        pulse.cancel();
        if (Prefs.reducedMotion(context)) {
            remove();
        } else {
            card.animate().alpha(0f).setDuration(FADE_MS).withEndAction(this::remove).start();
        }
    }

    private void remove() {
        if (pulse != null) {
            pulse.cancel();
        }
        if (attached) {
            attached = false;
            try {
                windows.removeView(card);
            } catch (IllegalArgumentException e) {
                // the system already removed it with the service's windows
            }
        }
    }

    private void build() {
        card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(px(20), px(14), px(20), px(16));
        card.setMinimumWidth(px(220));
        card.setFocusable(false);

        LinearLayout top = new LinearLayout(context);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        dot = new View(context);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        dot.setBackground(circle);
        LinearLayout.LayoutParams dotParams = new LinearLayout.LayoutParams(px(8), px(8));
        dotParams.setMarginEnd(px(8));
        top.addView(dot, dotParams);
        kicker = new TextView(context);
        kicker.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        kicker.setTypeface(Typeface.DEFAULT_BOLD);
        kicker.setLetterSpacing(0.08f);
        kicker.setSingleLine(true);
        top.addView(kicker);
        card.addView(top);

        message = new TextView(context);
        message.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        message.setEllipsize(TextUtils.TruncateAt.END);
        message.setLineSpacing(0, 1.15f);
        LinearLayout.LayoutParams messageParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        messageParams.topMargin = px(6);
        card.addView(message, messageParams);

        pulse = ObjectAnimator.ofFloat(dot, View.ALPHA, 1f, 0.25f);
        pulse.setDuration(650);
        pulse.setRepeatCount(ValueAnimator.INFINITE);
        pulse.setRepeatMode(ValueAnimator.REVERSE);
    }

    private int px(int dps) {
        return Math.round(dps * dp);
    }
}
