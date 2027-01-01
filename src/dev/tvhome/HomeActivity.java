package dev.tvhome;

import android.animation.TimeInterpolator;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextClock;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Home screen for the Airtel Xstream IPTV box; on other Android TV devices the same without the
 * Airtel parts (AirtelTv.isAirtelBox).
 *
 * Live TV stays in com.airtel.tv (IPTV tuner input, player and Verimatrix DRM); this launcher only opens
 * it through the same DeepLinkURL extra the box's own Live TV and Guide remote keys use
 * (tv.airtel.xstream.widget.GlobalKeyReceiver).
 *
 * Layout (DESIGN.md): a fixed header (the shelf naming whatever is focused, clock, network, settings)
 * over scrolling sections, in the order Prefs.sections gives: Live TV with the favourite channels
 * (Live TV, Favourites, All channels, then Airtel favourites and IPTV ones), the assistant's
 * suggestion chips, Continue (recent channels and apps), My apps and all apps. An ambient glow
 * behind the top of the screen takes the focused tile's colour. IPTV channels play in TV Home's
 * own player (IptvPlayer); the rows redraw when IptvStore says its sources or channels changed.
 *
 * The package scan, usage stats, channel list and app art are worked out on a background thread
 * and posted back, so returning to Home never waits on them; a section that is still empty stays
 * hidden until its tiles arrive.
 */
public class HomeActivity extends Activity {

