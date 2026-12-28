package dev.tvhome;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * JioHotstar live TV for the user's own account, through the web BFF API JioHotstar's website
 * uses: mobile number OTP sign-in, live channel discovery from its news sitemap, live news page
 * and known linear channels, and DASH or HLS playback with a Widevine licence fetched by the TV's
 * own CDM. The account token and cookies live in the OttSession and are renewed with /v2/start as
 * the web client does; no device is ever signed out automatically.
 *
 * Blocking calls; worker threads only. No android.* use, so it runs in JVM tests.
 */
final class JioHotstarClient implements OttProvider {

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
        LANGUAGE_NAMES = Collections.unmodifiableMap(langs);

        Map<Integer, String> cats = new LinkedHashMap<>();
        cats.put(5, "Entertainment");
        cats.put(6, "Movies");
        cats.put(7, "Kids");
        cats.put(8, "Sports");
        cats.put(12, "News");
        cats.put(13, "Music");
        cats.put(16, "Business");
        CATEGORY_NAMES = Collections.unmodifiableMap(cats);
    }

    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
            + " (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36";
    private static final String ORIGIN = "https://www.hotstar.com";
    private static final String REFERER = "https://www.hotstar.com/in";
    private static final String CDN_REFERER = "https://www.hotstar.com/";
    private static final String APP_VERSION_CODE = "261207000";
    private static final String CLIENT_HEADER = "platform:web;app_version:26.12.07.0;browser:Chrome;"
            + "schema_version:0.0.1918;os:Windows;os_version:10;browser_version:134.0.0.0";
    private static final String DEFAULT_SEND_OTP_PATH =
            "/v2/pages/1/spaces/1/widgets/8?action=sendOtp&page_enum=login&qrCode=true";
    private static final String DEFAULT_VERIFY_OTP_PATH =
            "/v2/pages/1/spaces/1/widgets/9?action=verifyOtp&page_enum=login&qrCode=true";
    private static final String PLAYER_CAPABILITIES_JSON =
            "{\"ads\":[\"non_ssai\"],\"audio_channel\":[\"stereo\"],\"container\":[\"fmp4\",\"ts\"],"
                    + "\"dvr\":[\"short\"],\"dynamic_range\":[\"sdr\"],\"encryption\":[\"plain\",\"widevine\"],"
                    + "\"ladder\":[\"web\",\"tv\",\"phone\"],\"package\":[\"dash\",\"hls\"],"
                    + "\"resolution\":[\"sd\",\"hd\"],\"video_codec\":[\"h264\"],"
                    + "\"true_resolution\":[\"sd\",\"hd\"]}";
    private static final String PLAYER_DRM_PARAMETERS_JSON =
            "{\"hdcp_version\":[\"HDCP_V1\"],\"widevine_security_level\":[\"SW_SECURE_DECODE\","
                    + "\"SW_SECURE_CRYPTO\"],\"playready_security_level\":[]}";

    private static final String PROP_WATCH_FILTER = "jiohotstar.watch_filter";
    private static final int CONNECT_MS = 10000;
    private static final int TIMEOUT_MS = 25000;
    private static final int MAX_CHARS = 8 << 20;
    private static final long CHANNELS_TTL_MS = 15 * 60 * 1000L;
    private static final long CDN_COOKIE_TTL_MS = 4 * 60 * 60 * 1000L;
    private static final long TOKEN_REFRESH_WINDOW_MS = 4 * 60 * 60 * 1000L;

    private static final Pattern SITEMAP_LOC = Pattern.compile("<loc>\\s*([^<]+?)\\s*</loc>");

    private static final String[] KNOWN_LINEAR_IDS = {
            "1260000025", "1260000035", "1260000033", "1260000034", "1260000024", "1260000017",
            "1260000031", "1260000040", "1260000020", "1260000018", "1260000016", "1260000008",
            "1260000019", "1260000014", "1260000039", "1260000006", "1260000002", "1260000043",
            "1260000012", "1260000004", "1260000042"
    };

    private static ChannelMeta knownLinear(String rawId) {
        switch (rawId) {
            case "1260000025":
                return new ChannelMeta("Star Sports Hindi 1", 8, 1,
                        "sources/r1/cms/prod/7198/597198-h");
            case "1260000035":
                return new ChannelMeta("Star Sports 1", 8, 6,
                        "sources/r1/cms/prod/7194/597194-h");
            case "1260000033":
                return new ChannelMeta("Star Sports 2", 8, 6,
                        "sources/r1/cms/prod/7196/597196-h");
            case "1260000034":
                return new ChannelMeta("Star Sports Select HD1", 8, 6,
                        "sources/r1/cms/prod/7226/597226-h");
            case "1260000024":
                return new ChannelMeta("Star Sports Select HD2", 8, 6,
                        "sources/r1/cms/prod/7227/597227-h");
            case "1260000017":
                return new ChannelMeta("StarPlus", 5, 1,
                        "sources/r1/cms/prod/7049/597049-h");
            case "1260000031":
                return new ChannelMeta("Star Bharat", 5, 1,
                        "sources/r1/cms/prod/7236/597236-h");
            case "1260000040":
                return new ChannelMeta("Star Gold", 6, 1,
                        "sources/r1/cms/prod/7211/597211-h");
            case "1260000020":
                return new ChannelMeta("Star Utsav", 5, 1,
                        "sources/r1/cms/prod/104/1739269240104-i");
            case "1260000018":
                return new ChannelMeta("Star Vijay", 5, 8,
                        "sources/r1/cms/prod/7209/597209-h");
            case "1260000016":
                return new ChannelMeta("Star Maa", 5, 11,
                        "sources/r1/cms/prod/7230/597230-h");
            case "1260000008":
                return new ChannelMeta("Star Maa Movies", 6, 11,
                        "sources/r1/cms/prod/7231/597231-h");
            case "1260000019":
                return new ChannelMeta("Maa Gold", 6, 11,
                        "sources/r1/cms/prod/7234/597234-h");
            case "1260000014":
                return new ChannelMeta("Star Jalsha", 5, 5,
                        "sources/r1/cms/prod/7087/1739269057087-i");
            case "1260000039":
                return new ChannelMeta("Jalsha Movies", 6, 5,
                        "sources/r1/cms/prod/7202/597202-h");
            case "1260000006":
                return new ChannelMeta("Star Pravah", 5, 2,
                        "sources/r1/cms/prod/7216/597216-h");
            case "1260000002":
                return new ChannelMeta("Star Suvarna", 5, 13,
                        "sources/r1/cms/prod/6127/1739269326127-i");
            case "1260000043":
                return new ChannelMeta("Star Suvarna Plus", 6, 13,
                        "sources/r1/cms/prod/7203/597203-h");
            case "1260000012":
                return new ChannelMeta("Asianet", 5, 7,
                        "sources/r1/cms/prod/7199/597199-h");
            case "1260000004":
                return new ChannelMeta("Asianet Plus", 5, 7,
                        "sources/r1/cms/prod/975/1739269410975-i");
            case "1260000042":
                return new ChannelMeta("Asianet Movies", 6, 7,
                        "sources/r1/cms/prod/7215/597215-h");
            default:
                return null;
        }
    }

    private static ChannelMeta knownFallback(String rawId) {
        switch (rawId) {
            case "1540072843":
                return new ChannelMeta("TATA IPL TV", 8, 1,
                        "sources/r1/cms/prod/1057/1782285911057-b");
            case "1540072704":
                return new ChannelMeta("ICC Champions TV", 8, 1,
                        "sources/r1/cms/prod/8651/1782285268651-b");
            case "1540072851":
                return new ChannelMeta("Star Sports Cricket Classics", 8, 1,
                        "sources/r1/cms/prod/7739/1782284837739-b");
            case "1540072848":
                return new ChannelMeta("Follow The Blues", 8, 1,
                        "sources/r1/cms/prod/9080/1793261069080-b");
            case "1540073134":
                return new ChannelMeta("Star Vijay Classics", 5, 8,
                        "sources/r1/cms/prod/9026/1783431949026-h");
            case "1540074035":
                return new ChannelMeta("Star Vijay Kalakkal Comedy", 5, 8,
                        "sources/r1/cms/prod/8806/1783431318806-h");
            case "1540074041":
                return new ChannelMeta("Star Vijay Super Singer", 13, 8,
                        "sources/r1/cms/prod/9408/1783431839408-h");
            case "1540074038":
                return new ChannelMeta("Star Vijay Movie Time", 6, 8,
                        "sources/r1/cms/prod/551/1783431460551-h");
            case "1540074032":
                return new ChannelMeta("Star Vijay Fun Games", 5, 8,
                        "sources/r1/cms/prod/1469/1783430931469-h");
            case "1540089964":
                return new ChannelMeta("Savdhaan India - Crime 24/7", 5, 1,
                        "sources/r1/cms/prod/3723/1796911263723-h");
            case "1271698275":
                return new ChannelMeta("BBS20: 24 HRS Channel", 5, 1,
                        "sources/r1/cms/prod/8464/1788708838464-b");
            case "1271698289":
                return new ChannelMeta("BBS10: 24X7 Stream", 5, 8,
                        "sources/r1/cms/prod/945/1788866480945-b");
            case "1271698292":
                return new ChannelMeta("BBS10: 24X7 Stream", 5, 11,
                        "sources/r1/cms/prod/1963/1793019361963-b");
            case "1271698294":
                return new ChannelMeta("BBS13: 24X7 Stream", 5, 13,
                        "sources/r1/cms/prod/7246/1788706787246-b");
            default:
                return null;
        }
    }

    private static final Map<String, String> SLUG_ACRONYMS;

    static {
        Map<String, String> m = new HashMap<>();
        m.put("tv", "TV");
        m.put("tv18", "TV18");
        m.put("ipl", "IPL");
        m.put("icc", "ICC");
        m.put("tata", "TATA");
        m.put("cnbc", "CNBC");
        m.put("cnn", "CNN");
        m.put("ne", "NE");
        m.put("up", "UP");
        m.put("mp", "MP");
        m.put("ncr", "NCR");
        m.put("hrs", "HRS");
        m.put("24x7", "24X7");
        m.put("bbs", "BBS");
        m.put("bbs10", "BBS10");
        m.put("bbs13", "BBS13");
        m.put("bbs20", "BBS20");
        SLUG_ACRONYMS = Collections.unmodifiableMap(m);
    }

    /** Upstream addresses; overridable in tests. */
    static final class Endpoints {
        final String homePage;
        final String bffBase;
        final String sitemapNews;
        final String imageBase;

        Endpoints(String homePage, String bffBase, String sitemapNews, String imageBase) {
            this.homePage = homePage;
            this.bffBase = bffBase;
            this.sitemapNews = sitemapNews;
            this.imageBase = imageBase;
        }

        static Endpoints production() {
            return new Endpoints(
                    "https://www.hotstar.com/in",
                    "https://www.hotstar.com/api/internal/bff",
                    "https://www.hotstar.com/in/new-sitemap-NEWS_LIVE-1.xml",
                    "https://img10.hotstar.com/image/upload/f_auto/");
        }
    }

    private static final class Reply {
        final int code;
        final String body;
        final String updatedToken;
        final String userToken;
        final Map<String, String> cookies;
        final String finalUrl;

        Reply(int code, String body, String updatedToken, String userToken,
                Map<String, String> cookies, String finalUrl) {
            this.code = code;
            this.body = body == null ? "" : body;
            this.updatedToken = updatedToken == null ? "" : updatedToken;
            this.userToken = userToken == null ? "" : userToken;
            this.cookies = cookies == null ? Collections.emptyMap() : cookies;
            this.finalUrl = finalUrl == null ? "" : finalUrl;
        }

        /** The response's updated token header, else its user token header. */
        String token() {
            return !updatedToken.isEmpty() ? updatedToken : userToken;
        }
    }

    static final class ApiException extends IOException {
        final int status;

        ApiException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private static final class ChannelMeta {
        final String title;
        final int category;
        final int language;
        final String logoPath;

        ChannelMeta(String title, int category, int language, String logoPath) {
            this.title = title;
            this.category = category;
            this.language = language;
            this.logoPath = logoPath;
        }
    }

    private static final class Candidate {
        final String rawId;
        String name;
        String logoPath;
        int language;
        int category;
        String watchFilter;
        final String sourceKind;
        boolean fromBFFLive;
        boolean fromWatchMeta;
        boolean isHD;

        Candidate(String rawId, String name, String logoPath, int language, int category,
                String watchFilter, String sourceKind, boolean fromBFFLive, boolean fromWatchMeta,
                boolean isHD) {
            this.rawId = rawId;
            this.name = name == null ? "" : name;
            this.logoPath = logoPath == null ? "" : logoPath;
            this.language = language;
            this.category = category;
            this.watchFilter = watchFilter == null ? "" : watchFilter;
            this.sourceKind = sourceKind == null ? "" : sourceKind;
            this.fromBFFLive = fromBFFLive;
            this.fromWatchMeta = fromWatchMeta;
            this.isHD = isHD;
        }

        Candidate copy() {
            return new Candidate(rawId, name, logoPath, language, category, watchFilter,
                    sourceKind, fromBFFLive, fromWatchMeta, isHD);
        }
    }

    private static final class DiscoveredChannel {
        final String rawId;
        final String name;
        final String logoUrl;
        final int category;
        final int language;
        final boolean isHD;
        final boolean requiresSubscription;
        final String watchFilter;

        DiscoveredChannel(String rawId, String name, String logoUrl, int category, int language,
                boolean isHD, boolean requiresSubscription, String watchFilter) {
            this.rawId = rawId;
            this.name = name == null ? "" : name;
            this.logoUrl = logoUrl == null ? "" : logoUrl;
            this.category = category;
            this.language = language;
            this.isHD = isHD;
            this.requiresSubscription = requiresSubscription;
            this.watchFilter = watchFilter == null ? "" : watchFilter;
        }

        String id() {
            return "jh_" + rawId;
        }

        DiscoveredChannel withName(String next) {
            return new DiscoveredChannel(rawId, next, logoUrl, category, language, isHD,
                    requiresSubscription, watchFilter);
        }
    }

    static final class MediaEntry {
        final String contentUrl;
        final String licenseUrl;
        final String playbackTags;

        MediaEntry(String contentUrl, String licenseUrl, String playbackTags) {
            this.contentUrl = contentUrl == null ? "" : contentUrl;
            this.licenseUrl = licenseUrl == null ? "" : licenseUrl;
            this.playbackTags = playbackTags == null ? "" : playbackTags;
        }
    }

    static final class Probe {
        String title = "";
        String logoPath = "";
        String contentType = "";
        String streamType = "";
        String playbackUrl = "";
        String licenseUrl = "";
        int language;
        boolean isDrm;
        boolean hasPlayableLiveURL;
        IOException error;
    }

    private static final class CdnCookieEntry {
        final Map<String, String> cookies;
        final long updatedAt;

        CdnCookieEntry(Map<String, String> cookies, long updatedAt) {
            this.cookies = cookies;
            this.updatedAt = updatedAt;
        }
    }

    private final Endpoints endpoints;
    private final Object cacheLock = new Object();
    private final Object cdnLock = new Object();
    private List<DiscoveredChannel> cachedChannels = Collections.emptyList();
    private long channelsFetchedAt;
    private final Map<String, CdnCookieEntry> cdnCookies = new HashMap<>();

    JioHotstarClient() {
        this(Endpoints.production());
    }

    JioHotstarClient(Endpoints endpoints) {
        this.endpoints = endpoints;
    }

    // --- Metadata --------------------------------------------------------------------------------

    @Override
    public String type() {
        return IptvSource.JIOHOTSTAR;
    }

    @Override
    public String brand() {
        return "JioHotstar";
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
        return "JioHotstar's live news and linear TV channels in TV Home. Sign in with your JioHotstar"
                + " mobile number and the OTP it sends; live TV channels need a JioHotstar plan.";
    }

    // --- Signing in ------------------------------------------------------------------------------

    @Override
    public boolean signedIn(IptvSource source, OttSession session) {
        if (!isLoggedIn(session)) {
            return false;
        }
        String saved = session.get("loginId");
        if (saved.isEmpty()) {
            return false;
        }
        String user = source == null ? "" : source.username.trim();
        try {
            return saved.equals(normalizePhone(user));
        } catch (IOException e) {
            return false;
        }
    }

    @Override
    public void signOut(IptvSource source, OttSession session) {
        synchronized (session) {
            Map<String, String> state = new LinkedHashMap<>();
            state.put("userToken", null);
            state.put("userCookies", null);
            state.put("loginId", null);
            state.put("phone", null);
            state.put("guestToken", null);
            state.put("guestCookies", null);
            state.put("pendingPhone", null);
            state.put("pendingVerifyUrl", null);
            session.putAll(state);
            session.helpUrl = null;
        }
        invalidateCaches();
    }

    @Override
    public void sendOtp(IptvSource source, OttSession session) throws IOException {
        String phone = normalizePhone(source == null ? "" : source.username);
        synchronized (session) {
            session.helpUrl = null;
            initGuestSession(session);
            String sendPath = DEFAULT_SEND_OTP_PATH;
            try {
                Reply login = bff("GET", "/v2/pages/login", null, false, session);
                if (login.code == 200) {
                    String dynamic = extractBFFSendOTPURL(login.body);
                    if (!dynamic.isEmpty()) {
                        sendPath = dynamic;
                    }
                }
            } catch (IOException ignored) {
                // The default send button path still works.
            }
            Reply r = bff("POST", sendPath, sendOtpPayload(phone), false, session);
            if (r.code != 200) {
                throw new ApiException(r.code, apiError(r.code, r.body, "Could not send the JioHotstar OTP"));
            }
            String inline = extractWidgetInlineError(r.body);
            if (!inline.isEmpty()) {
                throw new ApiException(r.code, usable(inline) ? "JioHotstar couldn't send the OTP: " + inline
                        : "Could not send the JioHotstar OTP");
            }
            String verifyPath = extractBFFVerifyOTPURL(r.body);
            if (verifyPath.isEmpty()) {
                verifyPath = DEFAULT_VERIFY_OTP_PATH;
            }
            Map<String, String> state = new LinkedHashMap<>();
            state.put("pendingPhone", phone);
            state.put("pendingVerifyUrl", verifyPath);
            session.putAll(state);
        }
    }

    @Override
    public void signIn(IptvSource source, OttSession session, String secret) throws IOException {
        String phone = normalizePhone(source == null ? "" : source.username);
        String otp = secret == null ? "" : secret.trim();
        if (otp.isEmpty()) {
            throw new IOException("Enter the OTP JioHotstar sent");
        }
        synchronized (session) {
            session.helpUrl = null;
            String verifyPath = DEFAULT_VERIFY_OTP_PATH;
            if (phone.equals(session.get("pendingPhone")) && !session.get("pendingVerifyUrl").isEmpty()) {
                verifyPath = session.get("pendingVerifyUrl");
            }
            if (session.get("guestToken").isEmpty()) {
                ensureGuestSession(session);
            }
            Reply r = bff("POST", verifyPath, verifyPayload(phone, otp), false, session);
            if (r.code != 200) {
                throw new ApiException(r.code, apiError(r.code, r.body,
                        "JioHotstar refused the sign-in; check the OTP and try again"));
            }
            String inline = extractWidgetInlineError(r.body);
            if (!inline.isEmpty()) {
                throw new ApiException(401, usable(inline) ? "JioHotstar refused the sign-in: " + inline
                        : "JioHotstar refused the sign-in; check the OTP and try again");
            }
            String template = extractWidgetTemplate(r.body);
            String latest = r.token();
            if ("DeviceRestrictionContainerWidget".equals(template)
                    || "DeviceManagerWidget".equals(template)) {
                throw new ApiException(409, "JioHotstar device limit reached. Sign out an old device in the"
                        + " JioHotstar app or website, then request a new OTP.");
            }
            if (latest.isEmpty() || isGuestToken(latest)
                    || (!template.isEmpty() && !"LoginSuccessWidget".equals(template))) {
                String msg = extractBFFErrorMessage(401, r.body);
                if (!usable(msg) || msg.startsWith("jiohotstar request failed")) {
                    msg = "JioHotstar refused the sign-in; check the OTP and try again";
                }
                throw new ApiException(401, msg);
            }
            finishLogin(session, phone, latest);
        }
    }

    private void finishLogin(OttSession session, String cleanPhone, String userToken) throws IOException {
        String token = userToken == null ? "" : userToken.trim();
        if (token.isEmpty() || isGuestToken(token)) {
            throw new ApiException(401, "JioHotstar login completed without an authenticated user token");
        }
        String resolvedPhone = cleanPhone;
        JSONObject sub = parseSubClaims(token);
        if (sub != null) {
            String p = str(sub, "phone").trim();
            if (!p.isEmpty()) {
                try {
                    resolvedPhone = normalizePhone(p);
                } catch (IOException ignored) {
                    // Keep the number the user typed.
                }
            }
        }
        Map<String, String> cookies = cookieState(session.get("guestCookies"));
        Map<String, String> state = new LinkedHashMap<>();
        state.put("userToken", token);
        state.put("loginId", resolvedPhone);
        state.put("phone", resolvedPhone);
        state.put("userCookies", encodeCookieMap(cookies));
        state.put("guestToken", null);
        state.put("guestCookies", null);
        state.put("pendingPhone", null);
        state.put("pendingVerifyUrl", null);
        session.putAll(state);
        invalidateCaches();
    }

    /** Strips separators and 91 or a leading zero, then requires a 10-digit number starting 6-9. */
    static String normalizePhone(String raw) throws IOException {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) {
            throw new IOException("Enter your JioHotstar mobile number");
        }
        StringBuilder digits = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch >= '0' && ch <= '9') {
                digits.append(ch);
            } else if (ch == '+' || ch == '-' || ch == ' ' || ch == '(' || ch == ')') {
                // Allowed separators.
            } else {
                throw new IOException("Enter a 10-digit JioHotstar mobile number");
            }
        }
        String d = digits.toString();
        if (d.length() == 12 && d.startsWith("91")) {
            d = d.substring(2);
        } else if (d.length() == 11 && d.startsWith("0")) {
            d = d.substring(1);
        }
        if (d.length() != 10 || d.charAt(0) < '6' || d.charAt(0) > '9') {
            throw new IOException("Enter a 10-digit JioHotstar mobile number");
        }
        return d;
    }

    // --- Session state and token renewal ---------------------------------------------------------

    private static boolean isLoggedIn(OttSession session) {
        String token = session.get("userToken").trim();
        if (token.isEmpty() || isGuestToken(token)) {
            return false;
        }
        long exp = jwtExpirySeconds(token);
        return exp <= 0 || System.currentTimeMillis() < exp * 1000L;
    }

    private static boolean isGuestToken(String token) {
        if (token == null || token.trim().isEmpty()) {
            return true;
        }
        JSONObject sub = parseSubClaims(token.trim());
        if (sub == null) {
            return false;
        }
        return "guest".equalsIgnoreCase(str(sub, "type").trim());
    }

    private static JSONObject parseSubClaims(String token) {
        JSONObject claims = parseJWTClaims(token);
        if (claims == null) {
            return null;
        }
        Object raw = claims.opt("sub");
        if (raw == null || raw == JSONObject.NULL) {
            return null;
        }
        if (raw instanceof JSONObject) {
            return (JSONObject) raw;
        }
        if (raw instanceof String) {
            try {
                Object v = new JSONTokener((String) raw).nextValue();
                return v instanceof JSONObject ? (JSONObject) v : null;
            } catch (JSONException e) {
                return null;
            }
        }
        return null;
    }

    private static JSONObject parseJWTClaims(String token) {
        try {
            String[] parts = token.split("\\.");
            if (parts.length < 2) {
                return null;
            }
            byte[] raw = Base64.getUrlDecoder().decode(pad(parts[1]));
            Object v = new JSONTokener(new String(raw, StandardCharsets.UTF_8).trim()).nextValue();
            return v instanceof JSONObject ? (JSONObject) v : null;
        } catch (RuntimeException | JSONException e) {
            return null;
        }
    }

    private static long jwtExpirySeconds(String token) {
        JSONObject claims = parseJWTClaims(token);
        if (claims == null) {
            return 0;
        }
        Object exp = claims.opt("exp");
        try {
            if (exp instanceof Number) {
                return ((Number) exp).longValue();
            }
            if (exp != null && exp != JSONObject.NULL) {
                return Long.parseLong(exp.toString().trim());
            }
        } catch (NumberFormatException ignored) {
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

    private static String deviceId(OttSession session) {
        synchronized (session) {
            String id = session.get("deviceId");
            if (id.isEmpty()) {
                id = UUID.randomUUID().toString();
                session.put("deviceId", id);
            }
            return id;
        }
    }

    private static Map<String, String> cookieState(String raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw == null || raw.trim().isEmpty()) {
            return out;
        }
        try {
            JSONObject o = new JSONObject(raw);
            for (java.util.Iterator<String> it = o.keys(); it.hasNext(); ) {
                String k = it.next();
                String v = IptvChannel.str(o, k);
                if (!k.trim().isEmpty() && !v.isEmpty()) {
                    out.put(k.trim(), v);
                }
            }
        } catch (JSONException ignored) {
            // Treat a damaged cookie store as empty.
        }
        return out;
    }

    private static String encodeCookieMap(Map<String, String> cookies) {
        if (cookies == null || cookies.isEmpty()) {
            return "";
        }
        try {
            JSONObject o = new JSONObject();
            for (Map.Entry<String, String> e : cookies.entrySet()) {
                if (e.getKey() != null && !e.getKey().trim().isEmpty()
                        && e.getValue() != null && !e.getValue().isEmpty()) {
                    o.put(e.getKey().trim(), e.getValue());
                }
            }
            return o.length() == 0 ? "" : o.toString();
        } catch (JSONException e) {
            return "";
        }
    }

    private void ensureFreshSession(OttSession session) throws IOException {
        synchronized (session) {
            String token = session.get("userToken");
            if (token.isEmpty()) {
                throw new ApiException(401, "Sign in to JioHotstar in Settings > TV providers");
            }
            long exp = jwtExpirySeconds(token);
            if (exp > 0 && exp * 1000L - System.currentTimeMillis() > TOKEN_REFRESH_WINDOW_MS) {
                return;
            }
            String device = deviceId(session);
            Reply r = bff("POST", "/v2/start", freshstartBody(device, 2), true, session);
            if (r.code != 200) {
                throw new ApiException(r.code, apiError(r.code, r.body, "Could not renew the JioHotstar sign-in"));
            }
        }
    }

    private void ensureFreshQuiet(OttSession session) {
        if (!isLoggedIn(session)) {
            return;
        }
        try {
            ensureFreshSession(session);
        } catch (IOException ignored) {
            // The existing token may still work; playback retries once after a fresh session.
        }
    }

    private void invalidateCaches() {
        synchronized (cacheLock) {
            cachedChannels = Collections.emptyList();
            channelsFetchedAt = 0;
        }
        synchronized (cdnLock) {
            cdnCookies.clear();
        }
    }

    void invalidateCachesForTest() {
        invalidateCaches();
    }

    // --- Guest and BFF sessions ------------------------------------------------------------------

    private void initGuestSession(OttSession session) throws IOException {
        synchronized (session) {
            String device = deviceId(session);
            Map<String, String> cookies = new LinkedHashMap<>();
            if (endpoints.homePage != null && !endpoints.homePage.trim().isEmpty()) {
                Map<String, String> homeHeaders = new LinkedHashMap<>();
                homeHeaders.put("User-Agent", UA);
                homeHeaders.put("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
                homeHeaders.put("Accept-Encoding", "gzip");
                Reply home = call("GET", endpoints.homePage, null, homeHeaders, null);
                mergeCookies(cookies, home.cookies);
            }
            Reply r = call("POST", bffUrl("/v2/freshstart"), freshstartBody(device, 1),
                    bffHeaders(device, ""), cookies);
            mergeCookies(cookies, r.cookies);
            if (r.code != 200) {
                throw new ApiException(r.code, apiError(r.code, r.body, "Could not start a JioHotstar session"));
            }
            String token = r.token();
            if (token.isEmpty()) {
                throw new IOException("JioHotstar didn't start a guest session");
            }
            Map<String, String> state = new LinkedHashMap<>();
            state.put("guestToken", token);
            state.put("guestCookies", encodeCookieMap(cookies));
            session.putAll(state);
        }
    }

    private void ensureGuestSession(OttSession session) throws IOException {
        synchronized (session) {
            if (!session.get("guestToken").isEmpty()) {
                return;
            }
            initGuestSession(session);
        }
    }

    private Reply bff(String method, String path, String body, boolean useUser, OttSession session)
            throws IOException {
        String device = deviceId(session);
        String token;
        Map<String, String> cookies;
        if (useUser) {
            token = session.get("userToken");
            if (token.isEmpty()) {
                throw new ApiException(401, "Sign in to JioHotstar in Settings > TV providers");
            }
            cookies = cookieState(session.get("userCookies"));
        } else {
            ensureGuestSession(session);
            token = session.get("guestToken");
            cookies = cookieState(session.get("guestCookies"));
        }
        Reply r = call(method, bffUrl(path), body, bffHeaders(device, token), cookies);
        String fresh = r.token();
        Map<String, String> nextCookies = new LinkedHashMap<>(cookies);
        mergeCookies(nextCookies, r.cookies);
        Map<String, String> state = new LinkedHashMap<>();
        if (useUser) {
            String nextToken = token;
            if (!fresh.isEmpty() && !isGuestToken(fresh)) {
                nextToken = fresh;
            }
            if (!nextToken.equals(token)) {
                state.put("userToken", nextToken);
            }
            if (!nextCookies.equals(cookies)) {
                state.put("userCookies", encodeCookieMap(nextCookies));
            }
        } else {
            if (!nextCookies.equals(cookies)) {
                state.put("guestCookies", encodeCookieMap(nextCookies));
            }
            if (!fresh.isEmpty() && isGuestToken(fresh) && !fresh.equals(token)) {
                state.put("guestToken", fresh);
            }
        }
        if (!state.isEmpty()) {
            session.putAll(state);
        }
        return r;
    }

    private String bffUrl(String path) {
        String p = path == null ? "" : path.trim();
        if (p.startsWith("http://") || p.startsWith("https://")) {
            return p;
        }
        String base = endpoints.bffBase == null ? "" : endpoints.bffBase.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        if (!p.startsWith("/")) {
            p = "/" + p;
        }
        return base + p;
    }

    private static Map<String, String> bffHeaders(String deviceId, String userToken) {
        String requestId = UUID.randomUUID().toString();
        Map<String, String> h = new LinkedHashMap<>();
        h.put("User-Agent", UA);
        h.put("Accept", "*/*");
        h.put("Accept-Encoding", "gzip");
        h.put("Content-Type", "application/json");
        h.put("Origin", ORIGIN);
        h.put("Referer", REFERER);
        h.put("X-HS-Platform", "web");
        h.put("X-Country-Code", "in");
        h.put("accept-language", "eng");
        h.put("X-HS-Accept-language", "eng");
        h.put("X-Request-Id", requestId);
        h.put("x-hs-request-id", requestId);
        h.put("x-hs-device-id", deviceId);
        h.put("X-HS-Client-Targeting", "ad_id:" + deviceId + ";user_lat:false;");
        h.put("x-hs-is-retry", "false");
        h.put("x-hs-app", APP_VERSION_CODE);
        h.put("X-HS-Client", CLIENT_HEADER);
        if (userToken != null && !userToken.isEmpty()) {
            h.put("x-hs-usertoken", userToken);
        }
        return h;
    }

    private static String freshstartBody(String deviceId, int launchCount) throws IOException {
        try {
            JSONObject meta = new JSONObject();
            meta.put("network_operator", "");
            meta.put("os_name", "Windows");
            meta.put("os_version", "134.0.0.0");
            JSONObject id = new JSONObject();
            id.put("id", deviceId);
            id.put("type", 3);
            JSONObject device = new JSONObject();
            device.put("device_ids", new JSONArray().put(id));
            device.put("device_meta", meta);
            JSONObject body = new JSONObject();
            body.put("deeplink_url", "");
            body.put("mode", 0);
            body.put("is_upgrade_shown", false);
            body.put("app_launch_count", launchCount);
            body.put("device_info", device);
            return body.toString();
        } catch (JSONException e) {
            throw new IOException("Could not prepare the JioHotstar request");
        }
    }

    private static String sendOtpPayload(String phone) throws IOException {
        try {
            JSONObject inner = new JSONObject();
            inner.put("@type", "type.googleapis.com/feature.login.InitiatePhoneLoginRequest");
            inner.put("phone_number", phone);
            inner.put("initiate_by", 0);
            inner.put("recaptcha_token", "");
            return new JSONObject().put("body", inner).toString();
        } catch (JSONException e) {
            throw new IOException("Could not prepare the JioHotstar request");
        }
    }

    private static String verifyPayload(String phone, String otp) throws IOException {
        try {
            JSONObject inner = new JSONObject();
            inner.put("@type", "type.googleapis.com/feature.login.VerifyPhoneLoginRequest");
            inner.put("verification_code", otp);
            inner.put("phone_number", phone);
            return new JSONObject().put("body", inner).toString();
        } catch (JSONException e) {
            throw new IOException("Could not prepare the JioHotstar request");
        }
    }

    // --- HTTP ------------------------------------------------------------------------------------

    private static Reply call(String method, String url, String body, Map<String, String> headers,
            Map<String, String> cookies) throws IOException {
        URL current = new URL(url);
        String sendMethod = method;
        byte[] sendBody = body == null ? null : body.getBytes(StandardCharsets.UTF_8);
        Map<String, String> sendHeaders = new LinkedHashMap<>(
                headers == null ? Collections.emptyMap() : headers);
        Map<String, String> sendCookies = new LinkedHashMap<>(
                cookies == null ? Collections.emptyMap() : cookies);
        Map<String, String> collected = new LinkedHashMap<>();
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
                String cookieHeader = formatCookies(sendCookies);
                if (!cookieHeader.isEmpty()) {
                    c.setRequestProperty("Cookie", cookieHeader);
                }
                if (sendBody != null && !sendMethod.equals("GET") && !sendMethod.equals("HEAD")) {
                    c.setDoOutput(true);
                    try (OutputStream out = c.getOutputStream()) {
                        out.write(sendBody);
                    }
                }
                int code = c.getResponseCode();
                Map<String, String> hopCookies = new LinkedHashMap<>();
                collectCookies(c, hopCookies);
                mergeCookies(collected, hopCookies);
                String updated = trim(c.getHeaderField("x-hs-updatedusertoken"));
                String user = trim(c.getHeaderField("x-hs-usertoken"));
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String location = trim(c.getHeaderField("Location"));
                    if (!location.isEmpty() && hop < 5) {
                        URL next = new URL(current, location);
                        boolean sameHost = next.getHost().equalsIgnoreCase(current.getHost());
                        if (!sameHost) {
                            sendHeaders = withoutCredentials(sendHeaders);
                        }
                        Map<String, String> nextCookies = new LinkedHashMap<>();
                        if (sameHost) {
                            nextCookies.putAll(sendCookies);
                        }
                        mergeCookies(nextCookies, hopCookies);
                        sendCookies = nextCookies;
                        if (code == 303 || (code == 302 && !sendMethod.equals("GET")
                                && !sendMethod.equals("HEAD"))) {
                            sendMethod = "GET";
                            sendBody = null;
                        }
                        current = next;
                        continue;
                    }
                }
                String text = "";
                if (!sendMethod.equals("HEAD") && code != 204 && code != 205) {
                    InputStream raw = code >= 400 ? c.getErrorStream() : c.getInputStream();
                    if (raw != null) {
                        try (InputStream in = IptvHttp.unpack(raw)) {
                            text = IptvHttp.readAll(IptvHttp.decode(in), MAX_CHARS);
                        }
                    }
                }
                return new Reply(code, text, updated, user, collected, current.toString());
            } finally {
                c.disconnect();
            }
        }
        throw new IOException("Too many redirects from JioHotstar");
    }

    private static Map<String, String> withoutCredentials(Map<String, String> headers) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> h : headers.entrySet()) {
            String k = h.getKey().toLowerCase(Locale.ROOT);
            if (k.equals("authorization") || k.equals("cookie") || k.equals("x-hs-usertoken")
                    || k.equals("x-hs-device-id") || k.equals("x-hs-client-targeting")) {
                continue;
            }
            out.put(h.getKey(), h.getValue());
        }
        return out;
    }

    private static void collectCookies(HttpURLConnection c, Map<String, String> into) {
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
                parseSetCookie(values.get(i), into);
            }
        }
    }

    private static void parseSetCookie(String value, Map<String, String> into) {
        if (value == null) {
            return;
        }
        String pair = value;
        int semi = pair.indexOf(';');
        if (semi >= 0) {
            pair = pair.substring(0, semi);
        }
        int eq = pair.indexOf('=');
        if (eq <= 0) {
            return;
        }
        String name = pair.substring(0, eq).trim();
        String val = pair.substring(eq + 1).trim();
        if (!name.isEmpty() && !val.isEmpty()) {
            into.put(name, val);
        }
    }

    private static void mergeCookies(Map<String, String> dst, Map<String, String> src) {
        if (src == null) {
            return;
        }
        for (Map.Entry<String, String> e : src.entrySet()) {
            if (e.getKey() != null && !e.getKey().trim().isEmpty()
                    && e.getValue() != null && !e.getValue().isEmpty()) {
                dst.put(e.getKey().trim(), e.getValue());
            }
        }
    }

    private static String formatCookies(Map<String, String> cookies) {
        if (cookies == null || cookies.isEmpty()) {
            return "";
        }
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, String> e : cookies.entrySet()) {
            if (e.getKey() == null || e.getKey().trim().isEmpty()
                    || e.getValue() == null || e.getValue().isEmpty()) {
                continue;
            }
            if (b.length() > 0) {
                b.append("; ");
            }
            b.append(e.getKey().trim()).append('=').append(e.getValue());
        }
        return b.toString();
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    // --- Channels --------------------------------------------------------------------------------

    @Override
    public List<IptvChannel> channels(IptvSource source, OttSession session) throws IOException {
        ensureFreshQuiet(session);
        List<DiscoveredChannel> all = discoveredChannels(session);
        List<String> wanted = selectedLanguages(source);
        String sourceId = source == null ? IptvSource.JIOHOTSTAR : source.id;
        List<IptvChannel> out = new ArrayList<>();
        for (DiscoveredChannel ch : all) {
            String langName = displayLanguage(ch.language);
            String filterLang = langName.isEmpty() ? "other" : langName.toLowerCase(Locale.ROOT);
            if (wanted != null && !wanted.contains(filterLang)) {
                continue;
            }
            String group = langName;
            if (group.isEmpty()) {
                String cat = CATEGORY_NAMES.get(ch.category);
                group = cat == null ? "" : cat;
            }
            if (group.isEmpty()) {
                group = "Live TV";
            }
            Map<String, String> props = new LinkedHashMap<>();
            if (!ch.watchFilter.isEmpty()) {
                props.put(PROP_WATCH_FILTER, ch.watchFilter);
            }
            out.add(new IptvChannel(sourceId, ch.id(), String.valueOf(out.size() + 1), ch.name, group,
                    ch.logoUrl.isEmpty() ? null : ch.logoUrl, "", null,
                    props.isEmpty() ? null : props, ch.rawId, false));
        }
        return out;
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

    private List<DiscoveredChannel> discoveredChannels(OttSession session) throws IOException {
        long now = System.currentTimeMillis();
        synchronized (cacheLock) {
            if (!cachedChannels.isEmpty() && now - channelsFetchedAt < CHANNELS_TTL_MS) {
                return new ArrayList<>(cachedChannels);
            }
        }
        List<DiscoveredChannel> fresh = discover(session);
        synchronized (cacheLock) {
            cachedChannels = fresh;
            channelsFetchedAt = System.currentTimeMillis();
            return new ArrayList<>(fresh);
        }
    }

    private List<DiscoveredChannel> discover(OttSession session) throws IOException {
        Map<String, Candidate> candidates = new LinkedHashMap<>();
        IOException sitemapError = null;
        try {
            for (Candidate item : fetchSitemapCandidates()) {
                upsert(candidates, item);
            }
        } catch (IOException e) {
            sitemapError = e;
        }
        boolean useUser = isLoggedIn(session);
        try {
            Reply r = bff("GET", "/v2/pages/live_news", null, useUser, session);
            if (r.code == 200) {
                for (Candidate item : extractBFFPageCandidates(r.body, false, 12)) {
                    upsert(candidates, item);
                }
            }
        } catch (IOException ignored) {
            // The news sitemap and known linear channels still give a usable list.
        }
        if (candidates.isEmpty() && sitemapError != null) {
            throw sitemapError;
        }
        for (String rawId : KNOWN_LINEAR_IDS) {
            ChannelMeta meta = knownLinear(rawId);
            if (meta != null) {
                upsert(candidates, new Candidate(rawId, meta.title, meta.logoPath, meta.language,
                        meta.category, "content_type=live_tv", "live_tv", false, true, false));
            }
        }
        if (useUser) {
            for (Candidate candidate : new ArrayList<>(candidates.values())) {
                if (!"live_tv".equals(candidate.sourceKind)) {
                    continue;
                }
                if (!candidate.logoPath.isEmpty() && candidate.language != 0) {
                    continue;
                }
                try {
                    String filter = candidate.watchFilter.isEmpty() ? "content_type=clip"
                            : candidate.watchFilter;
                    String body = fetchWatchPageWithDRM(session, candidate.rawId, filter, true);
                    Probe probe = parseWatchPageResultWithDRM(body, true);
                    if (!probe.title.isEmpty()) {
                        candidate.name = probe.title;
                        candidate.fromWatchMeta = true;
                    }
                    if (!probe.logoPath.isEmpty()) {
                        candidate.logoPath = probe.logoPath;
                    }
                    if (probe.language != 0) {
                        candidate.language = probe.language;
                    }
                    if (!probe.contentType.isEmpty() && candidate.watchFilter.isEmpty()) {
                        candidate.watchFilter = "content_type=" + probe.contentType;
                    }
                } catch (IOException ignored) {
                    // Keep the fallback metadata when the watch probe cannot answer.
                }
            }
        }
        return finalizeCandidates(candidates);
    }

    private static void upsert(Map<String, Candidate> candidates, Candidate item) {
        if (item == null || item.rawId == null || item.rawId.trim().isEmpty()) {
            return;
        }
        Candidate existing = candidates.get(item.rawId);
        if (existing == null) {
            candidates.put(item.rawId, item.copy());
            return;
        }
        if (item.fromBFFLive) {
            existing.fromBFFLive = true;
        }
        if (!item.logoPath.isEmpty() && existing.logoPath.isEmpty()) {
            existing.logoPath = item.logoPath;
        }
        if (!item.name.isEmpty() && (existing.name.isEmpty()
                || (item.fromBFFLive && !item.name.contains("-")))) {
            existing.name = item.name;
        }
        if (item.language != 0 && existing.language == 0) {
            existing.language = item.language;
        }
        if (item.category != 0 && (existing.category == 0 || item.category != 5)) {
            existing.category = item.category;
        }
        if (!item.watchFilter.isEmpty()) {
            existing.watchFilter = item.watchFilter;
        }
        if (item.isHD) {
            existing.isHD = true;
        }
    }

    private List<Candidate> fetchSitemapCandidates() throws IOException {
        if (endpoints.sitemapNews == null || endpoints.sitemapNews.trim().isEmpty()) {
            return Collections.emptyList();
        }
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Accept", "application/xml,text/xml,*/*");
        headers.put("Accept-Encoding", "gzip");
        Reply r = call("GET", endpoints.sitemapNews.trim(), null, headers, null);
        if (r.code != 200) {
            throw new IOException("JioHotstar sitemap returned HTTP " + r.code);
        }
        List<Candidate> out = new ArrayList<>();
        Matcher matcher = SITEMAP_LOC.matcher(r.body);
        while (matcher.find()) {
            String loc = unescapeXml(matcher.group(1).trim());
            String[] parsed = parseWatchURLSlugAndID(loc);
            String rawId = parsed[0];
            String slug = parsed[1];
            if (rawId.isEmpty()) {
                continue;
            }
            String title = humanizeSlug(slug);
            out.add(new Candidate(rawId, title, "", inferLanguageFromText(title),
                    inferCategoryFromText(title, "news_live"), "content_type=clip", "news_live",
                    false, false, false));
        }
        return out;
    }

    private static String[] parseWatchURLSlugAndID(String rawUrl) {
        String s = rawUrl == null ? "" : rawUrl.trim();
        if (s.isEmpty()) {
            return new String[]{"", ""};
        }
        String path = null;
        try {
            path = new URL(s).getPath();
        } catch (IOException ignored) {
            // Fall back to treating the string as a path.
        }
        if (path == null || path.isEmpty()) {
            int scheme = s.indexOf("://");
            if (scheme >= 0) {
                int slash = s.indexOf('/', scheme + 3);
                path = slash >= 0 ? s.substring(slash) : "";
            } else {
                path = s;
            }
            int q = path.indexOf('?');
            if (q >= 0) {
                path = path.substring(0, q);
            }
            int hash = path.indexOf('#');
            if (hash >= 0) {
                path = path.substring(0, hash);
            }
        }
        while (path.startsWith("/")) {
            path = path.substring(1);
        }
        while (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        String[] parts = path.split("/");
        for (int i = 0; i < parts.length; i++) {
            String segment = parts[i];
            if (segment.length() >= 6 && isAllDigits(segment)) {
                String slug = i > 0 ? parts[i - 1] : "";
                return new String[]{segment, slug};
            }
        }
        return new String[]{"", ""};
    }

    private static boolean isAllDigits(String s) {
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

    private static List<Candidate> extractBFFPageCandidates(String body, boolean onlyWithLiveBadge,
            int defaultCat) {
        List<Candidate> out = new ArrayList<>();
        JSONObject parsed = json(body);
        if (parsed == null) {
            return out;
        }
        walkBFF(parsed, out, onlyWithLiveBadge, defaultCat);
        return out;
    }

    private static void walkBFF(Object node, List<Candidate> out, boolean onlyWithLiveBadge,
            int defaultCat) {
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            Candidate candidate = parseBFFCardNode(obj, onlyWithLiveBadge, defaultCat);
            if (candidate != null) {
                out.add(candidate);
                return;
            }
            for (Iterator<String> it = obj.keys(); it.hasNext(); ) {
                walkBFF(obj.opt(it.next()), out, onlyWithLiveBadge, defaultCat);
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                walkBFF(arr.opt(i), out, onlyWithLiveBadge, defaultCat);
            }
        }
    }

    private static Candidate parseBFFCardNode(JSONObject node, boolean onlyWithLiveBadge,
            int defaultCat) {
        JSONObject actions = node.optJSONObject("actions");
        if (actions == null) {
            return null;
        }
        String pageURL = extractWatchPageURL(actions);
        if (pageURL.isEmpty()) {
            return null;
        }
        String[] parsed = parseBFFWatchURL(pageURL);
        String contentId = parsed[0];
        String filter = parsed[1];
        if (contentId.isEmpty()) {
            Object cid = node.opt("content_id");
            if (cid instanceof String) {
                contentId = ((String) cid).trim();
            }
        }
        if (contentId.isEmpty()) {
            return null;
        }
        if (onlyWithLiveBadge && !nodeHasLiveBadge(node)) {
            return null;
        }
        String title = extractCardTitle(node);
        String logoPath = extractCardImage(node);
        int language = extractCardLanguage(node);
        int category = defaultCat != 0 ? defaultCat : inferCategoryFromText(title, "bff_live");
        return new Candidate(contentId, title, logoPath, language, category, filter, "bff_live",
                true, false, false);
    }

    private static String extractWatchPageURL(JSONObject actions) {
        JSONArray clicks = actions.optJSONArray("on_click");
        if (clicks == null) {
            return "";
        }
        for (int i = 0; i < clicks.length(); i++) {
            JSONObject click = clicks.optJSONObject(i);
            JSONObject nav = click == null ? null : click.optJSONObject("page_navigation");
            String page = str(nav, "page_url");
            if (page.contains("/watch")) {
                return page;
            }
        }
        return "";
    }

    private static String[] parseBFFWatchURL(String pageURL) {
        String contentId = "";
        String filter = "";
        int q = pageURL.indexOf('?');
        if (q >= 0) {
            String query = pageURL.substring(q + 1);
            int hash = query.indexOf('#');
            if (hash >= 0) {
                query = query.substring(0, hash);
            }
            for (String part : query.split("&")) {
                int eq = part.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String key = decodeQuery(part.substring(0, eq));
                String value = decodeQuery(part.substring(eq + 1));
                if ("content_id".equals(key)) {
                    contentId = value.trim();
                } else if ("filters".equals(key)) {
                    filter = value.trim();
                }
            }
        }
        return new String[]{contentId, filter};
    }

    private static String decodeQuery(String value) {
        try {
            return URLDecoder.decode(value, "UTF-8");
        } catch (Exception e) {
            return value;
        }
    }

    private static boolean nodeHasLiveBadge(JSONObject node) {
        Object lb = node.opt("live_badge");
        if (node.has("live_badge") && lb != null && lb != JSONObject.NULL) {
            return true;
        }
        for (String key : new String[]{"spotlight_info", "badge"}) {
            JSONObject badge = node.optJSONObject(key);
            if (badge == null) {
                continue;
            }
            if ("LIVE".equalsIgnoreCase(str(badge, "badge_type").trim())
                    || "LIVE".equalsIgnoreCase(str(badge, "badge_text").trim())) {
                return true;
            }
        }
        JSONObject live = node.optJSONObject("live_info");
        return live != null && "LIVE".equalsIgnoreCase(str(live, "status").trim());
    }

    private static String extractCardTitle(JSONObject node) {
        JSONObject footer = node.optJSONObject("footer");
        String title = str(footer, "title").trim();
        if (!title.isEmpty()) {
            return title;
        }
        JSONObject poster = node.optJSONObject("expanded_content_poster");
        JSONObject info = poster == null ? null : poster.optJSONObject("content_info");
        title = str(info, "title").trim();
        if (!title.isEmpty()) {
            return title;
        }
        JSONObject image = node.optJSONObject("image");
        title = str(image, "alt").trim();
        if (!title.isEmpty()) {
            return title;
        }
        return str(node, "title").trim();
    }

    private static String extractCardImage(JSONObject node) {
        JSONObject image = node.optJSONObject("image");
        String src = str(image, "src").trim();
        if (!src.isEmpty()) {
            return src;
        }
        JSONObject poster = node.optJSONObject("expanded_content_poster");
        JSONObject pImage = poster == null ? null : poster.optJSONObject("image");
        return str(pImage, "src").trim();
    }

    private static int extractCardLanguage(JSONObject node) {
        JSONObject poster = node.optJSONObject("expanded_content_poster");
        JSONObject info = poster == null ? null : poster.optJSONObject("content_info");
        JSONArray langs = info == null ? null : info.optJSONArray("languages");
        for (int i = 0; langs != null && i < langs.length(); i++) {
            JSONObject item = langs.optJSONObject(i);
            int id = mapLanguageNameToID(str(item, "value"));
            if (id != 0) {
                return id;
            }
        }
        return 0;
    }

    private List<DiscoveredChannel> finalizeCandidates(Map<String, Candidate> candidates) {
        List<Candidate> rawList = new ArrayList<>(candidates.values());
        rawList.sort((a, b) -> {
            int p = sourcePriority(a.sourceKind) - sourcePriority(b.sourceKind);
            if (p != 0) {
                return p;
            }
            return a.rawId.compareTo(b.rawId);
        });
        Map<String, Set<Integer>> titleLangSet = new HashMap<>();
        List<DiscoveredChannel> resolved = new ArrayList<>();
        for (Candidate cand : rawList) {
            ChannelMeta fb = knownFallback(cand.rawId);
            String title = cleanChannelTitle(cand.name);
            if ((title.isEmpty() || (!cand.fromBFFLive && !cand.fromWatchMeta))
                    && fb != null && !fb.title.isEmpty()) {
                title = fb.title;
            }
            if (title.isEmpty()) {
                title = cand.rawId;
            }
            int lang = cand.language;
            if (lang == 0 && fb != null) {
                lang = fb.language;
            }
            if (lang == 0) {
                lang = inferLanguageFromText(title);
            }
            int cat = cand.category;
            if (fb != null && fb.category != 0) {
                cat = fb.category;
            }
            if (cat == 0) {
                cat = inferCategoryFromText(title, cand.sourceKind);
            }
            String logoPath = cand.logoPath;
            if (logoPath.isEmpty() && fb != null) {
                logoPath = fb.logoPath;
            }
            String logoUrl = buildImageUrl(logoPath);
            String watchFilter = cand.watchFilter;
            if (watchFilter.isEmpty()) {
                watchFilter = "content_type=clip";
            }
            boolean requiresSub = cat != 12 && cat != 16;
            String normTitle = normalizeDedupeTitle(title);
            titleLangSet.computeIfAbsent(normTitle, k -> new HashSet<>()).add(lang);
            boolean isHD = cand.isHD || title.toUpperCase(Locale.ROOT).contains("HD");
            resolved.add(new DiscoveredChannel(cand.rawId, title, logoUrl, cat, lang, isHD,
                    requiresSub, watchFilter));
        }
        List<DiscoveredChannel> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (DiscoveredChannel ch : resolved) {
            String normTitle = normalizeDedupeTitle(ch.name);
            String dedupeKey = normTitle + "|" + ch.language;
            if (!seen.add(dedupeKey)) {
                continue;
            }
            String name = ch.name;
            Set<Integer> langs = titleLangSet.get(normTitle);
            if (langs != null && langs.size() > 1 && ch.language != 0) {
                String langName = displayLanguage(ch.language);
                if (!langName.isEmpty()) {
                    name = ch.name + " (" + langName + ")";
                }
            }
            if (!name.equals(ch.name)) {
                ch = ch.withName(name);
            }
            out.add(ch);
        }
        return out;
    }

    private static int sourcePriority(String kind) {
        if ("bff_live".equals(kind) || "sport_live".equals(kind)) {
            return 0;
        }
        if ("live_tv".equals(kind)) {
            return 1;
        }
        if ("show_live".equals(kind)) {
            return 2;
        }
        if ("news_live".equals(kind)) {
            return 3;
        }
        return 4;
    }

    private String buildImageUrl(String src) {
        String trimmed = src == null ? "" : src.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            return trimmed;
        }
        String base = endpoints.imageBase == null ? "" : endpoints.imageBase.trim();
        if (base.isEmpty()) {
            base = "https://img10.hotstar.com/image/upload/f_auto/";
        }
        if (!base.endsWith("/")) {
            base = base + "/";
        }
        while (trimmed.startsWith("/")) {
            trimmed = trimmed.substring(1);
        }
        return base + trimmed;
    }

    private static String cleanChannelTitle(String raw) {
        String t = raw == null ? "" : raw.trim();
        if (t.isEmpty()) {
            return "";
        }
        if (t.endsWith("[Deferred]")) {
            t = t.substring(0, t.length() - "[Deferred]".length()).trim();
        }
        if (t.endsWith("(Deferred)")) {
            t = t.substring(0, t.length() - "(Deferred)".length()).trim();
        }
        return t;
    }

    private static String normalizeDedupeTitle(String raw) {
        String lower = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        StringBuilder b = new StringBuilder();
        boolean lastSpace = true;
        for (int i = 0; i < lower.length(); i++) {
            char ch = lower.charAt(i);
            if ((ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9')) {
                b.append(ch);
                lastSpace = false;
            } else if (!lastSpace) {
                b.append(' ');
                lastSpace = true;
            }
        }
        return b.toString().trim();
    }

    static String humanizeSlug(String slug) {
        String s = slug == null ? "" : slug.trim();
        if (s.isEmpty()) {
            return "";
        }
        String lower = s.toLowerCase(Locale.ROOT);
        if (lower.endsWith("-deferred")) {
            s = s.substring(0, s.length() - "-deferred".length());
            lower = s.toLowerCase(Locale.ROOT);
        }
        if (lower.endsWith("-24-7")) {
            s = s.substring(0, s.length() - "-24-7".length()) + "-24/7";
        }
        String[] parts = s.split("-");
        List<String> out = new ArrayList<>();
        for (String p : parts) {
            if (p.isEmpty()) {
                continue;
            }
            String token = p.toLowerCase(Locale.ROOT);
            String acronym = SLUG_ACRONYMS.get(token);
            if (acronym != null) {
                out.add(acronym);
                continue;
            }
            out.add(Character.toUpperCase(token.charAt(0)) + token.substring(1));
        }
        StringBuilder joined = new StringBuilder();
        for (String token : out) {
            if (joined.length() > 0) {
                joined.append(' ');
            }
            joined.append(token);
        }
        return joined.toString();
    }

    private static int inferCategoryFromText(String text, String sourceKind) {
        String lower = text == null ? "" : text.trim().toLowerCase(Locale.ROOT);
        if ("news_live".equals(sourceKind) || lower.contains("cnbc")) {
            if (lower.contains("cnbc") || lower.contains("bajar") || lower.contains("awaaz")
                    || lower.contains("business")) {
                return 16;
            }
            return 12;
        }
        if (lower.contains("news")) {
            return 12;
        }
        if ("sport_live".equals(sourceKind) || lower.contains("ipl") || lower.contains("icc")
                || lower.contains("sports") || lower.contains("cricket")
                || lower.contains("follow the blues")) {
            return 8;
        }
        if (lower.contains("movie")) {
            return 6;
        }
        if (lower.contains("singer") || lower.contains("music")) {
            return 13;
        }
        if (lower.contains("kid")) {
            return 7;
        }
        return 5;
    }

    private static int inferLanguageFromText(String text) {
        String lower = text == null ? "" : text.trim().toLowerCase(Locale.ROOT);
        if (lower.contains("star vijay") || lower.contains("tamil")) {
            return 8;
        }
        if (lower.contains("telugu")) {
            return 11;
        }
        if (lower.contains("kannada")) {
            return 13;
        }
        if (lower.contains("malayalam")) {
            return 7;
        }
        if (lower.contains("bangla") || lower.contains("bengali")) {
            return 5;
        }
        if (lower.contains("gujarati") || lower.contains("bajar")) {
            return 9;
        }
        if (lower.contains("marathi")) {
            return 2;
        }
        if (lower.contains("odia")) {
            return 10;
        }
        if (lower.contains("punjab")) {
            return 3;
        }
        if (lower.contains("assam")) {
            return 14;
        }
        if (lower.contains("cnn") || lower.contains("cnbc tv18")) {
            return 6;
        }
        if (lower.contains("hindi") || lower.contains("india") || lower.contains("awaaz")
                || lower.contains("ipl") || lower.contains("icc") || lower.contains("cricket")
                || lower.contains("blues") || lower.contains("savdhaan")) {
            return 1;
        }
        return 0;
    }

    private static int mapLanguageNameToID(String raw) {
        String s = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        switch (s) {
            case "hi":
            case "hin":
            case "hindi":
                return 1;
            case "mr":
            case "mar":
            case "marathi":
                return 2;
            case "pa":
            case "pan":
            case "punjabi":
                return 3;
            case "ur":
            case "urd":
            case "urdu":
                return 4;
            case "bn":
            case "ben":
            case "bengali":
            case "bangla":
                return 5;
            case "en":
            case "eng":
            case "english":
                return 6;
            case "ml":
            case "mal":
            case "malayalam":
                return 7;
            case "ta":
            case "tam":
            case "tamil":
                return 8;
            case "gu":
            case "guj":
            case "gujarati":
                return 9;
            case "or":
            case "ori":
            case "odia":
                return 10;
            case "te":
            case "tel":
            case "telugu":
                return 11;
            case "bh":
            case "bho":
            case "bhojpuri":
                return 12;
            case "kn":
            case "kan":
            case "kannada":
                return 13;
            case "as":
            case "asm":
            case "assamese":
                return 14;
            case "ne":
            case "nep":
            case "nepali":
                return 15;
            case "fr":
            case "fre":
            case "french":
                return 16;
            default:
                return 0;
        }
    }

    private static String displayLanguage(int id) {
        String name = LANGUAGE_NAMES.get(id);
        return name == null ? "" : name;
    }

    private static String unescapeXml(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        return s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
                .replace("&apos;", "'").replace("&#39;", "'").replace("&amp;", "&");
    }

    // --- BFF response helpers --------------------------------------------------------------------

    private static String extractBFFSendOTPURL(String body) {
        JSONObject parsed = json(body);
        return parsed == null ? "" : extractKeyedWidgetURL(parsed, "login_with_phone");
    }

    private static String extractBFFVerifyOTPURL(String body) {
        JSONObject parsed = json(body);
        if (parsed == null) {
            return "";
        }
        String keyed = extractKeyedWidgetURL(parsed, "verify_otp_button");
        if (!keyed.isEmpty()) {
            return keyed;
        }
        return findVerifyWidgetURL(parsed);
    }

    private static String extractKeyedWidgetURL(Object node, String key) {
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            JSONObject sub = obj.optJSONObject(key);
            if (sub != null) {
                String url = findFetchWidgetURL(sub);
                if (!url.isEmpty()) {
                    return url;
                }
            }
            for (Iterator<String> it = obj.keys(); it.hasNext(); ) {
                String url = extractKeyedWidgetURL(obj.opt(it.next()), key);
                if (!url.isEmpty()) {
                    return url;
                }
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                String url = extractKeyedWidgetURL(arr.opt(i), key);
                if (!url.isEmpty()) {
                    return url;
                }
            }
        }
        return "";
    }

    private static String findFetchWidgetURL(Object node) {
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            JSONObject fw = obj.optJSONObject("fetch_widget");
            if (fw != null) {
                String url = str(fw, "url").trim();
                if (!url.isEmpty()) {
                    return url;
                }
            }
            for (Iterator<String> it = obj.keys(); it.hasNext(); ) {
                String url = findFetchWidgetURL(obj.opt(it.next()));
                if (!url.isEmpty()) {
                    return url;
                }
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                String url = findFetchWidgetURL(arr.opt(i));
                if (!url.isEmpty()) {
                    return url;
                }
            }
        }
        return "";
    }

    private static String findVerifyWidgetURL(Object node) {
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            JSONObject fw = obj.optJSONObject("fetch_widget");
            if (fw != null) {
                String url = str(fw, "url").trim();
                if (url.contains("verifyOtp")) {
                    return url;
                }
            }
            for (Iterator<String> it = obj.keys(); it.hasNext(); ) {
                String url = findVerifyWidgetURL(obj.opt(it.next()));
                if (!url.isEmpty()) {
                    return url;
                }
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                String url = findVerifyWidgetURL(arr.opt(i));
                if (!url.isEmpty()) {
                    return url;
                }
            }
        }
        return "";
    }

    private static String extractWidgetTemplate(String body) {
        JSONObject parsed = json(body);
        if (parsed == null) {
            return "";
        }
        List<JSONObject> wrappers = new ArrayList<>();
        addWrapper(parsed.optJSONObject("widget_wrapper"), wrappers);
        JSONObject success = parsed.optJSONObject("success");
        if (success != null) {
            addWrapper(success.optJSONObject("widget_wrapper"), wrappers);
            collectPageWrappers(success.optJSONObject("page"), wrappers);
        }
        collectPageWrappers(parsed.optJSONObject("page"), wrappers);
        List<String> names = new ArrayList<>();
        for (JSONObject wrapper : wrappers) {
            JSONObject widget = wrapper.optJSONObject("widget");
            JSONObject commons = widget == null ? null : widget.optJSONObject("widget_commons");
            for (String candidate : new String[]{str(wrapper, "template"), str(commons, "name")}) {
                String s = candidate == null ? "" : candidate.trim();
                if (!s.isEmpty() && !names.contains(s)) {
                    names.add(s);
                }
            }
        }
        for (String known : new String[]{"DeviceRestrictionContainerWidget", "DeviceManagerWidget",
                "LoginSuccessWidget", "AutoTriggeredActionsWidget", "VerifyOtpWidget",
                "SimpleMessageErrorWidget"}) {
            if (names.contains(known)) {
                return known;
            }
        }
        return names.isEmpty() ? "" : names.get(0);
    }

    private static void addWrapper(JSONObject wrapper, List<JSONObject> out) {
        if (wrapper != null) {
            out.add(wrapper);
        }
    }

    private static void collectPageWrappers(JSONObject page, List<JSONObject> out) {
        if (page == null) {
            return;
        }
        JSONObject spaces = page.optJSONObject("spaces");
        if (spaces == null) {
            return;
        }
        for (Iterator<String> it = spaces.keys(); it.hasNext(); ) {
            JSONObject space = spaces.optJSONObject(it.next());
            JSONArray wrappers = space == null ? null : space.optJSONArray("widget_wrappers");
            for (int i = 0; wrappers != null && i < wrappers.length(); i++) {
                addWrapper(wrappers.optJSONObject(i), out);
            }
        }
    }

    private static String extractWidgetInlineError(String body) {
        JSONObject parsed = json(body);
        if (parsed == null) {
            return "";
        }
        if (parsed.has("failure")) {
            return extractBFFErrorMessage(400, body);
        }
        if (parsed.has("error")) {
            String msg = extractBFFErrorMessage(400, body);
            if (!msg.startsWith("jiohotstar request failed")) {
                return msg;
            }
        }
        String template = extractWidgetTemplate(body);
        if ("DeviceRestrictionContainerWidget".equals(template) || "DeviceManagerWidget".equals(template)
                || "LoginSuccessWidget".equals(template) || "AutoTriggeredActionsWidget".equals(template)) {
            return "";
        }
        return walkErrorMessage(parsed);
    }

    private static String walkErrorMessage(Object node) {
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            for (String key : new String[]{"error_message", "error_msg"}) {
                String s = str(obj, key).trim();
                if (!s.isEmpty()) {
                    return s;
                }
            }
            for (Iterator<String> it = obj.keys(); it.hasNext(); ) {
                String s = walkErrorMessage(obj.opt(it.next()));
                if (!s.isEmpty()) {
                    return s;
                }
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                String s = walkErrorMessage(arr.opt(i));
                if (!s.isEmpty()) {
                    return s;
                }
            }
        }
        return "";
    }

    private static String extractBFFErrorMessage(int status, String body) {
        JSONObject parsed = json(body);
        if (parsed == null) {
            String msg = body == null ? "" : body.trim();
            if (!msg.isEmpty()) {
                return msg;
            }
            return "jiohotstar request failed with status " + status;
        }
        String msg = firstString(parsed.optJSONObject("failure"),
                "error_message", "message", "display_message");
        if (!msg.isEmpty()) {
            return msg;
        }
        msg = firstString(parsed.optJSONObject("error"),
                "error_message", "message", "display_message", "error_code");
        if (!msg.isEmpty()) {
            return msg;
        }
        JSONArray errors = parsed.optJSONArray("errors");
        for (int i = 0; errors != null && i < errors.length(); i++) {
            Object item = errors.opt(i);
            if (item instanceof JSONObject) {
                msg = firstString((JSONObject) item, "error_message", "message", "display_message");
                if (!msg.isEmpty()) {
                    return msg;
                }
            } else if (item instanceof String && !((String) item).trim().isEmpty()) {
                return ((String) item).trim();
            }
        }
        for (String key : new String[]{"error_message", "message", "error"}) {
            Object value = parsed.opt(key);
            if (value instanceof String && !((String) value).trim().isEmpty()) {
                return ((String) value).trim();
            }
        }
        msg = walkErrorMessage(parsed);
        if (!msg.isEmpty()) {
            return msg;
        }
        return "jiohotstar request failed with status " + status;
    }

    private static String firstString(JSONObject o, String... keys) {
        if (o == null) {
            return "";
        }
        for (String key : keys) {
            String value = str(o, key).trim();
            if (!value.isEmpty()) {
                return value;
            }
        }
        return "";
    }

    private static String apiError(int status, String body, String fallback) {
        String msg = extractBFFErrorMessage(status, body);
        if (usable(msg) && !msg.startsWith("jiohotstar request failed")) {
            return msg;
        }
        if (status >= 400) {
            return fallback + " (HTTP " + status + ")";
        }
        return fallback;
    }

    private static boolean usable(String message) {
        return OttProviders.showable(message);
    }

    private static JSONObject json(String body) {
        if (body == null) {
            return null;
        }
        String s = body.trim();
        if (s.isEmpty()) {
            return null;
        }
        try {
            Object value = new JSONTokener(s).nextValue();
            return value instanceof JSONObject ? (JSONObject) value : null;
        } catch (JSONException e) {
            return null;
        }
    }

    private static String str(JSONObject o, String key) {
        return o == null ? "" : IptvChannel.str(o, key);
    }

    // --- Playback and CDN cookies -----------------------------------------------------------------

    @Override
    public IptvStream resolve(IptvSource source, OttSession session, IptvChannel channel)
            throws IOException {
        String raw = channel == null ? "" : rawChannelId(channel.id.trim());
        if (raw.isEmpty()) {
            throw new IOException("This JioHotstar channel has no id");
        }
        if (!isLoggedIn(session)) {
            throw new IOException("Sign in to JioHotstar in Settings > TV providers to play this channel");
        }
        try {
            ensureFreshSession(session);
        } catch (IOException ignored) {
            // Playback still tries with the token we have; a 401 below refreshes again.
        }
        String channelKey = channelId(raw);
        String filter = channel.props == null ? "" : channel.props.get(PROP_WATCH_FILTER);
        filter = filter == null ? "" : filter.trim();
        if (filter.isEmpty()) {
            filter = knownLinear(raw) != null ? "content_type=live_tv" : "content_type=clip";
        }
        Probe probe = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            String body = fetchWatchPageWithDRM(session, raw, filter, true);
            probe = parseWatchPageResultWithDRM(body, true);
            if (!probe.playbackUrl.isEmpty()) {
                break;
            }
            if (attempt == 0 && probe.error instanceof ApiException
                    && ((ApiException) probe.error).status == 401) {
                try {
                    ensureFreshSession(session);
                } catch (IOException ignored) {
                    // The second attempt reports the real refusal.
                }
                continue;
            }
            if (probe.error != null) {
                throw probe.error;
            }
            throw new IOException("JioHotstar didn't return a playable stream for this channel");
        }
        if (probe == null || probe.playbackUrl.isEmpty()) {
            throw new IOException("JioHotstar didn't return a playable stream for this channel");
        }
        String manifest = probe.playbackUrl;
        Map<String, String> streamHeaders = new LinkedHashMap<>();
        streamHeaders.put("User-Agent", UA);
        streamHeaders.put("Origin", ORIGIN);
        streamHeaders.put("Referer", CDN_REFERER);
        streamHeaders.put("Accept", "*/*");
        String cached = cdnCookieHeader(channelKey, manifest);
        if (!cached.isEmpty()) {
            streamHeaders.put("Cookie", cached);
        }
        try {
            Reply pre = call("GET", manifest, null, streamHeaders, null);
            if (pre.code >= 200 && pre.code < 400) {
                if (!pre.finalUrl.isEmpty()) {
                    manifest = pre.finalUrl;
                }
                if (!pre.cookies.isEmpty()) {
                    recordCdnCookies(channelKey, manifest, pre.cookies);
                }
            }
        } catch (IOException ignored) {
            // Playback still works without CDN cookies when the manifest prefetch fails.
        }
        String cookie = cdnCookieHeader(channelKey, manifest);
        if (!cookie.isEmpty()) {
            streamHeaders.put("Cookie", cookie);
        }
        Map<String, String> props = new LinkedHashMap<>();
        String path = urlPath(manifest).toLowerCase(Locale.ROOT);
        props.put("inputstream.adaptive.manifest_type", path.endsWith(".mpd") ? "mpd" : "hls");
        if (probe.isDrm) {
            if (probe.licenseUrl.isEmpty()) {
                throw new IOException("JioHotstar didn't return a Widevine licence for this channel");
            }
            props.put("inputstream.adaptive.license_type", "com.widevine.alpha");
            props.put("inputstream.adaptive.license_key",
                    licenseKey(probe.licenseUrl, licenseHeaders()));
        }
        return new IptvStream(channel, manifest, streamHeaders, props);
    }

    String fetchWatchPageWithDRM(OttSession session, String rawId, String watchFilter,
            boolean allowDRM) throws IOException {
        String filter = watchFilter == null ? "" : watchFilter.trim();
        if (filter.isEmpty()) {
            filter = "content_type=clip";
        }
        String capabilities = allowDRM ? PLAYER_CAPABILITIES_JSON
                : PLAYER_CAPABILITIES_JSON.replace("[\"plain\",\"widevine\"]", "[\"plain\"]");
        StringBuilder path = new StringBuilder("/v2/pages/watch?");
        path.append("client_capabilities=").append(enc(capabilities));
        path.append("&content_id=").append(enc(rawChannelId(rawId)));
        if (allowDRM) {
            path.append("&drm_parameters=").append(enc(PLAYER_DRM_PARAMETERS_JSON));
        }
        path.append("&filters=").append(enc(filter));
        Reply r = bff("GET", path.toString(), null, true, session);
        if (r.code == 401) {
            try {
                ensureFreshSession(session);
                r = bff("GET", path.toString(), null, true, session);
            } catch (IOException ignored) {
                // Report the original refusal below.
            }
        }
        if (r.code != 200) {
            throw new ApiException(r.code, apiError(r.code, r.body,
                    "Could not load this JioHotstar channel"));
        }
        return r.body;
    }

    static Probe parseWatchPageResultWithDRM(String body, boolean allowDRM) {
        Probe result = new Probe();
        JSONObject parsed = json(body);
        if (parsed == null) {
            result.error = new IOException("JioHotstar sent a watch answer TV Home can't read");
            return result;
        }
        JSONObject success = parsed.optJSONObject("success");
        JSONObject page = success == null ? null : success.optJSONObject("page");
        JSONObject spaces = page == null ? null : page.optJSONObject("spaces");
        JSONObject playerSpace = spaces == null ? null : spaces.optJSONObject("player");
        if (playerSpace == null) {
            result.error = new IOException("JioHotstar's watch answer had no player");
            return result;
        }
        JSONArray wrappers = playerSpace.optJSONArray("widget_wrappers");
        JSONObject playerWidget = null;
        for (int i = 0; wrappers != null && i < wrappers.length(); i++) {
            JSONObject wrapper = wrappers.optJSONObject(i);
            if (wrapper != null && "PlayerWidget".equals(str(wrapper, "template"))) {
                playerWidget = wrapper.optJSONObject("widget");
                break;
            }
        }
        if (playerWidget == null) {
            result.error = new IOException("JioHotstar's watch answer had no player widget");
            return result;
        }
        JSONObject data = playerWidget.optJSONObject("data");
        JSONObject pc = data == null ? null : data.optJSONObject("player_config");
        JSONObject meta = pc == null ? null : pc.optJSONObject("content_metadata");
        result.streamType = str(meta, "stream_type").trim();
        result.contentType = str(meta, "content_type").trim();
        JSONObject castImage = pc == null ? null : pc.optJSONObject("cast_image");
        result.logoPath = str(castImage, "src").trim();
        result.title = cleanChannelTitle(str(castImage, "alt"));
        if (result.title.isEmpty()) {
            JSONObject cutout = meta == null ? null : meta.optJSONObject("title_cutout");
            result.title = cleanChannelTitle(str(cutout, "alt"));
        }
        JSONArray audio = meta == null ? null : meta.optJSONArray("audio_languages");
        for (int i = 0; audio != null && i < audio.length(); i++) {
            JSONObject lang = audio.optJSONObject(i);
            int id = mapLanguageNameToID(str(lang, "name"));
            if (id != 0) {
                result.language = id;
                break;
            }
        }
        JSONObject assetV2 = pc == null ? null : pc.optJSONObject("media_asset_v2");
        JSONObject asset = pc == null ? null : pc.optJSONObject("media_asset");
        MediaEntry primaryV2 = mediaEntry(assetV2, "primary");
        MediaEntry primary = mediaEntry(asset, "primary");
        MediaEntry fallbackV2 = mediaEntry(assetV2, "fallback");
        MediaEntry fallback = mediaEntry(asset, "fallback");
        MediaEntry[] entries = {primaryV2, primary, fallbackV2, fallback};
        MediaEntry chosen = new MediaEntry("", "", "");
        if (allowDRM) {
            for (MediaEntry entry : entries) {
                if (!entry.contentUrl.isEmpty()) {
                    chosen = entry;
                    break;
                }
            }
        } else {
            for (MediaEntry entry : entries) {
                if (clearCompatible(entry)) {
                    chosen = entry;
                    break;
                }
            }
        }
        String streamUrl = chosen.contentUrl.trim();
        String licenseUrl = chosen.licenseUrl.trim();
        String tagsLower = chosen.playbackTags.toLowerCase(Locale.ROOT);
        result.playbackUrl = streamUrl;
        result.licenseUrl = licenseUrl;
        String streamPath = urlPath(streamUrl).toLowerCase(Locale.ROOT);
        result.isDrm = !licenseUrl.isEmpty() || tagsLower.contains("widevine")
                || streamPath.endsWith(".mpd");
        result.hasPlayableLiveURL = !streamUrl.isEmpty()
                && (result.streamType.isEmpty() || "STREAM_LIVE".equalsIgnoreCase(result.streamType));
        JSONObject errorWidget = data == null ? null : data.optJSONObject("player_error_widget");
        if (streamUrl.isEmpty() && errorWidget != null && errorWidget.length() > 0) {
            result.error = classifyPlayerErrorWidget(errorWidget);
        }
        return result;
    }

    private static MediaEntry mediaEntry(JSONObject parent, String key) {
        JSONObject o = parent == null ? null : parent.optJSONObject(key);
        return new MediaEntry(str(o, "content_url").trim(), str(o, "license_url").trim(),
                str(o, "playback_tags").trim());
    }

    private static boolean clearCompatible(MediaEntry entry) {
        String url = entry.contentUrl.trim();
        if (url.isEmpty() || !entry.licenseUrl.isEmpty()) {
            return false;
        }
        if (entry.playbackTags.toLowerCase(Locale.ROOT).contains("widevine")) {
            return false;
        }
        try {
            URL parsed = new URL(url);
            String protocol = parsed.getProtocol();
            String host = parsed.getHost();
            String path = parsed.getPath();
            return ("http".equals(protocol) || "https".equals(protocol))
                    && host != null && !host.isEmpty()
                    && path != null && path.toLowerCase(Locale.ROOT).endsWith(".m3u8");
        } catch (IOException e) {
            return false;
        }
    }

    private static ApiException classifyPlayerErrorWidget(JSONObject widgetData) {
        String raw = widgetData == null ? "" : widgetData.toString();
        String lower = raw.toLowerCase(Locale.ROOT);
        if (lower.contains("journey=login") || lower.contains("\"log in\"")
                || lower.contains("\"login\"")) {
            return new ApiException(401, "Sign in to JioHotstar to play this channel");
        }
        if (lower.contains("subscribe") || lower.contains("upgrade") || lower.contains("paywall")
                || lower.contains("super") || lower.contains("premium") || lower.contains("plan")) {
            return new ApiException(403, "JioHotstar subscription required to play this channel");
        }
        return new ApiException(404, "JioHotstar stream is currently offline or unavailable");
    }

    private static String urlPath(String url) {
        if (url == null || url.isEmpty()) {
            return "";
        }
        try {
            String path = new URL(url).getPath();
            return path == null ? "" : path;
        } catch (IOException e) {
            int q = url.indexOf('?');
            String without = q >= 0 ? url.substring(0, q) : url;
            int slash = without.indexOf("://");
            if (slash >= 0) {
                int next = without.indexOf('/', slash + 3);
                without = next >= 0 ? without.substring(next) : "";
            }
            int hash = without.indexOf('#');
            return hash >= 0 ? without.substring(0, hash) : without;
        }
    }

    private static Map<String, String> licenseHeaders() {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("User-Agent", UA);
        h.put("Origin", ORIGIN);
        h.put("Referer", CDN_REFERER);
        h.put("Content-Type", "application/octet-stream");
        h.put("Accept", "");
        h.put("Cookie", "");
        return h;
    }

    /** inputstream.adaptive's "URL|headers|body|response": licence takes the raw challenge and returns raw bytes. */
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

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (IOException e) {
            return s == null ? "" : s;
        }
    }

    static String rawChannelId(String channelId) {
        String id = channelId == null ? "" : channelId.trim();
        return id.startsWith("jh_") ? id.substring(3) : id;
    }

    static String channelId(String rawId) {
        String id = rawId == null ? "" : rawId.trim();
        return id.startsWith("jh_") ? id : "jh_" + id;
    }

    static String cdnCookieCacheKey(String channelKey, String targetUrl) {
        String host = "";
        try {
            String h = new URL(targetUrl).getHost();
            host = h == null ? "" : h.toLowerCase(Locale.ROOT);
        } catch (IOException ignored) {
            // Keep the empty host so the channel prefix still matches.
        }
        return trim(channelKey) + "|" + host;
    }

    void recordCdnCookies(String channelKey, String targetUrl, Map<String, String> cookies) {
        if (cookies == null || cookies.isEmpty()) {
            return;
        }
        String key = cdnCookieCacheKey(channelKey, targetUrl);
        synchronized (cdnLock) {
            Map<String, String> merged = new LinkedHashMap<>();
            CdnCookieEntry existing = cdnCookies.get(key);
            if (existing != null) {
                mergeCookies(merged, existing.cookies);
            }
            mergeCookies(merged, cookies);
            cdnCookies.put(key, new CdnCookieEntry(merged, System.currentTimeMillis()));
        }
    }

    String cdnCookieHeader(String channelKey, String targetUrl) {
        String key = cdnCookieCacheKey(channelKey, targetUrl);
        long now = System.currentTimeMillis();
        synchronized (cdnLock) {
            CdnCookieEntry entry = cdnCookies.get(key);
            if (entry != null && now - entry.updatedAt <= CDN_COOKIE_TTL_MS) {
                String header = formatCookies(entry.cookies);
                if (!header.isEmpty()) {
                    return header;
                }
            }
            String prefix = trim(channelKey) + "|";
            for (Map.Entry<String, CdnCookieEntry> e : cdnCookies.entrySet()) {
                if (e.getKey().startsWith(prefix) && now - e.getValue().updatedAt <= CDN_COOKIE_TTL_MS) {
                    String header = formatCookies(e.getValue().cookies);
                    if (!header.isEmpty()) {
                        return header;
                    }
                }
            }
        }
        return "";
    }
}
