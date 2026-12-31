package dev.tvhome;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The launcher's own settings, kept in SharedPreferences "settings".
 *
 * Nothing listens for changes: SettingsDialog saves each change at once and runs its onChanged when
 * it closes, and Home reads these again whenever it builds its views.
 */
final class Prefs {

    static final int MIN_COLUMNS = 5;
    static final int MAX_COLUMNS = 7;
    /**
     * Every Home section, in the default order. "suggestions" is the assistant's chips; "recent" is
     * the Continue row, named for the Recently used row it replaced.
     */
    static final List<String> SECTION_IDS = List.of("live", "suggestions", "recent", "favourites", "apps");

    private static final String KEY_THEME = "theme";
    private static final String KEY_CLOCK_24H = "clock_24h";
    private static final String KEY_COLUMNS = "columns";
    private static final String KEY_REDUCED_MOTION = "reduced_motion";
    private static final String KEY_NETWORK = "show_network";
    private static final String KEY_SECTION_ORDER = "section_order";
    private static final String KEY_CLOCK_STYLE = "clock_style";
    private static final String KEY_FOCUS_SCALE = "focus_scale";
    private static final String KEY_GLOW = "glow_strength";
    private static final String KEY_APP_SORT = "app_sort";
    private static final String KEY_APP_LABELS = "show_app_labels";
    private static final String KEY_CHANNEL_LOGOS = "show_channel_logos";
    private static final String KEY_AUTO_TUNE = "auto_tune_numbers";
    /** How long after the last typed digit an auto-tuned number tunes. */
    static final long AUTO_TUNE_MS = 3000;
    private static final String KEY_UI_SCALE = "ui_scale";
    private static final String KEY_ACCENT = "accent";
    private static final String KEY_CORNER_RADIUS = "corner_radius";
    private static final String KEY_WALLPAPER = "wallpaper";
    private static final String KEY_WALLPAPER_DIM = "wallpaper_dim";
    private static final String KEY_WALLPAPER_ENABLED = "wallpaper_enabled";
    private static final String KEY_BACKGROUND_BLUR = "background_blur";
    private static final String KEY_TRANSLUCENT = "translucent_panels";
    private static final String KEY_IDLE_CLOCK = "idle_clock_minutes";

    private static final String KEY_TIPS_SEEN = "tips_seen";
    private static final String KEY_RECENT_CHANNELS = "recent_channels";
    private static final int MAX_RECENT_CHANNELS = 12;

    /** SharedPreferences files a backup carries: these settings, AppStore's and the channel lists (FavouriteLists). */
    private static final List<String> BACKUP_FILES = List.of("settings", "apps", "channels");
    private static final String BACKUP_FORMAT = "tvhome-settings";

    private Prefs() {
    }

    /** Null until a theme is picked; Theme.current() falls back to the default. */
    static String themeId(Context context) {
        return getString(prefs(context), KEY_THEME, null);
    }

    static void setThemeId(Context context, String id) {
        prefs(context).edit().putString(KEY_THEME, id).apply();
    }

    static boolean clock24h(Context context) {
        return getBoolean(prefs(context), KEY_CLOCK_24H, false);
    }

    static void setClock24h(Context context, boolean on) {
        putBoolean(context, KEY_CLOCK_24H, on);
    }

    /** App tiles per row, MIN_COLUMNS to MAX_COLUMNS. */
    static int columns(Context context) {
        // 5 columns of 160x90 dp: Android TV's native banner size on this 960 dp-wide screen (DESIGN.md).
        int columns = getInt(prefs(context), KEY_COLUMNS, 5);
        return Math.max(MIN_COLUMNS, Math.min(MAX_COLUMNS, columns));
    }

    static void setColumns(Context context, int columns) {
        prefs(context).edit().putInt(KEY_COLUMNS, columns).apply();
    }

    /** No focus zoom or slide-ins: instant focus changes, for slow boxes or by taste. */
    static boolean reducedMotion(Context context) {
        return getBoolean(prefs(context), KEY_REDUCED_MOTION, false);
    }

    static void setReducedMotion(Context context, boolean on) {
        putBoolean(context, KEY_REDUCED_MOTION, on);
    }

    static boolean showNetwork(Context context) {
        return getBoolean(prefs(context), KEY_NETWORK, true);
    }

    static void setShowNetwork(Context context, boolean on) {
        putBoolean(context, KEY_NETWORK, on);
    }

