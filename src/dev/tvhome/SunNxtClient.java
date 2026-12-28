package dev.tvhome;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.text.SimpleDateFormat;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoField;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * SunNXT live TV for the user's own subscription, through the API SunNXT's Android app uses:
 * registers this TV as a device, signs in with the account's mobile number or email and password,
 * renews the client key before it expires, lists live channels per language (Tamil first) and, at
 * play time, asks for the channel's DASH manifest and Widevine licence URL. The player then gets
 * the licence from SunNXT's licence server with the TV's own CDM.
 *
 * The register and sign-in payloads are AES encrypted as the app does it, with the app's key or
 * one derived from the device id; the media answer comes back gzipped or AES encrypted.
 *
 * Never removes other devices from the account: past SunNXT's device limit the user does that in
 * the SunNXT app or website, and OttSession.helpUrl holds SunNXT's device page when it sends one.
 * Blocking calls; worker threads only. No android.* use outside Device.thisTv(), so it runs in
 * JVM tests.
 */
final class SunNxtClient implements OttProvider {

    static final String API = "https://api.sunnxt.com";
    /** Channel languages SunNXT lists, Tamil first (the household's language). */
    static final List<String> LANGUAGES = Arrays.asList("tamil", "telugu", "malayalam", "kannada", "hindi",
            "bengali", "marathi", "english");

    // The app's own constants.
    private static final byte[] APP_KEY = "A3s68aORSgHs$71P".getBytes(StandardCharsets.UTF_8);
    private static final String CLIENT_SECRET = "apalyaAndroid";
    private static final String APP_VERSION = "200414";
    private static final String CONTENT_LANGUAGES = "tamil,telugu,kannada,malayalam,bengali,marathi,english";
    private static final String FIELDS = "contents,images,generalInfo,publishingHouse,relatedMedia,relatedCast,"
            + "subtitles,relatedMultimedia,onlyOnSunNXTContent";
    private static final String[] FORMATS = {"dash-cenc", "dash", "hls-cenc", "hls"};

