package dev.tvhome;

/**
 * One programme in a channel's guide: what the player's catch-up list shows and what a catch-up
 * stream is asked for (start and end in System.currentTimeMillis() time).
 */
final class Programme {

    final String title;
    final String description;
    final long start;
    final long end;
    /** True when the provider can play it again (inside the channel's catch-up window). */
    final boolean catchup;
    /** The provider's own id for it, when its catch-up API wants one; may be "". */
    final String id;

    Programme(String title, String description, long start, long end, boolean catchup, String id) {
        this.title = title == null ? "" : title;
        this.description = description == null ? "" : description;
        this.start = start;
        this.end = end;
        this.catchup = catchup;
        this.id = id == null ? "" : id;
    }

    boolean live(long now) {
        return start <= now && now < end;
    }
}
