package dev.tvhome;

import android.app.usage.UsageStats;
import android.app.usage.UsageStatsManager;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The launchable apps and the user's choices about them: favourites in the user's order, apps
 * hidden from Home, and when and how often each app was opened from Home, kept in SharedPreferences.
 * Choices about apps that aren't installed are kept but ignored, so an app that comes back
 * (reinstalled, or briefly missing mid-update) is as it was.
 *
 * One package scan serves every instance for SCAN_TTL_MS, or until invalidate() (Home calls it on
 * package broadcasts). Banners and icons load only when a tile asks for them. Safe to call from a
 * background thread; Home builds its lists on one.
 */
final class AppStore {

    private static final long SCAN_TTL_MS = 5 * 60 * 1000;
    /** How far back recent() looks in the system's usage stats. */
    private static final long RECENT_WINDOW_MS = 14L * 24 * 60 * 60 * 1000;
    private static final String KEY_PINNED = "pinned";
    private static final String KEY_HIDDEN = "hidden";
    /** "package:lastOpenedMillis:timesOpened,..." */
    private static final String KEY_USAGE = "usage";
    private static final int LAST_OPENED = 0;
    private static final int TIMES_OPENED = 1;
    private static final long[] NEVER_OPENED = {0, 0};
    /** Hidden until the user changes the hidden set: vendor setup and service screens on this box. */
    private static final Set<String> DEFAULT_HIDDEN = Set.of(
            "com.droidlogic.streaming.inputsource",  // Amlogic streaming input setup
            "com.droidlogic.tv.settings",            // "More settings" duplicate of TV Settings
            "com.droidlogic.updater",                // OTA updater screen
            "com.technicolor.oba",
            "com.technicolor.android.remotecontrolservice");  // remote pairing list

    private final Context context;
    private final PackageManager pm;
    private final SharedPreferences prefs;
    /** Launchable apps by package, in label order, shared by every instance. */
    private static Map<String, Launchable> scan;
    private static long scannedAt;
    private static int scanGeneration;
    /** KEY_USAGE parsed: package to {LAST_OPENED, TIMES_OPENED}. Only this instance writes it. */
    private Map<String, long[]> usage;

    AppStore(Context context) {
        this.context = context.getApplicationContext();
        pm = this.context.getPackageManager();
        prefs = this.context.getSharedPreferences("apps", Context.MODE_PRIVATE);
    }

    /**
     * Every launchable app except this launcher and hidden apps, sorted by sort (Prefs.appSort):
     * "az" by label, "recent" last opened first, "most" most opened first. Apps never opened from
     * Home follow by label. Pinned apps are included too; Home shows them again in their own row.
     */
    List<AppEntry> load(String sort) {
        Set<String> hidden = hiddenSet();
        List<AppEntry> apps = new ArrayList<>();
        for (Launchable app : scan().values()) {
            if (!hidden.contains(app.packageName)) {
                apps.add(app.entry(pm));
            }
        }
        // The sort is stable, so ties stay in label order.
        if ("recent".equals(sort)) {
            apps.sort((a, b) -> Long.compare(used(b)[LAST_OPENED], used(a)[LAST_OPENED]));
        } else if ("most".equals(sort)) {
            apps.sort((a, b) -> {
                int byCount = Long.compare(used(b)[TIMES_OPENED], used(a)[TIMES_OPENED]);
                return byCount != 0 ? byCount : Long.compare(used(b)[LAST_OPENED], used(a)[LAST_OPENED]);
            });
        }
        return apps;
    }

    /**
     * Up to max apps, last used first, leaving out hidden ones. Use counts launches from anywhere
     * (remote hotkeys, the assistant, other apps) from the system's usage stats when the
     * GET_USAGE_STATS app-op allows, and launches from Home either way. An IPC: call it off the
     * main thread.
     */
    List<Recent> recent(int max) {
        Map<String, Long> system = systemLastUsed();
        List<Recent> recent = new ArrayList<>();
        for (AppEntry app : load("az")) {
            Long seen = system.get(app.packageName);
            long at = Math.max(used(app)[LAST_OPENED], seen != null ? seen : 0);
            if (at > 0) {
                recent.add(new Recent(app, at));
            }
        }
        recent.sort((a, b) -> Long.compare(b.at, a.at));
        return recent.size() > max ? new ArrayList<>(recent.subList(0, max)) : recent;
    }

