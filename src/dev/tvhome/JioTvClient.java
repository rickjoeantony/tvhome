package dev.tvhome;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * JioTV live TV for the user's own Jio account, through the API JioTV's Android app uses: mobile
 * number OTP sign-in, channel list, live HLS or DASH Widevine playback and seven days of catch-up.
 * Access, refresh, SSO and CRM values live in the OttSession and are renewed before expiry; the
 * device id and request headers match the app. Streams play directly in TV Home's player with the
 * HDNEA token as a cookie, and the licence is fetched by the TV's own Widevine CDM.
 *
 * Blocking calls; worker threads only. No android.* use, so it runs in JVM tests.
 */
final class JioTvClient implements OttProvider {

    static final List<String> LANGUAGES = Collections.unmodifiableList(Arrays.asList(
            "tamil", "telugu", "malayalam", "kannada", "hindi", "marathi", "bengali", "punjabi",
            "gujarati", "odia", "urdu", "bhojpuri", "assamese", "nepali", "english", "french", "other"));

    private static final Map<Integer, String> LANGUAGE_NAMES;
    private static final Map<Integer, String> CATEGORY_NAMES;

    static {
        Map<Integer, String> langs = new LinkedHashMap<>();
        langs.put(1, "Hindi");
        langs.put(2, "Marathi");
        langs.put(3, "Punjabi");
        langs.put(4, "Urdu");
        langs.put(5, "Bengali");
        langs.put(6, "English");
        langs.put(7, "Malayalam");
        langs.put(8, "Tamil");
        langs.put(9, "Gujarati");
        langs.put(10, "Odia");
        langs.put(11, "Telugu");
        langs.put(12, "Bhojpuri");
        langs.put(13, "Kannada");
        langs.put(14, "Assamese");
        langs.put(15, "Nepali");
        langs.put(16, "French");
        langs.put(18, "Other");
        LANGUAGE_NAMES = Collections.unmodifiableMap(langs);

        Map<Integer, String> cats = new LinkedHashMap<>();
        cats.put(5, "Entertainment");
        cats.put(6, "Movies");
        cats.put(7, "Kids");
        cats.put(8, "Sports");
        cats.put(9, "Lifestyle");
        cats.put(10, "Infotainment");
        cats.put(12, "News");
        cats.put(13, "Music");
        cats.put(15, "Devotional");
        cats.put(16, "Business");
        cats.put(17, "Educational");
        cats.put(18, "Shopping");
        cats.put(19, "JioDarshan");
        CATEGORY_NAMES = Collections.unmodifiableMap(cats);
    }

    // The app's own constants.
    private static final String APPKEY = "NzNiMDhlYzQyNjJm";
    private static final String USERGROUP = "tvYR7NSNn7rymo3F";
    private static final String API_UA = "okhttp/4.12.0";
    private static final String PLAYER_UA = "plaYtv/7.1.8 (Linux;Android 8.1.0) ExoPlayerLib/2.11.7";
    private static final String EPG_UA = "okhttp/4.12.13";
    private static final String VERSION_CODE = "422";

    private static final int CONNECT_MS = 10000;
    private static final int TIMEOUT_MS = 25000;
    private static final int MAX_CHARS = 8 << 20;
    private static final long DAY_MS = 24 * 60 * 60 * 1000L;
    private static final long IST_OFFSET_MS = 5 * 60 * 60 * 1000L + 30 * 60 * 1000L;
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final int CATCHUP_DAYS = 7;
    private static final String PROP_CATCHUP = "jiotv.catchup";

    private static final long JWT_LEAD_MS = 30 * 1000L;
    private static final long ACCESS_FALLBACK_TTL = 2 * 60 * 60 * 1000L;
    private static final long ACCESS_FALLBACK_LEAD = 10 * 60 * 1000L;
    private static final long SSO_FALLBACK_TTL = 24 * 60 * 60 * 1000L;
    private static final long SSO_FALLBACK_LEAD = 60 * 60 * 1000L;

    /** Upstream addresses; overridable in tests. */
    static final class Endpoints {
        final String sendOtp;
        final String verifyOtp;
        final String refreshAccess;
        final String refreshSso;
        final String channelsDefault;
        final String channelsAuth;
        final String playback;
        final String epg;

        Endpoints(String sendOtp, String verifyOtp, String refreshAccess, String refreshSso,
                String channelsDefault, String channelsAuth, String playback, String epg) {
            this.sendOtp = sendOtp;
            this.verifyOtp = verifyOtp;
            this.refreshAccess = refreshAccess;
            this.refreshSso = refreshSso;
            this.channelsDefault = channelsDefault;
            this.channelsAuth = channelsAuth;
            this.playback = playback;
            this.epg = epg;
        }

        static Endpoints production() {
            return new Endpoints(
                    "https://jiotvapi.media.jio.com/userservice/apis/v1/loginotp/send",
                    "https://jiotvapi.media.jio.com/userservice/apis/v1/loginotp/verify",
                    "https://auth.media.jio.com/tokenservice/apis/v1/refreshtoken?langId=6",
                    "https://tv.media.jio.com/apis/v2.0/loginotp/refresh?langId=6",
                    "https://jiotvapi.cdn.jio.com/apis/v3.1/getMobileChannelList/get/"
                            + "?langId=6&os=android&devicetype=phone&usertype=JIO&version=315&langId=6",
                    "https://jiotv.data.cdn.jio.com/apis/v3.1/getMobileChannelList/get/"
                            + "?os=android&devicetype=phone&usertype=" + USERGROUP,
                    "https://jiotvapi.media.jio.com/playback/apis/v1.1/geturl?langId=6",
                    "https://jiotvapi.cdn.jio.com/apis/v1.3/getepg/get");
        }
    }

    private static final class Reply {
        final int code;
        final String body;
        final List<String> cookies;

        Reply(int code, String body, List<String> cookies) {
            this.code = code;
            this.body = body == null ? "" : body;
            this.cookies = cookies == null ? Collections.emptyList() : cookies;
        }
    }