    /** Boolean extra: open TV Home's settings once Home is showing (AgentTools open_settings "tvhome"). */
    static final String EXTRA_OPEN_SETTINGS = "open_settings";
    private static final int MAX_CHANNEL_DIGITS = 4;
    private static final long CHANNEL_ENTRY_TIMEOUT_MS = 2000;
    private static final String ENTRY_HINT = "OK to tune  ·  Back to cancel";
    private static final String APP_DETAIL = "Press OK to open  ·  Hold OK for options";
    private static final String CHANNEL_DETAIL = "Press OK to watch  ·  Hold OK for options";
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final Typeface LIGHT = Typeface.create("sans-serif-light", Typeface.NORMAL);
    private static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private static final TimeInterpolator EASE = new PathInterpolator(0f, 0f, 0.2f, 1f);
    /** Rows are cached once focus and scrolling have been still this long: past a tile's 250 ms shrink. */
    private static final long SETTLE_MS = 300;
    /** Glow colours worked out from channel logos, by logo url; 0 when too grey. */
    private static final Map<String, Integer> LOGO_COLOURS = new HashMap<>();
    /** Each app's tile art, worked out once and kept across recreates; dropped when the app changes. */
    private static final Map<String, Art> APP_ART = new ConcurrentHashMap<>();
    /** Package scans, usage stats, the channel list and app art, one job at a time off the main thread. */
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> new Thread(r, "home"));
    /** String extra for AssistantActivity: a request to run as if it had been spoken. */
    /** A new Home waits this long for loadHome (channel names, apps) before showing Live TV without them. */
    private static final long FIRST_ROWS_WAIT_MS = 500;
    /** One Home press's launches of Home, and the pause it causes, all fall within this (onNewIntent). */
    private static final long PRESS_MS = 1000;
    /** Set while Home recreates itself after Settings: the new instance skips the slide-in. */
    private static boolean recreating;
    /** The tag of the tile focused when Home recreated itself, focused again once it is built. */
    private static String focusAfterRecreate;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final StringBuilder channelDigits = new StringBuilder();
    private final Runnable entryTimeout = this::clearChannelEntry;
    private final Runnable autoTuneTick = this::autoTuneTick;
    private final Runnable cacheRows = this::cacheRows;
    private final Runnable firstRows = () -> {
        reloadLive();
        showRows();
    };
    private final Runnable idleClock = this::showIdleClock;
    private final Runnable iptvChanged = () -> {
        if (resumed && !isDestroyed()) {
            reloadLive();
            loadHome();
        }
    };
    /** IptvStore may call this on any thread, and several times in a row while a list loads. */
    private final Runnable iptvListener = () -> {
        handler.removeCallbacks(iptvChanged);
        handler.postDelayed(iptvChanged, 300);
    };
    private final Rect onScreen = new Rect();
    /** Each section's rows, top to bottom. */
    private final List<LinearLayout> sectionRows = new ArrayList<>();

    private Theme theme;
    /** Tile fills derived from the theme, top left to bottom right. */
    private int[] surfaceColors;
    private int[] liveColors;
    private int[] favColors;
    private boolean motion;
    /** Sections slide in as they first appear: on a fresh start, not after a recreate. */
    private boolean animateIn;
    private boolean showNetwork;
    private boolean showLogos;
    private boolean showLabels;
    private String appSort;
    private float dp;
    private float uiScale;
    private int side;
    private int gap;
    private int columns;
    private int tileWidth;
    private int tileHeight;
    /** Tile insets, icons and text are sized for a 160x90 dp tile (5 columns) and scaled by this and Prefs.uiScale. */
    private float tileScale;

    private AppStore appStore;

    private FrameLayout root;
    private GlowView glow; // null when the glow is turned off
    private HomeScrollView scroll;
    private LinearLayout column;
    /** A section's rows, or null when the user turned the section off. */
    private LinearLayout liveRows;
    private LinearLayout recentRows;
    private LinearLayout pinnedRows;
    private LinearLayout appRows;
    /** The assistant's suggestion chips, or null when turned off. */
    private LinearLayout chipRow;
    /** What each section was last built from, so an unchanged one isn't rebuilt. */
    private String chipsShown;
    private String liveShown;
    private String recentShown;
    private String pinnedShown;
    private String appsShown;
    private TileView gear;
    private LinearLayout shelf;
    private TextView shelfKind;
    private TextView shelfTitle;
    private TextView shelfDetail;
    private TileView shelfTile;
    private TextView networkStatus;
    private GradientDrawable networkDot;
    private String networkShown;
    private View channelEntry;
    private TextView channelNumber;
    private ImageView channelLogo;
    private TextView channelName;
    private TextView channelHint;
    /** With Prefs.autoTuneNumbers, when the typed number tunes (uptime). */
    private long autoTuneAt;
    private View tips;
    private ConnectivityManager.NetworkCallback networkCallback;
    private BroadcastReceiver packageReceiver;
    /** Counts loadHome() calls, so only the latest one's result is shown. */
    private int homeLoads;
    /** First focus fell back to the gear before any tile existed; the first tiles built take it. */
    private boolean focusPending;
    /** When Home was last paused and last launched (uptime), so onNewIntent knows what a Home press meant. */
    private long pausedAt;
    private long launchedAt;
    /** Prefs.idleClockMinutes in ms; 0 when the idle clock is off. */
    private long idleClockMs;
    private View idleOverlay;
    /** The key that closed the idle clock, swallowed with its repeats and up. */
    private int idleSwallowKey;
    /** This BACK press already closed something, so holding it does no more; and it was held long. */
    private boolean backUsed;
    private boolean backHeld;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        launchedAt = SystemClock.uptimeMillis();
        theme = Theme.current(this);
        surfaceColors = new int[]{Theme.blend(theme.surface, theme.text, 0.05f), theme.surface};
        liveColors = theme.liveFill();
        favColors = theme.accentFill();
        motion = !Prefs.reducedMotion(this);
        animateIn = motion && !recreating;
        recreating = false;
        idleClockMs = Prefs.idleClockMinutes(this) * 60_000L;
        showNetwork = Prefs.showNetwork(this);
        showLogos = Prefs.showChannelLogos(this);
        showLabels = Prefs.showAppLabels(this);
        appSort = Prefs.appSort(this);
        uiScale = Prefs.uiScale(this);
        appStore = new AppStore(this);
        dp = getResources().getDisplayMetrics().density;
        side = px(48);
        gap = px(16);
        columns = Prefs.columns(this);
        // Columns decide the tiles per row; rows always fill the width. uiScale only scales the
        // tile text, insets and icons, so "Compact" leaves no hole at the right of each row.
        int screenWidth = getResources().getDisplayMetrics().widthPixels;
        int fit = (screenWidth - 2 * side - (columns - 1) * gap) / columns;
        tileWidth = fit;
        tileHeight = tileWidth * 9 / 16;
        tileScale = tileHeight / (90 * dp) * uiScale;
        // The only full-screen layer: the root, the rows and the header draw no background.
        getWindow().setBackgroundDrawable(Wallpaper.background(this, theme));

        // Room above a focused row for its section title, and below it for the ring, clear of the scrim.
        scroll = new HomeScrollView(this, px(40), px(48));
        scroll.setFillViewport(true);
        scroll.setSmoothScrollingEnabled(motion);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setVerticalFadingEdgeEnabled(false);
        scroll.setVisibility(View.INVISIBLE); // until the first rows are built: showRows
        column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        // The top padding fits the first row's zoom, ring and glow (~22 dp) inside the scroller's clip.
        column.setPadding(side, px(24), side, px(48));
        // Room for the focused tile, its ring and glow to reach past its row.
        column.setClipChildren(false);
        column.setClipToPadding(false);
        scroll.addView(column);
        for (String id : Prefs.sections(this)) {
            addSection(id);
        }
        if (!Prefs.tipsSeen(this)) {
            tips = tipsStrip();
            column.addView(tips, 0);
        }

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        // Keep clipChildren true here: a child's RenderNode takes its bounds clip from the parent,
        // so turning it off let scrolled rows (and the tips strip) draw over the header.
        content.addView(header());
        content.addView(scroll, new LinearLayout.LayoutParams(MATCH, 0, 1));

        root = new FrameLayout(this);
        int glowStrength = Prefs.glowStrength(this);
        if (glowStrength > 0) {
            glow = new GlowView(this, glowStrength, theme);
            root.addView(glow);
        }
        root.addView(content);
        // Rows fade out at the bottom edge under a static scrim, cheaper than ScrollView's fading edge.
        View scrim = new View(this);
        scrim.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{theme.backgroundBottom & 0xFFFFFF, theme.backgroundBottom}));
        root.addView(scrim, new FrameLayout.LayoutParams(MATCH, px(56), Gravity.BOTTOM));
        FrameLayout.LayoutParams entryParams = new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP | Gravity.END);
        entryParams.setMargins(0, px(24), side, 0);
        root.addView(channelEntry(), entryParams);
        root.getViewTreeObserver().addOnGlobalFocusChangeListener((oldFocus, newFocus) -> {
            if (newFocus instanceof TileView) {
                showInShelf((TileView) newFocus);
            }
            focusMoved(newFocus);
        });
        // Cached rows just move with the scroll; rows scrolled into view are cached once it stops.
        scroll.setOnScrollChangeListener((v, x, y, oldX, oldY) -> settleLater());
        setContentView(root);

        listenForPackages();
        IptvStore.addListener(iptvListener);
        IptvStore.preload(this); // cached channel lists, off the main thread
    }

    @Override
    protected void onDestroy() {
        IptvStore.removeListener(iptvListener);
        if (packageReceiver != null) {
            unregisterReceiver(packageReceiver);
        }
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    /** Installs, removes, updates and apps turned on or off: scan again and redraw that app's art. */
    private void listenForPackages() {
        packageReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                Uri data = intent.getData();
                if (data != null) {
                    APP_ART.remove(data.getSchemeSpecificPart());
                }
                AppStore.invalidate();
                if (resumed) {
                    loadHome();
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_PACKAGE_ADDED);
        filter.addAction(Intent.ACTION_PACKAGE_REMOVED);
        filter.addAction(Intent.ACTION_PACKAGE_CHANGED);
        filter.addAction(Intent.ACTION_PACKAGE_REPLACED);
        filter.addDataScheme("package");
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(packageReceiver, filter, Context.RECEIVER_NOT_EXPORTED); // system broadcasts still arrive
        } else {
            registerReceiver(packageReceiver, filter);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (!showNetwork) {
            return;
        }
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        Network active = cm.getActiveNetwork();
        showNetwork(active != null ? cm.getNetworkCapabilities(active) : null);
        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                showNetwork(caps);
            }

            @Override
            public void onLost(Network network) {
                showNetwork(null);
            }
        };
        cm.registerDefaultNetworkCallback(networkCallback, handler);
    }

    @Override
    protected void onStop() {
        if (networkCallback != null) {
            getSystemService(ConnectivityManager.class).unregisterNetworkCallback(networkCallback);
            networkCallback = null;
        }
        super.onStop();
    }

    /** HomeKeyService checks this after a Home press to see whether Airtel's home covered us. */
    static boolean resumed;

    @Override
    protected void onPause() {
        resumed = false;
        pausedAt = SystemClock.uptimeMillis();
        handler.removeCallbacks(idleClock);
        hideIdleClock();
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        VoiceInput.restoreMuteIfNeeded(this);
        if (!Theme.current(this).id.equals(theme.id)) {
            recreateKeepingFocus(); // the assistant's set_theme changed it while Home was hidden
            return;
        }
        resumed = true;
        if (getIntent().getBooleanExtra(EXTRA_OPEN_SETTINGS, false)) {
            getIntent().removeExtra(EXTRA_OPEN_SETTINGS); // the assistant's open_settings "tvhome"
            openSettings();
        }
        // Refreshed every time Home shows, so launches, Airtel's channel list and anything a package
        // broadcast missed appear. Sections that haven't changed are left alone.
        if (scroll.getVisibility() != View.VISIBLE) {
            // First build: loadHome brings every row at once, with channel names, in a moment; if
            // the TV provider is slow, Live TV shows without them first.
            handler.postDelayed(firstRows, FIRST_ROWS_WAIT_MS);
        } else {
            reloadLive();
        }
        reloadChips();
        loadHome();
        if (getCurrentFocus() == null) { // first resume: the window isn't attached, so no focus callback
            placeFocus();
        }
        idleLater();
        settleLater();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        // The channel browser's source picker also sets the default source. Before the first rows,
        // onResume's wait for loadHome stands.
        if (hasFocus && resumed && scroll.getVisibility() == View.VISIBLE) {
            reloadLive();
        }
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        LogoCache.trimMemory(level);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent); // onResume reads EXTRA_OPEN_SETTINGS
        // One Home press can launch Home twice: the system's home intent and HomeKeyService's, or
        // HomeKeyService again RECHECK_MS later because Airtel's home landed on top. The first
        // launch does everything; the second must not move focus.
        long now = SystemClock.uptimeMillis();
        boolean again = now - launchedAt < PRESS_MS;
        launchedAt = now;
        if (again) {
            return;
        }
        // Home pressed: close any open panel.
        SettingsDialog.dismissOpen();
        ChannelBrowser.dismissOpen();
        AppMenu.dismissOpen();
        if (isFinishing() || isDestroyed()) {
            return;
        }
        hideIdleClock();
        clearChannelEntry();
        // Android pauses Home just before a new intent, and Airtel's home may cover it a moment
        // earlier. Paused longer ago, another app (or TV Home's player) was in front: keep the tile
        // it was opened from.
        if (now - pausedAt >= PRESS_MS) {
            return;
        }
        // Home pressed on Home: back to the top row.
        if (motion) {
            scroll.smoothScrollTo(0, 0);
        } else {
            scroll.scrollTo(0, 0);
        }
        TileView first = firstTile();
        if (first != null) {
            first.requestFocus();
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int keyCode = event.getKeyCode();
        boolean pressed = event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0;
        // The idle clock treats the next key press as a wake-up and swallows it (with its repeats
        // and up) so it doesn't also act on Home behind.
        if (idleOverlay != null && idleOverlay.getVisibility() == View.VISIBLE) {
            if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                    || keyCode == KeyEvent.KEYCODE_VOLUME_MUTE) {
                return super.dispatchKeyEvent(event); // volume works without waking the clock
            }
            if (pressed) {
                hideIdleClock();
                idleSwallowKey = keyCode;
            }
            return true;
        }
        if (idleSwallowKey != 0) {
            if (keyCode == idleSwallowKey) {
                if (event.getAction() == KeyEvent.ACTION_UP) {
                    idleSwallowKey = 0;
                    idleLater();
                }
                return true;
            }
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                idleSwallowKey = 0;
            }
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            focusPending = false; // the user is driving now: rows arriving late don't take focus
            focusAfterRecreate = null;
            idleLater();
        }
        TileView.keyRepeating = event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() > 0;
        switch (keyCode) {
            case KeyEvent.KEYCODE_SETTINGS:
                if (pressed) {
                    clearChannelEntry();
                    openSettings();
                }
                return true;
            case KeyEvent.KEYCODE_MENU:
                if (pressed) {
                    clearChannelEntry();
                    View focused = getCurrentFocus();
                    // Options on a tile opens that tile's own menu (app/channel options, quick
                    // settings on the gear); elsewhere it keeps opening Settings as before.
                    if (!(focused instanceof TileView) || !focused.performLongClick()) {
                        openSettings();
                    }
                }
                return true;
            case KeyEvent.KEYCODE_CHANNEL_UP:
            case KeyEvent.KEYCODE_CHANNEL_DOWN:
                if (pressed) {
                    clearChannelEntry();
                    tuneFavourite(keyCode == KeyEvent.KEYCODE_CHANNEL_UP ? 1 : -1);
                }
                return true;
            default:
                break;
        }
        int digit = digitOf(keyCode);
        if (digit < 0 && channelDigits.length() == 0) {
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                // Held, BACK recalls the last channel on release, so the channel it opens doesn't
                // get the rest of the press (Airtel's player acts on BACK's UP).
                if (pressed) {
                    backUsed = tips != null;
                    backHeld = false;
                    dismissTips();
                } else if (event.isLongPress()) {
                    backHeld = true;
                } else if (event.getAction() == KeyEvent.ACTION_UP) {
                    if (backHeld && !backUsed && !event.isCanceled()) {
                        recallChannel();
                    }
                    backHeld = false;
                }
                return true; // nothing behind Home
            }
            return super.dispatchKeyEvent(event);
        }
        if (event.getAction() != KeyEvent.ACTION_DOWN) {
            return true;
        }
        if (digit >= 0) {
            addChannelDigit(digit);
        } else if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
            tuneTypedChannel();
        } else if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_DEL) {
            backUsed = true; // held on, this BACK doesn't also recall a channel
            clearChannelEntry();
        } else {
            clearChannelEntry();
            return super.dispatchKeyEvent(event);
        }
        return true;
    }

    private void openSettings() {
        dismissTips();
        SettingsDialog.show(this, this::recreateKeepingFocus);
    }

    /**
     * The channel browser closed having changed something. Settings opened from it may have
     * changed the look, which needs a rebuild like Settings opened from Home; otherwise only the
     * Live TV row (favourites, the default source) can have changed.
     */
    private void channelsChanged() {
        Theme now = Theme.current(this);
        if (!now.id.equals(theme.id) || now.accent != theme.accent || now.surface != theme.surface
                || now.cornerRadiusDp != theme.cornerRadiusDp) {
            recreateKeepingFocus();
        } else {
            reloadLive();
        }
    }

    /** Rebuilds Home in new settings, coming back on the tile (or gear) that had focus. */
    private void recreateKeepingFocus() {
        View focused = getCurrentFocus();
        focusAfterRecreate = focused != null && focused.getTag() instanceof String ? (String) focused.getTag() : null;
        recreating = true;
        recreate();
    }

    /**
     * Focus on a new instance, and again when rows arrive while focusPending: the tile focused
     * before a recreate once it exists, else the first tile.
     */
    private void placeFocus() {
        View target = focusAfterRecreate != null ? root.findViewWithTag(focusAfterRecreate) : null;
        if (target != null) {
            focusAfterRecreate = null;
            focusPending = false;
        } else {
            target = firstTile();
            focusPending = target == gear; // no tile built yet
        }
        target.requestFocus();
        if (target instanceof TileView) {
            showInShelf((TileView) target);
        }
    }

    /**
     * After a section above the focus grows or shrinks, scrolls the focused tile back into view
     * once the new layout is done, with the same room HomeScrollView keeps for D-pad moves.
     */
    private void keepFocusInView() {
        View focused = getCurrentFocus();
        if (focused == null || !contains(column, focused)) {
            return;
        }
        focused.post(() -> {
            if (focused.isAttachedToWindow() && focused.isFocused()) {
                focused.requestRectangleOnScreen(new Rect(0, 0, focused.getWidth(), focused.getHeight()), !motion);
            }
        });
    }

    // --- First-run tips ---------------------------------------------------------------------------

    /** A themed card of remote shortcuts above the rows, shown until dismissed or a panel opens. */
    private View tipsStrip() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(px(20), px(16), px(20), px(18));
        GradientDrawable background = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{theme.raised, theme.surface});
        background.setCornerRadius(px(Math.min(theme.cornerRadiusDp, 20)));
        background.setStroke(px(1), theme.outline);
        card.setBackground(background);
        card.setFocusable(false);
        card.setClickable(false);

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout kickerRow = new LinearLayout(this);
        kickerRow.setGravity(Gravity.CENTER_VERTICAL);
        View marker = new View(this);
        marker.setBackground(dot(theme.accent, 6));
        kickerRow.addView(marker, new LinearLayout.LayoutParams(px(6), px(6)));
        TextView kicker = caps("Getting started", usp(12), theme.accentText);
        kicker.setPadding(px(8), 0, 0, 0);
        kickerRow.addView(kicker);
        top.addView(kickerRow, new LinearLayout.LayoutParams(0, WRAP, 1));
        top.addView(caps("Back closes", usp(12), theme.textSecondary));
        card.addView(top, new LinearLayout.LayoutParams(MATCH, WRAP));

        TextView title = text("Remote shortcuts", usp(20), theme.text, MEDIUM);
        title.setPadding(0, px(8), 0, 0);
        card.addView(title);

        LinearLayout shortcuts = new LinearLayout(this);
        shortcuts.setGravity(Gravity.TOP);
        shortcuts.setPadding(0, px(12), 0, 0);
        String[][] items = {
                {"0–9", "Type a channel number, then OK to tune"},
                {"Hold OK", "Pin to My apps or edit a favourite"},
                {"Options", "Open the focused tile's menu"},
                {"Back", "Hide these tips for good"},
        };
        for (int i = 0; i < items.length; i++) {
            if (i > 0) {
                View divider = new View(this);
                divider.setBackgroundColor(theme.outline);
                LinearLayout.LayoutParams dividerParams = new LinearLayout.LayoutParams(px(1), MATCH);
                dividerParams.setMargins(px(14), px(2), px(14), px(2));
                shortcuts.addView(divider, dividerParams);
            }
            LinearLayout cell = new LinearLayout(this);
            cell.setOrientation(LinearLayout.VERTICAL);
            TextView key = caps(items[i][0], usp(12), theme.text);
            key.setGravity(Gravity.CENTER);
            key.setPadding(px(10), px(5), px(10), px(5));
            GradientDrawable keyFill = rounded(theme.accentSoft, Math.min(theme.cornerRadiusDp, 6));
            keyFill.setStroke(px(1), Theme.blend(theme.accent, theme.surface, 0.45f));
            key.setBackground(keyFill);
            cell.addView(key, new LinearLayout.LayoutParams(WRAP, WRAP));
            TextView copy = text(items[i][1], usp(14), theme.textSecondary, Typeface.DEFAULT);
            copy.setSingleLine(false);
            copy.setMaxLines(2);
            copy.setLineSpacing(px(2), 1f);
            copy.setPadding(0, px(8), 0, 0);
            cell.addView(copy, new LinearLayout.LayoutParams(MATCH, WRAP));
            shortcuts.addView(cell, new LinearLayout.LayoutParams(0, WRAP, 1));
        }
        card.addView(shortcuts, new LinearLayout.LayoutParams(MATCH, WRAP));

        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH, WRAP);
        params.bottomMargin = px(20);
        card.setLayoutParams(params);
        return card;
    }

    /** Hides the first-run tips strip for good (Back, or opening Settings or the channel browser). */
    private void dismissTips() {
        if (tips == null) {
            return;
        }
        ViewGroup parent = (ViewGroup) tips.getParent();
        if (parent != null) {
            parent.removeView(tips);
        }
        tips = null;
        Prefs.setTipsSeen(this, true);
    }

    // --- Sections --------------------------------------------------------------------------------

    private void addSection(String id) {
        switch (id) {
            case "live":
                // One row; with fewer columns than tiles it bleeds off the right edge and slides.
                liveRows = rows();
                liveRows.setPadding(side, 0, side, 0);
                liveRows.setClipToPadding(false); // the first tile's ring reaches into the side margin
                RowScrollView scroller = new RowScrollView(this, side);
                scroller.setSmoothScrollingEnabled(motion);
                scroller.addView(liveRows);
                // Sliding sideways changes what the row's layer holds, so it draws directly until it stops.
                scroller.setOnScrollChangeListener((v, x, y, oldX, oldY) -> {
                    setCached(v, false);
                    settleLater();
                });
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH, WRAP);
                params.leftMargin = -side; // full width, so it can run to the screen edge
                params.rightMargin = -side;
                section("Live TV", liveRows, scroller, params);
                break;
            case "suggestions":
                column.addView(chipsSection());
                break;
            case "recent":
                recentRows = rows();
                section("Continue", recentRows, recentRows, null).setVisibility(View.GONE);
                break;
            case "favourites":
                pinnedRows = rows();
                section("My apps", pinnedRows, pinnedRows, null).setVisibility(View.GONE);
                break;
            case "apps":
                appRows = rows();
                section("All apps", appRows, appRows, null).setVisibility(View.GONE);
                break;
            default:
                break;
        }
    }

    /**
     * A title over content (the rows, or the row scroller holding them), added to the column. App
     * sections start hidden; fillSection shows them once their tiles arrive.
     */
    private View section(String title, LinearLayout rows, View content, LinearLayout.LayoutParams params) {
        LinearLayout section = new LinearLayout(this);
        section.setOrientation(LinearLayout.VERTICAL);
        section.setClipChildren(false);
        section.setClipToPadding(false);
        section.forceHasOverlappingRendering(false); // so its fade-in needs no offscreen layer
        section.addView(sectionTitle(title));
        section.addView(content, params != null ? params : new LinearLayout.LayoutParams(MATCH, WRAP));
        column.addView(section);
        sectionRows.add(rows);
        return section;
    }

    /** A section's rise and fade in, after the sections above it. */
    private void riseIn(View section, int index) {
        section.setAlpha(0f);
        section.setTranslationY(px(12));
        section.animate().alpha(1f).translationY(0).setStartDelay(60L * index).setDuration(260)
                .setInterpolator(EASE).start();
    }

    /** Shows a section that was waiting for its tiles, rising in on a fresh start. */
    private void reveal(View section) {
        if (section.getVisibility() == View.VISIBLE) {
            return;
        }
        section.setVisibility(View.VISIBLE);
        if (animateIn && scroll.getVisibility() == View.VISIBLE) {
            riseIn(section, column.indexOfChild(section));
        }
    }

    /** Shows the rows once the first are built; on a fresh start the sections rise in one after another. */
    private void showRows() {
        if (scroll.getVisibility() == View.VISIBLE) {
            return;
        }
        scroll.setVisibility(View.VISIBLE);
        if (animateIn) {
            for (int i = 0; i < column.getChildCount(); i++) {
                View section = column.getChildAt(i);
                if (section.getVisibility() == View.VISIBLE) {
                    riseIn(section, i);
                }
            }
        }
    }

    /** The first tile of the first section that has any, else the settings button. */
    private TileView firstTile() {
        for (LinearLayout rows : sectionRows) {
            if (rows.getChildCount() > 0) {
                return (TileView) ((ViewGroup) rows.getChildAt(0)).getChildAt(0);
            }
        }
        return gear;
    }

    /**
     * This box's GPU driver can't redraw part of a window, so every frame repaints all of Home.
     * Rows that aren't changing are cached in hardware layers, one texture each instead of all
     * their tiles and text. The row holding focus draws directly, so its tile can grow past it and
     * animate; rows off screen hold no layer, which would only take memory.
     */
    private void cacheRows() {
        View focused = getCurrentFocus();
        for (View row : cacheableRows()) {
            setCached(row, !contains(row, focused) && row.getGlobalVisibleRect(onScreen));
        }
    }

    /** The row taking focus stops drawing from its layer at once, before its tile starts to grow. */
    private void focusMoved(View focused) {
        for (View row : cacheableRows()) {
            if (contains(row, focused)) {
                setCached(row, false);
            }
        }
        settleLater();
    }

    /** Caches rows once nothing has moved for SETTLE_MS: the old tile has shrunk back, scrolling has stopped. */
    private void settleLater() {
        handler.removeCallbacks(cacheRows);
        handler.postDelayed(cacheRows, SETTLE_MS);
    }

    /** Each app row, and the Live TV scroller rather than its row, which bleeds past its section. */
    private List<View> cacheableRows() {
        List<View> rows = new ArrayList<>();
        for (LinearLayout section : sectionRows) {
            if (section == liveRows) {
                rows.add((View) liveRows.getParent());
            } else {
                for (int i = 0; i < section.getChildCount(); i++) {
                    rows.add(section.getChildAt(i));
                }
            }
        }
        return rows;
    }

    private static void setCached(View view, boolean cached) {
        int type = cached ? View.LAYER_TYPE_HARDWARE : View.LAYER_TYPE_NONE;
        if (view.getLayerType() != type) {
            view.setLayerType(type, null);
        }
    }

    /** Whether view is group or inside it. */
    private static boolean contains(View group, View view) {
        for (View v = view; v != null; v = v.getParent() instanceof View ? (View) v.getParent() : null) {
            if (v == group) {
                return true;
            }
        }
        return false;
    }

    // --- Live TV ---------------------------------------------------------------------------------

    /** Builds the Live TV row again if the favourite channels, or what Airtel says about them, changed. */
    private void reloadLive() {
        if (liveRows == null) {
            return;
        }
        // The first of the user's lists, Airtel and IPTV channels in its order. Names and logos only
        // from a list already loaded: loadHome loads it off the main thread and calls this again.
        List<Channel> favourites = FavouriteLists.channels(this, FavouriteLists.first(this).items, true);
        // The Live TV tile follows Settings > TV channels > Default source. On Airtel TV it resumes
        // the last channel tuned from TV Home; its name comes from ChannelStore once Airtel has
        // synced the list. Before anything was tuned it would be Airtel's default. On an IPTV or
        // provider source it resumes the last channel played from that source, or opens the
        // channel browser (on that source) when none was. Off the Airtel box with no source, it
        // opens Settings at TV channels to add one. All of it is in the key, so returning from a
        // tune rebuilds the row once.
        String sourceId = ChannelBrowser.defaultSourceId(this);
        IptvChannel lastIptv = sourceId.isEmpty() ? null : lastPlayed(this, sourceId);
        String[] live = liveLines(this, sourceId, lastIptv);
        String liveKind = live[0];
        String liveDetail = live[1];
        StringBuilder shown = new StringBuilder(liveKind).append('|').append(liveDetail).append('|')
                .append(lastIptv != null ? lastIptv.key() : "").append('|');
        for (Channel channel : favourites) {
            shown.append(FavouriteLists.item(channel)).append('=').append(channel.name).append('=')
                    .append(channel.logoUrl).append(',');
        }
        if (shown.toString().equals(liveShown)) {
            return;
        }
        liveShown = shown.toString();

        List<View> tiles = new ArrayList<>();
        Runnable watch;
        if (sourceId.isEmpty() && !AirtelTv.isAirtelBox(this)) {
            watch = () -> {
                dismissTips();
                SettingsDialog.openIptvSources(this, this::recreateKeepingFocus);
            };
        } else if (sourceId.isEmpty()) {
            watch = () -> AirtelTv.openLiveTv(this);
        } else if (lastIptv != null) {
            watch = () -> IptvPlayer.play(this, lastIptv);
        } else {
            watch = () -> {
                dismissTips();
                ChannelBrowser.show(this, this::channelsChanged);
            };
        }
        tiles.add(liveTile(liveKind, liveDetail, watch));
        tiles.add(favouritesTile(favourites.size()));
        tiles.add(allChannelsTile());
        for (Channel channel : favourites) {
            tiles.add(channelTile(channel, "channel:", "Favourite channel"));
        }
        fillRows(liveRows, tiles, tiles.size());
        showRows();
        if (focusPending) {
            placeFocus();
        }
    }

    private TileView liveTile(String kind, String detail, Runnable watch) {
        TileView tile = tile("live", liveColors, kind, "Live TV", detail, watch);
        tile.setGlow(theme.live);
        int onLive = theme.readableOn(theme.live);
        TextView badge = text("LIVE", tsp(12), onLive, Typeface.DEFAULT_BOLD);
        badge.setLetterSpacing(0.08f);
        badge.setIncludeFontPadding(false);
        badge.setPadding(tpx(7), tpx(4), tpx(8), tpx(4));
        badge.setBackground(rounded(theme.live, theme.cornerRadiusDp / 3));
        badge.setCompoundDrawablesRelativeWithIntrinsicBounds(dot(onLive, 6), null, null, null);
        badge.setCompoundDrawablePadding(tpx(5));
        corner(tile, badge, Gravity.TOP | Gravity.START);
        corner(tile, tileTitle("Live TV"), Gravity.BOTTOM | Gravity.START);
        return tile;
    }

    private TileView favouritesTile(int count) {
        String detail = count == 0
                ? "No favourites yet  ·  Hold OK on a channel in All channels to add it"
                : count + (count == 1 ? " saved channel" : " saved channels") + "  ·  Hold OK on one to remove it";
        TileView tile = tile("favourites", favColors, "Channels", "Favourites", detail, () -> {
            dismissTips();
            ChannelBrowser.show(this, ChannelBrowser.FAVOURITES, this::channelsChanged);
        });
        tile.setGlow(theme.accent);
        iconAndTitle(tile, R.drawable.ic_star, "Favourites");
        if (count > 0) {
            TextView badge = text(String.valueOf(count), tsp(12), theme.onAccent,
                    Typeface.DEFAULT_BOLD);
            badge.setGravity(Gravity.CENTER);
            badge.setIncludeFontPadding(false);
            badge.setFontFeatureSettings("tnum");
            badge.setMinWidth(tpx(22));
            badge.setPadding(tpx(7), tpx(3), tpx(7), tpx(3));
            badge.setBackground(rounded(theme.accent, theme.cornerRadiusDp / 2));
            corner(tile, badge, Gravity.TOP | Gravity.END);
        }
        return tile;
    }

    private TileView allChannelsTile() {
        TileView tile = tile("channels", surfaceColors, "Channels", "All channels",
                "Every channel by genre  ·  Hold OK on one to favourite it", () -> {
                    dismissTips();
                    ChannelBrowser.show(this, this::channelsChanged);
                });
        iconAndTitle(tile, R.drawable.ic_channels, "All channels");
        return tile;
    }

    /**
     * A favourite channel: its logo on a plate, or else its number large in tabular digits, with
     * the name either way. Each is tinted with a hue from its name, so channels are easy to tell
     * apart (DESIGN.md 6.5). An IPTV channel names its source and plays in TV Home's player.
     */
    private TileView channelTile(Channel channel, String tagPrefix, String kind) {
        String number = channel.number;
        IptvChannel iptv = channel.iptv;
        String title = channel.name.isEmpty() ? "Channel " + number : channel.name;
        String detail;
        String origin; // the source's name, shown where a name isn't known
        if (iptv != null) {
            IptvSource source = IptvStore.source(this, iptv.sourceId);
            origin = source != null ? source.label() : "";
            detail = (source != null ? origin + "  ·  " : "") + CHANNEL_DETAIL;
        } else {
            origin = "Airtel TV";
            detail = (channel.name.isEmpty() ? origin : "Channel " + number) + "  ·  " + CHANNEL_DETAIL;
        }
        int hue = Color.HSVToColor(new float[]{Math.floorMod(title.hashCode(), 360), 0.55f, 0.75f});
        TileView tile = tile(tagPrefix + (iptv != null ? iptv.key() : number), theme.hueFill(hue), kind, title,
                detail, () -> {
                    if (iptv != null) {
                        IptvPlayer.play(this, iptv);
                    } else {
                        AirtelTv.tune(this, number);
                    }
                });
        tile.setGlow(hue);
        tile.setOnLongClickListener(v -> {
            Runnable changed = () -> {
                reloadLive();
                loadHome();
            };
            if (iptv != null) {
                ChannelBrowser.showIptvMenu(this, iptv, changed);
            } else {
                AppMenu.showChannel(this, number, title, changed);
            }
            return true;
        });
        if (showLogos && channel.logoUrl != null) {
            logoAndCaption(tile, channel);
        } else {
            numberAndName(tile, number, channel.name, origin);
        }
        return tile;
    }

    /**
     * The logo centred on a lighter plate, which shows the number until the logo arrives (or if it
     * doesn't); the number and name small underneath.
     */
    private void logoAndCaption(TileView tile, Channel channel) {
        FrameLayout plate = new FrameLayout(this);
        plate.setBackground(rounded(0x1F000000 | (theme.text & 0xFFFFFF), Math.max(0, theme.cornerRadiusDp - 6)));
        TextView standIn = text(channel.number, tsp(22), theme.text, Typeface.DEFAULT_BOLD);
        standIn.setFontFeatureSettings("tnum");
        plate.addView(standIn, new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER));
        ImageView logo = new ImageView(this);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        logo.setPadding(tpx(10), tpx(6), tpx(10), tpx(6));
        plate.addView(logo, new FrameLayout.LayoutParams(MATCH, MATCH));
        tile.setArt(logo);
        // The plate takes what the caption leaves, which matters on small tiles where text stays 12 sp or more.
        LinearLayout stack = new LinearLayout(this);
        stack.setOrientation(LinearLayout.VERTICAL);
        stack.setPadding(tpx(6), tpx(6), tpx(6), tpx(8));
        stack.addView(plate, new LinearLayout.LayoutParams(MATCH, 0, 1));

        SpannableStringBuilder caption = new SpannableStringBuilder(channel.number);
        caption.setSpan(new ForegroundColorSpan(theme.textSecondary), 0, caption.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        caption.setSpan(new StyleSpan(Typeface.BOLD), 0, caption.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (!channel.name.isEmpty()) {
            caption.append("  ").append(channel.name);
        }
        TextView line = text(caption, tsp(14), theme.text, MEDIUM);
        line.setFontFeatureSettings("tnum");
        line.setIncludeFontPadding(false);
        LinearLayout.LayoutParams lineParams = new LinearLayout.LayoutParams(MATCH, WRAP);
        lineParams.setMargins(tpx(4), tpx(5), tpx(4), 0);
        stack.addView(line, lineParams);
        tile.addView(stack, new FrameLayout.LayoutParams(MATCH, MATCH));

        String url = channel.logoUrl;
        LogoCache.into(logo, url, () -> {
            standIn.setVisibility(View.INVISIBLE);
            // The glow takes the logo's colour, unless it's mostly grey.
            int colour = logoColour(url, logo.getDrawable());
            if (colour != 0) {
                tile.setGlow(colour);
                if (tile == shelfTile) {
                    ambient(colour, motion);
                }
            }
        });
    }

    /**
     * Without a logo: the number large at the top, the name at the bottom; a channel not in its
     * source's list yet (Airtel's before its first sync) shows the source there as a label.
     */
    private void numberAndName(TileView tile, String number, String name, String origin) {
        TextView big = text(number, tsp(24), theme.text, Typeface.DEFAULT_BOLD);
        big.setFontFeatureSettings("tnum");
        TextView small;
        if (name.isEmpty()) {
            small = caps(origin, tsp(13), theme.text); // textSecondary fell under 3:1 on some hues
        } else {
            small = text(name, tsp(14), theme.text, MEDIUM);
            // Two lines ran into the number on short tiles (6 or 7 columns) or with Large text.
            if (tileHeight >= px(80) && uiScale <= 1f) {
                small.setSingleLine(false);
                small.setMaxLines(2);
            }
        }
        big.setIncludeFontPadding(false);
        small.setIncludeFontPadding(false);
        corner(tile, big, Gravity.TOP | Gravity.START);
        corner(tile, small, Gravity.BOTTOM | Gravity.START);
    }

    /** The IPTV channels with these keys from enabled sources, in order; ones not loaded yet are left out. */
    private static List<Channel> iptvChannels(Context context, List<String> keys) {
        List<Channel> channels = new ArrayList<>();
        for (String key : keys) {
            IptvChannel channel = IptvStore.find(context, key);
            IptvSource source = channel != null ? IptvStore.source(context, channel.sourceId) : null;
            if (source != null && source.enabled) {
                channels.add(new Channel(channel));
            }
        }
        return channels;
    }

    /** The channel last played from this IPTV or provider source that its loaded list still has, or null. */
    /**
     * The Live TV tile's kind and detail lines for the default source (sourceId, "" for Airtel) and
     * the channel it resumes; Settings' Appearance preview shows the same.
     */
    static String[] liveLines(Context context, String sourceId, IptvChannel lastIptv) {
        if (sourceId.isEmpty() && !AirtelTv.isAirtelBox(context)) {
            return new String[]{"No channel source yet", "Press OK to add a playlist or sign in to a TV provider"};
        }
        if (sourceId.isEmpty()) {
            String detail = "Watch now";
            if (!Prefs.recentChannels(context).isEmpty()) {
                String last = AirtelTv.lastChannel(context);
                Channel resumed = ChannelStore.peek(last);
                detail += "  ·  Continue " + (resumed != null && !resumed.name.isEmpty() ? resumed.name : "Ch " + last);
            }
            return new String[]{"Airtel Xstream", detail};
        }
        return new String[]{ChannelBrowser.sourceName(context, sourceId), lastIptv == null
                ? "Press OK to pick a channel"
                : "Watch now  ·  Continue " + (lastIptv.name.isEmpty() ? "Ch " + lastIptv.number : lastIptv.name)};
    }

    static IptvChannel lastPlayed(Context context, String sourceId) {
        for (String key : IptvStore.recent(context)) {
            IptvChannel channel = key.startsWith(sourceId + "/") ? IptvStore.find(context, key) : null;
            if (channel != null) {
                return channel;
            }
        }
        return null;
    }

    /**
     * CH+ and CH- on Home tune the channel after or before the last one watched in the first of
     * the user's lists (Airtel and IPTV channels alike), or its first or last channel when the last
     * one watched isn't in it.
     */
    private void tuneFavourite(int delta) {
        List<Channel> favourites = FavouriteLists.channels(this, FavouriteLists.first(this).items, true);
        if (favourites.isEmpty()) {
            Toast.makeText(this, "No favourite channels", Toast.LENGTH_SHORT).show();
            return;
        }
        // The channel watched last, Airtel or IPTV; before any history (just updated), as 2.1 knew it.
        String lastWatched = TuneHistory.newestItem(this);
        if (lastWatched == null) {
            String iptvLast = IptvStore.playedSinceAirtel(this);
            lastWatched = iptvLast != null ? iptvLast : AirtelTv.lastChannel(this);
        }
        int last = -1;
        List<IptvChannel> zap = new ArrayList<>();
        for (int i = 0; i < favourites.size(); i++) {
            if (FavouriteLists.item(favourites.get(i)).equals(lastWatched)) {
                last = i;
            }
            if (favourites.get(i).iptv != null) {
                zap.add(favourites.get(i).iptv);
            }
        }
        int next = last >= 0 ? Math.floorMod(last + delta, favourites.size())
                : delta > 0 ? 0 : favourites.size() - 1;
        Channel channel = favourites.get(next);
        if (channel.iptv != null) {
            IptvPlayer.play(this, channel.iptv, zap); // CH+ and CH- in the player go on through the list's IPTV channels
        } else {
            AirtelTv.tune(this, channel.number);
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

    private void addChannelDigit(int digit) {
        if (channelDigits.length() == MAX_CHANNEL_DIGITS) {
            channelDigits.setLength(0);
        }
        channelDigits.append(digit);

        // "CH 75_": small accent "CH", the digits, then a faint slot for the next one.
        SpannableStringBuilder typed = new SpannableStringBuilder("CH ");
        typed.setSpan(new RelativeSizeSpan(0.4f), 0, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        typed.setSpan(new ForegroundColorSpan(theme.accentText), 0, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        typed.append(channelDigits);
        if (channelDigits.length() < MAX_CHANNEL_DIGITS) {
            typed.append("_", new ForegroundColorSpan(Theme.blend(theme.textSecondary, theme.surface, 0.5f)),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        channelNumber.setText(typed);
        // Digits follow the default source, as the Live TV tile does.
        IptvChannel iptv = defaultSourceChannel(channelDigits.toString());
        Channel channel = iptv != null ? new Channel(iptv)
                : ChannelBrowser.defaultSourceId(this).isEmpty() ? ChannelStore.peek(channelDigits.toString()) : null;
        String name = channel != null ? channel.name : "";
        channelName.setText(name);
        channelName.setVisibility(name.isEmpty() ? View.GONE : View.VISIBLE);
        String logo = showLogos && channel != null ? channel.logoUrl : null;
        channelLogo.setVisibility(logo != null ? View.VISIBLE : View.GONE);
        LogoCache.into(channelLogo, logo);

        if (channelEntry.getVisibility() != View.VISIBLE) {
            channelEntry.setVisibility(View.VISIBLE);
            if (motion) {
                channelEntry.setAlpha(0f);
                channelEntry.animate().alpha(1f).setDuration(120).start();
            }
        }
        handler.removeCallbacks(entryTimeout);
        handler.removeCallbacks(autoTuneTick);
        if (Prefs.autoTuneNumbers(this)) {
            autoTuneAt = SystemClock.uptimeMillis() + Prefs.AUTO_TUNE_MS;
            autoTuneTick();
        } else {
            channelHint.setText(ENTRY_HINT);
            handler.postDelayed(entryTimeout, CHANNEL_ENTRY_TIMEOUT_MS);
        }
    }

    /** Auto-tune: counts the seconds down in the number box, then tunes the number. */
    private void autoTuneTick() {
        long left = autoTuneAt - SystemClock.uptimeMillis();
        if (left <= 0) {
            tuneTypedChannel();
            return;
        }
        long seconds = (left + 999) / 1000;
        channelHint.setText("Tuning in " + seconds + " s  ·  Back cancels");
        handler.postDelayed(autoTuneTick, left - (seconds - 1) * 1000);
    }

    private void tuneTypedChannel() {
        String number = channelDigits.toString();
        clearChannelEntry();
        if (number.isEmpty()) {
            return;
        }
        String sourceId = ChannelBrowser.defaultSourceId(this);
        if (sourceId.isEmpty() && !AirtelTv.isAirtelBox(this)) {
            Toast.makeText(this, "Add a channel source first: Settings > TV channels", Toast.LENGTH_SHORT).show();
            return;
        }
        if (sourceId.isEmpty()) {
            AirtelTv.tune(this, ChannelStore.normalize(number)); // "0755" -> "755"
            return;
        }
        IptvChannel channel = defaultSourceChannel(number);
        if (channel != null) {
            IptvPlayer.play(this, channel);
        } else {
            Toast.makeText(this, "No channel " + ChannelStore.normalize(number) + " in "
                    + ChannelBrowser.sourceName(this, sourceId), Toast.LENGTH_SHORT).show();
        }
    }

    /** Long-press BACK: Home plays nothing itself, so this tunes the channel watched last (TuneHistory). */
    private void recallChannel() {
        String id = TuneHistory.before(this, null);
        if (id == null) {
            Toast.makeText(this, "No channel watched yet", Toast.LENGTH_SHORT).show();
            return;
        }
        TuneHistory.play(this, id);
    }

    /** The default source's channel with this number; null on Airtel TV or when there's none. */
    private IptvChannel defaultSourceChannel(String number) {
        String sourceId = ChannelBrowser.defaultSourceId(this);
        if (sourceId.isEmpty()) {
            return null;
        }
        String wanted = ChannelStore.normalize(number);
        for (IptvChannel channel : IptvStore.channels(this, sourceId)) {
            if (ChannelStore.normalize(channel.number).equals(wanted)) {
                return channel;
            }
        }
        return null;
    }

    private void clearChannelEntry() {
        handler.removeCallbacks(entryTimeout);
        handler.removeCallbacks(autoTuneTick);
        channelDigits.setLength(0);
        channelEntry.setVisibility(View.GONE);
    }

    // --- Apps and Continue -----------------------------------------------------------------------

    /**
     * Works out the channel list, Continue, My apps and All apps with each app's art on the worker,
     * then shows them. Cheap when nothing changed: the package scan is shared and cached until a
     * package broadcast, and art is kept per app.
     */
    private void loadHome() {
        int load = ++homeLoads;
        Context app = getApplicationContext();
        AppStore store = appStore;
        String sort = appSort;
        int max = columns;
        boolean recent = recentRows != null;
        boolean pinned = pinnedRows != null;
        boolean all = appRows != null;
        WORKER.execute(() -> {
            ChannelStore.all(app); // names and logos for Live TV and Continue; quick once loaded
            HomeLists lists = new HomeLists();
            List<AppEntry> shown = new ArrayList<>();
            if (recent) {
                lists.recent = continueItems(app, store, max);
                for (ContinueItem item : lists.recent) {
                    if (item.app != null) {
                        shown.add(item.app);
                    }
                }
            }
            if (pinned) {
                lists.pinned = store.pinned();
                shown.addAll(lists.pinned);
            }
            if (all) {
                lists.apps = store.load(sort);
                lists.hidden = store.hidden().size();
                shown.addAll(lists.apps);
            }
            for (AppEntry entry : shown) {
                artOf(entry);
            }
            handler.post(() -> {
                if (load == homeLoads && !isDestroyed()) {
                    showHome(lists);
                }
            });
        });
    }

    /**
     * Continue, newest first: channels tuned from TV Home, IPTV channels watched and apps used from
     * anywhere, max in all. Airtel's app is left out; its channels stand for it. On the worker.
     */
    private static List<ContinueItem> continueItems(Context context, AppStore store, int max) {
        List<ContinueItem> items = new ArrayList<>();
        for (Map.Entry<String, Long> tuned : Prefs.recentChannelTimes(context).entrySet()) {
            Channel channel = ChannelStore.peek(tuned.getKey());
            items.add(new ContinueItem(channel != null ? channel : new Channel(tuned.getKey(), "", "", null),
                    null, tuned.getValue()));
        }
        for (Channel watched : iptvChannels(context, IptvStore.recent(context))) {
            items.add(new ContinueItem(watched, null, IptvStore.watchedAt(context, watched.iptv.key())));
        }
        for (AppStore.Recent used : store.recent(max + 1)) {
            if (!AirtelTv.PACKAGE.equals(used.app.packageName)) {
                items.add(new ContinueItem(null, used.app, used.at));
            }
        }
        items.sort((a, b) -> Long.compare(b.at, a.at)); // stable: tunes saved without a time stay in order, last
        return items.size() > max ? new ArrayList<>(items.subList(0, max)) : items;
    }

    private void showHome(HomeLists lists) {
        handler.removeCallbacks(firstRows);
        reloadLive(); // the channel list may have just loaded
        reloadChips();
        showRows();
        if (lists.recent != null) {
            StringBuilder shown = new StringBuilder();
            for (ContinueItem item : lists.recent) {
                if (item.app != null) {
                    shown.append(item.app.packageName).append('=').append(item.app.label);
                } else {
                    Channel channel = item.channel;
                    shown.append(channel.iptv != null ? channel.iptv.key() : channel.number).append('=')
                            .append(channel.name).append('=').append(channel.logoUrl);
                }
                shown.append(',');
            }
            if (!shown.toString().equals(recentShown)) {
                recentShown = shown.toString();
                List<View> tiles = new ArrayList<>();
                for (ContinueItem item : lists.recent) {
                    tiles.add(item.app != null ? appTile(item.app, "Continue", "continue:app:")
                            : channelTile(item.channel, "continue:channel:", "Watched recently"));
                }
                fillSection(recentRows, tiles);
            }
        }
        if (lists.pinned != null) {
            String shown = names(lists.pinned);
            if (!shown.equals(pinnedShown)) {
                pinnedShown = shown;
                // With nothing pinned, one tile that adds apps keeps pinning easy to find.
                fillSection(pinnedRows, lists.pinned.isEmpty()
                        ? tiles(addAppsTile()) : appTiles(lists.pinned, "Pinned app", "pinned:"));
            }
        }
        if (lists.apps != null) {
            String shown = names(lists.apps) + "|" + lists.hidden;
            if (!shown.equals(appsShown)) {
                appsShown = shown;
                List<View> tiles = appTiles(lists.apps, "App", "app:");
                if (lists.hidden > 0) {
                    tiles.add(hiddenAppsTile(lists.hidden));
                }
                fillSection(appRows, tiles);
            }
        }
        animateIn = false; // later arrivals just appear
        if (focusPending || focusAfterRecreate != null) {
            placeFocus();
        }
        focusAfterRecreate = null; // a tile that is gone now isn't waited for
        keepFocusInView();
    }

    private static String names(List<AppEntry> apps) {
        StringBuilder names = new StringBuilder();
        for (AppEntry app : apps) {
            names.append(app.packageName).append('=').append(app.label).append(',');
        }
        return names.toString();
    }

    private List<View> appTiles(List<AppEntry> apps, String kind, String tagPrefix) {
        List<View> tiles = new ArrayList<>();
        for (AppEntry app : apps) {
            tiles.add(appTile(app, kind, tagPrefix));
        }
        return tiles;
    }

    private static List<View> tiles(View tile) {
        List<View> tiles = new ArrayList<>();
        tiles.add(tile);
        return tiles;
    }

    /** My apps with nothing pinned: OK lists the apps to pin. */
    private TileView addAppsTile() {
        TileView tile = tile("pin", surfaceColors, "My apps", "Add apps",
                "Pick apps for this row  ·  Or hold OK on any app to pin it", () -> {
                    dismissTips();
                    AppMenu.showPinApps(this, appStore, this::loadHome);
                });
        iconAndTitle(tile, R.drawable.ic_add, "Add apps");
        return tile;
    }

    private TileView appTile(AppEntry app, String kind, String tagPrefix) {
        TileView tile = tile(tagPrefix + app.packageName, surfaceColors, kind, app.label, APP_DETAIL, () -> {
            if (!appStore.launch(app.packageName)) {
                Toast.makeText(this, "Can't open " + app.label, Toast.LENGTH_SHORT).show();
                loadHome(); // it may have been uninstalled
            }
        });
        tile.setOnLongClickListener(v -> {
            AppMenu.show(this, appStore, app, this::loadHome);
            return true;
        });
        Art art = artOf(app); // normally worked out by loadHome already
        tile.setGlow(art.colour != 0 ? art.colour : theme.accent);
        if (art.banner != null) {
            // Within 3% of 16:9 a banner is stretched over the whole tile, so the tile's own fill
            // would only be overdrawn. Others are fitted, not cropped: some (F-Droid) lost their edges.
            boolean fills = Math.abs(art.banner.getWidth() * 9f / (16f * art.banner.getHeight()) - 1) <= 0.03f;
            if (fills) {
                tile.setBackground(null);
            }
            tile.setBanner(art.banner, fills);
            if (showLabels) {
                bannerLabel(tile, app.label);
            }
        } else {
            iconAndLabel(tile, app.icon(), app.label);
        }
        return tile;
    }

    /**
     * An app's banner and glow colour, decoded once and kept in APP_ART; for an icon tile the
     * entry's icon is loaded too. Called on the worker, so building tiles decodes nothing.
     */
    private static Art artOf(AppEntry app) {
        Art art = APP_ART.get(app.packageName);
        if (art == null) {
            Drawable banner = app.banner();
            Bitmap bitmap = bannerShaped(banner) ? bitmapOf(banner) : null;
            art = new Art(bitmap, GlowView.colourOf(bitmap != null ? banner : app.icon()));
            APP_ART.put(app.packageName, art);
        }
        if (art.banner == null) {
            app.icon();
        }
        return art;
    }

    /** TV banners are wide; some apps put a square image there, which would crop badly. */
    private static boolean bannerShaped(Drawable banner) {
        return banner != null && banner.getIntrinsicHeight() > 0
                && banner.getIntrinsicWidth() >= 1.4f * banner.getIntrinsicHeight();
    }

    /** A banner as a bitmap: its own if it is one, else drawn once at its size; null if it can't be drawn. */
    private static Bitmap bitmapOf(Drawable banner) {
        if (banner instanceof BitmapDrawable && ((BitmapDrawable) banner).getBitmap() != null) {
            return ((BitmapDrawable) banner).getBitmap();
        }
        Rect bounds = banner.copyBounds();
        try {
            Bitmap bitmap = Bitmap.createBitmap(banner.getIntrinsicWidth(), banner.getIntrinsicHeight(),
                    Bitmap.Config.ARGB_8888);
            banner.setBounds(0, 0, bitmap.getWidth(), bitmap.getHeight());
            banner.draw(new Canvas(bitmap));
            return bitmap;
        } catch (RuntimeException e) {
            return null; // e.g. a hardware bitmap inside, which a software canvas can't draw
        } finally {
            banner.setBounds(bounds);
        }
    }

    /** A logo's own colour, worked out once per url; 0 when the logo is too grey to have one. */
    private static int logoColour(String url, Drawable logo) {
        Integer colour = LOGO_COLOURS.get(url);
        if (colour == null) {
            colour = logo != null ? GlowView.colourOf(logo) : 0;
            LOGO_COLOURS.put(url, colour);
        }
        return colour;
    }

    private TileView hiddenAppsTile(int count) {
        TileView tile = tile("hidden", surfaceColors, "TV Home", "Hidden apps",
                count + (count == 1 ? " app is" : " apps are") + " hidden  ·  Press OK to show one again",
                () -> AppMenu.showHiddenApps(this, appStore, this::loadHome));
        iconAndLabel(tile, tinted(R.drawable.ic_hidden), "Hidden apps");
        return tile;
    }

    /** An app's tile art: its banner as a bitmap (null to use the icon) and its glow colour (0 for none). */
    private static final class Art {

        final Bitmap banner;
        final int colour;

        Art(Bitmap banner, int colour) {
            this.banner = banner;
            this.colour = colour;
        }
    }

    /** One Continue tile: a channel or an app, and when it was last watched or used. */
    private static final class ContinueItem {

        final Channel channel;
        final AppEntry app;
        final long at;

        ContinueItem(Channel channel, AppEntry app, long at) {
            this.channel = channel;
            this.app = app;
            this.at = at;
        }
    }

    /** What loadHome worked out on the worker; a list is null when its section is turned off. */
    private static final class HomeLists {

        List<ContinueItem> recent;
        List<AppEntry> pinned;
        List<AppEntry> apps;
        int hidden;
    }

    // --- Assistant suggestions -------------------------------------------------------------------

    /** The chips row, full width like Live TV so it can slide when the chips don't fit. */
    private View chipsSection() {
        chipRow = new LinearLayout(this);
        chipRow.setPadding(side, 0, side, px(24));
        chipRow.setClipChildren(false);
        chipRow.setClipToPadding(false); // the first chip's ring reaches into the side margin
        RowScrollView scroller = new RowScrollView(this, side);
        scroller.setSmoothScrollingEnabled(motion);
        scroller.forceHasOverlappingRendering(false); // so its fade-in needs no offscreen layer
        scroller.addView(chipRow);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH, WRAP);
        params.leftMargin = -side;
        params.rightMargin = -side;
        scroller.setLayoutParams(params);
        return scroller;
    }

    /** Fills the chips row when what it would say changed: an Ask chip, then requests to try. */
    private void reloadChips() {
        if (chipRow == null) {
            return;
        }
        List<String> requests = suggestions();
        String shown = String.join("|", requests);
        if (shown.equals(chipsShown)) {
            return;
        }
        chipsShown = shown;
        View focused = getCurrentFocus();
        Object focusedTag = focused != null && focused.getParent() == chipRow ? focused.getTag() : null;
        chipRow.removeAllViews();
        addChip(chip("chip:ask", "Ask", "Press OK, then speak", R.drawable.ic_mic, null));
        for (int i = 0; i < requests.size(); i++) {
            addChip(chip("chip:" + i, requests.get(i), "Press OK to ask the assistant", 0, requests.get(i)));
        }
        if (focusedTag != null) {
            View again = chipRow.findViewWithTag(focusedTag);
            (again != null ? again : chipRow.getChildAt(0)).requestFocus();
        }
    }

    /** Things the household might not think to ask; the first names a favourite channel once its name is known. */
    private List<String> suggestions() {
        List<String> requests = new ArrayList<>();
        for (Channel channel : FavouriteChannels.channelsNow(this)) {
            if (!channel.name.isEmpty()) {
                requests.add("Put on " + channel.name);
                break;
            }
        }
        requests.add("What's on now?");
        requests.add("Play Tamil songs on YouTube");
        requests.add("Sleep in 30 minutes");
        return requests;
    }

    private void addChip(TileView chip) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(WRAP, px(40));
        if (chipRow.getChildCount() > 0) {
            params.leftMargin = px(12);
        }
        chipRow.addView(chip, params);
    }

    /** A short tile with an optional icon and the request; OK opens the assistant with it. */
    private TileView chip(String tag, String title, String detail, int iconRes, String request) {
        TileView chip = tile(tag, surfaceColors, "Ask the assistant", title, detail, () -> ask(request));
        chip.limitZoom(1.05f); // as the channel tabs: a wide tile at 1.1 reaches its neighbour
        LinearLayout content = new LinearLayout(this);
        content.setGravity(Gravity.CENTER_VERTICAL);
        content.setPadding(px(16), 0, px(18), 0);
        if (iconRes != 0) {
            ImageView icon = new ImageView(this);
            icon.setImageDrawable(tinted(iconRes));
            LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(px(18), px(18));
            iconParams.rightMargin = px(8);
            content.addView(icon, iconParams);
        }
        content.addView(text(title, usp(15), theme.text, MEDIUM));
        chip.addView(content, new FrameLayout.LayoutParams(WRAP, MATCH));
        return chip;
    }

    /** Opens the assistant listening, or with request to run (AssistantActivity.EXTRA_REQUEST). */
    private void ask(String request) {
        dismissTips();
        Intent intent = new Intent(this, AssistantActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (request == null) {
            intent.putExtra(AssistantActivity.EXTRA_VOICE, true);
        } else {
            intent.putExtra(AssistantActivity.EXTRA_REQUEST, request);
        }
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, "The assistant isn't available", Toast.LENGTH_SHORT).show();
        }
    }

    // --- Idle clock ------------------------------------------------------------------------------

    /** Starts the wait for the idle clock again; Home must be in front and the clock turned on. */
    private void idleLater() {
        handler.removeCallbacks(idleClock);
        if (idleClockMs > 0 && resumed) {
            handler.postDelayed(idleClock, idleClockMs);
        }
    }

    /** Dims Home under a large clock until the next key press, which only wakes it. */
    private void showIdleClock() {
        if (!resumed) {
            return;
        }
        if (!hasWindowFocus()) {
            idleLater(); // Settings, a menu or the assistant is open and taking the keys
            return;
        }
        clearChannelEntry();
        if (idleOverlay == null) {
            FrameLayout overlay = new FrameLayout(this);
            // Black at 85% on every theme, so Home shows faintly; light themes' dark text would vanish
            // on it, so the clock is light there.
            overlay.setBackgroundColor(0xD9000000);
            int secondary = theme.light ? 0xFFBDBDBD : theme.textSecondary;
            LinearLayout face = new LinearLayout(this);
            face.setOrientation(LinearLayout.VERTICAL);
            face.setGravity(Gravity.CENTER_HORIZONTAL);
            TextClock time = clock(Prefs.clock24h(this) ? "HH:mm" : "h:mm", 96, theme.light ? 0xFFF2F2F2 : theme.text,
                    LIGHT);
            time.setFontFeatureSettings("tnum");
            // Wrapped, so the face's gravity centres each line under the time (the default fills the width).
            face.addView(time, new LinearLayout.LayoutParams(WRAP, WRAP));
            face.addView(clock("EEEE, d MMMM", 20, secondary, MEDIUM), new LinearLayout.LayoutParams(WRAP, WRAP));
            TextView hint = text("Press any key", 14, secondary, Typeface.DEFAULT);
            hint.setPadding(0, px(24), 0, 0);
            face.addView(hint, new LinearLayout.LayoutParams(WRAP, WRAP));
            overlay.addView(face, new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER));
            // Added once, last, so it covers everything else on Home.
            root.addView(overlay, new FrameLayout.LayoutParams(MATCH, MATCH));
            idleOverlay = overlay;
        }
        // Somewhere a little different each time, so nothing stays in one place on the panel.
        View face = ((ViewGroup) idleOverlay).getChildAt(0);
        face.setTranslationX((float) (Math.random() - 0.5) * px(240));
        face.setTranslationY((float) (Math.random() - 0.5) * px(160));
        idleOverlay.setVisibility(View.VISIBLE);
        if (motion) {
            idleOverlay.setAlpha(0f);
            idleOverlay.animate().alpha(1f).setDuration(600).start();
        }
    }

    private void hideIdleClock() {
        if (idleOverlay != null) {
            idleOverlay.animate().cancel();
            idleOverlay.setVisibility(View.GONE);
        }
    }

    // --- Header ----------------------------------------------------------------------------------

    private View header() {
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(side, px(24), side, 0);
        header.setClipChildren(false); // the gear's focus ring...
        header.setClipToPadding(false); // ...which reaches into the side margin

        shelf = new LinearLayout(this);
        shelf.setOrientation(LinearLayout.VERTICAL);
        shelf.forceHasOverlappingRendering(false); // so its fade needs no offscreen layer
        shelfKind = caps("", usp(12), theme.accentText);
        shelfTitle = text("", usp(28), theme.text, MEDIUM);
        shelfDetail = text("", usp(15), theme.textSecondary, Typeface.DEFAULT);
        // Full width and one line each, so new text only redraws them, with no layout pass.
        shelf.addView(shelfKind);
        shelf.addView(shelfTitle);
        shelf.addView(shelfDetail);
        header.addView(shelf, new LinearLayout.LayoutParams(0, WRAP, 1));

        LinearLayout status = new LinearLayout(this);
        status.setOrientation(LinearLayout.VERTICAL);
        status.setGravity(Gravity.END);
        String clockStyle = Prefs.clockStyle(this);
        boolean clock24h = Prefs.clock24h(this);
        if ("large".equals(clockStyle)) {
            LinearLayout time = new LinearLayout(this);
            TextClock clock = clock(clock24h ? "HH:mm" : "h:mm", usp(34), theme.text, LIGHT);
            clock.setFontFeatureSettings("tnum"); // digits keep their width as the minutes change
            time.addView(clock);
            if (!clock24h) {
                TextClock amPm = clock("a", usp(14), theme.textSecondary, MEDIUM);
                amPm.setPadding(px(6), 0, 0, 0);
                time.addView(amPm);
            }
            status.addView(time, new LinearLayout.LayoutParams(WRAP, WRAP));
            status.addView(clock("EEEE, d MMMM", usp(14), theme.textSecondary, MEDIUM),
                    new LinearLayout.LayoutParams(WRAP, WRAP));
        } else if ("compact".equals(clockStyle)) {
            // Time and date on one line.
            LinearLayout time = new LinearLayout(this);
            TextClock clock = clock(clock24h ? "HH:mm" : "h:mm a", usp(18), theme.text, MEDIUM);
            clock.setFontFeatureSettings("tnum");
            time.addView(clock);
            TextClock date = clock("EEE d MMM", usp(14), theme.textSecondary, MEDIUM);
            date.setPadding(px(10), 0, 0, 0);
            time.addView(date);
            status.addView(time, new LinearLayout.LayoutParams(WRAP, WRAP));
        }
        networkStatus = text("", usp(14), theme.textSecondary, MEDIUM);
        networkDot = dot(theme.accent, 8);
        networkStatus.setCompoundDrawablesRelativeWithIntrinsicBounds(networkDot, null, null, null);
        networkStatus.setCompoundDrawablePadding(px(8));
        networkStatus.setVisibility(showNetwork ? View.VISIBLE : View.GONE);
        status.addView(networkStatus, new LinearLayout.LayoutParams(WRAP, WRAP));
        // Cached as one texture: its clock changes once a minute, the network rarely.
        status.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        header.addView(status);

        // Home settings (themes, layout, clock); Up from the top row, or the remote's options key,
        // reaches it. Holding OK opens quick settings instead.
        gear = new TileView(this, theme, surfaceColors, "TV Home", "Home settings",
                "Theme, layout, clock  ·  Hold OK for quick settings");
        gear.setTag("settings");
        gear.setOnClickListener(v -> openSettings());
        gear.setOnLongClickListener(v -> {
            dismissTips();
            AppMenu.showQuickSettings(this, this::recreateKeepingFocus);
            return true;
        });
        ImageView icon = new ImageView(this);
        icon.setImageDrawable(tinted(R.drawable.ic_settings));
        gear.addView(icon, new FrameLayout.LayoutParams(px(22), px(22), Gravity.CENTER));
        LinearLayout.LayoutParams gearParams = new LinearLayout.LayoutParams(px(44), px(44));
        gearParams.leftMargin = px(28);
        header.addView(gear, gearParams);
        return header;
    }

    private void showInShelf(TileView tile) {
        if (tile == shelfTile) {
            return;
        }
        shelfTile = tile;
        shelfKind.setText(tile.kind);
        shelfTitle.setText(tile.title);
        shelfDetail.setText(tile.detail);
        boolean animate = motion && !TileView.keyRepeating;
        ambient(tile.glowColor(), animate);
        if (animate) {
            shelf.setAlpha(0.3f);
            shelf.setTranslationY(px(4));
            shelf.animate().alpha(1f).translationY(0).setDuration(180).start();
        }
    }

    private void ambient(int colour, boolean animate) {
        if (glow != null) {
            glow.setColor(colour, animate);
        }
    }

    /** Shows the default network's state; caps is null when there is none. */
    private void showNetwork(NetworkCapabilities caps) {
        String status;
        boolean ok = true;
        if (caps == null) {
            status = "Offline";
            ok = false;
        } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
            status = "Ethernet";
        } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            // Signal strength is only reported from Android 10.
            int dbm = Build.VERSION.SDK_INT >= 29
                    ? caps.getSignalStrength() : NetworkCapabilities.SIGNAL_STRENGTH_UNSPECIFIED;
            if (dbm == NetworkCapabilities.SIGNAL_STRENGTH_UNSPECIFIED) {
                status = "Wi-Fi";
            } else {
                status = "Wi-Fi  ·  " + (dbm >= -55 ? "Excellent" : dbm >= -66 ? "Good" : dbm >= -77 ? "Fair" : "Weak");
                ok = dbm >= -77;
            }
        } else {
            status = "Connected";
        }
        if (caps != null && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
            status += "  ·  No internet";
            ok = false;
        }
        // Wi-Fi reports signal changes often; the cached header redraws only when what it shows changes.
        if ((status + ok).equals(networkShown)) {
            return;
        }
        networkShown = status + ok;
        networkStatus.setText(status);
        networkDot.setColor(ok ? theme.accent : theme.live);
    }

    private View channelEntry() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setMinimumWidth(px(220));
        card.setPadding(px(28), px(12), px(28), px(14));
        // Opaque: it sits over the big clock, which showed through even at 95%.
        GradientDrawable background = rounded(0xFF000000 | theme.surface, theme.cornerRadiusDp);
        background.setStroke(px(1), 0x26000000 | (theme.text & 0xFFFFFF));
        card.setBackground(background);
        channelNumber = text("", 52, theme.text, LIGHT);
        channelNumber.setFontFeatureSettings("tnum");
        channelLogo = new ImageView(this);
        channelLogo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        channelName = text("", 18, theme.text, MEDIUM);
        channelName.setMaxWidth(px(320));
        channelHint = text(ENTRY_HINT, 14, theme.textSecondary, Typeface.DEFAULT);
        channelHint.setFontFeatureSettings("tnum"); // the countdown's digit keeps its width
        channelHint.setPadding(0, px(4), 0, 0);
        card.addView(channelNumber);
        LinearLayout.LayoutParams logoParams = new LinearLayout.LayoutParams(MATCH, px(44));
        logoParams.setMargins(0, px(2), 0, px(4));
        card.addView(channelLogo, logoParams);
        card.addView(channelName);
        card.addView(channelHint);
        for (TextView line : new TextView[]{channelNumber, channelName, channelHint}) {
            line.setGravity(Gravity.CENTER);
        }
        card.setVisibility(View.GONE);
        channelEntry = card;
        return card;
    }

    // --- Views -----------------------------------------------------------------------------------

    private TextView sectionTitle(String text) {
        // Text at 85% on dark themes; full on light ones, where 85% fell under 4.5:1 on the lower background.
        int colour = theme.light ? theme.text : 0xD9000000 | (theme.text & 0xFFFFFF);
        TextView title = text(text, usp(16), colour, MEDIUM);
        title.setLetterSpacing(0.02f);
        title.setPadding(0, px(4), 0, px(14));
        return title;
    }

    private LinearLayout rows() {
        LinearLayout rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setClipChildren(false);
        return rows;
    }

    /** Fills an app section in rows of columns; a section left with no tiles is hidden. */
    private void fillSection(LinearLayout rows, List<View> tiles) {
        fillRows(rows, tiles, columns);
        View section = (View) rows.getParent();
        if (tiles.isEmpty()) {
            section.setVisibility(View.GONE);
        } else {
            reveal(section);
        }
    }

    /**
     * Lays a section's tiles out in rows of perRow. If one of its old tiles had focus, focus moves to
     * the new tile with the same tag, or to whatever now sits in its place (the app was hidden or
     * uninstalled), instead of jumping back to the top.
     */
    private void fillRows(LinearLayout rows, List<View> tiles, int perRow) {
        View focused = getCurrentFocus();
        int index = -1;
        if (focused != null && focused.getParent() != null && focused.getParent().getParent() == rows) {
            ViewGroup row = (ViewGroup) focused.getParent();
            index = rows.indexOfChild(row) * perRow + row.indexOfChild(focused);
        }
        int scrollY = scroll.getScrollY();

        rows.removeAllViews();
        LinearLayout row = null;
        for (int i = 0; i < tiles.size(); i++) {
            if (i % perRow == 0) {
                row = new LinearLayout(this);
                row.setClipChildren(false);
                // With padding set, a ViewGroup clips to it even when clipChildren is false, which cut
                // the focused tile's zoom and ring at the row's edges.
                row.setClipToPadding(false);
                row.setPadding(0, 0, 0, px(24));
                rows.addView(row);
            }
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(tileWidth, tileHeight);
            if (i % perRow > 0) {
                params.leftMargin = gap;
            }
            row.addView(tiles.get(i), params);
        }

        if (index >= 0) {
            View again = rows.findViewWithTag(focused.getTag());
            if (again == null) {
                again = tiles.isEmpty() ? firstTile() : tiles.get(Math.min(index, tiles.size() - 1));
            }
            scroll.scrollTo(0, scrollY);
            again.requestFocus();
        }
        settleLater(); // new rows start uncached
    }

    private TileView tile(String tag, int[] colors, String kind, String title, String detail, Runnable onClick) {
        TileView tile = new TileView(this, theme, colors, kind, title, detail);
        tile.setTag(tag);
        tile.setOnClickListener(v -> onClick.run());
        return tile;
    }

    /** Places a child in a corner of a tile, inset from the rounded edge. */
    private void corner(TileView tile, View child, int gravity) {
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(WRAP, WRAP, gravity);
        params.setMargins(tpx(14), tpx(12), tpx(14), tpx(12));
        tile.addView(child, params);
    }

    /** A small icon in the top corner and a title in the bottom one, as on the Guide tile. */
    private void iconAndTitle(TileView tile, int iconRes, String title) {
        ImageView icon = new ImageView(this);
        icon.setImageDrawable(tinted(iconRes));
        corner(tile, icon, Gravity.TOP | Gravity.START);
        icon.getLayoutParams().width = tpx(24);
        icon.getLayoutParams().height = tpx(24);
        corner(tile, tileTitle(title), Gravity.BOTTOM | Gravity.START);
    }

    /** Centred icon and name, for apps without a banner. */
    private void iconAndLabel(TileView tile, Drawable icon, String label) {
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER);
        content.setPadding(tpx(12), 0, tpx(12), 0);
        ImageView image = new ImageView(this);
        image.setImageDrawable(icon);
        tile.setArt(image);
        content.addView(image, new LinearLayout.LayoutParams(tpx(40), tpx(40)));
        TextView name = text(label, tsp(14), theme.text, MEDIUM);
        name.setGravity(Gravity.CENTER);
        name.setPadding(0, tpx(6), 0, 0);
        content.addView(name, new LinearLayout.LayoutParams(MATCH, WRAP));
        tile.addView(content, new FrameLayout.LayoutParams(MATCH, MATCH));
    }

    /** The app's name on a dark fade across the bottom of its banner (Prefs.showAppLabels). */
    private void bannerLabel(TileView tile, String label) {
        TextView name = text(label, tsp(14), 0xFFFFFFFF, MEDIUM);
        name.setIncludeFontPadding(false);
        name.setPadding(tpx(10), tpx(12), tpx(10), tpx(7));
        GradientDrawable fade = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x00000000, 0xB3000000});
        float radius = theme.cornerRadiusDp * dp; // the tile's bottom corners
        fade.setCornerRadii(new float[]{0, 0, 0, 0, radius, radius, radius, radius});
        name.setBackground(fade);
        tile.addView(name, new FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM));
    }

    private TextView tileTitle(String text) {
        TextView title = text(text, tsp(16), theme.text, MEDIUM);
        title.setIncludeFontPadding(false);
        return title;
    }

    /** Single-line text, ellipsized when it doesn't fit. */
    private TextView text(CharSequence value, float sp, int color, Typeface typeface) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(sp);
        view.setTextColor(color);
        view.setTypeface(typeface);
        view.setSingleLine(true);
        view.setEllipsize(TextUtils.TruncateAt.END);
        return view;
    }

    /** Small letter-spaced capitals, for labels. */
    private TextView caps(CharSequence value, float sp, int color) {
        TextView view = text(value, sp, color, MEDIUM);
        view.setAllCaps(true);
        view.setLetterSpacing(0.16f);
        return view;
    }

    /** A clock in the given format whatever the system's 12/24-hour setting; Prefs chooses. */
    private TextClock clock(String format, float sp, int color, Typeface typeface) {
        TextClock clock = new TextClock(this);
        clock.setFormat12Hour(format);
        clock.setFormat24Hour(format);
        clock.setTextSize(sp);
        clock.setTextColor(color);
        clock.setTypeface(typeface);
        return clock;
    }

    private Drawable tinted(int resId) {
        Drawable icon = getDrawable(resId).mutate();
        icon.setTint(theme.text);
        return icon;
    }

    private GradientDrawable dot(int color, int sizeDp) {
        GradientDrawable dot = new GradientDrawable();
        dot.setShape(GradientDrawable.OVAL);
        dot.setColor(color);
        dot.setSize(px(sizeDp), px(sizeDp));
        return dot;
    }

    private GradientDrawable rounded(int color, int radiusDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(px(radiusDp));
        return drawable;
    }

    private int px(int dps) {
        return Math.round(dps * dp);
    }

    /** Header and section text: sp times Prefs.uiScale, but never below 12 sp (or sp itself if smaller). */
    private float usp(float sp) {
        return Math.max(sp * uiScale, Math.min(sp, 12));
    }

    /** Tile text size: sp scaled to the tile, but never below 12 sp (or sp itself if smaller), times uiScale. */
    private float tsp(float sp) {
        return Math.max(sp * tileScale, Math.min(sp, 12) * Math.max(1f, uiScale));
    }

    /** Tile inset or icon size: dp scaled to the tile, in pixels. */
    private int tpx(int dps) {
        return Math.round(dps * dp * tileScale);
    }
}
