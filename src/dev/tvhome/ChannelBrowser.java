package dev.tvhome;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputFilter;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.format.DateFormat;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * Full-screen browser of every channel, by genre or group, with logos.
 *
 * The header is a shelf, as on Home, naming what has focus: the focused channel (number, group,
 * catch-up and favourite, plus what is on now and next at the right when its source has a guide),
 * the list a tab shows, or the source. Under it the tab row starts with the source chip
 * ("Demo TV ▾": OK on it, or Menu off a list tab, picks another source), then Search, the user's
 * lists (FavouriteLists, Favourites first), Recent, All and each genre or group. On the tabs,
 * LEFT/RIGHT switch tab and DOWN enters the grid of channel cards (ChannelGrid). In the grid, OK
 * tunes and holding OK opens a checklist of the lists to put the channel in (on a list's own tab
 * it removes the channel). BACK returns from the grid to the tabs, and from the tabs closes.
 *
 * Digits jump to the channel with that number in the tab (or the next number up). With
 * Prefs.autoTuneNumbers it tunes AUTO_TUNE_MS after the last digit unless BACK cancels.
 *
 * On a list's tab Menu in the grid picks the focused channel up to move it (OK saves, BACK
 * cancels), and Menu on the tab offers New list, Rename, Move list (LEFT/RIGHT, OK saves) and
 * Delete. A list holds channels of every source; the others' tabs are the source's own.
 *
 * Airtel TV's tabs are All, the number ranges of ChannelStore.RANGES that have channels, then the
 * genres. An IPTV source's are its recent channels, All and its groups in playlist order (the
 * first MAX_GROUP_CHIPS as chips, the rest behind More groups). OK plays an IPTV channel and
 * leaves the browser open behind the player; OK on an Airtel channel tunes it and closes. An
 * empty list says why and offers what to do. Off the Airtel box there is no Airtel TV: the
 * browser opens on the default source, or without one on a list that leads to adding one.
 */
final class ChannelBrowser {