    private final Endpoints endpoints;
    /** Programme id (srno) by channel and start/end, filled by programmes() for catch-up. */
    private final Map<String, String> srnoCache = new LinkedHashMap<String, String>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > 1024;
        }
    };

    JioTvClient() {
        this(Endpoints.production());
    }

    JioTvClient(Endpoints endpoints) {
        this.endpoints = endpoints;
    }

    // --- Metadata --------------------------------------------------------------------------------

    @Override
    public String type() {
        return IptvSource.JIOTV;
    }

    @Override
    public String brand() {
        return "JioTV";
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
    public List<String> languages() {
        return LANGUAGES;
    }

    @Override
    public String about() {
        return "JioTV's live channels in TV Home, with a week of catch-up. Sign in with a Jio mobile number"
                + " and the OTP Jio texts to it.";
    }

    // --- Signing in ------------------------------------------------------------------------------

    @Override
    public boolean signedIn(IptvSource source, OttSession session) {
        if (!hasLogin(session)) {
            return false;
        }
        String saved = session.get("loginId");
        if (saved.isEmpty()) {
            return false;
        }
        try {
            return saved.equals(normalizeMobile(source.username));
        } catch (IOException e) {
            return source.username.trim().isEmpty();
        }
    }

    private static boolean hasLogin(OttSession session) {
        return !session.get("accessToken").isEmpty() && !session.get("refreshToken").isEmpty()
                && !session.get("ssoToken").isEmpty() && !session.get("crm").isEmpty();
    }

    @Override
    public void sendOtp(IptvSource source, OttSession session) throws IOException {
        String mobile = normalizeMobile(source.username);
        synchronized (session) {
            session.helpUrl = null;
            JSONObject payload = new JSONObject();
            try {
                payload.put("number", Base64.getEncoder().encodeToString(mobile.getBytes(StandardCharsets.UTF_8)));
            } catch (JSONException e) {
                throw new IOException("Could not prepare the JioTV request");
            }
            Reply r = call("POST", endpoints.sendOtp, otpHeaders(), payload.toString());
            if (r.code != 204) {
                throw apiError(r, "Could not send the JioTV OTP");
            }
        }
    }

    @Override
    public void signIn(IptvSource source, OttSession session, String secret) throws IOException {
        String mobile = normalizeMobile(source.username);
        String otp = secret == null ? "" : secret.trim();
        if (otp.isEmpty()) {
            throw new IOException("Enter the OTP JioTV sent");
        }
        synchronized (session) {
            session.helpUrl = null;
            String device = deviceId(session);
            JSONObject payload = new JSONObject();
            try {
                JSONObject platform = new JSONObject().put("name", "SM-G930F");
                JSONObject info = new JSONObject().put("type", "android").put("platform", platform)
                        .put("androidId", device);
                payload.put("number", Base64.getEncoder().encodeToString(mobile.getBytes(StandardCharsets.UTF_8)));
                payload.put("otp", otp);
                payload.put("deviceInfo", new JSONObject().put("consumptionDeviceName", "SM-G930F")
                        .put("info", info));
            } catch (JSONException e) {
                throw new IOException("Could not prepare the JioTV request");
            }
            Reply r = call("POST", endpoints.verifyOtp, otpHeaders(), payload.toString());
            if (r.code != 200) {
                throw apiError(r, "JioTV refused the sign-in; check the OTP and try again");
            }
            JSONObject o = json(r.body);
            String access = o == null ? "" : str(o, "authToken").trim();
            String refresh = o == null ? "" : str(o, "refreshToken").trim();
            String sso = o == null ? "" : str(o, "ssoToken").trim();
            JSONObject attrs = o == null ? null : o.optJSONObject("sessionAttributes");
            JSONObject user = attrs == null ? null : attrs.optJSONObject("user");
            String crm = user == null ? "" : str(user, "subscriberId").trim();
            String unique = user == null ? "" : str(user, "unique").trim();
            if (access.isEmpty()) {
                String msg = o == null ? "" : str(o, "message").trim();
                throw new IOException(usable(msg) ? "JioTV refused the sign-in: " + msg
                        : "JioTV refused the sign-in; check the OTP and try again");
            }
            long now = System.currentTimeMillis() / 1000;
            Map<String, String> state = new LinkedHashMap<>();
            state.put("accessToken", access);
            state.put("refreshToken", refresh);
            state.put("ssoToken", sso);
            state.put("crm", crm);
            state.put("uniqueId", unique);
            state.put("lastRefresh", String.valueOf(now));
            state.put("lastSsoRefresh", String.valueOf(now));
            state.put("deviceId", device);
            state.put("loginId", mobile);
            session.putAll(state);
        }
    }

    private static Map<String, String> otpHeaders() {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("User-Agent", API_UA);
        h.put("appname", "RJIL_JioTV");
        h.put("os", "android");
        h.put("devicetype", "phone");
        h.put("Content-Type", "application/json");
        return h;
    }

    private static String deviceId(OttSession session) {
        synchronized (session) {
            String id = session.get("deviceId");
            if (id.isEmpty()) {
                id = java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 16);
                session.put("deviceId", id);
            }
            return id;
        }
    }

    /** Ten digits, or 91/0 prefixed; spaces, dashes and a leading plus are allowed. */
    static String normalizeMobile(String raw) throws IOException {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) {
            throw new IOException("Enter your Jio mobile number");
        }
        StringBuilder digits = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch >= '0' && ch <= '9') {
                digits.append(ch);
            } else if (ch == '+' || ch == '-' || ch == ' ' || ch == '(' || ch == ')') {
                // Allowed separators.
            } else {
                throw new IOException("Enter a 10-digit Jio mobile number");
            }
        }
        String d = digits.toString();
        if (d.length() == 12 && d.startsWith("91")) {
            d = d.substring(2);
        } else if (d.length() == 11 && d.startsWith("0")) {
            d = d.substring(1);
        }
        if (d.length() != 10 || d.charAt(0) < '6' || d.charAt(0) > '9') {
            throw new IOException("Enter a 10-digit Jio mobile number");
        }
        return d;
    }

    // --- Token refresh ---------------------------------------------------------------------------

    private void ensureFreshQuiet(OttSession session) throws IOException {
        try {
            ensureFresh(session, false);
        } catch (IOException e) {
            if (!hasLogin(session)) {
                throw e;
            }
            // Existing credentials may still work; playback retries after a forced refresh.
        }
    }

    private void ensureFresh(OttSession session, boolean force) throws IOException {
        synchronized (session) {
            String access = session.get("accessToken");
            String refresh = session.get("refreshToken");
            String sso = session.get("ssoToken");
            String unique = session.get("uniqueId");
            boolean refreshAccess = !access.isEmpty() && !refresh.isEmpty()
                    && (force || shouldRefresh(access, session.get("lastRefresh"), ACCESS_FALLBACK_TTL,
                    ACCESS_FALLBACK_LEAD));
            boolean refreshSso = !sso.isEmpty() && !unique.isEmpty()
                    && (force || shouldRefresh(sso, session.get("lastSsoRefresh"), SSO_FALLBACK_TTL,
                    SSO_FALLBACK_LEAD));
            IOException first = null;
            if (refreshAccess) {
                try {
                    refreshAccessToken(session);
                } catch (IOException e) {
                    first = e;
                }
            }
            if (refreshSso && !session.get("ssoToken").isEmpty()) {
                try {
                    refreshSsoToken(session);
                } catch (IOException e) {
                    if (first == null) {
                        first = e;
                    }
                }
            }
            if (first != null) {
                throw first;
            }
        }
    }

    private void refreshAccessToken(OttSession session) throws IOException {
        String device = deviceId(session);
        String refresh = session.get("refreshToken");
        JSONObject body = new JSONObject();
        try {
            body.put("appName", "RJIL_JioTV").put("deviceId", device).put("refreshToken", refresh);
        } catch (JSONException e) {
            throw new IOException("Could not prepare the JioTV request");
        }
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("devicetype", "phone");
        headers.put("versionCode", VERSION_CODE);
        headers.put("os", "android");
        headers.put("Content-Type", "application/json; charset=utf-8");
        headers.put("User-Agent", API_UA);
        headers.put("accessToken", session.get("accessToken"));
        Reply r = call("POST", endpoints.refreshAccess, headers, body.toString());
        if (r.code == 401 || r.code == 403) {
            forgetTokens(session);
            throw new IOException("JioTV signed this TV out: sign in again in Settings > TV providers");
        }
        JSONObject o = r.code == 200 ? json(r.body) : null;
        if (r.code != 200 || o == null) {
            throw apiError(r, "Could not renew the JioTV sign-in");
        }
        String fresh = str(o, "authToken").trim();
        if (fresh.isEmpty()) {
            throw new IOException("JioTV didn't send a new sign-in token");
        }
        Map<String, String> state = new LinkedHashMap<>();
        state.put("accessToken", fresh);
        state.put("lastRefresh", String.valueOf(System.currentTimeMillis() / 1000));
        session.putAll(state);
    }

    private void refreshSsoToken(OttSession session) throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("devicetype", "phone");
        headers.put("versionCode", VERSION_CODE);
        headers.put("os", "android");
        headers.put("User-Agent", API_UA);
        headers.put("ssoToken", session.get("ssoToken"));
        headers.put("uniqueid", session.get("uniqueId"));
        headers.put("deviceid", deviceId(session));
        Reply r = call("GET", endpoints.refreshSso, headers, null);
        if (r.code == 401 || r.code == 403) {
            forgetTokens(session);
            throw new IOException("JioTV signed this TV out: sign in again in Settings > TV providers");
        }
        JSONObject o = r.code == 200 ? json(r.body) : null;
        if (r.code != 200 || o == null) {
            throw apiError(r, "Could not renew the JioTV sign-in");
        }
        String fresh = str(o, "ssoToken").trim();
        if (fresh.isEmpty()) {
            throw new IOException("JioTV didn't send a new SSO token");
        }
        Map<String, String> state = new LinkedHashMap<>();
        state.put("ssoToken", fresh);
        state.put("lastSsoRefresh", String.valueOf(System.currentTimeMillis() / 1000));
        session.putAll(state);
    }

    private static void forgetTokens(OttSession session) {
        synchronized (session) {
            session.put("accessToken", null);
            session.put("refreshToken", null);
            session.put("ssoToken", null);
            session.put("crm", null);
            session.put("uniqueId", null);
            session.put("lastRefresh", null);
            session.put("lastSsoRefresh", null);
        }
    }

    private static boolean shouldRefresh(String token, String lastRefresh, long ttlMs, long leadMs) {
        if (token == null || token.isEmpty()) {
            return true;
        }
        long exp = jwtExpirySeconds(token);
        if (exp > 0) {
            return exp * 1000L - System.currentTimeMillis() <= JWT_LEAD_MS;
        }
        if (lastRefresh == null || lastRefresh.trim().isEmpty()) {
            return true;
        }
        try {
            long at = Long.parseLong(lastRefresh.trim()) * 1000L;
            return System.currentTimeMillis() >= at + ttlMs - leadMs;
        } catch (NumberFormatException e) {
            return true;
        }
    }

    // --- Channels --------------------------------------------------------------------------------

    @Override
    public List<IptvChannel> channels(IptvSource source, OttSession session) throws IOException {
        ensureFreshQuiet(session);
        List<JSONObject> raw = new ArrayList<>();
        if (hasLogin(session)) {
            Reply r = fetchChannels(endpoints.channelsAuth, authChannelHeaders(session));
            if (r.code == 401 || r.code == 403) {
                try {
                    ensureFresh(session, true);
                } catch (IOException e) {
                    if (!hasLogin(session)) {
                        throw e;
                    }
                    // Retry with the existing credentials if only the renewal call failed.
                }
                if (hasLogin(session)) {
                    r = fetchChannels(endpoints.channelsAuth, authChannelHeaders(session));
                }
            }
            if (r.code == 200) {
                raw.addAll(parseChannels(r.body));
            }
            if (!raw.isEmpty()) {
                try {
                    Reply d = fetchChannels(endpoints.channelsDefault, defaultChannelHeaders());
                    if (d.code == 200) {
                        raw.addAll(parseChannels(d.body));
                    }
                } catch (IOException ignored) {
                    // Keep the authenticated list if the extra default list fails.
                }
            }
        }
        if (raw.isEmpty()) {
            Reply d = fetchChannels(endpoints.channelsDefault, defaultChannelHeaders());
            if (d.code != 200) {
                throw apiError(d, "Could not load the JioTV channels");
            }
            raw.addAll(parseChannels(d.body));
        }

        List<String> wanted = selectedLanguages(source);
        List<IptvChannel> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (JSONObject item : raw) {
            String rawId = idText(item.opt("channel_id"));
            String name = str(item, "channel_name").trim();
            if (rawId.isEmpty() || name.isEmpty()) {
                continue;
            }
            String key = rawId.isEmpty() ? name.toLowerCase(Locale.ROOT) : rawId;
            if (!seen.add(key)) {
                continue;
            }
            int langId = intValue(item.opt("channelLanguageId"));
            int catId = intValue(item.opt("channelCategoryId"));
            String language = LANGUAGE_NAMES.get(langId);
            String category = CATEGORY_NAMES.get(catId);
            String filterLanguage = language != null && !language.isEmpty()
                    ? language.toLowerCase(Locale.ROOT) : "other";
            if (wanted != null && !wanted.contains(filterLanguage)) {
                continue;
            }
            String group = language != null && !language.isEmpty() ? language
                    : category != null && !category.isEmpty() ? category : "Live TV";
            String logo = str(item, "logoUrl").trim();
            if (logo.startsWith("//")) {
                logo = "https:" + logo;
            } else if (!logo.startsWith("http://") && !logo.startsWith("https://")) {
                logo = "";
            }
            Map<String, String> props = new LinkedHashMap<>();
            if (item.optBoolean("isCatchupAvailable", false)) {
                props.put(PROP_CATCHUP, "1");
            }
            out.add(new IptvChannel(source.id, rawId, String.valueOf(out.size() + 1), name, group,
                    logo.isEmpty() ? null : logo, "", null, props.isEmpty() ? null : props, rawId, false));
        }
        return out;
    }

    private Reply fetchChannels(String url, Map<String, String> headers) throws IOException {
        return call("GET", url, headers, null);
    }

    private static List<JSONObject> parseChannels(String body) {
        JSONObject o = json(body);
        JSONArray arr = o == null ? null : o.optJSONArray("result");
        if (arr == null) {
            return Collections.emptyList();
        }
        List<JSONObject> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject item = arr.optJSONObject(i);
            if (item != null) {
                out.add(item);
            }
        }
        return out;
    }

    private static Map<String, String> defaultChannelHeaders() {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("User-Agent", API_UA);
        h.put("Accept", "application/json");
        h.put("devicetype", "phone");
        h.put("os", "android");
        h.put("appkey", APPKEY);
        h.put("lbcookie", "1");
        h.put("usertype", "JIO");
        return h;
    }

    private Map<String, String> authChannelHeaders(OttSession session) {
        Map<String, String> h = defaultChannelHeaders();
        h.put("versionCode", VERSION_CODE);
        h.put("usergroup", USERGROUP);
        h.put("languageId", "6");
        h.put("isott", "false");
        String access = session.get("accessToken");
        String sso = session.get("ssoToken");
        String crm = session.get("crm");
        String unique = session.get("uniqueId");
        if (!access.isEmpty()) {
            h.put("accessToken", access);
        }
        if (!sso.isEmpty()) {
            h.put("ssotoken", sso);
        }
        if (!crm.isEmpty()) {
            h.put("crmid", crm);
            h.put("subscriberId", crm);
            h.put("userId", crm);
        }
        if (!unique.isEmpty()) {
            h.put("uniqueId", unique);
        }
        return h;
    }

    private static List<String> selectedLanguages(IptvSource source) {
        String raw = source == null ? "" : source.languages.trim();
        if (raw.isEmpty()) {
            return null;
        }
        List<String> out = new ArrayList<>();
        for (String part : raw.split(",")) {
            String lang = part.trim().toLowerCase(Locale.ROOT);
            if (LANGUAGES.contains(lang) && !out.contains(lang)) {
                out.add(lang);
            }
        }
        return out.isEmpty() ? null : out;
    }

    @Override
    public int catchupDays(IptvSource source, IptvChannel channel) {
        if (channel == null || channel.props == null) {
            return 0;
        }
        return "1".equals(channel.props.get(PROP_CATCHUP)) ? CATCHUP_DAYS : 0;
    }

    // --- Playback --------------------------------------------------------------------------------

    @Override
    public IptvStream resolve(IptvSource source, OttSession session, IptvChannel channel) throws IOException {
        if (channel == null || channel.id.trim().isEmpty()) {
            throw new IOException("This JioTV channel has no id");
        }
        if (!hasLogin(session)) {
            throw new IOException("Sign in to JioTV in Settings > TV providers to play this channel");
        }
        ensureFreshQuiet(session);
        JSONObject o = playback(session, channel.id.trim(), false, null, 0, 0);
        return streamFromJson(channel, session, channel.id.trim(), o, false);
    }

    @Override
    public IptvStream resolve(IptvSource source, OttSession session, IptvChannel channel, long start, long end)
            throws IOException {
        if (channel == null || channel.id.trim().isEmpty()) {
            throw new IOException("This JioTV channel has no id");
        }
        if (catchupDays(source, channel) == 0) {
            throw new IOException("JioTV doesn't offer catch-up for this channel");
        }
        if (start <= 0 || end <= start) {
            throw new IOException("This programme's times are not valid");
        }
        if (!hasLogin(session)) {
            throw new IOException("Sign in to JioTV in Settings > TV providers to play catch-up");
        }
        ensureFreshQuiet(session);
        String channelId = channel.id.trim();
        String srno = srnoFor(channel, start, end);
        if (srno.isEmpty()) {
            throw new IOException("Pick this programme from the guide to play it again");
        }
        JSONObject o = playback(session, channelId, true, srno, start, end);
        return streamFromJson(channel, session, channelId, o, true);
    }

    private JSONObject playback(OttSession session, String channelId, boolean catchup, String srno,
            long start, long end) throws IOException {
        int connectionTries = catchup ? 3 : 2;
        for (int authAttempt = 0; authAttempt <= 1; authAttempt++) {
            if (authAttempt > 0) {
                try {
                    ensureFresh(session, true);
                } catch (IOException ignored) {
                    // The retry or the missing tokens will report the real failure.
                }
                if (!hasLogin(session)) {
                    throw new IOException("JioTV signed this TV out: sign in again in Settings > TV providers");
                }
            }
            String body = playbackBody(channelId, catchup, srno, start, end);
            Map<String, String> headers = liveHeaders(session, channelId, catchup ? srno : null);
            Reply r = null;
            IOException lastIo = null;
            for (int io = 0; io < connectionTries; io++) {
                try {
                    r = call("POST", endpoints.playback, headers, body);
                    lastIo = null;
                    break;
                } catch (IOException e) {
                    lastIo = e;
                }
            }
            if (r == null) {
                throw lastIo == null ? new IOException("Could not reach JioTV") : lastIo;
            }
            if ((r.code == 401 || r.code == 403) && authAttempt == 0) {
                continue;
            }
            if (r.code != 200) {
                throw playbackError(r, catchup, hasLogin(session));
            }
            JSONObject o = json(r.body);
            if (o == null) {
                throw new IOException("JioTV sent a playback answer TV Home can't read");
            }
            return o;
        }
        throw new IOException("JioTV refused playback");
    }

    private static String playbackBody(String channelId, boolean catchup, String srno, long start, long end) {
        StringBuilder b = new StringBuilder();
        if (catchup) {
            b.append("stream_type=Catchup&channel_id=").append(enc(channelId))
                    .append("&programId=").append(enc(srno))
                    .append("&showtime=000000&srno=").append(enc(srno))
                    .append("&begin=").append(enc(utcStamp(start)))
                    .append("&end=").append(enc(utcStamp(end)));
        } else {
            long now = System.currentTimeMillis();
            b.append("channel_id=").append(enc(channelId))
                    .append("&stream_type=Seek&begin=").append(enc(utcStamp(now)))
                    .append("&srno=").append(enc(utcDate(now)));
        }
        return b.toString();
    }

    private static String utcStamp(long millis) {
        return java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")
                .withZone(java.time.ZoneOffset.UTC).format(Instant.ofEpochMilli(millis));
    }

    private static String utcDate(long millis) {
        return java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd")
                .withZone(java.time.ZoneOffset.UTC).format(Instant.ofEpochMilli(millis));
    }

    private Map<String, String> liveHeaders(OttSession session, String channelId, String srno) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Content-Type", "application/x-www-form-urlencoded");
        h.put("appkey", APPKEY);
        h.put("channel_id", channelId);
        String crm = session.get("crm");
        h.put("crmid", crm);
        h.put("userId", crm);
        h.put("deviceId", deviceId(session));
        h.put("devicetype", "phone");
        h.put("isott", "false");
        h.put("languageId", "6");
        h.put("lbcookie", "1");
        h.put("os", "android");
        h.put("osVersion", "13");
        h.put("subscriberId", crm);
        h.put("uniqueId", session.get("uniqueId"));
        h.put("User-Agent", API_UA);
        h.put("usergroup", USERGROUP);
        h.put("versionCode", VERSION_CODE);
        h.put("accessToken", session.get("accessToken"));
        if (srno != null && !srno.isEmpty()) {
            h.put("srno", srno);
        }
        return h;
    }

    private static IOException playbackError(Reply r, boolean catchup, boolean loggedIn) {
        JSONObject o = json(r.body);
        String msg = "";
        if (o != null) {
            msg = firstNonEmpty(str(o, "message"), str(o, "error"), str(o, "errorMessage")).trim();
        }
        String lower = msg.toLowerCase(Locale.ROOT);
        if (lower.contains("plan") || lower.contains("subscri") || lower.contains("purchase")
                || lower.contains("entitle")) {
            return new IOException("This channel needs a JioTV subscription. Sign in with an eligible Jio plan"
                    + " in Settings > TV providers.");
        }
        String what = catchup ? "programme" : "channel";
        if ((r.code == 401 || r.code == 403) && !loggedIn) {
            return new IOException("Sign in to JioTV in Settings > TV providers to play this " + what);
        }
        if (usable(msg)) {
            return new IOException("JioTV can't play this " + what + ": " + msg);
        }
        if (r.code == 401 || r.code == 403) {
            return new IOException("JioTV refused this " + what + ": sign in again in Settings > TV providers");
        }
        return new IOException("JioTV can't play this " + what + " (HTTP " + r.code + ")");
    }

    private IptvStream streamFromJson(IptvChannel channel, OttSession session, String channelId, JSONObject o,
            boolean catchup) throws IOException {
        JSONObject bitrates = o.optJSONObject("bitrates");
        String bAuto = str(bitrates, "auto").trim();
        String bHigh = str(bitrates, "high").trim();
        String bMedium = str(bitrates, "medium").trim();
        String bLow = str(bitrates, "low").trim();
        String resultUrl = str(o, "result").trim();
        JSONObject mpd = o.optJSONObject("mpd");
        JSONObject mpdBitrates = mpd == null ? null : mpd.optJSONObject("bitrates");
        String mAuto = firstNonEmpty(str(mpdBitrates, "auto"), str(mpd, "auto")).trim();
        String mHigh = firstNonEmpty(str(mpdBitrates, "high"), str(mpd, "high")).trim();
        String mMedium = firstNonEmpty(str(mpdBitrates, "medium"), str(mpd, "medium")).trim();
        String mLow = firstNonEmpty(str(mpdBitrates, "low"), str(mpd, "low")).trim();
        String mResult = mpd == null ? "" : str(mpd, "result").trim();
        String licenseUrl = firstNonEmpty(str(o, "keyUrl"), mpd == null ? "" : str(mpd, "key")).trim();

        String token = hdneaToken(bAuto, bHigh, bMedium, bLow, resultUrl, mAuto, mHigh, mMedium, mLow, mResult,
                licenseUrl);
        if (!token.isEmpty()) {
            bAuto = withHdnea(bAuto, token);
            bHigh = withHdnea(bHigh, token);
            bMedium = withHdnea(bMedium, token);
            bLow = withHdnea(bLow, token);
            resultUrl = withHdnea(resultUrl, token);
            mAuto = withHdnea(mAuto, token);
            mHigh = withHdnea(mHigh, token);
            mMedium = withHdnea(mMedium, token);
            mLow = withHdnea(mLow, token);
            mResult = withHdnea(mResult, token);
            licenseUrl = withHdnea(licenseUrl, token);
        }

        String mpdChoice = firstNonEmpty(mHigh, mAuto, mMedium, mLow, mResult);
        if (!licenseUrl.isEmpty() && !mpdChoice.isEmpty()) {
            String manifest = absolute(mpdChoice);
            String license = absolute(licenseUrl);
            Map<String, String> cookies = new LinkedHashMap<>();
            if (!token.isEmpty()) {
                cookies.put("__hdnea__", token);
            }
            try {
                Reply head = head(manifest, token);
                if (head.code >= 200 && head.code < 400) {
                    addSetCookies(cookies, head.cookies);
                }
            } catch (IOException ignored) {
                // No CDN cookies on offer; the licence request still carries the account headers.
            }
            String effectiveToken = cookies.containsKey("__hdnea__") ? cookies.get("__hdnea__") : token;
            Map<String, String> streamHeaders = new LinkedHashMap<>();
            streamHeaders.put("User-Agent", PLAYER_UA);
            if (!effectiveToken.isEmpty()) {
                streamHeaders.put("Cookie", "__hdnea__=" + effectiveToken);
            }
            Map<String, String> props = new LinkedHashMap<>();
            props.put("inputstream.adaptive.manifest_type", "mpd");
            props.put("inputstream.adaptive.license_type", "com.widevine.alpha");
            props.put("inputstream.adaptive.license_key",
                    licenseKey(license, licenseHeaders(session, channelId, cookies)));
            return new IptvStream(channel, manifest, streamHeaders, props);
        }

        String stream = firstNonEmpty(bAuto, bHigh, bMedium, bLow, resultUrl);
        boolean mpdFallback = false;
        if (stream.isEmpty()) {
            stream = firstNonEmpty(mAuto, mHigh, mMedium, mLow, mResult);
            mpdFallback = !stream.isEmpty();
        }
        if (stream.isEmpty()) {
            throw noStream(o, catchup);
        }
        stream = absolute(stream);
        boolean dash = mpdFallback || stream.toLowerCase(Locale.ROOT).contains(".mpd");
        Map<String, String> headers = cdnHeaders(session, token, !dash);
        Map<String, String> props = new LinkedHashMap<>();
        props.put("inputstream.adaptive.manifest_type", dash ? "mpd" : "hls");
        return new IptvStream(channel, stream, headers, props);
    }

    private static IOException noStream(JSONObject o, boolean catchup) {
        String msg = o == null ? "" : str(o, "message").trim();
        String lower = msg.toLowerCase(Locale.ROOT);
        if (lower.contains("plan") || lower.contains("subscri") || lower.contains("purchase")
                || lower.contains("entitle")) {
            return new IOException("This channel needs a JioTV subscription. Sign in with an eligible Jio plan"
                    + " in Settings > TV providers.");
        }
        return new IOException("JioTV didn't return a playable stream for this "
                + (catchup ? "programme" : "channel"));
    }

    private Map<String, String> cdnHeaders(OttSession session, String token, boolean full) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("User-Agent", PLAYER_UA);
        if (!token.isEmpty()) {
            h.put("Cookie", "__hdnea__=" + token);
        }
        if (full) {
            h.put("appkey", APPKEY);
            String crm = session.get("crm");
            h.put("crmid", crm);
            h.put("userId", crm);
            h.put("deviceId", deviceId(session));
            h.put("devicetype", "phone");
            h.put("isott", "false");
            h.put("languageId", "6");
            h.put("lbcookie", "1");
            h.put("os", "android");
            h.put("osVersion", "13");
            h.put("subscriberId", crm);
            h.put("uniqueId", session.get("uniqueId"));
            h.put("usergroup", USERGROUP);
            h.put("versionCode", VERSION_CODE);
        }
        return h;
    }

    private Map<String, String> licenseHeaders(OttSession session, String channelId, Map<String, String> cookies) {
        String crm = session.get("crm");
        Map<String, String> h = new LinkedHashMap<>();
        h.put("accesstoken", session.get("accessToken"));
        h.put("os", "android");
        h.put("appName", "RJIL_JioTV");
        h.put("subscriberId", crm);
        h.put("User-Agent", PLAYER_UA);
        h.put("ssotoken", session.get("ssoToken"));
        h.put("x-platform", "android");
        h.put("srno", srnoNow());
        h.put("crmid", crm);
        h.put("channelid", channelId);
        h.put("uniqueId", session.get("uniqueId"));
        h.put("versionCode", VERSION_CODE);
        h.put("usergroup", USERGROUP);
        h.put("devicetype", "phone");
        h.put("Accept-Encoding", "gzip, deflate");
        h.put("osVersion", "13");
        h.put("deviceId", deviceId(session));
        h.put("Content-Type", "application/octet-stream");
        h.put("Connection", "keep-alive");
        String cookie = cookieHeader(cookies);
        if (!cookie.isEmpty()) {
            h.put("Cookie", cookie);
        }
        return h;
    }

    private static String srnoNow() {
        LocalDateTime now = LocalDateTime.now();
        return String.format(Locale.ROOT, "%02d%02d%02d%02d%02d%02d%03d", now.getYear() % 100,
                now.getMonthValue(), now.getDayOfMonth(), now.getHour(), now.getMinute(),
                now.getSecond(), now.getNano() / 1000000);
    }

    private Reply head(String url, String token) throws IOException {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("User-Agent", PLAYER_UA);
        if (!token.isEmpty()) {
            h.put("Cookie", "__hdnea__=" + token);
        }
        return call("HEAD", url, h, null);
    }

    private static Map<String, String> addSetCookies(Map<String, String> jar, List<String> setCookies) {
        for (String sc : setCookies) {
            if (sc == null) {
                continue;
            }
            String first = sc.split(";", 2)[0].trim();
            int eq = first.indexOf('=');
            if (eq > 0) {
                String name = first.substring(0, eq).trim();
                String value = first.substring(eq + 1).trim();
                if (!name.isEmpty()) {
                    jar.put(name, value);
                }
            }
        }
        return jar;
    }

    private static String cookieHeader(Map<String, String> cookies) {
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, String> e : cookies.entrySet()) {
            if (e.getKey().isEmpty() || e.getValue() == null || e.getValue().isEmpty()) {
                continue;
            }
            if (out.length() > 0) {
                out.append("; ");
            }
            out.append(e.getKey()).append('=').append(e.getValue());
        }
        return out.toString();
    }

    /**
     * inputstream.adaptive's "URL|headers|body|response": JioTV's licence endpoint takes the raw
     * Widevine challenge and answers with the raw licence.
     */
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

    private static String hdneaToken(String... urls) {
        String hdnea = "";
        String hdnea2 = "";
        for (String u : urls) {
            if (u == null || u.isEmpty()) {
                continue;
            }
            int q = u.indexOf('?');
            if (q < 0) {
                continue;
            }
            String query = u.substring(q + 1);
            int hash = query.indexOf('#');
            if (hash >= 0) {
                query = query.substring(0, hash);
            }
            for (String part : query.split("&")) {
                int eq = part.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String name = part.substring(0, eq);
                if ("__hdnea__".equals(name)) {
                    if (hdnea2.isEmpty()) {
                        hdnea2 = decodeQuery(part.substring(eq + 1));
                    }
                } else if ("hdnea".equals(name)) {
                    if (hdnea.isEmpty()) {
                        hdnea = decodeQuery(part.substring(eq + 1));
                    }
                }
            }
        }
        return !hdnea2.isEmpty() ? hdnea2 : hdnea;
    }

    private static boolean containsHdnea(String url) {
        return url.contains("hdnea=") || url.contains("__hdnea__=");
    }

    private static String withHdnea(String url, String token) {
        if (url == null || url.isEmpty() || token == null || token.isEmpty() || containsHdnea(url)) {
            return url == null ? "" : url;
        }
        return url + (url.contains("?") ? "&" : "?") + "hdnea=" + enc(token);
    }

    private static String decodeQuery(String value) {
        try {
            return URLDecoder.decode(value, "UTF-8");
        } catch (Exception e) {
            return value;
        }
    }

    private String absolute(String url) throws IOException {
        String u = url == null ? "" : url.trim();
        if (u.startsWith("http://") || u.startsWith("https://")) {
            return u;
        }
        try {
            return new URL(new URL(endpoints.playback), u).toString();
        } catch (MalformedURLException e) {
            throw new IOException("JioTV sent an invalid stream address");
        }
    }

    // --- Guide and catch-up ----------------------------------------------------------------------

    @Override
    public List<Programme> programmes(IptvSource source, OttSession session, IptvChannel channel, long dayStart)
            throws IOException {
        if (channel == null || channel.id.trim().isEmpty()) {
            return Collections.emptyList();
        }
        String channelId = channel.id.trim();
        List<JSONObject> items = epgItems(channelId, epgOffset(dayStart));
        boolean catchupCapable = catchupDays(source, channel) > 0;
        long now = System.currentTimeMillis();
        List<Programme> out = new ArrayList<>();
        for (JSONObject item : items) {
            long start = epochMillis(item.opt("startEpoch"));
            long end = epochMillis(item.opt("endEpoch"));
            if (start <= 0 || end <= start || end <= dayStart || start >= dayStart + DAY_MS) {
                continue;
            }
            String title = str(item, "showname").trim();
            String description = str(item, "description").trim();
            String srno = idText(item.opt("srno"));
            if (!srno.isEmpty()) {
                rememberSrno(channelId, start, end, srno);
            }
            out.add(new Programme(title.isEmpty() ? "Programme" : title, description, start, end,
                    catchupCapable && end <= now, srno));
        }
        out.sort((a, b) -> Long.compare(a.start, b.start));
        return out;
    }

    private String srnoFor(IptvChannel channel, long start, long end) throws IOException {
        String channelId = channel.id.trim();
        String key = srnoKey(channelId, start, end);
        synchronized (srnoCache) {
            String cached = srnoCache.get(key);
            if (cached != null && !cached.isEmpty()) {
                return cached;
            }
        }
        List<JSONObject> items = epgItems(channelId, epgOffset(start));
        for (JSONObject item : items) {
            long s = epochMillis(item.opt("startEpoch"));
            long e = epochMillis(item.opt("endEpoch"));
            String srno = idText(item.opt("srno"));
            if (srno.isEmpty() || s <= 0 || e <= s) {
                continue;
            }
            rememberSrno(channelId, s, e, srno);
            if (Math.abs(s - start) <= 1000 && Math.abs(e - end) <= 1000) {
                rememberSrno(channelId, start, end, srno);
                return srno;
            }
        }
        return "";
    }

    private static String srnoKey(String channelId, long start, long end) {
        return channelId + "|" + start + "|" + end;
    }

    private void rememberSrno(String channelId, long start, long end, String srno) {
        if (srno == null || srno.isEmpty()) {
            return;
        }
        synchronized (srnoCache) {
            srnoCache.put(srnoKey(channelId, start, end), srno);
        }
    }

    private List<JSONObject> epgItems(String channelId, int offset) throws IOException {
        JSONObject o = fetchEpg(channelId, offset);
        int lag = epgDayLag(o, offset);
        if (lag > 0) {
            try {
                JSONObject adjusted = fetchEpg(channelId, offset + lag);
                if (adjusted.optJSONArray("epg") != null) {
                    o = adjusted;
                }
            } catch (IOException ignored) {
                // Keep the original answer if the correcting fetch fails.
            }
        }
        JSONArray arr = o.optJSONArray("epg");
        List<JSONObject> out = new ArrayList<>();
        for (int i = 0; arr != null && i < arr.length(); i++) {
            JSONObject item = arr.optJSONObject(i);
            if (item != null) {
                out.add(item);
            }
        }
        return out;
    }

    private JSONObject fetchEpg(String channelId, int offset) throws IOException {
        String base = endpoints.epg;
        String url = base + (base.contains("?") ? "&" : "?") + "offset=" + offset
                + "&channel_id=" + enc(channelId) + "&langId=6";
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("User-Agent", EPG_UA);
        headers.put("Accept-Encoding", "gzip");
        Reply r = call("GET", url, headers, null);
        if (r.code != 200) {
            throw apiError(r, "Could not load the JioTV guide");
        }
        JSONObject o = json(r.body);
        if (o == null) {
            throw new IOException("JioTV sent a guide TV Home can't read");
        }
        return o;
    }

    private static int epgDayLag(JSONObject o, int requestedOffset) {
        JSONArray arr = o == null ? null : o.optJSONArray("epg");
        if (arr == null || arr.length() == 0) {
            return 0;
        }
        JSONObject first = arr.optJSONObject(0);
        String serverDate = first == null ? "" : str(first, "serverDate").trim();
        if (serverDate.isEmpty()) {
            return 0;
        }
        long at = isoMillis(serverDate);
        if (at <= 0) {
            return 0;
        }
        long epgDay = Math.floorDiv(at + IST_OFFSET_MS, DAY_MS);
        long today = Math.floorDiv(System.currentTimeMillis() + IST_OFFSET_MS, DAY_MS);
        long delta = today + requestedOffset - epgDay;
        return delta > 0 ? (int) delta : 0;
    }

    private static int epgOffset(long at) {
        LocalDate requested = Instant.ofEpochMilli(at).atZone(IST).toLocalDate();
        LocalDate today = LocalDate.now(IST);
        return (int) ChronoUnit.DAYS.between(today, requested);
    }

    private static long isoMillis(String value) {
        try {
            return java.time.OffsetDateTime.parse(value,
                    java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant().toEpochMilli();
        } catch (DateTimeParseException ignored) {
            // Next.
        }
        try {
            return Instant.parse(value).toEpochMilli();
        } catch (DateTimeParseException ignored) {
            return 0;
        }
    }

    /** Seconds or milliseconds since the epoch, as the JioTV guide sends either. */
    private static long epochMillis(Object value) {
        long n = 0;
        if (value instanceof Number) {
            n = (long) ((Number) value).doubleValue();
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

    /** An id or srno sent as a JSON number or string, without a decimal tail. */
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

    // --- Requests --------------------------------------------------------------------------------

    private static Reply call(String method, String url, Map<String, String> headers, String body)
            throws IOException {
        URL current = new URL(url);
        String sendMethod = method;
        String sendBody = body;
        Map<String, String> sendHeaders = new LinkedHashMap<>(headers);
        List<String> cookies = new ArrayList<>();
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
                collectCookies(c, cookies);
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
                return new Reply(code, text, cookies);
            } finally {
                c.disconnect();
            }
        }
        throw new IOException("Too many redirects from JioTV");
    }

    private static void collectCookies(HttpURLConnection c, List<String> into) {
        Map<String, List<String>> fields = c.getHeaderFields();
        if (fields == null) {
            return;
        }
        for (Map.Entry<String, List<String>> e : fields.entrySet()) {
            if (e.getKey() == null || !e.getKey().equalsIgnoreCase("Set-Cookie") || e.getValue() == null) {
                continue;
            }
            List<String> values = e.getValue();
            for (int i = values.size() - 1; i >= 0; i--) {
                String v = values.get(i);
                if (v != null && !v.isEmpty()) {
                    into.add(v);
                }
            }
        }
    }

    private static Map<String, String> withoutCredentials(Map<String, String> headers) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> h : headers.entrySet()) {
            String k = h.getKey().toLowerCase(Locale.ROOT);
            if (k.equals("authorization") || k.equals("accesstoken") || k.equals("ssotoken")
                    || k.equals("crmid") || k.equals("subscriberid") || k.equals("uniqueid")
                    || k.equals("userid") || k.equals("deviceid") || k.equals("cookie")) {
                continue;
            }
            out.put(h.getKey(), h.getValue());
        }
        return out;
    }

    // --- Answers and small helpers ---------------------------------------------------------------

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
        String msg = o == null ? "" : firstNonEmpty(str(o, "message"), str(o, "error_msg"),
                str(o, "error")).trim();
        if (usable(msg)) {
            return new IOException("JioTV: " + msg);
        }
        if (r.code >= 400) {
            return new IOException(fallback + " (HTTP " + r.code + ")");
        }
        return new IOException(fallback);
    }

    private static boolean usable(String message) {
        return message != null && !message.trim().isEmpty() && message.length() <= 160
                && !message.contains("://");
    }

    private static long jwtExpirySeconds(String token) {
        try {
            String[] parts = token.split("\\.");
            if (parts.length < 2) {
                return 0;
            }
            byte[] raw = Base64.getUrlDecoder().decode(pad(parts[1]));
            JSONObject claims = new JSONObject(new String(raw, StandardCharsets.UTF_8));
            Object exp = claims.opt("exp");
            if (exp instanceof Number) {
                return ((Number) exp).longValue();
            }
            if (exp != null && exp != JSONObject.NULL) {
                return Long.parseLong(exp.toString().trim());
            }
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

    private static String str(JSONObject o, String key) {
        return o == null ? "" : IptvChannel.str(o, key);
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

    private static int intValue(Object value) {
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        if (value == null || value == JSONObject.NULL) {
            return 0;
        }
        try {
            return Integer.parseInt(value.toString().trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }
}
