package dev.tvhome;

import android.animation.TimeInterpolator;
import android.app.Activity;
import android.content.Intent;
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
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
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

/**
 * Home screen for the Airtel Xstream IPTV box.
 *
 * Live TV stays in com.airtel.tv (IPTV tuner input, player and Verimatrix DRM); this launcher only opens
 * it through the same DeepLinkURL extra the box's own Live TV and Guide remote keys use
 * (tv.airtel.xstream.widget.GlobalKeyReceiver).
 *
 * Layout (DESIGN.md): a fixed header (the shelf naming whatever is focused, clock, network, settings)
 * over scrolling sections of equal 16:9 tiles, in the order Prefs.sections gives: Live TV with the
 * favourite channels (Live TV, Guide, All channels, then favourites), recently used apps, My apps,
 * all apps. An ambient glow behind the top
 * of the screen takes the focused tile's colour.
 */
public class HomeActivity extends Activity {

    /** Boolean extra: open TV Home's settings once Home is showing (AgentTools open_settings "tvhome"). */
    static final String EXTRA_OPEN_SETTINGS = "open_settings";
    private static final int MAX_CHANNEL_DIGITS = 4;
    private static final long CHANNEL_ENTRY_TIMEOUT_MS = 2000;
    private static final String APP_DETAIL = "Press OK to open  ·  Hold OK for options";
    private static final String CHANNEL_DETAIL = "Press OK to watch  ·  Hold OK for options";
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final Typeface LIGHT = Typeface.create("sans-serif-light", Typeface.NORMAL);
    private static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private static final TimeInterpolator EASE = new PathInterpolator(0f, 0f, 0.2f, 1f);
    /** Rows are cached once focus and scrolling have been still this long: past a tile's 250 ms shrink. */
    private static final long SETTLE_MS = 300;
    /** Glow colours worked out from app and logo art, by package or logo url; 0 when too grey. */
    private static final Map<String, Integer> ART_COLOURS = new HashMap<>();

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable sleepRunnable = this::onSleepDeadline;
    private final StringBuilder channelDigits = new StringBuilder();
    private final Runnable entryTimeout = this::clearChannelEntry;
    private final Runnable cacheRows = this::cacheRows;
    private final Rect onScreen = new Rect();
    /** Each section's rows, top to bottom. */
    private final List<LinearLayout> sectionRows = new ArrayList<>();

    private Theme theme;
    /** Tile fills derived from the theme, top left to bottom right. */
    private int[] surfaceColors;
    private int[] liveColors;
    private int[] favColors;
    private boolean motion;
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
    /** Tile insets and icons are sized for a 160x90 dp tile (5 columns) and scaled by this. */
    private float tileScale;
    /** The same for tile text: tile size times Prefs.uiScale. */
    private float textScale;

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
    /** What each section was last built from, so an unchanged one isn't rebuilt. */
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
    private View tips;
    private View sleepOverlay;
    /** Set once this instance has scheduled the sleep timer; a stale deadline doesn't blank Home. */
    private boolean sleepArmed;
    /** The key that woke Home from the sleep overlay, swallowed with its repeats and up. */
    private int sleepSwallowKey;
    private ConnectivityManager.NetworkCallback networkCallback;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ChannelStore.preload(this); // warm the channel list off the UI thread
        theme = Theme.current(this);
        surfaceColors = new int[]{Theme.blend(theme.surface, theme.text, 0.05f), theme.surface};
        liveColors = theme.liveFill();
        favColors = theme.accentFill();
        motion = !Prefs.reducedMotion(this);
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
        textScale = tileHeight / (90 * dp) * uiScale;
        // The only full-screen layer: the root, the rows and the header draw no background.
        getWindow().setBackgroundDrawable(Wallpaper.background(this, theme));

        // Room above a focused row for its section title, and below it for the ring, clear of the scrim.
        scroll = new HomeScrollView(this, px(40), px(48));
        scroll.setFillViewport(true);
        scroll.setSmoothScrollingEnabled(motion);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setVerticalFadingEdgeEnabled(false);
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

