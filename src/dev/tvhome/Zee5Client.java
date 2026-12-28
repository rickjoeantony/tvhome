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
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * ZEE5 live TV for the user's own account, through the API ZEE5's Android app uses: mobile number
 * or email OTP sign-in, channel list, HLS playback and the programme guide. Sign-in and playback
 * run on ZEE5's platform token plus the account's access and refresh tokens, all kept in the
 * OttSession; the device id and ESK request signature match the Android app.
 *
 * ZEE5's reference client has no Widevine licence exchange: playback returns an HLS manifest and
 * any DRM inside it is left to the player. Blocking calls; worker threads only. No android.* use,
 * so it runs in JVM tests.
 */
final class Zee5Client implements OttProvider {

    /** The app's own ESK secret. */
    private static final String ESK_SECRET = "__gBQaZLiNdGN9UsCKZaloghz9t9StWLSD__";
    private static final String DESKTOP_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
            + " (KHTML, like Gecko) Chrome/135.0.0.0 Safari/537.36";
    private static final String ANDROID_UA = "Dalvik/2.1.0 (Linux; U; Android 16; A015)";
    private static final String ORIGIN = "https://www.zee5.com";
    private static final String REFERER = "https://www.zee5.com/";
    private static final int CONNECT_MS = 10000;
    private static final int TIMEOUT_MS = 25000;
    private static final int MAX_CHARS = 8 << 20;
    private static final long DAY_MS = 24 * 60 * 60 * 1000L;
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final Pattern EMAIL = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");

    /** Upstream addresses; overridable in tests. */
    static final class Endpoints {
        final String launch;
        final String channels;
        final String playback;
        final String epg;
        final String sendOtp;
        final String verifyOtp;
        final String renew;
        final String imageBase;

        Endpoints(String launch, String channels, String playback, String epg, String sendOtp, String verifyOtp,
                String renew, String imageBase) {
            this.launch = launch;
            this.channels = channels;
            this.playback = playback;
            this.epg = epg;
            this.sendOtp = sendOtp;
            this.verifyOtp = verifyOtp;
            this.renew = renew;
            this.imageBase = imageBase;
        }

