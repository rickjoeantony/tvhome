package dev.tvhome;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.ConnectException;
import java.net.MalformedURLException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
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
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A Stalker / Ministra portal ("portal URL + MAC" subscriptions, also served by Xtream-style
 * panels at /portal.php), speaking as a MAG box: finds the API endpoint by trial handshakes, keeps
 * one session token per source (renewed by one thread at a time when the portal drops it), lists
 * genres and channels, and asks for a fresh stream link just before playing, since portal links
 * expire within seconds. Blocking calls; worker threads only. No android.* use, so it runs in JVM
 * tests. Protocol notes: /tmp/iptv/research-stalker.md.
 */
final class StalkerClient {

    /** Channel props key: "1" when the cmd is a placeholder that create_link must turn into a URL. */
    static final String NEEDS_LINK = "stalker-link";

    private static final String VER = "ImageDescription: 0.2.18-r23-250; ImageDate: Wed Aug 29 10:49:53 EEST 2018; "
            + "PORTAL version: 5.6.9; API Version: JS API version: 343; STB API version: 146; "
            + "Player Engine version: 0x58c";
    private static final int TIMEOUT_MS = 15000;
    private static final int LIST_TIMEOUT_MS = 90000;
    private static final int PAGE_TIMEOUT_MS = 30000;
    private static final int MAX_CHARS = 16 << 20;
    private static final long REAUTH_WINDOW_MS = 5 * 60 * 1000;
    private static final long DAY_MS = 24L * 60 * 60 * 1000;
    private static final Pattern PLAYABLE = Pattern.compile("^(https?|rtsp|rtmp|udp|rtp)://.*",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PLACEHOLDER_PATH = Pattern.compile("^/ch/\\d+_?$");

    private static final Map<String, StalkerClient> CLIENTS = new HashMap<>();

    /** The portal said the session or MAC isn't valid ("Authorization failed."). */
    private static final class AuthFailed extends IOException {
        AuthFailed(String message) {
            super(message);
        }
    }

    /** Not a portal API at this address: 404, a web page, or no JSON. */
    private static final class NotPortal extends IOException {
        NotPortal() {
            super("No Stalker portal at this address");
        }
    }

    private static final class RateLimited extends IOException {
        RateLimited() {
            super("Portal is busy, try again in a minute");
        }
    }

    /** What forSource() compares, so an edited source gets a fresh session. */
    final String fingerprint;
    final String mac;
    private final String rawUrl;
    private final String tz;
    private final String ua;
    private final Map<String, String> extra;
    private final String sn;
    private final String deviceIdOverride;
    private final String deviceId2Override;
    private final String signatureOverride;
    private final boolean derive;
    private final String login;
    private final String password;

    private volatile String endpoint;
    private volatile String root;
    private volatile String prefix;
    private volatile String token;
    private volatile String random = "";
    private volatile boolean notValid;
    private volatile JSONObject profile;
    private final Object authLock = new Object();
    private final long[] reauths = new long[3];
    private int reauthIndex;

    private StalkerClient(IptvSource s, String fingerprint) throws IOException {
        this.fingerprint = fingerprint;
        this.rawUrl = s.url.trim();
        this.mac = normaliseMac(s.mac);
        if (mac == null) {
            throw new IOException("MAC address should look like 00:1A:79:12:34:56");
        }
        String zone = TimeZone.getDefault().getID();
        this.tz = zone.contains("/") ? zone : "Europe/London";
        this.ua = UserAgents.DEFAULT.equals(s.uaTemplate) ? UserAgents.MAG_UA
                : UserAgents.forTemplate(s.uaTemplate, s.userAgent);
        this.extra = new LinkedHashMap<>();
        IptvHttp.putHeaders(extra, s.extraHeaders);
        this.sn = s.serial.trim().isEmpty() ? serial(mac) : s.serial.trim();
        this.deviceIdOverride = s.deviceId.trim();
        this.deviceId2Override = s.deviceId2.trim();
        this.signatureOverride = s.signature.trim();
        this.derive = s.deriveIds;
        this.login = s.username.trim();
        this.password = s.password;
    }

    /**
     * The client for this source, kept while the source's portal settings stay the same, so the
     * token survives between refreshes and plays. savedEndpoint and savedToken (may be null) seed a
     * new client from the last session, so a restart doesn't need a new discovery.
     */
    static synchronized StalkerClient forSource(IptvSource s, String savedEndpoint, String savedToken)
            throws IOException {
        String fp = fingerprint(s);
        StalkerClient c = CLIENTS.get(s.id);
        if (c == null || !c.fingerprint.equals(fp)) {
            c = new StalkerClient(s, fp);
            if (savedEndpoint != null && !savedEndpoint.isEmpty()) {
                c.useEndpoint(savedEndpoint);
                c.token = savedToken == null || savedToken.isEmpty() ? null : savedToken;
            }
            CLIENTS.put(s.id, c);
        }
        return c;
    }

    static synchronized void forget(String sourceId) {
        CLIENTS.remove(sourceId);
    }

    static String fingerprint(IptvSource s) {
        return String.join("\n", s.url.trim(), String.valueOf(normaliseMac(s.mac)), s.serial, s.deviceId,
                s.deviceId2, s.signature, String.valueOf(s.deriveIds), s.username, s.password, s.uaTemplate,
                s.userAgent, s.extraHeaders.toString());
    }

    /** The endpoint and token to save for next time; null before a session. */
    String endpoint() {
        return endpoint;
    }

    String token() {
        return token;
    }

    /** 00:1A:79:AB:CD:EF from any case and -, ., : or no separators; null when not 12 hex digits. */
    static String normaliseMac(String raw) {
        if (raw == null) {
            return null;
        }
        String hex = raw.trim().replaceAll("[\\s:.\\-]", "").toUpperCase(Locale.ROOT);
        if (!hex.matches("[0-9A-F]{12}")) {
            return null;
        }
        StringBuilder sb = new StringBuilder(17);
        for (int i = 0; i < 12; i += 2) {
            if (i > 0) {
                sb.append(':');
            }
            sb.append(hex, i, i + 2);
        }
        return sb.toString();
    }

    // --- Identity (research-stalker.md 3.3) ------------------------------------------------------

    /** MD5(mac)[0:13], the serial most MAC apps send. */
    static String serial(String mac) {
        return hex("MD5", mac).substring(0, 13);
    }

    String deviceId() {
        return !deviceIdOverride.isEmpty() ? deviceIdOverride : derive ? hex("SHA-256", sn) : "";
    }

    String deviceId2() {
        return !deviceId2Override.isEmpty() ? deviceId2Override : derive ? hex("SHA-256", mac) : "";
    }

    String signature() {
        if (!signatureOverride.isEmpty()) {
            return signatureOverride;
        }
        if (!derive) {
            return "";
        }
        return random.isEmpty() ? hex("SHA-256", sn + mac) : hex("SHA-256", random);
    }

    /** Upper-case hex digest of the UTF-8 text. */
    static String hex(String algorithm, String text) {
        try {
            byte[] d = MessageDigest.getInstance(algorithm).digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) {
                sb.append(String.format(Locale.ROOT, "%02X", b & 0xFF));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // --- Endpoint discovery and session ----------------------------------------------------------

    /** API endpoints to try for what the user pasted, most likely first (research 1.3). */
    static List<String> candidates(String raw) throws IOException {
        String s = raw.trim();
        if (!s.contains("://")) {
            s = "http://" + s;
        }
        s = s.replaceAll("[#?].*$", "");
        URL u;
        try {
            u = new URL(s);
        } catch (MalformedURLException e) {
            throw new IOException("The portal address doesn't look like http://host:port/c/");
        }
        if (u.getHost().isEmpty()) {
            throw new IOException("The portal address doesn't look like http://host:port/c/");
        }
        String rootUrl = u.getProtocol().toLowerCase(Locale.ROOT) + "://" + u.getHost()
                + (u.getPort() >= 0 ? ":" + u.getPort() : "");
        String path = u.getPath().replaceAll("(?i)/index\\.html?$", "").replaceAll("/+$", "");
        Set<String> out = new LinkedHashSet<>();
        if (path.toLowerCase(Locale.ROOT).endsWith(".php")) {
            out.add(rootUrl + path);
        }
        String p = path;
        for (String before = null; !p.equals(before); ) {
            before = p;
            p = p.replaceAll("(?i)(/server/load\\.php|/portal\\.php|/magload\\.php|/server|/c|/c_|/client)$", "");
        }
        if (p.toLowerCase(Locale.ROOT).contains("stalker_portal")) {
            out.add(rootUrl + p + "/server/load.php");
        }
        out.add(rootUrl + p + "/portal.php");
        out.add(rootUrl + p + "/server/load.php");
        out.add(rootUrl + "/portal.php");
        out.add(rootUrl + "/server/load.php");
        out.add(rootUrl + "/stalker_portal/server/load.php");
        out.add(rootUrl + p + "/c/portal.php");
        out.add(rootUrl + "/magLoad.php");
        return new ArrayList<>(out);
    }

    private void useEndpoint(String url) {
        endpoint = url;
        try {
            URL u = new URL(url);
            root = u.getProtocol() + "://" + u.getHost() + (u.getPort() >= 0 ? ":" + u.getPort() : "");
            prefix = u.getPath().replaceAll("(?i)(/c)?/(server/load|portal|magload)\\.php$", "");
        } catch (MalformedURLException e) {
            root = "";
            prefix = "";
        }
    }

    /** Makes sure there is a session: discovery (or the saved endpoint), handshake, profile. */
    private void session() throws IOException {
        if (profile != null) {
            return;
        }
        synchronized (authLock) {
            if (profile == null) {
                connect();
            }
        }
    }

    private void connect() throws IOException {
        if (endpoint != null) {
            try {
                handshake();
                profile(false);
                return;
            } catch (NotPortal | IptvHttp.HttpError e) {
                token = null;
                // The saved endpoint moved; discover again.
            }
        }
        for (String candidate : candidates(rawUrl)) {
            useEndpoint(candidate);
            try {
                handshake();
            } catch (UnknownHostException e) {
                throw new IOException("Can't find the portal's server (check the address)");
            } catch (ConnectException | NoRouteToHostException e) {
                throw new IOException("Can't connect to the portal");
            } catch (SocketTimeoutException e) {
                throw new IOException("The portal did not answer in time");
            } catch (IOException e) {
                continue;
            }
            // The probe's token is the session's: a second handshake would mint another one.
            profile(false);
            return;
        }
        String fromScript = xpcomEndpoint();
        if (fromScript != null) {
            useEndpoint(fromScript);
            handshake();
            profile(false);
            return;
        }
        endpoint = null;
        throw new IOException("No Stalker portal found at this address");
    }

    /** MacReplay's trick: the portal's own xpcom.common.js names its API (this.ajax_loader=...). */
    private String xpcomEndpoint() {
        String[] dirs = {"/c/", "/client/", "/c_/", "/stalker_portal/c/", "/stalker_portal/c_/"};
        String rootUrl;
        try {
            URL first = new URL(candidates(rawUrl).get(0));
            rootUrl = first.getProtocol() + "://" + first.getHost() + (first.getPort() >= 0 ? ":" + first.getPort() : "");
        } catch (IOException e) {
            return null;
        }
        for (String dir : dirs) {
            try {
                String js = IptvHttp.text(rootUrl + dir + "xpcom.common.js", headers(false), TIMEOUT_MS, MAX_CHARS)
                        .replaceAll("[\\s'\"+]", "");
                Matcher m = Pattern.compile("this\\.ajax_loader=(.*?\\.php);").matcher(js);
                if (m.find()) {
                    URL r = new URL(rootUrl);
                    String host = r.getHost() + (r.getPort() >= 0 ? ":" + r.getPort() : "");
                    String path = dir.replaceAll("/c_?/$|/client/$", "").replaceFirst("^/", "");
                    String url = m.group(1).replace("this.portal_protocol", r.getProtocol())
                            .replace("this.portal_ip", host).replace("this.portal_path", path)
                            .replace("//server", "/server");
                    if (url.startsWith("http")) {
                        return url;
                    }
                }
            } catch (IOException ignored) {
                // Try the next folder.
            }
        }
        return null;
    }

    private void handshake() throws IOException {
        JSONObject js = object(js(get("type=stb&action=handshake&token=" + enc(token == null ? "" : token)
                + "&prehash=0", false, TIMEOUT_MS)));
        String t = js == null ? "" : IptvChannel.str(js, "token");
        if (t.isEmpty()) {
            throw new NotPortal();
        }
        token = t;
        random = IptvChannel.str(js, "random");
        notValid = XtreamClient.number(js.opt("not_valid")) == 1;
    }

    private void profile(boolean secondStep) throws IOException {
        String d1 = deviceId();
        String d2 = deviceId2();
        String metrics;
        try {
            metrics = new JSONObject().put("mac", mac).put("sn", sn).put("model", "MAG250").put("type", "STB")
                    .put("uid", d2).put("random", random).toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        String q = "type=stb&action=get_profile&hd=1&ver=" + enc(VER) + "&num_banks=2&sn=" + enc(sn)
                + "&stb_type=MAG250&client_type=STB&image_version=218&video_out=hdmi"
                + "&device_id=" + enc(d1) + "&device_id2=" + enc(d2) + "&signature=" + enc(signature())
                + "&auth_second_step=" + (secondStep ? 1 : 0) + "&hw_version=1.7-BD-00"
                + "&not_valid_token=" + (notValid ? 1 : 0) + "&metrics=" + enc(metrics)
                + "&hw_version_2=" + hex("SHA-1", mac).toLowerCase(Locale.ROOT)
                + "&timestamp=" + System.currentTimeMillis() / 1000 + "&api_signature=262&prehash=0";
        JSONObject p;
        try {
            p = object(js(get(q, true, TIMEOUT_MS)));
        } catch (AuthFailed e) {
            throw new IOException("Portal rejected the MAC address");
        }
        if (p == null) {
            throw new IOException("Portal rejected the MAC address (empty profile)");
        }
        int status = (int) XtreamClient.number(p.opt("status"));
        if (status == 2) {
            if (secondStep) {
                throw new IOException("Portal refused the login");
            }
            if (login.isEmpty()) {
                throw new IOException("Portal needs a login and password");
            }
            Object ok = js(get("type=stb&action=do_auth&login=" + enc(login) + "&password=" + enc(password)
                    + "&device_id=" + enc(d1) + "&device_id2=" + enc(d2), true, TIMEOUT_MS));
            if (!Boolean.TRUE.equals(ok) && !"true".equals(String.valueOf(ok)) && !"1".equals(String.valueOf(ok))) {
                throw new IOException("Wrong portal login or password");
            }
            profile(true);
            return;
        }
        if (status == 1) {
            String msg = stripHtml(IptvChannel.str(p, "block_msg"));
            if (msg.isEmpty()) {
                msg = stripHtml(IptvChannel.str(p, "msg"));
            }
            if ((msg + IptvChannel.str(p, "msg")).toLowerCase(Locale.ROOT).contains("device conflict")) {
                throw new IOException("Portal has locked this MAC to another device ID: enter it in the source, "
                        + "or ask the provider to reset it");
            }
            throw new IOException(msg.isEmpty() ? "Portal rejected the MAC address" : "Portal: " + msg);
        }
        profile = p;
    }

    /** Renews the session once for everyone who saw spentToken fail; refuses a MAC fight. */
    private void reauth(String spentToken) throws IOException {
        synchronized (authLock) {
            String current = token;
            if (profile != null && current != null && !current.equals(spentToken)) {
                return;
            }
            long now = System.currentTimeMillis();
            if (now - reauths[reauthIndex] < REAUTH_WINDOW_MS) {
                throw new IOException("This MAC address is in use on another device");
            }
            reauths[reauthIndex] = now;
            reauthIndex = (reauthIndex + 1) % reauths.length;
            profile = null;
            try {
                handshake();
                profile(false);
            } catch (NotPortal e) {
                connect();
            }
        }
    }

    /** An authenticated call: renews the session once on "Authorization failed.", backs off on 429/503. */
    private Object call(String query, int timeoutMs) throws IOException {
        session();
        boolean renewed = false;
        for (int busy = 0; ; ) {
            String spent = token;
            try {
                Object js = js(get(query, true, timeoutMs));
                if (js != null && !Boolean.FALSE.equals(js) || renewed) {
                    return js;
                }
            } catch (AuthFailed e) {
                if (renewed) {
                    throw new IOException(e.getMessage().startsWith("Access denied")
                            ? "Portal account is blocked or not registered" : "Portal rejected the session");
                }
            } catch (RateLimited e) {
                if (++busy > 2) {
                    throw e;
                }
                sleep(busy == 1 ? 2000 : 5000);
                continue;
            }
            reauth(spent);
            renewed = true;
        }
    }

    private String get(String query, boolean auth, int timeoutMs) throws IOException {
        try (IptvHttp.Response r = IptvHttp.open(endpoint + "?" + query + "&JsHttpRequest=1-xml", headers(auth),
                timeoutMs)) {
            check(r.code);
            return r.text(MAX_CHARS);
        }
    }

    private static void check(int code) throws IOException {
        if (code == 404) {
            throw new NotPortal();
        }
        if (code == 429 || code == 503) {
            throw new RateLimited();
        }
        if (code >= 400) {
            throw new IptvHttp.HttpError(code, "Portal error (HTTP " + code + ")");
        }
    }

    /** MAG box headers; the token only on authenticated calls (and never to another host). */
    private Map<String, String> headers(boolean auth) {
        Map<String, String> h = new LinkedHashMap<>(extra);
        IptvHttp.putHeader(h, "User-Agent", ua);
        IptvHttp.putHeader(h, "X-User-Agent", UserAgents.MAG_X_USER_AGENT);
        IptvHttp.putHeader(h, "Referer", root + prefix + "/c/");
        IptvHttp.putHeader(h, "Accept", "*/*");
        String cookie = "mac=" + enc(mac) + "; stb_lang=en; timezone=" + enc(tz);
        String t = token;
        if (auth && t != null) {
            cookie += "; token=" + enc(t);
            IptvHttp.putHeader(h, "Authorization", "Bearer " + t);
        }
        IptvHttp.putHeader(h, "Cookie", cookie);
        return h;
    }

    /** The {"js": ...} payload, null when empty; plain-text answers mean the session is gone. */
    private static Object js(String body) throws IOException {
        String t = body.trim();
        if (isAuthMarker(t)) {
            throw new AuthFailed(t);
        }
        if (t.isEmpty()) {
            return null;
        }
        // PHP warnings can come before the JSON.
        int i = t.indexOf('{');
        int j = t.lastIndexOf('}');
        if (i < 0 || j < i) {
            throw new NotPortal();
        }
        try {
            Object js = new JSONObject(t.substring(i, j + 1)).opt("js");
            return js == null || js == JSONObject.NULL || "".equals(js) ? null : js;
        } catch (JSONException e) {
            throw new NotPortal();
        }
    }

    private static boolean isAuthMarker(String t) {
        return t.startsWith("Authorization failed") || t.startsWith("Access denied")
                || t.startsWith("Unauthorized request") || t.startsWith("Identification failed");
    }

    // --- Channels --------------------------------------------------------------------------------

    /**
     * Every subscribed channel: one get_all_channels call, else get_ordered_list page by page.
     * adult adds the parental-locked genres, which get_all_channels leaves out.
     */
    List<IptvChannel> channels(String sourceId, boolean adult) throws IOException {
        session();
        Map<String, String> genres = new HashMap<>();
        List<String> locked = new ArrayList<>();
        try {
            JSONArray list = array(call("type=itv&action=get_genres", TIMEOUT_MS));
            for (int i = 0; list != null && i < list.length(); i++) {
                JSONObject g = list.optJSONObject(i);
                String id = g == null ? "" : IptvChannel.str(g, "id");
                if (id.isEmpty() || id.equals("*") || id.equals("dvb") || id.equals("pvr")) {
                    continue;
                }
                String title = IptvChannel.str(g, "title").trim();
                genres.put(id, title.isEmpty() ? id : title);
                if (XtreamClient.number(g.opt("censored")) == 1) {
                    locked.add(id);
                }
            }
        } catch (IOException e) {
            // Channels still list without genre names.
        }
        Map<Object, Object> pool = new HashMap<>();
        List<IptvChannel> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        IOException failure = null;
        try {
            allChannels(sourceId, genres, pool, out, seen);
        } catch (IOException e) {
            failure = e;
        }
        if (out.isEmpty()) {
            try {
                page(sourceId, "*", genres, pool, out, seen);
            } catch (IOException e) {
                if (out.isEmpty()) {
                    throw failure != null ? failure : e;
                }
            }
        }
        if (adult) {
            for (String genre : locked) {
                try {
                    page(sourceId, genre, genres, pool, out, seen);
                } catch (IOException ignored) {
                    // Keep what the other genres gave.
                }
            }
        }
        return out;
    }

    private void allChannels(String sourceId, Map<String, String> genres, Map<Object, Object> pool,
            List<IptvChannel> out, Set<String> seen) throws IOException {
        for (int attempt = 0; attempt < 2; attempt++) {
            String spent = token;
            StringBuilder head = new StringBuilder();
            int rows;
            try (IptvHttp.Response r = IptvHttp.open(endpoint + "?type=itv&action=get_all_channels"
                    + "&force_ch_link_check=&JsHttpRequest=1-xml", headers(true), LIST_TIMEOUT_MS)) {
                check(r.code);
                rows = IptvHttp.eachRow(r.reader(), o -> add(sourceId, o, genres, pool, out, seen), head);
            }
            if (rows > 0 || attempt > 0 || !isAuthMarker(head.toString().trim())) {
                return;
            }
            reauth(spent);
        }
    }

    private void page(String sourceId, String genre, Map<String, String> genres, Map<Object, Object> pool,
            List<IptvChannel> out, Set<String> seen) throws IOException {
        long total = -1;
        long per = 14;
        for (int p = 1; p <= 2000; p++) {
            Object js = call("type=itv&action=get_ordered_list&genre=" + enc(genre)
                    + "&force_ch_link_check=&fav=0&sortby=number&hd=0&p=" + p, PAGE_TIMEOUT_MS);
            JSONArray data = array(js);
            if (data == null || data.length() == 0) {
                return;
            }
            if (p == 1 && js instanceof JSONObject) {
                total = XtreamClient.number(((JSONObject) js).opt("total_items"));
                long n = XtreamClient.number(((JSONObject) js).opt("max_page_items"));
                per = n > 0 ? n : data.length();
            }
            int fresh = 0;
            for (int i = 0; i < data.length(); i++) {
                JSONObject o = data.optJSONObject(i);
                if (o != null && !seen.contains(IptvChannel.str(o, "id"))) {
                    fresh++;
                    add(sourceId, o, genres, pool, out, seen);
                }
            }
            // Some portals repeat the last page forever.
            if (fresh == 0 || total > 0 && p >= (total + per - 1) / per) {
                return;
            }
            sleep(75);
        }
    }

    private void add(String sourceId, JSONObject o, Map<String, String> genres, Map<Object, Object> pool,
            List<IptvChannel> out, Set<String> seen) {
        String id = IptvChannel.str(o, "id");
        if (id.isEmpty() || !seen.add(id)) {
            return;
        }
        String cmd = IptvChannel.str(o, "cmd").trim();
        JSONArray cmds = o.optJSONArray("cmds");
        JSONObject first = cmds == null ? null : cmds.optJSONObject(0);
        if (cmd.isEmpty() && first != null) {
            cmd = IptvChannel.str(first, "url").trim();
        }
        if (cmd.isEmpty() || cmd.startsWith("udp://wtf") || XtreamClient.number(o.has("open") ? o.opt("open") : 1) == 0) {
            return;
        }
        boolean link = flag(o.opt("use_http_tmp_link")) || flag(o.opt("use_load_balancing"))
                || flag(o.opt("wowza_tmp_link")) || isPlaceholder(stripSolution(cmd))
                || first != null && (flag(first.opt("use_http_tmp_link")) || flag(first.opt("flussonic_tmp_link")));
        String group = genres.getOrDefault(IptvChannel.str(o, "tv_genre_id"), "");
        Object known = pool.putIfAbsent(group, group);
        group = known == null ? group : (String) known;
        String number = IptvChannel.str(o, "number").trim();
        int archiveDays = (int) XtreamClient.number(o.opt("tv_archive_duration"));
        boolean archive = flag(o.opt("tv_archive")) || archiveDays > 0;
        Map<String, String> props = null;
        if (link || archive) {
            props = new LinkedHashMap<>();
            if (link) {
                props.put(NEEDS_LINK, "1");
            }
            if (archive) {
                props.put(Catchup.MODE, "stalker");
                props.put(Catchup.DAYS, String.valueOf(archiveDays > 0 ? archiveDays : 1));
            }
        }
        out.add(new IptvChannel(sourceId, id, number.isEmpty() ? String.valueOf(out.size() + 1) : number,
                IptvChannel.str(o, "name").trim(), group, logo(IptvChannel.str(o, "logo").trim()), cmd, null, props,
                IptvChannel.str(o, "xmltv_id").trim(), false));
    }

    /** research-stalker.md 5.1: absolute, /path on the portal host, or a file under misc/logos. */
    private String logo(String logo) {
        if (logo.isEmpty() || logo.startsWith("data:")) {
            return null;
        }
        if (logo.contains("://")) {
            return logo;
        }
        return logo.startsWith("/") ? root + logo : root + prefix + "/misc/logos/320/" + logo;
    }

    // --- Playing ---------------------------------------------------------------------------------

    /**
     * The URL to play now. Placeholder commands go through create_link; never cache the answer,
     * since portal links last seconds and are often single-use.
     */
    String link(IptvChannel ch) throws IOException {
        if (!"1".equals(ch.props.get(NEEDS_LINK))) {
            String direct = playable(ch.url);
            if (direct != null) {
                return direct;
            }
        }
        String error = "";
        for (int i = 0; i < 2; i++) {
            Object js = call("type=itv&action=create_link&cmd=" + enc(ch.url)
                    + "&series=&forced_storage=0&disable_ad=1&download=0&force_ch_link_check=0", TIMEOUT_MS);
            JSONObject o = js instanceof JSONArray ? lastNonAdvert((JSONArray) js) : object(js);
            error = o == null ? "" : IptvChannel.str(o, "error");
            String url = o == null ? null : playable(IptvChannel.str(o, "cmd"));
            if (url != null && error.isEmpty()) {
                return url;
            }
            if (error.equals("limit") || error.equals("access_denied")) {
                break;
            }
        }
        switch (error) {
            case "limit":
                throw new IOException("Too many devices are watching on this account");
            case "access_denied":
                throw new IOException("This channel is not in your package");
            case "link_fault":
                throw new IOException("The portal could not make a link for this channel");
            default:
                throw new IOException("Nothing to play on this channel right now");
        }
    }

    /** A catch-up link from create_link with archive=1 and the programme's start and end. */
    String archiveLink(IptvChannel ch, long start, long end) throws IOException {
        String error = "";
        for (int i = 0; i < 2; i++) {
            Object js = call("type=itv&action=create_link&cmd=" + enc(ch.url)
                    + "&series=&forced_storage=0&disable_ad=1&download=0&force_ch_link_check=0"
                    + "&archive=1&start=" + (start / 1000) + "&end=" + (end / 1000), TIMEOUT_MS);
            JSONObject o = js instanceof JSONArray ? lastNonAdvert((JSONArray) js) : object(js);
            error = o == null ? "" : IptvChannel.str(o, "error");
            String url = o == null ? null : playable(IptvChannel.str(o, "cmd"));
            if (url != null && error.isEmpty()) {
                return url;
            }
            if (error.equals("limit") || error.equals("access_denied")) {
                break;
            }
        }
        switch (error) {
            case "limit":
                throw new IOException("Too many devices are watching on this account");
            case "access_denied":
                throw new IOException("This channel is not in your package");
            case "link_fault":
                throw new IOException("The portal could not make a catch-up link for this channel");
            default:
                throw new IOException("This channel has no catch-up");
        }
    }

    /** Best-effort channel guide for the local day starting at dayStart, oldest first. */
    List<Programme> programmes(IptvChannel ch, long dayStart) {
        try {
            Object js = call("type=itv&action=get_epg_info&period=1&for_epg=1&ch_id=" + enc(ch.id), TIMEOUT_MS);
            JSONArray rows = array(js);
            if (rows == null && js instanceof JSONObject) {
                JSONObject o = (JSONObject) js;
                // Ministra answers {data: {"<ch_id>": [...]}}, every channel keyed by its id.
                JSONObject byChannel = o.optJSONObject("data");
                rows = byChannel == null ? null : byChannel.optJSONArray(ch.id);
                for (String key : new String[]{"epg", "epg_listings", "items"}) {
                    if (rows == null) {
                        rows = o.optJSONArray(key);
                    }
                }
            }
            if (rows == null) {
                return Collections.emptyList();
            }
            long now = System.currentTimeMillis();
            long dayEnd = dayStart + DAY_MS;
            int days = Catchup.days(ch);
            long windowStart = now - days * DAY_MS;
            List<Programme> out = new ArrayList<>();
            for (int i = 0; i < rows.length(); i++) {
                JSONObject item = rows.optJSONObject(i);
                if (item == null) {
                    continue;
                }
                // The unix timestamps first: "time" is in the portal's clock, which may not be the TV's.
                long start = XtreamClient.epochMs(item.opt("start_timestamp"));
                if (start <= 0) {
                    start = XtreamClient.epochMs(item.has("time") ? item.opt("time") : item.opt("start"));
                }
                long end = XtreamClient.epochMs(item.opt("stop_timestamp"));
                if (end <= 0) {
                    end = XtreamClient.epochMs(item.has("time_to") ? item.opt("time_to") : item.opt("end"));
                }
                if (start <= 0 || end <= start || end <= dayStart || start >= dayEnd) {
                    continue;
                }
                String title = stripHtml(IptvChannel.str(item, "name").trim());
                if (title.isEmpty()) {
                    title = stripHtml(IptvChannel.str(item, "title").trim());
                }
                String description = stripHtml(IptvChannel.str(item, "descr").trim());
                if (description.isEmpty()) {
                    description = stripHtml(IptvChannel.str(item, "description").trim());
                }
                boolean archived = !item.has("mark_archive") || XtreamClient.number(item.opt("mark_archive")) != 0;
                boolean catchup = archived && days > 0 && start < now && end >= windowStart;
                out.add(new Programme(title, description, start, end, catchup, IptvChannel.str(item, "id")));
            }
            out.sort((a, b) -> Long.compare(a.start, b.start));
            return out;
        } catch (IOException | RuntimeException e) {
            return Collections.emptyList();
        }
    }

    /** Headers for the stream: the MAG identity, but no token or cookie for the stream's host. */
    Map<String, String> streamHeaders() {
        Map<String, String> h = new LinkedHashMap<>(extra);
        IptvHttp.putHeader(h, "User-Agent", ua);
        IptvHttp.putHeader(h, "X-User-Agent", UserAgents.MAG_X_USER_AGENT);
        return h;
    }

    /** Best-effort account expiry text as the portal formats it, or "". */
    String expiry() {
        try {
            JSONObject info = object(call("type=account_info&action=get_main_info", TIMEOUT_MS));
            if (info != null) {
                String end = IptvChannel.str(info, "end_date").trim();
                if (end.isEmpty()) {
                    end = IptvChannel.str(info, "phone").trim();
                }
                if (!end.isEmpty()) {
                    return end;
                }
            }
        } catch (IOException ignored) {
            // Fall back to the profile.
        }
        JSONObject p = profile;
        if (p == null) {
            return "";
        }
        String billing = IptvChannel.str(p, "expire_billing_date").trim();
        if (!billing.isEmpty() && !billing.startsWith("0000")) {
            return billing;
        }
        return IptvChannel.str(p, "tariff_expired_date").trim();
    }

    /** "ffmpeg http://h/x" to "http://h/x", with %mac% filled in; null when not a real stream URL. */
    String playable(String cmd) {
        String s = stripSolution(cmd).replaceAll("(?i)%mac%", mac);
        return PLAYABLE.matcher(s).matches() && !s.startsWith("udp://wtf") && !isPlaceholder(s) ? s : null;
    }

    static String stripSolution(String cmd) {
        String s = cmd == null ? "" : cmd.trim();
        int space = s.indexOf(' ');
        if (space > 0 && !s.substring(0, space).contains("://")) {
            s = s.substring(space + 1).trim();
        }
        return s;
    }

    /** http://localhost/ch/123_ and friends: a stand-in that create_link replaces. */
    static boolean isPlaceholder(String url) {
        int sep = url.indexOf("://");
        if (sep < 0) {
            return false;
        }
        int end = sep + 3;
        while (end < url.length() && "/?#".indexOf(url.charAt(end)) < 0) {
            end++;
        }
        String host = url.substring(sep + 3, end).replaceAll(":\\d+$", "").toLowerCase(Locale.ROOT);
        if (host.isEmpty() || host.equals("localhost") || host.equals("127.0.0.1")) {
            return true;
        }
        return PLACEHOLDER_PATH.matcher(M3uParser.path(url)).matches();
    }

    private static JSONObject lastNonAdvert(JSONArray a) {
        for (int i = a.length() - 1; i >= 0; i--) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) {
                continue;
            }
            String media = IptvChannel.str(o, "media_type").toLowerCase(Locale.ROOT);
            String type = IptvChannel.str(o, "type").toLowerCase(Locale.ROOT);
            if (!media.equals("ad") && !media.equals("advert") && !type.equals("ad") && !type.equals("advert")
                    && !flag(o.opt("is_advert"))) {
                return o;
            }
        }
        return null;
    }

    // --- Helpers ---------------------------------------------------------------------------------

    private static boolean flag(Object v) {
        return v != null && v != JSONObject.NULL && XtreamClient.number(v) == 1;
    }

    private static JSONObject object(Object js) {
        return js instanceof JSONObject ? (JSONObject) js : null;
    }

    /** A list from js: an array, {data: [...]}, or nothing. */
    private static JSONArray array(Object js) {
        if (js instanceof JSONArray) {
            return (JSONArray) js;
        }
        return js instanceof JSONObject ? ((JSONObject) js).optJSONArray("data") : null;
    }

    private static String stripHtml(String s) {
        return s.replaceAll("(?i)<br\\s*/?>", " ").replaceAll("<[^>]*>", "").replaceAll("\\s+", " ").trim();
    }

    private static String enc(String v) {
        try {
            return URLEncoder.encode(v, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void sleep(long ms) throws IOException {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted");
        }
    }
}
