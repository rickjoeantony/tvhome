package dev.tvhome;

import android.content.Context;
import android.graphics.Rect;
import android.widget.HorizontalScrollView;

/**
 * A row with more tiles than fit across. It runs past the right margin to the screen edge, hinting
 * at more, and slides just enough to keep the focused tile inside the side margins.
 */
final class RowScrollView extends HorizontalScrollView {

    private final int margin;

    RowScrollView(Context context, int margin) {
        super(context);
        this.margin = margin;
        setHorizontalScrollBarEnabled(false);
        setHorizontalFadingEdgeEnabled(false);
        setOverScrollMode(OVER_SCROLL_NEVER);
        setClipChildren(false); // the focused tile grows past the row
    }

    @Override
    protected int computeScrollDeltaToGetChildRectOnScreen(Rect rect) {
        if (getChildCount() == 0) {
            return 0;
        }
        int scrollX = getScrollX();
        int target = scrollX;
        if (rect.right > scrollX + getWidth() - margin) {
            target = rect.right + margin - getWidth();
        }
        if (rect.left < target + margin) {
            target = rect.left - margin;
        }
        int maxScroll = Math.max(0, getChildAt(0).getWidth() - getWidth());
        return Math.max(0, Math.min(target, maxScroll)) - scrollX;
    }
}
