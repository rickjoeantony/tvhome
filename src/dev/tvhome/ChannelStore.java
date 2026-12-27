package dev.tvhome;

import android.content.Context;
import android.database.Cursor;
import android.media.tv.TvContract;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Airtel's channel list from the TV provider, kept in memory for STALE_MS.
 *
 * The first call queries on the calling thread (about 650 rows); after that a stale list is
 * returned at once and reloaded in the background, so Home can call this on every resume.
 */
final class ChannelStore {

    static final String ALL = "All";
    /** Tab for channels Airtel gives no genre. */
    static final String OTHER = "Other";

    private static final long STALE_MS = 10 * 60 * 1000;
    /** An empty list (no READ_TV_LISTINGS, or before Airtel's first sync) is queried again after this. */
    private static final long EMPTY_RETRY_MS = 30 * 1000;
    /** Tab order, most useful first; genres not listed here follow, A to Z, then OTHER. */
    private static final List<String> GENRE_ORDER = Arrays.asList("News", "Entertainment", "Movies",
            "Sports", "Kids", "Music", "Infotainment", "Regional", "Devotional", "Lifestyle",
            "International", "Airtel Special");

    private static List<Channel> channels;
    /** Volatile so peek() can read it without waiting for a query that holds the lock. */
    private static volatile Map<String, Channel> byNumber;
    private static List<String> genres;
    private static long loadedAt;
    private static boolean reloading;
    /** When a query last came back empty; 0 after a non-empty one. */
    private static long emptyAt;

    private ChannelStore() {
    }

    /** Every channel, in channel-number order. Empty without READ_TV_LISTINGS. */
    static synchronized List<Channel> all(Context context) {
        Context app = context.getApplicationContext();
        if (channels == null) {
            if (emptyAt != 0 && SystemClock.elapsedRealtime() - emptyAt < EMPTY_RETRY_MS) {
                return Collections.emptyList();
            }
            List<Channel> loaded = query(app);
            if (loaded.isEmpty()) {
                // Kept briefly: Airtel may publish its list any moment, but each digit typed on Home
                // and each favourite looked up would otherwise query the provider again.
                emptyAt = SystemClock.elapsedRealtime();
                return loaded;
            }
            emptyAt = 0;
            set(loaded);
        }
        if (!reloading && SystemClock.elapsedRealtime() - loadedAt > STALE_MS) {
            reloading = true;
            new Thread(() -> {
                List<Channel> loaded = query(app);
                synchronized (ChannelStore.class) {
                    reloading = false;
                    if (!loaded.isEmpty()) {
                        set(loaded);
                    }
                }
            }, "channels").start();
        }
        return channels;
    }

    /** Warms the cache off the UI thread, e.g. from Home's onCreate. */
    static void preload(Context context) {
        Context app = context.getApplicationContext();
        new Thread(() -> all(app), "channels").start();
    }

    /** Drops the cached list; the next call queries the provider again. */
    static synchronized void refresh() {
        channels = null;
        emptyAt = 0;
    }

    /**
     * The channel with this number from the list already in memory, or null; never queries, so the
     * main thread can call it while a load runs elsewhere.
     */
    static Channel peek(String number) {
        Map<String, Channel> numbers = byNumber;
        return numbers == null ? null : numbers.get(normalize(number));
    }

    /** Whether a channel list has been loaded, so peek() can find names. */
    static boolean loaded() {
        return byNumber != null;
    }

    /** The channel with this number ("0755" finds 755), or null. */
    static Channel find(Context context, String number) {
        all(context);
        synchronized (ChannelStore.class) {
            return byNumber == null ? null : byNumber.get(normalize(number));
        }
    }

    /** Genre names for browser tabs: ALL, then most useful first. */
    static List<String> genres(Context context) {
        all(context);
        synchronized (ChannelStore.class) {
            return genres != null ? genres : Collections.singletonList(ALL);
        }
    }

    /** Channels listed under a tab from genres(), in number order. */
    static List<Channel> inGenre(Context context, String genre) {
        List<Channel> all = all(context);
        if (ALL.equals(genre)) {
            return all;
        }
        List<Channel> matches = new ArrayList<>();
        for (Channel channel : all) {
            if (OTHER.equals(genre) ? channel.genres.isEmpty() : channel.genres.contains(genre)) {
                matches.add(channel);
            }
        }
        return matches;
    }

    /** Channels whose number starts with these digits, in number order. */
    static List<Channel> startingWith(Context context, String digits) {
        String prefix = normalize(digits);
        List<Channel> matches = new ArrayList<>();
        if (prefix.equals("0")) {
            return matches;
        }
        for (Channel channel : all(context)) {
            if (channel.number.startsWith(prefix)) {
                matches.add(channel);
            }
        }
        return matches;
    }

