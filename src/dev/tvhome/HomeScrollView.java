package dev.tvhome;

import android.content.Context;
import android.graphics.Rect;
import android.widget.ScrollView;

/**
 * The scrolling rows under the header. Scrolls just enough to keep the focused row clear of the
 * faded edges, with room above it for its section title; rows already in that band don't move.
 */
final class HomeScrollView extends ScrollView {

    private final int topRoom;
    private final int bottomRoom;

    HomeScrollView(Context context, int topRoom, int bottomRoom) {
        super(context);
        this.topRoom = topRoom;
        this.bottomRoom = bottomRoom;
    }

    @Override
    protected int computeScrollDeltaToGetChildRectOnScreen(Rect rect) {
        if (getChildCount() == 0) {
            return 0;
        }
        int scrollY = getScrollY();
        int target = scrollY;
        if (rect.bottom > scrollY + getHeight() - bottomRoom) {
            target = rect.bottom + bottomRoom - getHeight();
        }
        if (rect.top < target + topRoom) {
            target = rect.top - topRoom;
        }
        // The first row goes all the way up: left a few pixels down, the next Up only scrolled them.
        if (target < topRoom) {
            target = 0;
        }
        int maxScroll = Math.max(0, getChildAt(0).getHeight() - getHeight());
        return Math.max(0, Math.min(target, maxScroll)) - scrollY;
    }
}
