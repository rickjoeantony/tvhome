package dev.tvhome;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.Interpolator;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;

/**
 * The channel browser's grid: five larger cards to a row, each a logo band over a number pill
 * and name. Only the rows on screen exist, plus one above and two below for the scroll animation.
 * Scrolling hands the row that left the screen to the one coming in, so 650 channels cost about
 * 35 cards and only the new row's logos load. The grid moves focus itself, one card per key, and
 * offers only the focused card to the framework's focus search: focus comes back to the card it
 * left, and UP from the top row goes to the view set with setAbove (the framework's nearest view
 * is often the wrong one: the tab strip's centre is far from a card at the side).
 *
 * The list wraps like a snake: RIGHT at a row's end goes on to the next row's start and from the
 * last card to the first, LEFT the other way, and DOWN from the last row returns to the top row.
 * In move mode (startMove) the focused card is lifted and the D-pad carries it along the list
 * instead, the others shifting to make room, until endMove.
 */
final class ChannelGrid extends FrameLayout {

    static final int COLUMNS = 5;
    private static final int SIDE_DP = 48;
    private static final int GAP_DP = 16;
    private static final int LOGO_HEIGHT_DP = 72;
    private static final int LABEL_HEIGHT_DP = 36;
    /** Above the first row and below the last full one: a focused card's zoom and ring. */
    private static final int RING_ROOM_DP = 22;
    private static final long SCROLL_MS = 180;
    /** A dimmed card: the rest of the list after the search matches, still readable. */
    private static final float DIM_ALPHA = 0.45f;
    /** A logo that isn't in memory gets this long to arrive before the monogram shows instead. */
    private static final long LOGO_WAIT_MS = 400;
    /** Name words a monogram skips: "Velvet HD" is V, not VH. */
    private static final Set<String> PLAIN_WORDS = new HashSet<>(Arrays.asList("hd", "sd", "uhd", "4k", "tv"));
    private static final int UNBOUND = Integer.MIN_VALUE;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final Interpolator EASE = new PathInterpolator(0f, 0f, 0.2f, 1f);
    private static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private static final Typeface BOLD = Typeface.create("sans-serif", Typeface.BOLD);

    private final Theme theme;
    private final Consumer<Channel> onClick;
    private final Consumer<Channel> onLongClick;
    private final boolean motion;
    private final boolean logos;
    private final float dp;
    private final int cardWidth;
    private final int cardHeight;
    private final int pitch;
    private final int topRoom;
    private final int[] cardColors;
    private final int logoFill;
    /** Holds the rows; slides by a row's height while scrolling. */
    private final FrameLayout content;
    private final Row[] rows;

    private List<Channel> channels = Collections.emptyList();
    /** What the user's lists hold (FavouriteLists.item): those cards wear a star. */
    private Set<String> listed;
    /** While moving a card: the list and focus before the move, for endMove(false). */
    private List<Channel> beforeMove;
    private int indexBeforeMove;
    /** Whether the current card shows the focus ring while the grid doesn't have focus (a search match). */
    private boolean marked;
    /** Cards from this index on are dimmed (the rest of the list after search matches); -1 for none. */
    private int dimFrom = -1;
    /** Search results from several sources: each card names its source in the logo band. */
    private boolean showSources;
    /** Where UP from the top row goes, or null for the framework's focus search. */
    private View above;
    /** The focused card, or the one focus returns to. */
    private int index;
    /** The grid row at the top of the screen. */
    private int firstRow;
    /** Rows that fit on screen whole. */
    private int visibleRows = 1;

