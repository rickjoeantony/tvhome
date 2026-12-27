package dev.tvhome;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Reads IPTV playlists the way the players their authors test with do (Kodi, OTT Navigator, VLC,
 * TiviMate): #EXTINF attributes with quotes, escapes or none, tags before or after #EXTINF,
 * per-channel headers from #EXTVLCOPT, #KODIPROP, #EXTHTTP and |pipe options, DRM properties, and
 * NS Player's JSON lists. It reads line by line from a stream and keeps only live channels when
 * asked, so huge Xtream playlists with movies and series fit in memory. No android.* use, so it
 * runs in JVM tests.
 */
final class M3uParser {

    /** What a playlist gave: its channels and the guide URLs its header names. */
    static final class Result {
        final List<IptvChannel> channels;
        final List<String> epgUrls;
        /** Movies and series left out (liveOnly), and entries no player here can open. */
        final int skipped;

        Result(List<IptvChannel> channels, List<String> epgUrls, int skipped) {
            this.channels = channels;
            this.epgUrls = epgUrls;
            this.skipped = skipped;
        }
    }

    /** Lines longer than this (inline data: logos) are skipped. */
    private static final int MAX_LINE = 1 << 20;
    private static final int MAX_JSON_CHARS = 16 << 20;
    private static final Set<String> SCHEMES = set("http", "https", "udp", "rtp", "rtsp", "rtsps", "rtmp",
            "rtmps", "rtmpt", "rtmpe", "rtmpte", "mms", "mmsh", "mmst", "srt");
    /** Not .flv: HTTP-FLV is nearly always a live stream (iptv-org lists several). */
    private static final Set<String> VOD_EXTENSIONS = set("mkv", "mp4", "avi", "mov", "m4v", "wmv", "webm", "mpg",
            "mpeg", "3gp", "divx", "vob", "iso");
    private static final Set<String> LIVE_EXTENSIONS = set("m3u8", "m3u", "mpd", "ts", "ism", "isml", "flv", "");
    /** Kodi's own |pipe options; not headers. */
    private static final Set<String> PSEUDO_OPTIONS = set("seekable", "connection-timeout", "verifypeer",
            "noshout", "auth", "postdata", "redirect-limit", "failonerror", "acceptencoding", "encoding",
            "customrequest", "sslcipherlist", "active-remote");
    /** #EXTINF attributes kept in props for catch-up ("watch from start") later. */
    private static final String[] CATCHUP_KEYS = {"catchup", "catchup-type", "catchup-days", "catchup-time",
            "catchup-source", "catchup-correction", "tvg-rec", "timeshift", "tvg-shift"};
    static final String LICENSE_TYPE = "inputstream.adaptive.license_type";
    static final String LICENSE_KEY = "inputstream.adaptive.license_key";

    private final String sourceId;
    /** The playlist's URL after redirects; relative entries resolve against it. */
    private final String base;
    private final boolean liveOnly;
    /** get.php playlists: use the Xtream stream id from the URL, as the player_api route does. */
    boolean xtreamIds;

    private final Map<String, String> header = new LinkedHashMap<>();
    private final Set<String> epgUrls = new LinkedHashSet<>();
    private final List<IptvChannel> channels = new ArrayList<>();
    /** Each kept channel's tvg-id, to tell unique ones from repeated ones at the end. */
    private final List<String> tvgIds = new ArrayList<>();
    private final Map<Object, Object> pool = new HashMap<>();
    private int skipped;

    // The entry being read: every tag updates it, a URL line completes it.
    private Map<String, String> attrs;
    private String name;
    private float duration = -1;
    private Map<String, String> kodiHeaders;
    private Map<String, String> httpHeaders;
    private Map<String, String> vlcHeaders;
    private Map<String, String> props;
    private boolean vodTag;
    private boolean webPage;
    private String altLogo;
    /** #EXTGRP applies until the next one, as in Kodi; an entry's group-title wins over it. */
    private String extGroup = "";

    M3uParser(String sourceId, String playlistUrl, boolean liveOnly) {
        this.sourceId = sourceId;
        this.base = playlistUrl == null ? "" : playlistUrl;
        this.liveOnly = liveOnly;
        reset();
    }