    // --- Home layout -----------------------------------------------------------------------------

    /** Home sections top to bottom, ids from SECTION_IDS. Hidden ones are left out. */
    static List<String> sections(Context context) {
        List<String> shown = new ArrayList<>();
        for (String id : sectionOrder(context)) {
            if (sectionShown(context, id)) {
                shown.add(id);
            }
        }
        return shown;
    }

    /** Every section id in the user's order, hidden ones included. */
    static List<String> sectionOrder(Context context) {
        List<String> order = new ArrayList<>();
        for (String id : getString(prefs(context), KEY_SECTION_ORDER, "").split(",")) {
            if (SECTION_IDS.contains(id) && !order.contains(id)) {
                order.add(id);
            }
        }
        // A section added in a later version (or every one, with no order saved yet) goes after the
        // section it follows by default.
        for (int i = 0; i < SECTION_IDS.size(); i++) {
            String id = SECTION_IDS.get(i);
            if (!order.contains(id)) {
                order.add(i == 0 ? 0 : order.indexOf(SECTION_IDS.get(i - 1)) + 1, id);
            }
        }
        return order;
    }

    static void setSectionOrder(Context context, List<String> order) {
        prefs(context).edit().putString(KEY_SECTION_ORDER, String.join(",", order)).apply();
    }

    static boolean sectionShown(Context context, String id) {
        // "show_favourites_row" is the key the Favourites switch has always used.
        return getBoolean(prefs(context), "show_" + id + "_row", true);
    }

    static void setSectionShown(Context context, String id, boolean on) {
        putBoolean(context, "show_" + id + "_row", on);
    }

    /** Whether the first-run tips strip on Home has been dismissed; About can show it again. */
    static boolean tipsSeen(Context context) {
        return getBoolean(prefs(context), KEY_TIPS_SEEN, false);
    }

    static void setTipsSeen(Context context, boolean seen) {
        putBoolean(context, KEY_TIPS_SEEN, seen);
    }

    /** Channel numbers tuned from TV Home, newest first, at most 12. */
    static List<String> recentChannels(Context context) {
        return new ArrayList<>(recentChannelTimes(context).keySet());
    }

    /**
     * Channel numbers tuned from TV Home, newest first, each with when it was tuned
     * (System.currentTimeMillis(), 0 for tunes saved before times were kept). Stored as
     * "755@1735300000000,453@...". They are Airtel's, so none on other devices.
     */
    static Map<String, Long> recentChannelTimes(Context context) {
        Map<String, Long> recent = new LinkedHashMap<>();
        if (!AirtelTv.isAirtelBox(context)) {
            return recent;
        }
        for (String item : getString(prefs(context), KEY_RECENT_CHANNELS, "").split(",")) {
            int at = item.indexOf('@');
            String number = at < 0 ? item : item.substring(0, at);
            long time = 0;
            if (at >= 0) {
                try {
                    time = Long.parseLong(item.substring(at + 1));
                } catch (NumberFormatException e) {
                    // an edited entry still counts as tuned, just not when
                }
            }
            if (!number.isEmpty() && !recent.containsKey(number)) {
                recent.put(number, time);
            }
        }
        return recent;
    }

    /** Records a tune: newest first, no duplicates, capped at 12. */
    static void addRecentChannel(Context context, String number) {
        if (number == null || number.isEmpty()) {
            return;
        }
        Map<String, Long> before = recentChannelTimes(context);
        before.remove(number);
        List<String> items = new ArrayList<>();
        items.add(number + '@' + System.currentTimeMillis());
        for (Map.Entry<String, Long> entry : before.entrySet()) {
            if (items.size() == MAX_RECENT_CHANNELS) {
                break;
            }
            items.add(entry.getKey() + '@' + entry.getValue());
        }
        prefs(context).edit().putString(KEY_RECENT_CHANNELS, String.join(",", items)).apply();
    }

    /** "large", "compact" or "hidden". */
    static String clockStyle(Context context) {
        return oneOf(getString(prefs(context), KEY_CLOCK_STYLE, null), "large", "compact", "hidden");
    }

    static void setClockStyle(Context context, String style) {
        prefs(context).edit().putString(KEY_CLOCK_STYLE, style).apply();
    }

    /** "az" (name), "recent" (last opened first) or "most" (most opened first). */
    static String appSort(Context context) {
        return oneOf(getString(prefs(context), KEY_APP_SORT, null), "az", "recent", "most");
    }