    ChannelGrid(Context context, Consumer<Channel> onClick, Consumer<Channel> onLongClick) {
        super(context);
        this.onClick = onClick;
        this.onLongClick = onLongClick;
        theme = Theme.current(context);
        motion = !Prefs.reducedMotion(context);
        logos = Prefs.showChannelLogos(context);
        listed = FavouriteLists.listed(context);
        DisplayMetrics metrics = context.getResources().getDisplayMetrics();
        dp = metrics.density;
        int side = px(SIDE_DP);
        int gap = px(GAP_DP);
        cardWidth = (metrics.widthPixels - 2 * side - (COLUMNS - 1) * gap) / COLUMNS;
        cardHeight = px(LOGO_HEIGHT_DP + LABEL_HEIGHT_DP);
        pitch = cardHeight + gap;
        topRoom = px(RING_ROOM_DP);
        cardColors = new int[]{Theme.blend(theme.surface, theme.text, 0.05f), theme.surface};
        logoFill = theme.logoBand;

        setPadding(side, 0, side, 0);
        setClipToPadding(false);
        setClipChildren(false); // the parent clips to the grid; rings may cross row edges
        content = new FrameLayout(context);
        content.setClipChildren(false);
        addView(content, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        rows = new Row[Math.max(4, metrics.heightPixels / pitch + 3)];
        for (int i = 0; i < rows.length; i++) {
            rows[i] = new Row(context, gap);
            content.addView(rows[i].view);
        }
    }

    /** Shows these channels with focus at the one at index, scrolled into view. Ends move mode. */
    void setChannels(List<Channel> channels, int index) {
        boolean focused = hasFocus();
        beforeMove = null;
        this.channels = channels;
        this.index = Math.max(0, Math.min(index, channels.size() - 1));
        firstRow = Math.max(0, this.index / COLUMNS - 1);
        for (Row row : rows) {
            row.bound = UNBOUND;
        }
        content.animate().cancel();
        content.setTranslationY(0);
        placeRows();
        if (focused) {
            focusCurrent();
        }
    }

    /** The channels shown, in order. */
    List<Channel> channels() {
        return channels;
    }

    /** The focused channel, or the one focus returns to; null when empty. */
    Channel current() {
        return channels.isEmpty() ? null : channels.get(index);
    }

    boolean focusCurrent() {
        Card card = card(index);
        return card != null && card.view.requestFocus();
    }

    /** Redraws the stars after the user's lists change. */
    void refreshFavourites() {
        listed = FavouriteLists.listed(getContext());
        for (Row row : rows) {
            for (Card card : row.cards) {
                card.star.setVisibility(card.channel != null && isFavourite(card.channel) ? VISIBLE : GONE);
            }
        }
    }

    /** Tags each card with its source, from the next setChannels on. */
    void setShowSources(boolean show) {
        if (show == showSources) {
            return;
        }
        showSources = show;
        for (Row row : rows) {
            for (Card card : row.cards) {
                card.channel = null; // rebinds even the same channel
            }
        }
    }

    void setAbove(View view) {
        above = view;
    }

    private boolean isFavourite(Channel channel) {
        return listed.contains(FavouriteLists.item(channel));
    }

    /** Puts the card at index current, scrolled into view; focus follows if the grid has it. */
    void jump(int target) {
        if (channels.isEmpty() || target < 0 || target >= channels.size()) {
            return;
        }
        if (hasFocus()) {
            moveTo(target);
            return;
        }
        index = target;
        scrollTo(target);
        refreshMark();
    }

    /** Rings the current card while focus is elsewhere (the search field), as the match the field found. */
    void setMarked(boolean on) {
        marked = on;
        refreshMark();
    }

    /** Dims the cards from index from on, until they have focus; -1 shows every card at full strength. */
    void setDimmedFrom(int from) {
        if (from == dimFrom) {
            return;
        }
        dimFrom = from;
        for (Row row : rows) {
            for (Card card : row.cards) {
                dim(card);
            }
        }
    }

    private void dim(Card card) {
        boolean dimmed = dimFrom >= 0 && card.at >= dimFrom && !card.view.hasFocus();
        card.view.setAlpha(dimmed ? DIM_ALPHA : 1f);
    }

    private void refreshMark() {
        boolean show = marked && !hasFocus();
        for (Row row : rows) {
            for (int c = 0; c < COLUMNS; c++) {
                row.cards[c].view.setPreviewFocus(show && row.bound != UNBOUND && row.bound * COLUMNS + c == index);
            }
        }
    }

    /** Lifts the focused card: the D-pad now moves it through the list. */
    void startMove() {
        if (channels.isEmpty() || beforeMove != null) {
            return;
        }
        beforeMove = channels;
        indexBeforeMove = index;
        channels = new ArrayList<>(channels);
        lift(card(index), true);
    }

    boolean moving() {
        return beforeMove != null;
    }

    /** Puts the card down: the new order when saving, else null and everything as it was. */
    List<Channel> endMove(boolean save) {
        if (beforeMove == null) {
            return null;
        }
        lift(card(index), false);
        if (save) {
            beforeMove = null;
            return channels;
        }
        setChannels(beforeMove, indexBeforeMove);
        return null;
    }

    private void lift(Card card, boolean up) {
        if (card != null) {
            card.view.setTranslationY(up ? -px(10) : 0);
        }
    }

    /** Carries the lifted card to target; the cards between shift one place towards where it was. */
    private void carry(int target) {
        target = Math.max(0, Math.min(channels.size() - 1, target));
        if (target == index) {
            return;
        }
        int from = index;
        channels.add(target, channels.remove(from));
        for (Row row : rows) {
            if (row.bound != UNBOUND && row.bound >= Math.min(from, target) / COLUMNS
                    && row.bound <= Math.max(from, target) / COLUMNS) {
                bind(row, row.bound);
            }
        }
        lift(card(from), false);
        moveTo(target);
        lift(card(target), true);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (!hasFocus() || event.getAction() != KeyEvent.ACTION_DOWN || channels.isEmpty()) {
            return super.dispatchKeyEvent(event);
        }
        int column = index % COLUMNS;
        int lastRow = (channels.size() - 1) / COLUMNS;
        int size = channels.size();
        if (moving()) {
            switch (event.getKeyCode()) {
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    carry(index - 1);
                    return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    carry(index + 1);
                    return true;
                case KeyEvent.KEYCODE_DPAD_UP:
                    carry(index - COLUMNS);
                    return true;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    carry(index + COLUMNS);
                    return true;
                default:
                    return super.dispatchKeyEvent(event);
            }
        }
        switch (event.getKeyCode()) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
                moveTo(Math.floorMod(index - 1, size));
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                moveTo((index + 1) % size);
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
                if (index < COLUMNS) {
                    if (above != null && above.isShown() && above.requestFocus()) {
                        return true;
                    }
                    return super.dispatchKeyEvent(event); // unhandled: focus search leaves the grid
                }
                moveTo(index - COLUMNS);
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                // Into a short last row, the nearest card is its last one; from the last row, the top row.
                moveTo(index / COLUMNS < lastRow ? Math.min(index + COLUMNS, size - 1) : Math.min(column, size - 1));
                return true;
            default:
                return super.dispatchKeyEvent(event);
        }
    }

