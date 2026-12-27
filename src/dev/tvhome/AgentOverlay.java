package dev.tvhome;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * A status card in a corner of the screen while the assistant works on another app's screen, so
 * the user can see what it is doing and read its answer: the request, the last steps and the
 * current one, then the reply, or the error in the theme's red. It is an accessibility overlay, so
 * it needs no overlay permission, and being neither focusable nor touchable it never takes the
 * remote's keys or focus from the app underneath. Every method may be called from any thread.
 * Corner, step list, accent, panel style and text size follow the assistant's Personalise settings.
 */
final class AgentOverlay {

    private static final int STATUS_WIDTH_DP = 380;
    private static final int REPLY_WIDTH_DP = 520;
    private static final int FADE_MS = 250;
    /** Finished steps listed above the current one. */
    private static final int MAX_DONE = 2;
    /** Lines of the model's plan shown in their place. */
    private static final int MAX_PLAN = 6;
    private static final int STATUS = 0, REPLY = 1, ERROR = 2;
    private static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);

    private final Context context;
    private final WindowManager windows;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final float dp;
    private final Runnable fadeOut = this::fade;
    /** The run's request and its finished steps as {text, glyph}; main thread only. */
    private String request;
    private final List<String[]> done = new ArrayList<>();
    /** The run's plan as "glyph text" lines (AgentLoop.planLine); main thread only. */
    private final List<String> plan = new ArrayList<>();
    private LinearLayout card;
    private View dot;
    private TextView kicker;
    private TextView requestLine;
    private View divider;
    private LinearLayout steps;
    private TextView message;
    private ObjectAnimator pulse;
    private WindowManager.LayoutParams params;
    private boolean attached;
    /** Set by release(): a show posted before the service died must not add a window with its dead token. */
    private boolean released;

    /** service must be the AccessibilityService: its WindowManager carries the overlay token. */
    AgentOverlay(Context service) {
        context = service;
        windows = (WindowManager) service.getSystemService(Context.WINDOW_SERVICE);
        dp = service.getResources().getDisplayMetrics().density;
    }

    /** A new run: forgets the last one's steps; request (may be null) heads the card. */
    void begin(String requestText) {
        main.post(() -> {
            request = requestText;
            done.clear();
            plan.clear();
        });
    }

    /** The model's plan, a checklist shown above the current status in place of the last steps. */
    void plan(List<String> lines) {
        List<String> copy = new ArrayList<>(lines);
        main.post(() -> {
            plan.clear();
            plan.addAll(copy);
        });
    }

    /** A working status, e.g. ("Assistant", "Pressing DOWN"), with a pulsing dot. */
    void show(String kickerText, String text) {
        main.post(() -> present(kickerText, text, STATUS));
    }

    /** A finished step, listed above the next status when step details are on. */
    void step(String text, boolean failed) {
        main.post(() -> {
            done.add(new String[]{text, failed ? "!" : "✓"});
            while (done.size() > MAX_DONE) {
                done.remove(0);
            }
        });
    }

    /** The final answer in a wider card, faded out after holdMs. */
    void reply(String text, long holdMs) {
        end(text, holdMs, REPLY);
    }

    /** A run that failed: what went wrong in the theme's red, faded out after holdMs. */
    void error(String text, long holdMs) {
        end(text, holdMs, ERROR);
    }

    void hide() {
        main.post(fadeOut);
    }

    /** True while the status card is on screen; the always-on bubble stays out of its way. */
    boolean showing() {
        return attached;
    }

    /** Removes the card at once; for the service's onDestroy, on the main thread. */
    void release() {
        released = true;
        main.removeCallbacksAndMessages(null); // queued present() calls too
        remove();
    }

    private void end(String text, long holdMs, int kind) {
        main.post(() -> {
            present(null, text, kind);
            if (holdMs > 0) {
                main.postDelayed(fadeOut, holdMs);
            }
        });
    }

    private void present(String kickerText, String text, int kind) {
        if (released) {
            return;
        }
        main.removeCallbacks(fadeOut);
        if (card == null) {
            build();
        }
        Theme theme = AgentPrefs.theme(context);
        int fill = AgentPrefs.panelColour(context, theme);
        int red = AgentPrefs.errorText(theme, fill);
        float scale = AgentPrefs.textScale(context);
        boolean motion = !Prefs.reducedMotion(context);
        boolean details = AgentPrefs.overlaySteps(context);
        int width = px(kind == STATUS ? STATUS_WIDTH_DP : REPLY_WIDTH_DP);

        GradientDrawable background = new GradientDrawable();
        background.setCornerRadius(Math.min(theme.cornerRadiusDp, 20) * dp);
        background.setColor(fill);
        background.setStroke(px(1), theme.outline);
        card.setBackground(background);

        ((GradientDrawable) dot.getBackground()).setColor(kind == ERROR ? theme.live : theme.accent);
        kicker.setTextColor(kind == ERROR ? red : theme.accentText);
        kicker.setText((TextUtils.isEmpty(kickerText) ? AgentPrefs.assistantName(context) : kickerText)
                .toUpperCase(Locale.ROOT));
        size(kicker, 12, scale);

        boolean asked = !TextUtils.isEmpty(request);
        requestLine.setVisibility(asked ? View.VISIBLE : View.GONE);
        requestLine.setText(asked ? "“" + request + "”" : "");
        requestLine.setTextColor(theme.textSecondary);
        requestLine.setMaxWidth(width);
        size(requestLine, 14, scale);
        divider.setBackgroundColor(theme.outline);
        divider.setVisibility(asked && kind != STATUS ? View.VISIBLE : View.GONE);

        steps.removeAllViews();
        if (kind == STATUS && details && !plan.isEmpty()) {
            // Up to MAX_PLAN lines, starting a line before the first step not yet done.
            int next = 0;
            while (next < plan.size() && plan.get(next).startsWith("✓")) {
                next++;
            }
            int from = Math.max(0, Math.min(next - 1, plan.size() - MAX_PLAN));
            for (int i = from; i < Math.min(plan.size(), from + MAX_PLAN); i++) {
                String line = plan.get(i);
                String glyph = line.substring(0, 1);
                int colour = glyph.equals("!") ? red : glyph.equals("○") ? theme.textSecondary : theme.accentText;
                steps.addView(stepLine(glyph, line.substring(Math.min(2, line.length())), colour, theme, scale, width));
            }
        } else if (kind == STATUS && details) {
            for (String[] step : done) {
                steps.addView(stepLine(step[1], step[0], step[1].equals("!") ? red : theme.accentText, theme,
                        scale, width));
            }
        }
        steps.setVisibility(steps.getChildCount() > 0 ? View.VISIBLE : View.GONE);

        // The current step sits on an accent-tinted chip, like the panel's.
        message.setText(kind == STATUS && !details ? "Working on it…" : text);
        message.setTextColor(kind == ERROR ? red : theme.text);
        message.setMaxLines(kind == STATUS ? 2 : 10);
        message.setMaxWidth(width);
        size(message, kind == STATUS ? 16 : 18, scale);
        if (kind == STATUS) {
            GradientDrawable chip = new GradientDrawable();
            chip.setCornerRadius(Math.min(theme.cornerRadiusDp, 10) * dp);
            chip.setColor(theme.tint(fill, theme.accent, 0.16f));
            message.setBackground(chip);
            message.setPadding(px(8), px(4), px(8), px(5));
        } else {
            message.setBackground(null);
            message.setPadding(0, 0, 0, 0);
        }

        pulse.cancel();
        dot.setAlpha(1f);
        if (kind == STATUS && motion) {
            pulse.start();
        }

        int gravity = gravity(AgentPrefs.overlayCorner(context));
        card.animate().cancel();
        if (attached) {
            card.setAlpha(1f);
            if (params.gravity != gravity) {
                params.gravity = gravity;
                windows.updateViewLayout(card, params);
            } else {
                card.requestLayout();
            }
            return;
        }
        params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        // Inside the TV safe area: 48 dp from the sides, 27 dp from the top or bottom.
        params.gravity = gravity;
        params.x = px(48);
        params.y = px(27);
        params.setTitle("TV Home assistant");
        if (Build.VERSION.SDK_INT >= 34) {
            // The system slides a window to its new place when it resizes: a card that grows would
            // first stick out past the screen edge, then glide back into the safe area.
            params.setCanPlayMoveAnimation(false);
        }
        card.setAlpha(motion ? 0f : 1f);
        try {
            windows.addView(card, params);
        } catch (WindowManager.BadTokenException | IllegalStateException e) {
            return; // the service went away meanwhile
        }
        attached = true;
        AgentService.refreshBubble();
        if (motion) {
            card.animate().alpha(1f).setDuration(FADE_MS).start();
        }
    }

    private static int gravity(String corner) {
        switch (corner) {
            case AgentPrefs.BOTTOM_LEFT: return Gravity.BOTTOM | Gravity.START;
            case AgentPrefs.TOP_RIGHT: return Gravity.TOP | Gravity.END;
            case AgentPrefs.TOP_LEFT: return Gravity.TOP | Gravity.START;
            default: return Gravity.BOTTOM | Gravity.END;
        }
    }

    /** "✓  Opening YouTube" in secondary text, the glyph in accent (or red for a failed step). */
    private TextView stepLine(String glyph, String text, int glyphColour, Theme theme, float scale, int width) {
        SpannableString line = new SpannableString(glyph + "  " + text);
        line.setSpan(new ForegroundColorSpan(glyphColour), 0, glyph.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        TextView view = new TextView(context);
        view.setText(line);
        view.setTextColor(theme.textSecondary);
        size(view, 14, scale);
        view.setSingleLine(true);
        view.setEllipsize(TextUtils.TruncateAt.END);
        view.setMaxWidth(width);
        view.setPadding(px(8), px(1), px(8), px(1)); // text lines up with the chip's below
        return view;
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
            AgentService.refreshBubble();
        }
    }

    private void build() {
        card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(px(20), px(14), px(20), px(16));
        card.setMinimumWidth(px(260));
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
        kicker.setTypeface(Typeface.DEFAULT_BOLD);
        kicker.setLetterSpacing(0.08f);
        kicker.setSingleLine(true);
        kicker.setEllipsize(TextUtils.TruncateAt.END);
        top.addView(kicker);
        card.addView(top);

        requestLine = new TextView(context);
        requestLine.setSingleLine(true);
        requestLine.setEllipsize(TextUtils.TruncateAt.END);
        card.addView(requestLine, wrap(6));

        divider = new View(context);
        LinearLayout.LayoutParams dividerParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, px(1)));
        dividerParams.topMargin = px(10);
        card.addView(divider, dividerParams);

        steps = new LinearLayout(context);
        steps.setOrientation(LinearLayout.VERTICAL);
        card.addView(steps, wrap(8));

        message = new TextView(context);
        message.setTypeface(MEDIUM);
        message.setEllipsize(TextUtils.TruncateAt.END);
        message.setLineSpacing(0, 1.15f);
        card.addView(message, wrap(8));

        pulse = ObjectAnimator.ofFloat(dot, View.ALPHA, 1f, 0.25f);
        pulse.setDuration(650);
        pulse.setRepeatCount(ValueAnimator.INFINITE);
        pulse.setRepeatMode(ValueAnimator.REVERSE);
    }

    private LinearLayout.LayoutParams wrap(int topDp) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        params.topMargin = px(topDp);
        return params;
    }

    private static void size(TextView view, int sp, float scale) {
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp * scale);
    }

    private int px(int dps) {
        return Math.round(dps * dp);
    }
}
