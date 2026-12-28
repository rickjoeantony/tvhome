package dev.tvhome;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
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
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.IntConsumer;

/**
 * Full-screen browser of every channel, by genre, with logos.
 *
 * A row of tabs sits over a grid of channel cards (ChannelGrid): Favourites and Recent first,
 * then All and each genre. On the tabs, LEFT/RIGHT switch tab and DOWN enters the grid. In the
 * grid, OK tunes and closes, and holding OK adds or removes a favourite. Digits list the channels
 * whose number starts with them, and BACK then returns to the tab with that channel still focused;
 * BACK again closes.
 *
 * With IPTV sources set up, the title names the source shown ("Airtel TV ▾"): OK on it, or Menu
 * anywhere, picks another. An IPTV source's tabs are its favourites, recent channels, All and its
 * groups in playlist order (the first MAX_GROUP_CHIPS as chips, the rest behind More groups). OK
 * plays an IPTV channel and leaves the browser open behind the player.
 */
final class ChannelBrowser {

    static final String FAVOURITES = "Favourites";
    private static final String RECENT = "Recent";
    private static final String SEARCH = "Search";
    private static final int MAX_DIGITS = 4;
    /** Digits typed after this pause start a new number. */
    private static final long DIGIT_PAUSE_MS = 2000;
    /** Group chips before More groups; a playlist can have hundreds of groups. */
    private static final int MAX_GROUP_CHIPS = 24;
    /** In SharedPreferences "channels" with the favourites: the IPTV source last shown, "" for Airtel. */
    private static final String KEY_SOURCE = "browser_source";
    private static final int TAB_SEARCH = 0, TAB_FAVOURITES = 1, TAB_RECENT = 2, TAB_ALL = 3, TAB_LIST = 4,
            TAB_MORE = 5;
    private static final int MENU_WIDTH_DP = 480;
    private static final int MENU_ROW_DP = 50;
    private static final int MENU_TALL_ROW_DP = 64;
    /** Menu rows visible before the list scrolls; keeps the card within a 540 dp tall screen. */
    private static final int MENU_VISIBLE_ROWS = 6;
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
    private final Runnable iptvChanged = this::iptvChanged;
    /** IptvStore may call this on any thread; changes are shown together a moment later. */
    private final Runnable iptvListener = () -> {
        handler.removeCallbacks(iptvChanged);
        handler.postDelayed(iptvChanged, 250);
    };
    private final StringBuilder digits = new StringBuilder();
    /** Every tab in strip order: Search, Favourites, Recent, then All and genres or groups. */
    private final List<Tab> strip = new ArrayList<>();
    private final Dialog dialog;
    private final View root;
    private final View scrim;
    private final TextView title;
    private final TextView subtitle;
    private final LinearLayout hints;
    private final TextView entry;
    private final FrameLayout tabs;
    private final HorizontalScrollView tabScroller;
    private final LinearLayout chips;
    private final FrameLayout gridFrame;
    private final ChannelGrid grid;
    private final ChannelSearch search;
    private final LinearLayout emptyBox;
    private final TextView empty;
    private final TextView refreshButton;

    /** Enabled IPTV sources; empty hides the source picker. */
    private List<IptvSource> sources;
    /** The IPTV source shown, or null for Airtel's channels. */
    private IptvSource source;
    /** The group the More groups tab shows, or null until one is picked. */
    private String pickedGroup;
    /** The source a Refresh started here is loading, or null. */
    private String refreshingId;
    private int genre;
    /** The number prefix being listed, or null for the selected genre. */
    private String filter;
    private boolean changed;
    private Toast toast;

    private static ChannelBrowser openBrowser;
    private static Dialog openMenu;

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

