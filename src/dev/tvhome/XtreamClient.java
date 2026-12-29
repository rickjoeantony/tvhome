package dev.tvhome;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * An Xtream Codes account (classic XC, XUI.one, XC_VM and clones) through player_api.php: login
 * with clear reasons when it fails, live categories and streams as IptvChannels, and stream URLs
 * in the format the account allows (HLS when it can, since the built-in player prefers it).
 * Panels type numbers as strings, booleans as "0"/"1" and empty objects as [], so every field is
 * read leniently. Blocking calls; worker threads only. No android.* use, so it runs in JVM tests.
 */
final class XtreamClient {

    /** The panel answered, but the account itself is refused: no point trying get.php instead. */
    static final class AccountError extends IOException {
        AccountError(String message) {
            super(message);
        }
    }

    private static final int TIMEOUT_MS = 30000;
    private static final int LIST_TIMEOUT_MS = 90000;
    private static final int MAX_LOGIN_CHARS = 1 << 20;
    private static final int MAX_GUIDE_CHARS = 8 << 20;
    private static final long DAY_MS = 24L * 60 * 60 * 1000;
    private static final long WEEK_MS = 7L * 24 * 60 * 60 * 1000;

    /** scheme://host[:port] as the user entered it. */
    final String base;
    final String user;
    final String pass;
    private final Map<String, String> headers;

    /** From the last login: expiry (0 = never), connections, and whether HLS is allowed. */
    long expires;
    int maxConnections;
    int activeConnections;
    boolean hls;
    /** Where streams go: the base, or its https/port form when the login redirected there. */
    String streamBase;
    /** server_info's own idea of the address; panels behind proxies report internal hosts. */
    String serverBase = "";
    /** server_info.timezone ("Europe/London"), which timeshift start times are read in; "" if unsent. */
    String timezone = "";

    XtreamClient(String url, String user, String pass, Map<String, String> headers) throws IOException {
        String[] fromUrl = credentials(url);
        this.base = fromUrl != null ? fromUrl[0] : base(url);
        this.user = !user.isEmpty() || fromUrl == null ? user : fromUrl[1];
        this.pass = !pass.isEmpty() || fromUrl == null ? pass : fromUrl[2];
        this.headers = headers;
        this.streamBase = base;
        if (this.user.isEmpty()) {
            throw new AccountError("Enter the Xtream username and password");
        }
    }

    static XtreamClient forSource(IptvSource s) throws IOException {
        return new XtreamClient(s.url, s.username.trim(), s.password.trim(), UserAgents.sourceHeaders(s, false));
    }

    /**
     * {base, username, password} from a pasted get.php, player_api.php or xmltv.php link, or null
     * when the URL carries no credentials.
     */
    static String[] credentials(String url) {
        if (url == null) {
            return null;
        }
        int q = url.indexOf('?');
        if (q < 0) {
            return null;
        }
        String user = null;
        String pass = null;
        for (String kv : url.substring(q + 1).split("&")) {
            int eq = kv.indexOf('=');
            if (eq > 0) {
                String k = kv.substring(0, eq);
                String v = M3uParser.decode(kv.substring(eq + 1), true);
                if (k.equals("username")) {
                    user = v;
                } else if (k.equals("password")) {
                    pass = v;
                }
            }
        }
        if (user == null || pass == null || user.isEmpty()) {
            return null;
        }
        try {
            return new String[]{base(url), user, pass};
        } catch (IOException e) {
            return null;
        }
    }

    /** Whether a playlist URL is an Xtream get.php link with credentials. */
    static boolean isGetPhp(String url) {
        return url != null && credentials(url) != null
                && M3uParser.path(url).toLowerCase(Locale.ROOT).endsWith("/get.php");
    }

    /** scheme://host[:port]; a missing scheme means http. */
    static String base(String url) throws IOException {
        String s = url == null ? "" : url.trim();
        if (!s.contains("://")) {
            s = "http://" + s;
        }
        try {
            URL u = new URL(s);
            if (u.getHost().isEmpty()) {
                throw new MalformedURLException();
            }
            return u.getProtocol().toLowerCase(Locale.ROOT) + "://" + u.getHost()
                    + (u.getPort() >= 0 ? ":" + u.getPort() : "");
        } catch (MalformedURLException e) {
            throw new AccountError("The server address doesn't look like http://host:port");
        }
    }

