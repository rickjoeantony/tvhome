package dev.tvhome;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * The user's IPTV sources and TV providers plus their channels: saved sources, channel lists
 * loaded in the background and cached on disk, favourites and recently watched IPTV channels,
 * catch-up guides and streams, and turning a channel into a playable IptvStream. A provider
 * (SunNXT...) is one source whose id is its type, with its sign-in state in an OttSession saved
 * into the source (never in a settings backup). Every method is safe on the main thread except
 * resolve() and programmes(), which may use the network.
 *
 * Sources live in the "iptv" preferences file, never in Prefs, which Settings exports. Each
 * source's channels are cached in files/iptv/&lt;id&gt;.jsonl (a meta line, then one channel per
 * line), read off the main thread on first use; until then channels() is empty and listeners
 * hear when the list arrives. Refreshes run one at a time on a background thread. An M3U
 * source's XMLTV guide is XmltvGuide's, cached beside it in files/iptv/&lt;id&gt;.xmltv.
 */
final class IptvStore {

    /** The group groups() lists, and inGroup() accepts, for channels without a group. */
    static final String NO_GROUP = "Other";

    private static final String PREFS = "iptv";
    private static final long STALE_MS = 12 * 60 * 60 * 1000L;
    /** A stale list found while the launcher runs for days is refreshed at most this often. */
    private static final long AUTO_RETRY_MS = 60 * 60 * 1000L;
    private static final int RECENT_MAX = 30;
    private static final int SEARCH_MAX = 200;
    private static final int TIMEOUT_MS = 60000;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    /** Downloads, one at a time, so two big playlists never fight for memory. */
    private static final ExecutorService NETWORK = Executors.newSingleThreadExecutor(r -> thread(r, "iptv-refresh"));
    /** Cache reads, so a slow refresh never delays what is already on disk. */
    private static final ExecutorService DISK = Executors.newSingleThreadExecutor(r -> thread(r, "iptv-cache"));
    private static final List<Runnable> LISTENERS = new CopyOnWriteArrayList<>();
    private static final Map<String, Lineup> LINEUPS = new HashMap<>();
    /** Refreshes waiting to start, with everyone to tell when they finish. */
    private static final Map<String, List<Consumer<String>>> QUEUED = new HashMap<>();
    /** Refreshes under way: what they fetch with (fetchKey) and who to tell. */
    private static final Map<String, String> RUNNING_KEY = new HashMap<>();
    private static final Map<String, List<Consumer<String>>> RUNNING = new HashMap<>();
    /** TV providers' sign-in state, one per provider source, seeded from the saved source. */
    private static final Map<String, OttSession> SESSIONS = new ConcurrentHashMap<>();

    private static List<IptvSource> sources;
    private static Set<String> favourites;
    private static boolean started;

    private IptvStore() {
    }

    /** One source's channels as loaded, with the lookups built once off the main thread. */
    private static final class Snapshot {
        static final Snapshot EMPTY = new Snapshot(Collections.emptyList(), 0, Collections.emptyList(), "");
        /** What the main thread gets while the disk cache is still being read. */
        static final Snapshot PENDING = new Snapshot(Collections.emptyList(), 0, Collections.emptyList(), "");

        final List<IptvChannel> channels;
        final List<String> groups;
        final Map<String, IptvChannel> byId;
        /** Each name folded by fold(), with a leading space so " word" finds word starts. */
        final String[] names;
        final long updated;
        final List<String> epg;
        final String note;

        Snapshot(List<IptvChannel> channels, long updated, List<String> epg, String note) {
            this.channels = Collections.unmodifiableList(channels);
            this.updated = updated;
            this.epg = epg;
            this.note = note == null ? "" : note;
            Set<String> g = new LinkedHashSet<>();
            boolean ungrouped = false;
            byId = new HashMap<>(channels.size() * 2);
            names = new String[channels.size()];
            for (int i = 0; i < channels.size(); i++) {
                IptvChannel ch = channels.get(i);
                if (ch.group.isEmpty()) {
                    ungrouped = true;
                } else {
                    g.add(ch.group);
                }
                byId.putIfAbsent(ch.id, ch);
                names[i] = " " + fold(ch.name);
            }
            if (ungrouped) {
                g.add(NO_GROUP);
            }
            groups = Collections.unmodifiableList(new ArrayList<>(g));
        }
    }

    private static final class Lineup {
        /** Null until the disk cache has been read. */
        volatile Snapshot snap;
        volatile boolean loading;
        volatile String error;
        volatile long autoRefreshAt;
        boolean cacheQueued;
    }

    // --- Listeners -------------------------------------------------------------------------------

    /** Runs on the main thread whenever channel lists, statuses, sources or favourites change. */
    static void addListener(Runnable listener) {
        LISTENERS.add(listener);
    }

    static void removeListener(Runnable listener) {
        LISTENERS.remove(listener);
    }

    private static void changed() {
        MAIN.post(() -> {
            for (Runnable r : LISTENERS) {
                r.run();
            }
        });
    }

    /**
     * Reads every enabled source's cached channels in the background, then refreshes those older
     * than 12 hours. Never blocks. Home calls it at start; the other methods call it too, so it
     * runs once.
     */
    static void preload(Context c) {
        Context app = c.getApplicationContext();
        synchronized (IptvStore.class) {
            if (started) {
                return;
            }
            started = true;
        }
        DISK.execute(() -> {
            installId(app);
            boolean any = false;
            for (IptvSource s : loadSources(app)) {
                if (s.enabled && (!s.isProvider() || providerUsable(app, s))) {
                    Snapshot snap = readCache(app, s.id, lineup(s.id));
                    any |= !snap.channels.isEmpty();
                    refreshIfStale(app, s.id, lineup(s.id), snap);
                    if (IptvSource.M3U.equals(s.type) && !lineup(s.id).loading) {
                        XmltvGuide.refreshIfStale(app, s.id); // a reload refreshes it anyway
                    }
                }
            }
            if (any) {
                changed();
            }
        });
    }

    // --- Sources ---------------------------------------------------------------------------------

    /** Copies: edit one and pass it to save(). */
    static List<IptvSource> sources(Context c) {
        List<IptvSource> out = new ArrayList<>();
        for (IptvSource s : loadSources(c.getApplicationContext())) {
            out.add(s.copy());
        }
        return out;
    }

    static IptvSource source(Context c, String id) {
        IptvSource s = stored(c.getApplicationContext(), id);
        return s == null ? null : s.copy();
    }