    static void setAppSort(Context context, String sort) {
        prefs(context).edit().putString(KEY_APP_SORT, sort).apply();
    }

    /** Show the app name under banner tiles too, not only on icon tiles. */
    static boolean showAppLabels(Context context) {
        return getBoolean(prefs(context), KEY_APP_LABELS, false);
    }

    static void setShowAppLabels(Context context, boolean on) {
        putBoolean(context, KEY_APP_LABELS, on);
    }

    static boolean showChannelLogos(Context context) {
        return getBoolean(prefs(context), KEY_CHANNEL_LOGOS, true);
    }

    static void setShowChannelLogos(Context context, boolean on) {
        putBoolean(context, KEY_CHANNEL_LOGOS, on);
    }

    /**
     * A channel number typed with the digit keys tunes by itself AUTO_TUNE_MS after the last digit
     * (BACK cancels it), instead of waiting for OK. Off by default.
     */
    static boolean autoTuneNumbers(Context context) {
        return getBoolean(prefs(context), KEY_AUTO_TUNE, false);
    }

    static void setAutoTuneNumbers(Context context, boolean on) {
        putBoolean(context, KEY_AUTO_TUNE, on);
    }

    /** Minutes on Home with no key press before the idle clock covers it; 0 (the default) is never. */
    static int idleClockMinutes(Context context) {
        return Math.max(0, Math.min(120, getInt(prefs(context), KEY_IDLE_CLOCK, 0)));
    }

    static void setIdleClockMinutes(Context context, int minutes) {
        prefs(context).edit().putInt(KEY_IDLE_CLOCK, minutes).apply();
    }

    // --- Motion ----------------------------------------------------------------------------------

    /** Focused tile zoom, 1.0 (none) to 1.15. */
    static float focusScale(Context context) {
        return Math.max(1f, Math.min(1.15f, getFloat(prefs(context), KEY_FOCUS_SCALE, 1.10f)));
    }

    static void setFocusScale(Context context, float scale) {
        prefs(context).edit().putFloat(KEY_FOCUS_SCALE, scale).apply();
    }

    /** Focus glow and ambient light strength, 0 to 100. Low (30) unless the user picks another. */
    static int glowStrength(Context context) {
        return Math.max(0, Math.min(100, getInt(prefs(context), KEY_GLOW, 30)));
    }

    static void setGlowStrength(Context context, int strength) {
        prefs(context).edit().putInt(KEY_GLOW, strength).apply();
    }

    // --- Appearance ------------------------------------------------------------------------------

    /** Overall size of Home's text and tiles: 0.9, 1.0 or 1.1. */
    static float uiScale(Context context) {
        return Math.max(0.9f, Math.min(1.1f, getFloat(prefs(context), KEY_UI_SCALE, 1.0f)));
    }

    static void setUiScale(Context context, float scale) {
        prefs(context).edit().putFloat(KEY_UI_SCALE, scale).apply();
    }

    /** The user's accent colour, or 0 for the theme's own. Theme.current() applies it. */
    static int accentOverride(Context context) {
        return getInt(prefs(context), KEY_ACCENT, 0);
    }

    static void setAccentOverride(Context context, int colour) {
        prefs(context).edit().putInt(KEY_ACCENT, colour).apply();
    }

    /** Tile corner radius in dp, or -1 for the theme's own. Theme.current() applies it. */
    static int cornerRadiusOverride(Context context) {
        return getInt(prefs(context), KEY_CORNER_RADIUS, -1);
    }

    static void setCornerRadiusOverride(Context context, int radiusDp) {
        prefs(context).edit().putInt(KEY_CORNER_RADIUS, radiusDp).apply();
    }

    /** One of Wallpaper.IDS; Wallpaper falls back to the theme gradient for anything else. */
    static String wallpaper(Context context) {
        return getString(prefs(context), KEY_WALLPAPER, Wallpaper.GRADIENT);
    }

    static void setWallpaper(Context context, String id) {
        prefs(context).edit().putString(KEY_WALLPAPER, id).apply();
    }

    /** How far the wallpaper is darkened, 0 to 80 %. */
    static int wallpaperDim(Context context) {
        return Math.max(0, Math.min(80, getInt(prefs(context), KEY_WALLPAPER_DIM, 0)));
    }

    static void setWallpaperDim(Context context, int percent) {
        prefs(context).edit().putInt(KEY_WALLPAPER_DIM, percent).apply();
    }

