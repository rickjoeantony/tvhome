package dev.tvhome;

import android.content.Context;
import android.os.Process;
import android.util.Log;
import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * XMLTV guides for M3U sources: the source's EPG URL, else the playlist's x-tvg-url, streamed
 * through XmlPullParser as it downloads. Only the playlist's channels are kept (by tvg-id, else by
 * name) and only the days the player shows, from the longest catch-up window (at most 7 days
 * back) to 2 days ahead. Guides run to 200 MB unpacked, so none is held whole: programmes are
 * spooled to bucket files by channel, each bucket is sorted on its own into files/iptv/&lt;id&gt;.xmltv,
 * and only that file's small index (where each channel's programmes start) stays in memory.
 *
 * Cache file: an int magic, the UTF hash of the guide URLs, the long time it was built; then each
 * guide channel's programmes, oldest first (long start, long end, UTF title; no descriptions, which
 * nothing shows and which would make the cache 4 times bigger);
 * then the index (int slots, a long offset and int count per slot, int channels, a UTF channel id
 * and int slot per channel); and last the long offset of the index.
 */
final class XmltvGuide {

    private static final String TAG = "TVHome.guide";
    private static final int MAGIC = 0x54564731; // "TVG1"
    private static final long STALE_MS = 12 * 60 * 60 * 1000L;
    /** A failed download is tried again no sooner than this, however often the guide is asked for. */
    private static final long RETRY_MS = 5 * 60 * 1000L;
    private static final long DAY_MS = 24 * 60 * 60 * 1000L;
    private static final int MAX_BACK_DAYS = 7;
    private static final long AHEAD_MS = 2 * DAY_MS;
    private static final int TIMEOUT_MS = 60000;
    private static final int MAX_GUIDES = 5;
    private static final int BUCKETS = 32;
    private static final int MAX_TITLE = 200;
    private static final String RELAXED = "http://xmlpull.org/v1/doc/features.html#relaxed";
    private static final String LOADING = "The guide is still downloading";