    /**
     * Channels matching every word of the query in their number, name or genre, best match first:
     * exact number, number prefix, name prefix, a word in the name, name contains, then genre.
     */
    static List<Channel> search(Context context, String query) {
        String q = trim(query).toLowerCase(Locale.ROOT);
        if (q.isEmpty()) {
            return Collections.emptyList();
        }
        String[] tokens = q.split("\\s+");
        List<Channel> all = all(context);
        List<Ranked> ranked = new ArrayList<>();
        for (int i = 0; i < all.size(); i++) {
            Channel channel = all.get(i);
            String number = channel.number.toLowerCase(Locale.ROOT);
            String name = channel.name.toLowerCase(Locale.ROOT);
            String genre = channel.genre == null ? "" : channel.genre.toLowerCase(Locale.ROOT);
            boolean matches = true;
            for (String token : tokens) {
                if (!number.contains(token) && !name.contains(token) && !genre.contains(token)) {
                    matches = false;
                    break;
                }
            }
            if (!matches) {
                continue;
            }
            int score;
            if (number.equals(q)) {
                score = 0;
            } else if (number.startsWith(tokens[0])) {
                score = 1;
            } else if (name.startsWith(q)) {
                score = 2;
            } else if (name.startsWith(tokens[0]) || name.contains(" " + q)) {
                score = 3;
            } else if (name.contains(q)) {
                score = 4;
            } else {
                score = 5;
            }
            ranked.add(new Ranked(channel, score, i));
        }
        ranked.sort(Comparator.comparingInt((Ranked r) -> r.score).thenComparingInt(r -> r.order));
        List<Channel> matches = new ArrayList<>(ranked.size());
        for (Ranked r : ranked) {
            matches.add(r.channel);
        }
        return matches;
    }

    private static final class Ranked {
        final Channel channel;
        final int score;
        final int order;

        Ranked(Channel channel, int score, int order) {
            this.channel = channel;
            this.score = score;
            this.order = order;
        }
    }

    /** "Entertainment, Music" -> [Entertainment, Music]. Religious shares the Devotional tab. */
    static List<String> splitGenres(String genre) {
        if (genre == null || genre.trim().isEmpty()) {
            return Collections.emptyList();
        }
        List<String> parts = new ArrayList<>(2);
        for (String part : genre.split(",")) {
            part = part.trim();
            if (part.equalsIgnoreCase("Religious")) {
                part = "Devotional";
            }
            if (!part.isEmpty() && !parts.contains(part)) {
                parts.add(part);
            }
        }
        return parts;
    }

    /** "0755" -> "755"; "000" -> "0". */
    static String normalize(String number) {
        String trimmed = number.trim();
        int start = 0;
        while (start < trimmed.length() - 1 && trimmed.charAt(start) == '0') {
            start++;
        }
        return trimmed.substring(start);
    }

    private static void set(List<Channel> loaded) {
        Map<String, Channel> numbers = new HashMap<>();
        TreeSet<String> others = new TreeSet<>();
        boolean untagged = false;
        for (Channel channel : loaded) {
            numbers.put(channel.number, channel);
            untagged |= channel.genres.isEmpty();
            others.addAll(channel.genres);
        }
        List<String> tabs = new ArrayList<>();
        tabs.add(ALL);
        for (String genre : GENRE_ORDER) {
            if (others.remove(genre)) {
                tabs.add(genre);
            }
        }
        tabs.addAll(others);
        if (untagged) {
            tabs.add(OTHER);
        }
        channels = Collections.unmodifiableList(loaded);
        byNumber = numbers;
        genres = Collections.unmodifiableList(tabs);
        loadedAt = SystemClock.elapsedRealtime();
    }

    private static List<Channel> query(Context context) {
        List<Channel> loaded = new ArrayList<>();
        String[] projection = {TvContract.Channels.COLUMN_DISPLAY_NUMBER,
                TvContract.Channels.COLUMN_DISPLAY_NAME, TvContract.Channels.COLUMN_BROADCAST_GENRE,
                TvContract.Channels.COLUMN_APP_LINK_ICON_URI};
        // The TV provider refuses a selection from apps without ACCESS_ALL_EPG_DATA; filter by URI.
        try (Cursor cursor = context.getContentResolver().query(
                TvContract.buildChannelsUriForInput(AirtelTv.INPUT_ID), projection, null, null, null)) {
            Set<String> seen = new HashSet<>();
            while (cursor != null && cursor.moveToNext()) {
                String number = trim(cursor.getString(0));
                if (!number.isEmpty() && seen.add(number)) {
                    loaded.add(new Channel(number, trim(cursor.getString(1)), trim(cursor.getString(2)),
                            logoUrl(cursor.getString(3))));
                }
            }
        } catch (RuntimeException e) {
            // SecurityException without READ_TV_LISTINGS (granted over adb), or Airtel's provider failing:
            // callers show numbers only.
        }
        loaded.sort(Comparator.comparingLong((Channel channel) -> numeric(channel.number))
                .thenComparing(channel -> channel.number));
        return loaded;
    }

    /** Airtel lists a portrait poster; the same path under LOGO_HD is a transparent 656x416 logo. */
    private static String logoUrl(String icon) {
        if (icon == null || icon.trim().isEmpty()) {
            return null;
        }
        return icon.trim().replace(LogoCache.PORTRAIT_HD, LogoCache.LOGO_HD);
    }

    /** The number's leading digits as a value, so "42" sorts before "100"; no digits sort last. */
    private static long numeric(String number) {
        long value = 0;
        int i = 0;
        for (; i < number.length() && i < 12 && Character.isDigit(number.charAt(i)); i++) {
            value = value * 10 + (number.charAt(i) - '0');
        }
        return i == 0 ? Long.MAX_VALUE : value;
    }

    private static String trim(String text) {
        return text == null ? "" : text.trim();
    }
}