    /** Checks the account; throws AccountError with the reason a user can act on. */
    void login() throws IOException {
        String body;
        String finalUrl;
        try (IptvHttp.Response r = IptvHttp.open(api(null), headers, TIMEOUT_MS)) {
            if (r.code == 401 || r.code == 403) {
                throw new AccountError("Server refused the login (HTTP " + r.code
                        + "): check the username, password or User-Agent");
            }
            if (r.code >= 400) {
                throw new IptvHttp.HttpError(r.code, "Xtream login failed (HTTP " + r.code + ")");
            }
            body = r.text(MAX_LOGIN_CHARS).trim();
            finalUrl = r.url;
        }
        if (body.isEmpty()) {
            throw new AccountError("Server sent nothing back: check the username and password");
        }
        if (body.startsWith("<")) {
            throw new IOException("Server sent a web page, not Xtream data: check the server address");
        }
        JSONObject root;
        try {
            root = new JSONObject(body.substring(Math.max(0, body.indexOf('{'))));
        } catch (JSONException e) {
            throw new IOException("Not an Xtream Codes server (answer is not JSON)");
        }
        JSONObject info = root.optJSONObject("user_info");
        if (info == null) {
            String message = IptvChannel.str(root, "message");
            throw new IOException(message.isEmpty() ? "Not an Xtream Codes server (no user_info)" : message);
        }
        String status = IptvChannel.str(info, "status");
        String message = IptvChannel.str(info, "message");
        expires = number(info.opt("exp_date")) * 1000;
        if (number(info.opt("auth")) != 1) {
            switch (status.toLowerCase(Locale.ROOT)) {
                case "banned":
                    throw new AccountError("Account banned" + suffix(message));
                case "disabled":
                    throw new AccountError("Account disabled" + suffix(message));
                case "expired":
                    throw new AccountError("Account expired" + (expires > 0 ? " on " + date(expires) : ""));
                case "maintenance":
                    throw new AccountError("Server under maintenance, try later");
                default:
                    throw new AccountError(message.isEmpty() || message.toLowerCase(Locale.ROOT).contains("invalid")
                            ? "Wrong username or password" : message);
            }
        }
        if (status.equalsIgnoreCase("expired") || expires > 0 && expires < System.currentTimeMillis()) {
            throw new AccountError("Account expired on " + date(expires));
        }
        if (!status.isEmpty() && !status.equalsIgnoreCase("active")) {
            throw new AccountError("Account " + status.toLowerCase(Locale.ROOT) + suffix(message));
        }
        maxConnections = (int) number(info.opt("max_connections"));
        activeConnections = (int) number(info.opt("active_cons"));
        JSONArray formats = info.optJSONArray("allowed_output_formats");
        hls = false;
        for (int i = 0; formats != null && i < formats.length(); i++) {
            String f = formats.optString(i).toLowerCase(Locale.ROOT);
            hls |= f.equals("m3u8") || f.equals("hls");
        }
        JSONObject server = root.optJSONObject("server_info");
        if (server != null) {
            String host = IptvChannel.str(server, "url").replaceFirst("^[a-zA-Z]+://", "").replaceAll("/.*$", "");
            boolean https = IptvChannel.str(server, "server_protocol").equalsIgnoreCase("https");
            String port = IptvChannel.str(server, https ? "https_port" : "port");
            if (!host.isEmpty()) {
                serverBase = (https ? "https://" : "http://") + host + (port.isEmpty() ? "" : ":" + port);
            }
            timezone = IptvChannel.str(server, "timezone").trim();
        }
        // A panel that moved the login to https (or another port) on the same host serves streams there.
        try {
            String landed = base(finalUrl);
            streamBase = new URL(landed).getHost().equalsIgnoreCase(new URL(base).getHost()) ? landed : base;
        } catch (IOException e) {
            streamBase = base;
        }
    }