        static Endpoints production() {
            return new Endpoints(
                    "https://launchapi.zee5.com/appconfig?country=IN&platform_name=android_app&lang=en&version=1",
                    "https://gwapi.zee5.com/v1/channel?country=IN&translation=en&page=1&page_size=500",
                    "https://spapi.zee5.com/singlePlayback/getDetails/secure",
                    "https://gwapi.zee5.com/v1/epg",
                    "https://auth.zee5.com/v1/user/sendotp",
                    "https://auth.zee5.com/v1/user/verifyotp",
                    "https://auth.zee5.com/v1/user/renew",
                    "https://akamaividz2.zee5.com/image/upload/w_360,h_203,c_scale,f_webp,q_auto:eco/resources/");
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

    static final class Identifier {
        final String field;
        final String value;

        Identifier(String field, String value) {
            this.field = field;
            this.value = value;
        }
    }

    private final Endpoints endpoints;
    private String platformToken = "";
    private long platformExpiresAt;

    Zee5Client() {
        this(Endpoints.production());
    }

    Zee5Client(Endpoints endpoints) {
        this.endpoints = endpoints;
    }

    // --- Metadata --------------------------------------------------------------------------------

    @Override
    public String type() {
        return IptvSource.ZEE5;
    }

    @Override
    public String brand() {
        return "ZEE5";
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
        return "Mobile number or email";
    }

    @Override
    public String about() {
        return "ZEE5's live TV channels in TV Home. Sign in with your ZEE5 mobile number or email and the OTP"
                + " it sends; most channels need a ZEE5 plan.";
    }

    // --- Signing in ------------------------------------------------------------------------------

    @Override
    public boolean signedIn(IptvSource source, OttSession session) {
        String access = accessToken(session);
        if (access.isEmpty()) {
            return false;
        }
        String saved = session.get("loginId");
        if (saved.isEmpty()) {
            return false;
        }
        if (session.get("refreshToken").isEmpty()) {
            long exp = jwtExpirySeconds(access);
            if (exp > 0 && exp * 1000L <= System.currentTimeMillis()) {
                return false;
            }
            return saved.equals(source.username == null ? "" : source.username.trim());
        }
        try {
            return saved.equals(normalize(source.username).value);
        } catch (IOException e) {
            return source.username.trim().isEmpty();
        }
    }

    @Override
    public void sendOtp(IptvSource source, OttSession session) throws IOException {
        Identifier id = normalize(source.username);
        synchronized (session) {
            session.helpUrl = null;
            String device = deviceId(session);
            JSONObject payload = new JSONObject();
            try {
                payload.put(id.field, id.value);
            } catch (JSONException e) {
                throw new IOException("Could not prepare the ZEE5 request");
            }
            Reply r = authRequest("POST", endpoints.sendOtp, payload.toString(), session);
            if (r.code != 200) {
                throw apiError(r, "Could not send the ZEE5 OTP");
            }
            JSONObject o = json(r.body);
            if (o == null) {
                throw new IOException("ZEE5 sent an answer TV Home can't read");
            }
            long code = XtreamClient.number(o.opt("code"));
            if (code != 0) {
                throw apiError(r, "Could not send the ZEE5 OTP");
            }
        }
    }

    @Override
    public void signIn(IptvSource source, OttSession session, String secret) throws IOException {
        Identifier id = normalize(source.username);
        String otp = secret == null ? "" : secret.trim();
        if (otp.isEmpty()) {
            throw new IOException("Enter the OTP ZEE5 sent");
        }
        synchronized (session) {
            session.helpUrl = null;
            String device = deviceId(session);
            JSONObject payload = new JSONObject();
            try {
                payload.put(id.field, id.value);
                payload.put("otp", otp);
                payload.put("guest_token", device);
                payload.put("platform", "PWA");
                payload.put("version", "5.2.1");
            } catch (JSONException e) {
                throw new IOException("Could not prepare the ZEE5 request");
            }
            Reply r = authRequest("POST", endpoints.verifyOtp, payload.toString(), session);
            JSONObject o = r.code == 200 ? json(r.body) : null;
            if (r.code != 200 || o == null) {
                throw apiError(r, "ZEE5 refused the sign-in; check the number or email and request a new OTP");
            }
            long code = XtreamClient.number(o.opt("code"));
            String access = IptvChannel.str(o, "access_token").trim();
            String refresh = IptvChannel.str(o, "refresh_token").trim();
            if (code != 0 || access.isEmpty() || refresh.isEmpty()) {
                throw apiError(r, "ZEE5 refused the sign-in; check the OTP and try again");
            }
            Map<String, String> state = new LinkedHashMap<>();
            state.put("accessToken", access);
            state.put("refreshToken", refresh);
            state.put("lastRefresh", String.valueOf(System.currentTimeMillis() / 1000));
            state.put("loginId", id.value);
            session.putAll(state);
        }
    }

    @Override
    public void signOut(IptvSource source, OttSession session) {
        synchronized (session) {
            platformToken = "";
            platformExpiresAt = 0;
        }
    }

    /** Renews the account token when it is within 30 minutes of expiry, or when forced. */
    private void ensureFresh(OttSession session, boolean force) throws IOException {
        synchronized (session) {
            String access = accessToken(session);
            String refresh = session.get("refreshToken");
            if (access.isEmpty()) {
                throw new IOException("Sign in to ZEE5 in Settings > TV providers");
            }
            if (refresh.isEmpty()) {
                if (!force && !needsRefresh(access, session.get("lastRefresh"))) {
                    return;
                }
                throw new IOException("The ZEE5 token has expired; import a fresh one");
            }
            if (!force && !needsRefresh(access, session.get("lastRefresh"))) {
                return;
            }
            String url = endpoints.renew + (endpoints.renew.contains("?") ? "&" : "?")
                    + "refresh_token=" + enc(refresh);
            Reply r = authRequest("POST", url, "{}", session);
            if (r.code == 401 || r.code == 403) {
                forgetTokens(session);
                throw new IOException("ZEE5 signed this TV out: sign in again in Settings > TV providers");
            }
            JSONObject o = r.code == 200 ? json(r.body) : null;
            if (r.code != 200 || o == null) {
                throw apiError(r, "Could not renew the ZEE5 sign-in");
            }
            String fresh = IptvChannel.str(o, "access_token").trim();
            if (fresh.isEmpty()) {
                throw apiError(r, "Could not renew the ZEE5 sign-in");
            }
            String nextRefresh = IptvChannel.str(o, "refresh_token").trim();
            if (nextRefresh.isEmpty()) {
                nextRefresh = refresh;
            }
            Map<String, String> state = new LinkedHashMap<>();
            state.put("accessToken", fresh);
            state.put("refreshToken", nextRefresh);
            state.put("lastRefresh", String.valueOf(System.currentTimeMillis() / 1000));
            session.putAll(state);
        }
    }

    private static void forgetTokens(OttSession session) {
        synchronized (session) {
            session.put("accessToken", null);
            session.put("refreshToken", null);
            session.put("lastRefresh", null);
        }
    }

    private static boolean needsRefresh(String access, String lastRefresh) {
        long exp = jwtExpirySeconds(access);
        if (exp > 0) {
            return exp * 1000L - System.currentTimeMillis() <= 30 * 60 * 1000L;
        }
        if (lastRefresh == null || lastRefresh.trim().isEmpty()) {
            return true;
        }
        try {
            long at = Long.parseLong(lastRefresh.trim());
            return System.currentTimeMillis() - at * 1000L > 24 * 60 * 60 * 1000L;
        } catch (NumberFormatException e) {
            return true;
        }
    }

    // --- Platform token --------------------------------------------------------------------------

    private synchronized String platformToken(boolean force) throws IOException {
        long now = System.currentTimeMillis();
        if (!force && !platformToken.isEmpty() && platformExpiresAt - now > 5 * 60 * 1000L) {
            return platformToken;
        }
        Reply r = apiRequest("GET", endpoints.launch, null, null);
        if (r.code != 200) {
            throw apiError(r, "Could not load the ZEE5 channel list");
        }
        JSONObject o = json(r.body);
        JSONObject pt = o == null ? null : o.optJSONObject("platform_token");
        String token = pt == null ? "" : IptvChannel.str(pt, "token").trim();
        if (token.isEmpty()) {
            throw new IOException("ZEE5 sent no platform token");
        }
        long exp = jwtExpirySeconds(token);
        platformToken = token;
        platformExpiresAt = exp > 0 ? exp * 1000L : now + 12 * 60 * 60 * 1000L;
        return token;
    }

    private synchronized void invalidatePlatformToken() {
        platformToken = "";
        platformExpiresAt = 0;
    }

    // --- Channels --------------------------------------------------------------------------------

    @Override
    public List<IptvChannel> channels(IptvSource source, OttSession session) throws IOException {
        String token = platformToken(false);
        Reply r = fetchChannels(token);
        if (r.code == 401) {
            invalidatePlatformToken();
            token = platformToken(false);
            r = fetchChannels(token);
        }
        if (r.code != 200) {
            throw apiError(r, "Could not load the ZEE5 channels");
        }
        JSONObject o = json(r.body);
        JSONArray items = o == null ? null : o.optJSONArray("items");
        if (items == null) {
            throw new IOException("ZEE5 sent no channel list");
        }
        List<IptvChannel> out = new ArrayList<>();
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) {
                continue;
            }
            String rawId = IptvChannel.str(item, "id").trim();
            String title = IptvChannel.str(item, "title").trim();
            if (rawId.isEmpty() || title.isEmpty()) {
                continue;
            }
            String group = firstGenre(item.optJSONArray("genres"));
            String logo = logo(item);
            out.add(new IptvChannel(source.id, rawId, String.valueOf(out.size() + 1), title,
                    group.isEmpty() ? "Live TV" : group, logo.isEmpty() ? null : logo, "", null, null, rawId,
                    false));
        }
        return out;
    }