    /**
     * Adds the source, or replaces the one with the same id; a new source gets an id here (set on
     * the object passed in too). A new source, or one whose address, login or headers changed, is
     * refreshed right away; a refresh() call just after joins that one.
     */
    static void save(Context c, IptvSource source) {
        Context app = c.getApplicationContext();
        String id;
        String oldKey = null;
        boolean oldEnabled = false;
        boolean oldExists = false;
        String newKey;
        boolean provider;
        synchronized (IptvStore.class) {
            List<IptvSource> list = new ArrayList<>(loadSources(app));
            if (source.isProvider()) {
                source.id = source.type; // one source per provider, its id is its type
            } else if (source.id == null || source.id.isEmpty()) {
                String fresh;
                do {
                    fresh = "s" + randomId(6);
                } while (indexOf(list, fresh) >= 0);
                source.id = fresh;
            }
            IptvSource saved = source.copy();
            id = saved.id;
            int at = indexOf(list, id);
            IptvSource old = at >= 0 ? list.get(at) : null;
            if (saved.isProvider()) {
                // The session is IptvStore's: a copy read before a renewal or a sign-out never writes its tokens back.
                saved.session = sessionFor(app, id).snapshot();
            }
            if (old != null) {
                oldKey = fetchKey(old);
                oldEnabled = old.enabled;
                oldExists = true;
            }
            provider = saved.isProvider();
            if (at >= 0) {
                list.set(at, saved);
            } else {
                list.add(saved);
            }
            sources = list;
            newKey = fetchKey(saved);
            writeSources(app, list);
        }
        boolean refetch = source.enabled && (!oldExists || !oldEnabled || !newKey.equals(oldKey));
        if (provider) {
            OttProvider p = OttProviders.get(source.type);
            refetch = refetch && p != null && p.ready() && p.signedIn(source, sessionFor(app, id));
        }
        if (refetch) {
            refresh(app, id, null);
        }
        changed();
    }

    static void remove(Context c, String id) {
        Context app = c.getApplicationContext();
        synchronized (IptvStore.class) {
            List<IptvSource> list = new ArrayList<>(loadSources(app));
            int at = indexOf(list, id);
            if (at < 0) {
                return;
            }
            list.remove(at);
            sources = list;
            writeSources(app, list);
            LINEUPS.remove(id);
            Set<String> favs = new LinkedHashSet<>(favs(app));
            favs.removeIf(k -> k.startsWith(id + "/"));
            favourites = favs;
            writeList(app, "favourites", new ArrayList<>(favs));
            Map<String, Long> recent = readRecent(app);
            recent.keySet().removeIf(k -> k.startsWith(id + "/"));
            writeRecent(app, recent);
            SESSIONS.remove(id);
        }
        FavouriteLists.forgetSource(app, id); // outside IptvStore's lock, as FavouriteLists has its own
        prefs(app).edit().remove("stalker." + id).apply();
        StalkerClient.forget(id);
        // After any refresh already running: it finds the source gone and writes nothing more.
        NETWORK.execute(() -> cacheFile(app, id).delete());
        XmltvGuide.forget(app, id);
        changed();
    }

    // --- Channels --------------------------------------------------------------------------------

    /** The source's channels from memory or the disk cache; empty until a refresh has loaded them. */
    static List<IptvChannel> channels(Context c, String sourceId) {
        return snapshot(c, sourceId).channels;
    }

    /** Groups in playlist order; NO_GROUP last when some channels have none. */
    static List<String> groups(Context c, String sourceId) {
        return snapshot(c, sourceId).groups;
    }

    static List<IptvChannel> inGroup(Context c, String sourceId, String group) {
        List<IptvChannel> out = new ArrayList<>();
        boolean none = NO_GROUP.equals(group);
        for (IptvChannel ch : snapshot(c, sourceId).channels) {
            if (ch.group.equals(group) || none && ch.group.isEmpty()) {
                out.add(ch);
            }
        }
        return out;
    }

    /**
     * Channels of every enabled source whose name matches query, best first: the channel number,
     * the whole name, the name's start, a word start, every word as a word start, then anywhere.
     * Case, accents' forms and ᴴᴰ-style letters don't matter (NFKC).
     */
    static List<IptvChannel> search(Context c, String query) {
        return search(c, query, null);
    }

