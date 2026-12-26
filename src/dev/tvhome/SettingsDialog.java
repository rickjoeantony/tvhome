package dev.tvhome;

import android.app.Activity;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Environment;
import android.provider.Settings;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * TV Home's settings, a full-screen page in the same visual language as Home and the channel
 * browser: a small accent kicker, a title and hint, and cards on the chosen background. Driven by
 * the D-pad alone: UP/DOWN move, OK opens a page or steps a value, LEFT/RIGHT step a value
 * ("‹ Normal ›"), and BACK goes up a page or closes.
 *
 * Every change is saved immediately and the page redraws in the new theme, so Appearance's live
 * preview, the theme grid and the background update as you move, with no stale old-theme Home
 * showing behind a side panel. onChanged runs once when settings close, so Home rebuilds in the
 * new look without losing the dialog.
 */
final class SettingsDialog {

    private static final int SIDE_DP = 48;
    private static final int TOP_DP = 24;
    private static final int BOTTOM_DP = 20;
    private static final int ROW_HEIGHT_DP = 56;
    private static final int TALL_ROW_DP = 68;
    private static final int PREVIEW_ROW_DP = 82;
    private static final int THEME_CELL_DP = 136;
    private static final int ACCENT_CELL_DP = 86;
    private static final String BACKUP_NAME = "tvhome-settings.json";

    /** Each reads at 5.7:1 or more on Midnight; Theme.current darkens them on the light themes. */
    private static final int[] ACCENTS = {0xFF4F8CFF, 0xFF22D3EE, 0xFF2DD4BF, 0xFF4ADE80, 0xFFA3E635,
            0xFFFACC15, 0xFFFB923C, 0xFFF87171, 0xFFF472B6, 0xFFE879F9, 0xFFA78BFA, 0xFFFFFFFF};
    private static final String[] ACCENT_NAMES = {"Blue", "Cyan", "Teal", "Green", "Lime", "Yellow",
            "Orange", "Red", "Pink", "Magenta", "Violet", "White"};
    private static final int[] RADII = {-1, 0, 8, 12, 16, 24};
    private static final int[] DIMS = {0, 20, 40, 60, 80};
    private static final String[] BLUR_NAMES = {"Off", "Soft", "Strong"};
    private static final float[] UI_SCALES = {0.9f, 1f, 1.1f};
    private static final String[] UI_SCALE_NAMES = {"Compact", "Normal", "Large"};
    private static final float[] ZOOMS = {1f, 1.05f, 1.10f, 1.15f};
    private static final String[] ZOOM_NAMES = {"Off", "Subtle", "Normal", "Big"};
    private static final int[] GLOWS = {0, 30, 60, 100};
    private static final String[] GLOW_NAMES = {"Off", "Low", "Medium", "High"};
    private static final String[] CLOCK_STYLES = {"large", "compact", "hidden"};
    private static final String[] CLOCK_STYLE_NAMES = {"Large", "Compact", "Hidden"};
    private static final String[] APP_SORTS = {"az", "recent", "most"};
    private static final String[] APP_SORT_NAMES = {"A–Z", "Recent", "Most used"};
    private static final int[] SLEEP_MINS = {0, 15, 30, 45, 60, 90};
    private static final String[] SLEEP_NAMES = {"Off", "15 min", "30 min", "45 min", "60 min", "90 min"};

    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private static final Typeface BOLD = Typeface.create("sans-serif", Typeface.BOLD);

    private final Activity activity;
    private final Runnable onChanged;
    private final Dialog dialog;
    private final FrameLayout pageHost;
    private final float dp;
    private Theme theme;
    /** Leaves the page on screen; null on the main list, where BACK closes settings. */
    private Runnable back;
    /** Draws the page on screen again after a change. */
    private Runnable redraw;
    private String pageTitle;
    /** Per page title, the row index to focus when that page is drawn again. */
    private final Map<String, Integer> focusByPage = new HashMap<>();
    /** The last export, import or reset, shown on the Backup page. */
    private String backupStatus;
    private boolean changed;

    private static SettingsDialog openSettings;