    @Override
    public void addFocusables(ArrayList<View> views, int direction, int focusableMode) {
        Card card = card(index);
        if (card != null) {
            card.view.addFocusables(views, direction, focusableMode);
        }
    }

    @Override
    protected boolean onRequestFocusInDescendants(int direction, Rect previouslyFocusedRect) {
        Card card = card(index);
        return card != null && card.view.requestFocus(direction, previouslyFocusedRect);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        int fit = (h - 2 * topRoom - cardHeight) / pitch + 1;
        visibleRows = Math.max(1, Math.min(rows.length - 3, fit));
        // Binding sets text and visibility, which would ask for another layout from inside this one.
        post(() -> {
            int row = index / COLUMNS;
            if (row >= firstRow + visibleRows) {
                firstRow = row - visibleRows + 1;
            }
            placeRows();
        });
    }

    private void moveTo(int target) {
        if (target == index) {
            return;
        }
        index = target;
        scrollTo(target);
        focusCurrent();
    }

    /** Scrolls the fewest rows that bring the card at target on screen. */
    private void scrollTo(int target) {
        int row = target / COLUMNS;
        int shift = row < firstRow ? row - firstRow
                : row >= firstRow + visibleRows ? row - (firstRow + visibleRows - 1) : 0;
        if (shift != 0) {
            firstRow += shift;
            placeRows();
            slide(shift);
        }
    }