    /** As search(c, query), in one source only (all enabled ones when sourceId is null). */
    static List<IptvChannel> search(Context c, String query, String sourceId) {
        String q = fold(query == null ? "" : query);
        if (q.isEmpty()) {
            return Collections.emptyList();
        }
        String spaced = " " + q;
        String[] words = spaced.substring(1).split(" ");
        for (int i = 0; i < words.length; i++) {
            words[i] = " " + words[i];
        }
        boolean digits = q.matches("\\d+");
        List<List<IptvChannel>> ranks = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            ranks.add(new ArrayList<>());
        }
        for (IptvSource s : loadSources(c.getApplicationContext())) {
            if (!s.enabled || s.isProvider() && !providerUsable(c, s) || sourceId != null && !sourceId.equals(s.id)) {
                continue;
            }
            Snapshot snap = snapshot(c, s.id);
            for (int i = 0; i < snap.names.length; i++) {
                int rank = rank(snap.names[i], snap.channels.get(i).number, q, spaced, words, digits);
                if (rank >= 0) {
                    ranks.get(rank).add(snap.channels.get(i));
                }
            }
        }
        List<IptvChannel> out = new ArrayList<>();
        for (List<IptvChannel> rank : ranks) {
            for (IptvChannel ch : rank) {
                if (out.size() >= SEARCH_MAX) {
                    return out;
                }
                out.add(ch);
            }
        }
        return out;
    }

    private static int rank(String name, String number, String q, String spaced, String[] words, boolean digits) {
        if (digits && number.equals(q)) {
            return 0;
        }
        if (name.length() == spaced.length() && name.equals(spaced)) {
            return 1;
        }
        if (name.startsWith(spaced)) {
            return 2;
        }
        if (name.contains(spaced)) {
            return 3;
        }
        boolean all = words.length > 1;
        for (int i = 0; all && i < words.length; i++) {
            all = name.contains(words[i]);
        }
        if (all) {
            return 4;
        }
        if (digits && number.startsWith(q)) {
            return 5;
        }
        return name.indexOf(q) > 0 ? 6 : -1;
    }

    /** NFKC, lower case, and anything but letters, digits and combining marks as single spaces. */
    static String fold(String s) {
        String t = Normalizer.normalize(s, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(t.length());
        boolean space = true;
        for (int i = 0; i < t.length(); i++) {
            char ch = t.charAt(i);
            int type = Character.getType(ch);
            // Tamil and Devanagari vowel signs are marks, not letters; they belong to the word.
            if (Character.isLetterOrDigit(ch) || type == Character.NON_SPACING_MARK
                    || type == Character.COMBINING_SPACING_MARK || type == Character.ENCLOSING_MARK
                    || Character.isSurrogate(ch)) {
                sb.append(ch);
                space = false;
            } else if (!space) {
                sb.append(' ');
                space = true;
            }
        }
        int end = sb.length();
        return end > 0 && sb.charAt(end - 1) == ' ' ? sb.substring(0, end - 1) : sb.toString();
    }

    /** The channel with this IptvChannel.key(), or null (also while its source's list loads). */
    static IptvChannel find(Context c, String key) {
        int slash = key == null ? -1 : key.indexOf('/');
        if (slash <= 0) {
            return null;
        }
        return snapshot(c, key.substring(0, slash)).byId.get(key.substring(slash + 1));
    }

    /** Guide URLs: the source's own (comma-separated), else what the playlist or the Xtream panel names. */
    static List<String> epgUrls(Context c, String sourceId) {
        IptvSource s = stored(c.getApplicationContext(), sourceId);
        if (s != null && !s.epgUrl.trim().isEmpty()) {
            List<String> out = new ArrayList<>();
            for (String u : s.epgUrl.split(",")) {
                if (!u.trim().isEmpty()) {
                    out.add(u.trim());
                }
            }
            return out;
        }
        return snapshot(c, sourceId).epg;
    }

    /**
     * Loads the source's channels again in the background; done runs on the main thread with null
     * on success or a short error for the user ("Portal rejected the MAC address").
     */
    static void refresh(Context c, String sourceId, Consumer<String> done) {
        Context app = c.getApplicationContext();
        preload(app);
        IptvSource providerSource = stored(app, sourceId);
        if (providerSource != null && providerSource.isProvider()) {
            String why = providerUnavailable(app, providerSource);
            if (why != null) {
                if (done != null) {
                    MAIN.post(() -> done.accept(why));
                }
                return;
            }
        }
        synchronized (IptvStore.class) {
            List<Consumer<String>> waiting = QUEUED.get(sourceId);
            IptvSource s = stored(app, sourceId);
            if (waiting == null && s != null && fetchKey(s).equals(RUNNING_KEY.get(sourceId))) {
                // save() just started this one with the same settings.
                waiting = RUNNING.get(sourceId);
            }
            if (waiting != null) {
                if (done != null) {
                    waiting.add(done);
                }
                return;
            }
            waiting = new ArrayList<>();
            if (done != null) {
                waiting.add(done);
            }
            QUEUED.put(sourceId, waiting);
            lineup(sourceId).loading = true;
        }
        changed();
        NETWORK.execute(() -> {
            synchronized (IptvStore.class) {
                IptvSource s = stored(app, sourceId);
                List<Consumer<String>> mine = QUEUED.remove(sourceId);
                RUNNING.put(sourceId, mine == null ? new ArrayList<>() : mine);
                RUNNING_KEY.put(sourceId, s == null ? "" : fetchKey(s));
            }
            String error = load(app, sourceId);
            List<Consumer<String>> callbacks;
            synchronized (IptvStore.class) {
                callbacks = RUNNING.remove(sourceId);
                RUNNING_KEY.remove(sourceId);
                lineup(sourceId).loading = QUEUED.containsKey(sourceId);
            }
            MAIN.post(() -> {
                for (Consumer<String> cb : callbacks) {
                    cb.accept(error);
                }
                for (Runnable r : LISTENERS) {
                    r.run();
                }
            });
        });
    }

    /** One line for Settings: "649 channels, updated 5 min ago", "Loading..." or the last error. */
    static String status(Context c, String sourceId) {
        IptvSource source = stored(c.getApplicationContext(), sourceId);
        if (source != null && source.isProvider()) {
            OttProvider p = OttProviders.get(source.type);
            if (p != null) {
                if (!p.ready()) {
                    return "Coming soon";
                }
                if (!p.signedIn(source, sessionFor(c.getApplicationContext(), source.id))) {
                    return "Not signed in";
                }
            }
        }
        Lineup l = lineup(sourceId);
        Snapshot s = snapshot(c, sourceId);
        String count = count(s.channels.size());
        if (l.loading || s == Snapshot.PENDING) {
            return s.channels.isEmpty() ? "Loading..." : "Updating " + count + "...";
        }
        String error = l.error;
        if (error != null) {
            return s.channels.isEmpty() ? error : error + " (showing " + count + " saved earlier)";
        }
        if (s.updated == 0) {
            return "Not loaded yet";
        }
        String line = count + ", updated " + ago(s.updated);
        return s.note.isEmpty() ? line : line + ", " + s.note;
    }

    /** True while the source's channel list loads or updates: when status() says "Loading..." or "Updating...". */
    static boolean loading(Context c, String sourceId) {
        IptvSource source = stored(c.getApplicationContext(), sourceId);
        if (source != null && providerUnavailable(c.getApplicationContext(), source) != null) {
            return false;
        }
        return lineup(sourceId).loading || snapshot(c, sourceId) == Snapshot.PENDING;
    }

    /** Days of catch-up the channel offers (its catchup-days, or the provider's); 0 when none. */
    static int catchupDays(Context c, IptvChannel channel) {
        if (channel == null) {
            return 0;
        }
        Context app = c.getApplicationContext();
        IptvSource s = stored(app, channel.sourceId);
        if (s == null) {
            return 0;
        }
        OttProvider p = OttProviders.get(s.type);
        if (p != null) {
            return providerUsable(c, s) ? Math.max(0, p.catchupDays(s, channel)) : 0;
        }
        return Catchup.days(channel);
    }

    /**
     * Worker thread only: the channel's guide for the day starting at dayStart (local midnight),
     * oldest first; empty when the source has no guide.
     */
    static List<Programme> programmes(Context c, IptvChannel channel, long dayStart) throws IOException {
        Context app = c.getApplicationContext();
        IptvSource s = channel == null ? null : stored(app, channel.sourceId);
        if (s == null) {
            throw new IOException("This channel's source was removed");
        }
        OttProvider p = OttProviders.get(s.type);
        if (p != null) {
            if (!p.ready()) {
                throw p.comingSoon();
            }
            OttSession session = sessionFor(app, s.id);
            if (!p.signedIn(s, session)) {
                throw new IOException("Sign in to " + p.brand() + " in Settings > TV providers");
            }
            try {
                return p.programmes(s, session, channel, dayStart);
            } catch (IOException | RuntimeException e) {
                throw shown(e, s);
            }
        }
        if (IptvSource.XTREAM.equals(s.type)) {
            try {
                XtreamClient x = XtreamClient.forSource(s);
                x.login();
                return x.programmes(channel.id, dayStart, Catchup.days(channel));
            } catch (IOException | RuntimeException e) {
                throw shown(e, s);
            }
        }
        if (IptvSource.STALKER.equals(s.type)) {
            StalkerClient st = stalker(app, s);
            try {
                return st.programmes(channel, dayStart);
            } finally {
                saveSession(app, s, st);
            }
        }
        if (IptvSource.M3U.equals(s.type)) {
            try {
                return XmltvGuide.programmes(app, s, channel, dayStart);
            } catch (IOException | RuntimeException e) {
                throw shown(e, s);
            }
        }
        return Collections.emptyList();
    }

    /** Worker thread only: a catch-up stream from start to end (milliseconds), seekable within it. */
    static IptvStream resolve(Context c, IptvChannel channel, long start, long end) throws IOException {
        Context app = c.getApplicationContext();
        installId(app);
        IptvSource s = channel == null ? null : stored(app, channel.sourceId);
        if (s == null) {
            throw new IOException("This channel's source was removed");
        }
        OttProvider p = OttProviders.get(s.type);
        if (p != null) {
            if (!p.ready()) {
                throw p.comingSoon();
            }
            OttSession session = sessionFor(app, s.id);
            if (!p.signedIn(s, session)) {
                throw new IOException("Sign in to " + p.brand() + " in Settings > TV providers");
            }
            try {
                return p.resolve(s, session, channel, start, end);
            } catch (IOException | RuntimeException e) {
                throw shown(e, s);
            }
        }
        Map<String, String> headers = new LinkedHashMap<>();
        IptvHttp.putHeader(headers, "User-Agent", UserAgents.forTemplate(UserAgents.DEFAULT, null));
        Map<String, String> props = new LinkedHashMap<>(channel.props);
        String url;
        if (IptvSource.XTREAM.equals(s.type)) {
            XtreamClient x = XtreamClient.forSource(s);
            try {
                x.login();
            } catch (IOException e) {
                throw shown(e, s);
            }
            url = Catchup.xcUrl(x.streamBase, x.user, x.pass, channel.id, start, end, x.timezone);
            IptvHttp.putHeaders(headers, UserAgents.sourceHeaders(s, true));
        } else if (IptvSource.STALKER.equals(s.type)) {
            StalkerClient st = stalker(app, s);
            try {
                url = st.archiveLink(channel, start, end);
            } catch (IOException e) {
                throw new IOException(message(e, s));
            } finally {
                saveSession(app, s, st);
            }
            IptvHttp.putHeaders(headers, st.streamHeaders());
            props.remove(StalkerClient.NEEDS_LINK);
        } else {
            url = Catchup.url(channel, start, end, System.currentTimeMillis());
            IptvHttp.putHeaders(headers, UserAgents.sourceHeaders(s, true));
        }
        IptvHttp.putHeaders(headers, channel.headers);
        return new IptvStream(channel, url, headers, props);
    }

    /** Worker thread only: the URL and headers to play now (a Stalker portal makes a fresh link). */
    static IptvStream resolve(Context c, IptvChannel channel) throws IOException {
        Context app = c.getApplicationContext();
        installId(app);
        IptvSource s = channel == null ? null : stored(app, channel.sourceId);
        if (s == null) {
            throw new IOException("This channel's source was removed");
        }
        OttProvider p = OttProviders.get(s.type);
        if (p != null) {
            if (!p.ready()) {
                throw p.comingSoon();
            }
            OttSession session = sessionFor(app, s.id);
            if (!p.signedIn(s, session)) {
                throw new IOException("Sign in to " + p.brand() + " in Settings > TV providers");
            }
            try {
                return p.resolve(s, session, channel);
            } catch (IOException | RuntimeException e) {
                throw shown(e, s);
            }
        }
        Map<String, String> headers = new LinkedHashMap<>();
        IptvHttp.putHeader(headers, "User-Agent", UserAgents.forTemplate(UserAgents.DEFAULT, null));
        Map<String, String> props = new LinkedHashMap<>(channel.props);
        String url = channel.url;
        if (IptvSource.STALKER.equals(s.type)) {
            StalkerClient st = stalker(app, s);
            try {
                url = st.link(channel);
            } catch (IOException e) {
                throw new IOException(message(e, s));
            } finally {
                saveSession(app, s, st);
            }
            IptvHttp.putHeaders(headers, st.streamHeaders());
            props.remove(StalkerClient.NEEDS_LINK);
        } else {
            IptvHttp.putHeaders(headers, UserAgents.sourceHeaders(s, true));
        }
        IptvHttp.putHeaders(headers, channel.headers);
        return new IptvStream(channel, url, headers, props);
    }

    // --- TV providers ----------------------------------------------------------------------------

    /** The provider's saved source, or a new one with its id and type set (not saved yet). */
    static IptvSource providerSource(Context c, OttProvider p) {
        IptvSource s = source(c, p.type());
        if (s != null) {
            return s;
        }
        s = new IptvSource();
        s.id = p.type();
        s.type = p.type();
        return s;
    }

    /** True when the provider works and its saved source is signed in. */
    static boolean providerUsable(Context c, IptvSource s) {
        if (s == null) {
            return false;
        }
        OttProvider p = OttProviders.get(s.type);
        if (p == null || !p.ready()) {
            return false;
        }
        Context app = c.getApplicationContext();
        return p.signedIn(s, sessionFor(app, s.id));
    }

    /** One line for Settings: "Coming soon", "Not signed in" or the channel list status. */
    static String providerStatus(Context c, OttProvider p) {
        Context app = c.getApplicationContext();
        if (!p.ready()) {
            return "Coming soon";
        }
        IptvSource s = source(app, p.type());
        if (s == null || !p.signedIn(s, sessionFor(app, p.type()))) {
            return "Not signed in";
        }
        return status(app, p.type());
    }

    /** The provider's current device list link, or "" when it sent none. Never saved. */
    static String providerHelpUrl(Context c, OttProvider p) {
        String url = sessionFor(c.getApplicationContext(), p.type()).helpUrl;
        return url == null ? "" : url;
    }

    /** Saves the account and password (for password sign-ins) and signs in; throws on failure. */
    static void providerLogin(Context c, OttProvider p, String account, String password) throws IOException {
        Context app = c.getApplicationContext();
        String acc = account == null ? "" : account.trim();
        if (p.accountLabel() != null && acc.isEmpty()) {
            throw new IOException("Enter the " + p.accountLabel().toLowerCase(Locale.ROOT));
        }
        if (password == null || password.isEmpty()) {
            throw new IOException("Enter the " + p.secretLabel().toLowerCase(Locale.ROOT));
        }
        IptvSource existing = source(app, p.type());
        IptvSource attempt = existing != null ? existing : new IptvSource();
        attempt.id = p.type();
        attempt.type = p.type();
        attempt.username = acc;
        OttSession session = sessionFor(app, p.type());
        try {
            p.signIn(attempt, session, password);
        } catch (IOException e) {
            throw new IOException(message(e, attempt));
        }
        attempt.username = acc;
        attempt.password = storesPassword(p.signInMethod()) ? password : "";
        attempt.session = session.snapshot();
        save(c, attempt);
        refresh(app, p.type(), null);
        changed();
    }

    /** MOBILE_OTP: asks the provider to text a code to account and saves the account. */
    static void providerSendOtp(Context c, OttProvider p, String account) throws IOException {
        Context app = c.getApplicationContext();
        if (p.signInMethod() != OttProvider.SignIn.MOBILE_OTP) {
            throw new IOException(p.brand() + " doesn't sign in with an OTP");
        }
        String acc = account == null ? "" : account.trim();
        if (acc.isEmpty()) {
            throw new IOException("Enter the " + p.accountLabel().toLowerCase(Locale.ROOT));
        }
        IptvSource existing = source(app, p.type());
        IptvSource attempt = existing != null ? existing : new IptvSource();
        attempt.id = p.type();
        attempt.type = p.type();
        attempt.username = acc;
        OttSession session = sessionFor(app, p.type());
        try {
            p.sendOtp(attempt, session);
        } catch (IOException e) {
            throw new IOException(message(e, attempt));
        }
        attempt.password = "";
        attempt.session = session.snapshot();
        save(c, attempt);
        changed();
    }

    /** MOBILE_OTP: verifies the code for the saved account. */
    static void providerVerifyOtp(Context c, OttProvider p, String code) throws IOException {
        providerVerifyOtp(c, p, null, code);
    }

    /** Saves a provider session built outside the normal sign-in flow and loads its channels. */
    static void providerImportSession(Context c, OttProvider p, String account, Map<String, String> values)
            throws IOException {
        Context app = c.getApplicationContext();
        if (p == null) {
            throw new IOException("No such TV provider");
        }
        if (values == null || values.isEmpty()) {
            throw new IOException("The session is empty");
        }
        IptvSource attempt = source(app, p.type());
        if (attempt == null) {
            attempt = new IptvSource();
        }
        attempt.id = p.type();
        attempt.type = p.type();
        attempt.username = account == null ? "" : account.trim();
        attempt.password = "";
        attempt.session = new LinkedHashMap<>(values);
        if (!p.signedIn(attempt, new OttSession(values, null))) {
            throw new IOException("The session is missing " + p.brand() + " sign-in values");
        }
        // The session every thread already holds takes the new values, so none writes the old ones back.
        sessionFor(app, p.type()).replace(values);
        save(c, attempt);
        refresh(app, p.type(), null);
        changed();
    }

    /** MOBILE_OTP: verifies the code, with account when the caller has it. */
    static void providerVerifyOtp(Context c, OttProvider p, String account, String code) throws IOException {
        Context app = c.getApplicationContext();
        if (p.signInMethod() != OttProvider.SignIn.MOBILE_OTP) {
            throw new IOException(p.brand() + " doesn't sign in with an OTP");
        }
        String acc = account == null ? "" : account.trim();
        IptvSource existing = source(app, p.type());
        if (acc.isEmpty() && existing != null) {
            acc = existing.username.trim();
        }
        if (acc.isEmpty()) {
            throw new IOException("Enter the mobile number and send an OTP first");
        }
        String otp = code == null ? "" : code.trim();
        if (otp.isEmpty()) {
            throw new IOException("Enter the " + p.secretLabel().toLowerCase(Locale.ROOT));
        }
        IptvSource attempt = existing != null ? existing : new IptvSource();
        attempt.id = p.type();
        attempt.type = p.type();
        attempt.username = acc;
        OttSession session = sessionFor(app, p.type());
        try {
            p.signIn(attempt, session, otp);
        } catch (IOException e) {
            throw new IOException(message(e, attempt));
        }
        attempt.username = acc;
        attempt.password = "";
        attempt.session = session.snapshot();
        save(c, attempt);
        refresh(app, p.type(), null);
        changed();
    }

    /**
     * Signs out and forgets the provider's session; keeps its saved account and languages. May wait
     * for a token renewal under way, so not on the main thread.
     */
    static void providerLogout(Context c, OttProvider p) {
        Context app = c.getApplicationContext();
        IptvSource s = stored(app, p.type());
        OttSession session = sessionFor(app, p.type());
        if (s != null) {
            try {
                p.signOut(s, session);
            } catch (IOException ignored) {
                // Forget the session locally even when the provider can't be told.
            }
        }
        // Closed rather than cleared: a refresh still running can't save tokens or sign back in.
        session.close();
        SESSIONS.remove(p.type(), session);
        changed();
    }

    /** Saves the provider's account (mobile number or email) without signing in. */
    static void providerSetAccount(Context c, OttProvider p, String account) {
        Context app = c.getApplicationContext();
        IptvSource s = providerSource(c, p);
        s.username = account == null ? "" : account.trim();
        save(c, s);
        changed();
    }

    /** Saves the provider's channel languages (comma-separated, in order; "" means all). */
    static void providerSetLanguages(Context c, OttProvider p, String languages) {
        Context app = c.getApplicationContext();
        IptvSource s = providerSource(c, p);
        s.languages = languages == null ? "" : languages.trim();
        save(c, s);
        changed();
    }

    private static boolean storesPassword(OttProvider.SignIn method) {
        return method == OttProvider.SignIn.EMAIL_PASSWORD || method == OttProvider.SignIn.MOBILE_PASSWORD
                || method == OttProvider.SignIn.ACCOUNT_PASSWORD;
    }

    /** "Coming soon" or "Not signed in" for a provider that can't be used yet; null when usable. */
    private static String providerUnavailable(Context app, IptvSource s) {
        OttProvider p = OttProviders.get(s.type);
        if (p == null) {
            return null;
        }
        if (!p.ready()) {
            return "Coming soon";
        }
        if (!p.signedIn(s, sessionFor(app, s.id))) {
            return "Not signed in";
        }
        return null;
    }

    /** One session per provider source, seeded from the saved source and saved back on change. */
    private static OttSession sessionFor(Context app, String sourceId) {
        OttSession existing = SESSIONS.get(sourceId);
        if (existing != null) {
            return existing;
        }
        IptvSource stored = stored(app, sourceId);
        Map<String, String> initial = stored == null ? Collections.emptyMap()
                : new LinkedHashMap<>(stored.session);
        OttSession created = new OttSession(initial, values -> persistSession(app, sourceId, values));
        OttSession previous = SESSIONS.putIfAbsent(sourceId, created);
        return previous != null ? previous : created;
    }

    /** Runs while the session's lock is held, so only IptvStore.class is taken here. */
    private static void persistSession(Context app, String sourceId, Map<String, String> values) {
        synchronized (IptvStore.class) {
            List<IptvSource> list = new ArrayList<>(loadSources(app));
            int at = indexOf(list, sourceId);
            if (at < 0) {
                return;
            }
            IptvSource s = list.get(at);
            s.session = new LinkedHashMap<>(values);
            sources = list;
            writeSources(app, list);
        }
    }

    // --- Favourites and recent -------------------------------------------------------------------

    /**
     * The IPTV and provider channel keys in the first of the user's lists (FavouriteLists), in its
     * order; a signed-out TV provider's stay saved but are left out until it signs in.
     */
    static List<String> favourites(Context c) {
        Context app = c.getApplicationContext();
        List<String> keys = new ArrayList<>();
        for (String item : FavouriteLists.first(app).items) {
            if (FavouriteLists.isKey(item)) {
                keys.add(item);
            }
        }
        return playable(app, keys);
    }

    /** Whether the first of the user's lists holds the channel. */
    static boolean isFavourite(Context c, String key) {
        return FavouriteLists.first(c).items.contains(key);
    }

    /** Adds the channel at the end of the first list, or removes it. */
    static void toggleFavourite(Context c, String key) {
        Context app = c.getApplicationContext();
        FavouriteLists.toggle(app, FavouriteLists.first(app).id, key);
        changed();
    }

    /** The favourites saved here before lists, which FavouriteLists reads once to make the first list. */
    static synchronized List<String> legacyFavourites(Context c) {
        return new ArrayList<>(favs(c.getApplicationContext()));
    }

    /** The player calls this when a channel starts playing. */
    static void noteWatched(Context c, String key) {
        Context app = c.getApplicationContext();
        // The Airtel channel last tuned at the time, so playedSinceAirtel can tell which came later.
        prefs(app).edit().putString("recent_airtel", AirtelTv.lastChannel(app)).apply();
        synchronized (IptvStore.class) {
            Map<String, Long> recent = readRecent(app);
            recent.remove(key);
            Map<String, Long> next = new LinkedHashMap<>();
            next.put(key, System.currentTimeMillis());
            for (Map.Entry<String, Long> e : recent.entrySet()) {
                if (next.size() < RECENT_MAX) {
                    next.put(e.getKey(), e.getValue());
                }
            }
            writeRecent(app, next);
        }
        changed();
    }

    /** Recently watched channel keys, newest first; like favourites(), none of a signed-out provider. */
    static List<String> recent(Context c) {
        Context app = c.getApplicationContext();
        List<String> keys;
        synchronized (IptvStore.class) {
            keys = new ArrayList<>(readRecent(app).keySet());
        }
        return playable(app, keys);
    }

    /**
     * The channel played last, if no Airtel channel was tuned from TV Home since; else null.
     * shortcut: tuning the same Airtel channel again after it isn't noticed; a tune time kept by
     * AirtelTv would settle it.
     */
    static String playedSinceAirtel(Context c) {
        Context app = c.getApplicationContext();
        List<String> recent = recent(app);
        boolean since = AirtelTv.lastChannel(app).equals(Prefs.getString(prefs(app), "recent_airtel", null));
        return since && !recent.isEmpty() ? recent.get(0) : null;
    }

    /** keys without those of TV providers that aren't signed in, whose channels can't play. */
    private static List<String> playable(Context app, List<String> keys) {
        Set<String> signedOut = new HashSet<>();
        for (IptvSource s : loadSources(app)) {
            if (s.isProvider() && !providerUsable(app, s)) {
                signedOut.add(s.id + "/");
            }
        }
        if (!signedOut.isEmpty()) {
            keys.removeIf(k -> signedOut.contains(k.substring(0, k.indexOf('/') + 1)));
        }
        return keys;
    }

    /** When the channel last started playing (System.currentTimeMillis()), or 0 if never. */
    static synchronized long watchedAt(Context c, String key) {
        Long at = readRecent(c.getApplicationContext()).get(key);
        return at == null ? 0 : at;
    }

    // --- Loading ---------------------------------------------------------------------------------

    private static Snapshot snapshot(Context c, String sourceId) {
        if (sourceId == null) {
            return Snapshot.EMPTY;
        }
        Context app = c.getApplicationContext();
        preload(app);
        Lineup l = lineup(sourceId);
        Snapshot s = l.snap;
        if (s == null) {
            if (Looper.myLooper() != Looper.getMainLooper()) {
                return readCache(app, sourceId, l);
            }
            synchronized (IptvStore.class) {
                if (l.cacheQueued) {
                    return Snapshot.PENDING;
                }
                l.cacheQueued = true;
            }
            DISK.execute(() -> {
                if (!readCache(app, sourceId, l).channels.isEmpty()) {
                    changed();
                }
            });
            return Snapshot.PENDING;
        }
        refreshIfStale(app, sourceId, l, s);
        return s;
    }

    /** A launcher runs for days: a list past 12 hours old refreshes itself, at most hourly. */
    private static void refreshIfStale(Context app, String sourceId, Lineup l, Snapshot s) {
        long now = System.currentTimeMillis();
        if (Math.abs(now - s.updated) < STALE_MS || l.loading || now - l.autoRefreshAt < AUTO_RETRY_MS) {
            return;
        }
        IptvSource source = stored(app, sourceId);
        if (source != null && source.enabled && (!source.isProvider() || providerUsable(app, source))) {
            l.autoRefreshAt = now;
            refresh(app, sourceId, null);
        }
    }

    private static Snapshot readCache(Context app, String sourceId, Lineup l) {
        synchronized (l) {
            if (l.snap == null) {
                l.snap = readFile(cacheFile(app, sourceId), sourceId);
            }
            return l.snap;
        }
    }

    /** Fetches and caches one source; null on success, else the error to show. */
    private static String load(Context app, String sourceId) {
        IptvSource s = stored(app, sourceId);
        if (s == null) {
            return "This source was removed";
        }
        installId(app);
        Lineup l = lineup(sourceId);
        try {
            Snapshot fresh = fetch(app, s);
            Snapshot old = readCache(app, sourceId, l);
            if (fresh.channels.isEmpty() && !old.channels.isEmpty()) {
                throw new IOException("The source sent no channels this time");
            }
            if (stored(app, sourceId) == null) {
                return "This source was removed";
            }
            writeCache(app, sourceId, fresh);
            synchronized (l) {
                l.snap = fresh;
            }
            l.error = null;
            if (IptvSource.M3U.equals(s.type) && (!fresh.epg.isEmpty() || !s.epgUrl.trim().isEmpty())) {
                XmltvGuide.refresh(app, sourceId, true); // new channels need their programmes
            }
            return null;
        } catch (IOException | RuntimeException e) {
            String msg = e instanceof IOException ? message(e, s)
                    : "Could not read this source (" + e.getClass().getSimpleName() + ")";
            l.error = msg;
            readCache(app, sourceId, l);
            return msg;
        } catch (OutOfMemoryError e) {
            l.error = "This playlist is too big for the TV's memory";
            return l.error;
        }
    }

    private static Snapshot fetch(Context app, IptvSource s) throws IOException {
        long now = System.currentTimeMillis();
        switch (s.type) {
            case IptvSource.XTREAM:
                return xtream(s, now);
            case IptvSource.STALKER:
                StalkerClient st = stalker(app, s);
                try {
                    List<IptvChannel> list = st.channels(s.id, s.adult);
                    String expiry = st.expiry();
                    return new Snapshot(list, now, Collections.emptyList(), expiry.isEmpty() ? "" : "expires " + expiry);
                } finally {
                    saveSession(app, s, st);
                }
            default:
                OttProvider provider = OttProviders.get(s.type);
                if (provider != null) {
                    if (!provider.ready()) {
                        throw provider.comingSoon();
                    }
                    OttSession session = sessionFor(app, s.id);
                    if (!provider.signedIn(s, session)) {
                        throw new IOException("Sign in to " + provider.brand() + " in Settings > TV providers");
                    }
                    List<IptvChannel> list = provider.channels(s, session);
                    String note = provider.note(s, session);
                    return new Snapshot(list, now, Collections.emptyList(), note);
                }
                boolean getPhp = XtreamClient.isGetPhp(s.url);
                if (getPhp && s.liveOnly) {
                    // player_api gives proper categories and HLS links and skips the VOD rows; when
                    // a panel turned it off, get.php still works as a plain playlist.
                    try {
                        return xtream(s, now);
                    } catch (XtreamClient.AccountError e) {
                        throw e;
                    } catch (IOException e) {
                        // Fall through to the playlist.
                    }
                }
                return m3u(s, getPhp, now);
        }
    }

    private static Snapshot xtream(IptvSource s, long now) throws IOException {
        XtreamClient x = XtreamClient.forSource(s);
        x.login();
        return new Snapshot(x.live(s.id), now, Collections.singletonList(x.xmltvUrl()), x.note());
    }

    private static Snapshot m3u(IptvSource s, boolean xtreamIds, long now) throws IOException {
        String url = s.url.trim();
        if (!url.contains("://")) {
            url = "http://" + url;
        }
        try (IptvHttp.Response r = IptvHttp.open(url, UserAgents.sourceHeaders(s, false), TIMEOUT_MS)) {
            if (r.code >= 400) {
                throw new IOException(r.code == 401 || r.code == 403 || r.code == 404
                        ? "Server refused the playlist (HTTP " + r.code + "): check the address, login or User-Agent"
                        : IptvHttp.statusText(r.code));
            }
            M3uParser parser = new M3uParser(s.id, r.url, s.liveOnly);
            parser.xtreamIds = xtreamIds;
            M3uParser.Result result = parser.parse(r.reader());
            if (result.channels.isEmpty() && result.skipped > 0 && s.liveOnly) {
                throw new IOException("This playlist has only movies and series, no live channels");
            }
            return new Snapshot(result.channels, now, result.epgUrls, "");
        }
    }

    private static StalkerClient stalker(Context app, IptvSource s) throws IOException {
        String endpoint = null;
        String token = null;
        try {
            JSONObject saved = new JSONObject(prefs(app).getString("stalker." + s.id, "{}"));
            if (IptvChannel.str(saved, "key").equals(StalkerClient.hex("SHA-256", StalkerClient.fingerprint(s)))) {
                endpoint = IptvChannel.str(saved, "endpoint");
                token = IptvChannel.str(saved, "token");
            }
        } catch (JSONException ignored) {
            // Start a new session.
        }
        return StalkerClient.forSource(s, endpoint, token);
    }

    /** Keeps the portal's endpoint and token, so the next start skips discovery. */
    private static void saveSession(Context app, IptvSource s, StalkerClient st) {
        if (st.endpoint() == null) {
            return;
        }
        try {
            String value = new JSONObject().put("key", StalkerClient.hex("SHA-256", st.fingerprint))
                    .put("endpoint", st.endpoint()).put("token", st.token() == null ? "" : st.token()).toString();
            SharedPreferences p = prefs(app);
            if (!value.equals(p.getString("stalker." + s.id, null))) {
                p.edit().putString("stalker." + s.id, value).apply();
            }
        } catch (JSONException ignored) {
            // Not saved; the next start discovers again.
        }
    }

    /** A short reason without URLs, passwords, phone numbers or markup, which exception messages can carry. */
    static String message(Throwable e, IptvSource s) {
        if (e instanceof UnknownHostException) {
            return "Can't find the server (no internet, or a wrong address)";
        }
        if (e instanceof SocketTimeoutException) {
            return "The server did not answer in time";
        }
        if (e instanceof ConnectException || e instanceof NoRouteToHostException) {
            return "Can't connect to the server";
        }
        if (e instanceof javax.net.ssl.SSLException) {
            return "Secure connection to the server failed";
        }
        if (e instanceof FileNotFoundException) {
            return "Not found on the server";
        }
        if (e instanceof java.util.zip.ZipException) {
            return "The download is damaged (bad gzip or zip data)";
        }
        String m = e.getMessage();
        if (e instanceof java.io.EOFException || m != null && m.startsWith("unexpected end of stream")) {
            // nginx's 444, which Xtream panels use to drop clients they refuse.
            return "The server closed the connection";
        }
        if (m == null || m.isEmpty() || m.length() > 240 || OttProviders.personal(m)
                || !s.password.isEmpty() && m.contains(s.password)) {
            return "Network error (" + e.getClass().getSimpleName() + ")";
        }
        return m;
    }

    /** For the player and guide, which show the message as it is: message()'s short form. */
    private static IOException shown(Throwable e, IptvSource s) {
        return new IOException(e instanceof IOException ? message(e, s)
                : "Could not read this source (" + e.getClass().getSimpleName() + ")");
    }

    // --- Disk ------------------------------------------------------------------------------------

    private static File cacheFile(Context app, String sourceId) {
        return new File(new File(app.getFilesDir(), "iptv"), sourceId + ".jsonl");
    }

    /** Written to a temporary file, then renamed over the old one. */
    private static void writeCache(Context app, String sourceId, Snapshot s) {
        File file = cacheFile(app, sourceId);
        File dir = file.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
            return;
        }
        File tmp = new File(dir, sourceId + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            Writer w = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8), 65536);
            w.write(new JSONObject().put("v", 1).put("updated", s.updated).put("epg", new JSONArray(s.epg))
                    .put("note", s.note).toString());
            w.write('\n');
            for (IptvChannel ch : s.channels) {
                JSONObject o = ch.toJson();
                o.remove("source");
                w.write(o.toString());
                w.write('\n');
            }
            w.flush();
            out.getFD().sync();
        } catch (IOException | JSONException e) {
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(file)) {
            file.delete();
            tmp.renameTo(file);
        }
    }

    private static Snapshot readFile(File file, String sourceId) {
        if (!file.isFile()) {
            return Snapshot.EMPTY;
        }
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(file),
                StandardCharsets.UTF_8), 65536)) {
            String line = r.readLine();
            JSONObject meta = line == null ? null : new JSONObject(line);
            if (meta == null || meta.optInt("v") != 1) {
                return Snapshot.EMPTY;
            }
            Map<Object, Object> pool = new HashMap<>();
            List<IptvChannel> list = new ArrayList<>();
            while ((line = r.readLine()) != null) {
                if (!line.isEmpty()) {
                    try {
                        list.add(IptvChannel.fromJson(new JSONObject(line), sourceId, pool));
                    } catch (JSONException ignored) {
                        // A damaged line; keep the rest.
                    }
                }
            }
            List<String> epg = new ArrayList<>();
            JSONArray a = meta.optJSONArray("epg");
            for (int i = 0; a != null && i < a.length(); i++) {
                epg.add(a.optString(i));
            }
            return new Snapshot(list, meta.optLong("updated"), epg, IptvChannel.str(meta, "note"));
        } catch (IOException | JSONException e) {
            return Snapshot.EMPTY;
        } catch (OutOfMemoryError e) {
            return Snapshot.EMPTY;
        }
    }

    // --- Preferences -----------------------------------------------------------------------------

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static synchronized List<IptvSource> loadSources(Context app) {
        if (sources == null) {
            List<IptvSource> list = new ArrayList<>();
            try {
                JSONArray a = new JSONArray(prefs(app).getString("sources", "[]"));
                for (int i = 0; i < a.length(); i++) {
                    JSONObject o = a.optJSONObject(i);
                    if (o != null) {
                        list.add(IptvSource.fromJson(o));
                    }
                }
            } catch (JSONException ignored) {
                // No sources rather than a crash.
            }
            sources = list;
        }
        return sources;
    }

    private static IptvSource stored(Context app, String id) {
        for (IptvSource s : loadSources(app)) {
            if (s.id.equals(id)) {
                return s;
            }
        }
        return null;
    }

    private static void writeSources(Context app, List<IptvSource> list) {
        JSONArray a = new JSONArray();
        for (IptvSource s : list) {
            a.put(s.toJson());
        }
        prefs(app).edit().putString("sources", a.toString()).apply();
    }

    private static int indexOf(List<IptvSource> list, String id) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).id.equals(id)) {
                return i;
            }
        }
        return -1;
    }

    /** What a refresh depends on: everything but the name, guide, player and enabled switch. */
    private static String fetchKey(IptvSource s) {
        JSONObject o = s.toJson();
        o.remove("name");
        o.remove("epgUrl");
        o.remove("player");
        o.remove("enabled");
        o.remove("session");
        return o.toString();
    }

    private static Set<String> favs(Context app) {
        if (favourites == null) {
            favourites = new LinkedHashSet<>(readList(app, "favourites"));
        }
        return favourites;
    }

    private static List<String> readList(Context app, String key) {
        List<String> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(prefs(app).getString(key, "[]"));
            for (int i = 0; i < a.length(); i++) {
                out.add(a.optString(i));
            }
        } catch (JSONException ignored) {
            // Start over.
        }
        return out;
    }

    private static void writeList(Context app, String key, List<String> values) {
        prefs(app).edit().putString(key, new JSONArray(values).toString()).apply();
    }

    /** Recent channels, newest first: a JSON array of {"key": ..., "at": millis}. */
    private static Map<String, Long> readRecent(Context app) {
        Map<String, Long> out = new LinkedHashMap<>();
        try {
            JSONArray a = new JSONArray(prefs(app).getString("recent", "[]"));
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o != null && !IptvChannel.str(o, "key").isEmpty()) {
                    out.put(IptvChannel.str(o, "key"), o.optLong("at"));
                }
            }
        } catch (JSONException ignored) {
            // Start over.
        }
        return out;
    }

    private static void writeRecent(Context app, Map<String, Long> recent) {
        JSONArray a = new JSONArray();
        try {
            for (Map.Entry<String, Long> e : recent.entrySet()) {
                a.put(new JSONObject().put("key", e.getKey()).put("at", (long) e.getValue()));
            }
        } catch (JSONException e) {
            return;
        }
        prefs(app).edit().putString("recent", a.toString()).apply();
    }

    /** OTT Navigator's User-Agent carries a random id kept for the life of the install. */
    private static synchronized void installId(Context app) {
        if (UserAgents.installId != null) {
            return;
        }
        SharedPreferences p = prefs(app);
        String id = p.getString("install_id", null);
        if (id == null) {
            id = randomId(7);
            p.edit().putString("install_id", id).apply();
        }
        UserAgents.installId = id;
    }

    // --- Small helpers ---------------------------------------------------------------------------

    private static synchronized Lineup lineup(String sourceId) {
        Lineup l = LINEUPS.get(sourceId);
        if (l == null) {
            l = new Lineup();
            LINEUPS.put(sourceId, l);
        }
        return l;
    }

    private static Thread thread(Runnable r, String name) {
        Thread t = new Thread(() -> {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
            r.run();
        }, name);
        t.setDaemon(true);
        return t;
    }

    private static String randomId(int length) {
        SecureRandom random = new SecureRandom();
        String digits = "0123456789abcdefghijklmnopqrstuvwxyz";
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(digits.charAt(random.nextInt(digits.length())));
        }
        return sb.toString();
    }

    private static String count(int n) {
        return n == 1 ? "1 channel" : String.format(Locale.US, "%,d channels", n);
    }

    private static String ago(long time) {
        long minutes = (System.currentTimeMillis() - time) / 60000;
        if (minutes < 1) {
            return "just now";
        }
        if (minutes < 60) {
            return minutes + " min ago";
        }
        if (minutes < 24 * 60) {
            return minutes / 60 + " h ago";
        }
        long days = minutes / (24 * 60);
        return days == 1 ? "1 day ago" : days + " days ago";
    }
}