    Result parse(Reader in) throws IOException {
        BufferedReader reader = new BufferedReader(in, 65536);
        reader.mark(4100);
        char[] head = new char[4096];
        int n = 0;
        for (int r; n < head.length && (r = reader.read(head, n, head.length - n)) > 0; ) {
            n += r;
        }
        reader.reset();
        String start = new String(head, 0, n);
        String first = start.replace("﻿", "").trim();
        String lower = first.toLowerCase(Locale.ROOT);
        if (lower.startsWith("<?xml") || lower.startsWith("<tv")) {
            throw new IOException("This is an XML file (a TV guide?), not a playlist");
        }
        if (lower.startsWith("<")) {
            throw new IOException("Server sent a web page, not a playlist (bad login, expired, or blocked User-Agent)");
        }
        if (first.startsWith("[")) {
            nsPlayer(IptvHttp.readAll(reader, MAX_JSON_CHARS));
        } else if (first.startsWith("{")) {
            throw new IOException("This JSON playlist format is not supported");
        } else if (lower.startsWith("#name") || lower.startsWith("#service")) {
            throw new IOException("This is an Enigma2 bouquet; ask the provider for type=m3u_plus");
        } else if (isHls(start)) {
            line(base);
        } else {
            Lines lines = new Lines(reader);
            String line;
            while ((line = lines.next()) != null) {
                line(line);
            }
        }
        return finish();
    }

    private static boolean isHls(String head) {
        return head.contains("#EXT-X-TARGETDURATION") || head.contains("#EXT-X-STREAM-INF")
                || head.contains("#EXT-X-MEDIA-SEQUENCE") || head.contains("#EXT-X-MEDIA:")
                || head.contains("#EXT-X-VERSION:");
    }

    private void line(String raw) {
        String line = trim(raw);
        if (line.isEmpty()) {
            return;
        }
        if (line.charAt(0) == '﻿') {
            line = trim(line.substring(1));
            if (line.isEmpty()) {
                return;
            }
        }
        if (line.charAt(0) == '#') {
            tag(line);
        } else {
            url(line);
        }
    }

    private void tag(String line) {
        if (starts(line, "#EXTINF:")) {
            extinf(line.substring(8));
        } else if (starts(line, "#EXTM3U")) {
            Map<String, String> h = new LinkedHashMap<>();
            attributes(line, 7, h);
            for (Map.Entry<String, String> e : h.entrySet()) {
                header.putIfAbsent(e.getKey(), e.getValue());
                if (e.getKey().equals("url-tvg") || e.getKey().equals("x-tvg-url") || e.getKey().equals("tvg-url")) {
                    for (String u : e.getValue().split("[,;]")) {
                        if (!u.trim().isEmpty()) {
                            epgUrls.add(u.trim());
                        }
                    }
                }
            }
        } else if (starts(line, "#EXTGRP:")) {
            extGroup = firstGroup(line.substring(8));
        } else if (starts(line, "#EXTVLCOPT:")) {
            vlcopt(line.substring(11));
        } else if (starts(line, "#KODIPROP:")) {
            kodiprop(line.substring(10));
        } else if (starts(line, "#EXTHTTP:")) {
            exthttp(line.substring(9).trim());
        } else if (starts(line, "#EXT-X-PLAYLIST-TYPE:")) {
            vodTag |= line.substring(21).trim().equalsIgnoreCase("VOD");
        } else if (starts(line, "#EXTIMG:") || starts(line, "#EXTALBUMARTURL:")) {
            altLogo = line.substring(line.indexOf(':') + 1).trim();
        } else if (starts(line, "#WEBPROP:")) {
            webPage = true;
        }
    }

    /** A second #EXTINF before the URL replaces the first's attributes and name; other tags stay. */
    private void extinf(String s) {
        int i = skipSpace(s, 0);
        int d = i;
        if (i < s.length() && (s.charAt(i) == '-' || s.charAt(i) == '+')) {
            i++;
        }
        while (i < s.length() && (Character.isDigit(s.charAt(i)) || s.charAt(i) == '.')) {
            i++;
        }
        try {
            duration = i > d ? Float.parseFloat(s.substring(d, i)) : -1;
        } catch (NumberFormatException e) {
            duration = -1;
        }
        attrs = new LinkedHashMap<>();
        name = attributes(s, i, attrs);
    }

