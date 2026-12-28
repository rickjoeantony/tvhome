package dev.tvhome;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Tata Play live TV for the user's own account, through the API Tata Play's web and mobile
 * clients use: mobile number or subscriber ID OTP sign-in, the channels in the account's pack,
 * DASH playback with a Widevine licence, and 8 days of catch-up. Sign-in, tokens and the
 * synthetic device identity stay in the OttSession.
 *
 * Stream addresses are encrypted by Tata Play (AES-ECB, app constant) and decrypt here only in
 * memory for the player; no keys are extracted or stored. Blocking calls; worker threads only. No
 * android.* use, so it runs in JVM tests.
 */
final class TataPlayClient implements OttProvider {

    private static final String APP_KEY = "9a8087f911b248c7945b926f254c833b";
    private static final String API_KEY = "9a8087f911b248c7945b926f254c833b";
    private static final String APP_ID = "ott-app";
    private static final String AES_KEY = "aesEncryptionKey";
    private static final String SAMPLING_EXPIRY = "rKiROylXu/31WR/QF7FQwQ==#v2";
    private static final String API_UA = "okhttp/4.10.0";
    private static final String CDN_UA = "com.ryzmedia.tatasky/507.0 (Linux;Android 16) AndroidXMedia3/1.8.0";
    private static final String WEB_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
            + " (KHTML, like Gecko) Chrome/135.0.0.0 Safari/537.36";
    private static final String ORIGIN = "https://watch.tataplay.com";
    private static final String REFERER = "https://watch.tataplay.com/";
    private static final int CONNECT_MS = 10000;
    private static final int TIMEOUT_MS = 25000;
    private static final int MAX_CHARS = 8 << 20;
    private static final long DAY_MS = 24L * 60 * 60 * 1000;
    private static final long CATCHUP_DAYS = 8;
    private static final long TOKEN_MARGIN_SECONDS = 30;
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    static final List<String> LANGUAGES = Collections.unmodifiableList(Arrays.asList(
            "tamil", "telugu", "kannada", "malayalam", "hindi", "english", "bengali", "marathi",
            "punjabi", "gujarati", "odia", "urdu", "assamese", "bhojpuri", "other"));

    private static final Map<String, String> LANGUAGE_NAMES;
    static {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("tamil", "Tamil");
        m.put("telugu", "Telugu");
        m.put("kannada", "Kannada");
        m.put("malayalam", "Malayalam");
        m.put("hindi", "Hindi");
        m.put("english", "English");
        m.put("bengali", "Bengali");
        m.put("marathi", "Marathi");
        m.put("punjabi", "Punjabi");
        m.put("gujarati", "Gujarati");
        m.put("odia", "Odia");
        m.put("urdu", "Urdu");
        m.put("assamese", "Assamese");
        m.put("bhojpuri", "Bhojpuri");
        m.put("other", "Other");
        LANGUAGE_NAMES = Collections.unmodifiableMap(m);
    }

    /** Upstream addresses; overridable in tests. */
    static final class Endpoints {
        final String base;
        final String lookup;

        Endpoints(String base, String lookup) {
            this.base = trimSlash(base);
            this.lookup = lookup;
        }

        static Endpoints production() {
            return new Endpoints("https://tm.tapi.videoready.tv",
                    "https://kong-tatasky.videoready.tv/rest-api/pub/api/v1/subscriberLookup");
        }

        private static String trimSlash(String s) {
            String v = s == null ? "" : s.trim();
            while (v.endsWith("/")) {
                v = v.substring(0, v.length() - 1);
            }
            return v;
        }
    }

    private static final class Reply {
        final int code;
        final String body;

        Reply(int code, String body) {
            this.code = code;
            this.body = body;
        }
    }

    private static final class CachedToken {
        final String token;
        final long expiresAt;

        CachedToken(String token, long expiresAt) {
            this.token = token;
            this.expiresAt = expiresAt;
        }
    }

