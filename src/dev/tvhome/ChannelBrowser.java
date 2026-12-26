package dev.tvhome;

import android.app.Activity;
import android.app.Dialog;
import android.content.ComponentCallbacks2;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * Full-screen browser of every channel, by genre, with logos.
 *
 * A row of tabs sits over a grid of channel cards (ChannelGrid): Favourites and Recent first,
 * then All and each genre. On the tabs, LEFT/RIGHT switch tab and DOWN enters the grid. In the
 * grid, OK tunes and closes, and holding OK adds or removes a favourite. Digits list the channels
 * whose number starts with them, and BACK then returns to the tab with that channel still focused;
 * BACK again closes.
 */
final class ChannelBrowser {

    static final String FAVOURITES = "Favourites";
    private static final String RECENT = "Recent";
    private static final String SEARCH = "Search";
    private static final int MAX_DIGITS = 4;
    /** Digits typed after this pause start a new number. */
    private static final long DIGIT_PAUSE_MS = 2000;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final Typeface LIGHT = Typeface.create("sans-serif-light", Typeface.NORMAL);
    private static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);

    private final Activity activity;
    private final Runnable onChanged;
    private final Theme theme;
    private final float dp;
    private final int side;
    private final boolean motion;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable endNumber = this::endNumber;
    private final StringBuilder digits = new StringBuilder();
    /** Channel genres from ChannelStore: "All" first, then the genres. */
    private final List<String> genres;
    /** Every tab in strip order: Favourites, Recent, then genres. */
    private final List<String> labels;
    private final Dialog dialog;
    private final View root;
    private final View scrim;
    private final TextView subtitle;
    private final LinearLayout hints;
    private final TextView entry;
    private final FrameLayout tabs;
    private final HorizontalScrollView tabScroller;
    private final LinearLayout chips;
    private final FrameLayout gridFrame;
    private final ChannelGrid grid;
    private final ChannelSearch search;
    private final TextView empty;

    private int genre;
    /** The number prefix being listed, or null for the selected genre. */
    private String filter;
    private boolean changed;
    private Toast toast;

    private static ChannelBrowser openBrowser;

    static void show(Activity activity, Runnable onChanged) {
        show(activity, null, onChanged);
    }

    /** Opens on initialTab ("Favourites", "All", "Search"...), or All when null. */
    static void show(Activity activity, String initialTab, Runnable onChanged) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        new ChannelBrowser(activity, initialTab, onChanged).open();
    }

    /** Closes the browser if it is showing (the Home key calls this). */
    static void dismissOpen() {
        ChannelBrowser browser = openBrowser;
        if (browser != null) {
            browser.dialog.dismiss();
        }
    }

    private ChannelBrowser(Activity activity, String initialTab, Runnable onChanged) {
        this.activity = activity;
        this.onChanged = onChanged;
        theme = Theme.current(activity);
        dp = activity.getResources().getDisplayMetrics().density;
        side = px(48);
        motion = !Prefs.reducedMotion(activity);
        genres = ChannelStore.genres(activity);
        labels = new ArrayList<>(genres.size() + 3);
        labels.add(SEARCH);
        labels.add(FAVOURITES);
        labels.add(RECENT);
        labels.addAll(genres);

        subtitle = text("", 15, theme.textSecondary, MEDIUM);
        hints = new LinearLayout(activity);
        hints.setGravity(Gravity.CENTER_VERTICAL);
        fillHints(hints, "OK", "Watch", "Hold OK", "Favourite", "0–9", "Channel number");
        entry = text("", 34, theme.text, LIGHT);
        LinearLayout column = new LinearLayout(activity);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(0, px(24), 0, 0);
        column.addView(header());
        tabs = new FrameLayout(activity);
        tabScroller = new HorizontalScrollView(activity);
        chips = new LinearLayout(activity);
        buildTabs();
        LinearLayout.LayoutParams tabParams = new LinearLayout.LayoutParams(MATCH, px(48));
        tabParams.topMargin = px(10);
        column.addView(tabs, tabParams);

        FrameLayout body = new FrameLayout(activity);
        gridFrame = new FrameLayout(activity); // clips the grid's rows to its own area
        grid = new ChannelGrid(activity, this::tune, this::toggleFavourite);
        gridFrame.addView(grid, new FrameLayout.LayoutParams(MATCH, MATCH));
        empty = text("", 16, theme.textSecondary, MEDIUM);
        empty.setSingleLine(false);
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(side, 0, side, px(48));
        empty.setVisibility(View.GONE);
        gridFrame.addView(empty, new FrameLayout.LayoutParams(MATCH, MATCH));
        body.addView(gridFrame, new FrameLayout.LayoutParams(MATCH, MATCH));
        search = new ChannelSearch(activity, theme, this::tune, this::toggleFavourite, this::focusTabs,
                subtitle::setText);
        search.root.setVisibility(View.GONE);
        body.addView(search.root, new FrameLayout.LayoutParams(MATCH, MATCH));
        LinearLayout.LayoutParams bodyParams = new LinearLayout.LayoutParams(MATCH, 0, 1);
        bodyParams.topMargin = px(4);
        column.addView(body, bodyParams);

        FrameLayout frame = new FrameLayout(activity);
        frame.addView(column);
        // Rows fade out under a static scrim at the bottom edge, as on Home.
        scrim = new View(activity);
        scrim.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{theme.backgroundBottom & 0xFFFFFF, theme.backgroundBottom}));
        frame.addView(scrim, new FrameLayout.LayoutParams(MATCH, px(56), Gravity.BOTTOM));
        root = frame;

        dialog = new Dialog(activity, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen);
        dialog.setContentView(root);
        Window window = dialog.getWindow();
        window.setBackgroundDrawable(Wallpaper.background(activity, theme));
        // Keep the query field and results above the system keyboard while it is open.
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        window.setWindowAnimations(0); // fades in itself, unless motion is reduced
        dialog.setOnKeyListener((d, keyCode, event) -> onKey(keyCode, event));
        dialog.setOnDismissListener(d -> {
            if (openBrowser == this) {
                openBrowser = null;
            }
            handler.removeCallbacks(endNumber);
            TileView.keyRepeating = false;
            if (changed && !activity.isDestroyed()) {
                onChanged.run();
            }
        });
        int start = initialTab != null ? labels.indexOf(initialTab) : -1;
        if (start < 0) {
            int all = labels.indexOf(ChannelStore.ALL);
            start = all >= 0 ? all : 0;
        }
        showGenre(start, null);
        openBrowser = this;
    }

    private void open() {
        dialog.show();
        if (isSearch()) {
            search.focusInitial();
        } else if (!grid.focusCurrent()) {
            tabs.requestFocus();
        }
        if (motion) {
            root.setAlpha(0f);
            root.animate().alpha(1f).setDuration(150).start();
        }
    }

    private boolean isSearch() {
        return SEARCH.equals(labels.get(genre));
    }

    private void focusTabs() {
        tabs.requestFocus();
    }

    // --- Keys ------------------------------------------------------------------------------------

    /** Sees every key before the focused view does. */
    private boolean onKey(int keyCode, KeyEvent event) {
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        TileView.keyRepeating = down && event.getRepeatCount() > 0;
        if (isSearch()) {
            // Letters and digits go straight to the EditText and the system TV keyboard.
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                if (down) {
                    if (search.hasQuery()) {
                        search.clearQuery();
                    } else {
                        dialog.dismiss();
                    }
                }
                return true;
            }
            return false;
        }
        int digit = digitOf(keyCode);
        if (digit >= 0) {
            if (down) {
                typeDigit(digit);
            }
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_DEL) {
            if (event.getAction() == KeyEvent.ACTION_UP) {
                if (filter != null) {
                    clearFilter();
                } else if (keyCode == KeyEvent.KEYCODE_BACK) {
                    dialog.dismiss();
                }
            }
            return true;
        }
        return false;
    }

    private void typeDigit(int digit) {
        if (digits.length() == MAX_DIGITS) {
            digits.setLength(0);
        }
        digits.append(digit);
        handler.removeCallbacks(endNumber);
        handler.postDelayed(endNumber, DIGIT_PAUSE_MS);
        filter = digits.toString();
        List<Channel> matches = ChannelStore.startingWith(activity, filter);
        showChannels(matches, 0);
        showEntry();
        styleChips();
        if (!grid.focusCurrent()) {
            tabs.requestFocus();
        }
    }

    /** The number is complete: the next digit starts another. The list stays. */
    private void endNumber() {
        digits.setLength(0);
        showEntry();
    }

    /** Back to the selected tab, at the channel that was focused in the number list. */
    private void clearFilter() {
        Channel focused = grid.current();
        handler.removeCallbacks(endNumber);
        digits.setLength(0);
        filter = null;
        showGenre(genre, focused);
        showEntry();
        if (!grid.focusCurrent()) {
            tabs.requestFocus();
        }
    }

    private static int digitOf(int keyCode) {
        if (keyCode >= KeyEvent.KEYCODE_0 && keyCode <= KeyEvent.KEYCODE_9) {
            return keyCode - KeyEvent.KEYCODE_0;
        }
        if (keyCode >= KeyEvent.KEYCODE_NUMPAD_0 && keyCode <= KeyEvent.KEYCODE_NUMPAD_9) {
            return keyCode - KeyEvent.KEYCODE_NUMPAD_0;
        }
        return -1;
    }

    // --- Channels --------------------------------------------------------------------------------

    /** The tab's channels: favourites in user order, recent newest first, or the genre. */
    private List<Channel> tabChannels(String label) {
        if (FAVOURITES.equals(label)) {
            return FavouriteChannels.channels(activity);
        }
        if (RECENT.equals(label)) {
            List<Channel> channels = new ArrayList<>();
            for (String number : Prefs.recentChannels(activity)) {
                if (number == null || number.isEmpty()) {
                    continue;
                }
                Channel channel = ChannelStore.find(activity, number);
                channels.add(channel != null ? channel : new Channel(number, "", "", null));
            }
            return channels;
        }
        return ChannelStore.inGenre(activity, label);
    }

    /** Shows a tab's channels, focused at one of them if it's listed, else the first. */
    private void showGenre(int index, Channel focus) {
        genre = index;
        String label = labels.get(index);
        if (SEARCH.equals(label)) {
            gridFrame.setVisibility(View.GONE);
            scrim.setVisibility(View.VISIBLE);
            search.root.setVisibility(View.VISIBLE);
            search.activate();
            subtitle.setText(search.subtitle());
            styleChips();
            scrollToChip();
            showEntry();
            return;
        }
        search.deactivate();
        search.root.setVisibility(View.GONE);
        scrim.setVisibility(View.VISIBLE);
        gridFrame.setVisibility(View.VISIBLE);
        List<Channel> channels = tabChannels(label);
        showChannels(channels, focus != null ? Math.max(0, indexOfChannel(channels, focus)) : 0);
        styleChips();
        scrollToChip();
        showEntry();
    }

    /** The channel with the same number in the list, or -1. */
    private static int indexOfChannel(List<Channel> channels, Channel channel) {
        for (int i = 0; i < channels.size(); i++) {
            if (channels.get(i).number.equals(channel.number)) {
                return i;
            }
        }
        return -1;
    }

    private void showChannels(List<Channel> channels, int focus) {
        grid.setChannels(channels, focus);
        int count = channels.size();
        String label = labels.get(genre);
        String name = filter != null ? "Numbers starting " + filter : label;
        subtitle.setText(name + "  ·  " + count + (count == 1 ? " channel" : " channels"));
        empty.setVisibility(channels.isEmpty() ? View.VISIBLE : View.GONE);
        if (filter != null) {
            empty.setText("No channel number starts with " + filter);
        } else if (FAVOURITES.equals(label)) {
            empty.setText("No favourite channels yet. Hold OK on any channel to add one.");
        } else if (RECENT.equals(label)) {
            empty.setText("No recently watched channels yet. Watch a channel from Home and it shows up here.");
        } else {
            empty.setText("No channels yet. Airtel lists them once Live TV has run, and TV Home needs"
                    + " permission to read TV listings.");
        }
    }

    private void tune(Channel channel) {
        dialog.dismiss();
        AirtelTv.tune(activity, channel.number);
    }

    private void toggleFavourite(Channel channel) {
        boolean searching = isSearch();
        boolean favouritesTab = !searching && filter == null && FAVOURITES.equals(labels.get(genre));
        // In the Favourites tab the toggled channel leaves the list: keep the same row position.
        int index = 0;
        if (favouritesTab) {
            List<Channel> before = tabChannels(FAVOURITES);
            index = Math.max(0, indexOfChannel(before, channel));
        }
        FavouriteChannels.toggle(activity, channel.number);
        changed = true;
        boolean added = FavouriteChannels.contains(activity, channel.number);
        if (searching) {
            search.refresh();
            grid.refreshFavourites();
            favouriteToast(channel, added);
            return;
        }
        if (favouritesTab) {
            List<Channel> after = tabChannels(FAVOURITES);
            showChannels(after, Math.max(0, Math.min(index, after.size() - 1)));
            grid.refreshFavourites();
            if (after.isEmpty()) {
                tabs.requestFocus();
            } else {
                grid.focusCurrent();
            }
            styleChips();
        } else {
            grid.refreshFavourites();
        }
        favouriteToast(channel, added);
    }

    private void favouriteToast(Channel channel, boolean added) {
        String name = channel.name.isEmpty() ? "Channel " + channel.number : channel.name;
        if (toast != null) {
            toast.cancel();
        }
        toast = Toast.makeText(activity, added
                ? "★  Added " + name + " to favourites" : "Removed " + name + " from favourites",
                Toast.LENGTH_SHORT);
        toast.show();
    }

    // --- Views -----------------------------------------------------------------------------------

    /** "Channels" and the list's name and size on the left; key hints, or the typed number, right. */
    private View header() {
        LinearLayout header = new LinearLayout(activity);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(side, 0, side, 0);

        LinearLayout titles = new LinearLayout(activity);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.addView(text("Channels", 28, theme.text, MEDIUM));
        subtitle.setPadding(0, px(2), 0, 0);
        titles.addView(subtitle);
        header.addView(titles, new LinearLayout.LayoutParams(0, WRAP, 1));

        header.addView(hints);
        entry.setFontFeatureSettings("tnum");
        entry.setVisibility(View.GONE);
        header.addView(entry);
        return header;
    }

    /**
     * Remote-key legends: each key wears a small keycap pill, its action sits beside it in the
     * secondary text colour. Pairs of key and action.
     */
    private void fillHints(LinearLayout row, String... pairs) {
        row.removeAllViews();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            LinearLayout item = new LinearLayout(activity);
            item.setGravity(Gravity.CENTER_VERTICAL);
            TextView key = text(pairs[i], 12, theme.text, MEDIUM);
            key.setAllCaps(true);
            key.setLetterSpacing(0.06f);
            key.setGravity(Gravity.CENTER);
            key.setPadding(px(7), px(3), px(7), px(3));
            GradientDrawable cap = new GradientDrawable();
            cap.setColor(theme.mutedFill);
            cap.setCornerRadius(px(Math.min(theme.cornerRadiusDp, 6)));
            cap.setStroke(px(1), theme.outline);
            key.setBackground(cap);
            item.addView(key, new LinearLayout.LayoutParams(WRAP, WRAP));
            TextView action = text(pairs[i + 1], 14, theme.textSecondary, Typeface.DEFAULT);
            LinearLayout.LayoutParams actionParams = new LinearLayout.LayoutParams(WRAP, WRAP);
            actionParams.leftMargin = px(6);
            item.addView(action, actionParams);
            LinearLayout.LayoutParams itemParams = new LinearLayout.LayoutParams(WRAP, WRAP);
            if (i > 0) {
                itemParams.leftMargin = px(14);
            }
            row.addView(item, itemParams);
        }
    }

    /** "CH 75_" as on Home: small accent "CH", the digits, a faint slot while more may follow. */
    private void showEntry() {
        boolean searching = isSearch();
        hints.setVisibility(searching || filter == null ? View.VISIBLE : View.GONE);
        entry.setVisibility(!searching && filter != null ? View.VISIBLE : View.GONE);
        if (searching) {
            // The pill already says what to type; the legends stay on the card actions.
            fillHints(hints, "OK", "Watch", "Hold OK", "Favourite");
            return;
        }
        fillHints(hints, "OK", "Watch", "Hold OK", "Favourite", "0–9", "Channel number");
        if (filter == null) {
            return;
        }
        SpannableStringBuilder typed = new SpannableStringBuilder("CH ");
        typed.setSpan(new RelativeSizeSpan(0.4f), 0, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        typed.setSpan(new ForegroundColorSpan(theme.accentText), 0, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        typed.append(filter);
        if (digits.length() > 0 && digits.length() < MAX_DIGITS) {
            typed.append("_", new ForegroundColorSpan(Theme.blend(theme.textSecondary, theme.surface, 0.5f)),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        entry.setText(typed);
    }

    /**
     * One focusable strip of genre chips: LEFT/RIGHT move the selection rather than focus, so UP
     * from the grid always lands on the selected genre instead of whichever chip is nearest.
     */
    private void buildTabs() {
        tabs.setFocusable(true);
        tabs.setDefaultFocusHighlightEnabled(false);
        tabs.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        tabs.setOnFocusChangeListener((v, hasFocus) -> styleChips());
        tabs.setOnKeyListener((v, keyCode, event) -> {
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (event.getAction() == KeyEvent.ACTION_DOWN) {
                    if (isSearch()) {
                        search.focusInitial();
                    } else {
                        grid.focusCurrent();
                    }
                }
                return true;
            }
            int step = keyCode == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : 0;
            if (step == 0) {
                return false;
            }
            int next = Math.max(0, Math.min(labels.size() - 1, genre + step));
            if (event.getAction() == KeyEvent.ACTION_DOWN && (next != genre || filter != null)) {
                filter = null;
                digits.setLength(0);
                showEntry();
                showGenre(next, null);
            }
            return true;
        });

        tabScroller.setHorizontalScrollBarEnabled(false);
        tabScroller.setOverScrollMode(View.OVER_SCROLL_NEVER);
        tabScroller.setSmoothScrollingEnabled(motion);
        tabScroller.setFocusable(false);
        tabScroller.setPadding(side, 0, side, 0);
        tabScroller.setClipToPadding(false); // chips run to the screen edge
        tabScroller.setClipChildren(false); // room for the focused chip's zoom
        chips.setClipChildren(false);
        chips.setGravity(Gravity.CENTER_VERTICAL);
        for (String name : labels) {
            TextView chip = text(name, 16, theme.textSecondary, MEDIUM);
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(px(16), 0, px(16), 0);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(WRAP, px(36));
            params.rightMargin = px(8);
            chips.addView(chip, params);
        }
        tabScroller.addView(chips, new FrameLayout.LayoutParams(WRAP, MATCH));
        tabs.addView(tabScroller, new FrameLayout.LayoutParams(MATCH, MATCH));
    }

    /**
     * The selected tab gets a soft fill, or the accent and a small zoom while the tabs have
     * focus. It stays selected while a number is listed, so UP from the results lands on it.
     */
    private void styleChips() {
        boolean focused = tabs.isFocused();
        tabs.setContentDescription("Channel tabs, " + labels.get(genre) + " selected");
        int radius = Math.min(theme.cornerRadiusDp, 18);
        for (int i = 0; i < chips.getChildCount(); i++) {
            TextView chip = (TextView) chips.getChildAt(i);
            boolean selected = i == genre;
            int fill = focused ? theme.accent : Theme.blend(theme.surface, theme.text, 0.10f);
            chip.setBackground(selected ? rounded(fill, radius) : null);
            chip.setTextColor(!selected ? theme.textSecondary : focused ? theme.readableOn(theme.accent) : theme.text);
            float scale = selected && focused && motion ? 1.05f : 1f;
            if (chip.getScaleX() != scale) {
                chip.animate().scaleX(scale).scaleY(scale).setDuration(150).start();
            }
        }
    }

    /** Scrolls the strip so the selected chip shows whole, clear of the side margin. */
    private void scrollToChip() {
        View chip = chips.getChildAt(genre);
        if (chip == null || tabScroller.getWidth() == 0) {
            return;
        }
        int left = chips.getLeft() + chip.getLeft() - side;
        int right = chips.getLeft() + chip.getRight() + side - tabScroller.getWidth();
        int x = tabScroller.getScrollX();
        int target = left < x ? left : right > x ? right : x;
        if (target == x) {
            return;
        }
        if (motion) {
            tabScroller.smoothScrollTo(target, 0);
        } else {
            tabScroller.scrollTo(target, 0);
        }
    }

    private TextView text(String text, int sizeSp, int colour, Typeface typeface) {
        TextView view = new TextView(activity);
        view.setText(text);
        view.setTextSize(sizeSp);
        view.setTextColor(colour);
        view.setTypeface(typeface);
        view.setSingleLine(true);
        return view;
    }

    private GradientDrawable rounded(int colour, int radiusDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(colour);
        drawable.setCornerRadius(px(radiusDp));
        return drawable;
    }

    private int px(int dps) {
        return Math.round(dps * dp);
    }
}