    /** Starts the rows where they were before a scroll of shift rows and glides them into place. */
    private void slide(int shift) {
        float from = content.getTranslationY() + shift * pitch;
        content.animate().cancel();
        if (!motion || TileView.keyRepeating) {
            content.setTranslationY(0);
            return;
        }
        content.setTranslationY(Math.max(-pitch, Math.min(pitch, from)));
        content.animate().translationY(0).setDuration(SCROLL_MS).setInterpolator(EASE).start();
    }

    /** Puts grid rows firstRow - 1 to firstRow + visibleRows + 1 on screen, rebinding only new ones. */
    private void placeRows() {
        int from = firstRow - 1;
        int to = firstRow + visibleRows + 1;
        for (Row row : rows) {
            if (row.bound < from || row.bound > to) {
                row.bound = UNBOUND;
            }
        }
        for (int r = from; r <= to; r++) {
            Row row = rowShowing(r);
            if (row == null) {
                row = rowShowing(UNBOUND);
                bind(row, r);
            }
            row.view.setTranslationY(topRoom + (r - firstRow) * pitch);
        }
        for (Row row : rows) {
            if (row.bound == UNBOUND) {
                bind(row, UNBOUND);
            }
        }
        if (marked) {
            refreshMark(); // rows now hold other cards
        }
    }

    private void bind(Row row, int r) {
        row.bound = r;
        boolean shown = r >= 0 && r * COLUMNS < channels.size();
        row.view.setVisibility(shown ? VISIBLE : INVISIBLE);
        for (int c = 0; c < COLUMNS; c++) {
            bind(row.cards[c], shown ? r * COLUMNS + c : -1);
        }
    }

    private void bind(Card card, int i) {
        card.at = i;
        dim(card);
        if (i < 0 || i >= channels.size()) {
            card.view.setVisibility(INVISIBLE);
            if (card.channel != null) {
                card.channel = null;
                LogoCache.into(card.logo, null);
            }
            return;
        }
        Channel channel = channels.get(i);
        card.view.setVisibility(VISIBLE);
        card.star.setVisibility(isFavourite(channel) ? VISIBLE : GONE);
        if (channel == card.channel) {
            return;
        }
        card.channel = channel;
        String source = showSources ? sourceLabel(channel) : null;
        card.source.setText(source);
        card.source.setVisibility(source != null ? VISIBLE : GONE);
        card.logo.setPadding(px(12), px(source != null ? 26 : 8), px(12), px(source != null ? 4 : 8)); // clear of the tag
        card.view.setContentDescription(channel.number + " " + channel.name + (source != null ? ", " + source : ""));
        boolean named = !channel.name.isEmpty();
        card.badge.setText(channel.number);
        card.badge.setVisibility(named ? VISIBLE : GONE);
        card.name.setText(named ? channel.name : "Channel " + channel.number);
        // The caption already shows the number, so a card without a logo wears the name's initials.
        card.placeholder.setText(named ? monogram(channel.name) : channel.number);
        // A hint of the channel's own hue in the logo band reads as a family of related cards
        // without fighting the theme; a missing logo still has some colour to sit on.
        String key = named ? channel.name : channel.number;
        int hue = Color.HSVToColor(new float[]{Math.floorMod(key.hashCode(), 360), 0.42f, 0.72f});
        card.band.setColor(Theme.blend(logoFill, hue, theme.light ? 0.12f : 0.20f));
        String logo = logos && channel.logoUrl != null && !channel.logoUrl.isEmpty() ? channel.logoUrl : null;
        card.placeholder.removeCallbacks(card.showPlaceholder);
        card.placeholder.setVisibility(logo == null ? VISIBLE : INVISIBLE);
        LogoCache.into(card.logo, logo, card.hidePlaceholder);
        if (logo != null && card.logo.getDrawable() == null) {
            // Not in memory: the logo usually lands first and fades in alone, with no monogram flash.
            card.placeholder.postDelayed(card.showPlaceholder, LOGO_WAIT_MS);
        }
    }