    /**
     * Reads key="value" key='value' key=value and bare flags from s[i..] into out (lower-case keys,
     * first wins) and returns the trimmed text after the first comma outside quotes, the display
     * name; "" without a comma. An unterminated quote falls back to Kodi's rule for the name.
     */
    static String attributes(String s, int i, Map<String, String> out) {
        int n = s.length();
        while (true) {
            i = skipSpace(s, i);
            if (i >= n) {
                return "";
            }
            char ch = s.charAt(i);
            if (ch == ',') {
                return s.substring(i + 1).trim();
            }
            int k = i;
            while (i < n && (ch = s.charAt(i)) != '=' && ch != ',' && ch != ' ' && ch != '\t') {
                i++;
            }
            String key = s.substring(k, i).toLowerCase(Locale.ROOT);
            String value = "";
            if (i < n && s.charAt(i) == '=') {
                i = skipSpace(s, i + 1);
                if (i < n && (s.charAt(i) == '"' || s.charAt(i) == '\'')) {
                    char quote = s.charAt(i++);
                    StringBuilder v = new StringBuilder();
                    boolean closed = false;
                    while (i < n) {
                        char c = s.charAt(i);
                        // Go's %q (JioTV Go) escapes quotes and backslashes.
                        if (c == '\\' && i + 1 < n && (s.charAt(i + 1) == quote || s.charAt(i + 1) == '\\')) {
                            v.append(s.charAt(i + 1));
                            i += 2;
                            continue;
                        }
                        i++;
                        if (c == quote) {
                            closed = true;
                            break;
                        }
                        v.append(c);
                    }
                    if (!closed) {
                        int q = s.lastIndexOf("\",");
                        int comma = s.lastIndexOf(',');
                        return q >= 0 ? s.substring(q + 2).trim() : comma >= 0 ? s.substring(comma + 1).trim() : "";
                    }
                    value = v.toString();
                } else {
                    int v = i;
                    while (i < n && (ch = s.charAt(i)) != ',' && ch != ' ' && ch != '\t') {
                        i++;
                    }
                    value = s.substring(v, i);
                }
            }
            if (!key.isEmpty() && !out.containsKey(key)) {
                out.put(key, value);
            }
        }
    }

    private void vlcopt(String s) {
        int eq = s.indexOf('=');
        if (eq < 0) {
            return;
        }
        String key = s.substring(0, eq).trim().toLowerCase(Locale.ROOT);
        String value = unquote(s.substring(eq + 1).trim());
        switch (key) {
            case "http-user-agent":
                IptvHttp.putHeader(vlcHeaders(), "User-Agent", value);
                break;
            case "http-referrer":
            case "http-referer":
                IptvHttp.putHeader(vlcHeaders(), "Referer", value);
                break;
            case "http-origin":
                IptvHttp.putHeader(vlcHeaders(), "Origin", value);
                break;
            case "http-cookie":
                IptvHttp.putHeader(vlcHeaders(), "Cookie", value);
                break;
            case "http-extra-headers":
                int colon = value.indexOf(':');
                if (colon > 0) {
                    IptvHttp.putHeader(vlcHeaders(), value.substring(0, colon), value.substring(colon + 1));
                }
                break;
            default:
                break;
        }
    }

    private void kodiprop(String s) {
        int eq = s.indexOf('=');
        if (eq <= 0) {
            return;
        }
        String key = s.substring(0, eq).trim().toLowerCase(Locale.ROOT);
        String value = s.substring(eq + 1);
        if (key.equals("inputstream.adaptive.stream_headers") || key.equals("inputstream.adaptive.manifest_headers")
                || key.equals("inputstream.adaptive.common_headers")) {
            if (kodiHeaders == null) {
                kodiHeaders = new LinkedHashMap<>();
            }
            options(value, kodiHeaders);
        } else {
            props.put(intern(key), value.trim());
        }
    }