    /** Whether the chosen wallpaper is drawn behind Home; off falls back to the theme gradient. */
    static boolean wallpaperEnabled(Context context) {
        return getBoolean(prefs(context), KEY_WALLPAPER_ENABLED, true);
    }

    static void setWallpaperEnabled(Context context, boolean on) {
        putBoolean(context, KEY_WALLPAPER_ENABLED, on);
    }

    /** Background blur strength: 0 off, 1 soft, 2 strong. Baked once into the wallpaper bitmap. */
    static int backgroundBlur(Context context) {
        return Math.max(0, Math.min(2, getInt(prefs(context), KEY_BACKGROUND_BLUR, 0)));
    }

    static void setBackgroundBlur(Context context, int strength) {
        prefs(context).edit().putInt(KEY_BACKGROUND_BLUR, strength).apply();
    }

    /** Whether cards, rows and tiles let the background show through their surfaces. */
    static boolean translucentPanels(Context context) {
        return getBoolean(prefs(context), KEY_TRANSLUCENT, false);
    }

    static void setTranslucentPanels(Context context, boolean on) {
        putBoolean(context, KEY_TRANSLUCENT, on);
    }

    // --- Backup ----------------------------------------------------------------------------------

    /**
     * Back to the defaults. Favourites and hidden apps are kept (they live in other files), and so
     * are the recent channels and whether the tips were dismissed, which aren't settings.
     */
    static void reset(Context context) {
        String recent = getString(prefs(context), KEY_RECENT_CHANNELS, "");
        boolean tipsSeen = tipsSeen(context);
        prefs(context).edit().clear().putString(KEY_RECENT_CHANNELS, recent).putBoolean(KEY_TIPS_SEEN, tipsSeen)
                .commit();
    }

    /**
     * Every launcher setting, favourite and hidden app as JSON. Each value is tagged with its type
     * ({"int": 5}) because SharedPreferences won't read a float back as an int.
     */
    static String exportJson(Context context) {
        try {
            JSONObject files = new JSONObject();
            for (String name : BACKUP_FILES) {
                JSONObject entries = new JSONObject();
                for (Map.Entry<String, ?> entry : file(context, name).getAll().entrySet()) {
                    JSONObject tagged = tag(entry.getValue());
                    if (tagged != null) {
                        entries.put(entry.getKey(), tagged);
                    }
                }
                files.put(name, entries);
            }
            JSONObject root = new JSONObject();
            root.put("format", BACKUP_FORMAT);
            root.put("version", 1);
            root.put("prefs", files);
            return root.toString(2);
        } catch (JSONException e) {
            throw new IllegalStateException(e); // only thrown for NaN or infinite numbers
        }
    }

    /**
     * Replaces the files present in json with its contents; files it leaves out are untouched.
     * False, with nothing changed, if json is not an export from this launcher.
     */
    static boolean importJson(Context context, String json) {
        Map<String, Map<String, Object>> parsed = new LinkedHashMap<>();
        try {
            JSONObject root = new JSONObject(json);
            if (!BACKUP_FORMAT.equals(root.optString("format"))) {
                return false;
            }
            JSONObject files = root.getJSONObject("prefs");
            for (String name : BACKUP_FILES) {
                JSONObject entries = files.optJSONObject(name);
                if (entries == null) {
                    continue;
                }
                Map<String, Object> values = new LinkedHashMap<>();
                for (Iterator<String> keys = entries.keys(); keys.hasNext(); ) {
                    String key = keys.next();
                    Object value = untag(entries.optJSONObject(key));
                    if (value != null) {
                        values.put(key, value); // an entry this version can't read is left out
                    }
                }
                parsed.put(name, values);
            }
        } catch (JSONException e) {
            return false;
        }
        if (parsed.isEmpty()) {
            return false;
        }
        Map<String, Object> channels = parsed.get("channels");
        if (channels != null && !(channels.get("lists") instanceof String)) {
            // From before channel lists: its Airtel favourites go into the first list.
            Object favourites = channels.get("favourites");
            channels.put("lists", FavouriteLists.withLegacyAirtel(context,
                    favourites instanceof String ? (String) favourites : null));
        }
        for (Map.Entry<String, Map<String, Object>> file : parsed.entrySet()) {
            SharedPreferences.Editor editor = file(context, file.getKey()).edit().clear();
            for (Map.Entry<String, Object> entry : file.getValue().entrySet()) {
                put(editor, entry.getKey(), entry.getValue());
            }
            editor.commit(); // on disk before Home is rebuilt from it
        }
        return true;
    }