    private static final int PAGE = 60;
    private static final int CONNECT_MS = 10000;
    private static final int TIMEOUT_MS = 25000;
    private static final int MAX_CHARS = 8 << 20;
    /** The app renews its client key three days before it expires. */
    private static final long RENEW_BEFORE_MS = 3 * 24 * 60 * 60 * 1000L;
    private static final long DAY_MS = 24 * 60 * 60 * 1000L;
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final Pattern DEVICES = Pattern.compile("(\\d{1,2})\\s*(?:devices|device|screens)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern NUMBER = Pattern.compile("\\b(\\d{1,2})\\b");

    /** The user has to do something: sign in, fix the password, or free a device. Not retried. */
    static final class AccountError extends IOException {
        AccountError(String message) {
            super(message);
        }
    }

    /** SunNXT answered but refused the device or its key; signing in or registering again may help. */
    static final class Refused extends IOException {
        Refused(String message) {
            super(message);
        }
    }

    /** How this TV introduces itself: its own make, model, Android version and Dalvik User-Agent. */
    static final class Device {
        final String make;
        final String model;
        /** The model name the register call reports; SunNXT's app sends its marketing name there. */
        final String registerModel;
        final String osVersion;
        final String userAgent;
        final String resolution;

        Device(String make, String model, String osVersion, String userAgent, String resolution) {
            this(make, model, model, osVersion, userAgent, resolution);
        }

        Device(String make, String model, String registerModel, String osVersion, String userAgent,
                String resolution) {
            this.make = make;
            this.model = model;
            this.registerModel = registerModel;
            this.osVersion = osVersion;
            this.userAgent = userAgent;
            this.resolution = resolution;
        }

        /** SunNXT's own Android app identity, which its API accepts. */
        static Device thisTv() {
            return new Device("vivo", "V2553", "X300 Pro", "16",
                    "Dalvik/2.1.0 (Linux; U; Android 16; V2553 Build/BP2A.250605.031.A3_V000L1)", "3840x2160");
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

    /** One playable rendition from the media answer. */
    static final class Video {
        final String link;
        final String format;
        final String license;

        Video(String link, String format, String license) {
            this.link = link;
            this.format = format;
            this.license = license;
        }
    }

    private final String api;
    private volatile Device device;

    SunNxtClient() {
        this(API, null);
    }

    /** api and device are for tests; null device means this TV. */
    SunNxtClient(String api, Device device) {
        this.api = api;
        this.device = device;
    }

    // --- Metadata --------------------------------------------------------------------------------

    @Override
    public String type() {
        return IptvSource.SUNNXT;
    }

    @Override
    public String brand() {
        return "SunNXT";
    }

    @Override
    public SignIn signInMethod() {
        return SignIn.ACCOUNT_PASSWORD;
    }

    @Override
    public boolean ready() {
        return true;
    }

    @Override
    public String about() {
        return "Live channels from your own SunNXT subscription, played in TV Home's player with the TV's own"
                + " DRM. Sign in with your SunNXT account's mobile number or email and password. SunNXT allows a"
                + " few devices per account, and this TV counts as one.";
    }

    @Override
    public List<String> languages() {
        return LANGUAGES;
    }

    // --- Signing in ------------------------------------------------------------------------------

    @Override
    public boolean signedIn(IptvSource source, OttSession session) {
        return !session.get("clientKey").isEmpty() && !session.get("signedInAt").isEmpty()
                && session.get("mobileHash").equals(accountHash(source.username));
    }

    @Override
    public void signIn(IptvSource source, OttSession session, String secret) throws IOException {
        String account = source.username.trim();
        if (account.isEmpty() || secret == null || secret.isEmpty()) {
            throw new AccountError("Enter your SunNXT mobile number or email and password");
        }
        synchronized (session) {
            session.helpUrl = null;
            if (session.get("deviceId").isEmpty() || !session.get("mobileHash").equals(accountHash(account))) {
                register(session, account);
            }
            try {
                signInOnce(session, account, secret);
            } catch (Refused e) {
                // SunNXT no longer knows this device id.
                register(session, account);
                signInOnce(session, account, secret);
            }
        }
    }

    /** Signed in with a key that isn't about to expire, or an AccountError saying what to do. */
    private void ensure(IptvSource source, OttSession session) throws IOException {
        synchronized (session) {
            if (!signedIn(source, session)) {
                // A closed session was signed out by the user: never sign in again behind their back.
                if (source.password.isEmpty() || session.closed()) {
                    throw new AccountError("Sign in to SunNXT in Settings > TV providers");
                }
                signIn(source, session, source.password);
                return;
            }
            if (expiresSoon(session.get("expiresAt"), System.currentTimeMillis())) {
                try {
                    renewKey(session);
                } catch (Refused e) {
                    signInAgain(source, session);
                }
            }
        }
    }

    /** After SunNXT refused the client key: sign in again, registering again if it refuses the device too. */
    private void signInAgain(IptvSource source, OttSession session) throws IOException {
        if (session.closed()) {
            throw new AccountError("Sign in to SunNXT in Settings > TV providers");
        }
        if (source.password.isEmpty()) {
            session.put("signedInAt", null);
            throw new AccountError("SunNXT signed this TV out: sign in again in Settings > TV providers");
        }
        try {
            signInOnce(session, source.username.trim(), source.password);
        } catch (Refused e) {
            register(session, source.username.trim());
            signInOnce(session, source.username.trim(), source.password);
        }
    }

    private void register(OttSession session, String account) throws IOException {
        Device d = device();
        String serial = UUID.randomUUID().toString();
        String payload;
        try {
            payload = encrypt(new JSONObject().put("serialNo", serial).put("os", "android").put("osVersion", d.osVersion)
                    .put("make", d.make).put("model", d.registerModel).put("resolution", d.resolution)
                    .put("profile", "work")
                    .put("deviceType", "Mobile").put("clientSecret", CLIENT_SECRET).toString(), APP_KEY);
        } catch (JSONException | GeneralSecurityException e) {
            throw new IOException("Could not prepare the SunNXT request");
        }
        Reply r = call(api + "/user/v7/registerDevice", headers(null, true), form(payload));
        JSONObject dec = decrypted(r, APP_KEY, "register this TV");
        if (!"SUCCESS".equals(IptvChannel.str(dec, "status")) || IptvChannel.str(dec, "deviceId").isEmpty()) {
            throw new IOException("SunNXT refused to register this TV" + reason(dec));
        }
        Map<String, String> state = new LinkedHashMap<>();
        state.put("deviceId", IptvChannel.str(dec, "deviceId"));
        state.put("clientKey", IptvChannel.str(dec, "clientKey"));
        state.put("expiresAt", IptvChannel.str(dec, "expiresAt"));
        String sn = IptvChannel.str(dec, "serialNo");
        state.put("serialNo", sn.isEmpty() ? serial : sn);
        state.put("mobileHash", accountHash(account));
        state.put("signedInAt", null);
        session.putAll(state);
    }

    private void signInOnce(OttSession session, String account, String password) throws IOException {
        byte[] key = dynamicKey(session.get("deviceId"));
        String payload;
        try {
            payload = encrypt(new JSONObject().put("userid", account).put("password", password).toString(), key);
        } catch (JSONException e) {
            throw new IOException("Could not prepare the SunNXT request");
        } catch (GeneralSecurityException e) {
            throw new Refused("SunNXT gave this TV a device id TV Home can't use");
        }
        Reply r = call(api + "/user/v7/signIn", headers(session.get("clientKey"), true), form(payload));
        JSONObject dec = decrypted(r, key, "sign in");
        String status = IptvChannel.str(dec, "status");
        long code = XtreamClient.number(dec.opt("code"));
        if (status.equals("ERR_DEVICE_LIMIT_EXCEEDED") || code == 423) {
            session.put("signedInAt", null);
            session.helpUrl = deviceListUrl(dec);
            throw new AccountError(deviceLimitMessage(dec));
        }
        if (status.startsWith("ERR") || code >= 400) {
            session.put("signedInAt", null);
            String said = (status + " " + IptvChannel.str(dec, "message")).toUpperCase(Locale.ROOT);
            if (said.contains("DEVICE")) {
                throw new Refused("SunNXT refused this TV" + reason(dec));
            }
            throw new AccountError("SunNXT refused the sign-in" + reason(dec));
        }
        Map<String, String> state = new LinkedHashMap<>();
        String fresh = IptvChannel.str(dec, "clientKey");
        if (!fresh.isEmpty()) {
            state.put("clientKey", fresh);
        }
        state.put("signedInAt", String.valueOf(System.currentTimeMillis()));
        session.putAll(state);
    }

    private void renewKey(OttSession session) throws IOException {
        Reply r = call(api + "/user/v2/generateKey", headers(session.get("clientKey"), true),
                "deviceId=" + enc(session.get("deviceId")));
        JSONObject o = json(r.body);
        if (o == null || !"SUCCESS".equals(IptvChannel.str(o, "status")) || IptvChannel.str(o, "clientKey").isEmpty()) {
            if (o == null && r.code < 400) {
                throw new IOException("SunNXT sent an answer TV Home can't read");
            }
            throw new Refused("SunNXT refused to renew this TV's key" + reason(o));
        }
        Map<String, String> state = new LinkedHashMap<>();
        state.put("clientKey", IptvChannel.str(o, "clientKey"));
        state.put("expiresAt", IptvChannel.str(o, "expiresAt"));
        session.putAll(state);
    }

    /**
     * GET with the client key. A 401 or 403 renews the key and tries again, then signs in again
     * once; a server error is tried once more.
     */
    private Reply get(IptvSource source, OttSession session, String url, Map<String, String> extra) throws IOException {
        ensure(source, session);
        boolean renewed = false;
        boolean signedAgain = false;
        boolean retried = false;
        for (int round = 0; round < 6; round++) {
            String key = session.get("clientKey");
            Map<String, String> h = headers(key, false);
            if (extra != null) {
                h.putAll(extra);
            }
            Reply r = call(url, h, null);
            if (r.code >= 500 && !retried) {
                retried = true;
                pause(1000);
                continue;
            }
            if (!authFailed(r)) {
                return r;
            }
            synchronized (session) {
                if (!key.equals(session.get("clientKey"))) {
                    continue; // another request renewed it meanwhile
                }
                if (!renewed) {
                    renewed = true;
                    try {
                        renewKey(session);
                        continue;
                    } catch (Refused e) {
                        // Sign in again below.
                    }
                }
                if (signedAgain) {
                    break;
                }
                signedAgain = true;
                signInAgain(source, session);
            }
        }
        throw new AccountError("SunNXT refused this TV: sign in again in Settings > TV providers"
                + " (SunNXT also refuses outside India)");
    }

    // --- Channels and streams --------------------------------------------------------------------

    @Override
    public List<IptvChannel> channels(IptvSource source, OttSession session) throws IOException {
        List<IptvChannel> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        IOException first = null;
        List<String> languages = languages(source);
        for (int i = 0; i < languages.size(); i++) {
            String language = languages.get(i);
            if (i > 0) {
                pause(300); // the app spaces these out too
            }
            try {
                Reply r = get(source, session, api + "/content/v2/contentList?type=live&fields=" + enc(FIELDS)
                        + "&startIndex=1&count=" + PAGE + "&orderBy=siblingOrder&orderMode=1&language="
                        + enc(language), null);
                if (r.code >= 400) {
                    throw new IptvHttp.HttpError(r.code, "SunNXT channel list: " + IptvHttp.statusText(r.code));
                }
                JSONObject o = json(r.body);
                JSONArray results = o == null ? null : o.optJSONArray("results");
                if (results == null) {
                    throw new IOException("SunNXT sent no channel list");
                }
                for (int j = 0; j < results.length(); j++) {
                    JSONObject item = results.optJSONObject(j);
                    String id = item == null ? "" : IptvChannel.str(item, "_id");
                    if (id.isEmpty() || !seen.add(id)) {
                        continue;
                    }
                    String title = IptvChannel.str(item, "title").trim();
                    out.add(new IptvChannel(source.id, id, String.valueOf(out.size() + 1),
                            title.isEmpty() ? "Channel " + (out.size() + 1) : title, capitalised(language),
                            logo(item), "", null, null, id, false));
                }
            } catch (AccountError e) {
                throw e;
            } catch (IOException e) {
                if (first == null) {
                    first = e;
                }
            }
        }
        if (out.isEmpty() && first != null) {
            throw first;
        }
        return out;
    }

    @Override
    public IptvStream resolve(IptvSource source, OttSession session, IptvChannel channel) throws IOException {
        Reply r = get(source, session, api + "/content/v3/media/" + enc(channel.id) + "/?playbackCounter=1", null);
        if (r.code >= 400) {
            throw new IOException(r.code == 404 ? "SunNXT doesn't have this channel any more"
                    : "SunNXT: " + IptvHttp.statusText(r.code));
        }
        JSONObject data;
        try {
            data = decodeMedia(r.body, session.get("deviceId"));
        } catch (IOException | GeneralSecurityException | JSONException e) {
            JSONObject outer = json(r.body);
            if (outer != null && (outer.has("message") || outer.has("status"))) {
                throw new IOException(playbackError(IptvChannel.str(outer, "status"), IptvChannel.str(outer, "message")));
            }
            throw new IOException("SunNXT sent a play answer TV Home can't read");
        }
        checkPlayback(data);
        Video v = video(data, api);
        if (v == null) {
            throw new IOException("SunNXT sent no stream for this channel");
        }
        if (v.license.isEmpty() && v.format.endsWith("cenc")) {
            throw new IOException("SunNXT sent no licence for this channel");
        }
        return stream(channel, v);
    }

    /** The manifest with its User-Agent, and the licence in the form IptvPlayer and Kodi read. */
    IptvStream stream(IptvChannel channel, Video v) {
        Device d = device();
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("User-Agent", d.userAgent);
        headers.put("Accept-Encoding", "gzip");
        Map<String, String> props = new LinkedHashMap<>();
        props.put("inputstream.adaptive.manifest_type", v.format.startsWith("hls") ? "hls" : "mpd");
        if (!v.license.isEmpty()) {
            Map<String, String> license = new LinkedHashMap<>();
            license.put("deviceMake", d.make);
            license.put("deviceModel", d.model);
            license.put("Content-Type", "application/octet-stream");
            license.put("User-Agent", d.userAgent);
            props.put(M3uParser.LICENSE_TYPE, "com.widevine.alpha");
            props.put(M3uParser.LICENSE_KEY, licenseKey(v.license, license));
        }
        return new IptvStream(channel, v.link, headers, props);
    }

    /**
     * inputstream.adaptive's "URL|headers|body|response": SunNXT's licence proxy takes the raw
     * Widevine challenge as application/octet-stream (R{SSM}) and answers with the raw licence
     * (empty response field).
     */
    static String licenseKey(String url, Map<String, String> headers) {
        StringBuilder h = new StringBuilder();
        for (Map.Entry<String, String> e : headers.entrySet()) {
            h.append(h.length() > 0 ? "&" : "").append(e.getKey()).append('=')
                    .append(enc(e.getValue()).replace("+", "%20"));
        }
        return url + "|" + h + "|R{SSM}|";
    }

    @Override
    public List<Programme> programmes(IptvSource source, OttSession session, IptvChannel channel, long dayStart)
            throws IOException {
        String date = java.time.LocalDate.ofInstant(java.time.Instant.ofEpochMilli(dayStart), IST).toString();
        Map<String, String> extra = new LinkedHashMap<>();
        if (!channel.group.isEmpty()) {
            extra.put("ContentLanguage", channel.group.toLowerCase(Locale.ROOT));
        }
        Reply r = get(source, session, api + "/epg/v2/channelEPG/" + enc(channel.id)
                + "?level=epgstatic&imageProfile=mdpi&count=150&startIndex=1&orderBy=siblingOrder&orderMode=1&date="
                + date, extra);
        if (r.code >= 400) {
            throw new IptvHttp.HttpError(r.code, "SunNXT guide: " + IptvHttp.statusText(r.code));
        }
        JSONObject o = json(r.body);
        JSONArray results = o == null ? null : o.optJSONArray("results");
        List<Programme> out = new ArrayList<>();
        for (int i = 0; results != null && i < results.length(); i++) {
            JSONObject item = results.optJSONObject(i);
            if (item == null) {
                continue;
            }
            long start = epgTime(item.opt("startDate"));
            long end = epgTime(item.opt("endDate"));
            if (start <= 0 || end <= start || end <= dayStart || start >= dayStart + DAY_MS) {
                continue;
            }
            String description = IptvChannel.str(item, "description");
            JSONObject content = item.optJSONObject("content");
            if (description.isEmpty() && content != null) {
                description = IptvChannel.str(content, "description");
            }
            out.add(new Programme(IptvChannel.str(item, "title").trim(), description.trim(), start, end, false,
                    IptvChannel.str(item, "_id")));
        }
        out.sort((a, b) -> Long.compare(a.start, b.start));
        return out;
    }

    // --- Answers ---------------------------------------------------------------------------------

    /** The channel languages to list for this source, in order; all of them when none are picked. */
    static List<String> languages(IptvSource source) {
        List<String> out = new ArrayList<>();
        for (String l : source.languages.split(",")) {
            String lang = l.trim().toLowerCase(Locale.ROOT);
            if (LANGUAGES.contains(lang) && !out.contains(lang)) {
                out.add(lang);
            }
        }
        return out.isEmpty() ? LANGUAGES : out;
    }

    /** A logo-type image if SunNXT has one, else the 1920x1080 cover the app shows for the channel. */
    private static String logo(JSONObject item) {
        JSONObject images = item.optJSONObject("images");
        JSONArray values = images == null ? null : images.optJSONArray("values");
        String cover = null;
        String wide = null;
        String any = null;
        for (int i = 0; values != null && i < values.length(); i++) {
            JSONObject img = values.optJSONObject(i);
            String link = img == null ? "" : IptvChannel.str(img, "link");
            if (!link.startsWith("http")) {
                continue;
            }
            String type = IptvChannel.str(img, "type").toLowerCase(Locale.ROOT);
            boolean full = "1920x1080".equals(IptvChannel.str(img, "resolution"));
            if (type.contains("logo")) {
                return link;
            }
            if (full && cover == null && (type.equals("coverposter") || type.equals("coverposterimage"))) {
                cover = link;
            }
            if (full && wide == null) {
                wide = link;
            }
            if (any == null) {
                any = link;
            }
        }
        return cover != null ? cover : wide != null ? wide : any;
    }

    /** Throws with the reason when SunNXT says the channel can't play (plan, location, devices). */
    static void checkPlayback(JSONObject data) throws IOException {
        JSONArray results = data.optJSONArray("results");
        for (int i = 0; results != null && i < results.length(); i++) {
            JSONObject r = results.optJSONObject(i);
            if (r != null) {
                checkVideos(r.optJSONObject("videos"));
            }
        }
        JSONArray contents = data.optJSONArray("contents");
        for (int i = 0; contents != null && i < Math.min(3, contents.length()); i++) {
            JSONObject c = contents.optJSONObject(i);
            if (c != null) {
                checkVideos(c.optJSONObject("videos"));
            }
        }
    }

    private static void checkVideos(JSONObject videos) throws IOException {
        if (videos == null) {
            return;
        }
        String status = IptvChannel.str(videos, "status");
        JSONArray values = videos.optJSONArray("values");
        if (status.startsWith("ERR_") && (values == null || values.length() == 0)) {
            throw new IOException(playbackError(status, IptvChannel.str(videos, "message")));
        }
    }

    static String playbackError(String status, String message) {
        String said = (status + " " + message).toUpperCase(Locale.ROOT);
        if (said.contains("SUBSCRI")) {
            return "This channel isn't in your SunNXT plan";
        }
        if (said.contains("GEO") || said.contains("COUNTRY") || said.contains("REGION") || said.contains("LOCATION")) {
            return "SunNXT doesn't play this channel from where the TV is connecting";
        }
        if (said.contains("DEVICE") || said.contains("CONCURREN") || said.contains("LIMIT")) {
            return "SunNXT says too many devices or streams are in use; stop one or remove a device in the SunNXT"
                    + " app or website";
        }
        if (said.contains("SESSION") || said.contains("TOKEN") || said.contains("LOGIN") || said.contains("AUTH")) {
            return "SunNXT signed this TV out: sign in again in Settings > TV providers";
        }
        return usable(message) ? "SunNXT: " + message.trim()
                : "SunNXT can't play this channel now" + (usable(status) ? " (" + status + ")" : "");
    }

    /** The best rendition: DASH with DRM first, as the app picks, preferring one that names its licence. */
    static Video video(JSONObject data, String api) {
        List<JSONObject> candidates = new ArrayList<>();
        JSONArray results = data.optJSONArray("results");
        if (results != null && results.length() > 0 && results.optJSONObject(0) != null) {
            addVideos(candidates, results.optJSONObject(0).opt("videos"));
        }
        addVideos(candidates, data.opt("videos"));
        JSONArray contents = data.optJSONArray("contents");
        for (int i = 0; contents != null && i < Math.min(3, contents.length()); i++) {
            JSONObject c = contents.optJSONObject(i);
            if (c != null) {
                addVideos(candidates, c.opt("videos"));
            }
        }
        Video best = null;
        for (String format : FORMATS) {
            for (JSONObject v : candidates) {
                String link = IptvChannel.str(v, "link");
                if (!IptvChannel.str(v, "format").toLowerCase(Locale.ROOT).equals(format) || link.isEmpty()) {
                    continue;
                }
                String license = IptvChannel.str(v, "licenseUrl");
                if (license.isEmpty()) {
                    license = IptvChannel.str(v, "license_url");
                }
                if (license.startsWith("/")) {
                    license = api + license;
                }
                Video found = new Video(link, format, license);
                if (!license.isEmpty()) {
                    return found;
                }
                if (best == null) {
                    best = found;
                }
            }
        }
        return best;
    }

    private static void addVideos(List<JSONObject> into, Object videos) {
        JSONArray values = videos instanceof JSONObject ? ((JSONObject) videos).optJSONArray("values")
                : videos instanceof JSONArray ? (JSONArray) videos : null;
        for (int i = 0; values != null && i < values.length(); i++) {
            JSONObject v = values.optJSONObject(i);
            if (v != null) {
                into.add(v);
            }
        }
    }

    /** SunNXT's device page from the device limit answer (its webView button), or null. */
    static String deviceListUrl(JSONObject dec) {
        JSONObject ui = dec.optJSONObject("ui");
        JSONArray buttons = ui == null ? null : ui.optJSONArray("buttons");
        for (int i = 0; buttons != null && i < buttons.length(); i++) {
            JSONObject b = buttons.optJSONObject(i);
            if (b != null && "webView".equals(IptvChannel.str(b, "action"))) {
                String url = IptvChannel.str(b, "buttonAction");
                return url.startsWith("https://") || url.startsWith("http://") ? url : null;
            }
        }
        return null;
    }

    static String deviceLimitMessage(JSONObject dec) {
        String text = IptvChannel.str(dec, "message");
        JSONObject ui = dec.optJSONObject("ui");
        if (ui != null) {
            text += " " + IptvChannel.str(ui, "title") + " " + IptvChannel.str(ui, "message") + " "
                    + IptvChannel.str(ui, "description");
        }
        Matcher m = DEVICES.matcher(text);
        if (!m.find()) {
            m = NUMBER.matcher(text);
            if (!m.find()) {
                m = null;
            }
        }
        int n = m == null ? 0 : Integer.parseInt(m.group(1));
        return n > 0 ? "SunNXT allows " + n + " devices; remove one in the SunNXT app or website"
                : "SunNXT's device limit is reached; remove a device in the SunNXT app or website";
    }

    private static boolean authFailed(Reply r) {
        if (r.code == 401 || r.code == 403) {
            return true;
        }
        JSONObject o = r.code == 200 ? json(r.body) : null;
        long code = o == null || o.has("response") ? 0 : XtreamClient.number(o.opt("code"));
        return code == 401 || code == 403;
    }

    /** The decrypted "response" of a register or sign-in answer. */
    private static JSONObject decrypted(Reply r, byte[] key, String what) throws IOException {
        JSONObject outer = json(r.body);
        String enc = outer == null ? "" : IptvChannel.str(outer, "response");
        if (enc.isEmpty()) {
            if (outer == null && r.code < 400) {
                throw new IOException("SunNXT sent an answer TV Home can't read");
            }
            String why = reason(outer);
            throw new Refused("SunNXT could not " + what + (why.isEmpty() ? " (HTTP " + r.code + ")" : why));
        }
        try {
            return new JSONObject(decrypt(enc, key));
        } catch (GeneralSecurityException | JSONException | IllegalArgumentException e) {
            throw new Refused("SunNXT sent an answer TV Home can't read");
        }
    }

    /** ": message" when SunNXT gave a short one, else " (STATUS)", else "". */
    private static String reason(JSONObject o) {
        if (o == null) {
            return "";
        }
        String message = IptvChannel.str(o, "message");
        if (usable(message)) {
            return ": " + message.trim();
        }
        String status = IptvChannel.str(o, "status");
        return usable(status) ? " (" + status + ")" : "";
    }

    private static boolean usable(String message) {
        return OttProviders.showable(message);
    }

    // --- Payload encryption, as the app does it ---------------------------------------------------

    static String encrypt(String plain, byte[] key) throws GeneralSecurityException {
        Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(new byte[16]));
        return Base64.getEncoder().encodeToString(c.doFinal(plain.getBytes(StandardCharsets.UTF_8)));
    }

    static String decrypt(String b64, byte[] key) throws GeneralSecurityException {
        Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(new byte[16]));
        return new String(c.doFinal(unbase64(b64)), StandardCharsets.UTF_8);
    }

    /** Sign-in key: the device id's first group between the app's fixed ends. */
    static byte[] dynamicKey(String deviceId) {
        return ("A3s6" + deviceId.split("-", -1)[0] + "$71P").getBytes(StandardCharsets.UTF_8);
    }

    /** Media answer key from the device id's last group, or null when the id has no such group. */
    static byte[] legacyKey(String deviceId) {
        String[] parts = deviceId.split("-", -1);
        if (parts.length < 5 || parts[4].length() <= 4) {
            return null;
        }
        return ("$71P" + parts[4].substring(4) + "A3s6").getBytes(StandardCharsets.UTF_8);
    }

    /** The media answer's "response": gzipped JSON, or JSON AES encrypted with legacyKey(). */
    static JSONObject decodeMedia(String text, String deviceId)
            throws IOException, GeneralSecurityException, JSONException {
        String b64 = text;
        try {
            Object outer = new JSONTokener(text).nextValue();
            if (outer instanceof JSONObject) {
                b64 = IptvChannel.str((JSONObject) outer, "response");
            }
        } catch (JSONException e) {
            // Bare base64.
        }
        b64 = b64.trim();
        if (b64.isEmpty()) {
            throw new IOException("Empty media answer");
        }
        byte[] raw;
        try {
            raw = unbase64(b64);
        } catch (IllegalArgumentException e) {
            throw new IOException("Media answer is not base64");
        }
        if (raw.length > 2 && raw[0] == 0x1f && raw[1] == (byte) 0x8b) {
            try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(raw))) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (out.size() > MAX_CHARS) {
                        throw new IOException("Media answer is too large");
                    }
                    out.write(buf, 0, n);
                }
                return new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
            }
        }
        byte[] key = legacyKey(deviceId);
        if (key == null) {
            throw new IOException("No media key for this device id");
        }
        return new JSONObject(decrypt(b64, key));
    }

    private static byte[] unbase64(String b64) {
        String s = b64.trim();
        StringBuilder padded = new StringBuilder(s);
        while (padded.length() % 4 != 0) {
            padded.append('=');
        }
        return Base64.getMimeDecoder().decode(padded.toString());
    }

    // --- Small helpers ---------------------------------------------------------------------------

    /** Guide times: epoch seconds or milliseconds, or text; text without a real offset is India time. */
    static long epgTime(Object v) {
        if (v instanceof Number) {
            long n = ((Number) v).longValue();
            return n > 100000000000L ? n : n * 1000;
        }
        String s = v == null || v == JSONObject.NULL ? "" : v.toString().trim();
        if (s.isEmpty()) {
            return 0;
        }
        if (s.matches("\\d+")) {
            long n = Long.parseLong(s);
            return n > 100000000000L ? n : n * 1000;
        }
        try {
            TemporalAccessor t = DateTimeFormatter.ISO_DATE_TIME.parse(s.replace(' ', 'T'));
            // SunNXT writes India time with a Z; only a real offset is believed.
            if (t.isSupported(ChronoField.OFFSET_SECONDS) && t.get(ChronoField.OFFSET_SECONDS) != 0) {
                return OffsetDateTime.from(t).toInstant().toEpochMilli();
            }
            return LocalDateTime.from(t).atZone(IST).toInstant().toEpochMilli();
        } catch (java.time.DateTimeException e) {
            // Try the other forms.
        }
        for (String pattern : new String[]{"yyyy-MM-dd HH:mm", "dd-MM-yyyy HH:mm:ss", "dd-MM-yyyy HH:mm"}) {
            try {
                return LocalDateTime.parse(s, DateTimeFormatter.ofPattern(pattern, Locale.US)).atZone(IST).toInstant()
                        .toEpochMilli();
            } catch (DateTimeParseException e) {
                // Next.
            }
        }
        return 0;
    }

    /** True when the client key expires within three days; unknown expiry never counts. */
    static boolean expiresSoon(String iso, long now) {
        if (iso == null || iso.trim().isEmpty()) {
            return false;
        }
        String s = iso.trim();
        long at;
        try {
            TemporalAccessor t = DateTimeFormatter.ISO_DATE_TIME.parse(s.replace(' ', 'T'));
            at = t.isSupported(ChronoField.OFFSET_SECONDS) ? OffsetDateTime.from(t).toInstant().toEpochMilli()
                    : LocalDateTime.from(t).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli();
        } catch (java.time.DateTimeException e) {
            return false;
        }
        return at - now < RENEW_BEFORE_MS;
    }

    static String accountHash(String account) {
        return StalkerClient.hex("SHA-256", account == null ? "" : account.trim()).substring(0, 16);
    }

    private Device device() {
        Device d = device;
        if (d == null) {
            device = d = Device.thisTv();
        }
        return d;
    }

    private Map<String, String> headers(String clientKey, boolean post) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("User-Agent", device().userAgent);
        h.put("AppVersion", APP_VERSION);
        h.put("x-appName", "SUNNXT");
        h.put("X-myplex-platform", "android");
        h.put("Accept-Language", "en");
        h.put("ContentLanguage", CONTENT_LANGUAGES);
        h.put("X-myplex-maturity-level", "");
        h.put("x-ucv", "6");
        h.put("Accept-Encoding", "gzip");
        if (post) {
            h.put("Content-Type", "application/x-www-form-urlencoded");
        }
        if (clientKey != null && !clientKey.isEmpty()) {
            h.put("clientKey", clientKey);
        }
        return h;
    }

    private static String form(String payload) {
        return "payload=" + enc(payload) + "&version=1";
    }

    /** One request; form, when given, is POSTed. The body is unpacked when it is gzip. */
    private static Reply call(String url, Map<String, String> headers, String form) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(CONNECT_MS);
            c.setReadTimeout(TIMEOUT_MS);
            c.setUseCaches(false);
            for (Map.Entry<String, String> h : headers.entrySet()) {
                c.setRequestProperty(h.getKey(), h.getValue());
            }
            if (form != null) {
                byte[] body = form.getBytes(StandardCharsets.UTF_8);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setFixedLengthStreamingMode(body.length);
                try (OutputStream out = c.getOutputStream()) {
                    out.write(body);
                }
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String text = in == null ? "" : IptvHttp.readAll(IptvHttp.decode(IptvHttp.unpack(in)), MAX_CHARS);
            return new Reply(code, text);
        } finally {
            c.disconnect();
        }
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

    private static String capitalised(String language) {
        return language.isEmpty() ? "" : Character.toUpperCase(language.charAt(0)) + language.substring(1);
    }

    static String enc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void pause(long ms) throws IOException {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new java.io.InterruptedIOException();
        }
    }
}