    /** Package to when it was last in front, from the system; empty without the usage stats app-op. */
    private Map<String, Long> systemLastUsed() {
        Map<String, Long> last = new HashMap<>();
        UsageStatsManager usage = context.getSystemService(UsageStatsManager.class);
        if (usage == null) {
            return last;
        }
        long now = System.currentTimeMillis();
        try {
            for (UsageStats stats : usage.queryUsageStats(UsageStatsManager.INTERVAL_BEST,
                    now - RECENT_WINDOW_MS, now)) {
                long at = stats.getLastTimeUsed();
                Long before = last.get(stats.getPackageName());
                if (at > 0 && at <= now && (before == null || at > before)) {
                    last.put(stats.getPackageName(), at);
                }
            }
        } catch (RuntimeException e) {
            // SecurityException on builds that check the permission too: Home's own records remain
        }
        return last;
    }

    /** Installed pinned apps, in the user's order. */
    List<AppEntry> pinned() {
        Map<String, Launchable> apps = scan();
        List<AppEntry> pinned = new ArrayList<>();
        for (String pkg : shownPinned(apps)) {
            pinned.add(apps.get(pkg).entry(pm));
        }
        return pinned;
    }

    boolean isPinned(String packageName) {
        return pinnedOrder().contains(packageName);
    }

    /** Pinning adds the app at the end of the favourites. */
    void setPinned(String packageName, boolean pinned) {
        List<String> order = pinnedOrder();
        if (order.contains(packageName) == pinned) {
            return;
        }
        if (pinned) {
            order.add(packageName);
        } else {
            order.remove(packageName);
        }
        savePinned(order);
    }

    /** Whether a pinned app has a neighbour to swap with: delta -1 is left, +1 right. */
    boolean canMovePinned(String packageName, int delta) {
        return pinnedNeighbour(packageName, delta) != null;
    }

    /** Swaps a pinned app with its left (-1) or right (+1) neighbour; false when there is none. */
    boolean movePinned(String packageName, int delta) {
        String neighbour = pinnedNeighbour(packageName, delta);
        if (neighbour == null) {
            return false;
        }
        List<String> order = pinnedOrder();
        Collections.swap(order, order.indexOf(packageName), order.indexOf(neighbour));
        savePinned(order);
        return true;
    }

    /** Moves a pinned app to the front of My apps; false when it isn't pinned or is already first. */
    boolean movePinnedToStart(String packageName) {
        List<String> order = pinnedOrder();
        int from = order.indexOf(packageName);
        if (from <= 0) {
            return false;
        }
        order.remove(from);
        order.add(0, packageName);
        savePinned(order);
        return true;
    }

    /** Hiding also unpins, so a hidden app leaves Home entirely. */
    void setHidden(String packageName, boolean hidden) {
        Set<String> set = hiddenSet();
        if (hidden) {
            set.add(packageName);
            setPinned(packageName, false);
        } else {
            set.remove(packageName);
        }
        prefs.edit().putStringSet(KEY_HIDDEN, set).apply();
    }

    /** Installed hidden apps, sorted by label, so they can be shown again. */
    List<AppEntry> hidden() {
        Set<String> hidden = hiddenSet();
        List<AppEntry> apps = new ArrayList<>();
        for (Launchable app : scan().values()) {
            if (hidden.contains(app.packageName)) {
                apps.add(app.entry(pm));
            }
        }
        return apps;
    }