    private static JSONObject tag(Object value) throws JSONException {
        JSONObject tagged = new JSONObject();
        if (value instanceof Boolean) {
            tagged.put("bool", value);
        } else if (value instanceof Integer) {
            tagged.put("int", value);
        } else if (value instanceof Long) {
            tagged.put("long", value);
        } else if (value instanceof Float) {
            tagged.put("float", ((Float) value).doubleValue());
        } else if (value instanceof String) {
            tagged.put("string", value);
        } else if (value instanceof Set) {
            JSONArray items = new JSONArray();
            for (Object item : (Set<?>) value) {
                items.put(item);
            }
            tagged.put("set", items);
        } else {
            return null;
        }
        return tagged;
    }

    /** The value of a tagged entry, or null when it isn't one or its tag or value can't be read. */
    private static Object untag(JSONObject tagged) {
        if (tagged == null) {
            return null;
        }
        try {
            if (tagged.has("bool")) {
                return tagged.getBoolean("bool");
            } else if (tagged.has("int")) {
                return tagged.getInt("int");
            } else if (tagged.has("long")) {
                return tagged.getLong("long");
            } else if (tagged.has("float")) {
                float value = (float) tagged.getDouble("float");
                return Float.isInfinite(value) ? null : value;
            } else if (tagged.has("string")) {
                return tagged.getString("string");
            } else if (tagged.has("set")) {
                JSONArray items = tagged.getJSONArray("set");
                Set<String> set = new HashSet<>();
                for (int i = 0; i < items.length(); i++) {
                    set.add(items.getString(i));
                }
                return set;
            }
        } catch (JSONException e) {
            // {"int": "five"} and the like
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static void put(SharedPreferences.Editor editor, String key, Object value) {
        if (value instanceof Boolean) {
            editor.putBoolean(key, (Boolean) value);
        } else if (value instanceof Integer) {
            editor.putInt(key, (Integer) value);
        } else if (value instanceof Long) {
            editor.putLong(key, (Long) value);
        } else if (value instanceof Float) {
            editor.putFloat(key, (Float) value);
        } else if (value instanceof String) {
            editor.putString(key, (String) value);
        } else {
            editor.putStringSet(key, (Set<String>) value);
        }
    }

    // --- Storage ---------------------------------------------------------------------------------

    /** value if it's one of options, else the first option (the default). */
    private static String oneOf(String value, String... options) {
        return Arrays.asList(options).contains(value) ? value : options[0];
    }

    private static void putBoolean(Context context, String key, boolean value) {
        prefs(context).edit().putBoolean(key, value).apply();
    }

    // Readers that return the fallback when the key holds another type, as an edited backup or one
    // from another version can leave behind: SharedPreferences would throw ClassCastException, and
    // Home reads these in onCreate, so it would crash on every start. AppStore and
    // FavouriteChannels read their files through these too.

    static boolean getBoolean(SharedPreferences prefs, String key, boolean fallback) {
        try {
            return prefs.getBoolean(key, fallback);
        } catch (ClassCastException e) {
            return fallback;
        }
    }

    static int getInt(SharedPreferences prefs, String key, int fallback) {
        try {
            return prefs.getInt(key, fallback);
        } catch (ClassCastException e) {
            return fallback;
        }
    }

    static long getLong(SharedPreferences prefs, String key, long fallback) {
        try {
            return prefs.getLong(key, fallback);
        } catch (ClassCastException e) {
            return fallback;
        }
    }

    static float getFloat(SharedPreferences prefs, String key, float fallback) {
        try {
            float value = prefs.getFloat(key, fallback);
            return Float.isNaN(value) ? fallback : value;
        } catch (ClassCastException e) {
            return fallback;
        }
    }

    static String getString(SharedPreferences prefs, String key, String fallback) {
        try {
            return prefs.getString(key, fallback);
        } catch (ClassCastException e) {
            return fallback;
        }
    }

    static Set<String> getStringSet(SharedPreferences prefs, String key, Set<String> fallback) {
        try {
            return prefs.getStringSet(key, fallback);
        } catch (ClassCastException e) {
            return fallback;
        }
    }

    private static SharedPreferences prefs(Context context) {
        return file(context, "settings");
    }

    private static SharedPreferences file(Context context, String name) {
        return context.getSharedPreferences(name, Context.MODE_PRIVATE);
    }
}