    /** Live and radio streams in panel order, grouped by category name. Call login() first. */
    List<IptvChannel> live(String sourceId) throws IOException {
        Map<String, String> categories = new HashMap<>();
        try (IptvHttp.Response r = IptvHttp.get(api("get_live_categories"), headers, TIMEOUT_MS)) {
            IptvHttp.eachRow(r.reader(), o -> categories.put(IptvChannel.str(o, "category_id"),
                    IptvChannel.str(o, "category_name").trim()), null);
        } catch (IOException e) {
            // Channels still list without group names.
        }
        Map<Object, Object> pool = new HashMap<>();
        List<IptvChannel> out = new ArrayList<>();
        String ext = hls ? ".m3u8" : ".ts";
        String prefix = streamBase + "/live/" + segment(user) + "/" + segment(pass) + "/";
        try (IptvHttp.Response r = IptvHttp.get(api("get_live_streams"), headers, LIST_TIMEOUT_MS)) {
            IptvHttp.eachRow(r.reader(), o -> {
                String id = IptvChannel.str(o, "stream_id");
                if (id.isEmpty()) {
                    return;
                }
                String category = IptvChannel.str(o, "category_id");
                JSONArray ids = o.optJSONArray("category_ids");
                if (category.isEmpty() && ids != null && ids.length() > 0) {
                    category = ids.optString(0);
                }
                String group = categories.getOrDefault(category, "");
                Object known = pool.putIfAbsent(group, group);
                group = known == null ? group : (String) known;
                long num = number(o.opt("num"));
                String logo = IptvChannel.str(o, "stream_icon").trim();
                if (!logo.isEmpty() && !logo.contains("://")) {
                    logo = logo.startsWith("/") ? base + logo : null;
                }
                Map<String, String> props = null;
                if (number(o.opt("tv_archive")) == 1) {
                    props = new LinkedHashMap<>();
                    props.put("catchup", "xc");
                    props.put("catchup-days", String.valueOf(number(o.opt("tv_archive_duration"))));
                }
                out.add(new IptvChannel(sourceId, id, num > 0 ? String.valueOf(num) : String.valueOf(out.size() + 1),
                        IptvChannel.str(o, "name").trim(), group, logo == null || logo.isEmpty() ? null : logo,
                        prefix + id + ext, null, props, IptvChannel.str(o, "epg_channel_id").trim(),
                        IptvChannel.str(o, "stream_type").equalsIgnoreCase("radio_streams")));
            }, null);
        }
        return out;
    }

    /** The account's XMLTV guide. */
    String xmltvUrl() {
        return base + "/xmltv.php?username=" + query(user) + "&password=" + query(pass);
    }

    /**
     * The channel's programmes for the local day starting at dayStart, from the panel's simple
     * data table; empty when the panel has none. Call login() first. catchupDays is the channel's
     * archive window, used to mark which programmes can play again.
     */
    List<Programme> programmes(String streamId, long dayStart, int catchupDays) throws IOException {
        String body = IptvHttp.text(api("get_simple_data_table") + "&stream_id=" + query(streamId), headers,
                LIST_TIMEOUT_MS, MAX_GUIDE_CHARS);
        return parseProgrammes(body, dayStart, catchupDays);
    }

    /** Parses get_simple_data_table's answer: epg_listings with base64 titles and timestamps. */
    static List<Programme> parseProgrammes(String body, long dayStart, int catchupDays) {
        List<Programme> out = new ArrayList<>();
        String text = body == null ? "" : body.trim();
        int startAt = text.indexOf('{');
        int arrayAt = text.indexOf('[');
        if (startAt < 0 && arrayAt < 0) {
            return out;
        }
        JSONArray listings = null;
        try {
            if (arrayAt >= 0 && (startAt < 0 || arrayAt < startAt)) {
                JSONArray root = new JSONArray(text.substring(arrayAt));
                // An array of row objects, or of one object holding epg_listings.
                for (int i = 0; i < root.length(); i++) {
                    JSONObject row = root.optJSONObject(i);
                    if (row != null && row.optJSONArray("epg_listings") != null) {
                        listings = row.optJSONArray("epg_listings");
                        break;
                    }
                }
                if (listings == null) {
                    listings = root;
                }
            } else {
                JSONObject root = new JSONObject(text.substring(startAt, Math.max(startAt, text.lastIndexOf('}') + 1)));
                listings = root.optJSONArray("epg_listings");
                if (listings == null && root.optJSONObject("js") != null) {
                    listings = root.optJSONObject("js").optJSONArray("epg_listings");
                }
            }
        } catch (JSONException e) {
            return out;
        }
        if (listings == null) {
            return out;
        }
        long now = System.currentTimeMillis();
        long dayEnd = dayStart + DAY_MS;
        long windowStart = now - Math.max(0, catchupDays) * DAY_MS;
        for (int i = 0; i < listings.length(); i++) {
            JSONObject item = listings.optJSONObject(i);
            if (item == null) {
                continue;
            }
            long start = epochMs(item.opt("start_timestamp"));
            if (start <= 0) {
                start = epochMs(item.has("start") ? item.opt("start") : item.opt("start_time"));
            }
            long end = epochMs(item.opt("stop_timestamp"));
            if (end <= 0) {
                end = epochMs(item.has("stop") ? item.opt("stop") : item.opt("end"));
            }
            if (end <= 0) {
                end = epochMs(item.has("end_timestamp") ? item.opt("end_timestamp") : item.opt("end_time"));
            }
            if (start <= 0 || end <= start || end <= dayStart || start >= dayEnd) {
                continue;
            }
            boolean archived = !item.has("has_archive") || number(item.opt("has_archive")) != 0;
            boolean catchup = archived && catchupDays > 0 && start < now && end >= windowStart;
            String title = decodeText(IptvChannel.str(item, "title")).trim();
            String description = decodeText(IptvChannel.str(item, "description")).trim();
            String id = IptvChannel.str(item, "id").trim();
            out.add(new Programme(title, description, start, end, catchup, id));
        }
        out.sort((a, b) -> Long.compare(a.start, b.start));
        return out;
    }