    private void exthttp(String s) {
        if (s.startsWith("{")) {
            try {
                JSONObject o = new JSONObject(s);
                for (Iterator<String> it = o.keys(); it.hasNext(); ) {
                    String key = it.next();
                    Object v = o.opt(key);
                    if (v != null && v != JSONObject.NULL) {
                        IptvHttp.putHeader(httpHeaders(), key, v.toString());
                    }
                }
            } catch (JSONException ignored) {
                // Not JSON after all; nothing to apply.
            }
            return;
        }
        int eq = s.indexOf('=');
        int colon = s.indexOf(':');
        int split = eq > 0 ? eq : colon;
        if (split > 0) {
            IptvHttp.putHeader(httpHeaders(), s.substring(0, split), s.substring(split + 1));
        }
    }

    /**
     * Kodi's |pipe options and KODIPROP stream_headers: Name=value pairs joined by &amp;, split at
     * the first = (so Cookie=a=b keeps a=b), %XX-decoded, and + as a space except in Cookie and
     * Authorization, which hold raw base64 unless they also use %XX.
     */
    private void options(String opts, Map<String, String> into) {
        for (String item : opts.split("&")) {
            int eq = item.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = decode(item.substring(0, eq).trim(), true);
            if (key.startsWith("!")) {
                key = key.substring(1);
            }
            String rawValue = unquote(item.substring(eq + 1).trim());
            String lower = key.toLowerCase(Locale.ROOT);
            boolean keepPlus = (lower.equals("cookie") || lower.equals("cookies") || lower.equals("authorization"))
                    && !hasPercentEscape(rawValue);
            String value = decode(rawValue, !keepPlus);
            if (lower.equals("drmscheme")) {
                props.put(LICENSE_TYPE, value);
            } else if (lower.equals("drmlicense")) {
                String key2 = licenseKey(value);
                if (key2 != null) {
                    props.put(LICENSE_KEY, key2);
                }
            } else if (!PSEUDO_OPTIONS.contains(lower)) {
                IptvHttp.putHeader(into, key, value);
            }
        }
    }

    private void url(String line) {
        boolean web = webPage || line.startsWith("@");
        int pipe = line.indexOf('|');
        String url = trim(pipe >= 0 ? line.substring(0, pipe) : line);
        if (url.startsWith("@")) {
            url = url.substring(1);
        }
        Map<String, String> pipeHeaders = null;
        if (pipe >= 0) {
            pipeHeaders = new LinkedHashMap<>();
            options(line.substring(pipe + 1), pipeHeaders);
        }
        url = absolute(url);
        if (url == null || web) {
            skipped++;
            reset();
            return;
        }
        emit(url, pipeHeaders);
        reset();
    }

    private void emit(String url, Map<String, String> pipeHeaders) {
        Map<String, String> a = attrs;
        String kind = kind(a, url);
        if (kind == null || liveOnly && kind.equals("vod")) {
            skipped++;
            return;
        }
        Map<String, String> headers = new LinkedHashMap<>();
        // Lowest first, as OTT Navigator documents: #EXTINF attributes, KODIPROP, #EXTVLCOPT, #EXTHTTP, pipe.
        IptvHttp.putHeader(headers, "User-Agent", a.get("user-agent"));
        IptvHttp.putHeader(headers, "User-Agent", a.get("http-user-agent"));
        IptvHttp.putHeader(headers, "Referer", a.get("referer"));
        IptvHttp.putHeader(headers, "Referer", a.get("referrer"));
        IptvHttp.putHeader(headers, "Referer", a.get("http-referrer"));
        url = basicAuth(url, headers);
        IptvHttp.putHeaders(headers, kodiHeaders);
        IptvHttp.putHeaders(headers, vlcHeaders);
        IptvHttp.putHeaders(headers, httpHeaders);
        IptvHttp.putHeaders(headers, pipeHeaders);

        Map<String, String> p = props;
        if (!p.containsKey(LICENSE_TYPE) && !blank(a.get("drm"))) {
            p.put(LICENSE_TYPE, a.get("drm"));
        }
        if (!p.containsKey(LICENSE_KEY) && !blank(a.get("drmkey"))) {
            p.put(LICENSE_KEY, a.get("drmkey"));
        }
        if (p.containsKey(LICENSE_KEY)) {
            String key = licenseKey(p.get(LICENSE_KEY));
            if (key == null) {
                p.remove(LICENSE_KEY);
            } else {
                p.put(LICENSE_KEY, key);
            }
        }
        for (String k : CATCHUP_KEYS) {
            String v = a.get(k);
            if (blank(v)) {
                v = k.equals("tvg-rec") || k.equals("timeshift") ? null : header.get(k);
            }
            if (!blank(v)) {
                p.put(intern(k), v);
            }
        }

        String tvgId = a.get("tvg-id");
        String displayName = !name.isEmpty() ? name : !blank(a.get("tvg-name")) ? a.get("tvg-name").trim()
                : nameFromUrl(url);
        String group = firstGroup(a.getOrDefault("group-title", ""));
        if (group.isEmpty()) {
            group = extGroup;
        }
        String number = number(first(a, "tvg-chno", "ch-number", "tvg-num", "channel-number"));
        if (number.isEmpty()) {
            number = String.valueOf(channels.size() + 1);
        }
        String epgId = blank(tvgId) ? "" : tvgId.trim();
        String id = xtreamIds ? xtreamId(url) : null;
        boolean byStreamId = id != null;
        if (id == null) {
            id = epgId.isEmpty() ? hashId(displayName, url) : epgId;
        }
        channels.add(new IptvChannel(sourceId, id, number, displayName, intern(group),
                logo(first(a, "tvg-logo", "logo"), altLogo), url, shared(headers), p.isEmpty() ? null : p,
                epgId, kind.equals("radio")));
        tvgIds.add(byStreamId || epgId.isEmpty() ? null : epgId);
    }