    private String sourceLabel(Channel channel) {
        if (channel.iptv == null) {
            return "Airtel TV";
        }
        IptvSource source = IptvStore.source(getContext(), channel.iptv.sourceId);
        return source != null ? source.label() : "IPTV";
    }

    /** Initials of the first two words that aren't HD, TV and the like: "Aurora News HD" is AN. */
    private static String monogram(String name) {
        StringBuilder letters = new StringBuilder();
        int count = 0;
        String first = null;
        for (String word : name.split("[^\\p{L}\\p{M}\\p{N}]+")) { // Tamil vowel signs are marks
            if (word.isEmpty()) {
                continue;
            }
            if (first == null) {
                first = word;
            }
            if (!PLAIN_WORDS.contains(word.toLowerCase(Locale.ROOT))) {
                letters.appendCodePoint(word.codePointAt(0));
                if (++count == 2) {
                    break;
                }
            }
        }
        if (count == 0 && first != null) {
            letters.appendCodePoint(first.codePointAt(0)); // "HD TV" still gets a letter
        }
        return letters.length() > 0 ? letters.toString().toUpperCase(Locale.ROOT) : name;
    }

    private Row rowShowing(int r) {
        for (Row row : rows) {
            if (row.bound == r) {
                return row;
            }
        }
        return null;
    }

    private Card card(int i) {
        Row row = channels.isEmpty() ? null : rowShowing(i / COLUMNS);
        return row != null ? row.cards[i % COLUMNS] : null;
    }

    private int px(int dps) {
        return Math.round(dps * dp);
    }

    private final class Row {

        final LinearLayout view;
        final Card[] cards = new Card[COLUMNS];
        int bound = UNBOUND;

        Row(Context context, int gap) {
            view = new LinearLayout(context);
            view.setClipChildren(false);
            view.setVisibility(INVISIBLE);
            for (int c = 0; c < COLUMNS; c++) {
                cards[c] = new Card(context, this);
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(cardWidth, cardHeight);
                params.leftMargin = c == 0 ? 0 : gap;
                view.addView(cards[c].view, params);
            }
            view.setLayoutParams(new LayoutParams(WRAP, cardHeight));
        }
    }

    /** A TileView, for Home's focus ring: the logo on a tinted band, number pill and name under it. */
    private final class Card {

        final TileView view;
        final GradientDrawable band;
        final ImageView logo;
        /** The name's initials (the number without a name) for a card with no logo, or one that's late. */
        final TextView placeholder;
        final TextView star;
        /** The channel's source, top left, in search results from several sources. */
        final TextView source;
        final TextView badge;
        final TextView name;
        final Runnable hidePlaceholder;
        final Runnable showPlaceholder;
        Channel channel;
        /** The card's index in channels, or -1 when it shows none. */
        int at = -1;

        Card(Context context, Row row) {
            view = new TileView(context, theme, cardColors, "Channel", "", "");
            view.setVisibility(INVISIBLE);
            view.setOnClickListener(v -> {
                if (channel != null) {
                    onClick.accept(channel);
                }
            });
            view.setOnLongClickListener(v -> {
                if (channel != null) {
                    onLongClick.accept(channel);
                }
                return true;
            });
            // A pixel of Z on the row keeps the focused card's ring and glow above the next row.
            view.setOnFocusChangeListener((v, hasFocus) -> {
                row.view.setTranslationZ(hasFocus ? 1 : 0);
                dim(this);
                if (marked) {
                    // The ring the grid's focus draws replaces the match's, and back; posted, as the
                    // grid still has focus while its card loses it.
                    post(ChannelGrid.this::refreshMark);
                }
            });

            float radius = theme.cornerRadiusDp * dp;
            band = new GradientDrawable();
            band.setColor(logoFill);
            band.setCornerRadii(new float[]{radius, radius, radius, radius, 0, 0, 0, 0});
            logo = new ImageView(context);
            logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
            logo.setPadding(px(12), px(8), px(12), px(8));
            logo.setBackground(band);
            view.setArt(logo);
            view.addView(logo, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(LOGO_HEIGHT_DP), Gravity.TOP));