    /** Xtream panels base64-encode titles and descriptions; plain text stays as it is. */
    static String decodeText(String text) {
        String s = text == null ? "" : text.trim();
        if (s.isEmpty() || s.length() % 4 != 0 || !s.matches("[A-Za-z0-9+/=]+")) {
            return s;
        }
        try {
            String decoded = new String(Base64.getDecoder().decode(s), StandardCharsets.UTF_8);
            if (decoded.isEmpty() || decoded.indexOf('\uFFFD') >= 0) {
                return s;
            }
            for (int i = 0; i < decoded.length(); i++) {
                char ch = decoded.charAt(i);
                if (ch < 32 && ch != '\n' && ch != '\r' && ch != '\t') {
                    return s;
                }
            }
            return decoded;
        } catch (IllegalArgumentException e) {
            return s;
        }
    }

    /** Seconds or milliseconds since the epoch, or a date string in the forms panels send. */
    static long epochMs(Object value) {
        if (value == null || value == JSONObject.NULL) {
            return 0;
        }
        if (value instanceof Number) {
            long n = ((Number) value).longValue();
            return n >= 100000000000L ? n : n * 1000;
        }
        String s = String.valueOf(value).trim();
        if (s.isEmpty()) {
            return 0;
        }
        if (s.matches("\\d+")) {
            try {
                long n = Long.parseLong(s);
                return n >= 100000000000L ? n : n * 1000;
            } catch (NumberFormatException e) {
                return 0;
            }
        }
        try {
            return Instant.parse(s.replace(' ', 'T')).toEpochMilli();
        } catch (RuntimeException ignored) {
            // Try the panel's date formats.
        }
        try {
            return OffsetDateTime.parse(s.replace(' ', 'T')).toInstant().toEpochMilli();
        } catch (RuntimeException ignored) {
            // Try local time.
        }
        for (String pattern : new String[]{"yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm", "yyyy-MM-dd'T'HH:mm:ss",
                "yyyy-MM-dd'T'HH:mm"}) {
            try {
                LocalDateTime dt = LocalDateTime.parse(s, DateTimeFormatter.ofPattern(pattern, Locale.US));
                return dt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
            } catch (RuntimeException ignored) {
                // Next pattern.
            }
        }
        return 0;
    }

    /** A line for Settings when something needs attention soon; "" otherwise. */
    String note() {
        List<String> notes = new ArrayList<>();
        if (expires > 0 && expires - System.currentTimeMillis() < WEEK_MS) {
            notes.add("expires " + date(expires));
        }
        if (maxConnections > 0 && activeConnections >= maxConnections) {
            notes.add("all " + maxConnections + (maxConnections == 1 ? " connection" : " connections") + " in use");
        }
        return String.join(", ", notes);
    }

    private String api(String action) {
        return base + "/player_api.php?username=" + query(user) + "&password=" + query(pass)
                + (action == null ? "" : "&action=" + action);
    }

    /** Numbers arrive as numbers, numeric strings, "", null or booleans; anything else is 0. */
    static long number(Object v) {
        if (v instanceof Number) {
            return ((Number) v).longValue();
        }
        if (v instanceof Boolean) {
            return (Boolean) v ? 1 : 0;
        }
        if (v instanceof String) {
            String s = ((String) v).trim();
            if (s.equalsIgnoreCase("true")) {
                return 1;
            }
            try {
                return s.isEmpty() ? 0 : (long) Double.parseDouble(s);
            } catch (NumberFormatException e) {
                return 0;
            }
        }
        return 0;
    }

    /** Path-segment escaping for credentials: / ? # % and spaces; @ stays, as Kodi sends it. */
    static String segment(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '/':
                    sb.append("%2F");
                    break;
                case '?':
                    sb.append("%3F");
                    break;
                case '#':
                    sb.append("%23");
                    break;
                case '%':
                    sb.append("%25");
                    break;
                case ' ':
                    sb.append("%20");
                    break;
                default:
                    sb.append(ch);
            }
        }
        return sb.toString();
    }

    static String query(String s) {
        try {
            return java.net.URLEncoder.encode(s, "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String suffix(String message) {
        return message.isEmpty() ? "" : ": " + message;
    }

    private static String date(long ms) {
        return new SimpleDateFormat("d MMM yyyy", Locale.US).format(new Date(ms));
    }
}
