package dev.tvhome;

import android.app.Activity;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The menus shown when OK is held on an app or favourite channel tile (or the Options key on
 * one), the quick settings on holding OK on the gear, and the list for showing hidden apps again.
 * They are themed dialogs drawn with Home's current theme and driven by the D-pad.
 */
final class AppMenu {

    private static final int WIDTH_DP = 440;
    private static final int ROW_HEIGHT_DP = 50;
    /** Rows visible before the list scrolls; keeps the card within a 540 dp tall screen. */
    private static final int VISIBLE_ROWS = 6;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);

    /** The menu currently showing, so nothing else needs to track it. */
    private static Dialog openMenu;

    private AppMenu() {
    }

    /** Closes the menu if it is showing (the Home key calls this). */
    static void dismissOpen() {
        Dialog menu = openMenu;
        if (menu != null) {
            menu.dismiss();
        }
    }

    /** Shows the menu for one app; onChanged runs after anything that changes the home screen. */
    static void show(Activity activity, AppStore store, AppEntry app, Runnable onChanged) {
        String pkg = app.packageName;
        // Live TV only plays inside the Airtel app, so it can't be hidden or uninstalled from here.
        boolean liveTv = AirtelTv.PACKAGE.equals(pkg);

        Map<String, Runnable> items = new LinkedHashMap<>();
        items.put("Open", () -> {
            if (!store.launch(pkg)) {
                toast(activity, "Can't open " + app.label);
                onChanged.run(); // it may have been uninstalled
            }
        });
        if (store.isPinned(pkg)) {
            items.put("Remove from My apps", () -> {
                store.setPinned(pkg, false);
                onChanged.run();
            });
            if (store.canMovePinned(pkg, -1)) {
                items.put("Move to start", () -> {
                    store.movePinnedToStart(pkg);
                    onChanged.run();
                });
                items.put("Move left", () -> {
                    store.movePinned(pkg, -1);
                    onChanged.run();
                });
            }
            if (store.canMovePinned(pkg, 1)) {
                items.put("Move right", () -> {
                    store.movePinned(pkg, 1);
                    onChanged.run();
                });
            }
        } else {
            items.put("Pin to My apps", () -> {
                store.setPinned(pkg, true);
                onChanged.run();
            });
        }
        if (!liveTv) {
            items.put("Hide from Home", () -> {
                store.setHidden(pkg, true);
                onChanged.run();
            });
        }
        items.put("App info", () -> start(activity,
                new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri(pkg))));
        if (!liveTv && store.canUninstall(pkg)) {
            // Home reloads in onResume once the system uninstall dialog closes.
            items.put("Uninstall", () -> start(activity, new Intent(Intent.ACTION_DELETE, packageUri(pkg))));
        }
        showList(activity, app.label, null, new ArrayList<>(items.keySet()), new ArrayList<>(items.values()));
    }

    /** The menu for an Airtel channel tile on Home; onChanged runs after it is added, moved or removed. */
    static void showChannel(Activity activity, String number, String title, Runnable onChanged) {
        showFavourite(activity, number, title, "Airtel TV", () -> AirtelTv.tune(activity, number), onChanged);
    }

    /**
     * The menu for a channel tile on Home, item being its number or IPTV key: watch it, move it
     * along the first of the user's lists (the Live TV row, which mixes Airtel and IPTV channels),
     * or add or remove it there.
     */
    static void showFavourite(Activity activity, String item, String title, String note, Runnable watch,
            Runnable onChanged) {
        FavouriteLists.ChannelList first = FavouriteLists.first(activity);
        List<String> order = new ArrayList<>(first.items);
        int at = order.indexOf(item);
        String list = first.name;
        Map<String, Runnable> items = new LinkedHashMap<>();
        items.put("Watch", watch);
        if (at > 0) {
            items.put("Move to start", () -> {
                order.remove(item);
                order.add(0, item);
                FavouriteLists.setItems(activity, first.id, order);
                onChanged.run();
            });
            items.put("Move left", () -> {
                Collections.swap(order, at, at - 1);
                FavouriteLists.setItems(activity, first.id, order);
                onChanged.run();
            });
        }
        if (at >= 0 && at < order.size() - 1) {
            items.put("Move right", () -> {
                Collections.swap(order, at, at + 1);
                FavouriteLists.setItems(activity, first.id, order);
                onChanged.run();
            });
        }
        // From Continue on Home it may not be a favourite yet.
        items.put(at >= 0 ? "Remove from " + list : "Add to " + list, () -> {
            FavouriteLists.toggle(activity, first.id, item);
            onChanged.run();
        });
        showList(activity, title, note, new ArrayList<>(items.keySet()), new ArrayList<>(items.values()));
    }

    /** Lists hidden apps so one can be shown again. */
    static void showHiddenApps(Activity activity, AppStore store, Runnable onChanged) {
        List<AppEntry> hidden = store.hidden();
        if (hidden.isEmpty()) {
            toast(activity, "No hidden apps");
            return;
        }
        // Parallel lists rather than a map: two apps can share a label.
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        for (AppEntry app : hidden) {
            labels.add(app.label);
            actions.add(() -> {
                store.setHidden(app.packageName, false);
                onChanged.run();
            });
        }
        if (hidden.size() > 1) {
            labels.add("Show all");
            actions.add(() -> {
                for (AppEntry app : hidden) {
                    store.setHidden(app.packageName, false);
                }
                onChanged.run();
            });
        }
        showList(activity, "Show a hidden app", null, labels, actions);
    }

    /** Lists the apps not yet in My apps; picking one pins it at the end. */
    static void showPinApps(Activity activity, AppStore store, Runnable onChanged) {
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        for (AppEntry app : store.load("az")) {
            if (!store.isPinned(app.packageName)) {
                labels.add(app.label);
                actions.add(() -> {
                    store.setPinned(app.packageName, true);
                    onChanged.run();
                });
            }
        }
        if (labels.isEmpty()) {
            toast(activity, "Every app is in My apps");
            return;
        }
        showList(activity, "Pin to My apps", null, labels, actions);
    }

    /** Quick toggles from holding OK on the gear: sleep timer, next theme, system settings. */
    static void showQuickSettings(Activity activity, Runnable onChanged) {
        Scheduler.Job sleep = Scheduler.sleepJob(activity);
        long left = sleep == null ? 0 : sleep.at - System.currentTimeMillis();
        String note = null;
        Map<String, Runnable> items = new LinkedHashMap<>();
        if (left > 0) {
            long minutes = Math.max(1, (left + 59999) / 60000);
            note = "Sleep timer: " + minutes + " min left";
            items.put("Turn off sleep timer", () -> {
                Scheduler.setSleep(activity, 0);
                onChanged.run();
            });
        }
        for (int minutes : new int[]{15, 30, 60}) {
            items.put("Sleep timer: " + minutes + " min", () -> {
                Scheduler.setSleep(activity, minutes);
                onChanged.run();
            });
        }
        items.put("Next theme", () -> {
            List<Theme> themes = Theme.all();
            Theme current = Theme.find(Prefs.themeId(activity));
            Theme next = themes.get((themes.indexOf(current) + 1) % themes.size());
            Prefs.setThemeId(activity, next.id);
            onChanged.run();
        });
        items.put("Android TV settings", () -> start(activity, new Intent(Settings.ACTION_SETTINGS)));
        items.put("TV Home settings", () -> SettingsDialog.show(activity, onChanged));
        showList(activity, "Quick settings", note,
                new ArrayList<>(items.keySet()), new ArrayList<>(items.values()));
    }

    private static void showList(Activity activity, String title, List<String> labels, List<Runnable> actions) {
        showList(activity, title, null, labels, actions);
    }

    /**
     * A themed card with a vertical list of focusable rows; note is an optional dim line under
     * the title. Picking a row closes the card first, then posts its action so it can open
     * another dialog or recreate Home safely.
     */
    private static void showList(Activity activity, String title, String note,
            List<String> labels, List<Runnable> actions) {
        if (activity.isFinishing() || activity.isDestroyed() || labels.isEmpty()) {
            return;
        }
        Theme theme = Theme.current(activity);
        float dp = activity.getResources().getDisplayMetrics().density;
        int screenHeight = activity.getResources().getDisplayMetrics().heightPixels;

        FrameLayout root = new FrameLayout(activity);
        root.setBackgroundColor(0x99000000); // dims Home behind the card

        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(px(dp, 16), px(dp, 20), px(dp, 16), px(dp, 16));
        GradientDrawable background = rounded(dp, theme.panel, theme.cornerRadiusDp);
        background.setStroke(px(dp, 1), Theme.blend(theme.surface, theme.text, 0.15f));
        card.setBackground(background);
        card.setClickable(true); // taps on the card don't close it
        card.setFocusable(false); // clickable would make it focusable: focus belongs on the rows

        TextView heading = text(activity, title, 20, theme.text, MEDIUM);
        heading.setPadding(px(dp, 12), 0, px(dp, 12), px(dp, note != null ? 4 : 12));
        card.addView(heading, new LinearLayout.LayoutParams(MATCH, WRAP));
        if (note != null) {
            TextView noteView = text(activity, note, 14, theme.textSecondary, Typeface.DEFAULT);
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
        int listHeight = Math.min(Math.min(labels.size(), VISIBLE_ROWS) * px(dp, ROW_HEIGHT_DP + 4),
                screenHeight - px(dp, 180));
        card.addView(scroll, new LinearLayout.LayoutParams(MATCH, Math.max(px(dp, ROW_HEIGHT_DP), listHeight)));

        FrameLayout.LayoutParams cardParams = new FrameLayout.LayoutParams(
                Math.min(px(dp, WIDTH_DP), activity.getResources().getDisplayMetrics().widthPixels - px(dp, 96)),
                WRAP, Gravity.CENTER);
        root.addView(card, cardParams);

        Dialog dialog = new Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen);
        dialog.setContentView(root);
        dialog.getWindow().setWindowAnimations(0);

        TextView firstRow = null;
        for (int i = 0; i < labels.size(); i++) {
            final Runnable action = actions.get(i);
            TextView row = text(activity, labels.get(i), 17, theme.text, MEDIUM);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(px(dp, 16), 0, px(dp, 16), 0);
            row.setFocusable(true);
            row.setClickable(true);
            row.setDefaultFocusHighlightEnabled(false);
            row.setBackground(rowBackground(theme, dp));
            row.setOnClickListener(v -> {
                dialog.dismiss();
                activity.getWindow().getDecorView().post(action);
            });
            // Keep the focused row inside the scroll view: D-pad focus alone doesn't always scroll.
            row.setOnFocusChangeListener((v, hasFocus) -> {
                int viewHeight = scroll.getHeight();
                if (!hasFocus || viewHeight == 0) {
                    return;
                }
                int top = v.getTop();
                int bottom = v.getBottom();
                if (top < scroll.getScrollY()) {
                    scroll.scrollTo(0, top);
                } else if (bottom > scroll.getScrollY() + viewHeight) {
                    scroll.scrollTo(0, bottom - viewHeight);
                }
            });
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH, px(dp, ROW_HEIGHT_DP));
            params.bottomMargin = px(dp, 4);
            rows.addView(row, params);
            if (firstRow == null) {
                firstRow = row;
            }
        }
        dialog.setOnDismissListener(d -> {
            if (openMenu == dialog) {
                openMenu = null;
            }
        });
        openMenu = dialog;
        dialog.show();
        if (firstRow != null && !firstRow.requestFocus()) {
            firstRow.post(firstRow::requestFocus);
        }
    }

    private static TextView text(Activity activity, String value, int sizeSp, int colour, Typeface typeface) {
        TextView view = new TextView(activity);
        view.setText(value);
        view.setTextSize(sizeSp);
        view.setTextColor(colour);
        view.setTypeface(typeface);
        view.setSingleLine(true);
        view.setEllipsize(TextUtils.TruncateAt.END);
        return view;
    }

    /** Accent-tinted fill and a ring while focused, nothing otherwise (as in SettingsDialog). */
    private static Drawable rowBackground(Theme theme, float dp) {
        GradientDrawable focused = rounded(dp, theme.tint(theme.panel, theme.accent, 0.16f),
                theme.cornerRadiusDp * 3 / 4);
        focused.setStroke(px(dp, 2), theme.focusRing);
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused}, focused);
        states.addState(new int[0], new ColorDrawable(Color.TRANSPARENT));
        return states;
    }

    private static GradientDrawable rounded(float dp, int colour, int radiusDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(colour);
        drawable.setCornerRadius(radiusDp * dp);
        return drawable;
    }

    private static int px(float dp, int dps) {
        return Math.round(dps * dp);
    }

    private static Uri packageUri(String packageName) {
        return Uri.fromParts("package", packageName, null);
    }

    private static void start(Activity activity, Intent intent) {
        try {
            activity.startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException e) {
            toast(activity, "Can't open that");
        }
    }

    private static void toast(Activity activity, String text) {
        Toast.makeText(activity, text, Toast.LENGTH_SHORT).show();
    }
}
