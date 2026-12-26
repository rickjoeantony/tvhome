package dev.tvhome;

import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.Drawable;

/**
 * One launchable app as the home screen shows it. Its banner and icon load on first use, so Home can
 * compare app lists on every resume without touching any art.
 */
final class AppEntry {

    final String packageName;
    final String label;
    private final ResolveInfo info;
    private final PackageManager pm;
    private Drawable banner;
    private boolean bannerLoaded;
    private Drawable icon;

    AppEntry(String packageName, String label, ResolveInfo info, PackageManager pm) {
        this.packageName = packageName;
        this.label = label;
        this.info = info;
        this.pm = pm;
    }

    /** The app's Android TV banner, or null when it has none. */
    Drawable banner() {
        if (!bannerLoaded) {
            banner = info.activityInfo.loadBanner(pm);
            bannerLoaded = true;
        }
        return banner;
    }

    Drawable icon() {
        if (icon == null) {
            icon = info.loadIcon(pm);
        }
        return icon;
    }
}