    /** Unique tvg-ids stay ids; repeated ones get the name and URL hash; clashes get a suffix. */
    private Result finish() {
        Map<String, Integer> counts = new HashMap<>();
        for (String t : tvgIds) {
            if (t != null) {
                counts.merge(t, 1, Integer::sum);
            }
        }
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < channels.size(); i++) {
            IptvChannel ch = channels.get(i);
            String t = tvgIds.get(i);
            String id = t != null && counts.get(t) > 1 ? hashId(ch.name, ch.url) : ch.id;
            String unique = id;
            for (int k = 2; !seen.add(unique); k++) {
                unique = id + "~" + k;
            }
            if (!unique.equals(ch.id)) {
                channels.set(i, ch.withId(unique));
            }
        }
        return new Result(channels, new ArrayList<>(epgUrls), skipped);
    }

    /** "live", "radio", "vod", or null for an entry nothing here can open. */
    private String kind(Map<String, String> a, String url) {
        String type = first(a, "type", "tvg-type").toLowerCase(Locale.ROOT);
        if (type.equals("movie") || type.equals("series") || vodTag || "true".equalsIgnoreCase(a.get("media"))) {
            return "vod";
        }
        if (type.equals("playlist")) {
            return null;
        }
        if (type.equals("radio") || "true".equalsIgnoreCase(a.get("radio"))) {
            return "radio";
        }
        String path = path(url).toLowerCase(Locale.ROOT);
        if (path.contains("/movie/") || path.contains("/series/")) {
            return "vod";
        }
        if (path.contains("/live/") || path.contains("/timeshift/") || path.contains("/udp/") || path.contains("/rtp/")
                || !url.regionMatches(true, 0, "http", 0, 4)) {
            return "live";
        }
        int slash = path.lastIndexOf('/');
        String last = path.substring(slash + 1);
        int dot = last.lastIndexOf('.');
        String ext = dot < 0 ? "" : last.substring(dot + 1);
        if (path.endsWith("/manifest") || LIVE_EXTENSIONS.contains(ext)) {
            return "live";
        }
        if (VOD_EXTENSIONS.contains(ext)) {
            return "vod";
        }
        // Only weak hints are left. "Movies" or "Series" groups are common for live channels
        // (iptv-org, udpxy /udp/239.1.2.3:5000 links), so only an explicit VOD group counts.
        String group = a.getOrDefault("group-title", extGroup).toLowerCase(Locale.ROOT);
        if (group.matches("(.*\\W)?vod(\\W.*)?") || duration > 0) {
            return "vod";
        }
        return "live";
    }

    private void nsPlayer(String json) throws IOException {
        JSONArray list;
        try {
            list = new JSONArray(json);
        } catch (JSONException e) {
            throw new IOException("Playlist looks like JSON but doesn't parse");
        }
        for (int i = 0; i < list.length(); i++) {
            JSONObject o = list.optJSONObject(i);
            if (o == null) {
                continue;
            }
            String link = str(o, "link");
            if (link.isEmpty()) {
                link = str(o, "url");
            }
            if (link.isEmpty()) {
                continue;
            }
            name = str(o, "name");
            put(attrs, "tvg-logo", str(o, "logo"));
            put(attrs, "group-title", !str(o, "group").isEmpty() ? str(o, "group") : str(o, "category"));
            IptvHttp.putHeader(httpHeaders(), "User-Agent", str(o, "userAgent"));
            IptvHttp.putHeader(httpHeaders(), "Referer", str(o, "referrer"));
            IptvHttp.putHeader(httpHeaders(), "Origin", str(o, "origin"));
            IptvHttp.putHeader(httpHeaders(), "Cookie", str(o, "cookie"));
            if (!str(o, "drmScheme").isEmpty()) {
                props.put(LICENSE_TYPE, str(o, "drmScheme"));
            }
            if (!str(o, "drmLicense").isEmpty()) {
                props.put(LICENSE_KEY, str(o, "drmLicense"));
            }
            url(link.trim());
        }
    }

    private void reset() {
        attrs = new LinkedHashMap<>();
        name = "";
        duration = -1;
        kodiHeaders = null;
        httpHeaders = null;
        vlcHeaders = null;
        props = new LinkedHashMap<>();
        vodTag = false;
        webPage = false;
        altLogo = null;
    }

    // --- Helpers ---------------------------------------------------------------------------------

    /**
     * A license key without null:null placeholders or repeated kid:key pairs; null when nothing is
     * left. URLs, JSON and Kodi's url|headers|body|response templates pass through.
     */
    static String licenseKey(String raw) {
        String t = raw == null ? "" : raw.trim();
        if (t.isEmpty() || t.equalsIgnoreCase("null") || t.equalsIgnoreCase("null:null")) {
            return null;
        }
        if (t.startsWith("{") || t.contains("|") || t.contains("://") || t.startsWith("data:")) {
            return t;
        }
        Set<String> pairs = new LinkedHashSet<>();
        for (String pair : t.split(",")) {
            String p = pair.trim();
            int colon = p.indexOf(':');
            if (colon > 0 && colon < p.length() - 1 && !p.equalsIgnoreCase("null:null")) {
                pairs.add(p);
            }
        }
        return pairs.isEmpty() ? null : String.join(",", pairs);
    }

    /** Resolves a relative entry against the playlist URL; null for schemes no player here opens. */
    private String absolute(String url) {
        if (url.isEmpty()) {
            return null;
        }
        int colon = url.indexOf(':');
        boolean scheme = colon > 0;
        for (int i = 0; i < colon && scheme; i++) {
            char ch = url.charAt(i);
            scheme = Character.isLetter(ch) || i > 0 && (Character.isDigit(ch) || ch == '+' || ch == '-' || ch == '.');
        }
        if (scheme && colon > 1) {
            return SCHEMES.contains(url.substring(0, colon).toLowerCase(Locale.ROOT)) ? url : null;
        }
        if (!base.regionMatches(true, 0, "http", 0, 4)) {
            return null;
        }
        try {
            return new URL(new URL(base), url).toString();
        } catch (MalformedURLException e) {
            return null;
        }
    }

    /** http://user:pass@host/ becomes http://host/ plus an Authorization: Basic header. */
    private static String basicAuth(String url, Map<String, String> headers) {
        int sep = url.indexOf("://");
        if (sep < 0 || !url.regionMatches(true, 0, "http", 0, 4)) {
            return url;
        }
        int end = sep + 3;
        while (end < url.length() && "/?#".indexOf(url.charAt(end)) < 0) {
            end++;
        }
        int at = url.lastIndexOf('@', end - 1);
        if (at <= sep) {
            return url;
        }
        String user = decode(url.substring(sep + 3, at), false);
        IptvHttp.putHeader(headers, "Authorization",
                "Basic " + Base64.getEncoder().encodeToString(user.getBytes(StandardCharsets.UTF_8)));
        return url.substring(0, sep + 3) + url.substring(at + 1);
    }

    private String logo(String logo, String alt) {
        String l = blank(logo) ? alt : logo.trim();
        if (blank(l) || l.startsWith("data:")) {
            return null;
        }
        if (l.contains("://")) {
            return l;
        }
        String prefix = header.get("url-logo");
        if (!blank(prefix)) {
            return prefix.trim() + l;
        }
        if (base.regionMatches(true, 0, "http", 0, 4)) {
            try {
                return new URL(new URL(base), l).toString();
            } catch (MalformedURLException e) {
                return null;
            }
        }
        return null;
    }

    /** The last path segment without its extension; the host when that is a number or empty. */
    static String nameFromUrl(String url) {
        String path = path(url);
        int slash = path.lastIndexOf('/');
        String last = path.substring(slash + 1);
        int dot = last.lastIndexOf('.');
        if (dot > 0) {
            last = last.substring(0, dot);
        }
        last = decode(last, true).trim();
        if (!last.isEmpty() && !last.matches("\\d+")) {
            return last;
        }
        int sep = url.indexOf("://");
        String rest = sep < 0 ? url : url.substring(sep + 3);
        int end = 0;
        while (end < rest.length() && "/?#:".indexOf(rest.charAt(end)) < 0) {
            end++;
        }
        String host = rest.substring(0, end);
        int at = host.lastIndexOf('@');
        return at >= 0 ? host.substring(at + 1) : host;
    }

    /** The URL's path without query, fragment or host. */
    static String path(String url) {
        int sep = url.indexOf("://");
        int start = sep < 0 ? 0 : url.indexOf('/', sep + 3);
        if (start < 0) {
            return "";
        }
        int end = url.length();
        for (int i = start; i < url.length(); i++) {
            char ch = url.charAt(i);
            if (ch == '?' || ch == '#') {
                end = i;
                break;
            }
        }
        return url.substring(start, end);
    }

    /** The stream id of an Xtream URL: /live/U/P/123.ts, /U/P/123 or /movie/U/P/123.mkv. */
    static String xtreamId(String url) {
        String path = path(url);
        int slash = path.lastIndexOf('/');
        String last = path.substring(slash + 1);
        int dot = last.indexOf('.');
        String stem = dot < 0 ? last : last.substring(0, dot);
        return stem.matches("\\d+") ? stem : null;
    }

    /** "h" and 10 hex digits of a 64-bit FNV-1a hash of name and URL. */
    static String hashId(String name, String url) {
        long h = 0xcbf29ce484222325L;
        String s = name + "\n" + url;
        for (int i = 0; i < s.length(); i++) {
            h ^= s.charAt(i);
            h *= 0x100000001b3L;
        }
        return "h" + String.format(Locale.ROOT, "%010x", h & 0xFFFFFFFFFFL);
    }

    private static String number(String raw) {
        String t = raw.trim();
        int dot = t.indexOf('.');
        if (dot >= 0) {
            t = t.substring(0, dot);
        }
        return t.matches("\\d{1,6}") ? t.replaceFirst("^0+(?=\\d)", "") : "";
    }

    private static String firstGroup(String groups) {
        int semi = groups.indexOf(';');
        return (semi >= 0 ? groups.substring(0, semi) : groups).trim();
    }

    /** Decodes %XX (UTF-8) and, when plus is set, + as a space; bad escapes stay as they are. */
    static String decode(String s, boolean plus) {
        if (s.indexOf('%') < 0 && (!plus || s.indexOf('+') < 0)) {
            return s;
        }
        byte[] out = new byte[s.length() * 3];
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '%' && i + 2 < s.length() && hex(s.charAt(i + 1)) >= 0 && hex(s.charAt(i + 2)) >= 0) {
                out[n++] = (byte) (hex(s.charAt(i + 1)) * 16 + hex(s.charAt(i + 2)));
                i += 2;
            } else if (ch == '+' && plus) {
                out[n++] = ' ';
            } else {
                byte[] b = String.valueOf(ch).getBytes(StandardCharsets.UTF_8);
                if (Character.isHighSurrogate(ch) && i + 1 < s.length()) {
                    b = s.substring(i, i + 2).getBytes(StandardCharsets.UTF_8);
                    i++;
                }
                System.arraycopy(b, 0, out, n, b.length);
                n += b.length;
            }
        }
        return new String(out, 0, n, StandardCharsets.UTF_8);
    }

    private static boolean hasPercentEscape(String s) {
        for (int i = s.indexOf('%'); i >= 0 && i + 2 < s.length(); i = s.indexOf('%', i + 1)) {
            if (hex(s.charAt(i + 1)) >= 0 && hex(s.charAt(i + 2)) >= 0) {
                return true;
            }
        }
        return false;
    }

    private static int hex(char c) {
        return c >= '0' && c <= '9' ? c - '0' : c >= 'a' && c <= 'f' ? c - 'a' + 10 : c >= 'A' && c <= 'F' ? c - 'A' + 10 : -1;
    }

    private static String unquote(String v) {
        return v.length() >= 2 && v.charAt(0) == '"' && v.charAt(v.length() - 1) == '"'
                ? v.substring(1, v.length() - 1) : v;
    }

    private static String trim(String s) {
        int start = 0;
        int end = s.length();
        while (start < end && (s.charAt(start) == ' ' || s.charAt(start) == '\t')) {
            start++;
        }
        while (end > start && (s.charAt(end - 1) == ' ' || s.charAt(end - 1) == '\t')) {
            end--;
        }
        return s.substring(start, end);
    }

    private static int skipSpace(String s, int i) {
        while (i < s.length() && (s.charAt(i) == ' ' || s.charAt(i) == '\t')) {
            i++;
        }
        return i;
    }

    private static boolean starts(String line, String tag) {
        return line.regionMatches(true, 0, tag, 0, tag.length());
    }

    private static boolean blank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String first(Map<String, String> a, String... keys) {
        for (String k : keys) {
            String v = a.get(k);
            if (!blank(v)) {
                return v.trim();
            }
        }
        return "";
    }

    private static void put(Map<String, String> m, String key, String value) {
        if (!blank(value)) {
            m.put(key, value);
        }
    }

    private static String str(JSONObject o, String key) {
        Object v = o.opt(key);
        return v == null || v == JSONObject.NULL ? "" : v.toString();
    }

    private Map<String, String> vlcHeaders() {
        if (vlcHeaders == null) {
            vlcHeaders = new LinkedHashMap<>();
        }
        return vlcHeaders;
    }

    private Map<String, String> httpHeaders() {
        if (httpHeaders == null) {
            httpHeaders = new LinkedHashMap<>();
        }
        return httpHeaders;
    }

    /** One shared copy of each group name and prop key across a 50k-entry list. */
    private String intern(String s) {
        Object known = pool.putIfAbsent(s, s);
        return known == null ? s : (String) known;
    }

    /** Thousands of channels often carry the same headers (User-Agent: Virat); keep one map. */
    @SuppressWarnings("unchecked")
    private Map<String, String> shared(Map<String, String> headers) {
        if (headers.isEmpty()) {
            return null;
        }
        Object known = pool.putIfAbsent(headers, headers);
        return known == null ? headers : (Map<String, String>) known;
    }

    private static Set<String> set(String... values) {
        return new HashSet<>(Arrays.asList(values));
    }

    /** readLine() with a length cap: an over-long line comes back empty instead of filling memory. */
    private static final class Lines {
        private final Reader in;
        private final char[] buf = new char[16384];
        private final StringBuilder line = new StringBuilder(512);
        private int pos;
        private int len;
        private boolean afterCr;

        Lines(Reader in) {
            this.in = in;
        }

        String next() throws IOException {
            line.setLength(0);
            boolean over = false;
            while (true) {
                if (pos == len) {
                    len = in.read(buf);
                    pos = 0;
                    if (len <= 0) {
                        len = 0;
                        return line.length() > 0 || over ? (over ? "" : line.toString()) : null;
                    }
                }
                if (afterCr) {
                    afterCr = false;
                    if (buf[pos] == '\n') {
                        pos++;
                        continue;
                    }
                }
                int start = pos;
                while (pos < len && buf[pos] != '\n' && buf[pos] != '\r') {
                    pos++;
                }
                if (!over) {
                    if (line.length() + pos - start > MAX_LINE) {
                        over = true;
                        line.setLength(0);
                    } else {
                        line.append(buf, start, pos - start);
                    }
                }
                if (pos < len) {
                    afterCr = buf[pos] == '\r';
                    pos++;
                    return over ? "" : line.toString();
                }
            }
        }
    }
}