    private Reply fetchChannels(String token) throws IOException {
        Map<String, String> headers = baseApiHeaders();
        headers.put("x-access-token", token);
        return call("GET", endpoints.channels, headers, null);
    }

    private static String firstGenre(JSONArray genres) {
        for (int i = 0; genres != null && i < genres.length(); i++) {
            JSONObject g = genres.optJSONObject(i);
            if (g == null) {
                continue;
            }
            String value = IptvChannel.str(g, "value").trim();
            if (value.isEmpty()) {
                value = IptvChannel.str(g, "id").trim();
            }
            if (!value.isEmpty()) {
                return value;
            }
        }
        return "";
    }

    private String logo(JSONObject item) {
        String base = endpoints.imageBase.endsWith("/") ? endpoints.imageBase : endpoints.imageBase + "/";
        String squareBase = base.replace("w_360,h_203,c_scale,", "w_256,h_256,c_fit,");
        JSONObject image = item.optJSONObject("image");
        String[][] variants = {
                {"square", image == null ? "" : IptvChannel.str(image, "square"), squareBase},
                {"channel_square", image == null ? "" : IptvChannel.str(image, "channel_square"), squareBase},
                {"channel_list", image == null ? "" : IptvChannel.str(image, "channel_list"), base},
                {"channel_web", image == null ? "" : IptvChannel.str(image, "channel_web"), base},
        };
        String id = IptvChannel.str(item, "id");
        for (String[] variant : variants) {
            String file = imageFile(variant[1]);
            if (!file.isEmpty()) {
                return variant[2] + id + "/" + variant[0] + "/" + file;
            }
        }
        String listImage = IptvChannel.str(item, "list_image").trim();
        return listImage.isEmpty() ? "" : base + id + "/list/" + listImage;
    }