    /** As show()'s initialTab: the first of the user's lists, whatever it is called. */
    static final String FAVOURITES = "Favourites";
    private static final String RECENT = "Recent";
    private static final String SEARCH = "Search";
    private static final int MAX_DIGITS = 4;
    /** Digits typed after this pause start a new number. */
    private static final long DIGIT_PAUSE_MS = 2000;
    /** Group chips before More groups; a playlist can have hundreds of groups. */
    private static final int MAX_GROUP_CHIPS = 24;
    /** In SharedPreferences "channels" with the lists: the IPTV source last shown, "" for Airtel. */
    private static final String KEY_SOURCE = "browser_source";
    /** TAB_FAVOURITES is one of the user's lists; TAB_RANGE one of ChannelStore.RANGES. */
    private static final int TAB_SEARCH = 0, TAB_FAVOURITES = 1, TAB_RECENT = 2, TAB_ALL = 3, TAB_LIST = 4,
            TAB_MORE = 5, TAB_RANGE = 6;
    /** A guide is looked up once focus rests this long, so a held key doesn't queue one per card. */
    private static final long GUIDE_DELAY_MS = 350;
    private static final int GUIDE_CACHE = 64;
    /** Airtel's now-showing line is asked for again after this. */
    private static final long AIRTEL_GUIDE_MS = 5 * 60 * 1000;
    /** A guide lookup that failed is tried again after this, when focus comes back to the channel. */
    private static final long GUIDE_RETRY_MS = 30 * 1000;
    /** The On now panel at the header's right. */
    private static final int NOW_WIDTH_DP = 300;
    /** Guides load here, one at a time: a lookup may fetch and parse a whole guide. */
    private static final ExecutorService GUIDE = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "channel-guide");
        thread.setDaemon(true);
        return thread;
    });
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
    private final boolean clock24h;
    private final boolean autoTune;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable endNumber = this::endNumber;
    private final Runnable countdown = this::countdown;
    private final Runnable iptvChanged = this::iptvChanged;
    /** IptvStore may call this on any thread; changes are shown together a moment later. */
    private final Runnable iptvListener = () -> {
        handler.removeCallbacks(iptvChanged);
        handler.postDelayed(iptvChanged, 250);
    };
    private final Runnable loadGuide = this::loadGuide;
    private final StringBuilder digits = new StringBuilder();
    /** Every tab in strip order: Search, Favourites, Recent, then All and genres or groups. */
    private final List<Tab> strip = new ArrayList<>();
    /** Each tab's chip, in strip order (the strip also holds a divider). */
    private final List<TextView> chipViews = new ArrayList<>();
    /** Guides by guideKey, least recently used first; main thread only. */
    private final Map<String, Guide> guides = new LinkedHashMap<String, Guide>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Guide> eldest) {
            return size() > GUIDE_CACHE;
        }
    };
    private final Dialog dialog;
    private final View root;
    private final TextView shelfKind;
    private final TextView shelfTitle;
    private final TextView shelfDetail;
    private final LinearLayout nowPanel;
    private final TextView nowTitle;
    private final View nowBar;
    private final ClipDrawable nowProgress;
    private final TextView nowNext;
    private final TextView entry;
    private final TextView sourceChip;
    private final FrameLayout tabs;
    private final HorizontalScrollView tabScroller;
    private final LinearLayout chips;
    private final FrameLayout gridFrame;
    private final ChannelGrid grid;
    private final ChannelSearch search;
    private final LinearLayout emptyBox;
    private final ImageView emptyIcon;
    private final TextView emptyTitle;
    private final TextView emptyText;
    private final TextView[] emptyButtons = new TextView[2];
    private final Runnable[] emptyActions = new Runnable[2];

    /** Usable IPTV sources and signed-in TV providers. */
    private List<IptvSource> sources;
    /** The IPTV source shown, or null for Airtel's channels. */
    private IptvSource source;
    /** The group the More groups tab shows, or null until one is picked. */
    private String pickedGroup;
    /** The source a Refresh started here is loading, or null. */
    private String refreshingId;
    private int genre;
    /** The channel the digits typed found, or null; auto-tune tunes it if focus is still there. */
    private Channel dialed;
    /** When auto-tune tunes dialed (SystemClock.uptimeMillis()), or 0. */
    private long tuneAt;
    /** While a list's tab is being moved: the lists in their new order, else null. */
    private List<FavouriteLists.ChannelList> listOrder;
    /** The id of the list whose tab is moving, or null. */
    private String movingList;
    private boolean changed;
    /** A BACK press began here: the release of the BACK that closed the player must not close the browser too. */
    private boolean backDown;
    private Toast toast;
    /** The channel the On now panel shows, or null. */
    private Channel guideChannel;
    /** The guide the worker should look up next; it skips any older request. */
    private volatile String wantedGuide;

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
        clock24h = Prefs.clock24h(activity);
        autoTune = Prefs.autoTuneNumbers(activity);
        sources = enabledSources();
        String startId = defaultSourceId(activity);
        for (IptvSource candidate : sources) {
            if (candidate.id.equals(startId)) {
                source = candidate;
            }
        }

        shelfKind = text("", 12, theme.accentText, MEDIUM);
        shelfKind.setAllCaps(true);
        shelfKind.setLetterSpacing(0.16f);
        shelfTitle = text("", 28, theme.text, MEDIUM);
        shelfDetail = text("", 15, theme.textSecondary, Typeface.DEFAULT);
        nowPanel = new LinearLayout(activity);
        nowTitle = text("", 17, theme.text, MEDIUM);
        nowBar = new View(activity);
        nowProgress = new ClipDrawable(rounded(theme.accent, 2), Gravity.START, ClipDrawable.HORIZONTAL);
        nowNext = text("", 14, theme.textSecondary, Typeface.DEFAULT);
        entry = text("", 34, theme.text, LIGHT);
        LinearLayout column = new LinearLayout(activity);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(0, px(24), 0, 0);
        column.addView(header());

        sourceChip = text("", 16, theme.text, MEDIUM);
        tabs = new FrameLayout(activity);
        tabScroller = new HorizontalScrollView(activity);
        chips = new LinearLayout(activity);
        LinearLayout.LayoutParams tabParams = new LinearLayout.LayoutParams(MATCH, px(48));
        tabParams.topMargin = px(8);
        column.addView(tabRow(), tabParams);

        FrameLayout body = new FrameLayout(activity);
        gridFrame = new FrameLayout(activity); // clips the grid's rows to its own area
        grid = new ChannelGrid(activity, this::tune, this::hold);
        grid.setAbove(tabs);
        grid.setFocusedByDefault(true); // where the window puts focus first, rather than the source chip
        gridFrame.addView(grid, new FrameLayout.LayoutParams(MATCH, MATCH));
        emptyBox = new LinearLayout(activity);
        emptyIcon = new ImageView(activity);
        emptyTitle = text("", 20, theme.text, MEDIUM);
        emptyText = text("", 15, theme.textSecondary, Typeface.DEFAULT);
        gridFrame.addView(emptyState(), new FrameLayout.LayoutParams(MATCH, MATCH));
        body.addView(gridFrame, new FrameLayout.LayoutParams(MATCH, MATCH));
        search = new ChannelSearch(activity, theme, this::tune, this::hold, this::focusTabs, this::updateShelf);
        search.root.setVisibility(View.GONE);
        body.addView(search.root, new FrameLayout.LayoutParams(MATCH, MATCH));
        LinearLayout.LayoutParams bodyParams = new LinearLayout.LayoutParams(MATCH, 0, 1);
        bodyParams.topMargin = px(4);
        column.addView(body, bodyParams);

        FrameLayout frame = new FrameLayout(activity);
        frame.addView(column);
        // Rows fade out under a static scrim at the bottom edge, as on Home.
        View scrim = new View(activity);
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
        // The shelf follows focus wherever it goes: source chip, tabs, cards, search, buttons.
        window.getDecorView().getViewTreeObserver().addOnGlobalFocusChangeListener((was, now) -> updateShelf());
        // Back from the player: the Recent tab has a new first channel.
        window.getDecorView().getViewTreeObserver().addOnWindowFocusChangeListener(hasFocus -> {
            if (hasFocus && source != null && strip.get(genre).kind == TAB_RECENT) {
                showGenre(genre, grid.current());
            }
        });
        dialog.setOnDismissListener(d -> {
            if (openBrowser == this) {
                openBrowser = null;
            }
            handler.removeCallbacks(endNumber);
            handler.removeCallbacks(countdown);
            handler.removeCallbacks(iptvChanged);
            handler.removeCallbacks(loadGuide);
            wantedGuide = null;
            IptvStore.removeListener(iptvListener);
            TileView.keyRepeating = false;
            if (changed && !activity.isDestroyed()) {
                onChanged.run();
            }
        });
        search.setSource(source, sourceName());
        showTitle();
        fillStrip();
        int start = FAVOURITES.equals(initialTab) ? indexOfKind(TAB_FAVOURITES)
                : initialTab != null ? indexOfName(initialTab) : -1;
        showGenre(start >= 0 ? start : allIndex(), null);
        IptvStore.addListener(iptvListener);
        openBrowser = this;
    }

    private void open() {
        dialog.show();
        focusInitial();
        // Again after the first layout, which can hand focus to the window's first focusable
        // (the source chip) instead.
        root.post(() -> {
            if (sourceChip.isFocused() || dialog.getCurrentFocus() == null) {
                focusInitial();
            }
        });
        if (motion) {
            root.setAlpha(0f);
            root.animate().alpha(1f).setDuration(150).start();
        }
    }

    private void focusInitial() {
        if (isSearch()) {
            search.focusInitial();
        } else {
            refocusBody();
        }
        updateShelf();
    }

    private boolean isSearch() {
        return strip.get(genre).kind == TAB_SEARCH;
    }

    private void focusTabs() {
        tabs.requestFocus();
    }

    /** DOWN from the tab row: the search field, the grid's card, or the empty list's first button. */
    private void enterBody() {
        if (isSearch()) {
            search.focusInitial();
        } else if (!grid.focusCurrent()) {
            focusEmptyAction();
        }
    }

    /** After the list changed under focus: the card, else the empty list's button, else the tabs. */
    private void refocusBody() {
        if (!grid.focusCurrent() && !focusEmptyAction()) {
            tabs.requestFocus();
        }
    }

    // --- Sources ---------------------------------------------------------------------------------

    /** Enabled, and for a TV provider signed in: a source the browser can show. */
    static boolean usable(Context context, IptvSource source) {
        return source != null && source.enabled && (!source.isProvider() || IptvStore.providerUsable(context, source));
    }

    private List<IptvSource> enabledSources() {
        List<IptvSource> enabled = new ArrayList<>();
        for (IptvSource candidate : IptvStore.sources(activity)) {
            if (usable(activity, candidate)) {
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

    /**
     * The saved source id when it is usable, else "" (Airtel TV). Without Airtel TV, the first
     * usable source stands in, and "" means there is none.
     */
    static String defaultSourceId(Context context) {
        String saved = savedSourceId(context);
        if (!saved.isEmpty() && usable(context, IptvStore.source(context, saved))) {
            return saved;
        }
        if (AirtelTv.isAirtelBox(context)) {
            return "";
        }
        for (IptvSource candidate : IptvStore.sources(context)) {
            if (usable(context, candidate)) {
                return candidate.id;
            }
        }
        return "";
    }

    /** Display name of a source id: "Airtel TV" for "" ("No source" off the Airtel box), or the source's provider brand or label. */
    static String sourceName(Context context, String id) {
        if (id == null || id.isEmpty()) {
            return noSourceName(context);
        }
        IptvSource source = IptvStore.source(context, id);
        if (source == null) {
            return noSourceName(context);
        }
        OttProvider provider = OttProviders.get(source.type);
        return provider != null ? provider.brand() : source.label();
    }

    private static String noSourceName(Context context) {
        return AirtelTv.isAirtelBox(context) ? "Airtel TV" : "No source";
    }

    private String sourceName() {
        if (source == null) {
            return noSourceName(activity);
        }
        OttProvider provider = OttProviders.get(source.type);
        return provider != null ? provider.brand() : source.label();
    }

    /** "75 channels, updated 5 min ago", "Loading...", an error, or Airtel's count. */
    private String sourceStatus() {
        if (source != null) {
            return IptvStore.status(activity, source.id);
        }
        if (!AirtelTv.isAirtelBox(activity)) {
            return "None added yet";
        }
        int count = ChannelStore.all(activity).size();
        return count == 0 ? "No channels on this box yet" : count + (count == 1 ? " channel" : " channels");
    }

    /** The source chip at the start of the tab row: the source shown and a ▾ to pick another. */
    private void showTitle() {
        sourceChip.setText(sourceName() + "  ▾");
        sourceChip.setContentDescription("Channel source " + sourceName() + ", press OK to change");
    }

    /**
     * Airtel TV (on its box), signed-in TV providers and IPTV sources first; then refreshing the
     * one shown, adding a TV provider (every signed-out one in a single row) and managing IPTV sources.
     */
    private void showSourcePicker() {
        List<String> sections = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        List<String> details = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        int checked = -1;
        if (AirtelTv.isAirtelBox(activity)) {
            checked = 0;
            sections.add(null);
            labels.add("Airtel TV");
            int airtel = ChannelStore.all(activity).size();
            details.add(airtel == 0 ? "No channels on this box yet" : airtel + (airtel == 1 ? " channel" : " channels"));
            actions.add(() -> pickSource(null));
        }
        List<String> signedOut = new ArrayList<>();
        boolean firstProvider = true;
        for (OttProvider p : OttProviders.ALL) {
            IptvSource ps = IptvStore.providerSource(activity, p);
            if (!usable(activity, ps)) {
                signedOut.add(p.brand()); // signed out, turned off or coming soon
                continue;
            }
            sections.add(firstProvider ? "TV providers" : null);
            firstProvider = false;
            if (source != null && source.id.equals(ps.id)) {
                checked = labels.size();
            }
            labels.add(p.brand());
            details.add(IptvStore.status(activity, ps.id));
            actions.add(() -> pickSource(ps.id));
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
            String id = candidate.id;
            actions.add(() -> pickSource(id));
        }
        if (source != null) {
            sections.add("Manage");
            labels.add("Refresh " + sourceName());
            details.add("Load the channel list again");
            actions.add(this::refreshSource);
        }
        sections.add(source == null ? "Manage" : null);
        labels.add(signedOut.isEmpty() ? "TV providers" : "Add a TV provider");
        details.add(signedOut.isEmpty() ? "Sign in, sign out and pick languages in Settings"
                : "Sign in to " + joinOr(signedOut));
        actions.add(() -> SettingsDialog.openTvProviders(activity, this::settingsChanged));
        sections.add(null);
        labels.add("IPTV sources");
        details.add("Add or edit playlists, Xtream Codes and Stalker portals");
        actions.add(() -> SettingsDialog.openIptvSources(activity, this::settingsChanged));
        menu(activity, "Channel source", null, sections, labels, details, null, checked, null,
                i -> actions.get(i).run());
    }

    /** "A, B or C". */
    private static String joinOr(List<String> names) {
        if (names.size() == 1) {
            return names.get(0);
        }
        return TextUtils.join(", ", names.subList(0, names.size() - 1)) + " or " + names.get(names.size() - 1);
    }

    /** What shows when the source shown goes: null (Airtel TV) on its box, else the default source or null. */
    private IptvSource fallbackSource() {
        String id = AirtelTv.isAirtelBox(activity) ? "" : defaultSourceId(activity);
        for (IptvSource candidate : sources) {
            if (candidate.id.equals(id)) {
                return candidate;
            }
        }
        return null;
    }

    /** Shows and saves the source with this id (null for Airtel TV), unless it went away meanwhile. */
    private void pickSource(String id) {
        IptvSource next = id == null ? null : IptvStore.source(activity, id);
        if (id != null && !usable(activity, next)) {
            showToast(sourceName(activity, id) + " is no longer available");
            return;
        }
        saveSourceId(activity, id);
        boolean searching = isSearch();
        setSource(next);
        if (searching) {
            search.focusInitial();
        } else {
            refocusBody();
        }
    }

    /** Shows next (null for Airtel TV) without saving it. Search follows the source; other tabs start again at All. */
    private void setSource(IptvSource next) {
        boolean searching = isSearch();
        source = next;
        pickedGroup = null;
        cancelNumber();
        search.setSource(next, sourceName());
        showTitle();
        fillStrip();
        showGenre(searching ? indexOfKind(TAB_SEARCH) : allIndex(), null);
    }

    /** Sources or channel lists changed: redraw the strip and list, keeping the tab and channel. */
    private void iptvChanged() {
        if (!dialog.isShowing() || grid.moving() || listOrder != null) {
            return; // a move ends by showing the tab again
        }
        sources = enabledSources();
        boolean inBody = grid.hasFocus() || emptyBox.hasFocus();
        if (source != null) {
            IptvSource now = null;
            for (IptvSource candidate : sources) {
                if (candidate.id.equals(source.id)) {
                    now = candidate;
                }
            }
            if (now == null) {
                // Deleted, turned off or signed out: Airtel TV for now (elsewhere the default source,
                // if any). The saved choice stays, and defaultSourceId already passes over a source
                // that isn't usable.
                setSource(fallbackSource());
                if (inBody) {
                    refocusBody();
                }
                return;
            }
            source = now;
            search.setSource(now, sourceName());
        } else if (fallbackSource() != null) {
            setSource(fallbackSource()); // a first source added or signed in while none was shown
            if (inBody) {
                refocusBody();
            }
            return;
        }
        Tab was = strip.get(genre);
        showTitle();
        fillStrip();
        int index = indexOfTab(was);
        Channel focus = grid.current();
        if (index >= 0 && strip.get(index).kind == TAB_SEARCH) {
            genre = index;
            styleChips();
            search.activate();
        } else {
            showGenre(index >= 0 ? index : allIndex(), focus);
        }
        if (inBody) {
            refocusBody();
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

    // --- Keys ------------------------------------------------------------------------------------

    /** Sees every key before the focused view does. */
    private boolean onKey(int keyCode, KeyEvent event) {
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        TileView.keyRepeating = down && event.getRepeatCount() > 0;
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            if (down && event.getRepeatCount() == 0) {
                menu();
            }
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (down) {
                backDown |= event.getRepeatCount() == 0;
            } else if (backDown) {
                backDown = false;
                back();
            }
            return true;
        }
        boolean dpad = keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
                || keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN;
        boolean ok = keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER;
        if (grid.moving()) {
            // OK puts the card down; only the D-pad, which carries it, reaches the grid.
            if (ok && !down) {
                endMove(true);
            }
            return !dpad;
        }
        if (listOrder != null) {
            return !dpad && !ok; // the tab strip moves the list and saves it on OK
        }
        if (tuneAt != 0 && dpad && down) {
            cancelNumber(); // browsing on from the number found: no auto-tune
        }
        if (isSearch()) {
            if (keyCode == KeyEvent.KEYCODE_CHANNEL_UP || keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN) {
                if (down) {
                    search.step(keyCode == KeyEvent.KEYCODE_CHANNEL_UP ? 1 : -1);
                }
                return true;
            }
            return false; // letters, digits and DEL go to the field and the system TV keyboard
        }
        int digit = digitOf(keyCode);
        if (digit >= 0) {
            if (down) {
                typeDigit(digit);
            }
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DEL) {
            if (!down && digits.length() > 0) {
                cancelNumber();
            }
            return true;
        }
        return false;
    }

    /**
     * The innermost thing first: a move, the number typed, the search query; then from the grid
     * (or the search) to the tabs, and from the tabs or the source chip, out.
     */
    private void back() {
        if (grid.moving()) {
            endMove(false);
        } else if (listOrder != null) {
            endListMove(false);
        } else if (digits.length() > 0 || tuneAt != 0) {
            cancelNumber();
        } else if (isSearch() && search.clearQueryOnBack()) {
            updateShelf();
        } else if (!tabs.isFocused() && !sourceChip.isFocused()) {
            search.deactivate();
            tabs.requestFocus();
        } else {
            dialog.dismiss();
        }
    }

    /** Menu: on a list's tab it moves the focused channel, or on the tab itself offers the list's options; else the source. */
    private void menu() {
        if (grid.moving() || listOrder != null) {
            return;
        }
        Tab tab = strip.get(genre);
        if (tab.kind == TAB_FAVOURITES && grid.hasFocus()) {
            cancelNumber();
            grid.startMove();
            updateShelf();
        } else if (tab.kind == TAB_FAVOURITES && !sourceChip.isFocused()) {
            showListMenu(tab);
        } else {
            showSourcePicker();
        }
    }

    /**
     * Focus goes to the channel with the number typed so far, or the next number up, in the tab
     * shown. The number ends after a pause; with auto-tune that channel then plays, if focus
     * stayed on it.
     */
    private void typeDigit(int digit) {
        if (digits.length() == MAX_DIGITS) {
            digits.setLength(0);
        }
        digits.append(digit);
        List<Channel> channels = grid.channels();
        int match = nearest(channels, digits.toString());
        dialed = match >= 0 ? channels.get(match) : null;
        if (dialed != null) {
            grid.jump(match);
            grid.focusCurrent();
        }
        handler.removeCallbacks(endNumber);
        handler.removeCallbacks(countdown);
        tuneAt = autoTune && dialed != null ? SystemClock.uptimeMillis() + Prefs.AUTO_TUNE_MS : 0;
        handler.postDelayed(endNumber, autoTune ? Prefs.AUTO_TUNE_MS : DIGIT_PAUSE_MS);
        if (tuneAt != 0) {
            handler.postDelayed(countdown, 1000);
        }
        showEntry();
        updateShelf();
    }

    /**
     * The channel numbered typed; else, as more digits may follow, the lowest number starting with
     * them ("1" finds 101); else the lowest number above it. -1 if none is that high.
     */
    static int nearest(List<Channel> channels, String typed) {
        String prefix = ChannelStore.normalize(typed);
        long wanted = ChannelStore.numeric(prefix);
        int best = -1;
        long bestNumber = Long.MAX_VALUE;
        boolean bestStarts = false;
        for (int i = 0; i < channels.size(); i++) {
            long number = ChannelStore.numeric(channels.get(i).number);
            if (number == wanted) {
                return i;
            }
            boolean starts = ChannelStore.normalize(channels.get(i).number).startsWith(prefix);
            if (starts && (!bestStarts || number < bestNumber)
                    || !bestStarts && !starts && number > wanted && number < bestNumber) {
                best = i;
                bestNumber = number;
                bestStarts = starts;
            }
        }
        return best;
    }

    /** The number is complete: auto-tune plays what it found; the next digit starts another number. */
    private void endNumber() {
        Channel focused = grid.hasFocus() ? grid.current() : null;
        Channel channel = tuneAt != 0 && dialed != null && focused != null
                && FavouriteLists.item(dialed).equals(FavouriteLists.item(focused)) ? focused : null;
        cancelNumber();
        if (channel != null) {
            tune(channel);
        }
    }

    /** Redraws the seconds left before auto-tune, once a second. */
    private void countdown() {
        if (tuneAt == 0) {
            return;
        }
        updateShelf();
        if (tuneAt - SystemClock.uptimeMillis() > 1000) {
            handler.postDelayed(countdown, 1000);
        }
    }

    /** Forgets the number typed and any auto-tune; focus stays where the number put it. */
    private void cancelNumber() {
        handler.removeCallbacks(endNumber);
        handler.removeCallbacks(countdown);
        boolean typing = digits.length() > 0 || tuneAt != 0;
        digits.setLength(0);
        dialed = null;
        tuneAt = 0;
        if (typing) {
            showEntry();
            updateShelf();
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

    /** The tab's channels: a list in its order, recent newest first, all, a range, or a genre or group. */
    private List<Channel> tabChannels(Tab tab) {
        if (tab.kind == TAB_FAVOURITES) {
            FavouriteLists.ChannelList list = FavouriteLists.find(activity, tab.key);
            return list == null ? Collections.emptyList() : FavouriteLists.channels(activity, list.items, false);
        }
        if (source != null) {
            switch (tab.kind) {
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
        if (tab.kind == TAB_RANGE) {
            return ChannelStore.inRange(activity, tab.key);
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

    /** The source's channels among these keys (recent ones), in order; unloaded ones are left out. */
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

    /** Shows a tab's channels, focused at one of them if it's listed, else the first. */
    private void showGenre(int index, Channel focus) {
        genre = index;
        cancelNumber();
        if (isSearch()) {
            gridFrame.setVisibility(View.GONE);
            search.root.setVisibility(View.VISIBLE);
            search.activate();
            styleChips();
            scrollToChip();
            showEntry();
            updateShelf();
            return;
        }
        search.deactivate();
        search.root.setVisibility(View.GONE);
        gridFrame.setVisibility(View.VISIBLE);
        List<Channel> channels = tabChannels(strip.get(index));
        grid.setShowSources(strip.get(index).kind == TAB_FAVOURITES && spansSources(channels));
        showChannels(channels, focus != null ? Math.max(0, indexOfChannel(channels, focus)) : 0);
        styleChips();
        scrollToChip();
        showEntry();
    }

    /** Whether the channels come from more than one source, so cards and the header name theirs. */
    static boolean spansSources(List<Channel> channels) {
        String first = null;
        for (Channel channel : channels) {
            String id = channel.iptv != null ? channel.iptv.sourceId : "";
            if (first == null) {
                first = id;
            } else if (!first.equals(id)) {
                return true;
            }
        }
        return false;
    }

    /** The same channel in the list (by number for Airtel, key for IPTV), or -1. */
    static int indexOfChannel(List<Channel> channels, Channel channel) {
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

    /**
     * Shows the list, or why it is empty. Focus in the body moves across before what held it
     * goes, so it never falls to the source chip on the way (a list that loads, or empties).
     */
    private void showChannels(List<Channel> channels, int focus) {
        if (channels.isEmpty()) {
            boolean gridHadFocus = grid.hasFocus();
            describeEmpty(strip.get(genre));
            emptyBox.setVisibility(View.VISIBLE);
            if (gridHadFocus) {
                focusEmptyAction();
            }
            grid.setChannels(channels, focus);
        } else {
            boolean emptyHadFocus = emptyBox.hasFocus();
            grid.setChannels(channels, focus);
            if (emptyHadFocus) {
                grid.focusCurrent();
            }
            emptyBox.setVisibility(View.GONE);
        }
        updateShelf();
    }

    /** Why the list is empty, and up to two things to do about it. */
    private void describeEmpty(Tab tab) {
        String name = sourceName();
        FavouriteLists.ChannelList list = tab.kind == TAB_FAVOURITES ? FavouriteLists.find(activity, tab.key) : null;
        if (list != null && !list.items.isEmpty()) {
            int count = list.items.size();
            showEmpty(R.drawable.ic_star, "Nothing to show in " + list.name,
                    "Its " + (count == 1 ? "channel is" : count + " channels are") + " from sources that are off,"
                            + " signed out or still loading.",
                    "Browse all channels", this::showAllChannels, null, null);
        } else if (tab.kind == TAB_FAVOURITES) {
            showEmpty(R.drawable.ic_star, "No channels in " + tab.name + " yet",
                    "Hold OK on any channel to add it to a list. Menu here renames, moves or deletes the list.",
                    "Browse all channels", this::showAllChannels, null, null);
        } else if (tab.kind == TAB_RECENT) {
            showEmpty(R.drawable.ic_channels, "Nothing watched yet",
                    "Channels you watch from " + (source == null ? "TV Home" : name) + " show up here, newest first.",
                    "Browse all channels", this::showAllChannels, null, null);
        } else if (source == null && !AirtelTv.isAirtelBox(activity)) {
            showEmpty(R.drawable.ic_add, "No channel source yet",
                    "Add an M3U playlist, Xtream Codes account or Stalker portal, or sign in to a TV"
                            + " provider such as SunNXT, JioTV, Tata Play, ZEE5 or JioHotstar.",
                    "Add source", () -> SettingsDialog.openIptvSources(activity, this::settingsChanged),
                    "Add a TV provider", () -> SettingsDialog.openTvProviders(activity, this::settingsChanged));
        } else if (source == null) {
            showEmpty(R.drawable.ic_channels, "No Airtel channels yet",
                    "Airtel lists its channels once its Live TV app has run on this box, and TV Home"
                            + " needs permission to read TV listings.",
                    "Switch source", this::showSourcePicker, "Try again", this::retryAirtel);
        } else if (tab.kind == TAB_MORE) {
            int groups = IptvStore.groups(activity, source.id).size();
            showEmpty(R.drawable.ic_channels, "Pick a group",
                    name + " has " + groups + " groups; the first " + MAX_GROUP_CHIPS + " are tabs.",
                    "Pick a group", this::showGroupPicker, null, null);
        } else if (tab.kind == TAB_LIST && !IptvStore.channels(activity, source.id).isEmpty()) {
            showEmpty(R.drawable.ic_channels, "No channels in " + tab.name, name + " lists none in this group now.",
                    "Browse all channels", this::showAllChannels, null, null);
        } else {
            String status = IptvStore.status(activity, source.id);
            if (source.id.equals(refreshingId) || IptvStore.loading(activity, source.id)) {
                showEmpty(R.drawable.ic_channels, "Loading " + name + "…",
                        "Getting the channel list. A big playlist can take a moment.",
                        "Switch source", this::showSourcePicker, null, null);
            } else {
                showEmpty(R.drawable.ic_channels, "No channels from " + name,
                        status.isEmpty() || status.equals("Not loaded yet") ? "The channel list is empty." : status,
                        "Refresh", this::refreshSource, "Source settings", this::openSourceSettings);
            }
        }
    }

    private void showEmpty(int icon, String title, String text, String first, Runnable firstAction,
            String second, Runnable secondAction) {
        emptyIcon.setImageResource(icon);
        emptyTitle.setText(title);
        emptyText.setText(text);
        String[] labels = {first, second};
        Runnable[] actions = {firstAction, secondAction};
        for (int i = 0; i < 2; i++) {
            emptyActions[i] = actions[i];
            emptyButtons[i].setText(labels[i]);
            emptyButtons[i].setVisibility(labels[i] != null ? View.VISIBLE : View.GONE);
        }
    }

    private boolean focusEmptyAction() {
        return emptyBox.getVisibility() == View.VISIBLE && gridFrame.getVisibility() == View.VISIBLE
                && emptyButtons[0].getVisibility() == View.VISIBLE && emptyButtons[0].requestFocus();
    }

    private void showAllChannels() {
        showGenre(allIndex(), null);
        refocusBody();
    }

    /** Asks the TV provider for Airtel's list again (it may have synced since). */
    private void retryAirtel() {
        ChannelStore.refresh();
        fillStrip();
        showGenre(allIndex(), null);
        if (ChannelStore.all(activity).isEmpty()) {
            showToast("Airtel TV still lists no channels"); // focus stays on Try again
        } else {
            refocusBody();
        }
    }

    private void openSourceSettings() {
        if (source != null && source.isProvider()) {
            SettingsDialog.openTvProvider(activity, this::settingsChanged, source.type);
        } else {
            SettingsDialog.openIptvSources(activity, this::settingsChanged);
        }
    }

    /**
     * Settings opened from here sit above the browser, so BACK returns to it. When they close
     * having changed something: Home rebuilds once the browser closes, sources show again, and a
     * new theme or accent reopens the browser on the same tab, since its colours are set once.
     */
    private void settingsChanged() {
        changed = true;
        if (!dialog.isShowing()) {
            return;
        }
        Theme now = Theme.current(activity);
        if (!now.id.equals(theme.id) || now.accent != theme.accent) {
            String tab = strip.get(genre).name;
            dialog.dismiss();
            show(activity, tab, onChanged);
        } else {
            iptvChanged();
        }
    }

    private void tune(Channel channel) {
        cancelNumber();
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

    private static String title(Channel channel) {
        return channel.name.isEmpty() ? "Channel " + channel.number : channel.name;
    }

    /** Holding OK on a card: on a list's tab it leaves that list, elsewhere it picks the lists to be in. */
    private void hold(Channel channel) {
        Tab tab = strip.get(genre);
        if (isSearch() || tab.kind != TAB_FAVOURITES) {
            showListPicker(channel);
            return;
        }
        // The channel leaves the list: the next one takes its place under focus.
        int index = Math.max(0, indexOfChannel(grid.channels(), channel));
        FavouriteLists.ChannelList list = FavouriteLists.find(activity, tab.key);
        String item = FavouriteLists.item(channel);
        if (list == null || !list.items.contains(item)) {
            return;
        }
        FavouriteLists.toggle(activity, list.id, item);
        changed = true;
        List<Channel> after = tabChannels(tab);
        showChannels(after, Math.min(index, after.size() - 1));
        grid.refreshFavourites();
        refocusBody();
        showToast("Removed " + title(channel) + " from " + list.name);
    }

    /**
     * A checklist of the user's lists with the channel's ticked: OK adds it to a list or takes it
     * out, staying open for the next; New list makes one holding it. BACK closes.
     */
    private void showListPicker(Channel channel) {
        List<FavouriteLists.ChannelList> lists = FavouriteLists.all(activity);
        String item = FavouriteLists.item(channel);
        List<String> labels = new ArrayList<>();
        boolean[] ticks = new boolean[lists.size()];
        for (int i = 0; i < lists.size(); i++) {
            labels.add(lists.get(i).name);
            ticks[i] = lists.get(i).items.contains(item);
        }
        labels.add("New list…");
        menu(activity, title(channel), "OK adds it to a list or takes it out", null, labels, null, null, -1, ticks,
                i -> {
                    if (i < lists.size()) {
                        FavouriteLists.toggle(activity, lists.get(i).id, item);
                        listsChanged();
                        return;
                    }
                    promptName("New list", "", null, name -> {
                        FavouriteLists.create(activity, name, item);
                        listsChanged();
                        showToast("★  Added " + title(channel) + " to " + name);
                    });
                });
    }

    /** After the lists or what they hold changed: the tabs, the stars and the header follow. */
    private void listsChanged() {
        changed = true;
        fillStrip();
        styleChips();
        if (strip.get(genre).kind == TAB_FAVOURITES) {
            showGenre(genre, grid.current()); // its name or channels changed
        }
        grid.refreshFavourites();
        search.refresh();
        updateShelf();
    }

    /** Menu on a list's tab: a new list, or rename, move or delete this one (never the last). */
    private void showListMenu(Tab tab) {
        FavouriteLists.ChannelList list = FavouriteLists.find(activity, tab.key);
        if (list == null) {
            return;
        }
        boolean several = FavouriteLists.all(activity).size() > 1;
        List<String> labels = new ArrayList<>();
        List<String> details = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        labels.add("New list");
        details.add("An empty list with its own tab");
        actions.add(() -> promptName("New list", "", null, name -> {
            String id = FavouriteLists.create(activity, name, null);
            listsChanged();
            showGenre(indexOfTab(new Tab(TAB_FAVOURITES, null, id)), null);
            tabs.requestFocus();
        }));
        labels.add("Rename");
        details.add("Now “" + list.name + "”");
        actions.add(() -> promptName("Rename list", list.name, list.id, name -> {
            FavouriteLists.rename(activity, list.id, name);
            listsChanged();
        }));
        if (several) {
            labels.add("Move list");
            details.add("LEFT and RIGHT move its tab, OK saves");
            actions.add(() -> startListMove(list.id));
            labels.add("Delete list");
            details.add("Its channels stay in their sources and other lists");
            actions.add(() -> confirmDelete(list));
        }
        int count = list.items.size();
        menu(activity, list.name, count + (count == 1 ? " channel" : " channels")
                + (list == FavouriteLists.first(activity) ? "  ·  First: Home's Live TV row" : ""),
                labels, details, -1, i -> actions.get(i).run());
    }

    private void confirmDelete(FavouriteLists.ChannelList list) {
        menu(activity, "Delete " + list.name + "?", "Its channels stay in their sources and your other lists.",
                Arrays.asList("Delete " + list.name, "Keep it"), null, 1, i -> {
                    if (i != 0) {
                        return;
                    }
                    FavouriteLists.delete(activity, list.id);
                    listsChanged();
                    showGenre(Math.min(genre, indexOfKind(TAB_RECENT) - 1), null);
                    tabs.requestFocus();
                    showToast("Deleted " + list.name);
                });
    }

    /** LEFT and RIGHT on the tabs now carry this list's tab among the lists, until OK or BACK. */
    private void startListMove(String id) {
        listOrder = new ArrayList<>(FavouriteLists.all(activity));
        movingList = id;
        fillStrip();
        styleChips();
        tabs.requestFocus();
        updateShelf();
    }

    private void moveList(int step) {
        int from = -1;
        for (int i = 0; i < listOrder.size(); i++) {
            if (listOrder.get(i).id.equals(movingList)) {
                from = i;
            }
        }
        int to = from + step;
        if (from < 0 || to < 0 || to >= listOrder.size()) {
            return;
        }
        Collections.swap(listOrder, from, to);
        fillStrip();
        genre = indexOfTab(new Tab(TAB_FAVOURITES, null, movingList));
        styleChips();
        scrollToChip();
    }

    /** OK keeps the new order, BACK the old; the list's tab stays selected either way. */
    private void endListMove(boolean save) {
        if (save) {
            List<String> ids = new ArrayList<>();
            for (FavouriteLists.ChannelList list : listOrder) {
                ids.add(list.id);
            }
            FavouriteLists.setOrder(activity, ids);
            changed = true;
        }
        String id = movingList;
        listOrder = null;
        movingList = null;
        fillStrip();
        showGenre(indexOfTab(new Tab(TAB_FAVOURITES, null, id)), null);
        tabs.requestFocus();
    }

    /** OK saves the lifted card's new place in the list, BACK puts it back. */
    private void endMove(boolean save) {
        Tab tab = strip.get(genre);
        Channel moved = grid.current();
        List<Channel> order = grid.endMove(save);
        if (order != null && tab.kind == TAB_FAVOURITES) {
            List<String> items = new ArrayList<>();
            for (Channel channel : order) {
                items.add(FavouriteLists.item(channel));
            }
            FavouriteLists.reorder(activity, tab.key, items);
            changed = true;
            showGenre(genre, moved);
            grid.focusCurrent();
        }
        updateShelf();
    }

    private void showToast(String text) {
        if (toast != null) {
            toast.cancel();
        }
        toast = Toast.makeText(activity, text, Toast.LENGTH_SHORT);
        toast.show();
    }

    /** Home's options for an IPTV channel tile: watch it, move it along the favourites, or add or remove it. */
    static void showIptvMenu(Activity activity, IptvChannel channel, Runnable onChanged) {
        IptvSource source = IptvStore.source(activity, channel.sourceId);
        AppMenu.showFavourite(activity, channel.key(), channel.name.isEmpty() ? "Channel " + channel.number : channel.name,
                source != null ? source.label() : null, () -> IptvPlayer.play(activity, channel), onChanged);
    }

    // --- Shelf -----------------------------------------------------------------------------------

    /** Names what has focus: the source chip, a channel, the search, or the list a tab shows. */
    private void updateShelf() {
        if (strip.isEmpty()) {
            return;
        }
        if (sourceChip.isFocused()) {
            setShelf("Channel source", sourceName(), sourceStatus() + "  ·  OK or Menu picks another");
            showNow(null);
            return;
        }
        Tab tab = strip.get(genre);
        if (listOrder != null) {
            setShelf("Moving list", tab.name.replaceAll("^‹ +| +›$", ""),
                    "LEFT and RIGHT move it  ·  OK saves  ·  BACK cancels");
            showNow(null);
            return;
        }
        Channel channel = isSearch() ? search.focusedChannel() : grid.hasFocus() ? grid.current() : null;
        if (channel != null && grid.moving()) {
            setShelf("Moving  ·  " + (grid.channels().indexOf(channel) + 1) + " of " + grid.channels().size(),
                    title(channel), "LEFT RIGHT UP DOWN move it  ·  OK saves  ·  BACK cancels");
            showNow(null);
            return;
        }
        if (channel != null) {
            showChannel(channel);
            return;
        }
        showNow(null);
        if (isSearch()) {
            setShelf("Search", search.scopeName(), search.countLine());
            return;
        }
        int count = grid.channels().size();
        String size = count == 0 ? "No channels" : count + (count == 1 ? " channel" : " channels");
        String title = ChannelStore.ALL.equals(tab.name) ? "All channels"
                : tab.kind == TAB_RECENT ? "Recently watched"
                : tab.kind == TAB_MORE ? (pickedGroup != null ? groupName(pickedGroup) : "More groups")
                : tab.name;
        String hint = tab.kind == TAB_FAVOURITES ? "Menu for list options"
                : count == 0 ? null : tab.kind == TAB_RECENT ? "Newest first" : "Type a number to jump to a channel";
        setShelf(tab.kind == TAB_FAVOURITES ? "Your list" : sourceName(), title, hint == null ? size : size + "  ·  " + hint);
    }

    /** The focused channel: number and group above its name, then catch-up and the lists it is in. */
    private void showChannel(Channel channel) {
        List<String> kind = new ArrayList<>();
        if (!channel.number.isEmpty()) {
            kind.add(channel.number);
        }
        if (!channel.genres.isEmpty()) {
            kind.add(TextUtils.join(", ", channel.genres));
        }
        if (isSearch() ? search.spansSources() : strip.get(genre).kind == TAB_FAVOURITES) {
            kind.add(channel.iptv == null ? "Airtel TV" : sourceName(activity, channel.iptv.sourceId));
        }
        if (isSearch() && search.matchLine(channel) != null) {
            kind.add(search.matchLine(channel));
        }
        List<String> detail = new ArrayList<>();
        if (tuneAt != 0 && channel == dialed) {
            detail.add("Tuning in " + Math.max(1, (tuneAt - SystemClock.uptimeMillis() + 999) / 1000) + " s");
            detail.add("BACK cancels");
            setShelf(TextUtils.join("  ·  ", kind), title(channel), TextUtils.join("  ·  ", detail));
            showNow(channel);
            return;
        }
        int days = channel.iptv != null ? IptvStore.catchupDays(activity, channel.iptv) : 0;
        if (days > 0) {
            detail.add("Catch-up " + days + (days == 1 ? " day" : " days"));
        }
        Tab tab = strip.get(genre);
        if (!isSearch() && tab.kind == TAB_FAVOURITES) {
            detail.add("Hold OK removes it  ·  Menu moves it");
        } else {
            String item = FavouriteLists.item(channel);
            List<String> in = new ArrayList<>();
            for (FavouriteLists.ChannelList list : FavouriteLists.all(activity)) {
                if (list.items.contains(item)) {
                    in.add(list.name);
                }
            }
            detail.add(in.isEmpty() ? "Hold OK to add to a list" : "★ " + TextUtils.join(", ", in) + "  ·  Hold OK for lists");
        }
        setShelf(TextUtils.join("  ·  ", kind), title(channel), TextUtils.join("  ·  ", detail));
        showNow(channel);
    }

    private void setShelf(String kind, String title, String detail) {
        shelfKind.setText(kind);
        shelfTitle.setText(title);
        shelfDetail.setText(detail);
    }

    /** The On now panel for channel (null hides it): from the cache, else once focus rests on it. */
    private void showNow(Channel channel) {
        handler.removeCallbacks(loadGuide);
        guideChannel = channel;
        Guide guide = channel == null ? null : guides.get(guideKey(channel));
        if (guide != null && guide.fresh(System.currentTimeMillis())) {
            render(guide);
            return;
        }
        nowPanel.setVisibility(View.INVISIBLE);
        if (channel != null) {
            handler.postDelayed(loadGuide, GUIDE_DELAY_MS);
        }
    }

    /** Looks up the focused channel's guide on the worker; the panel shows it if focus is still there. */
    private void loadGuide() {
        Channel channel = guideChannel;
        if (channel == null || !dialog.isShowing()) {
            return;
        }
        String key = guideKey(channel);
        wantedGuide = key;
        Context app = activity.getApplicationContext();
        long dayStart = dayStart(System.currentTimeMillis());
        GUIDE.execute(() -> {
            if (!key.equals(wantedGuide)) {
                return; // focus moved on before its turn
            }
            Guide guide;
            try {
                guide = channel.iptv != null
                        ? new Guide(IptvStore.programmes(app, channel.iptv, dayStart), null, false, dayStart)
                        : new Guide(Collections.emptyList(), ChannelStore.nowShowing(app, channel.number), true,
                                dayStart);
            } catch (IOException | RuntimeException e) {
                // No guide for now (still downloading, signed out, offline): asked again a little later.
                guide = new Guide(Collections.emptyList(), null, channel.iptv == null, dayStart);
                guide.failed = true;
            }
            Guide loaded = guide;
            handler.post(() -> {
                guides.put(key, loaded);
                if (dialog.isShowing() && guideChannel != null && key.equals(guideKey(guideChannel))) {
                    render(loaded);
                }
            });
        });
    }

    /** What is on now (title, a progress bar, time left) and next; hidden without a programme now. */
    private void render(Guide guide) {
        long now = System.currentTimeMillis();
        if (digits.length() > 0) {
            nowPanel.setVisibility(View.INVISIBLE); // the number being typed shows there
            return;
        }
        if (guide.airtel != null) {
            nowTitle.setText(guide.airtel); // "Title, until 21:30"
            nowBar.setVisibility(View.INVISIBLE);
            nowNext.setText("");
            nowPanel.setVisibility(View.VISIBLE);
            return;
        }
        Programme current = null;
        Programme next = null;
        for (Programme programme : guide.programmes) {
            if (programme.live(now)) {
                current = programme;
            } else if (programme.start >= now) {
                next = programme;
                break;
            }
        }
        if (current == null) {
            nowPanel.setVisibility(View.INVISIBLE);
            return;
        }
        nowTitle.setText(current.title.isEmpty() ? "Until " + time(current.end) : current.title);
        float done = (now - current.start) / (float) Math.max(1, current.end - current.start);
        nowProgress.setLevel(Math.round(10000 * Math.max(0f, Math.min(1f, done))));
        nowBar.setVisibility(View.VISIBLE);
        String left = timeLeft(current.end - now);
        nowNext.setText(next == null ? left : left + "  ·  Next " + time(next.start) + "  "
                + (next.title.isEmpty() ? "" : next.title));
        nowPanel.setVisibility(View.VISIBLE);
    }

    private static String guideKey(Channel channel) {
        return channel.iptv != null ? channel.iptv.key() : "airtel/" + channel.number;
    }

    /** Local midnight at the start of the day holding millis. */
    private static long dayStart(long millis) {
        Calendar day = Calendar.getInstance();
        day.setTimeInMillis(millis);
        day.set(Calendar.HOUR_OF_DAY, 0);
        day.set(Calendar.MINUTE, 0);
        day.set(Calendar.SECOND, 0);
        day.set(Calendar.MILLISECOND, 0);
        return day.getTimeInMillis();
    }

    /** As Home's clock shows it, 12 or 24 hours. */
    private String time(long millis) {
        return DateFormat.format(clock24h ? "HH:mm" : "h:mm a", millis).toString();
    }

    /** "25 min left", "1 h 5 min left". */
    private static String timeLeft(long millis) {
        long minutes = Math.max(1, (millis + 59_999) / 60_000);
        if (minutes < 60) {
            return minutes + " min left";
        }
        return minutes / 60 + " h" + (minutes % 60 > 0 ? " " + minutes % 60 + " min" : "") + " left";
    }

    /** A channel's guide as looked up: today's programmes for IPTV, Airtel's now-showing line. */
    private static final class Guide {

        /** Oldest first; empty without a guide. */
        final List<Programme> programmes;
        /** Airtel's "Title, until 21:30", or null. */
        final String airtel;
        final boolean airtelChannel;
        final long dayStart;
        final long loadedAt = System.currentTimeMillis();
        /** The lookup threw: a first guide download still running, say. */
        boolean failed;

        Guide(List<Programme> programmes, String airtel, boolean airtelChannel, long dayStart) {
            this.programmes = programmes != null ? programmes : Collections.emptyList();
            this.airtel = airtel;
            this.airtelChannel = airtelChannel;
            this.dayStart = dayStart;
        }

        boolean fresh(long now) {
            if (failed) {
                return now - loadedAt < GUIDE_RETRY_MS;
            }
            return airtelChannel ? now - loadedAt < AIRTEL_GUIDE_MS : dayStart == dayStart(now);
        }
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

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Tab)) {
                return false;
            }
            Tab other = (Tab) o;
            return kind == other.kind && TextUtils.equals(name, other.name) && TextUtils.equals(key, other.key);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(new Object[]{kind, name, key});
        }
    }

    /**
     * The strip for the source shown: Search, the user's lists, Recent, a divider, then All, the
     * number ranges and genres, or All and groups. The selected tab stays selected; the chips are
     * only rebuilt when the tabs change.
     */
    private void fillStrip() {
        Tab selected = strip.isEmpty() ? null : strip.get(genre);
        List<Tab> next = new ArrayList<>();
        next.add(new Tab(TAB_SEARCH, SEARCH, null));
        for (FavouriteLists.ChannelList list : listOrder != null ? listOrder : FavouriteLists.all(activity)) {
            // A list being moved wears arrows that say which way it can go.
            next.add(new Tab(TAB_FAVOURITES, list.id.equals(movingList) ? "‹  " + list.name + "  ›" : list.name,
                    list.id));
        }
        next.add(new Tab(TAB_RECENT, RECENT, null));
        if (source == null) {
            for (String name : ChannelStore.genres(activity)) {
                next.add(new Tab(TAB_LIST, name, name));
                if (ChannelStore.ALL.equals(name)) {
                    for (ChannelStore.Range range : ChannelStore.ranges(activity)) {
                        next.add(new Tab(TAB_RANGE, range.name, range.name));
                    }
                }
            }
        } else {
            next.add(new Tab(TAB_ALL, ChannelStore.ALL, null));
            List<String> groups = IptvStore.groups(activity, source.id);
            for (int i = 0; i < Math.min(groups.size(), MAX_GROUP_CHIPS); i++) {
                next.add(new Tab(TAB_LIST, groupName(groups.get(i)), groups.get(i)));
            }
            if (groups.size() > MAX_GROUP_CHIPS) {
                next.add(new Tab(TAB_MORE, pickedGroup != null ? groupName(pickedGroup) + "  ▾"
                        : "More groups  ▾", null));
            }
        }
        if (next.equals(strip)) {
            return;
        }
        strip.clear();
        strip.addAll(next);
        int kept = selected == null ? -1 : indexOfTab(selected);
        genre = kept >= 0 ? kept : Math.min(genre, next.size() - 1);
        chips.removeAllViews();
        chipViews.clear();
        ColorStateList colours = new ColorStateList(
                new int[][]{{android.R.attr.state_activated}, {android.R.attr.state_selected}, {}},
                new int[]{theme.onAccent, theme.text, theme.textSecondary});
        for (Tab tab : strip) {
            TextView chip = text(tab.name, 16, theme.textSecondary, MEDIUM);
            chip.setTextColor(colours);
            chip.setMaxWidth(px(260));
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(px(16), 0, px(16), 0);
            chip.setBackground(tabBackground());
            if (tab.kind == TAB_SEARCH) {
                Drawable icon = activity.getDrawable(R.drawable.ic_search).mutate();
                icon.setBounds(0, 0, px(18), px(18));
                chip.setCompoundDrawablesRelative(icon, null, null, null);
                chip.setCompoundDrawablePadding(px(8));
                chip.setCompoundDrawableTintList(colours);
            }
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(WRAP, px(40));
            params.rightMargin = px(8);
            chips.addView(chip, params);
            chipViews.add(chip);
            if (tab.kind == TAB_RECENT) {
                // Your lists, then the source's.
                View divider = new View(activity);
                divider.setBackgroundColor(theme.outline);
                LinearLayout.LayoutParams dividerParams = new LinearLayout.LayoutParams(px(1), px(24));
                dividerParams.leftMargin = px(6);
                dividerParams.rightMargin = px(14);
                chips.addView(divider, dividerParams);
            }
        }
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

    private int indexOfKind(int kind) {
        for (int i = 0; i < strip.size(); i++) {
            if (strip.get(i).kind == kind) {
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
        if (source == null) {
            return;
        }
        List<String> groups = IptvStore.groups(activity, source.id);
        List<String> names = new ArrayList<>(groups.size());
        for (String group : groups) {
            names.add(groupName(group));
        }
        Tab tab = strip.get(genre);
        String current = tab.kind == TAB_MORE ? pickedGroup : tab.key;
        menu(activity, "Groups in " + sourceName(), groups.size() + " groups", names, null,
                current != null ? groups.indexOf(current) : -1, i -> {
                    String group = groups.get(i);
                    int chip = i < MAX_GROUP_CHIPS ? indexOfTab(new Tab(TAB_LIST, null, group)) : -1;
                    if (chip < 0) {
                        pickedGroup = group;
                        fillStrip();
                        chip = strip.size() - 1;
                    }
                    showGenre(chip, null);
                    refocusBody();
                });
    }

    // --- Views -----------------------------------------------------------------------------------

    /** The shelf on the left; at the right, what is on now on the focused channel, or the number being typed. */
    private View header() {
        LinearLayout header = new LinearLayout(activity);
        header.setPadding(side, 0, side, 0);

        LinearLayout shelf = new LinearLayout(activity);
        shelf.setOrientation(LinearLayout.VERTICAL);
        // Full width and one line each, so new text only redraws them, with no layout pass.
        shelf.addView(shelfKind, new LinearLayout.LayoutParams(MATCH, WRAP));
        shelf.addView(shelfTitle, new LinearLayout.LayoutParams(MATCH, WRAP));
        shelf.addView(shelfDetail, new LinearLayout.LayoutParams(MATCH, WRAP));
        header.addView(shelf, new LinearLayout.LayoutParams(0, WRAP, 1));

        FrameLayout right = new FrameLayout(activity);
        nowPanel.setOrientation(LinearLayout.VERTICAL);
        TextView nowKind = text("On now", 12, theme.accentText, MEDIUM);
        nowKind.setAllCaps(true);
        nowKind.setLetterSpacing(0.16f);
        nowPanel.addView(nowKind, new LinearLayout.LayoutParams(MATCH, WRAP));
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(MATCH, WRAP);
        titleParams.topMargin = px(2);
        nowPanel.addView(nowTitle, titleParams);
        nowBar.setBackground(new LayerDrawable(new Drawable[]{rounded(theme.mutedFill, 2), nowProgress}));
        LinearLayout.LayoutParams barParams = new LinearLayout.LayoutParams(MATCH, px(3));
        barParams.topMargin = px(7);
        barParams.bottomMargin = px(6);
        nowPanel.addView(nowBar, barParams);
        nowPanel.addView(nowNext, new LinearLayout.LayoutParams(MATCH, WRAP));
        nowPanel.setVisibility(View.INVISIBLE);
        right.addView(nowPanel, new FrameLayout.LayoutParams(MATCH, WRAP));
        entry.setFontFeatureSettings("tnum");
        entry.setSingleLine(false);
        entry.setMaxLines(2);
        entry.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        entry.setVisibility(View.INVISIBLE);
        right.addView(entry, new FrameLayout.LayoutParams(MATCH, MATCH));
        LinearLayout.LayoutParams rightParams = new LinearLayout.LayoutParams(px(NOW_WIDTH_DP), WRAP);
        rightParams.leftMargin = px(24);
        header.addView(right, rightParams);
        return header;
    }

    /** The source chip, a divider, then the tab strip running to the screen's right edge. */
    private View tabRow() {
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setClipChildren(false); // the focused source chip's zoom

        sourceChip.setGravity(Gravity.CENTER);
        sourceChip.setPadding(px(16), 0, px(14), 0);
        sourceChip.setMaxWidth(px(260));
        sourceChip.setFocusable(true);
        sourceChip.setClickable(true);
        sourceChip.setDefaultFocusHighlightEnabled(false);
        int radius = Math.min(theme.cornerRadiusDp, 20);
        GradientDrawable resting = rounded(theme.raised, radius);
        resting.setStroke(px(1), theme.outline);
        sourceChip.setBackground(states(rounded(theme.accent, radius), resting));
        sourceChip.setTextColor(new ColorStateList(new int[][]{{android.R.attr.state_focused}, {}},
                new int[]{theme.onAccent, theme.text}));
        sourceChip.setOnClickListener(v -> showSourcePicker());
        sourceChip.setOnFocusChangeListener((v, hasFocus) -> zoom(v, hasFocus));
        sourceChip.setOnKeyListener((v, keyCode, event) -> {
            if (keyCode != KeyEvent.KEYCODE_DPAD_DOWN) {
                return false;
            }
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                enterBody();
            }
            return true;
        });
        LinearLayout.LayoutParams chipParams = new LinearLayout.LayoutParams(WRAP, px(40));
        chipParams.leftMargin = side;
        row.addView(sourceChip, chipParams);

        View divider = new View(activity);
        divider.setBackgroundColor(theme.outline);
        LinearLayout.LayoutParams dividerParams = new LinearLayout.LayoutParams(px(1), px(24));
        dividerParams.leftMargin = px(14);
        dividerParams.rightMargin = px(6);
        row.addView(divider, dividerParams);

        buildTabs();
        row.addView(tabs, new LinearLayout.LayoutParams(0, MATCH, 1));
        return row;
    }

    /** The empty list's icon, title, explanation and up to two buttons. */
    private View emptyState() {
        emptyBox.setOrientation(LinearLayout.VERTICAL);
        emptyBox.setGravity(Gravity.CENTER);
        emptyBox.setPadding(side, 0, side, px(56));
        emptyBox.setVisibility(View.GONE);
        emptyIcon.setColorFilter(theme.textSecondary);
        emptyIcon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        emptyBox.addView(emptyIcon, new LinearLayout.LayoutParams(px(36), px(36)));
        emptyTitle.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(WRAP, WRAP);
        titleParams.topMargin = px(12);
        emptyBox.addView(emptyTitle, titleParams);
        emptyText.setSingleLine(false);
        emptyText.setMaxLines(3);
        emptyText.setGravity(Gravity.CENTER);
        emptyText.setMaxWidth(px(600));
        emptyText.setLineSpacing(px(3), 1f);
        LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(WRAP, WRAP);
        textParams.topMargin = px(6);
        emptyBox.addView(emptyText, textParams);
        LinearLayout buttons = new LinearLayout(activity);
        buttons.setGravity(Gravity.CENTER);
        for (int i = 0; i < 2; i++) {
            int index = i;
            TextView button = text("", 16, theme.text, MEDIUM);
            button.setGravity(Gravity.CENTER);
            button.setPadding(px(22), 0, px(22), 0);
            button.setFocusable(true);
            button.setClickable(true);
            button.setDefaultFocusHighlightEnabled(false);
            button.setBackground(buttonBackground());
            button.setOnClickListener(v -> {
                if (emptyActions[index] != null) {
                    emptyActions[index].run();
                }
            });
            // UP to the tabs; nothing beside or below, so LEFT and RIGHT can't wander to the tab row.
            button.setOnKeyListener((v, keyCode, event) -> {
                if (event.getAction() != KeyEvent.ACTION_DOWN) {
                    return false;
                }
                switch (keyCode) {
                    case KeyEvent.KEYCODE_DPAD_UP:
                        tabs.requestFocus();
                        return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN:
                        return true;
                    case KeyEvent.KEYCODE_DPAD_LEFT:
                        return index == 0;
                    case KeyEvent.KEYCODE_DPAD_RIGHT:
                        return index == 1 || emptyButtons[1].getVisibility() != View.VISIBLE;
                    default:
                        return false;
                }
            });
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(WRAP, px(44));
            params.leftMargin = px(8);
            params.rightMargin = px(8);
            buttons.addView(button, params);
            emptyButtons[i] = button;
        }
        LinearLayout.LayoutParams buttonsParams = new LinearLayout.LayoutParams(WRAP, WRAP);
        buttonsParams.topMargin = px(20);
        emptyBox.addView(buttons, buttonsParams);
        return emptyBox;
    }

    /**
     * "CH 75_" as on Home, at the header's right while a number is typed: small accent "CH", the
     * digits, a faint slot while more may follow; under it, when no channel has that number, the
     * one found instead.
     */
    private void showEntry() {
        boolean typing = digits.length() > 0 && !strip.isEmpty() && !isSearch();
        entry.setVisibility(typing ? View.VISIBLE : View.INVISIBLE);
        if (!typing) {
            return;
        }
        nowPanel.setVisibility(View.INVISIBLE);
        SpannableStringBuilder typed = new SpannableStringBuilder("CH ");
        typed.setSpan(new RelativeSizeSpan(0.4f), 0, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        typed.setSpan(new ForegroundColorSpan(theme.accentText), 0, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        typed.append(digits);
        if (digits.length() < MAX_DIGITS) {
            typed.append("_", new ForegroundColorSpan(Theme.blend(theme.textSecondary, theme.surface, 0.5f)),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        String note = dialed == null ? "No channel that high here"
                : !ChannelStore.normalize(dialed.number).startsWith(ChannelStore.normalize(digits.toString()))
                ? "Next up is " + dialed.number : null;
        if (note != null) {
            int start = typed.length();
            typed.append("\n").append(note);
            typed.setSpan(new RelativeSizeSpan(15 / 34f), start, typed.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            typed.setSpan(new ForegroundColorSpan(theme.textSecondary), start, typed.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        entry.setText(typed);
    }

    /**
     * One focusable strip of genre chips: LEFT/RIGHT move the selection rather than focus, so UP
     * from the grid always lands on the selected genre instead of whichever chip is nearest. LEFT
     * from the first goes to the source chip. OK on More groups lists every group.
     */
    private void buildTabs() {
        tabs.setFocusable(true);
        tabs.setDefaultFocusHighlightEnabled(false);
        tabs.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        tabs.setOnFocusChangeListener((v, hasFocus) -> styleChips());
        tabs.setOnKeyListener((v, keyCode, event) -> {
            boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
            int step = keyCode == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : 0;
            if (listOrder != null) {
                // Moving a list: LEFT and RIGHT carry its tab, OK saves; nothing else moves focus.
                if (step != 0 && down) {
                    moveList(step);
                } else if ((keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) && !down) {
                    endListMove(true);
                }
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                if (strip.get(genre).kind != TAB_MORE) {
                    return false;
                }
                if (event.getAction() == KeyEvent.ACTION_UP) {
                    showGroupPicker();
                }
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (down) {
                    enterBody();
                }
                return true;
            }
            if (step == 0) {
                return false;
            }
            if (step < 0 && genre == 0) {
                if (down && event.getRepeatCount() == 0) {
                    sourceChip.requestFocus();
                }
                return true;
            }
            int next = Math.max(0, Math.min(strip.size() - 1, genre + step));
            if (down && next != genre) {
                showGenre(next, null);
            }
            return true;
        });

        tabScroller.setHorizontalScrollBarEnabled(false);
        tabScroller.setOverScrollMode(View.OVER_SCROLL_NEVER);
        tabScroller.setSmoothScrollingEnabled(motion);
        tabScroller.setFocusable(false);
        tabScroller.setPadding(px(6), 0, side, 0); // room for the focused chip's zoom; the right bleeds
        tabScroller.setClipToPadding(false);
        tabScroller.setClipChildren(false);
        chips.setClipChildren(false);
        chips.setGravity(Gravity.CENTER_VERTICAL);
        tabScroller.addView(chips, new FrameLayout.LayoutParams(WRAP, MATCH));
        tabs.addView(tabScroller, new FrameLayout.LayoutParams(MATCH, MATCH));
    }

    /**
     * The selected tab wears a soft fill and an accent bar under its name; while the tabs have
     * focus it turns accent with a small zoom instead. It stays selected while a number is listed,
     * so UP from the results lands on it. Only drawable states change: no layout pass.
     */
    private void styleChips() {
        boolean focused = tabs.isFocused();
        tabs.setContentDescription("Channel tabs, " + strip.get(genre).name + " selected");
        for (int i = 0; i < chipViews.size(); i++) {
            TextView chip = chipViews.get(i);
            boolean selected = i == genre;
            chip.setSelected(selected);
            chip.setActivated(selected && focused);
            zoom(chip, selected && focused);
        }
    }

    /** Zooms a chip in or out; the tag keeps the target, since focus can leave before the scale moves. */
    private void zoom(View view, boolean in) {
        float scale = in && motion ? 1.05f : 1f;
        if (!Float.valueOf(scale).equals(view.getTag()) && (view.getTag() != null || scale != 1f)) {
            view.setTag(scale);
            view.animate().scaleX(scale).scaleY(scale).setDuration(TileView.keyRepeating ? 90 : 150).start();
        }
    }

    /** Scrolls the strip so the selected chip shows whole, clear of the edges. */
    private void scrollToChip() {
        View chip = genre < chipViews.size() ? chipViews.get(genre) : null;
        if (chip == null) {
            return;
        }
        if (tabScroller.getWidth() == 0 || chip.getWidth() == 0) {
            // A strip rebuilt for another source isn't laid out yet.
            tabScroller.post(this::scrollToChip);
            return;
        }
        int left = chips.getLeft() + chip.getLeft() - tabScroller.getPaddingLeft();
        int right = chips.getLeft() + chip.getRight() + tabScroller.getPaddingRight() - tabScroller.getWidth();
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
        view.setEllipsize(TextUtils.TruncateAt.END);
        return view;
    }

    private GradientDrawable rounded(int colour, int radiusDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(colour);
        drawable.setCornerRadius(px(radiusDp));
        return drawable;
    }

    /** A tab chip: accent while the strip has focus on it, a soft fill and an accent bar when selected. */
    private Drawable tabBackground() {
        int radius = Math.min(theme.cornerRadiusDp, 20);
        GradientDrawable bar = rounded(theme.accent, 2);
        LayerDrawable selected = new LayerDrawable(new Drawable[]{rounded(theme.mutedFill, radius), bar});
        selected.setLayerGravity(1, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        selected.setLayerSize(1, px(18), px(3));
        selected.setLayerInsetBottom(1, px(5));
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_activated}, rounded(theme.accent, radius));
        states.addState(new int[]{android.R.attr.state_selected}, selected);
        states.addState(new int[0], new ColorDrawable(Color.TRANSPARENT));
        return states;
    }

    /** A soft pill that takes the accent ring while focused (the empty list's buttons). */
    private Drawable buttonBackground() {
        int radius = Math.min(theme.cornerRadiusDp, 22);
        GradientDrawable normal = rounded(theme.mutedFill, radius);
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
        menu(activity, title, note, null, labels, details, null, checked, null, pick);
    }

    /**
     * The same card with optional section headings before rows (a null entry has none) and dimmed
     * rows that still open, for TV providers that are coming soon. With ticks the first
     * ticks.length rows are a checklist: each shows a tick while its entry is set, and OK flips it
     * and runs pick at once, leaving the card open; the rows after them close it as usual.
     */
    static void menu(Activity activity, String title, String note, List<String> sections, List<String> labels,
            List<String> details, List<Boolean> dims, int checked, boolean[] ticks, IntConsumer pick) {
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
        // Sized to its rows and headings once they are built, up to MENU_VISIBLE_ROWS rows.
        LinearLayout.LayoutParams scrollParams = new LinearLayout.LayoutParams(MATCH, WRAP);
        card.addView(scroll, scrollParams);

        int cardWidth = Math.min(px(dp, MENU_WIDTH_DP),
                activity.getResources().getDisplayMetrics().widthPixels - px(dp, 96));
        root.addView(card, new FrameLayout.LayoutParams(cardWidth, WRAP, Gravity.CENTER));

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
            boolean listed = ticks != null && i < ticks.length;
            TextView tick = null;
            if (i == checked || listed) {
                tick = menuText(activity, "✓", 17, theme.accentText, MEDIUM);
                tick.setVisibility(!listed || ticks[i] ? View.VISIBLE : View.INVISIBLE);
                LinearLayout.LayoutParams tickParams = new LinearLayout.LayoutParams(WRAP, WRAP);
                tickParams.leftMargin = px(dp, 12);
                row.addView(tick, tickParams);
            }
            TextView mark = tick;
            row.setOnClickListener(v -> {
                if (listed) {
                    ticks[index] = !ticks[index];
                    mark.setVisibility(ticks[index] ? View.VISIBLE : View.INVISIBLE);
                    pick.accept(index);
                    return;
                }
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
        // Headings are shorter than rows, so the list is measured rather than counted.
        rows.measure(View.MeasureSpec.makeMeasureSpec(cardWidth - card.getPaddingLeft() - card.getPaddingRight(),
                View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int maxHeight = Math.min(MENU_VISIBLE_ROWS * (rowHeight + px(dp, 4)), screenHeight - px(dp, 180));
        scrollParams.height = Math.max(rowHeight, Math.min(rows.getMeasuredHeight(), maxHeight));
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

    /**
     * A card asking for a list's name, as menu() draws: the TV keyboard opens on the field, its
     * Done key or the Save row under it saves, BACK cancels. A blank name, or one another list
     * than exceptId has, is refused on the card.
     */
    private void promptName(String heading, String initial, String exceptId, Consumer<String> save) {
        FrameLayout root = new FrameLayout(activity);
        root.setBackgroundColor(0x99000000); // dims the browser behind the card
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(px(16), px(20), px(16), px(16));
        GradientDrawable background = rounded(theme.panel, theme.cornerRadiusDp);
        background.setStroke(px(1), Theme.blend(theme.surface, theme.text, 0.15f));
        card.setBackground(background);
        card.setClickable(true);
        card.setFocusable(false);
        TextView title = text(heading, 20, theme.text, MEDIUM);
        title.setPadding(px(12), 0, px(12), px(12));
        card.addView(title, new LinearLayout.LayoutParams(MATCH, WRAP));

        EditText field = new EditText(activity);
        field.setBackground(states(pill(true), pill(false)));
        field.setPadding(px(20), 0, px(20), 0);
        field.setSingleLine(true);
        field.setTextSize(18);
        field.setTextColor(theme.text);
        field.setHint("Name, for example Kids");
        field.setHintTextColor(theme.textSecondary);
        field.setTypeface(MEDIUM);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        field.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(FavouriteLists.MAX_NAME)});
        field.setHighlightColor(theme.accentSoft);
        field.setDefaultFocusHighlightEnabled(false);
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            GradientDrawable cursor = rounded(theme.accent, 1);
            cursor.setSize(px(2), px(20));
            field.setTextCursorDrawable(cursor);
        }
        field.setText(initial);
        field.selectAll(); // typing replaces the old name
        card.addView(field, new LinearLayout.LayoutParams(MATCH, px(52)));
        TextView note = text("Up to " + FavouriteLists.MAX_NAME + " letters  ·  Done on the keyboard saves", 14,
                theme.textSecondary, Typeface.DEFAULT);
        note.setPadding(px(12), px(8), px(12), px(8));
        card.addView(note, new LinearLayout.LayoutParams(MATCH, WRAP));
        TextView saveRow = text("Save", 17, theme.text, MEDIUM);
        saveRow.setGravity(Gravity.CENTER_VERTICAL);
        saveRow.setPadding(px(16), 0, px(16), 0);
        saveRow.setFocusable(true);
        saveRow.setClickable(true);
        saveRow.setDefaultFocusHighlightEnabled(false);
        GradientDrawable focused = rounded(theme.tint(theme.panel, theme.accent, 0.16f), theme.cornerRadiusDp * 3 / 4);
        focused.setStroke(px(2), theme.focusRing);
        saveRow.setBackground(states(focused, new ColorDrawable(Color.TRANSPARENT)));
        card.addView(saveRow, new LinearLayout.LayoutParams(MATCH, px(MENU_ROW_DP)));
        int width = Math.min(px(MENU_WIDTH_DP), activity.getResources().getDisplayMetrics().widthPixels - px(96));
        root.addView(card, new FrameLayout.LayoutParams(width, WRAP, Gravity.CENTER));

        Dialog prompt = new Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen);
        prompt.setContentView(root);
        prompt.getWindow().setWindowAnimations(0);
        prompt.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        InputMethodManager imm = (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
        Runnable keyboard = () -> {
            if (field.hasFocus() && imm != null) {
                imm.showSoftInput(field, 0);
            }
        };
        Runnable commit = () -> {
            String name = field.getText().toString().trim();
            if (name.isEmpty()) {
                note.setText("Type a name first");
                return;
            }
            if (FavouriteLists.nameTaken(activity, name, exceptId)) {
                note.setText("You have a list called " + name + " already");
                return;
            }
            if (imm != null) {
                imm.hideSoftInputFromWindow(field.getWindowToken(), 0);
            }
            prompt.dismiss();
            activity.getWindow().getDecorView().post(() -> save.accept(name));
        };
        field.setOnEditorActionListener((v, actionId, event) -> {
            boolean enter = event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    && event.getAction() == KeyEvent.ACTION_DOWN;
            if (enter || actionId == EditorInfo.IME_ACTION_DONE) {
                commit.run();
                return true;
            }
            return false;
        });
        field.setOnKeyListener((v, keyCode, event) -> {
            if (event.getAction() != KeyEvent.ACTION_DOWN) {
                return false;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                saveRow.requestFocus();
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
                keyboard.run();
                return true;
            }
            return keyCode == KeyEvent.KEYCODE_DPAD_UP;
        });
        saveRow.setOnClickListener(v -> commit.run());
        saveRow.setOnKeyListener((v, keyCode, event) -> event.getAction() == KeyEvent.ACTION_DOWN
                && keyCode == KeyEvent.KEYCODE_DPAD_DOWN); // nothing below
        prompt.setOnDismissListener(d -> {
            if (openMenu == prompt) {
                openMenu = null;
            }
        });
        openMenu = prompt;
        prompt.show();
        field.requestFocus();
        field.postDelayed(keyboard, 80);
    }

    /** The name field: a lifted fill, and a ring while focused, as the search field draws. */
    private GradientDrawable pill(boolean focused) {
        GradientDrawable background = rounded(Theme.blend(theme.surface, theme.text, focused ? 0.10f : 0.08f), 26);
        background.setStroke(px(focused ? 2 : 1), focused ? theme.focusRing : theme.outline);
        return background;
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