    private final Endpoints endpoints;
    private final Map<String, CachedToken> tokenCache = Collections.synchronizedMap(
            new LinkedHashMap<String, CachedToken>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedToken> eldest) {
                    return size() > 96;
                }
            });

    TataPlayClient() {
        this(Endpoints.production());
    }

    TataPlayClient(Endpoints endpoints) {
        this.endpoints = endpoints;
    }

    // --- Metadata --------------------------------------------------------------------------------

    @Override
    public String type() {
        return IptvSource.TATAPLAY;
    }

    @Override
    public String brand() {
        return "Tata Play";
    }

    @Override
    public SignIn signInMethod() {
        return SignIn.MOBILE_OTP;
    }

    @Override
    public boolean ready() {
        return true;
    }

    @Override
    public String accountLabel() {
        return "Mobile number or subscriber ID";
    }

    @Override
    public List<String> languages() {
        return LANGUAGES;
    }

    @Override
    public String about() {
        return "The Tata Play channels in your pack, with 8 days of catch-up. Sign in with the mobile"
                + " number or 10-digit subscriber ID registered with Tata Play and the OTP it sends.";
    }

    // --- Signing in ------------------------------------------------------------------------------

    @Override
    public boolean signedIn(IptvSource source, OttSession session) {
        if (session.get("accessToken").isEmpty()) {
            return false;
        }
        String saved = session.get("loginId");
        if (saved.isEmpty()) {
            return false;
        }
        try {
            return saved.equals(normalizeAccount(source.username));
        } catch (IOException e) {
            return source.username.trim().isEmpty();
        }
    }

    /** Ten digits, with spaces, dashes, brackets, +91 or a leading 0 allowed; mobile or SID. */
    static String normalizeAccount(String raw) throws IOException {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) {
            throw new IOException("Enter your Tata Play mobile number or subscriber ID");
        }
        StringBuilder digits = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch >= '0' && ch <= '9') {
                digits.append(ch);
            } else if (ch == '+' || ch == '-' || ch == ' ' || ch == '(' || ch == ')') {
                // Allowed separators.
            } else {
                throw new IOException("Enter a 10-digit Tata Play mobile number or subscriber ID");
            }
        }
        String d = digits.toString();
        if (d.length() == 12 && d.startsWith("91")) {
            d = d.substring(2);
        } else if (d.length() == 11 && d.startsWith("0")) {
            d = d.substring(1);
        }
        if (d.length() != 10) {
            throw new IOException("Enter a 10-digit Tata Play mobile number or subscriber ID");
        }
        return d;
    }

    private static boolean looksLikeMobile(String id) {
        return id.length() == 10 && id.charAt(0) >= '6' && id.charAt(0) <= '9';
    }

    @Override
    public void sendOtp(IptvSource source, OttSession session) throws IOException {
        String login = normalizeAccount(source.username);
        synchronized (session) {
            session.helpUrl = null;
            String device = deviceId(session);
            String sid = login;
            if (looksLikeMobile(login)) {
                Reply lookup = call("GET", endpoints.lookup + "?rmn=" + enc(login),
                        lookupHeaders(), null);
                if (lookup.code != 200) {
                    throw apiError(lookup, "Could not look up the Tata Play connection for that mobile number");
                }
                JSONObject lo = json(lookup.body);
                JSONObject data = lo == null ? null : lo.optJSONObject("data");
                JSONArray list = data == null ? null : data.optJSONArray("sidList");
                Set<String> sids = new LinkedHashSet<>();
                for (int i = 0; list != null && i < list.length(); i++) {
                    JSONObject item = list.optJSONObject(i);
                    String value = item != null ? idText(item.opt("sid"))
                            : idText(list.opt(i));
                    if (!value.isEmpty()) {
                        sids.add(value);
                    }
                }
                if (sids.isEmpty()) {
                    throw new IOException("No Tata Play connection was found for that mobile number;"
                            + " enter the 10-digit subscriber ID instead");
                }
                if (sids.size() > 1) {
                    throw new IOException("This mobile number has more than one Tata Play connection;"
                            + " enter the 10-digit subscriber ID instead");
                }
                sid = sids.iterator().next();
            }
            if (sid.length() != 10) {
                throw new IOException("Tata Play subscriber IDs are 10 digits; check the number and try again");
            }
            JSONObject payload = new JSONObject();
            try {
                payload.put("sid", sid);
                payload.put("rmn", "");
            } catch (JSONException e) {
                throw new IOException("Could not prepare the Tata Play request");
            }
            Reply r = call("POST", endpoints.base + "/login-service/pub/api/v2/generate/otp",
                    webHeaders(device), payload.toString());
            JSONObject o = json(r.body);
            JSONObject data = o == null ? null : o.optJSONObject("data");
            String blob = data == null ? "" : str(data, "rmn").trim();
            long code = o == null ? -1 : number(o.opt("code"));
            if (r.code != 200 || o == null || code != 0 || blob.isEmpty()) {
                throw apiError(r, "Could not send the Tata Play OTP");
            }
            Map<String, String> state = new LinkedHashMap<>();
            state.put("deviceId", device);
            state.put("pendingSid", sid);
            state.put("pendingRmn", blob);
            // Not loginId yet: that would make another account's tokens count as this one's until Verify.
            state.put("pendingLogin", login);
            session.putAll(state);
        }
    }

    @Override
    public void signIn(IptvSource source, OttSession session, String secret) throws IOException {
        String login = normalizeAccount(source.username);
        String otp = secret == null ? "" : secret.trim();
        if (otp.length() != 6 || !isDigits(otp)) {
            throw new IOException("Enter the 6-digit OTP Tata Play sent");
        }
        synchronized (session) {
            session.helpUrl = null;
            String sid = session.get("pendingSid");
            String rmn = session.get("pendingRmn");
            String pendingLogin = session.get("pendingLogin");
            if (sid.isEmpty() || rmn.isEmpty() || (!pendingLogin.isEmpty() && !pendingLogin.equals(login))) {
                throw new IOException("Request a Tata Play OTP for this number first");
            }
            String device = deviceId(session);
            JSONObject payload = new JSONObject();
            try {
                payload.put("rmn", rmn);
                payload.put("sid", sid);
                payload.put("authorization", otp);
                payload.put("loginOption", "OTP");
            } catch (JSONException e) {
                throw new IOException("Could not prepare the Tata Play request");
            }
            Reply r = call("POST", endpoints.base + "/login-service/pub/api/v3/login/ott",
                    webHeaders(device), payload.toString());
            JSONObject o = json(r.body);
            long code = o == null ? -1 : number(o.opt("code"));
            JSONObject data = o == null ? null : o.optJSONObject("data");
            if (r.code != 200 || o == null || code != 0 || data == null
                    || str(data, "accessToken").trim().isEmpty()) {
                throw apiError(r, "Tata Play refused the sign-in; check the OTP and try again");
            }
            applyLogin(data, session, login, false);
            tokenCache.clear();
            Map<String, String> clear = new LinkedHashMap<>();
            clear.put("pendingSid", null);
            clear.put("pendingRmn", null);
            clear.put("pendingLogin", null);
            session.putAll(clear);
        }
    }

    @Override
    public void signOut(IptvSource source, OttSession session) {
        synchronized (session) {
            clearTokens(session);
        }
    }

    private static boolean isDigits(String s) {
        if (s == null || s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch < '0' || ch > '9') {
                return false;
            }
        }
        return true;
    }

    private void applyLogin(JSONObject data, OttSession session, String loginId, boolean refresh)
            throws IOException {
        String access = str(data, "accessToken").trim();
        if (access.isEmpty()) {
            throw new IOException("Tata Play sent an empty sign-in; sign in again in Settings > TV providers");
        }
        JSONObject user = data.optJSONObject("userDetails");
        JSONObject profile = data.optJSONObject("userProfile");
        String refreshToken = str(data, "refreshToken").trim();
        String sid = firstNonEmpty(str(user, "sid").trim(), str(data, "sid").trim(),
                refresh ? session.get("sid") : "");
        String sName = firstNonEmpty(str(user, "sName").trim(),
                refresh ? session.get("sName") : "");
        String profileId = firstNonEmpty(str(profile, "id").trim(),
                refresh ? session.get("profileId") : "");
        String subscriberId = firstNonEmpty(str(data, "subscriberId").trim(),
                str(profile, "subscriberId").trim(),
                refresh ? session.get("subscriberId") : "", sid);
        List<String> pkgs = parseStringList(user == null ? null : user.opt("entitlements"));
        if (pkgs.isEmpty()) {
            pkgs = parseEntitlements(data.opt("entitlements"));
        }
        if (pkgs.isEmpty() && refresh) {
            pkgs = sessionPackages(session);
        }
        long expiresAt = expiryFromLogin(data, access);
        Map<String, String> state = new LinkedHashMap<>();
        state.put("accessToken", access);
        state.put("refreshToken", firstNonEmpty(refreshToken, refresh ? session.get("refreshToken") : ""));
        state.put("sid", sid);
        state.put("sName", sName);
        state.put("profileId", profileId);
        state.put("subscriberId", subscriberId);
        state.put("pkgIds", pkgs.isEmpty() ? (refresh ? session.get("pkgIds") : null)
                : new JSONArray(pkgs).toString());
        state.put("lastRefresh", String.valueOf(System.currentTimeMillis() / 1000));
        state.put("expiresAt", expiresAt > 0 ? String.valueOf(expiresAt) : null);
        if (!refresh && !loginId.isEmpty()) {
            state.put("loginId", loginId);
        }
        session.putAll(state);
    }

    private static long expiryFromLogin(JSONObject data, String access) {
        long raw = number(data.opt("expiresIn"));
        long now = System.currentTimeMillis() / 1000;
        if (raw > 1_000_000_000_000L) {
            return raw / 1000;
        }
        if (raw > 1_000_000_000L) {
            return raw;
        }
        if (raw > 0) {
            return now + raw;
        }
        return jwtExpirySeconds(access);
    }

    private void refreshTokens(OttSession session) throws IOException {
        String refresh = session.get("refreshToken");
        if (refresh.isEmpty()) {
            clearTokens(session);
            throw signedOut();
        }
        String subscriber = firstNonEmpty(session.get("subscriberId"), session.get("sid"));
        JSONObject payload = new JSONObject();
        try {
            payload.put("refreshToken", refresh);
            payload.put("subscriberId", subscriber);
        } catch (JSONException e) {
            throw new IOException("Could not prepare the Tata Play request");
        }
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Accept", "application/json");
        headers.put("Content-Type", "application/json");
        headers.put("platform", "STV");
        headers.put("appVersion", "1.0.10");
        headers.put("locale", "ENG");
        headers.put("device_details", deviceDetails(session));
        headers.put("authorization", "bearer " + session.get("accessToken"));
        headers.put("User-Agent", API_UA);
        Reply r = call("POST", endpoints.base + "/rest-api/pub/api/v3/refreshToken",
                headers, payload.toString());
        if (r.code == 401 || r.code == 403) {
            clearTokens(session);
            throw signedOut();
        }
        JSONObject o = json(r.body);
        long code = o == null ? -1 : number(o.opt("code"));
        JSONObject data = o == null ? null : o.optJSONObject("data");
        if (r.code != 200 || o == null || code != 0 || data == null
                || str(data, "accessToken").trim().isEmpty()) {
            throw apiError(r, "Could not renew the Tata Play sign-in");
        }
        applyLogin(data, session, "", true);
    }

    private void clearTokens(OttSession session) {
        Map<String, String> clear = new LinkedHashMap<>();
        String[] keys = {"accessToken", "refreshToken", "expiresAt", "lastRefresh", "pkgIds",
                "pendingSid", "pendingRmn", "pendingLogin", "sid", "sName", "profileId", "subscriberId", "loginId"};
        for (String k : keys) {
            clear.put(k, null);
        }
        session.putAll(clear);
        tokenCache.clear(); // playback tokens belong to the account signing out
    }

    private static IOException signedOut() {
        return new IOException("Tata Play signed this TV out: sign in again in Settings > TV providers");
    }

    private static boolean hasLogin(OttSession session) {
        return !session.get("accessToken").isEmpty();
    }

    private void ensureFresh(OttSession session, boolean force) throws IOException {
        synchronized (session) {
            if (!hasLogin(session)) {
                if (force) {
                    throw signedOut();
                }
                return;
            }
            boolean soon = false;
            long expiresAt = parseLong(session.get("expiresAt"));
            if (expiresAt > 0) {
                soon = System.currentTimeMillis() / 1000 >= expiresAt - TOKEN_MARGIN_SECONDS;
            }
            if (!force && !soon) {
                return;
            }
            if (session.get("refreshToken").isEmpty()) {
                if (force) {
                    clearTokens(session);
                    throw signedOut();
                }
                return;
            }
            refreshTokens(session);
        }
    }

    private void ensureFreshQuiet(OttSession session) throws IOException {
        try {
            ensureFresh(session, false);
        } catch (IOException e) {
            if (!hasLogin(session)) {
                throw e;
            }
            // Keep the existing sign-in; playback retries after a forced refresh on 401 or 403.
        }
    }

    // --- Channels --------------------------------------------------------------------------------

    @Override
    public List<IptvChannel> channels(IptvSource source, OttSession session) throws IOException {
        ensureFreshQuiet(session);
        if (!hasLogin(session)) {
            throw new IOException("Sign in to Tata Play in Settings > TV providers");
        }
        List<String> packages = sessionPackages(session);
        List<JSONObject> raw = fetchAllChannels();
        List<String> wanted = selectedLanguages(source);
        List<IptvChannel> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (JSONObject item : raw) {
            String rawId = idText(item.opt("id"));
            String name = str(item, "title").trim();
            if (rawId.isEmpty() || name.isEmpty() || !seen.add(rawId)) {
                continue;
            }
            String kind = str(item, "contentType").trim();
            if (!kind.isEmpty() && !kind.equalsIgnoreCase("LIVE")) {
                continue;
            }
            List<String> ents = parseStringList(item.opt("entitlements"));
            if (!packages.isEmpty() && !ents.isEmpty() && !intersects(packages, ents)) {
                continue;
            }
            List<String> langs = channelLanguages(item);
            List<String> matched = new ArrayList<>();
            if (wanted != null) {
                for (String lang : langs) {
                    if (wanted.contains(lang)) {
                        matched.add(lang);
                    }
                }
                if (matched.isEmpty()) {
                    continue;
                }
            }
            String group = "";
            if (!matched.isEmpty()) {
                group = displayLanguage(matched.get(0));
            } else if (!langs.isEmpty()) {
                group = displayLanguage(langs.get(0));
            }
            if (group == null || group.isEmpty()) {
                JSONArray genres = item.optJSONArray("genres");
                String firstGenre = genres != null ? genres.optString(0, "").trim() : "";
                group = firstGenre.isEmpty() ? "Live TV" : firstGenre;
            }
            String logo = firstImage(item);
            String number = str(item, "channelNumber").trim();
            if (number.isEmpty()) {
                number = String.valueOf(out.size() + 1);
            }
            out.add(new IptvChannel(source.id, rawId, number, name, group,
                    logo.isEmpty() ? null : logo, "", null, null, rawId, false));
        }
        return out;
    }

    private List<JSONObject> fetchAllChannels() throws IOException {
        List<JSONObject> out = new ArrayList<>();
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Accept", "application/json");
        headers.put("User-Agent", API_UA);
        int offset = 0;
        for (int page = 0; page < 10; page++) {
            String url = endpoints.base + "/portal-search/pub/api/v1/channels?limit=1000&offset=" + offset;
            Reply r = call("GET", url, headers, null);
            if (r.code != 200) {
                throw apiError(r, "Could not load the Tata Play channels");
            }
            JSONObject o = json(r.body);
            JSONObject data = o == null ? null : o.optJSONObject("data");
            JSONArray list = data == null ? null : data.optJSONArray("list");
            if (list == null) {
                throw new IOException("Tata Play sent a channel list TV Home can't read");
            }
            for (int i = 0; i < list.length(); i++) {
                JSONObject item = list.optJSONObject(i);
                if (item != null) {
                    out.add(item);
                }
            }
            int total = (int) number(data.opt("total"));
            offset += list.length();
            if (list.length() == 0 || offset >= total) {
                break;
            }
        }
        return out;
    }

    private static List<String> parseStringList(Object value) {
        List<String> out = new ArrayList<>();
        if (value instanceof JSONArray) {
            JSONArray arr = (JSONArray) value;
            for (int i = 0; i < arr.length(); i++) {
                Object v = arr.opt(i);
                if (v == null || v == JSONObject.NULL) {
                    continue;
                }
                String s;
                if (v instanceof JSONObject) {
                    JSONObject o = (JSONObject) v;
                    s = firstNonEmpty(str(o, "pkgId"), str(o, "id"), str(o, "bid"));
                } else {
                    s = v.toString();
                }
                s = s.trim();
                if (!s.isEmpty() && !out.contains(s)) {
                    out.add(s);
                }
            }
        }
        return out;
    }

    private static List<String> parseEntitlements(Object value) {
        return parseStringList(value);
    }

    private static boolean intersects(List<String> a, List<String> b) {
        for (String s : a) {
            if (b.contains(s)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> sessionPackages(OttSession session) {
        String raw = session.get("pkgIds");
        if (raw.isEmpty()) {
            return Collections.emptyList();
        }
        try {
            return parseStringList(new JSONArray(raw));
        } catch (JSONException e) {
            return Collections.emptyList();
        }
    }

    private static List<String> channelLanguages(JSONObject item) {
        JSONArray arr = item.optJSONArray("subTitles");
        List<String> out = new ArrayList<>();
        for (int i = 0; arr != null && i < arr.length(); i++) {
            String key = languageKey(arr.optString(i, ""));
            if (!out.contains(key)) {
                out.add(key);
            }
        }
        if (out.isEmpty()) {
            out.add("other");
        }
        return out;
    }

    private static String displayLanguage(String key) {
        return key == null || key.equals("other") ? "" : LANGUAGE_NAMES.get(key);
    }

    private static String languageKey(String raw) {
        String s = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (s.equals("oriya")) {
            s = "odia";
        }
        return LANGUAGE_NAMES.containsKey(s) && !s.equals("other") ? s : "other";
    }

    private static String firstImage(JSONObject item) {
        for (String key : new String[]{"transparentImageUrl", "thumbnailImage", "boxCoverImage", "posterImage"}) {
            String v = str(item, key).trim();
            if (v.startsWith("//")) {
                v = "https:" + v;
            }
            if (v.startsWith("http://") || v.startsWith("https://")) {
                return v;
            }
        }
        return "";
    }

    private static List<String> selectedLanguages(IptvSource source) {
        String raw = source == null ? "" : source.languages.trim();
        if (raw.isEmpty()) {
            return null;
        }
        List<String> out = new ArrayList<>();
        for (String part : raw.split(",")) {
            String lang = part.trim().toLowerCase(Locale.ROOT);
            if (lang.equals("oriya")) {
                lang = "odia";
            }
            if (LANGUAGES.contains(lang) && !out.contains(lang)) {
                out.add(lang);
            }
        }
        return out.isEmpty() ? null : out;
    }

    @Override
    public int catchupDays(IptvSource source, IptvChannel channel) {
        return (int) CATCHUP_DAYS;
    }

    // --- Playback --------------------------------------------------------------------------------

    @Override
    public IptvStream resolve(IptvSource source, OttSession session, IptvChannel channel)
            throws IOException {
        return resolveStream(session, channel, 0, 0, false);
    }

    @Override
    public IptvStream resolve(IptvSource source, OttSession session, IptvChannel channel,
            long start, long end) throws IOException {
        if (channel == null || channel.id.trim().isEmpty()) {
            throw new IOException("This Tata Play channel has no id");
        }
        if (start <= 0 || end <= start) {
            throw new IOException("This programme's times are not valid");
        }
        long now = System.currentTimeMillis();
        if (end > now + 60_000L) {
            throw new IOException("Tata Play catch-up only plays programmes that have ended");
        }
        if (start < now - CATCHUP_DAYS * DAY_MS) {
            throw new IOException("Tata Play keeps 8 days of catch-up");
        }
        return resolveStream(session, channel, start, end, true);
    }

    private IptvStream resolveStream(OttSession session, IptvChannel channel, long start, long end,
            boolean catchup) throws IOException {
        if (channel == null || channel.id.trim().isEmpty()) {
            throw new IOException("This Tata Play channel has no id");
        }
        if (!hasLogin(session)) {
            throw new IOException("Sign in to Tata Play in Settings > TV providers"
                    + (catchup ? " to play catch-up" : ""));
        }
        ensureFreshQuiet(session);
        String channelId = channel.id.trim();
        JSONObject details = playerDetails(session, channelId);
        JSONObject data = details.optJSONObject("data");
        String encMpd = data == null ? "" : str(data, "dashWidewinePlayUrl").trim();
        String encLicense = data == null ? "" : str(data, "dashWidewineLicenseUrl").trim();
        if (encMpd.isEmpty() || encLicense.isEmpty()) {
            throw new IOException("Tata Play didn't return a playable stream for this "
                    + (catchup ? "programme" : "channel") + "; check your subscription");
        }
        String liveMpd = decryptUrl(encMpd);
        String licenseBase = decryptUrl(encLicense);
        if (liveMpd.isEmpty() || licenseBase.isEmpty()) {
            throw new IOException("Tata Play sent a stream address TV Home can't read");
        }
        List<String> playerPackages = parseEntitlements(data.opt("entitlements"));
        String lsSession = licenseToken(session, channelId, playerPackages);
        String licenseUrl = withQuery(licenseBase, "ls_session", lsSession);
        String manifest = catchup ? catchupUrl(liveMpd, start, end) : liveMpd;

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("User-Agent", CDN_UA);
        headers.put("Accept-Encoding", "gzip");
        Map<String, String> props = new LinkedHashMap<>();
        props.put("inputstream.adaptive.manifest_type", "mpd");
        props.put("inputstream.adaptive.license_type", "com.widevine.alpha");
        props.put("inputstream.adaptive.license_key", licenseKey(licenseUrl, licenseHeaders()));
        return new IptvStream(channel, manifest, headers, props);
    }

    private JSONObject playerDetails(OttSession session, String channelId) throws IOException {
        String url = endpoints.base + "/digital-feed-services/api/partner/cdn/player/details/LIVE/"
                + enc(channelId);
        Reply r = authedCall("GET", url, null, session);
        JSONObject o = json(r.body);
        long code = o == null ? -1 : number(o.opt("code"));
        if (r.code != 200 || o == null || code != 0 || o.optJSONObject("data") == null) {
            throw apiError(r, "Could not load this Tata Play channel");
        }
        return o;
    }

    private String licenseToken(OttSession session, String channelId, List<String> playerPackages)
            throws IOException {
        List<String> mine = sessionPackages(session);
        String bid = "";
        for (String pkg : mine) {
            if (playerPackages.contains(pkg)) {
                bid = pkg;
                break;
            }
        }
        String samplingBid = "";
        String cacheKey;
        if (!bid.isEmpty()) {
            cacheKey = channelId + "|pack|" + bid;
        } else {
            if (playerPackages.isEmpty()) {
                throw new IOException("Tata Play didn't list a subscription for this channel");
            }
            samplingBid = playerPackages.get(0);
            cacheKey = channelId + "|sample|" + samplingBid;
        }
        long now = System.currentTimeMillis() / 1000;
        synchronized (tokenCache) {
            CachedToken cached = tokenCache.get(cacheKey);
            if (cached != null && !cached.token.isEmpty() && cached.expiresAt - TOKEN_MARGIN_SECONDS > now) {
                return cached.token;
            }
        }
        JSONObject payload = new JSONObject();
        try {
            payload.put("action", "stream");
            JSONArray epids = new JSONArray();
            epids.put(new JSONObject().put("epid", "Subscription").put("bid",
                    bid.isEmpty() ? samplingBid : bid));
            payload.put("epids", epids);
            String path;
            if (bid.isEmpty()) {
                payload.put("sampling", true);
                payload.put("samplingExpiry", SAMPLING_EXPIRY);
                path = "/auth-service/v3/sampling/token-service/";
            } else {
                path = "/auth-service/v2/oauth/token-service/";
            }
            String url = endpoints.base + path + enc(channelId) + "/LIVE/token";
            Reply r = authedCall("POST", url, payload.toString(), session);
            JSONObject o = json(r.body);
            long code = o == null ? -1 : number(o.opt("code"));
            JSONObject data = o == null ? null : o.optJSONObject("data");
            String token = data == null ? "" : str(data, "token").trim();
            if (r.code != 200 || o == null || code != 0 || token.isEmpty()) {
                throw apiError(r, "Could not get the Tata Play playback token");
            }
            long expiresAt = expiryFromLogin(data, token);
            synchronized (tokenCache) {
                tokenCache.put(cacheKey, new CachedToken(token, expiresAt));
            }
            return token;
        } catch (JSONException e) {
            throw new IOException("Could not prepare the Tata Play playback request");
        }
    }

    private Reply authedCall(String method, String url, String body, OttSession session) throws IOException {
        ensureFreshQuiet(session);
        if (!hasLogin(session)) {
            throw signedOut();
        }
        Reply r = call(method, url, commonHeaders(session, body != null), body);
        if (r.code == 401 || r.code == 403) {
            try {
                ensureFresh(session, true);
            } catch (IOException e) {
                if (!hasLogin(session)) {
                    throw e;
                }
                // Retry with the existing sign-in if only the renewal call failed.
            }
            if (!hasLogin(session)) {
                throw signedOut();
            }
            r = call(method, url, commonHeaders(session, body != null), body);
            if (r.code == 401 || r.code == 403) {
                clearTokens(session);
                throw signedOut();
            }
        }
        return r;
    }

    // --- Guide and catch-up ----------------------------------------------------------------------

    @Override
    public List<Programme> programmes(IptvSource source, OttSession session, IptvChannel channel,
            long dayStart) throws IOException {
        if (channel == null || channel.id.trim().isEmpty()) {
            return Collections.emptyList();
        }
        if (!hasLogin(session)) {
            throw new IOException("Sign in to Tata Play in Settings > TV providers");
        }
        ensureFreshQuiet(session);
        String channelId = channel.id.trim();
        ZonedDateTime startIst = Instant.ofEpochMilli(dayStart).atZone(IST);
        LocalDate date = startIst.toLocalDate();
        long dayStartIst = date.atStartOfDay(IST).toInstant().toEpochMilli();
        long dayEnd = dayStartIst + DAY_MS - 1;
        String dateText = date.format(DateTimeFormatter.ofPattern("dd-MM-yyyy", Locale.ROOT));
        JSONObject payload = new JSONObject();
        try {
            payload.put("id", channelId);
            JSONObject slot = new JSONObject().put("startTime", dayStartIst).put("endTime", dayEnd);
            payload.put("timeSlots", new JSONArray().put(slot));
        } catch (JSONException e) {
            throw new IOException("Could not prepare the Tata Play guide request");
        }
        String url = endpoints.base + "/content-detail/pub/api/v2/channels/schedule?date=" + enc(dateText);
        Reply r = authedCall("POST", url, payload.toString(), session);
        JSONObject o = json(r.body);
        long code = o == null ? -1 : number(o.opt("code"));
        JSONObject data = o == null ? null : o.optJSONObject("data");
        if (r.code != 200 || o == null || code != 0 || data == null) {
            throw apiError(r, "Could not load the Tata Play guide");
        }
        JSONArray epg = data.optJSONArray("epg");
        long now = System.currentTimeMillis();
        List<Programme> out = new ArrayList<>();
        for (int i = 0; epg != null && i < epg.length(); i++) {
            JSONObject item = epg.optJSONObject(i);
            if (item == null) {
                continue;
            }
            long start = epochMillis(item.opt("startTime"));
            long end = epochMillis(item.opt("endTime"));
            if (start <= 0 || end <= start || end <= dayStart || start >= dayStart + DAY_MS) {
                continue;
            }
            String title = str(item, "title").trim();
            String desc = firstNonEmpty(str(item, "desc").trim(), str(item, "description").trim());
            boolean canPlay = end <= now && start >= now - CATCHUP_DAYS * DAY_MS;
            out.add(new Programme(title.isEmpty() ? "Programme" : title, desc, start, end, canPlay, ""));
        }
        out.sort((a, b) -> Long.compare(a.start, b.start));
        return out;
    }

    // --- URLs, headers and encryption helpers ----------------------------------------------------

    static String decryptUrl(String encrypted) throws IOException {
        try {
            String value = encrypted == null ? "" : encrypted.trim();
            if (value.endsWith("#v2")) {
                value = value.substring(0, value.length() - 3);
            }
            value = value.replaceAll("\\s+", "");
            byte[] raw = Base64.getDecoder().decode(value);
            Cipher cipher = Cipher.getInstance("AES/ECB/PKCS5Padding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(
                    AES_KEY.getBytes(StandardCharsets.UTF_8), "AES"));
            String text = new String(cipher.doFinal(raw), StandardCharsets.UTF_8).trim();
            return text.replace("hdnea-", "hdnea=").replace("hmac-", "hmac=");
        } catch (Exception e) {
            throw new IOException("Tata Play sent a stream address TV Home can't read");
        }
    }

    static String catchupUrl(String liveUrl, long startMs, long endMs) throws IOException {
        try {
            URL u = new URL(liveUrl);
            String host = u.getHost();
            String[] labels = host.split("\\.");
            if (labels.length > 0 && !labels[0].toLowerCase(Locale.ROOT).contains("catchup")) {
                labels[0] = labels[0].replaceAll("(?i)ta(\\d+)$", "catchupta$1");
            }
            String newHost = String.join(".", labels);
            String file = u.getFile();
            StringBuilder out = new StringBuilder();
            out.append(u.getProtocol()).append("://");
            if (u.getUserInfo() != null && !u.getUserInfo().isEmpty()) {
                out.append(u.getUserInfo()).append('@');
            }
            out.append(newHost);
            if (u.getPort() >= 0) {
                out.append(':').append(u.getPort());
            }
            out.append(file);
            out.append(file.contains("?") ? "&" : "?")
                    .append("begin=").append(startMs / 1000)
                    .append("&end=").append(endMs / 1000);
            return out.toString();
        } catch (Exception e) {
            throw new IOException("Tata Play sent a stream address TV Home can't read");
        }
    }

    private static String withQuery(String url, String name, String value) {
        return url + (url.contains("?") ? "&" : "?") + name + "=" + enc(value);
    }

    private static Map<String, String> licenseHeaders() {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Content-Type", "application/octet-stream");
        h.put("User-Agent", CDN_UA);
        h.put("Accept-Encoding", "gzip");
        h.put("Connection", "Keep-Alive");
        return h;
    }

    static String licenseKey(String url, Map<String, String> headers) {
        StringBuilder h = new StringBuilder();
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getValue() == null) {
                continue;
            }
            if (h.length() > 0) {
                h.append('&');
            }
            h.append(enc(e.getKey())).append('=').append(enc(e.getValue()).replace("+", "%20"));
        }
        return url + "|" + h + "|R{SSM}|";
    }

    private static Map<String, String> lookupHeaders() {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Accept", "application/json");
        h.put("User-Agent", API_UA);
        h.put("x-app-key", APP_KEY);
        h.put("x-api-key", API_KEY);
        h.put("x-app-id", APP_ID);
        return h;
    }

    private static Map<String, String> webHeaders(String deviceId) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Accept", "application/json");
        h.put("Content-Type", "application/json");
        h.put("Origin", ORIGIN);
        h.put("Referer", REFERER);
        h.put("User-Agent", WEB_UA);
        h.put("platform", "web");
        h.put("locale", "ENG");
        h.put("device_details", webDeviceDetails(deviceId));
        return h;
    }

    private static String webDeviceDetails(String deviceId) {
        JSONObject o = new JSONObject();
        try {
            o.put("pl", "web");
            o.put("os", "WINDOWS");
            o.put("lo", "en-us");
            o.put("app", "1.48.8");
            o.put("dn", "PC");
            o.put("bv", 116);
            o.put("bn", "OPERA");
            o.put("device_id", deviceId);
            o.put("device_type", "WEB");
            o.put("device_platform", "PC");
            o.put("device_category", "open");
            o.put("manufacturer", "WINDOWS_OPERA_116");
            o.put("model", "PC");
            o.put("sname", "");
        } catch (JSONException e) {
            return "{}";
        }
        return o.toString();
    }

    private static String deviceDetails(OttSession session) {
        JSONObject o = new JSONObject();
        try {
            o.put("device_type", "ANDROID");
            o.put("ip", "0.0.0.0");
            o.put("device_platform", "MOBILE");
            o.put("device_id", deviceId(session));
            o.put("device_category", "open");
            o.put("os_version", "16");
            o.put("os", "Android");
            o.put("model_id", "TVHOME");
            o.put("model_name", "TVHOME");
            o.put("model_name_ascii", "TVHOME");
            o.put("screen_height", "1080");
            o.put("screen_width", "1920");
            o.put("manufacturer", "TVHome");
            o.put("location", "");
            o.put("sname", "");
            o.put("brand", "TVHome");
            o.put("sdk_version", "");
            o.put("uhd", false);
            o.put("app_version", "507.0");
            o.put("app_version_name", "507.0");
            o.put("app_version_code", "50700");
            o.put("os_version_dot", "0");
            o.put("os_version_major", "16");
            o.put("os_version_minor", "0");
            o.put("referer_platform", "android");
            o.put("year_of_release", "1987");
            o.put("pl", "android");
            o.put("lo", "en-us");
            o.put("app", "11");
            o.put("dn", "PC");
            o.put("bv", 133);
            o.put("bn", "CHROME");
            o.put("model", "TVHOME");
        } catch (JSONException e) {
            return "{}";
        }
        return o.toString();
    }

    private Map<String, String> commonHeaders(OttSession session, boolean hasBody) {
        String device = deviceId(session);
        Map<String, String> h = new LinkedHashMap<>();
        h.put("accept", "application/json");
        if (hasBody) {
            h.put("content-type", "application/json");
        }
        h.put("platform", "Android");
        h.put("authorization", "bearer " + session.get("accessToken"));
        h.put("kp", "false");
        h.put("device_details", deviceDetails(session));
        h.put("x-app-key", APP_KEY);
        h.put("x-app-id", APP_ID);
        h.put("x-api-key", API_KEY);
        h.put("rule", "DRPVRITTA");
        h.put("istablet", "false");
        h.put("locale", "ENG");
        h.put("x-device-id", device);
        putIf(h, "sid", session.get("sid"));
        putIf(h, "x-subscriber-id", firstNonEmpty(session.get("subscriberId"), session.get("sid")));
        putIf(h, "subscriberid", firstNonEmpty(session.get("subscriberId"), session.get("sid")));
        putIf(h, "cl_subscriberid", firstNonEmpty(session.get("subscriberId"), session.get("sid")));
        putIf(h, "x-authenticated-userid", session.get("sid"));
        putIf(h, "x-subscriber-name", session.get("sName"));
        putIf(h, "profileid", session.get("profileId"));
        h.put("countryregion", "");
        h.put("screentype", "Small");
        h.put("x-device-platform", "MOBILE");
        h.put("x-device-type", "ANDROID");
        h.put("user-agent", API_UA);
        h.put("accept-encoding", "gzip");
        h.put("Connection", "Keep-Alive");
        return h;
    }

    private static void putIf(Map<String, String> h, String name, String value) {
        if (value != null && !value.isEmpty()) {
            h.put(name, value);
        }
    }

    private static String deviceId(OttSession session) {
        synchronized (session) {
            String id = session.get("deviceId");
            if (id.isEmpty()) {
                id = java.util.UUID.randomUUID().toString().replace("-", "");
                session.put("deviceId", id);
            }
            return id;
        }
    }

    // --- HTTP and small helpers ------------------------------------------------------------------

    private static Reply call(String method, String url, Map<String, String> headers, String body)
            throws IOException {
        URL current = new URL(url);
        String sendMethod = method;
        String sendBody = body;
        Map<String, String> sendHeaders = new LinkedHashMap<>(headers);
        for (int hop = 0; hop <= 5; hop++) {
            HttpURLConnection c = (HttpURLConnection) current.openConnection();
            try {
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(CONNECT_MS);
                c.setReadTimeout(TIMEOUT_MS);
                c.setUseCaches(false);
                c.setRequestMethod(sendMethod);
                for (Map.Entry<String, String> h : sendHeaders.entrySet()) {
                    c.setRequestProperty(h.getKey(), h.getValue());
                }
                if (sendBody != null && !sendMethod.equals("GET") && !sendMethod.equals("HEAD")) {
                    byte[] bytes = sendBody.getBytes(StandardCharsets.UTF_8);
                    c.setDoOutput(true);
                    try (OutputStream out = c.getOutputStream()) {
                        out.write(bytes);
                    }
                }
                int code = c.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String location = c.getHeaderField("Location");
                    if (location != null && !location.isEmpty() && hop < 5) {
                        URL next = new URL(current, location.trim());
                        if (!next.getHost().equalsIgnoreCase(current.getHost())) {
                            sendHeaders = withoutCredentials(sendHeaders);
                        }
                        if (code == 303 || (code == 302 && !sendMethod.equals("GET"))) {
                            sendMethod = "GET";
                            sendBody = null;
                        }
                        current = next;
                        continue;
                    }
                }
                String text = "";
                if (!sendMethod.equals("HEAD") && code != 204 && code != 205) {
                    InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
                    text = in == null ? "" : IptvHttp.readAll(IptvHttp.decode(IptvHttp.unpack(in)), MAX_CHARS);
                }
                return new Reply(code, text);
            } finally {
                c.disconnect();
            }
        }
        throw new IOException("Too many redirects from Tata Play");
    }

    private static Map<String, String> withoutCredentials(Map<String, String> headers) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> h : headers.entrySet()) {
            String k = h.getKey().toLowerCase(Locale.ROOT);
            if (k.equals("authorization") || k.equals("x-app-key") || k.equals("x-api-key")
                    || k.equals("sid") || k.equals("x-subscriber-id") || k.equals("subscriberid")
                    || k.equals("cl_subscriberid") || k.equals("x-authenticated-userid")
                    || k.equals("x-subscriber-name") || k.equals("profileid") || k.equals("cookie")) {
                continue;
            }
            out.put(h.getKey(), h.getValue());
        }
        return out;
    }

    private static JSONObject json(String body) {
        if (body == null) {
            return null;
        }
        try {
            Object v = new JSONTokener(body.trim()).nextValue();
            return v instanceof JSONObject ? (JSONObject) v : null;
        } catch (JSONException e) {
            return null;
        }
    }

    private static IOException apiError(Reply r, String fallback) {
        JSONObject o = json(r.body);
        String msg = o == null ? "" : firstNonEmpty(str(o, "message"), str(o, "errorMessage"),
                str(o, "error"), str(o, "error_msg")).trim();
        if (usable(msg)) {
            return new IOException("Tata Play: " + msg);
        }
        if (r.code >= 400) {
            return new IOException(fallback + " (HTTP " + r.code + ")");
        }
        return new IOException(fallback);
    }

    private static boolean usable(String message) {
        return OttProviders.showable(message);
    }

    private static long jwtExpirySeconds(String token) {
        try {
            String[] parts = token.split("\\.");
            if (parts.length < 2) {
                return 0;
            }
            byte[] raw = Base64.getUrlDecoder().decode(pad(parts[1]));
            JSONObject claims = new JSONObject(new String(raw, StandardCharsets.UTF_8));
            return number(claims.opt("exp"));
        } catch (RuntimeException | JSONException ignored) {
            // Unknown expiry.
        }
        return 0;
    }

    private static String pad(String b64) {
        StringBuilder s = new StringBuilder(b64);
        while (s.length() % 4 != 0) {
            s.append('=');
        }
        return s.toString();
    }

    private static long epochMillis(Object value) {
        long n = 0;
        if (value instanceof Number) {
            n = ((Number) value).longValue();
        } else if (value != null && value != JSONObject.NULL) {
            String s = value.toString().trim();
            if (!s.isEmpty()) {
                try {
                    n = Long.parseLong(s);
                } catch (NumberFormatException e) {
                    try {
                        n = (long) Double.parseDouble(s);
                    } catch (NumberFormatException ignored) {
                        n = 0;
                    }
                }
            }
        }
        if (n <= 0) {
            return 0;
        }
        return n < 100000000000L ? n * 1000L : n;
    }

    private static String idText(Object value) {
        if (value == null || value == JSONObject.NULL) {
            return "";
        }
        if (value instanceof Number) {
            double d = ((Number) value).doubleValue();
            if (!Double.isNaN(d) && !Double.isInfinite(d) && d == Math.rint(d)) {
                return Long.toString((long) d);
            }
            return value.toString().trim();
        }
        return value.toString().trim();
    }

    private static String firstNonEmpty(String... values) {
        if (values != null) {
            for (String v : values) {
                if (v != null && !v.isEmpty()) {
                    return v;
                }
            }
        }
        return "";
    }

    private static long number(Object value) {
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        if (value == null || value == JSONObject.NULL) {
            return 0;
        }
        try {
            return Long.parseLong(value.toString().trim());
        } catch (NumberFormatException e) {
            try {
                return (long) Double.parseDouble(value.toString().trim());
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
    }

    private static long parseLong(String s) {
        if (s == null || s.isEmpty()) {
            return 0;
        }
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String str(JSONObject o, String key) {
        return o == null ? "" : IptvChannel.str(o, key);
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }
}