            placeholder = text(26, theme.text, BOLD); // textSecondary fell under 3:1 on the hued band
            placeholder.setGravity(Gravity.CENTER);
            placeholder.setPadding(px(12), 0, px(12), 0);
            view.addView(placeholder, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(LOGO_HEIGHT_DP),
                    Gravity.TOP));
            // INVISIBLE rather than GONE: showing or hiding it then needs no layout pass.
            showPlaceholder = () -> placeholder.setVisibility(VISIBLE);
            hidePlaceholder = () -> {
                placeholder.removeCallbacks(showPlaceholder);
                placeholder.setVisibility(INVISIBLE);
            };

            GradientDrawable dot = new GradientDrawable();
            dot.setShape(GradientDrawable.OVAL);
            dot.setColor(theme.accent);
            dot.setStroke(px(2), theme.surface);
            star = text(12, theme.onAccent, BOLD);
            star.setText("★");
            star.setGravity(Gravity.CENTER);
            star.setBackground(dot);
            star.setVisibility(GONE);
            LayoutParams starParams = new LayoutParams(px(22), px(22), Gravity.TOP | Gravity.END);
            starParams.setMargins(0, px(6), px(6), 0);
            view.addView(star, starParams);

            source = text(12, theme.text, MEDIUM);
            source.setPadding(px(6), px(2), px(6), px(2));
            source.setBackground(roundedFill(Theme.blend(theme.surface, theme.text, 0.10f)));
            source.setMaxWidth(cardWidth - px(40)); // clear of the star
            source.setVisibility(GONE);
            LayoutParams sourceParams = new LayoutParams(WRAP, WRAP, Gravity.TOP | Gravity.START);
            sourceParams.setMargins(px(6), px(6), 0, 0);
            view.addView(source, sourceParams);

            LinearLayout caption = new LinearLayout(context);
            caption.setOrientation(LinearLayout.HORIZONTAL);
            caption.setGravity(Gravity.CENTER_VERTICAL);
            caption.setPadding(px(10), 0, px(10), 0);
            badge = text(12, theme.text, BOLD);
            badge.setGravity(Gravity.CENTER);
            badge.setFontFeatureSettings("tnum");
            badge.setPadding(px(6), px(2), px(6), px(2));
            GradientDrawable badgeFill = new GradientDrawable();
            badgeFill.setColor(theme.accentSoft);
            badgeFill.setCornerRadius(px(Math.min(theme.cornerRadiusDp, 5)));
            badgeFill.setStroke(px(1), Theme.blend(theme.accent, theme.surface, 0.35f));
            badge.setBackground(badgeFill);
            caption.addView(badge, new LinearLayout.LayoutParams(WRAP, WRAP));
            name = text(14, theme.text, MEDIUM);
            LinearLayout.LayoutParams nameParams = new LinearLayout.LayoutParams(0, WRAP, 1);
            nameParams.leftMargin = px(7);
            caption.addView(name, nameParams);
            view.addView(caption, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(LABEL_HEIGHT_DP),
                    Gravity.BOTTOM));
        }

        private GradientDrawable roundedFill(int colour) {
            GradientDrawable fill = new GradientDrawable();
            fill.setColor(colour);
            fill.setCornerRadius(px(Math.min(theme.cornerRadiusDp, 5)));
            return fill;
        }

        private TextView text(int sizeSp, int colour, Typeface typeface) {
            TextView text = new TextView(getContext());
            text.setTextSize(sizeSp);
            text.setTextColor(colour);
            text.setTypeface(typeface);
            text.setSingleLine(true);
            text.setEllipsize(android.text.TextUtils.TruncateAt.END);
            text.setIncludeFontPadding(false);
            text.setFontFeatureSettings("tnum");
            return text;
        }
    }
}