    private static String imageFile(String name) {
        String file = name.trim();
        if (file.isEmpty()) {
            return "";
        }
        String lower = file.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".webp")) {
            return file;
        }
        return file + ".png";
    }

    // --- Playback --------------------------------------------------------------------------------

    @Override
    public IptvStream resolve(IptvSource source, OttSession session, IptvChannel channel) throws IOException {
        String rawId = rawId(channel.id);
        if (rawId.isEmpty()) {
            throw new IOException("This ZEE5 channel has no id");
        }
        if (!accessToken(session).isEmpty()) {
            ensureFresh(session, false);
        }
        String streamUrl = playbackUrl(rawId, session, 0);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("User-Agent", ANDROID_UA);
        headers.put("Accept", "*/*");
        Map<String, String> props = new LinkedHashMap<>();
        props.put("inputstream.adaptive.manifest_type", "hls");
        return new IptvStream(channel, streamUrl, headers, props);
    }

    private String playbackUrl(String rawId, OttSession session, int attempt) throws IOException {
        String platform = platformToken(false);
        String device = deviceId(session);
        String access = accessToken(session);
        String userType = access.isEmpty() ? "guest" : userType(access);

        JSONObject capabilities = capabilities(device);
        String dd = Base64.getEncoder().encodeToString(capabilities.toString().getBytes(StandardCharsets.UTF_8));
        JSONObject body = new JSONObject();
        try {
            body.put("x-access-token", platform);
            body.put("X-Z5-Guest-Token", device);
            body.put("x-dd-token", dd);
        } catch (JSONException e) {
            throw new IOException("Could not prepare the ZEE5 playback request");
        }

        StringBuilder url = new StringBuilder(endpoints.playback);
        url.append(endpoints.playback.contains("?") ? "&" : "?").append("channel_id=").append(enc(rawId))
                .append("&device_id=").append(enc(device))
                .append("&platform_name=android_mobile&translation=en&user_language=en&country=IN&state=")
                .append("&app_version=39.65.2&user_type=").append(enc(userType))
                .append("&check_parental_control=false&version=15");

        Map<String, String> headers = baseApiHeaders();
        headers.put("Content-Type", "application/json");
        if (!access.isEmpty()) {
            headers.put("Authorization", "Bearer " + access);
        }
        Reply r = call("POST", url.toString(), headers, body.toString());
        JSONObject o = json(r.body);
        String errorCode = o == null ? "" : IptvChannel.str(o, "error_code").trim();
        String errorMsg = o == null ? "" : IptvChannel.str(o, "error_msg").trim();
        String lowerMsg = errorMsg.toLowerCase(Locale.ROOT);

        if (attempt == 0 && (r.code == 401 || r.code == 403
                || (!errorCode.isEmpty() && lowerMsg.contains("token")))) {
            invalidatePlatformToken();
            if (!access.isEmpty()) {
                try {
                    ensureFresh(session, true);
                } catch (IOException ignored) {
                    // The retry reports the real refusal.
                }
            }
            return playbackUrl(rawId, session, 1);
        }
        if ("3804".equals(errorCode) || lowerMsg.contains("subscription") || lowerMsg.contains("purchase")) {
            throw new IOException("This channel needs a ZEE5 subscription. Sign in with a ZEE5 plan in Settings >"
                    + " TV providers.");
        }
        if (access.isEmpty() && (r.code == 401 || r.code == 403)) {
            throw new IOException("Sign in to ZEE5 in Settings > TV providers to play this channel");
        }
        if (r.code != 200 || !errorCode.isEmpty()) {
            String why = errorMsg.isEmpty() ? errorCode : errorMsg;
            throw new IOException(usable(why) ? "ZEE5 can't play this channel: " + why
                    : "ZEE5 can't play this channel now (HTTP " + r.code + ")");
        }
        JSONObject keyOs = o == null ? null : o.optJSONObject("keyOsDetails");
        JSONObject asset = o == null ? null : o.optJSONObject("assetDetails");
        String stream = keyOs == null ? "" : IptvChannel.str(keyOs, "video_token").trim();
        if (stream.isEmpty() && asset != null) {
            String candidate = IptvChannel.str(asset, "hls_url").trim();
            if (candidate.startsWith("http://") || candidate.startsWith("https://")) {
                stream = candidate;
            }
        }
        if (stream.isEmpty() || !(stream.startsWith("http://") || stream.startsWith("https://"))) {
            throw new IOException("ZEE5 didn't return a playable stream for this channel");
        }
        return stream;
    }

    private static JSONObject capabilities(String deviceId) throws IOException {
        try {
            JSONObject caps = new JSONObject();
            caps.put("schema_version", "1");
            caps.put("os_name", "Android OS");
            caps.put("os_version", "16");
            caps.put("platform_name", "android");
            caps.put("platform_version", "36");
            caps.put("device_name", "Nothing A015");
            caps.put("app_device_id", deviceId);
            caps.put("app_name", "android_app");
            caps.put("app_version", "39.65.2");
            JSONObject player = new JSONObject();
            player.put("audio_channel", new JSONArray(Collections.singletonList("STEREO")));
            player.put("video_codec", new JSONArray(java.util.Arrays.asList("H264", "HEVC")));
            player.put("container", new JSONArray(java.util.Arrays.asList("FMP4", "MATROSKA", "TS", "WEBM")));
            player.put("package", new JSONArray(java.util.Arrays.asList("DASH", "HLS", "MSS")));
            player.put("resolution", new JSONArray(java.util.Arrays.asList("SD", "HD", "FHD")));
            player.put("dynamic_range", new JSONArray(Collections.singletonList("SDR")));
            caps.put("player_capability", player);
            JSONObject security = new JSONObject();
            security.put("drm_encryption", new JSONArray(java.util.Arrays.asList("WIDEVINE_AES_CBCS",
                    "WIDEVINE_AES_CTR")));
            security.put("widevine_security_level", new JSONArray(Collections.singletonList("L3")));
            security.put("hdcp_version", new JSONArray(Collections.singletonList("Unprotected")));
            caps.put("security_capability", security);
            return caps;
        } catch (JSONException e) {
            throw new IOException("Could not prepare the ZEE5 playback request");
        }
    }

    private static String userType(String access) {
        try {
            String payload = access.split("\\.")[1];
            byte[] raw = Base64.getUrlDecoder().decode(pad(payload));
            JSONObject claims = new JSONObject(new String(raw, StandardCharsets.UTF_8));
            String type = IptvChannel.str(claims, "user_type").trim().toLowerCase(Locale.ROOT);
            if (!type.isEmpty()) {
                return type;
            }
        } catch (RuntimeException | JSONException ignored) {
            // Fall through to the reference default.
        }
        return "registered";
    }

    // --- Programme guide -------------------------------------------------------------------------

    @Override
    public int catchupDays(IptvSource source, IptvChannel channel) {
        return 0;
    }

    @Override
    public List<Programme> programmes(IptvSource source, OttSession session, IptvChannel channel, long dayStart)
            throws IOException {
        String raw = rawId(channel.id);
        if (raw.isEmpty()) {
            return Collections.emptyList();
        }
        LocalDate day = LocalDate.ofInstant(Instant.ofEpochMilli(dayStart), IST);
        LocalDate today = LocalDate.now(IST);
        long offset = java.time.temporal.ChronoUnit.DAYS.between(today, day);
        String url = endpoints.epg + (endpoints.epg.contains("?") ? "&" : "?") + "channels=" + enc(raw)
                + "&start=" + offset + "&end=" + offset + "&page_size=500&country=IN&translation=en";
        Reply r = apiRequest("GET", url, null, null);
        if (r.code != 200) {
            throw new IptvHttp.HttpError(r.code, "ZEE5 guide: " + IptvHttp.statusText(r.code));
        }
        JSONObject o = json(r.body);
        JSONArray items = o == null ? null : o.optJSONArray("items");
        if (items == null) {
            return Collections.emptyList();
        }
        List<Programme> out = new ArrayList<>();
        for (int i = 0; i < items.length(); i++) {
            JSONObject block = items.optJSONObject(i);
            JSONArray programs = block == null ? null : block.optJSONArray("items");
            for (int j = 0; programs != null && j < programs.length(); j++) {
                JSONObject p = programs.optJSONObject(j);
                if (p == null) {
                    continue;
                }
                long start = epgTime(IptvChannel.str(p, "start_time"));
                long end = epgTime(IptvChannel.str(p, "end_time"));
                if (start <= 0 || end <= start || end <= dayStart || start >= dayStart + DAY_MS) {
                    continue;
                }
                String title = IptvChannel.str(p, "title").trim();
                String description = IptvChannel.str(p, "description").trim();
                out.add(new Programme(title.isEmpty() ? "Programme" : title, description, start, end, false,
                        IptvChannel.str(p, "id")));
            }
        }
        out.sort((a, b) -> Long.compare(a.start, b.start));
        return out;
    }

    static long epgTime(String value) {
        String s = value == null ? "" : value.trim();
        if (s.isEmpty()) {
            return 0;
        }
        try {
            return Instant.parse(s).toEpochMilli();
        } catch (DateTimeParseException ignored) {
            // Next.
        }
        try {
            return OffsetDateTime.parse(s, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant().toEpochMilli();
        } catch (DateTimeParseException ignored) {
            // Next.
        }
        String local = s.replace(' ', 'T');
        try {
            return LocalDateTime.parse(local, DateTimeFormatter.ISO_LOCAL_DATE_TIME).atZone(IST).toInstant()
                    .toEpochMilli();
        } catch (DateTimeParseException ignored) {
            // Not a date.
        }
        return 0;
    }

    // --- Requests --------------------------------------------------------------------------------

    private Reply authRequest(String method, String url, String body, OttSession session) throws IOException {
        String device = deviceId(session);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Accept", "application/json");
        headers.put("Origin", ORIGIN);
        headers.put("Referer", REFERER);
        headers.put("User-Agent", DESKTOP_UA);
        headers.put("device_id", device);
        headers.put("x-z5-guest-token", device);
        headers.put("esk", esk(device));
        if (body != null) {
            headers.put("Content-Type", "application/json");
        }
        return call(method, url, headers, body);
    }

    private Map<String, String> baseApiHeaders() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Accept", "application/json");
        headers.put("User-Agent", ANDROID_UA);
        return headers;
    }

    private Reply apiRequest(String method, String url, Map<String, String> extra, String body) throws IOException {
        Map<String, String> headers = baseApiHeaders();
        if (extra != null) {
            headers.putAll(extra);
        }
        if (body != null) {
            headers.put("Content-Type", "application/json");
        }
        return call(method, url, headers, body);
    }

    private static Reply call(String method, String url, Map<String, String> headers, String body)
            throws IOException {
        URL current = new URL(url);
        String sendMethod = method;
        String sendBody = body;
        for (int hop = 0; hop <= 5; hop++) {
            HttpURLConnection c = (HttpURLConnection) current.openConnection();
            try {
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(CONNECT_MS);
                c.setReadTimeout(TIMEOUT_MS);
                c.setUseCaches(false);
                c.setRequestMethod(sendMethod);
                for (Map.Entry<String, String> h : headers.entrySet()) {
                    if (hop > 0 && (h.getKey().equalsIgnoreCase("Authorization")
                            || h.getKey().equalsIgnoreCase("x-access-token"))) {
                        continue;
                    }
                    c.setRequestProperty(h.getKey(), h.getValue());
                }
                if (sendBody != null && !sendMethod.equals("GET")) {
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
                            headers = withoutCredentials(headers);
                        }
                        if (code == 303 || (code == 302 && !sendMethod.equals("GET"))) {
                            sendMethod = "GET";
                            sendBody = null;
                        }
                        current = next;
                        continue;
                    }
                }
                InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
                String text = in == null ? "" : IptvHttp.readAll(IptvHttp.decode(IptvHttp.unpack(in)), MAX_CHARS);
                return new Reply(code, text);
            } finally {
                c.disconnect();
            }
        }
        throw new IOException("Too many redirects from ZEE5");
    }

    private static Map<String, String> withoutCredentials(Map<String, String> headers) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> h : headers.entrySet()) {
            String k = h.getKey().toLowerCase(Locale.ROOT);
            if (!k.equals("authorization") && !k.equals("x-access-token") && !k.equals("device_id")
                    && !k.equals("x-z5-guest-token") && !k.equals("esk")) {
                out.put(h.getKey(), h.getValue());
            }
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
        String msg = o == null ? "" : IptvChannel.str(o, "message").trim();
        if (msg.isEmpty() && o != null) {
            msg = IptvChannel.str(o, "error_msg").trim();
        }
        if (usable(msg)) {
            return new IOException("ZEE5: " + msg);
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

    static Identifier normalize(String raw) throws IOException {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) {
            throw new IOException("Enter your ZEE5 mobile number or email");
        }
        if (s.indexOf('@') >= 0) {
            if (!EMAIL.matcher(s).matches()) {
                throw new IOException("Enter a valid email address for ZEE5");
            }
            return new Identifier("email", s);
        }
        StringBuilder digits = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch >= '0' && ch <= '9') {
                digits.append(ch);
            } else if (ch == '+' || ch == '-' || ch == ' ' || ch == '(' || ch == ')') {
                // Allowed separators.
            } else {
                throw new IOException("Enter a 10-digit mobile number or email for ZEE5");
            }
        }
        String clean = digits.toString();
        if (clean.length() == 10) {
            clean = "91" + clean;
        }
        if (clean.length() < 10 || clean.length() > 15) {
            throw new IOException("Enter a 10-digit mobile number or email for ZEE5");
        }
        return new Identifier("phoneno", clean);
    }

    private static String accessToken(OttSession session) {
        String value = session.get("accessToken").trim();
        if (value.regionMatches(true, 0, "bearer ", 0, 7)) {
            value = value.substring(7).trim();
        }
        return value;
    }

    private static String deviceId(OttSession session) {
        synchronized (session) {
            String id = session.get("deviceId");
            if (id.isEmpty()) {
                id = java.util.UUID.randomUUID().toString();
                session.put("deviceId", id);
            }
            return id;
        }
    }

    private static String esk(String deviceId) {
        String raw = deviceId + ESK_SECRET + System.currentTimeMillis();
        return Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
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

    private static String rawId(String id) {
        String s = id == null ? "" : id.trim();
        return s.startsWith("zee5_") ? s.substring(5) : s;
    }

    private static String enc(String s) {
        try {
            return java.net.URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }
}