    /** False for system apps (they can only be disabled) and for apps already gone. */
    boolean canUninstall(String packageName) {
        try {
            return (pm.getApplicationInfo(packageName, 0).flags & ApplicationInfo.FLAG_SYSTEM) == 0;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    /** Opens the app and counts it as opened; false when it has no launch activity or could not be started. */
    boolean launch(String packageName) {
        Intent intent = pm.getLeanbackLaunchIntentForPackage(packageName);
        if (intent == null) {
            intent = pm.getLaunchIntentForPackage(packageName);
        }
        if (intent != null) {
            try {
                context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                recordLaunch(packageName);
                return true;
            } catch (ActivityNotFoundException | SecurityException e) {
                // handled below
            }
        }
        // Probably uninstalled since the last scan: make the next load() look again.
        invalidate();
        return false;
    }

    /** The shared scan while fresh, else a new one, made outside the lock so no caller waits on another. */
    private Map<String, Launchable> scan() {
        int generation;
        synchronized (AppStore.class) {
            if (scan != null && SystemClock.elapsedRealtime() - scannedAt < SCAN_TTL_MS) {
                return scan;
            }
            generation = scanGeneration;
        }
        long startedAt = SystemClock.elapsedRealtime();
        Map<String, ResolveInfo> byPackage = new LinkedHashMap<>();
        for (String category : new String[]{Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER}) {
            Intent query = new Intent(Intent.ACTION_MAIN).addCategory(category);
            for (ResolveInfo info : pm.queryIntentActivities(query, 0)) {
                String pkg = info.activityInfo.packageName;
                if (!pkg.equals(context.getPackageName())) {
                    byPackage.putIfAbsent(pkg, info);
                }
            }
        }
        List<Launchable> apps = new ArrayList<>();
        for (ResolveInfo info : byPackage.values()) {
            apps.add(new Launchable(info, String.valueOf(info.loadLabel(pm))));
        }
        apps.sort((a, b) -> a.label.compareToIgnoreCase(b.label));
        Map<String, Launchable> fresh = new LinkedHashMap<>();
        for (Launchable app : apps) {
            fresh.put(app.packageName, app);
        }
        synchronized (AppStore.class) {
            if (generation == scanGeneration) { // not invalidated while it ran
                scan = fresh;
                scannedAt = startedAt;
            }
        }
        return fresh;
    }

    /** Makes the next call scan again: an app was installed, removed, updated or turned on or off. */
    static synchronized void invalidate() {
        scan = null;
        scanGeneration++;
    }

    /** Pinned packages that are installed, in the user's order. */
    private List<String> shownPinned(Map<String, Launchable> apps) {
        List<String> shown = new ArrayList<>();
        for (String pkg : pinnedOrder()) {
            if (apps.containsKey(pkg)) {
                shown.add(pkg);
            }
        }
        return shown;
    }

    /** The installed pinned app delta places away, skipping uninstalled ones; null if none. */
    private String pinnedNeighbour(String packageName, int delta) {
        List<String> shown = shownPinned(scan());
        int from = shown.indexOf(packageName);
        int to = from + delta;
        return from < 0 || to < 0 || to >= shown.size() ? null : shown.get(to);
    }

    /** Every pinned package, installed or not, in the user's order. */
    private List<String> pinnedOrder() {
        List<String> order = new ArrayList<>();
        for (String pkg : Prefs.getString(prefs, KEY_PINNED, "").split(",")) {
            if (!pkg.isEmpty()) {
                order.add(pkg);
            }
        }
        return order;
    }

    private void savePinned(List<String> order) {
        prefs.edit().putString(KEY_PINNED, String.join(",", order)).apply();
    }

    /** A copy: the set SharedPreferences returns must not be modified. */
    private Set<String> hiddenSet() {
        return new HashSet<>(Prefs.getStringSet(prefs, KEY_HIDDEN, DEFAULT_HIDDEN));
    }

    /** {LAST_OPENED, TIMES_OPENED} for an app; zeros when it was never opened from Home. */
    private synchronized long[] used(AppEntry app) {
        long[] used = usage().get(app.packageName);
        return used != null ? used : NEVER_OPENED;
    }

    private synchronized Map<String, long[]> usage() {
        if (usage == null) {
            usage = new HashMap<>();
            for (String item : Prefs.getString(prefs, KEY_USAGE, "").split(",")) {
                String[] fields = item.split(":");
                if (fields.length == 3) {
                    try {
                        usage.put(fields[0], new long[]{Long.parseLong(fields[1]), Long.parseLong(fields[2])});
                    } catch (NumberFormatException e) {
                        // a damaged entry counts as never opened
                    }
                }
            }
        }
        return usage;
    }

    private synchronized void recordLaunch(String packageName) {
        Map<String, long[]> usage = usage();
        long[] before = usage.get(packageName);
        usage.put(packageName, new long[]{System.currentTimeMillis(), before != null ? before[TIMES_OPENED] + 1 : 1});
        StringBuilder saved = new StringBuilder();
        for (Map.Entry<String, long[]> app : usage.entrySet()) {
            saved.append(app.getKey()).append(':').append(app.getValue()[LAST_OPENED])
                    .append(':').append(app.getValue()[TIMES_OPENED]).append(',');
        }
        prefs.edit().putString(KEY_USAGE, saved.toString()).apply();
    }

    /** An app and when it was last used. */
    static final class Recent {

        final AppEntry app;
        /** System.currentTimeMillis() of its last use. */
        final long at;

        Recent(AppEntry app, long at) {
            this.app = app;
            this.at = at;
        }
    }

    /** One app from a scan. */
    private static final class Launchable {

        final String packageName;
        final String label;
        final ResolveInfo info;

        Launchable(ResolveInfo info, String label) {
            this.packageName = info.activityInfo.packageName;
            this.label = label;
            this.info = info;
        }

        /**
         * PackageManager keeps recently decoded drawables, so an entry's art is cheap when repeated,
         * and each entry still gets its own Drawable instances (one app can be on screen three
         * times: recent, pinned and in all apps).
         */
        AppEntry entry(PackageManager pm) {
            return new AppEntry(packageName, label, info, pm);
        }
    }
}