    /** One at a time, so two big guides never download together; apart from playlist refreshes. */
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(() -> {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
            r.run();
        }, "iptv-guide");
        t.setDaemon(true);
        return t;
    });
    private static final Map<String, State> STATES = new ConcurrentHashMap<>();

    private XmltvGuide() {
    }

    /** A source's guide: its cache index once read, and its refresh. Reads and the cache swap hold its lock. */
    private static final class State {
        Index index;
        boolean indexRead;
        boolean queued;
        boolean running;
        long failedAt;
        String error;
    }

    /** Where each channel's programmes are in the cache file. */
    private static final class Index {
        final String key;
        final long updated;
        final Map<String, Integer> slots;
        final long[] offsets;
        final int[] counts;

        Index(String key, long updated, Map<String, Integer> slots, long[] offsets, int[] counts) {
            this.key = key;
            this.updated = updated;
            this.slots = slots;
            this.offsets = offsets;
            this.counts = counts;
        }
    }

    /**
     * Worker thread only: the channel's programmes overlapping the local day from dayStart, oldest
     * first, from the cache; empty when the guide has none for it. Never downloads here: a missing
     * or old cache starts a refresh and, without any cache yet, throws LOADING (or the last error).
     */
    static List<Programme> programmes(Context app, IptvSource s, IptvChannel ch, long dayStart) throws IOException {
        List<String> urls = IptvStore.epgUrls(app, s.id);
        if (urls.isEmpty()) {
            return Collections.emptyList();
        }
        State st = state(s.id);
        Index index = cached(app, s.id, urls);
        if (index == null) {
            synchronized (st) {
                throw new IOException(st.error != null && !st.queued && !st.running ? st.error : LOADING);
            }
        }
        Integer slot = index.slots.get(ch.id);
        if (slot == null) {
            return Collections.emptyList();
        }
        long shift = Math.round(number(ch.props.get("tvg-shift")) * 3600000.0);
        int days = Catchup.days(ch);
        long now = System.currentTimeMillis();
        long dayEnd = dayStart + DAY_MS;
        long windowStart = now - days * DAY_MS;
        List<Programme> out = new ArrayList<>();
        synchronized (st) {
            if (st.index != index) {
                index = st.index; // swapped for a new download while this one waited
                slot = index == null ? null : index.slots.get(ch.id);
                if (slot == null) {
                    return Collections.emptyList();
                }
            }
            try (FileInputStream file = new FileInputStream(cacheFile(app, s.id))) {
                DataInputStream in = at(file, index.offsets[slot]);
                for (int i = index.counts[slot]; i > 0; i--) {
                    long start = in.readLong() + shift;
                    long end = in.readLong() + shift;
                    String title = in.readUTF();
                    if (end > dayStart && start < dayEnd) {
                        boolean catchup = days > 0 && start < now && start >= windowStart;
                        out.add(new Programme(title, "", start, end, catchup, ""));
                    }
                }
            }
        }
        return out;
    }

    /** Worker thread only: starts a background refresh when the cache is missing, old or for other URLs. */
    static void refreshIfStale(Context app, String sourceId) {
        List<String> urls = IptvStore.epgUrls(app, sourceId);
        if (!urls.isEmpty()) {
            cached(app, sourceId, urls);
        }
    }

    /**
     * The cache index for urls, refreshing it in the background when it is missing, older than 12
     * hours or for other URLs; null when there is no usable cache yet.
     */
    private static Index cached(Context app, String sourceId, List<String> urls) {
        State st = state(sourceId);
        String key = key(urls);
        Index index;
        synchronized (st) {
            if (!st.indexRead) {
                st.index = readIndex(cacheFile(app, sourceId));
                st.indexRead = true;
            }
            index = st.index != null && st.index.key.equals(key) ? st.index : null;
        }
        if (index == null || Math.abs(System.currentTimeMillis() - index.updated) >= STALE_MS) {
            refresh(app, sourceId, false);
        }
        return index;
    }

    /**
     * Downloads the source's guide again in the background. Forced after its playlist reloads, so new
     * channels get their programmes; otherwise skipped while one runs or soon after one failed.
     */
    static void refresh(Context app, String sourceId, boolean force) {
        State st = state(sourceId);
        synchronized (st) {
            if (st.queued || !force && (st.running
                    || Math.abs(System.currentTimeMillis() - st.failedAt) < RETRY_MS)) {
                return;
            }
            st.queued = true;
        }
        WORKER.execute(() -> run(app, sourceId, st));
    }

    /** The source was removed: after any refresh under way, its cache goes too. */
    static void forget(Context app, String sourceId) {
        WORKER.execute(() -> {
            STATES.remove(sourceId);
            cacheFile(app, sourceId).delete();
        });
    }

    private static State state(String sourceId) {
        return STATES.computeIfAbsent(sourceId, k -> new State());
    }

    private static void run(Context app, String sourceId, State st) {
        synchronized (st) {
            st.queued = false;
            st.running = true;
        }
        IptvSource s = IptvStore.source(app, sourceId);
        try {
            if (s == null || !IptvSource.M3U.equals(s.type)) {
                return;
            }
            List<String> urls = IptvStore.epgUrls(app, sourceId);
            List<IptvChannel> channels = IptvStore.channels(app, sourceId);
            if (urls.isEmpty() || channels.isEmpty()) {
                return; // nothing to match yet; the playlist's load refreshes the guide
            }
            build(app, s, st, urls, channels);
        } catch (IOException | RuntimeException e) {
            fail(st, e instanceof IOException ? IptvStore.message(e, s)
                    : "Could not read the guide (" + e.getClass().getSimpleName() + ")");
            Log.w(TAG, "guide failed: " + e.getClass().getSimpleName());
        } catch (OutOfMemoryError e) {
            fail(st, "This guide is too big for the TV's memory");
            Log.w(TAG, "guide failed: OutOfMemoryError");
        } finally {
            synchronized (st) {
                st.running = false;
            }
        }
    }

    private static void fail(State st, String error) {
        synchronized (st) {
            st.error = error;
            st.failedAt = System.currentTimeMillis();
        }
    }

    // --- Download and parse ----------------------------------------------------------------------

    /** Downloads every guide into the cache and swaps it in, unless the source went away meanwhile. */
    private static void build(Context app, IptvSource s, State st, List<String> urls, List<IptvChannel> channels)
            throws IOException {
        long began = System.currentTimeMillis();
        Matcher matcher = new Matcher(channels);
        int back = 0;
        for (IptvChannel ch : channels) {
            back = Math.max(back, Catchup.days(ch));
        }
        long from = midnight(began) - Math.min(back, MAX_BACK_DAYS) * DAY_MS;
        long to = began + AHEAD_MS;
        File dir = cacheFile(app, s.id).getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("No room to save the guide");
        }
        Spool spool = new Spool(dir, s.id);
        File tmp = new File(dir, s.id + ".xmltv.tmp");
        try {
            IOException first = null;
            int read = 0;
            for (int i = 0; i < urls.size() && i < MAX_GUIDES; i++) {
                matcher.nextGuide();
                try {
                    parse(s, urls.get(i), matcher, spool, from, to);
                    read++;
                } catch (IOException e) {
                    if (first == null) {
                        first = e;
                    }
                }
            }
            if (read == 0) {
                throw first;
            }
            spool.close();
            String key = key(urls);
            Index index = write(tmp, key, began, spool, matcher);
            if (IptvStore.source(app, s.id) == null) {
                return;
            }
            File file = cacheFile(app, s.id);
            synchronized (st) {
                // File and index change together, so no reader looks up the new file with the old offsets.
                if (!tmp.renameTo(file)) {
                    file.delete();
                    if (!tmp.renameTo(file)) {
                        throw new IOException("No room to save the guide");
                    }
                }
                st.index = index;
                st.indexRead = true;
                st.error = null;
                st.failedAt = 0;
            }
            Log.i(TAG, "guide " + hosts(urls) + ": " + spool.count + " programmes kept, " + index.slots.size()
                    + " of " + channels.size() + " channels, " + file.length() / 1024 + " KB, "
                    + (System.currentTimeMillis() - began) + " ms");
        } finally {
            spool.close();
            spool.delete();
            tmp.delete();
        }
    }

    private static void parse(IptvSource s, String address, Matcher matcher, Spool spool, long from, long to)
            throws IOException {
        String url = address.contains("://") ? address : "http://" + address;
        Map<String, String> headers = UserAgents.sourceHeaders(s, false);
        if (!host(url).equalsIgnoreCase(host(s.url.contains("://") ? s.url : "http://" + s.url))) {
            // As on a redirect to another host: the playlist's credentials stay with the playlist.
            headers.keySet().removeIf(k -> k.equalsIgnoreCase("Cookie") || k.equalsIgnoreCase("Authorization"));
        }
        // Asked for by name, so the body arrives packed and IptvHttp unpacks it with its larger limit.
        IptvHttp.putHeader(headers, "Accept-Encoding", "gzip");
        try (IptvHttp.Response r = IptvHttp.open(url, headers, TIMEOUT_MS)) {
            if (r.code >= 400) {
                throw new IOException(r.code == 401 || r.code == 403
                        ? "Server refused the guide (HTTP " + r.code + ")" : IptvHttp.statusText(r.code));
            }
            // A .gz file that is also sent gzip-encoded arrives packed twice.
            InputStream body = IptvHttp.unpack(r.stream());
            XmlPullParser p = Xml.newPullParser();
            try {
                p.setFeature(RELAXED, true); // stray & and unknown entities, as real guides have
            } catch (XmlPullParserException ignored) {
                // Strict, then.
            }
            p.setInput(body, null);
            read(p, matcher, spool, from, to);
        } catch (XmlPullParserException e) {
            throw new IOException("The guide isn't valid XMLTV");
        }
    }

    private static void read(XmlPullParser p, Matcher matcher, Spool spool, long from, long to)
            throws IOException, XmlPullParserException {
        boolean root = false;
        for (int event = p.next(); event != XmlPullParser.END_DOCUMENT; event = p.next()) {
            if (event != XmlPullParser.START_TAG) {
                continue;
            }
            String tag = p.getName();
            if (!root) {
                if (!"tv".equals(tag)) {
                    throw new IOException("html".equalsIgnoreCase(tag)
                            ? "The guide address sent a web page, not a guide" : "This isn't an XMLTV guide");
                }
                root = true;
            } else if ("programme".equals(tag)) {
                programme(p, matcher, spool, from, to);
            } else if ("channel".equals(tag)) {
                channel(p, matcher);
            } else {
                skip(p);
            }
        }
    }

    private static void channel(XmlPullParser p, Matcher matcher) throws IOException, XmlPullParserException {
        String id = p.getAttributeValue(null, "id");
        List<String> names = new ArrayList<>(2);
        for (int event = p.next(); event != XmlPullParser.END_TAG; event = p.next()) {
            if (event == XmlPullParser.END_DOCUMENT) {
                throw new EOFException();
            }
            if (event == XmlPullParser.START_TAG) {
                if ("display-name".equals(p.getName())) {
                    names.add(text(p, MAX_TITLE));
                } else {
                    skip(p);
                }
            }
        }
        if (id != null) {
            matcher.declare(id, names);
        }
    }

    private static void programme(XmlPullParser p, Matcher matcher, Spool spool, long from, long to)
            throws IOException, XmlPullParserException {
        String channel = p.getAttributeValue(null, "channel");
        int slot = channel == null ? -1 : matcher.slot(channel);
        long start = slot < 0 ? -1 : time(p.getAttributeValue(null, "start"));
        long end = start < 0 ? -1 : time(p.getAttributeValue(null, "stop"));
        // No stop: it ends when the channel's next programme starts (filled in when sorted).
        boolean inside = start >= 0 && start < to && (end > from || end < 0 && start >= from - DAY_MS);
        if (!inside || end >= 0 && end <= start) {
            skip(p);
            return;
        }
        String title = null;
        for (int event = p.next(); event != XmlPullParser.END_TAG; event = p.next()) {
            if (event == XmlPullParser.END_DOCUMENT) {
                throw new EOFException();
            }
            if (event == XmlPullParser.START_TAG) {
                if (title == null && "title".equals(p.getName())) {
                    title = text(p, MAX_TITLE);
                } else {
                    skip(p);
                }
            }
        }
        spool.add(slot, start, Math.max(end, 0), title == null ? "" : title);
    }

    /** The element's text up to its end tag, trimmed and cut to max characters. */
    private static String text(XmlPullParser p, int max) throws IOException, XmlPullParserException {
        StringBuilder sb = new StringBuilder();
        for (int depth = 1; depth > 0; ) {
            int event = p.next();
            if (event == XmlPullParser.START_TAG) {
                depth++;
            } else if (event == XmlPullParser.END_TAG) {
                depth--;
            } else if (event == XmlPullParser.TEXT && sb.length() <= max) {
                sb.append(p.getText());
            } else if (event == XmlPullParser.END_DOCUMENT) {
                throw new EOFException();
            }
        }
        String t = sb.toString().trim();
        if (t.length() > max) {
            int cut = Character.isHighSurrogate(t.charAt(max - 1)) ? max - 1 : max;
            t = t.substring(0, cut).trim() + "…";
        }
        return t;
    }

    private static void skip(XmlPullParser p) throws IOException, XmlPullParserException {
        for (int depth = 1; depth > 0; ) {
            int event = p.next();
            if (event == XmlPullParser.START_TAG) {
                depth++;
            } else if (event == XmlPullParser.END_TAG) {
                depth--;
            } else if (event == XmlPullParser.END_DOCUMENT) {
                throw new EOFException();
            }
        }
    }

    /**
     * XMLTV's "YYYYMMDDhhmmss +HHMM" in milliseconds. The seconds or the time may be left out, the
     * offset may be "+HH:MM", "+HH", "Z" or missing (UTC, as the XMLTV DTD says). -1 when it isn't
     * a time.
     */
    static long time(String text) {
        if (text == null) {
            return -1;
        }
        String s = text.trim();
        int n = 0;
        while (n < s.length() && n < 14 && s.charAt(n) >= '0' && s.charAt(n) <= '9') {
            n++;
        }
        if (n < 8 || n % 2 != 0) {
            return -1;
        }
        int hour = n >= 10 ? digits(s, 8, 2) : 0;
        int minute = n >= 12 ? digits(s, 10, 2) : 0;
        int second = n >= 14 ? digits(s, 12, 2) : 0;
        if (hour > 23 || minute > 59 || second > 60) {
            return -1;
        }
        long day;
        try {
            day = LocalDate.of(digits(s, 0, 4), digits(s, 4, 2), digits(s, 6, 2)).toEpochDay();
        } catch (DateTimeException e) {
            return -1;
        }
        String zone = s.substring(n).trim();
        int offset = 0;
        if (!zone.isEmpty() && (zone.charAt(0) == '+' || zone.charAt(0) == '-')) {
            String hhmm = zone.substring(1).replace(":", "");
            if (hhmm.length() != 2 && hhmm.length() != 4 || digits(hhmm, 0, hhmm.length()) < 0) {
                return -1;
            }
            offset = digits(hhmm, 0, 2) * 3600 + (hhmm.length() == 4 ? digits(hhmm, 2, 2) * 60 : 0);
            offset = zone.charAt(0) == '-' ? -offset : offset;
        } else if (!zone.isEmpty() && !zone.equalsIgnoreCase("Z") && !zone.equalsIgnoreCase("UTC")
                && !zone.equalsIgnoreCase("GMT")) {
            return -1;
        }
        return (day * 86400 + hour * 3600 + minute * 60 + second - offset) * 1000L;
    }

    /** The decimal number in s from at, count digits long; -1 when one isn't a digit. */
    private static int digits(String s, int at, int count) {
        int v = 0;
        for (int i = at; i < at + count; i++) {
            char ch = s.charAt(i);
            if (ch < '0' || ch > '9') {
                return -1;
            }
            v = v * 10 + ch - '0';
        }
        return v;
    }

    /**
     * Which playlist channels each guide channel feeds, as "slots": one per guide channel that
     * matched, shared by playlist channels with the same tvg-id. A channel takes the first guide
     * that names it; in a guide, tvg-id matches come before name matches.
     */
    private static final class Matcher {
        final List<IptvChannel> channels;
        final Map<String, int[]> byId = new HashMap<>();
        final Map<String, int[]> byName = new HashMap<>();
        /** Per playlist channel; -1 until a guide channel takes it. */
        final int[] slotOf;
        int slots;
        /** This guide's channel ids, and display names waiting for the tvg-id matches to finish. */
        final Map<String, Integer> guideSlots = new HashMap<>();
        final Map<String, List<String>> pending = new HashMap<>();

        Matcher(List<IptvChannel> channels) {
            this.channels = channels;
            slotOf = new int[channels.size()];
            for (int i = 0; i < channels.size(); i++) {
                slotOf[i] = -1;
                IptvChannel ch = channels.get(i);
                if (!ch.epgId.isEmpty()) {
                    add(byId, idKey(ch.epgId), i);
                }
                add(byName, nameKey(ch.name), i);
            }
        }

        void nextGuide() {
            guideSlots.clear();
            pending.clear();
        }

        /** A &lt;channel&gt;: matched by id now; by name once every &lt;channel&gt; before the programmes is in. */
        void declare(String id, List<String> names) {
            if (guideSlots.containsKey(id) || pending.containsKey(id)) {
                return;
            }
            int[] targets = byId.get(idKey(id));
            if (targets != null) {
                guideSlots.put(id, claim(targets));
            } else if (!names.isEmpty()) {
                pending.put(id, names);
            }
        }

        /** The slot for a &lt;programme channel&gt;, or -1 to skip it. */
        int slot(String id) {
            if (!pending.isEmpty()) {
                for (Map.Entry<String, List<String>> e : pending.entrySet()) {
                    int slot = -1;
                    for (String name : e.getValue()) {
                        int[] targets = byName.get(nameKey(name));
                        if (slot < 0 && targets != null) {
                            slot = claim(targets);
                        }
                    }
                    guideSlots.put(e.getKey(), slot);
                }
                pending.clear();
            }
            Integer slot = guideSlots.get(id);
            if (slot == null) {
                // Not declared: guides without <channel> elements use the tvg-id, or the name.
                int[] targets = byId.get(idKey(id));
                if (targets == null) {
                    targets = byName.get(nameKey(id));
                }
                slot = targets == null ? -1 : claim(targets);
                guideSlots.put(id, slot);
            }
            return slot;
        }

        /** A new slot for those of targets no guide channel has taken yet; -1 when all are taken. */
        private int claim(int[] targets) {
            int slot = -1;
            for (int i : targets) {
                if (slotOf[i] < 0) {
                    if (slot < 0) {
                        slot = slots++;
                    }
                    slotOf[i] = slot;
                }
            }
            return slot;
        }

        private static void add(Map<String, int[]> map, String key, int index) {
            if (key.isEmpty()) {
                return;
            }
            int[] old = map.get(key);
            int[] next = old == null ? new int[1] : java.util.Arrays.copyOf(old, old.length + 1);
            next[next.length - 1] = index;
            map.put(key, next);
        }

        static String idKey(String id) {
            return id.trim().toLowerCase(Locale.ROOT);
        }

        /** Folded, without spaces or a last HD/SD/4K word: "Star Plus HD" and "StarPlus" match. */
        static String nameKey(String name) {
            String f = IptvStore.fold(name);
            for (String tag : new String[]{" hd", " fhd", " uhd", " sd", " 4k"}) {
                if (f.endsWith(tag) && f.length() > tag.length()) {
                    f = f.substring(0, f.length() - tag.length());
                    break;
                }
            }
            return f.replace(" ", "");
        }
    }

    // --- Spool and cache file --------------------------------------------------------------------

    /** Programmes as they arrive, in BUCKETS files by slot, so each sorts in memory on its own. */
    private static final class Spool {
        final File[] files = new File[BUCKETS];
        final DataOutputStream[] out = new DataOutputStream[BUCKETS];
        int count;

        Spool(File dir, String sourceId) {
            for (int k = 0; k < BUCKETS; k++) {
                files[k] = new File(dir, sourceId + ".xmltv." + k + ".tmp");
            }
        }

        void add(int slot, long start, long end, String title) throws IOException {
            int k = slot % BUCKETS;
            if (out[k] == null) {
                out[k] = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(files[k]), 16384));
            }
            out[k].writeInt(slot);
            out[k].writeLong(start);
            out[k].writeLong(end);
            out[k].writeUTF(title);
            count++;
        }

        void close() throws IOException {
            for (int k = 0; k < BUCKETS; k++) {
                if (out[k] != null) {
                    out[k].close();
                    out[k] = null;
                }
            }
        }

        void delete() {
            for (File f : files) {
                f.delete();
            }
        }
    }

    private static final class Entry {
        final int slot;
        final long start;
        long end;
        final String title;

        Entry(int slot, long start, long end, String title) {
            this.slot = slot;
            this.start = start;
            this.end = end;
            this.title = title;
        }
    }

    /** Sorts each bucket into tmp, channel by channel, and returns the index written after them. */
    private static Index write(File tmp, String key, long updated, Spool spool, Matcher matcher) throws IOException {
        long[] offsets = new long[matcher.slots];
        int[] counts = new int[matcher.slots];
        try (FileOutputStream file = new FileOutputStream(tmp)) {
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(file, 65536));
            out.writeInt(MAGIC);
            out.writeUTF(key);
            out.writeLong(updated);
            for (File bucket : spool.files) {
                if (!bucket.isFile()) {
                    continue;
                }
                List<Entry> entries = new ArrayList<>();
                try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(bucket),
                        65536))) {
                    while (true) {
                        int slot;
                        try {
                            slot = in.readInt();
                        } catch (EOFException e) {
                            break;
                        }
                        entries.add(new Entry(slot, in.readLong(), in.readLong(), in.readUTF()));
                    }
                }
                entries.sort((a, b) -> a.slot != b.slot ? Integer.compare(a.slot, b.slot) : Long.compare(a.start, b.start));
                for (int i = 0; i < entries.size(); i++) {
                    Entry e = entries.get(i);
                    Entry next = i + 1 < entries.size() && entries.get(i + 1).slot == e.slot ? entries.get(i + 1) : null;
                    if (next != null && next.start == e.start) {
                        entries.set(i + 1, e); // the same programme twice: keep the first
                        continue;
                    }
                    if (e.end <= 0) {
                        if (next == null) {
                            continue; // the last one without a stop time: its length is unknown
                        }
                        e.end = next.start;
                    }
                    if (counts[e.slot] == 0) {
                        offsets[e.slot] = out.size();
                    }
                    counts[e.slot]++;
                    out.writeLong(e.start);
                    out.writeLong(e.end);
                    out.writeUTF(e.title);
                }
            }
            Map<String, Integer> slots = new HashMap<>();
            for (int i = 0; i < matcher.slotOf.length; i++) {
                int slot = matcher.slotOf[i];
                if (slot >= 0 && counts[slot] > 0) {
                    slots.put(matcher.channels.get(i).id, slot);
                }
            }
            long indexAt = out.size();
            writeIndex(out, slots, offsets, counts);
            out.writeLong(indexAt);
            out.flush();
            file.getFD().sync();
            return new Index(key, updated, slots, offsets, counts);
        }
    }

    private static void writeIndex(DataOutputStream out, Map<String, Integer> slots, long[] offsets, int[] counts)
            throws IOException {
        out.writeInt(offsets.length);
        for (int i = 0; i < offsets.length; i++) {
            out.writeLong(offsets[i]);
            out.writeInt(counts[i]);
        }
        out.writeInt(slots.size());
        for (Map.Entry<String, Integer> e : slots.entrySet()) {
            out.writeUTF(e.getKey());
            out.writeInt(e.getValue());
        }
    }

    /** The cache's header and index, or null when it is missing or damaged. */
    private static Index readIndex(File f) {
        if (!f.isFile()) {
            return null;
        }
        try (FileInputStream file = new FileInputStream(f)) {
            DataInputStream in = at(file, 0);
            if (in.readInt() != MAGIC) {
                return null;
            }
            String key = in.readUTF();
            long updated = in.readLong();
            long size = file.getChannel().size();
            in = at(file, size - 8);
            in = at(file, in.readLong());
            long[] offsets = new long[in.readInt()];
            int[] counts = new int[offsets.length];
            for (int i = 0; i < offsets.length; i++) {
                offsets[i] = in.readLong();
                counts[i] = in.readInt();
            }
            int n = in.readInt();
            Map<String, Integer> slots = new HashMap<>(n * 2);
            for (int i = 0; i < n; i++) {
                String id = in.readUTF();
                int slot = in.readInt();
                if (slot < 0 || slot >= offsets.length) {
                    return null;
                }
                slots.put(id, slot);
            }
            return new Index(key, updated, slots, offsets, counts);
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            return null;
        }
    }

    /** A buffered reader of file from offset on. */
    private static DataInputStream at(FileInputStream file, long offset) throws IOException {
        file.getChannel().position(offset);
        return new DataInputStream(new BufferedInputStream(file, 16384));
    }

    private static File cacheFile(Context app, String sourceId) {
        return new File(new File(app.getFilesDir(), "iptv"), sourceId + ".xmltv");
    }

    // --- Small helpers ---------------------------------------------------------------------------

    /** The guide URLs as a hash: the cache names which guide it holds without keeping a tokenised URL. */
    private static String key(List<String> urls) {
        return StalkerClient.hex("SHA-256", String.join("\n", urls));
    }

    private static long midnight(long millis) {
        Calendar day = Calendar.getInstance();
        day.setTimeInMillis(millis);
        day.set(Calendar.HOUR_OF_DAY, 0);
        day.set(Calendar.MINUTE, 0);
        day.set(Calendar.SECOND, 0);
        day.set(Calendar.MILLISECOND, 0);
        return day.getTimeInMillis();
    }

    private static String host(String url) {
        try {
            return new URL(url).getHost();
        } catch (IOException e) {
            return "";
        }
    }

    private static String hosts(List<String> urls) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < urls.size() && i < MAX_GUIDES; i++) {
            out.add(host(urls.get(i).contains("://") ? urls.get(i) : "http://" + urls.get(i)));
        }
        return String.join(",", out);
    }

    private static double number(String text) {
        if (text == null || text.trim().isEmpty()) {
            return 0;
        }
        try {
            return Double.parseDouble(text.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