        if (motion) {
            // Sections rise in one after another on first draw.
            for (int i = 0; i < column.getChildCount(); i++) {
                View section = column.getChildAt(i);
                section.setAlpha(0f);
                section.setTranslationY(px(12));
                section.animate().alpha(1f).translationY(0).setStartDelay(60L * i).setDuration(260)
                        .setInterpolator(EASE).start();
            }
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
        handler.removeCallbacks(sleepRunnable);
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!Theme.current(this).id.equals(theme.id)) {
            recreate(); // the assistant's set_theme changed it while Home was hidden
            return;
        }
        resumed = true;
        if (getIntent().getBooleanExtra(EXTRA_OPEN_SETTINGS, false)) {
            getIntent().removeExtra(EXTRA_OPEN_SETTINGS); // the assistant's open_settings "tvhome"
            openSettings();
        }
        // Refreshed every time Home shows, so installs, uninstalls, launches and Airtel's channel list
        // appear without a receiver. Sections that haven't changed are left alone.
        reloadLive();
        loadApps();
        if (getCurrentFocus() == null) { // first resume: the window isn't attached, so no focus callback
            TileView first = firstTile();
            first.requestFocus();
            showInShelf(first);
        }
        scheduleSleep();
        settleLater();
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
        // Home pressed while already home: close any open panel and go back to the top row.
        SettingsDialog.dismissOpen();
        ChannelBrowser.dismissOpen();
        AppMenu.dismissOpen();
        if (isFinishing() || isDestroyed()) {
            return; // a closed panel may have asked Home to recreate
        }
        if (sleepOverlay != null && sleepOverlay.getVisibility() == View.VISIBLE) {
            hideSleepOverlay();
            Prefs.setSleepDeadline(this, 0);
            sleepArmed = false;
        }
        clearChannelEntry();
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
        // The sleep overlay treats the next key press as a wake-up and swallows it (with its repeats
        // and up) so it doesn't also act on Home behind.
        if (sleepOverlay != null && sleepOverlay.getVisibility() == View.VISIBLE) {
            if (pressed) {
                hideSleepOverlay();
                Prefs.setSleepDeadline(this, 0);
                sleepArmed = false;
                sleepSwallowKey = keyCode;
            }
            return true;
        }
        if (sleepSwallowKey != 0) {
            if (keyCode == sleepSwallowKey) {
                if (event.getAction() == KeyEvent.ACTION_UP) {
                    sleepSwallowKey = 0;
                }
                return true;
            }
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                sleepSwallowKey = 0;
            }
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
                if (pressed && tips != null) {
                    dismissTips();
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
            clearChannelEntry();
        } else {
            clearChannelEntry();
            return super.dispatchKeyEvent(event);
        }
        return true;
    }

    private void openSettings() {
        dismissTips();
        SettingsDialog.show(this, this::recreate);
    }

    // --- Sleep timer ------------------------------------------------------------------------------

    /** Arms the sleep overlay for Prefs.sleepDeadline; a deadline from before this instance is cleared. */
    private void scheduleSleep() {
        handler.removeCallbacks(sleepRunnable);
        long deadline = Prefs.sleepDeadline(this);
        if (deadline <= 0) {
            sleepArmed = false;
            hideSleepOverlay();
            return;
        }
        long left = deadline - System.currentTimeMillis();
        if (left <= 0) {
            if (sleepArmed && resumed) {
                showSleepOverlay();
            } else {
                // Stale from a reboot or an old instance: don't blank the screen unexpectedly.
                Prefs.setSleepDeadline(this, 0);
                hideSleepOverlay();
            }
            return;
        }
        sleepArmed = true;
        hideSleepOverlay();
        handler.postDelayed(sleepRunnable, Math.min(left, Integer.MAX_VALUE));
    }

    private void onSleepDeadline() {
        if (!resumed || isFinishing()) {
            Prefs.setSleepDeadline(this, 0);
            sleepArmed = false;
            return;
        }
        showSleepOverlay();
    }

    /** An opaque black screen over everything on Home until the next key press. */
    private void showSleepOverlay() {
        if (sleepOverlay == null) {
            FrameLayout overlay = new FrameLayout(this);
            overlay.setBackgroundColor(0xFF000000);
            overlay.setClickable(true);
            overlay.setFocusable(true);
            overlay.setDefaultFocusHighlightEnabled(false);
            TextView caption = new TextView(this);
            caption.setText("Sleep timer  ·  Press any key to wake");
            caption.setTextSize(usp(18));
            // The overlay is black on every theme: light themes' dark grey would barely show on it.
            caption.setTextColor(theme.light ? Theme.blend(theme.textSecondary, 0xFFFFFFFF, 0.5f)
                    : theme.textSecondary);
            caption.setTypeface(MEDIUM);
            caption.setGravity(Gravity.CENTER);
            overlay.addView(caption, new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER));
            sleepOverlay = overlay;
        }
        if (sleepOverlay.getParent() == null) {
            root.addView(sleepOverlay, new FrameLayout.LayoutParams(MATCH, MATCH));
        }
        sleepOverlay.setVisibility(View.VISIBLE);
        sleepOverlay.bringToFront();
    }

    private void hideSleepOverlay() {
        if (sleepOverlay != null) {
            sleepOverlay.setVisibility(View.GONE);
        }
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
                {"Hold OK", "Add to My apps or edit a favourite"},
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
            case "recent":
                recentRows = rows();
                section("Recently used", recentRows, recentRows, null);
                break;
            case "favourites":
                pinnedRows = rows();
                section("My apps", pinnedRows, pinnedRows, null);
                break;
            case "apps":
                appRows = rows();
                section("All apps", appRows, appRows, null);
                break;
            default:
                break;
        }
    }

    /** A title over content (the rows, or the row scroller holding them), added to the column. */
    private void section(String title, LinearLayout rows, View content, LinearLayout.LayoutParams params) {
        LinearLayout section = new LinearLayout(this);
        section.setOrientation(LinearLayout.VERTICAL);
        section.setClipChildren(false);
        section.setClipToPadding(false);
        section.forceHasOverlappingRendering(false); // so its fade-in needs no offscreen layer
        section.addView(sectionTitle(title));
        section.addView(content, params != null ? params : new LinearLayout.LayoutParams(MATCH, WRAP));
        column.addView(section);
        sectionRows.add(rows);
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
        List<Channel> favourites = FavouriteChannels.channels(this);
        // The Live TV tile resumes the last channel tuned from TV Home; its name comes from
        // ChannelStore once Airtel has synced the list. Both are in the key so returning from a
        // tune rebuilds the row once.
        String last = AirtelTv.lastChannel(this);
        Channel resumed = ChannelStore.find(this, last);
        String resumedLabel = resumed != null && !resumed.name.isEmpty() ? resumed.name : "Ch " + last;
        String liveDetail = "Watch now  ·  Continue  " + resumedLabel;
        StringBuilder shown = new StringBuilder(liveDetail).append('|');
        for (Channel channel : favourites) {
            shown.append(channel.number).append('=').append(channel.name).append('=').append(channel.logoUrl)
                    .append(',');
        }
        if (shown.toString().equals(liveShown)) {
            return;
        }
        liveShown = shown.toString();

        List<View> tiles = new ArrayList<>();
        tiles.add(liveTile(liveDetail));
        tiles.add(favouritesTile(favourites.size()));
        tiles.add(allChannelsTile());
        for (Channel channel : favourites) {
            tiles.add(channelTile(channel));
        }
        fillRows(liveRows, tiles, tiles.size());
    }

    private TileView liveTile(String detail) {
        TileView tile = tile("live", liveColors, "Airtel Xstream", "Live TV", detail,
                () -> AirtelTv.openLiveTv(this));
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
                : count + (count == 1 ? " saved channel" : " saved channels") + "  ·  Hold OK on a card to edit";
        TileView tile = tile("favourites", favColors, "Channels", "Favourites", detail, () -> {
            dismissTips();
            ChannelBrowser.show(this, ChannelBrowser.FAVOURITES, this::reloadLive);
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
                    ChannelBrowser.show(this, this::reloadLive);
                });
        iconAndTitle(tile, R.drawable.ic_channels, "All channels");
        return tile;
    }

    /**
     * A favourite channel: its logo on a plate, or else its number large in tabular digits, with
     * the name either way. Each is tinted with a hue from its name, so channels are easy to tell
     * apart (DESIGN.md 6.5).
     */
    private TileView channelTile(Channel channel) {
        String number = channel.number;
        String title = channel.name.isEmpty() ? "Channel " + number : channel.name;
        String detail = channel.name.isEmpty() ? CHANNEL_DETAIL : "Channel " + number + "  ·  " + CHANNEL_DETAIL;
        int hue = Color.HSVToColor(new float[]{Math.floorMod(title.hashCode(), 360), 0.55f, 0.75f});
        TileView tile = tile("channel:" + number, theme.hueFill(hue), "Favourite channel", title, detail,
                () -> AirtelTv.tune(this, number));
        tile.setGlow(hue);
        tile.setOnLongClickListener(v -> {
            AppMenu.showChannel(this, number, title, this::reloadLive);
            return true;
        });
        if (showLogos && channel.logoUrl != null) {
            logoAndCaption(tile, channel);
        } else {
            numberAndName(tile, number, channel.name);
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
            int colour = artColour("logo:" + url, logo.getDrawable());
            if (colour != 0) {
                tile.setGlow(colour);
                if (tile == shelfTile) {
                    ambient(colour, motion);
                }
            }
        });
    }

    /** Without a logo: the number large at the top, the name (when known) at the bottom. */
    private void numberAndName(TileView tile, String number, String name) {
        TextView big = text(number, tsp(24), theme.text, Typeface.DEFAULT_BOLD);
        big.setFontFeatureSettings("tnum");
        TextView small;
        if (name.isEmpty()) {
            small = caps("Channel", tsp(13), theme.text); // textSecondary fell under 3:1 on some hues
        } else {
            small = text(name, tsp(14), theme.text, MEDIUM);
            small.setSingleLine(false);
            small.setMaxLines(2);
        }
        big.setIncludeFontPadding(false);
        small.setIncludeFontPadding(false);
        corner(tile, big, Gravity.TOP | Gravity.START);
        corner(tile, small, Gravity.BOTTOM | Gravity.START);
    }

    /**
     * CH+ and CH- on Home tune the favourite after or before the last channel tuned, or the first
     * or last favourite when that channel isn't one.
     */
    private void tuneFavourite(int delta) {
        List<String> favourites = FavouriteChannels.numbers(this);
        if (favourites.isEmpty()) {
            Toast.makeText(this, "No favourite channels", Toast.LENGTH_SHORT).show();
            return;
        }
        int last = favourites.indexOf(AirtelTv.lastChannel(this));
        int next = last >= 0 ? Math.floorMod(last + delta, favourites.size())
                : delta > 0 ? 0 : favourites.size() - 1;
        AirtelTv.tune(this, favourites.get(next));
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
        Channel channel = ChannelStore.find(this, channelDigits.toString());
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
        handler.postDelayed(entryTimeout, CHANNEL_ENTRY_TIMEOUT_MS);
    }

    private void tuneTypedChannel() {
        String number = channelDigits.toString();
        clearChannelEntry();
        if (!number.isEmpty()) {
            AirtelTv.tune(this, ChannelStore.normalize(number)); // "0755" -> "755"
        }
    }

    private void clearChannelEntry() {
        handler.removeCallbacks(entryTimeout);
        channelDigits.setLength(0);
        channelEntry.setVisibility(View.GONE);
    }

    // --- Apps ------------------------------------------------------------------------------------

    private void loadApps() {
        if (recentRows != null) {
            List<AppEntry> recent = appStore.recent(columns);
            String shown = names(recent) + "|" + recent.isEmpty();
            if (!shown.equals(recentShown)) {
                recentShown = shown;
                fillSection(recentRows, recent.isEmpty()
                        ? tiles(ghostTile("ghost:recent", "Recently used", "Nothing here yet",
                                "Apps you open from TV Home will show up here", this::focusFirstApp))
                        : appTiles(recent, "Recently used", "recent:"));
            }
        }
        if (pinnedRows != null) {
            List<AppEntry> pinned = appStore.pinned();
            String shown = names(pinned) + "|" + pinned.isEmpty();
            if (!shown.equals(pinnedShown)) {
                pinnedShown = shown;
                fillSection(pinnedRows, pinned.isEmpty()
                        ? tiles(ghostTile("ghost:apps", "My apps", "Pin your favourite apps",
                                "Hold OK on any app  ·  Pin to My apps", this::focusFirstApp))
                        : appTiles(pinned, "Pinned app", "pinned:"));
            }
        }
        if (appRows != null) {
            List<AppEntry> apps = appStore.load(appSort);
            int hidden = appStore.hidden().size();
            String shown = names(apps) + "|" + hidden;
            if (!shown.equals(appsShown)) {
                appsShown = shown;
                List<View> tiles = appTiles(apps, "App", "app:");
                if (hidden > 0) {
                    tiles.add(hiddenAppsTile(hidden));
                }
                fillSection(appRows, tiles);
            }
        }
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

    /**
     * A placeholder tile for an empty row: the row stays on screen, explains itself, and OK moves
     * on to the All apps row when it is shown.
     */
    private TileView ghostTile(String tag, String kind, String title, String detail, Runnable onClick) {
        TileView tile = tile(tag, surfaceColors, kind, title, detail, onClick);
        tile.setGlow(theme.textSecondary);
        TextView label = text(title, tsp(16), theme.textSecondary, MEDIUM);
        label.setGravity(Gravity.CENTER);
        label.setSingleLine(false);
        label.setMaxLines(2);
        label.setPadding(tpx(12), 0, tpx(12), 0);
        tile.addView(label, new FrameLayout.LayoutParams(MATCH, MATCH));
        return tile;
    }

    /** Moves focus from an empty-row hint to the first All apps tile, when All apps is shown. */
    private void focusFirstApp() {
        if (appRows == null || appRows.getChildCount() == 0) {
            return;
        }
        View section = (View) appRows.getParent();
        if (section == null || section.getVisibility() != View.VISIBLE) {
            return;
        }
        View first = ((ViewGroup) appRows.getChildAt(0)).getChildAt(0);
        if (first != null) {
            first.requestFocus();
        }
    }

    private TileView appTile(AppEntry app, String kind, String tagPrefix) {
        TileView tile = tile(tagPrefix + app.packageName, surfaceColors, kind, app.label, APP_DETAIL, () -> {
            if (!appStore.launch(app.packageName)) {
                Toast.makeText(this, "Can't open " + app.label, Toast.LENGTH_SHORT).show();
                loadApps(); // it may have been uninstalled
            }
        });
        tile.setOnLongClickListener(v -> {
            AppMenu.show(this, appStore, app, this::loadApps);
            return true;
        });
        Drawable banner = app.banner();
        Bitmap bannerBitmap = bannerShaped(banner) ? bitmapOf(banner) : null;
        int colour = artColour(app.packageName, bannerBitmap != null ? banner : app.icon());
        tile.setGlow(colour != 0 ? colour : theme.accent);
        if (bannerBitmap != null) {
            // Within 3% of 16:9 a banner is stretched over the whole tile, so the tile's own fill
            // would only be overdrawn. Others are fitted, not cropped: some (F-Droid) lost their edges.
            boolean fills = Math.abs(bannerBitmap.getWidth() * 9f / (16f * bannerBitmap.getHeight()) - 1) <= 0.03f;
            if (fills) {
                tile.setBackground(null);
            }
            tile.setBanner(bannerBitmap, fills);
            if (showLabels) {
                bannerLabel(tile, app.label);
            }
        } else {
            iconAndLabel(tile, app.icon(), app.label);
        }
        return tile;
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

    /** The art's own colour, worked out once per key; 0 when the art is too grey to have one. */
    private static int artColour(String key, Drawable art) {
        Integer colour = ART_COLOURS.get(key);
        if (colour == null) {
            colour = art != null ? GlowView.colourOf(art) : 0;
            ART_COLOURS.put(key, colour);
        }
        return colour;
    }

    private TileView hiddenAppsTile(int count) {
        TileView tile = tile("hidden", surfaceColors, "TV Home", "Hidden apps",
                count + (count == 1 ? " app is" : " apps are") + " hidden  ·  Press OK to show one again",
                () -> AppMenu.showHiddenApps(this, appStore, this::loadApps));
        iconAndLabel(tile, tinted(R.drawable.ic_hidden), "Hidden apps");
        return tile;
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
            AppMenu.showQuickSettings(this, this::recreate);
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
        TextView hint = text("OK to tune  ·  Back to cancel", 14, theme.textSecondary, Typeface.DEFAULT);
        hint.setPadding(0, px(4), 0, 0);
        card.addView(channelNumber);
        LinearLayout.LayoutParams logoParams = new LinearLayout.LayoutParams(MATCH, px(44));
        logoParams.setMargins(0, px(2), 0, px(4));
        card.addView(channelLogo, logoParams);
        card.addView(channelName);
        card.addView(hint);
        for (TextView line : new TextView[]{channelNumber, channelName, hint}) {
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
        ((View) rows.getParent()).setVisibility(tiles.isEmpty() ? View.GONE : View.VISIBLE);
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
        return Math.max(sp * textScale, Math.min(sp, 12) * Math.max(1f, uiScale));
    }

    /** Tile inset or icon size: dp scaled to the tile, in pixels. */
    private int tpx(int dps) {
        return Math.round(dps * dp * tileScale);
    }
}