    static void show(Activity activity, Runnable onChanged) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        new SettingsDialog(activity, onChanged).open();
    }

    /** Closes settings if they are showing (the Home key calls this). */
    static void dismissOpen() {
        SettingsDialog panel = openSettings;
        if (panel != null) {
            panel.dialog.dismiss();
        }
    }

    private SettingsDialog(Activity activity, Runnable onChanged) {
        this.activity = activity;
        this.onChanged = onChanged;
        dp = activity.getResources().getDisplayMetrics().density;
        theme = Theme.current(activity);

        FrameLayout root = new FrameLayout(activity);
        pageHost = new FrameLayout(activity);
        FrameLayout.LayoutParams hostParams = new FrameLayout.LayoutParams(MATCH, MATCH);
        hostParams.setMargins(px(SIDE_DP), px(TOP_DP), px(SIDE_DP), px(BOTTOM_DP));
        root.addView(pageHost, hostParams);

        dialog = new Dialog(activity, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen);
        dialog.setContentView(root);
        Window window = dialog.getWindow();
        window.setBackgroundDrawable(Wallpaper.background(activity, theme));
        window.setWindowAnimations(0); // the page fades in itself, unless motion is reduced
        dialog.setOnKeyListener((d, keyCode, event) -> {
            if (keyCode != KeyEvent.KEYCODE_BACK || back == null) {
                return false;
            }
            if (event.getAction() == KeyEvent.ACTION_UP) {
                back.run();
            }
            return true;
        });
        dialog.setOnDismissListener(d -> {
            if (openSettings == this) {
                openSettings = null;
            }
            if (changed && !activity.isDestroyed()) {
                onChanged.run();
            }
        });
        openSettings = this;
    }

    private void open() {
        dialog.show();
        showMain();
        if (!Prefs.reducedMotion(activity)) {
            pageHost.setAlpha(0f);
            pageHost.setTranslationY(px(12));
            pageHost.animate().alpha(1f).translationY(0).setDuration(200)
                    .setInterpolator(new DecelerateInterpolator()).start();
        }
    }

    // --- Pages -----------------------------------------------------------------------------------

    private void showMain() {
        LinearLayout rows = page("Settings", this::showMain, null);
        groupLabel(rows, "Look & feel");
        link(rows, "Appearance", "Theme, accent, wallpaper and panels", theme.name, this::showAppearance);
        groupLabel(rows, "Home");
        link(rows, "Home layout", "Rows, tiles and clock", "", this::showLayout);
        link(rows, "Motion", "Focus zoom, glow and animation", "", this::showMotion);
        groupLabel(rows, "System");
        link(rows, "Sleep timer", "Turn the picture off after a while", sleepValue(), this::showSleep);
        link(rows, "Apps", "Hidden apps and app options", "", this::showApps);
        groupLabel(rows, "Data");
        link(rows, "Backup", "Export, import or reset settings", "", this::showBackup);
        link(rows, "About", "Version, accessibility and tips", "", this::showAbout);
        focus(rows, null);
    }

    private void showAppearance() {
        LinearLayout rows = page("Appearance", this::showAppearance, this::showMain);
        int columns = Math.max(3, Math.min(Prefs.columns(activity), 7));
        int inner = activity.getResources().getDisplayMetrics().widthPixels - 2 * px(SIDE_DP) - 2 * px(6)
                - 2 * px(14);
        int gap = px(10);
        int tileWidth = (inner - (columns - 1) * gap) / columns;
        int tileHeight = Math.round(tileWidth * 9 / 16f);
        LinearLayout.LayoutParams previewParams = new LinearLayout.LayoutParams(MATCH,
                2 * px(14) + px(64) + px(8) + tileHeight);
        previewParams.bottomMargin = px(8);
        rows.addView(previewCard(columns, tileWidth, tileHeight), previewParams);

        groupLabel(rows, "Theme");
        link(rows, "Theme", null, theme.name, this::showThemes);
        int accent = Prefs.accentOverride(activity);
        row(rows, dot(accent == 0 ? Theme.find(theme.id).accent : accent, 12), "Accent colour", null,
                valueWithChevron(accentName(accent)), this::showAccents);

        groupLabel(rows, "Background");
        link(rows, "Wallpaper", Prefs.wallpaperEnabled(activity) ? null : "Wallpaper is off",
                Wallpaper.name(Prefs.wallpaper(activity)), this::showWallpapers);
        toggleRow(rows, "Enable wallpaper", "Show the chosen wallpaper behind Home and menus",
                Prefs.wallpaperEnabled(activity), on -> Prefs.setWallpaperEnabled(activity, on));
        String[] dims = new String[DIMS.length];
        for (int i = 0; i < DIMS.length; i++) {
            dims[i] = DIMS[i] == 0 ? "Off" : DIMS[i] + " %";
        }
        choiceRow(rows, "Wallpaper dim", dims, nearest(DIMS, Prefs.wallpaperDim(activity)), i -> {
            Prefs.setWallpaperDim(activity, DIMS[i]);
            saved();
        });
        choiceRow(rows, "Background blur", BLUR_NAMES, Prefs.backgroundBlur(activity), i -> {
            Prefs.setBackgroundBlur(activity, i);
            saved();
        });
        toggleRow(rows, "Translucent panels", "Let the background show through cards and rows",
                Prefs.translucentPanels(activity), on -> Prefs.setTranslucentPanels(activity, on));

        groupLabel(rows, "Shape & scale");
        String[] radii = new String[RADII.length];
        for (int i = 0; i < RADII.length; i++) {
            radii[i] = RADII[i] < 0 ? "Theme (" + Theme.find(theme.id).cornerRadiusDp + ")" : RADII[i] + " dp";
        }
        choiceRow(rows, "Corner radius", radii, nearest(RADII, Prefs.cornerRadiusOverride(activity)), i -> {
            Prefs.setCornerRadiusOverride(activity, RADII[i]);
            saved();
        });
        choiceRow(rows, "UI scale", UI_SCALE_NAMES, nearest(UI_SCALES, Prefs.uiScale(activity)), i -> {
            Prefs.setUiScale(activity, UI_SCALES[i]);
            saved();
        });
        focus(rows, null);
    }

    private void showThemes() {
        LinearLayout rows = page("Theme", this::showThemes, this::showAppearance);
        List<View> cells = new ArrayList<>();
        View current = null;
        for (Theme option : Theme.all()) {
            View cell = themeCell(option);
            cells.add(cell);
            if (option.id.equals(theme.id)) {
                current = cell;
            }
        }
        addGrid(rows, cells, 2, THEME_CELL_DP, 12, 6, 12);
        focus(rows, current);
    }

    private void showAccents() {
        LinearLayout rows = page("Accent colour", this::showAccents, this::showAppearance);
        int accent = Prefs.accentOverride(activity);
        List<View> cells = new ArrayList<>();
        View current = null;
        View themeDefault = accentCell("Theme default", Theme.find(theme.id).accent, accent == 0, 0);
        cells.add(themeDefault);
        if (accent == 0) {
            current = themeDefault;
        }
        for (int i = 0; i < ACCENTS.length; i++) {
            View cell = accentCell(ACCENT_NAMES[i], ACCENTS[i], accent == ACCENTS[i], ACCENTS[i]);
            cells.add(cell);
            if (accent == ACCENTS[i]) {
                current = cell;
            }
        }
        addGrid(rows, cells, 4, ACCENT_CELL_DP, 10, 4, 6);
        focus(rows, current);
    }

    private void showWallpapers() {
        LinearLayout rows = page("Wallpaper", this::showWallpapers, this::showAppearance);
        toggleRow(rows, "Enable wallpaper", "Use the picked background behind Home and menus",
                Prefs.wallpaperEnabled(activity), on -> Prefs.setWallpaperEnabled(activity, on));
        String chosen = Prefs.wallpaper(activity);
        File image = Wallpaper.customImage(activity);
        View current = null;
        for (String id : Wallpaper.IDS) {
            boolean custom = Wallpaper.CUSTOM.equals(id);
            Bitmap picture = Wallpaper.optionPreview(activity, theme, id, px(112), px(63));
            View preview = thumb(picture, 8);
            // Preview has no LayoutParams yet, which row() reads as "this is a wide preview row".
            String detail = !custom ? null : image != null ? image.getName() : "No picture found";
            TextView tick = text(id.equals(chosen) ? "✓" : "", 20, theme.accent);
            tick.setTypeface(BOLD);
            View row = row(rows, preview, Wallpaper.name(id), detail, tick, () -> {
                if (custom && Wallpaper.customImage(activity) == null) {
                    Toast.makeText(activity, "Put a picture at " + shown(Wallpaper.customImagePlaces(activity).get(0))
                            + " first", Toast.LENGTH_LONG).show();
                    return;
                }
                if (custom && Prefs.wallpaperDim(activity) == 0) {
                    Prefs.setWallpaperDim(activity, 40); // keeps text readable over a photo
                }
                // Picking the custom image again reloads it after a new one is pushed.
                Prefs.setWallpaper(activity, id);
                Prefs.setWallpaperEnabled(activity, true);
                saved();
            });
            if (id.equals(chosen)) {
                current = row;
            }
        }
        if (!Prefs.wallpaperEnabled(activity)) {
            rows.addView(line("Wallpaper is switched off in Appearance; pick one here to turn it back on.",
                    14, theme.accent));
        }
        rows.addView(line("Custom image: a JPG, PNG or WebP at", 14, theme.textSecondary));
        rows.addView(line(shown(Wallpaper.customImagePlaces(activity).get(0)), 14, theme.text));
        rows.addView(line("Pick it again after replacing the file.", 14, theme.textSecondary));
        focus(rows, current);
    }

    private void showLayout() {
        LinearLayout rows = page("Home layout", this::showLayout, this::showMain);
        link(rows, "Sections", null, Prefs.sections(activity).size() + " of " + Prefs.SECTION_IDS.size(),
                this::showSections);
        String[] columns = new String[Prefs.MAX_COLUMNS - Prefs.MIN_COLUMNS + 1];
        for (int i = 0; i < columns.length; i++) {
            columns[i] = String.valueOf(Prefs.MIN_COLUMNS + i);
        }
        choiceRow(rows, "Tiles per row", columns, Prefs.columns(activity) - Prefs.MIN_COLUMNS, i -> {
            Prefs.setColumns(activity, Prefs.MIN_COLUMNS + i);
            saved();
        });
        choiceRow(rows, "App order", APP_SORT_NAMES, indexOf(APP_SORTS, Prefs.appSort(activity)), i -> {
            Prefs.setAppSort(activity, APP_SORTS[i]);
            saved();
        });
        toggleRow(rows, "App names on banners", Prefs.showAppLabels(activity),
                on -> Prefs.setShowAppLabels(activity, on));
        toggleRow(rows, "Channel logos", Prefs.showChannelLogos(activity),
                on -> Prefs.setShowChannelLogos(activity, on));
        choiceRow(rows, "Clock", CLOCK_STYLE_NAMES, indexOf(CLOCK_STYLES, Prefs.clockStyle(activity)), i -> {
            Prefs.setClockStyle(activity, CLOCK_STYLES[i]);
            saved();
        });
        toggleRow(rows, "24-hour clock", Prefs.clock24h(activity), on -> Prefs.setClock24h(activity, on));
        toggleRow(rows, "Network status", Prefs.showNetwork(activity), on -> Prefs.setShowNetwork(activity, on));
        focus(rows, null);
    }

    private void showSections() {
        showSections(null, 0);
    }

    /** focusId and focusPart: after a move, the section and button to focus (-1 up, 1 down). */
    private void showSections(String focusId, int focusPart) {
        LinearLayout rows = page("Sections", this::showSections, this::showLayout);
        rows.addView(line("OK shows or hides a row. ↑ and ↓ move it.", 14, theme.textSecondary));
        List<String> order = Prefs.sectionOrder(activity);
        View target = null;
        for (int i = 0; i < order.size(); i++) {
            String id = order.get(i);
            boolean shown = Prefs.sectionShown(activity, id);
            LinearLayout line = new LinearLayout(activity);
            line.setGravity(Gravity.CENTER_VERTICAL);
            line.setClipChildren(false);
            LinearLayout row = buildRow(null, sectionName(id), null, toggle(shown), () -> {
                if (shown && Prefs.sections(activity).size() == 1) {
                    Toast.makeText(activity, "Home needs at least one row", Toast.LENGTH_SHORT).show();
                    return;
                }
                Prefs.setSectionShown(activity, id, !shown);
                saved();
            });
            row.setLayoutParams(new LinearLayout.LayoutParams(0, MATCH, 1));
            rememberFocus(row, rows.getChildCount());
            line.addView(row);
            View up = moveButton(line, "↑", i > 0, () -> moveSection(id, -1));
            View down = moveButton(line, "↓", i < order.size() - 1, () -> moveSection(id, 1));
            if (id.equals(focusId)) {
                View button = focusPart < 0 ? up : down;
                target = button.getVisibility() == View.VISIBLE ? button : row;
            }
            rows.addView(line, rowParams(ROW_HEIGHT_DP));
        }
        focus(rows, target);
    }

    private void moveSection(String id, int delta) {
        List<String> order = Prefs.sectionOrder(activity);
        int from = order.indexOf(id);
        Collections.swap(order, from, from + delta);
        Prefs.setSectionOrder(activity, order);
        changed = true;
        showSections(id, delta);
    }

    private void showMotion() {
        LinearLayout rows = page("Motion", this::showMotion, this::showMain);
        choiceRow(rows, "Focus zoom", ZOOM_NAMES, nearest(ZOOMS, Prefs.focusScale(activity)), i -> {
            Prefs.setFocusScale(activity, ZOOMS[i]);
            saved();
        });
        choiceRow(rows, "Glow", GLOW_NAMES, nearest(GLOWS, Prefs.glowStrength(activity)), i -> {
            Prefs.setGlowStrength(activity, GLOWS[i]);
            saved();
        });
        toggleRow(rows, "Reduced motion", Prefs.reducedMotion(activity),
                on -> Prefs.setReducedMotion(activity, on));
        rows.addView(line("Reduced motion turns off the zoom, slide-ins and fades.", 14, theme.textSecondary));
        focus(rows, null);
    }

    private void showApps() {
        LinearLayout rows = page("Apps", this::showApps, this::showMain);
        // Home redraws when settings close, not under the page.
        link(rows, "Hidden apps…", null, "",
                () -> AppMenu.showHiddenApps(activity, new AppStore(activity), () -> changed = true));
        rows.addView(line("Hold OK on an app tile to pin it to My apps, move, hide or uninstall it.",
                14, theme.textSecondary));
        focus(rows, null);
    }

    /** "Off", or how many minutes the sleep timer has left (rounded up). */
    private String sleepValue() {
        long left = Prefs.sleepDeadline(activity) - System.currentTimeMillis();
        return left <= 0 ? "Off" : Math.max(1, (left + 59999) / 60000) + " min left";
    }

    private void showSleep() {
        LinearLayout rows = page("Sleep timer", this::showSleep, this::showMain);
        rows.addView(line("When the time is up, Home goes black. Any remote key turns the picture back on.",
                14, theme.textSecondary));
        long left = Prefs.sleepDeadline(activity) - System.currentTimeMillis();
        int selected = 0;
        if (left > 0) {
            selected = nearest(SLEEP_MINS, (int) Math.round(left / 60000.0));
            if (selected == 0) {
                selected = 1; // a running timer is never shown as Off
            }
        }
        choiceRow(rows, "Timer", SLEEP_NAMES, selected, i -> {
            Prefs.setSleepDeadline(activity, i == 0 ? 0
                    : System.currentTimeMillis() + SLEEP_MINS[i] * 60000L);
            saved();
        });
        if (left > 0) {
            rows.addView(line("Ends in " + Math.max(1, (left + 59999) / 60000) + " min", 16, theme.accent));
        }
        focus(rows, null);
    }

    private void showBackup() {
        LinearLayout rows = page("Backup", this::showBackup, this::showMain);
        File file = backupFile();
        row(rows, null, "Export settings", "Theme, layout, background, favourites, hidden apps", null,
                this::exportSettings);
        row(rows, null, "Import settings", file != null && file.isFile() ? "From the saved file" : "No file yet",
                null, this::importSettings);
        row(rows, null, "Reset to defaults", "Favourites and hidden apps stay", null, this::showReset);
        if (backupStatus != null) {
            rows.addView(line(backupStatus, 16, theme.accent));
        }
        if (file != null) {
            rows.addView(line("File:", 14, theme.textSecondary));
            rows.addView(line(shown(file), 14, theme.text));
        }
        focus(rows, null);
    }

    private void showReset() {
        LinearLayout rows = page("Reset settings", this::showReset, this::showBackup);
        rows.addView(line("Put theme, wallpaper, layout, motion and background style back to the defaults? "
                + "Favourites, hidden apps and channels are kept.", 16, theme.textSecondary));
        View cancel = row(rows, null, "Cancel", null, null, this::showBackup);
        row(rows, null, "Reset", null, null, () -> {
            Prefs.reset(activity);
            backupStatus = "Settings reset";
            changed = true;
            theme = Theme.current(activity);
            showWallpaper();
            showBackup();
        });
        focus(rows, cancel); // the safe choice
    }

    private void showAbout() {
        LinearLayout rows = page("About", this::showAbout, this::showMain);
        rows.addView(line("TV Home " + versionName(), 20, theme.text));
        rows.addView(line("Home button via accessibility service", 16, theme.textSecondary));
        rows.addView(line("Turn on “" + activity.getString(R.string.home_key_service_label)
                + "” in Accessibility so the remote's Home key opens TV Home.", 16, theme.textSecondary));
        View settings = row(rows, null, "Accessibility settings", null, valueWithChevron(""), () ->
                start(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        row(rows, null, "Show tips again", "Show the first-run tips on Home", valueWithChevron(""), () -> {
            Prefs.setTipsSeen(activity, false);
            changed = true;
            dialog.dismiss();
        });
        focus(rows, settings);
    }

    /**
     * Clears the page host for a page and draws the shared header; returns the list to fill with
     * rows. self draws the page again after a change; parent is where BACK goes, null to close.
     */
    private LinearLayout page(String title, Runnable self, Runnable parent) {
        pageTitle = title;
        redraw = self;
        back = parent;
        pageHost.removeAllViews();

        LinearLayout column = new LinearLayout(activity);
        column.setOrientation(LinearLayout.VERTICAL);
        column.addView(header(title));

        ScrollView scroll = new ScrollView(activity);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setVerticalFadingEdgeEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setClipToPadding(false);
        scroll.setPadding(px(6), 0, px(6), 0); // room for focused row rings
        LinearLayout rows = new LinearLayout(activity);
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setClipChildren(false);
        rows.setPadding(0, 0, 0, px(24));
        scroll.addView(rows, new ScrollView.LayoutParams(MATCH, WRAP));
        column.addView(scroll, new LinearLayout.LayoutParams(MATCH, 0, 1));
        pageHost.addView(column, new FrameLayout.LayoutParams(MATCH, MATCH));
        return rows;
    }

    private View header(String title) {
        LinearLayout header = new LinearLayout(activity);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout titles = new LinearLayout(activity);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.addView(caps("Settings", 11, theme.accent));
        TextView heading = text(title, 28, theme.text, MEDIUM);
        heading.setSingleLine(true);
        heading.setEllipsize(TextUtils.TruncateAt.END);
        titles.addView(heading);
        TextView hint = text(hintFor(title), 14, theme.textSecondary);
        hint.setSingleLine(true);
        hint.setEllipsize(TextUtils.TruncateAt.END);
        titles.addView(hint);
        header.addView(titles, new LinearLayout.LayoutParams(0, WRAP, 1));

        LinearLayout pill = new LinearLayout(activity);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setPadding(px(12), px(7), px(14), px(7));
        GradientDrawable pillBackground = rounded(theme.surface, 20);
        pillBackground.setStroke(px(1), theme.outline);
        pill.setBackground(pillBackground);
        LinearLayout.LayoutParams dotParams = new LinearLayout.LayoutParams(px(8), px(8));
        dotParams.rightMargin = px(8);
        View dot = new View(activity);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(theme.accent);
        dot.setBackground(circle);
        pill.addView(dot, dotParams);
        pill.addView(text(theme.name, 13, theme.text, MEDIUM));
        header.addView(pill);

        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH, WRAP);
        params.bottomMargin = px(12);
        header.setLayoutParams(params);
        return header;
    }

    private static String hintFor(String title) {
        switch (title) {
            case "Settings": return "Customise TV Home";
            case "Appearance": return "Theme, accent, wallpaper and panel style";
            case "Theme": return "Pick a palette for every screen";
            case "Accent colour": return "Choose the highlight colour";
            case "Wallpaper": return "Choose a background for Home and menus";
            case "Home layout": return "Rows, tiles and clock";
            case "Sections": return "Show, hide and reorder Home rows";
            case "Motion": return "Focus zoom, glow and animation";
            case "Apps": return "Hidden apps and app options";
            case "Sleep timer": return "Turn the picture off after a while";
            case "Backup": return "Export, import or reset settings";
            case "Reset settings": return "Put theme, layout and motion back to defaults";
            case "About": return "Version, accessibility and tips";
            default: return "";
        }
    }

    /** Focuses preferred, else the row focused when this page was last drawn, else the first. */
    private void focus(LinearLayout rows, View preferred) {
        if (preferred != null && preferred.requestFocus()) {
            return;
        }
        Integer index = focusByPage.get(pageTitle);
        if (index != null && index < rows.getChildCount()) {
            View remembered = firstFocusable(rows.getChildAt(index));
            if (remembered != null && remembered.requestFocus()) {
                return;
            }
        }
        View first = firstFocusable(rows);
        if (first != null) {
            first.requestFocus();
        } else {
            rows.requestFocus();
        }
    }

    private static View firstFocusable(View view) {
        if (view == null || view.getVisibility() != View.VISIBLE) {
            return null;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = firstFocusable(group.getChildAt(i));
                if (found != null) {
                    return found;
                }
            }
        }
        return view.isFocusable() ? view : null;
    }

    private void rememberFocus(View row, int index) {
        String title = pageTitle;
        row.setOnFocusChangeListener((v, hasFocus) -> {
            if (hasFocus) {
                focusByPage.put(title, index);
            }
        });
    }

    /** After a change is saved: tells Home on close, picks up theme overrides and redraws the page. */
    private void saved() {
        changed = true;
        theme = Theme.current(activity);
        showWallpaper();
        redraw.run();
    }

    /** Puts the new wallpaper (and theme, blur, transparency) behind this page and Home right now. */
    private void showWallpaper() {
        dialog.getWindow().setBackgroundDrawable(Wallpaper.background(activity, theme));
        activity.getWindow().setBackgroundDrawable(Wallpaper.background(activity, theme));
    }

    // --- Rows ------------------------------------------------------------------------------------

    /** A row that opens a page: label, optional detail below it, and the current value with "›". */
    private View link(LinearLayout rows, String label, String detail, String current, Runnable open) {
        return row(rows, null, label, detail, valueWithChevron(current), open);
    }

    private void groupLabel(LinearLayout rows, String label) {
        TextView view = caps(label, 11, theme.textSecondary);
        view.setPadding(px(8), px(12), px(8), px(6));
        rows.addView(view, new LinearLayout.LayoutParams(MATCH, WRAP));
    }

    /**
     * A focusable card row. leading (a dot, or a wallpaper preview with no LayoutParams), detail
     * and value may be null. A detail line or preview makes the row taller.
     */
    private View row(LinearLayout rows, View leading, String label, String detail, View value, Runnable onClick) {
        // Read this before buildRow() attaches the leading view, which gives it LayoutParams.
        boolean preview = leading != null && leading.getLayoutParams() == null;
        LinearLayout row = buildRow(leading, label, detail, value, onClick);
        int height = preview ? PREVIEW_ROW_DP : detail != null ? TALL_ROW_DP : ROW_HEIGHT_DP;
        rememberFocus(row, rows.getChildCount());
        rows.addView(row, rowParams(height));
        return row;
    }

    /** Builds a row without adding it anywhere, so a section row can sit beside its ↑/↓ buttons. */
    private LinearLayout buildRow(View leading, String label, String detail, View value, Runnable onClick) {
        boolean preview = leading != null && leading.getLayoutParams() == null;
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(px(preview ? 10 : 20), 0, px(14), 0);
        row.setFocusable(true);
        row.setClickable(true);
        row.setDefaultFocusHighlightEnabled(false);
        row.setBackground(rowBackground());
        row.setOnClickListener(v -> onClick.run());
        if (leading != null) {
            LinearLayout.LayoutParams params = preview
                    ? new LinearLayout.LayoutParams(px(112), px(63))
                    : new LinearLayout.LayoutParams(leading.getLayoutParams());
            params.rightMargin = px(14);
            row.addView(leading, params);
        }
        TextView name = text(label, 17, theme.text, MEDIUM);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        if (detail == null) {
            row.addView(name, new LinearLayout.LayoutParams(0, WRAP, 1));
        } else {
            LinearLayout labels = new LinearLayout(activity);
            labels.setOrientation(LinearLayout.VERTICAL);
            labels.addView(name);
            TextView sub = text(detail, 13, theme.textSecondary);
            sub.setSingleLine(true);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            labels.addView(sub);
            row.addView(labels, new LinearLayout.LayoutParams(0, WRAP, 1));
        }
        if (value != null) {
            LinearLayout.LayoutParams params = value.getLayoutParams() instanceof LinearLayout.LayoutParams
                    ? (LinearLayout.LayoutParams) value.getLayoutParams()
                    : new LinearLayout.LayoutParams(WRAP, WRAP);
            params.leftMargin = px(12);
            row.addView(value, params);
        }
        return row;
    }

    private void toggleRow(LinearLayout rows, String label, boolean on, Consumer<Boolean> save) {
        toggleRow(rows, label, null, on, save);
    }

    private void toggleRow(LinearLayout rows, String label, String detail, boolean on, Consumer<Boolean> save) {
        row(rows, null, label, detail, toggle(on), () -> {
            save.accept(!on);
            saved();
        });
    }

    /** A small ↑/↓ button beside a section row; hidden when the row can't move further. */
    private View moveButton(LinearLayout parent, String glyph, boolean enabled, Runnable onClick) {
        TextView button = text(glyph, 20, theme.textSecondary, MEDIUM);
        button.setGravity(Gravity.CENTER);
        button.setFocusable(true);
        button.setClickable(true);
        button.setDefaultFocusHighlightEnabled(false);
        button.setBackground(focusBackground());
        button.setContentDescription(glyph.equals("↑") ? "Move up" : "Move down");
        button.setOnClickListener(v -> onClick.run());
        button.setVisibility(enabled ? View.VISIBLE : View.INVISIBLE);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(px(44), px(48));
        params.leftMargin = px(6);
        parent.addView(button, params);
        return button;
    }

    /** One of names, shown "‹ Normal ›": LEFT/RIGHT step, OK steps forward and wraps. */
    private void choiceRow(LinearLayout rows, String label, String[] names, int index, IntConsumer choose) {
        LinearLayout value = new LinearLayout(activity);
        value.setGravity(Gravity.CENTER_VERTICAL);
        value.addView(arrow("‹", index > 0), new LinearLayout.LayoutParams(px(24), WRAP));
        TextView current = text(names[index], 15, theme.text, MEDIUM);
        current.setGravity(Gravity.CENTER);
        current.setSingleLine(true);
        current.setEllipsize(TextUtils.TruncateAt.END);
        current.setMinWidth(px(104));
        value.addView(current, new LinearLayout.LayoutParams(WRAP, WRAP));
        value.addView(arrow("›", index < names.length - 1), new LinearLayout.LayoutParams(px(24), WRAP));
        View row = row(rows, null, label, null, value, () -> choose.accept((index + 1) % names.length));
        row.setOnKeyListener((v, keyCode, event) -> {
            int step = keyCode == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : 0;
            if (step == 0) {
                return false;
            }
            int next = index + step;
            if (event.getAction() == KeyEvent.ACTION_DOWN && next >= 0 && next < names.length) {
                choose.accept(next);
            }
            return true;
        });
    }

    // --- Cards: Appearance preview, theme grid, accent grid --------------------------------------

    /** A live miniature of Home's top shelf in the current theme, accent, wallpaper, blur and dim. */
    private View previewCard(int columns, int tileWidth, int tileHeight) {
        FrameLayout card = new FrameLayout(activity);
        int radius = Math.min(theme.cornerRadiusDp, 24);
        GradientDrawable base = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{theme.backgroundTop, theme.backgroundBottom});
        base.setDither(true);
        base.setCornerRadius(px(radius));
        card.setBackground(base);
        card.setClipToOutline(true);

        if (Prefs.wallpaperEnabled(activity)) {
            Bitmap wallpaper = Wallpaper.preview(activity, theme, Prefs.wallpaper(activity),
                    Prefs.wallpaperDim(activity), px(640), px(360));
            if (wallpaper != null) {
                // Show the top of the full 16:9 wallpaper, as Home does, not a squashed centre strip.
                View band = new View(activity) {
                    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
                    private final RectF dest = new RectF();

                    @Override
                    protected void onDraw(Canvas canvas) {
                        float scale = getWidth() / (float) wallpaper.getWidth();
                        dest.set(0, 0, getWidth(), wallpaper.getHeight() * scale);
                        canvas.drawBitmap(wallpaper, null, dest, paint);
                    }
                };
                card.addView(band, new FrameLayout.LayoutParams(MATCH, MATCH));
            }
        }

        // Border as a foreground so the wallpaper cannot hide it.
        GradientDrawable border = rounded(0x00000000, radius);
        border.setStroke(px(1), Theme.blend(theme.surface, theme.text, 0.22f));
        card.setForeground(border);
        card.setForegroundGravity(Gravity.FILL);

        LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(px(14), px(12), px(14), px(12));

        LinearLayout header = new LinearLayout(activity);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout titles = new LinearLayout(activity);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.addView(caps("Airtel Xstream", 10, theme.accent));
        titles.addView(text("Live TV", 24, theme.text, MEDIUM));
        String last = AirtelTv.lastChannel(activity);
        Channel resumed = ChannelStore.find(activity, last);
        String resumedLabel = resumed != null && !resumed.name.isEmpty() ? resumed.name : "Ch " + last;
        TextView detail = text("Watch now  ·  Continue  " + resumedLabel, 13, theme.textSecondary);
        detail.setSingleLine(true);
        detail.setEllipsize(TextUtils.TruncateAt.END);
        titles.addView(detail);
        header.addView(titles, new LinearLayout.LayoutParams(0, WRAP, 1));

        LinearLayout clock = new LinearLayout(activity);
        clock.setOrientation(LinearLayout.VERTICAL);
        clock.setGravity(Gravity.END);
        java.util.Date now = new java.util.Date();
        TextView time = text(new java.text.SimpleDateFormat("h:mm a", java.util.Locale.getDefault()).format(now),
                22, theme.text);
        time.setGravity(Gravity.END);
        clock.addView(time, new LinearLayout.LayoutParams(WRAP, WRAP));
        TextView date = text(new java.text.SimpleDateFormat("EEE d MMM", java.util.Locale.getDefault()).format(now),
                12, theme.textSecondary);
        date.setGravity(Gravity.END);
        clock.addView(date, new LinearLayout.LayoutParams(WRAP, WRAP));
        LinearLayout.LayoutParams clockParams = new LinearLayout.LayoutParams(WRAP, WRAP);
        clockParams.leftMargin = px(12);
        header.addView(clock, clockParams);
        content.addView(header, new LinearLayout.LayoutParams(MATCH, WRAP));

        List<Channel> favourites = FavouriteChannels.channels(activity);
        LinearLayout tiles = new LinearLayout(activity);
        tiles.setClipChildren(false);
        tiles.setClipToPadding(false);
        LinearLayout.LayoutParams tilesParams = new LinearLayout.LayoutParams(MATCH, tileHeight + px(2));
        tilesParams.topMargin = px(8);
        content.addView(tiles, tilesParams);
        int gap = px(10);
        for (int i = 0; i < columns; i++) {
            TileView tile;
            if (i == 0) {
                tile = previewTile(new int[]{Theme.blend(theme.live, theme.surface, 0.55f),
                        Theme.blend(theme.live, theme.backgroundBottom, 0.85f)}, theme.live, true);
                TextView badge = text("LIVE", 11, theme.readableOn(theme.live), Typeface.DEFAULT_BOLD);
                badge.setLetterSpacing(0.08f);
                badge.setIncludeFontPadding(false);
                badge.setPadding(px(6), px(2), px(7), px(2));
                badge.setBackground(rounded(theme.live, Math.max(4, theme.cornerRadiusDp / 3)));
                FrameLayout.LayoutParams badgeParams = new FrameLayout.LayoutParams(WRAP, WRAP,
                        Gravity.TOP | Gravity.START);
                badgeParams.setMargins(px(8), px(8), 0, 0);
                tile.addView(badge, badgeParams);
                addTileCaption(tile, "Live TV", theme.text);
            } else if (i == 1) {
                tile = previewTile(new int[]{Theme.blend(theme.accent, theme.surface, 0.55f),
                        Theme.blend(theme.accent, theme.backgroundBottom, 0.82f)}, theme.accent, false);
                addTileIcon(tile, R.drawable.ic_star);
                addTileCaption(tile, "Favourites", theme.text);
                if (!favourites.isEmpty()) {
                    TextView count = text(String.valueOf(favourites.size()), 11,
                            theme.readableOn(theme.accent), Typeface.DEFAULT_BOLD);
                    count.setGravity(Gravity.CENTER);
                    count.setIncludeFontPadding(false);
                    count.setFontFeatureSettings("tnum");
                    count.setMinWidth(px(18));
                    count.setPadding(px(5), px(2), px(5), px(2));
                    count.setBackground(rounded(theme.accent, theme.cornerRadiusDp / 2));
                    FrameLayout.LayoutParams countParams = new FrameLayout.LayoutParams(WRAP, WRAP,
                            Gravity.TOP | Gravity.END);
                    countParams.setMargins(0, px(7), px(7), 0);
                    tile.addView(count, countParams);
                }
            } else if (i == 2) {
                tile = previewTile(new int[]{Theme.blend(theme.surface, theme.text, 0.05f), theme.surface},
                        theme.accent, false);
                addTileIcon(tile, R.drawable.ic_channels);
                addTileCaption(tile, "All channels", theme.text);
            } else if (i - 3 < favourites.size()) {
                Channel channel = favourites.get(i - 3);
                String title = channel.name.isEmpty() ? "Channel " + channel.number : channel.name;
                int hue = Color.HSVToColor(new float[]{Math.floorMod(title.hashCode(), 360), 0.55f, 0.75f});
                tile = previewTile(new int[]{Theme.blend(theme.surface, hue, 0.3f),
                        Theme.blend(theme.surface, hue, 0.1f)}, hue, false);
                TextView number = text(channel.number, 20, theme.text, Typeface.DEFAULT_BOLD);
                number.setFontFeatureSettings("tnum");
                number.setPadding(px(8), px(6), px(8), 0);
                tile.addView(number, new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP | Gravity.START));
                TextView name = text(channel.name.isEmpty() ? "Channel" : channel.name, 12, theme.text, MEDIUM);
                name.setSingleLine(true);
                name.setEllipsize(TextUtils.TruncateAt.END);
                FrameLayout.LayoutParams nameParams = new FrameLayout.LayoutParams(MATCH, WRAP,
                        Gravity.BOTTOM | Gravity.START);
                nameParams.setMargins(px(8), 0, px(8), px(7));
                tile.addView(name, nameParams);
            } else {
                View spacer = new View(activity);
                LinearLayout.LayoutParams spacerParams = new LinearLayout.LayoutParams(0, 1, 1);
                if (i > 0) {
                    spacerParams.leftMargin = gap;
                }
                tiles.addView(spacer, spacerParams);
                continue;
            }
            LinearLayout.LayoutParams tileParams = new LinearLayout.LayoutParams(0, tileHeight, 1);
            if (i > 0) {
                tileParams.leftMargin = gap;
            }
            tiles.addView(tile, tileParams);
        }

        card.addView(content, new FrameLayout.LayoutParams(MATCH, MATCH));
        return card;
    }

    /** A non-interactive TileView so the preview shows Home's real tile surface and focus effect. */
    private TileView previewTile(int[] colors, int glowColor, boolean focused) {
        TileView tile = new TileView(activity, theme, colors, "preview", "", "");
        tile.setFocusable(false);
        tile.setClickable(false);
        tile.setGlow(glowColor);
        tile.setPreviewFocus(focused);
        return tile;
    }

    private void addTileIcon(TileView tile, int iconRes) {
        ImageView icon = new ImageView(activity);
        icon.setImageResource(iconRes);
        icon.setColorFilter(theme.text);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(px(18), px(18), Gravity.TOP | Gravity.START);
        params.setMargins(px(9), px(9), 0, 0);
        tile.addView(icon, params);
    }

    private void addTileCaption(TileView tile, String caption, int colour) {
        TextView label = text(caption, 14, colour, MEDIUM);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM | Gravity.START);
        params.setMargins(px(8), 0, px(8), px(8));
        tile.addView(label, params);
    }

    /** A wallpaper preview bitmap centre-cropped inside a rounded thumbnail, clipped by its outline. */
    private View thumb(Bitmap picture, int radiusDp) {
        View view = new View(activity) {
            private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
            private final RectF dest = new RectF();

            @Override
            protected void onDraw(Canvas canvas) {
                if (picture == null) {
                    return;
                }
                int width = getWidth();
                int height = getHeight();
                float scale = Math.max(width / (float) picture.getWidth(),
                        height / (float) picture.getHeight());
                float drawWidth = picture.getWidth() * scale;
                float drawHeight = picture.getHeight() * scale;
                float left = (width - drawWidth) / 2f;
                float top = (height - drawHeight) / 2f;
                dest.set(left, top, left + drawWidth, top + drawHeight);
                canvas.drawBitmap(picture, null, dest, paint);
            }
        };
        GradientDrawable background = rounded(theme.raised, radiusDp);
        background.setStroke(px(1), Theme.blend(theme.raised, theme.text, 0.18f));
        view.setBackground(background);
        view.setClipToOutline(true);
        view.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override
            public void getOutline(View v, android.graphics.Outline outline) {
                outline.setRoundRect(0, 0, v.getWidth(), v.getHeight(), px(radiusDp));
            }
        });
        return view;
    }

    /** One theme card drawn in its own palette, with a miniature Home and four palette dots. */
    private View themeCell(Theme option) {
        FrameLayout cell = new FrameLayout(activity);
        cell.setFocusable(true);
        cell.setClickable(true);
        cell.setDefaultFocusHighlightEnabled(false);
        cell.setPadding(px(3), px(3), px(3), px(3));
        GradientDrawable focus = rounded(0x00000000, 18);
        focus.setStroke(px(2), theme.focusRing);
        cell.setBackground(states(focus, new ColorDrawable(Color.TRANSPARENT)));

        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        int radius = Math.max(8, Math.min(18, option.cornerRadiusDp));
        GradientDrawable cardBackground = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{option.backgroundTop, option.backgroundBottom});
        cardBackground.setCornerRadius(px(radius));
        cardBackground.setStroke(px(1), option.outline);
        card.setBackground(cardBackground);
        card.setPadding(px(12), px(10), px(12), px(9));

        LinearLayout top = new LinearLayout(activity);
        top.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout titles = new LinearLayout(activity);
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView kicker = text("LIVE TV", 10, option.accent, MEDIUM);
        kicker.setAllCaps(true);
        kicker.setLetterSpacing(0.1f);
        titles.addView(kicker);
        titles.addView(text("Live TV", 14, option.text, MEDIUM));
        top.addView(titles, new LinearLayout.LayoutParams(0, WRAP, 1));
        TextView live = text("LIVE", 10, option.onLive, BOLD);
        live.setPadding(px(6), px(2), px(6), px(2));
        GradientDrawable liveBg = rounded(option.live, 5);
        live.setBackground(liveBg);
        top.addView(live, new LinearLayout.LayoutParams(WRAP, WRAP));
        card.addView(top, new LinearLayout.LayoutParams(MATCH, WRAP));

        LinearLayout tiles = new LinearLayout(activity);
        tiles.setClipChildren(false);
        addThemeTile(tiles, new int[]{Theme.blend(option.live, option.surface, 0.55f),
                Theme.blend(option.live, option.backgroundBottom, 0.85f)}, option, 0, 0, 0);
        addThemeTile(tiles, new int[]{Theme.blend(option.accent, option.surface, 0.55f),
                Theme.blend(option.accent, option.backgroundBottom, 0.82f)}, option, option.focusRing, 2, 8);
        addThemeTile(tiles, new int[]{Theme.blend(option.surface, option.text, 0.05f), option.surface},
                option, option.outline, 1, 8);
        LinearLayout.LayoutParams tileParams = new LinearLayout.LayoutParams(MATCH, 0, 1);
        tileParams.setMargins(0, px(6), 0, px(6));
        card.addView(tiles, tileParams);

        LinearLayout footer = new LinearLayout(activity);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = text(option.name, 13, option.text, MEDIUM);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        footer.addView(name, new LinearLayout.LayoutParams(0, WRAP, 1));
        if (option.id.equals(theme.id)) {
            TextView tick = text("✓", 14, option.accent, BOLD);
            tick.setPadding(0, 0, px(6), 0);
            footer.addView(tick);
        }
        for (int colour : new int[]{option.surface, option.accent, option.live, option.textSecondary}) {
            View dot = new View(activity);
            GradientDrawable circle = new GradientDrawable();
            circle.setShape(GradientDrawable.OVAL);
            circle.setColor(colour);
            circle.setStroke(px(1), option.outline);
            dot.setBackground(circle);
            LinearLayout.LayoutParams dotParams = new LinearLayout.LayoutParams(px(8), px(8));
            dotParams.leftMargin = px(4);
            footer.addView(dot, dotParams);
        }
        card.addView(footer, new LinearLayout.LayoutParams(MATCH, WRAP));
        cell.addView(card, new FrameLayout.LayoutParams(MATCH, MATCH));

        cell.setOnClickListener(v -> {
            if (!option.id.equals(theme.id)) {
                Theme.setCurrent(activity, option.id);
                saved();
            }
        });
        return cell;
    }

    private void addThemeTile(LinearLayout row, int[] colors, Theme option, int strokeColour, int strokeDp,
            int leftMarginDp) {
        FrameLayout tile = new FrameLayout(activity);
        GradientDrawable background = new GradientDrawable(GradientDrawable.Orientation.TL_BR, colors);
        background.setCornerRadius(px(Math.max(4, Math.min(10, option.cornerRadiusDp))));
        if (strokeDp > 0) {
            background.setStroke(px(strokeDp), strokeColour);
        }
        tile.setBackground(background);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, MATCH, 1);
        params.leftMargin = px(leftMarginDp);
        row.addView(tile, params);
    }

    /** One accent swatch in a 4-column grid; the current colour shows a tick. */
    private View accentCell(String name, int colour, boolean current, int override) {
        FrameLayout cell = new FrameLayout(activity);
        cell.setFocusable(true);
        cell.setClickable(true);
        cell.setDefaultFocusHighlightEnabled(false);
        cell.setPadding(px(3), px(3), px(3), px(3));
        GradientDrawable focus = rounded(0x00000000, 16);
        focus.setStroke(px(2), theme.focusRing);
        cell.setBackground(states(focus, new ColorDrawable(Color.TRANSPARENT)));

        LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER_HORIZONTAL);
        content.setPadding(0, px(8), 0, 0);
        FrameLayout circle = new FrameLayout(activity);
        GradientDrawable dotBackground = new GradientDrawable();
        dotBackground.setShape(GradientDrawable.OVAL);
        dotBackground.setColor(colour);
        dotBackground.setStroke(px(2), theme.outline);
        circle.setBackground(dotBackground);
        if (current) {
            TextView tick = text("✓", 18, theme.readableOn(colour), BOLD);
            tick.setGravity(Gravity.CENTER);
            circle.addView(tick, new FrameLayout.LayoutParams(MATCH, MATCH));
        }
        content.addView(circle, new LinearLayout.LayoutParams(px(38), px(38)));
        TextView label = text(name, 12, current ? theme.text : theme.textSecondary, MEDIUM);
        label.setGravity(Gravity.CENTER);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams labelParams = new LinearLayout.LayoutParams(MATCH, WRAP);
        labelParams.topMargin = px(6);
        content.addView(label, labelParams);
        cell.addView(content, new FrameLayout.LayoutParams(MATCH, MATCH));
        cell.setOnClickListener(v -> {
            if (!current) {
                Prefs.setAccentOverride(activity, override);
                saved();
            }
        });
        return cell;
    }

    /** Lays cells out in equally spaced columns; a short last row is padded with empty spacers. */
    private void addGrid(LinearLayout rows, List<View> cells, int columns, int cellHeightDp, int gapDp,
            int sidePadDp, int topPadDp) {
        LinearLayout row = null;
        for (int i = 0; i < cells.size(); i++) {
            if (i % columns == 0) {
                row = new LinearLayout(activity);
                row.setClipChildren(false);
                row.setPadding(px(sidePadDp), 0, px(sidePadDp), 0);
                LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(MATCH, WRAP);
                rowParams.topMargin = px(topPadDp);
                rows.addView(row, rowParams);
            }
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, px(cellHeightDp), 1);
            if (i % columns > 0) {
                params.leftMargin = px(gapDp);
            }
            row.addView(cells.get(i), params);
        }
        if (row != null) {
            int remainder = cells.size() % columns;
            if (remainder != 0) {
                for (int i = remainder; i < columns; i++) {
                    View spacer = new View(activity);
                    LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, px(cellHeightDp), 1);
                    params.leftMargin = px(gapDp);
                    row.addView(spacer, params);
                }
            }
        }
    }

    // --- Actions ---------------------------------------------------------------------------------

    private void exportSettings() {
        File file = backupFile();
        if (file == null) {
            backupStatus = "Storage isn't available";
        } else {
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(Prefs.exportJson(activity).getBytes(StandardCharsets.UTF_8));
                backupStatus = "Exported";
            } catch (IOException e) {
                backupStatus = "Couldn't write the file";
            }
        }
        redraw.run();
    }

    private void importSettings() {
        File file = backupFile();
        if (file == null || !file.isFile()) {
            backupStatus = "Export first, or copy a backup to the path below";
            redraw.run();
            return;
        }
        try {
            String json = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            if (!Prefs.importJson(activity, json)) {
                backupStatus = "That file isn't a TV Home backup";
                redraw.run();
                return;
            }
        } catch (IOException e) {
            backupStatus = "Couldn't read the file";
            redraw.run();
            return;
        }
        backupStatus = "Imported";
        saved();
    }

    // --- Views -----------------------------------------------------------------------------------

    private TextView value(String text) {
        return text(text, 15, theme.textSecondary, MEDIUM);
    }

    /** The current value in secondary text with an accent chevron after it. */
    private TextView valueWithChevron(String current) {
        SpannableStringBuilder shown = new SpannableStringBuilder(current == null ? "" : current);
        int start = shown.length();
        if (shown.length() > 0) {
            shown.append("  ");
        }
        shown.append("›");
        shown.setSpan(new ForegroundColorSpan(theme.accent), start, shown.length(),
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        TextView view = value(shown.toString());
        view.setText(shown);
        view.setSingleLine(true);
        return view;
    }

    /** A step arrow beside a choice, faint when there's nothing further that way. */
    private TextView arrow(String glyph, boolean enabled) {
        TextView arrow = text(glyph, 20, theme.textSecondary, MEDIUM);
        arrow.setGravity(Gravity.CENTER);
        arrow.setAlpha(enabled ? 1f : 0.28f);
        return arrow;
    }

    private View toggle(boolean on) {
        FrameLayout track = new FrameLayout(activity);
        GradientDrawable trackBackground = rounded(on ? theme.accent : theme.mutedFill, 13);
        if (!on) {
            trackBackground.setStroke(px(1), theme.outline);
        }
        track.setBackground(trackBackground);
        View knob = new View(activity);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(on ? theme.onAccent : theme.textSecondary);
        knob.setBackground(circle);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(px(20), px(20),
                Gravity.CENTER_VERTICAL | (on ? Gravity.END : Gravity.START));
        params.setMargins(px(3), 0, px(3), 0);
        track.addView(knob, params);
        track.setLayoutParams(new LinearLayout.LayoutParams(px(46), px(26)));
        return track;
    }

    private View dot(int colour, int sizeDp) {
        View dot = new View(activity);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(colour);
        circle.setStroke(px(1), 0x40000000 | (theme.text & 0xFFFFFF)); // shows a dot the panel's colour
        dot.setBackground(circle);
        dot.setLayoutParams(new LinearLayout.LayoutParams(px(sizeDp), px(sizeDp)));
        return dot;
    }

    private TextView line(String text, int sizeSp, int colour) {
        TextView line = text(text, sizeSp, colour);
        line.setSingleLine(false);
        line.setLineSpacing(px(2), 1f);
        line.setPadding(px(8), px(2), px(8), px(10));
        return line;
    }

    private TextView text(String text, int sizeSp, int colour) {
        return text(text, sizeSp, colour, Typeface.DEFAULT);
    }

    private TextView text(String text, int sizeSp, int colour, Typeface typeface) {
        TextView view = new TextView(activity);
        view.setText(text);
        view.setTextSize(sizeSp);
        view.setTextColor(colour);
        view.setTypeface(typeface);
        return view;
    }

    /** Small letter-spaced capitals, for kickers, group labels and key names. */
    private TextView caps(String value, float sp, int colour) {
        TextView view = text(value, Math.round(sp), colour, MEDIUM);
        view.setTextSize(sp);
        view.setAllCaps(true);
        view.setLetterSpacing(0.16f);
        return view;
    }

    private LinearLayout.LayoutParams rowParams(int heightDp) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH, px(heightDp));
        params.bottomMargin = px(6);
        return params;
    }

    /** Normal card fill and hairline, softly accent-tinted with a thin ring while focused. */
    private Drawable rowBackground() {
        int radius = Math.min(theme.cornerRadiusDp, 16);
        GradientDrawable normal = rounded(theme.surface, radius);
        normal.setStroke(px(1), theme.outline);
        GradientDrawable focused = rounded(Theme.blend(theme.surface, theme.accent, 0.12f), radius);
        focused.setStroke(Math.round(1.5f * dp), theme.focusRing);
        return states(focused, normal);
    }

    /** Accent-tinted fill and a ring while focused, transparent otherwise, for small buttons. */
    private Drawable focusBackground() {
        GradientDrawable focused = rounded(theme.accentSoft, 12);
        focused.setStroke(Math.round(1.5f * dp), theme.focusRing);
        return states(focused, new ColorDrawable(Color.TRANSPARENT));
    }

    private static Drawable states(Drawable focused, Drawable normal) {
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused}, focused);
        states.addState(new int[0], normal);
        return states;
    }

    private GradientDrawable rounded(int colour, int radiusDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(colour);
        drawable.setCornerRadius(px(radiusDp));
        return drawable;
    }

    // --- Helpers ---------------------------------------------------------------------------------

    private static String sectionName(String id) {
        switch (id) {
            case "live": return "Live TV";
            case "recent": return "Recently used";
            case "favourites": return "My apps";
            default: return "All apps";
        }
    }

    private static String accentName(int accent) {
        if (accent == 0) {
            return "Theme default";
        }
        for (int i = 0; i < ACCENTS.length; i++) {
            if (ACCENTS[i] == accent) {
                return ACCENT_NAMES[i];
            }
        }
        return String.format("#%06X", accent & 0xFFFFFF); // set by an edited backup
    }

    private static int indexOf(String[] values, String value) {
        for (int i = 0; i < values.length; i++) {
            if (values[i].equals(value)) {
                return i;
            }
        }
        return 0;
    }

    /** The choice closest to a stored value, which an edited backup may have set to anything. */
    private static int nearest(int[] values, int value) {
        int best = 0;
        for (int i = 1; i < values.length; i++) {
            if (Math.abs(values[i] - value) < Math.abs(values[best] - value)) {
                best = i;
            }
        }
        return best;
    }

    private static int nearest(float[] values, float value) {
        int best = 0;
        for (int i = 1; i < values.length; i++) {
            if (Math.abs(values[i] - value) < Math.abs(values[best] - value)) {
                best = i;
            }
        }
        return best;
    }

    private File backupFile() {
        File folder = activity.getExternalFilesDir(null);
        return folder == null ? null : new File(folder, BACKUP_NAME);
    }

    /** A path as adb and file managers know it: /sdcard rather than /storage/emulated/0. */
    private static String shown(File file) {
        return file.getPath().replace(Environment.getExternalStorageDirectory().getPath(), "/sdcard");
    }

    private String versionName() {
        try {
            return activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return "";
        }
    }

    private void start(Intent intent) {
        try {
            activity.startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException e) {
            Toast.makeText(activity, "Can't open that", Toast.LENGTH_SHORT).show();
        }
    }

    private int px(int dps) {
        return Math.round(dps * dp);
    }
}