    /** Closes the browser and its menu if they are showing (the Home key calls this). */
    static void dismissOpen() {
        Dialog menu = openMenu;
        if (menu != null) {
            menu.dismiss();
        }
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
        sources = enabledSources();
        String saved = savedSourceId(activity);
        for (IptvSource candidate : sources) {
            if (candidate.id.equals(saved)) {
                source = candidate;
            }
        }

        title = text("", 28, theme.text, MEDIUM);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setDefaultFocusHighlightEnabled(false);
        title.setBackground(focusBackground());
        title.setOnClickListener(v -> showSourcePicker());
        subtitle = text("", 15, theme.textSecondary, MEDIUM);
        hints = new LinearLayout(activity);
        hints.setGravity(Gravity.CENTER_VERTICAL);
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
        emptyBox = new LinearLayout(activity);
        emptyBox.setOrientation(LinearLayout.VERTICAL);
        emptyBox.setGravity(Gravity.CENTER);
        emptyBox.setPadding(side, 0, side, px(48));
        emptyBox.setVisibility(View.GONE);
        empty = text("", 16, theme.textSecondary, MEDIUM);
        empty.setSingleLine(false);
        empty.setGravity(Gravity.CENTER);
        emptyBox.addView(empty, new LinearLayout.LayoutParams(WRAP, WRAP));
        refreshButton = text("Refresh", 16, theme.text, MEDIUM);
        refreshButton.setGravity(Gravity.CENTER);
        refreshButton.setPadding(px(22), 0, px(22), 0);
        refreshButton.setFocusable(true);
        refreshButton.setClickable(true);
        refreshButton.setDefaultFocusHighlightEnabled(false);
        refreshButton.setBackground(buttonBackground());
        refreshButton.setOnClickListener(v -> refreshSource());
        refreshButton.setVisibility(View.GONE);
        LinearLayout.LayoutParams refreshParams = new LinearLayout.LayoutParams(WRAP, px(44));
        refreshParams.topMargin = px(16);
        emptyBox.addView(refreshButton, refreshParams);
        gridFrame.addView(emptyBox, new FrameLayout.LayoutParams(MATCH, MATCH));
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
        // Back from the player: the Recent tab has a new first channel.
        window.getDecorView().getViewTreeObserver().addOnWindowFocusChangeListener(hasFocus -> {
            if (hasFocus && source != null && filter == null && strip.get(genre).kind == TAB_RECENT) {
                showGenre(genre, grid.current());
            }
        });
        dialog.setOnDismissListener(d -> {
            if (openBrowser == this) {
                openBrowser = null;
            }
            handler.removeCallbacks(endNumber);
            handler.removeCallbacks(iptvChanged);
            IptvStore.removeListener(iptvListener);
            TileView.keyRepeating = false;
            if (changed && !activity.isDestroyed()) {
                onChanged.run();
            }
        });
        showTitle();
        fillStrip();
        int start = initialTab != null ? indexOfName(initialTab) : -1;
        showGenre(start >= 0 ? start : allIndex(), null);
        IptvStore.addListener(iptvListener);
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
        return strip.get(genre).kind == TAB_SEARCH;
    }

    private void focusTabs() {
        tabs.requestFocus();
    }

    // --- Sources ---------------------------------------------------------------------------------

    private List<IptvSource> enabledSources() {
        List<IptvSource> enabled = new ArrayList<>();
        for (IptvSource candidate : IptvStore.sources(activity)) {
            if (!candidate.enabled) {
                continue;
            }
            if (!candidate.isProvider() || IptvStore.providerUsable(activity, candidate)) {
                enabled.add(candidate);
            }
        }
        return enabled;
    }

    private static SharedPreferences browserPrefs(Context context) {
        return context.getApplicationContext().getSharedPreferences("channels", Context.MODE_PRIVATE);
    }

    /** The saved channel source id: "" for Airtel TV, else an IPTV or provider source id. */
    static String savedSourceId(Context context) {
        return Prefs.getString(browserPrefs(context), KEY_SOURCE, "");
    }

    /** Saves the channel source the browser opens on. */
    static void saveSourceId(Context context, String id) {
        browserPrefs(context).edit().putString(KEY_SOURCE, id == null ? "" : id).apply();
    }

    /** The saved source id when it is usable, else "" (Airtel TV). */
    static String defaultSourceId(Context context) {
        String saved = savedSourceId(context);
        if (saved.isEmpty()) {
            return "";
        }
        for (IptvSource candidate : IptvStore.sources(context)) {
            if (candidate.id.equals(saved) && candidate.enabled
                    && (!candidate.isProvider() || IptvStore.providerUsable(context, candidate))) {
                return saved;
            }
        }
        return "";
    }

    /** Display name of a source id: "Airtel TV" for "", or the source's provider brand or label. */
    static String sourceName(Context context, String id) {
        if (id == null || id.isEmpty()) {
            return "Airtel TV";
        }
        IptvSource source = IptvStore.source(context, id);
        if (source == null) {
            return "Airtel TV";
        }
        OttProvider provider = OttProviders.get(source.type);
        return provider != null ? provider.brand() : source.label();
    }

    private String sourceName() {
        if (source == null) {
            return "Airtel TV";
        }
        OttProvider provider = OttProviders.get(source.type);
        return provider != null ? provider.brand() : source.label();
    }

    /** "Channels" without sources; with them the source shown and a ▾ to pick another. */
    private void showTitle() {
        boolean pickable = !sources.isEmpty() || !OttProviders.ALL.isEmpty();
        title.setText(pickable ? sourceName() + "  ▾" : "Channels");
        title.setFocusable(pickable);
        title.setContentDescription(pickable ? "Source " + sourceName() + ", press OK to change" : null);
        showEntry();
    }

