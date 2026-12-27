package dev.tvhome;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;

/**
 * Optional always-on assistant orb: a small circle in the Status card corner while the assistant is
 * idle. It is an accessibility overlay like AgentOverlay and is not focusable, so the remote's D-pad
 * and keys never leave the app underneath; a mouse or pointer tap opens the assistant, and the voice
 * or bound assistant key opens it too. Hidden while the panel or status card is showing.
 */
final class AssistantBubble {

    private static final int SIZE_DP = 64;
    private static final int SIDE_MARGIN_DP = 28;
    private static final int EDGE_MARGIN_DP = 27;
    private static final int FADE_MS = 180;

    private final Context context;
    private final WindowManager windows;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable refreshTask = this::apply;
    private final float dp;
    private BubbleView view;
    private WindowManager.LayoutParams params;
    private boolean attached;

    /** service must be the AccessibilityService: its WindowManager carries the overlay token. */
    AssistantBubble(Context service) {
        context = service;
        windows = (WindowManager) service.getSystemService(Context.WINDOW_SERVICE);
        dp = service.getResources().getDisplayMetrics().density;
    }

    /** Shows or hides the bubble for the current preference and assistant state. */
    void refresh() {
        main.removeCallbacks(refreshTask);
        main.post(refreshTask);
    }

    /** Removes it at once; for the service's onDestroy, on the main thread. */
    void release() {
        main.removeCallbacks(refreshTask);
        hide();
        view = null;
    }

    private void apply() {
        AgentService service = AgentService.instance();
        boolean want = service != null && AgentPrefs.assistantBubble(context)
                && !AssistantActivity.panelShowing()
                && !(service.overlay() != null && service.overlay().showing());
        if (want) {
            show();
        } else {
            hide();
        }
    }

    private void show() {
        if (view == null) {
            view = new BubbleView(context);
            view.setOnClickListener(v -> click());
        }
        int gravity = gravity(AgentPrefs.overlayCorner(context));
        if (attached) {
            view.animate().cancel();
            view.setAlpha(1f);
            if (params.gravity != gravity) {
                params.gravity = gravity;
                windows.updateViewLayout(view, params);
            }
            view.invalidate();
            return;
        }
        params = new WindowManager.LayoutParams(
                Math.round(SIZE_DP * dp), Math.round(SIZE_DP * dp),
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        params.gravity = gravity;
        params.x = px(SIDE_MARGIN_DP);
        params.y = px(EDGE_MARGIN_DP);
        params.setTitle("TV Home assistant bubble");
        if (Build.VERSION.SDK_INT >= 34) {
            params.setCanPlayMoveAnimation(false);
        }
        boolean motion = !Prefs.reducedMotion(context);
        view.setAlpha(motion ? 0f : 1f);
        try {
            windows.addView(view, params);
        } catch (RuntimeException e) {
            return; // the service's overlay token is gone
        }
        attached = true;
        if (motion) {
            view.animate().alpha(1f).setDuration(FADE_MS).start();
        }
    }

    private void hide() {
        if (!attached || view == null) {
            return;
        }
        attached = false;
        view.animate().cancel();
        try {
            windows.removeView(view);
        } catch (IllegalArgumentException e) {
            // the system already removed it with the service's windows
        }
    }

    private void click() {
        AgentService service = AgentService.instance();
        if (service == null || view == null) {
            return;
        }
        view.animate().cancel();
        view.setAlpha(0f); // hidden at once; the panel's onResume removes it properly
        service.openAssistant();
        main.postDelayed(refreshTask, 700); // back if the panel could not open
    }

    private static int gravity(String corner) {
        switch (corner) {
            case AgentPrefs.BOTTOM_LEFT: return Gravity.BOTTOM | Gravity.START;
            case AgentPrefs.TOP_RIGHT: return Gravity.TOP | Gravity.END;
            case AgentPrefs.TOP_LEFT: return Gravity.TOP | Gravity.START;
            default: return Gravity.BOTTOM | Gravity.END;
        }
    }

    private int px(int dps) {
        return Math.round(dps * dp);
    }

    /** The idle orb: the panel's round orb in compact form, with a microphone. */
    private static final class BubbleView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF box = new RectF();

        BubbleView(Context context) {
            super(context);
            setClickable(true);
            setFocusable(false);
            setContentDescription("Open assistant");
        }

        @Override
        protected void onDraw(Canvas canvas) {
            Theme theme = AgentPrefs.theme(getContext());
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            float stroke = Math.max(dp(1.5f), 1f);
            float r = Math.min(cx, cy) - dp(2);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(AgentPrefs.panelColour(getContext(), theme));
            canvas.drawCircle(cx, cy, r, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(stroke);
            paint.setColor(theme.outline);
            canvas.drawCircle(cx, cy, r, paint);

            float u = r * 1.05f;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(theme.text);
            box.set(cx - 0.17f * u, cy - 0.5f * u, cx + 0.17f * u, cy + 0.1f * u);
            canvas.drawRoundRect(box, 0.17f * u, 0.17f * u, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeWidth(Math.max(dp(1.6f), u * 0.09f));
            box.set(cx - 0.32f * u, cy - 0.12f * u, cx + 0.32f * u, cy + 0.2f * u);
            canvas.drawArc(box, 0, 180, false, paint);
            canvas.drawLine(cx, cy + 0.2f * u, cx, cy + 0.43f * u, paint);
            canvas.drawLine(cx - 0.18f * u, cy + 0.43f * u, cx + 0.18f * u, cy + 0.43f * u, paint);
        }

        private float dp(float value) {
            return value * getResources().getDisplayMetrics().density;
        }
    }
}