    /** Airtel TV, TV providers, IPTV sources, then refreshing the one shown and managing sources. */
    private void showSourcePicker() {
        List<String> sections = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        List<String> details = new ArrayList<>();
        List<Boolean> dims = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        int checked = 0;
        sections.add(null);
        labels.add("Airtel TV");
        int airtel = ChannelStore.all(activity).size();
        details.add(airtel + (airtel == 1 ? " channel" : " channels"));
        dims.add(false);
        actions.add(() -> setSource(null));
        boolean firstProvider = true;
        for (OttProvider p : OttProviders.ALL) {
            sections.add(firstProvider ? "TV providers" : null);
            firstProvider = false;
            IptvSource ps = IptvStore.providerSource(activity, p);
            boolean signedIn = p.ready() && IptvStore.providerUsable(activity, ps);
            if (!p.ready()) {
                labels.add(p.brand());
                details.add("Coming soon");
                dims.add(true);
                actions.add(() -> {
                    dialog.dismiss();
                    SettingsDialog.openTvProvider(activity, onChanged, p.type());
                });
            } else if (signedIn) {
                if (source != null && source.id.equals(p.type())) {
                    checked = labels.size();
                }
                labels.add(p.brand());
                details.add(IptvStore.status(activity, ps.id));
                dims.add(false);
                actions.add(() -> setSource(ps));
            } else {
                labels.add(p.brand() + ": sign in");
                details.add("Open " + p.brand() + " settings to sign in");
                dims.add(false);
                actions.add(() -> {
                    dialog.dismiss();
                    SettingsDialog.openTvProvider(activity, onChanged, p.type());
                });
            }
        }
        boolean firstIptv = true;
        for (IptvSource candidate : sources) {
            if (candidate.isProvider()) {
                continue;
            }
            if (source != null && candidate.id.equals(source.id)) {
                checked = labels.size();
            }
            sections.add(firstIptv ? "IPTV" : null);
            firstIptv = false;
            labels.add(candidate.label());
            details.add(IptvStore.status(activity, candidate.id));
            dims.add(false);
            actions.add(() -> setSource(candidate));
        }
        if (source != null) {
            sections.add(null);
            labels.add("Refresh " + sourceName());
            details.add("Load the channel list again");
            dims.add(false);
            actions.add(this::refreshSource);
        }
        sections.add(null);
        labels.add("Manage sources");
        details.add("TV providers and IPTV sources in Settings");
        dims.add(false);
        actions.add(() -> {
            dialog.dismiss();
            SettingsDialog.show(activity, onChanged);
        });
        menu(activity, "Channel source", null, sections, labels, details, dims, checked,
                i -> actions.get(i).run());
    }

    private void setSource(IptvSource next) {
        source = next;
        saveSourceId(activity, next == null ? "" : next.id);
        pickedGroup = null;
        handler.removeCallbacks(endNumber);
        digits.setLength(0);
        filter = null;
        showTitle();
        fillStrip();
        showGenre(allIndex(), null);
        if (!grid.focusCurrent()) {
            tabs.requestFocus();
        }
    }

    /** Sources or channel lists changed: redraw the strip and list, keeping the tab and channel. */
    private void iptvChanged() {
        if (!dialog.isShowing()) {
            return;
        }
        sources = enabledSources();
        if (source != null) {
            IptvSource now = null;
            for (IptvSource candidate : sources) {
                if (candidate.id.equals(source.id)) {
                    now = candidate;
                }
            }
            if (now == null) {
                setSource(null); // deleted or turned off
                return;
            }
            source = now;
        }
        boolean refocus = refreshButton.hasFocus() || grid.hasFocus();
        Tab was = strip.get(genre);
        showTitle();
        fillStrip();
        int index = indexOfTab(was);
        Channel focus = grid.current();
        if (filter != null) {
            genre = index >= 0 ? index : allIndex();
            List<Channel> matches = startingWith(filter);
            showChannels(matches, Math.max(0, indexOfChannel(matches, focus)));
            styleChips();
        } else if (index >= 0 && strip.get(index).kind == TAB_SEARCH) {
            genre = index;
            styleChips();
        } else {
            showGenre(index >= 0 ? index : allIndex(), focus);
        }
        if (refocus && !grid.focusCurrent() && !focusRefresh()) {
            tabs.requestFocus();
        }
    }

    private void refreshSource() {
        if (source == null || source.id.equals(refreshingId)) {
            return;
        }
        String id = source.id;
        refreshingId = id;
        showGenre(genre, grid.current());
        IptvStore.refresh(activity, id, error -> {
            if (id.equals(refreshingId)) {
                refreshingId = null;
            }
            if (!dialog.isShowing()) {
                return;
            }
            if (error != null) {
                showToast(error);
            }
            iptvChanged();
        });
    }

    private boolean focusRefresh() {
        return refreshButton.getVisibility() == View.VISIBLE && emptyBox.getVisibility() == View.VISIBLE
                && refreshButton.requestFocus();
    }

    // --- Keys ------------------------------------------------------------------------------------

    /** Sees every key before the focused view does. */
    private boolean onKey(int keyCode, KeyEvent event) {
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        TileView.keyRepeating = down && event.getRepeatCount() > 0;
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            if (down && event.getRepeatCount() == 0) {
                showSourcePicker();
            }
            return true;
        }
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
        List<Channel> matches = startingWith(filter);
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

    /** The tab's channels: favourites in user order, recent newest first, all, or a genre or group. */
    private List<Channel> tabChannels(Tab tab) {
        if (source != null) {
            switch (tab.kind) {
                case TAB_FAVOURITES:
                    return iptvChannels(IptvStore.favourites(activity));
                case TAB_RECENT:
                    return iptvChannels(IptvStore.recent(activity));
                case TAB_ALL:
                    return wrap(IptvStore.channels(activity, source.id));
                case TAB_MORE:
                    return pickedGroup == null ? Collections.emptyList()
                            : wrap(IptvStore.inGroup(activity, source.id, pickedGroup));
                default:
                    return wrap(IptvStore.inGroup(activity, source.id, tab.key));
            }
        }
        if (tab.kind == TAB_FAVOURITES) {
            return FavouriteChannels.channels(activity);
        }
        if (tab.kind == TAB_RECENT) {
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
        return ChannelStore.inGenre(activity, tab.key);
    }

    /** The source's channels among these keys (favourites or recent), in order; unloaded ones are left out. */
    private List<Channel> iptvChannels(List<String> keys) {
        String prefix = source.id + "/";
        List<Channel> channels = new ArrayList<>();
        for (String key : keys) {
            IptvChannel channel = key.startsWith(prefix) ? IptvStore.find(activity, key) : null;
            if (channel != null) {
                channels.add(new Channel(channel));
            }
        }
        return channels;
    }

    private static List<Channel> wrap(List<IptvChannel> channels) {
        List<Channel> wrapped = new ArrayList<>(channels.size());
        for (IptvChannel channel : channels) {
            wrapped.add(new Channel(channel));
        }
        return wrapped;
    }

    private List<Channel> startingWith(String typed) {
        if (source == null) {
            return ChannelStore.startingWith(activity, typed);
        }
        String prefix = typed.replaceFirst("^0+(?=.)", ""); // "07" finds 7, as on Airtel
        List<Channel> matches = new ArrayList<>();
        for (IptvChannel channel : IptvStore.channels(activity, source.id)) {
            if (channel.number.startsWith(prefix)) {
                matches.add(new Channel(channel));
            }
        }
        return matches;
    }

    /** Shows a tab's channels, focused at one of them if it's listed, else the first. */
    private void showGenre(int index, Channel focus) {
        genre = index;
        if (isSearch()) {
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
        List<Channel> channels = tabChannels(strip.get(index));
        showChannels(channels, focus != null ? Math.max(0, indexOfChannel(channels, focus)) : 0);
        styleChips();
        scrollToChip();
        showEntry();
    }

    /** The same channel in the list (by number for Airtel, key for IPTV), or -1. */
    private static int indexOfChannel(List<Channel> channels, Channel channel) {
        if (channel == null) {
            return -1;
        }
        for (int i = 0; i < channels.size(); i++) {
            Channel other = channels.get(i);
            if (channel.iptv != null ? other.iptv != null && other.iptv.key().equals(channel.iptv.key())
                    : other.iptv == null && other.number.equals(channel.number)) {
                return i;
            }
        }
        return -1;
    }

    private void showChannels(List<Channel> channels, int focus) {
        grid.setChannels(channels, focus);
        int count = channels.size();
        Tab tab = strip.get(genre);
        String name = filter != null ? "Numbers starting " + filter : tab.name;
        subtitle.setText(name + "  ·  " + count + (count == 1 ? " channel" : " channels"));
        emptyBox.setVisibility(channels.isEmpty() ? View.VISIBLE : View.GONE);
        boolean refresh = false;
        if (filter != null) {
            empty.setText("No channel number starts with " + filter);
        } else if (tab.kind == TAB_FAVOURITES) {
            empty.setText(source == null ? "No favourite channels yet. Hold OK on any channel to add one."
                    : "No favourites from " + source.label() + " yet. Hold OK on any channel to add one.");
        } else if (tab.kind == TAB_RECENT) {
            empty.setText(source == null
                    ? "No recently watched channels yet. Watch a channel from Home and it shows up here."
                    : "Nothing watched from " + source.label() + " yet.");
        } else if (source == null) {
            empty.setText("No channels yet. Airtel lists them once Live TV has run, and TV Home needs"
                    + " permission to read TV listings.");
        } else if (tab.kind == TAB_MORE) {
            empty.setText("Press OK to pick a group.");
        } else if (source.id.equals(refreshingId)) {
            empty.setText("Loading " + source.label() + "…");
        } else {
            String status = IptvStore.status(activity, source.id);
            empty.setText((status.isEmpty() ? "No channels from " + source.label() + " yet." : status)
                    + "\nRefresh loads the list again.");
            refresh = true;
        }
        refreshButton.setVisibility(refresh ? View.VISIBLE : View.GONE);
    }

    private void tune(Channel channel) {
        if (channel.iptv != null) {
            // Channel up and down follow this tab. The browser stays behind the player, so BACK
            // comes back to this card.
            List<IptvChannel> zap = new ArrayList<>();
            if (!isSearch()) {
                for (Channel shown : grid.channels()) {
                    if (shown.iptv != null) {
                        zap.add(shown.iptv);
                    }
                }
            }
            IptvPlayer.play(activity, channel.iptv, zap.isEmpty() ? null : zap);
            return;
        }
        dialog.dismiss();
        AirtelTv.tune(activity, channel.number);
    }

    private void toggleFavourite(Channel channel) {
        boolean searching = isSearch();
        boolean favouritesTab = !searching && filter == null && strip.get(genre).kind == TAB_FAVOURITES;
        // In the Favourites tab the toggled channel leaves the list: keep the same row position.
        int index = 0;
        if (favouritesTab) {
            List<Channel> before = tabChannels(strip.get(genre));
            index = Math.max(0, indexOfChannel(before, channel));
        }
        boolean added;
        if (channel.iptv != null) {
            IptvStore.toggleFavourite(activity, channel.iptv.key());
            added = IptvStore.isFavourite(activity, channel.iptv.key());
        } else {
            FavouriteChannels.toggle(activity, channel.number);
            added = FavouriteChannels.contains(activity, channel.number);
        }
        changed = true;
        if (searching) {
            search.refresh();
            grid.refreshFavourites();
            favouriteToast(channel, added);
            return;
        }
        if (favouritesTab) {
            List<Channel> after = tabChannels(strip.get(genre));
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
        showToast(added ? "★  Added " + name + " to favourites" : "Removed " + name + " from favourites");
    }

    private void showToast(String text) {
        if (toast != null) {
            toast.cancel();
        }
        toast = Toast.makeText(activity, text, Toast.LENGTH_SHORT);
        toast.show();
    }

    /** Home's options for an IPTV channel tile: watch it, or add or remove the favourite. */
    static void showIptvMenu(Activity activity, IptvChannel channel, Runnable onChanged) {
        String key = channel.key();
        IptvSource source = IptvStore.source(activity, channel.sourceId);
        List<String> labels = Arrays.asList("Watch",
                IptvStore.isFavourite(activity, key) ? "Remove from favourites" : "Add to favourites");
        menu(activity, channel.name.isEmpty() ? "Channel " + channel.number : channel.name,
                source != null ? source.label() : null, labels, null, -1, i -> {
                    if (i == 0) {
                        IptvPlayer.play(activity, channel);
                    } else {
                        IptvStore.toggleFavourite(activity, key);
                        onChanged.run();
                    }
                });
    }

    // --- Tabs ------------------------------------------------------------------------------------

    /** One chip: what it lists and its name; key is the Airtel genre or IPTV group. */
    private static final class Tab {

        final int kind;
        final String name;
        final String key;

        Tab(int kind, String name, String key) {
            this.kind = kind;
            this.name = name;
            this.key = key;
        }
    }

    /** The strip for the source shown: Search, Favourites, Recent, then genres, or All and groups. */
    private void fillStrip() {
        strip.clear();
        strip.add(new Tab(TAB_SEARCH, SEARCH, null));
        strip.add(new Tab(TAB_FAVOURITES, FAVOURITES, null));
        strip.add(new Tab(TAB_RECENT, RECENT, null));
        if (source == null) {
            for (String name : ChannelStore.genres(activity)) {
                strip.add(new Tab(TAB_LIST, name, name));
            }
        } else {
            strip.add(new Tab(TAB_ALL, ChannelStore.ALL, null));
            List<String> groups = IptvStore.groups(activity, source.id);
            for (int i = 0; i < Math.min(groups.size(), MAX_GROUP_CHIPS); i++) {
                strip.add(new Tab(TAB_LIST, groupName(groups.get(i)), groups.get(i)));
            }
            if (groups.size() > MAX_GROUP_CHIPS) {
                strip.add(new Tab(TAB_MORE, pickedGroup != null ? groupName(pickedGroup) + "  ▾"
                        : "More groups  ▾", null));
            }
        }
        chips.removeAllViews();
        for (Tab tab : strip) {
            TextView chip = text(tab.name, 16, theme.textSecondary, MEDIUM);
            chip.setEllipsize(TextUtils.TruncateAt.END);
            chip.setMaxWidth(px(260));
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(px(16), 0, px(16), 0);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(WRAP, px(36));
            params.rightMargin = px(8);
            chips.addView(chip, params);
        }
        genre = Math.min(genre, strip.size() - 1);
    }

    private static String groupName(String group) {
        return group.isEmpty() ? "No group" : group;
    }

    private int indexOfName(String name) {
        for (int i = 0; i < strip.size(); i++) {
            if (strip.get(i).name.equals(name)) {
                return i;
            }
        }
        return -1;
    }

    private int allIndex() {
        int all = indexOfName(ChannelStore.ALL);
        return all >= 0 ? all : 0;
    }

    /** The tab of the same kind and genre or group in the rebuilt strip, or -1. */
    private int indexOfTab(Tab tab) {
        for (int i = 0; i < strip.size(); i++) {
            Tab other = strip.get(i);
            if (other.kind == tab.kind && (tab.key == null ? other.key == null : tab.key.equals(other.key))) {
                return i;
            }
        }
        return -1;
    }

    /** Every group of the source; one past the chips shows under the More groups tab. */
    private void showGroupPicker() {
        List<String> groups = IptvStore.groups(activity, source.id);
        List<String> names = new ArrayList<>(groups.size());
        for (String group : groups) {
            names.add(groupName(group));
        }
        Tab tab = strip.get(genre);
        String current = tab.kind == TAB_MORE ? pickedGroup : tab.key;
        menu(activity, "Groups in " + source.label(), groups.size() + " groups", names, null,
                current != null ? groups.indexOf(current) : -1, i -> {
                    String group = groups.get(i);
                    int chip = i < MAX_GROUP_CHIPS ? indexOfTab(new Tab(TAB_LIST, null, group)) : -1;
                    if (chip < 0) {
                        pickedGroup = group;
                        fillStrip();
                        chip = strip.size() - 1;
                    }
                    filter = null;
                    showGenre(chip, null);
                    if (!grid.focusCurrent()) {
                        tabs.requestFocus();
                    }
                });
    }

    // --- Views -----------------------------------------------------------------------------------

    /** The source or "Channels" and the list's name and size on the left; key hints, or the typed number, right. */
    private View header() {
        LinearLayout header = new LinearLayout(activity);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(side, 0, side, 0);

        LinearLayout titles = new LinearLayout(activity);
        titles.setOrientation(LinearLayout.VERTICAL);
        // Padded for its focus ring, and pulled back so the text lines up with the subtitle.
        title.setPadding(px(10), 0, px(10), 0);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(WRAP, WRAP);
        titleParams.leftMargin = -px(10);
        titles.addView(title, titleParams);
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
        boolean searching = !strip.isEmpty() && isSearch();
        boolean pickable = !sources.isEmpty() || !OttProviders.ALL.isEmpty();
        hints.setVisibility(searching || filter == null ? View.VISIBLE : View.GONE);
        entry.setVisibility(!searching && filter != null ? View.VISIBLE : View.GONE);
        if (searching) {
            // The pill already says what to type; the legends stay on the card actions.
            if (pickable) {
                fillHints(hints, "OK", "Watch", "Hold OK", "Favourite", "Menu", "Sources");
            } else {
                fillHints(hints, "OK", "Watch", "Hold OK", "Favourite");
            }
            return;
        }
        if (pickable) {
            fillHints(hints, "OK", "Watch", "Hold OK", "Favourite", "0–9", "Number", "Menu", "Sources");
        } else {
            fillHints(hints, "OK", "Watch", "Hold OK", "Favourite", "0–9", "Channel number");
        }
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
     * from the grid always lands on the selected genre instead of whichever chip is nearest. OK on
     * More groups lists every group.
     */
    private void buildTabs() {
        tabs.setFocusable(true);
        tabs.setDefaultFocusHighlightEnabled(false);
        tabs.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        tabs.setOnFocusChangeListener((v, hasFocus) -> styleChips());
        tabs.setOnKeyListener((v, keyCode, event) -> {
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                if (filter != null || strip.get(genre).kind != TAB_MORE) {
                    return false;
                }
                if (event.getAction() == KeyEvent.ACTION_UP) {
                    showGroupPicker();
                }
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (event.getAction() == KeyEvent.ACTION_DOWN) {
                    if (isSearch()) {
                        search.focusInitial();
                    } else if (!grid.focusCurrent() && !focusRefresh() && filter == null
                            && strip.get(genre).kind == TAB_MORE) {
                        showGroupPicker();
                    }
                }
                return true;
            }
            int step = keyCode == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : 0;
            if (step == 0) {
                return false;
            }
            int next = Math.max(0, Math.min(strip.size() - 1, genre + step));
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
        tabScroller.addView(chips, new FrameLayout.LayoutParams(WRAP, MATCH));
        tabs.addView(tabScroller, new FrameLayout.LayoutParams(MATCH, MATCH));
    }

    /**
     * The selected tab gets a soft fill, or the accent and a small zoom while the tabs have
     * focus. It stays selected while a number is listed, so UP from the results lands on it.
     */
    private void styleChips() {
        boolean focused = tabs.isFocused();
        tabs.setContentDescription("Channel tabs, " + strip.get(genre).name + " selected");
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
        if (chip == null) {
            return;
        }
        if (tabScroller.getWidth() == 0 || chip.getWidth() == 0) {
            // A strip rebuilt for another source isn't laid out yet.
            tabScroller.post(this::scrollToChip);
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

    /** Accent-tinted fill and a ring while focused, transparent otherwise (the title). */
    private Drawable focusBackground() {
        GradientDrawable focused = rounded(theme.accentSoft, Math.min(theme.cornerRadiusDp, 12));
        focused.setStroke(px(2), theme.focusRing);
        return states(focused, new ColorDrawable(Color.TRANSPARENT));
    }

    /** A soft pill that takes the accent ring while focused (Refresh). */
    private Drawable buttonBackground() {
        int radius = Math.min(theme.cornerRadiusDp, 22);
        GradientDrawable normal = rounded(Theme.blend(theme.surface, theme.text, 0.10f), radius);
        normal.setStroke(px(1), theme.outline);
        GradientDrawable focused = rounded(theme.tint(theme.surface, theme.accent, 0.16f), radius);
        focused.setStroke(px(2), theme.focusRing);
        return states(focused, normal);
    }

    private static Drawable states(Drawable focused, Drawable normal) {
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused}, focused);
        states.addState(new int[0], normal);
        return states;
    }

    private int px(int dps) {
        return Math.round(dps * dp);
    }

    // --- Menu ------------------------------------------------------------------------------------

    /**
     * A themed card with a vertical list of rows, as AppMenu draws: a label and an optional detail
     * line each, a tick on the checked row (-1 for none), which takes focus first. note is an
     * optional dim line under the title. Picking a row closes the card, then runs pick with its
     * index, posted so it can open another dialog.
     */
    static void menu(Activity activity, String title, String note, List<String> labels, List<String> details,
            int checked, IntConsumer pick) {
        menu(activity, title, note, null, labels, details, null, checked, pick);
    }

    /**
     * The same card with optional section headings before rows (a null entry has none) and dimmed
     * rows that still open, for TV providers that are coming soon.
     */
    static void menu(Activity activity, String title, String note, List<String> sections, List<String> labels,
            List<String> details, List<Boolean> dims, int checked, IntConsumer pick) {
        if (activity.isFinishing() || activity.isDestroyed() || labels.isEmpty()) {
            return;
        }
        Theme theme = Theme.current(activity);
        float dp = activity.getResources().getDisplayMetrics().density;
        int screenHeight = activity.getResources().getDisplayMetrics().heightPixels;

        FrameLayout root = new FrameLayout(activity);
        root.setBackgroundColor(0x99000000); // dims the screen behind the card

        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(px(dp, 16), px(dp, 20), px(dp, 16), px(dp, 16));
        GradientDrawable background = new GradientDrawable();
        background.setColor(theme.panel);
        background.setCornerRadius(theme.cornerRadiusDp * dp);
        background.setStroke(px(dp, 1), Theme.blend(theme.surface, theme.text, 0.15f));
        card.setBackground(background);
        card.setClickable(true); // taps on the card don't close it
        card.setFocusable(false); // clickable would make it focusable: focus belongs on the rows

        TextView heading = menuText(activity, title, 20, theme.text, MEDIUM);
        heading.setPadding(px(dp, 12), 0, px(dp, 12), px(dp, note != null ? 4 : 12));
        card.addView(heading, new LinearLayout.LayoutParams(MATCH, WRAP));
        if (note != null) {
            TextView noteView = menuText(activity, note, 14, theme.textSecondary, Typeface.DEFAULT);
            noteView.setPadding(px(dp, 12), 0, px(dp, 12), px(dp, 12));
            card.addView(noteView, new LinearLayout.LayoutParams(MATCH, WRAP));
        }

        ScrollView scroll = new ScrollView(activity);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setFocusable(false);
        scroll.setSmoothScrollingEnabled(!Prefs.reducedMotion(activity));
        LinearLayout rows = new LinearLayout(activity);
        rows.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(rows, new FrameLayout.LayoutParams(MATCH, WRAP));
        int rowHeight = px(dp, details != null ? MENU_TALL_ROW_DP : MENU_ROW_DP);
        int headings = 0;
        for (int i = 0; sections != null && i < sections.size(); i++) {
            if (sections.get(i) != null) {
                headings++;
            }
        }
        int units = labels.size() + headings;
        int listHeight = Math.min(Math.min(units, MENU_VISIBLE_ROWS + 2) * (rowHeight + px(dp, 4)),
                screenHeight - px(dp, 180));
        card.addView(scroll, new LinearLayout.LayoutParams(MATCH, Math.max(rowHeight, listHeight)));

        FrameLayout.LayoutParams cardParams = new FrameLayout.LayoutParams(
                Math.min(px(dp, MENU_WIDTH_DP), activity.getResources().getDisplayMetrics().widthPixels - px(dp, 96)),
                WRAP, Gravity.CENTER);
        root.addView(card, cardParams);

        Dialog dialog = new Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen);
        dialog.setContentView(root);
        dialog.getWindow().setWindowAnimations(0);

        View first = null;
        for (int i = 0; i < labels.size(); i++) {
            if (sections != null && i < sections.size() && sections.get(i) != null) {
                TextView section = menuText(activity, sections.get(i), 12, theme.textSecondary, MEDIUM);
                section.setAllCaps(true);
                section.setLetterSpacing(0.08f);
                section.setPadding(px(dp, 16), px(dp, 10), px(dp, 16), px(dp, 2));
                rows.addView(section, new LinearLayout.LayoutParams(MATCH, WRAP));
            }
            int index = i;
            boolean dim = dims != null && i < dims.size() && Boolean.TRUE.equals(dims.get(i));
            LinearLayout row = new LinearLayout(activity);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(px(dp, 16), 0, px(dp, 16), 0);
            row.setFocusable(true);
            row.setClickable(true);
            row.setDefaultFocusHighlightEnabled(false);
            GradientDrawable focused = new GradientDrawable();
            focused.setColor(theme.tint(theme.panel, theme.accent, 0.16f));
            focused.setCornerRadius(theme.cornerRadiusDp * 3 / 4f * dp);
            focused.setStroke(px(dp, 2), theme.focusRing);
            row.setBackground(states(focused, new ColorDrawable(Color.TRANSPARENT)));
            LinearLayout texts = new LinearLayout(activity);
            texts.setOrientation(LinearLayout.VERTICAL);
            texts.addView(menuText(activity, labels.get(i), 17, dim ? theme.textSecondary : theme.text, MEDIUM));
            String detail = details != null ? details.get(i) : null;
            if (detail != null && !detail.isEmpty()) {
                texts.addView(menuText(activity, detail, 14, theme.textSecondary, Typeface.DEFAULT));
            }
            row.addView(texts, new LinearLayout.LayoutParams(0, WRAP, 1));
            if (i == checked) {
                TextView tick = menuText(activity, "✓", 17, theme.accentText, MEDIUM);
                LinearLayout.LayoutParams tickParams = new LinearLayout.LayoutParams(WRAP, WRAP);
                tickParams.leftMargin = px(dp, 12);
                row.addView(tick, tickParams);
            }
            row.setOnClickListener(v -> {
                dialog.dismiss();
                activity.getWindow().getDecorView().post(() -> pick.accept(index));
            });
            // Keep the focused row inside the scroll view: D-pad focus alone doesn't always scroll.
            row.setOnFocusChangeListener((v, hasFocus) -> {
                int viewHeight = scroll.getHeight();
                if (!hasFocus || viewHeight == 0) {
                    return;
                }
                if (v.getTop() < scroll.getScrollY()) {
                    scroll.scrollTo(0, v.getTop());
                } else if (v.getBottom() > scroll.getScrollY() + viewHeight) {
                    scroll.scrollTo(0, v.getBottom() - viewHeight);
                }
            });
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH, rowHeight);
            params.bottomMargin = px(dp, 4);
            rows.addView(row, params);
            if (first == null || i == checked) {
                first = row;
            }
        }
        dialog.setOnDismissListener(d -> {
            if (openMenu == dialog) {
                openMenu = null;
            }
        });
        openMenu = dialog;
        dialog.show();
        View initial = first;
        // After the first layout, so the scroll view can bring a checked row far down into view.
        initial.post(() -> {
            initial.requestFocus();
            if (initial.getBottom() > scroll.getHeight()) {
                scroll.scrollTo(0, initial.getBottom() - scroll.getHeight());
            }
        });
    }

    private static TextView menuText(Activity activity, String value, int sizeSp, int colour, Typeface typeface) {
        TextView view = new TextView(activity);
        view.setText(value);
        view.setTextSize(sizeSp);
        view.setTextColor(colour);
        view.setTypeface(typeface);
        view.setSingleLine(true);
        view.setEllipsize(TextUtils.TruncateAt.END);
        return view;
    }

    private static int px(float dp, int dps) {
        return Math.round(dps * dp);
    }
}
