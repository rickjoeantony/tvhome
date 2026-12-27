package dev.tvhome;

import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.net.Uri;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Hands a stream to VLC or Kodi with as much of its HTTP identity as each can take. VLC has no
 * headers extra, so a User-Agent or Referer goes in a one-entry .m3u with EXTVLCOPT lines served
 * from LoopbackServer. Kodi takes any header after a "|" on the URL; DASH and DRM go in a .strm with
 * inputstream.adaptive KODIPROPs, rewriting the old license_type/license_key pairs (which Kodi 21
 * rejects) to drm_legacy.
 */
final class ExternalPlayers {

    static final String VLC_PACKAGE = "org.videolan.vlc";
    static final String KODI_PACKAGE = "org.xbmc.kodi";
    private static final String KODI_ACTIVITY = KODI_PACKAGE + ".Splash";
    /** KODIPROPs the .strm writes itself, or old-style DRM ones that can't be mixed with drm_legacy. */
    private static final List<String> REWRITTEN = Arrays.asList("inputstream", "inputstreamaddon",
            "inputstreamclass", "mimetype", "inputstream.adaptive.manifest_type",
            "inputstream.adaptive.license_type", "inputstream.adaptive.license_key",
            "inputstream.adaptive.license_data", "inputstream.adaptive.license_flags",
            "inputstream.adaptive.server_certificate", "inputstream.adaptive.drm_legacy",
            "inputstream.adaptive.stream_headers", "inputstream.adaptive.manifest_headers",
            "inputstream.adaptive.common_headers", "drmscheme", "drmlicense");

    private ExternalPlayers() {
    }

    static String name(String player) {
        return IptvPlayer.KODI.equals(player) ? "Kodi" : IptvPlayer.VLC.equals(player) ? "VLC" : "TV Home";
    }

    /** True when the player's app is installed and enabled. */
    static boolean installed(Context c, String player) {
        String pkg = IptvPlayer.KODI.equals(player) ? KODI_PACKAGE : IptvPlayer.VLC.equals(player) ? VLC_PACKAGE : null;
        if (pkg == null) {
            return false;
        }
        try {
            ApplicationInfo info = c.getPackageManager().getApplicationInfo(pkg, 0);
            return info.enabled;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    /** Opens stream in player (VLC or Kodi); false if it isn't installed or wouldn't start. */
    static boolean open(Context c, String player, IptvStream stream) {
        if (!installed(c, player)) {
            return false;
        }
        Intent intent = IptvPlayer.KODI.equals(player) ? kodi(stream) : vlc(c, stream);
        if (intent == null) {
            return false;
        }
        try {
            c.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            return false;
        }
    }

    // --- VLC -------------------------------------------------------------------------------------

    private static Intent vlc(Context c, IptvStream stream) {
        String ua = IptvPlayer.header(stream.headers, "User-Agent");
        String referer = IptvPlayer.header(stream.headers, "Referer");
        boolean http = isHttp(stream.url);
        // VLC's own User-Agent does as well as TV Home's default; only a chosen one needs the playlist.
        boolean options = http && (!isEmpty(referer)
                || (!isEmpty(ua) && !ua.equals(UserAgents.forTemplate(UserAgents.DEFAULT, null))));
        Uri data = Uri.parse(stream.url);
        if (options) {
            StringBuilder m3u = new StringBuilder("#EXTM3U\n#EXTINF:-1,").append(line(stream.channel.name)).append('\n');
            if (!isEmpty(ua)) {
                m3u.append("#EXTVLCOPT:http-user-agent=").append(line(ua)).append('\n');
            }
            if (!isEmpty(referer)) {
                m3u.append("#EXTVLCOPT:http-referrer=").append(line(referer)).append('\n');
            }
            m3u.append(line(stream.url)).append('\n');
            String url = LoopbackServer.serveText("v", ".m3u", m3u.toString());
            if (url != null) {
                data = Uri.parse(url);
            }
        }
        Intent intent = new Intent(Intent.ACTION_VIEW).setPackage(VLC_PACKAGE).putExtra("title", stream.channel.name);
        // VLC's udp, rtp and rtmp filters have no MIME type, so a typed intent would not match them.
        if (isHttp(data.toString())) {
            intent.setDataAndType(data, "video/*");
        } else {
            intent.setData(data);
        }
        return intent;
    }

    // --- Kodi ------------------------------------------------------------------------------------

    private static Intent kodi(IptvStream stream) {
        String target;
        if (IptvPlayer.isDrm(stream) || IptvPlayer.isDash(stream) || IptvPlayer.isSmooth(stream)
                || IptvPlayer.wantsInputstream(stream)) {
            target = LoopbackServer.serveText("k", ".strm", strm(stream));
            if (target == null) {
                return null;
            }
        } else if (isHttp(stream.url) && !stream.headers.isEmpty()) {
            target = stream.url + "|" + encodeHeaders(stream.headers);
        } else {
            target = stream.url;
        }
        // Kodi's filter matches video/* only, not the HLS types. Uri.parse keeps the "|" as is.
        return new Intent(Intent.ACTION_VIEW)
                .setComponent(new ComponentName(KODI_PACKAGE, KODI_ACTIVITY))
                .setDataAndType(Uri.parse(target), "video/*");
    }

    /** The .strm Kodi loads as a playlist: inputstream.adaptive props, then the manifest URL. */
    static String strm(IptvStream stream) {
        Map<String, String> headers = new LinkedHashMap<>();
        for (String name : new String[]{"inputstream.adaptive.common_headers",
                "inputstream.adaptive.manifest_headers", "inputstream.adaptive.stream_headers"}) {
            headers.putAll(decodeHeaders(IptvPlayer.prop(stream.props, name)));
        }
        putAllIgnoreCase(headers, stream.headers);
        String encoded = encodeHeaders(headers);

        StringBuilder out = new StringBuilder("#EXTM3U\n#EXTINF:-1,").append(line(stream.channel.name)).append('\n');
        out.append("#KODIPROP:inputstream=inputstream.adaptive\n");
        String mime = mimeType(stream);
        if (mime != null) {
            out.append("#KODIPROP:mimetype=").append(mime).append('\n');
        }
        if (!encoded.isEmpty()) {
            out.append("#KODIPROP:inputstream.adaptive.manifest_headers=").append(encoded).append('\n');
            out.append("#KODIPROP:inputstream.adaptive.stream_headers=").append(encoded).append('\n');
        }
        String drm = drmLegacy(stream.props, encoded);
        if (drm != null) {
            out.append("#KODIPROP:inputstream.adaptive.drm_legacy=").append(line(drm)).append('\n');
        }
        for (Map.Entry<String, String> prop : stream.props.entrySet()) {
            String key = prop.getKey().toLowerCase(Locale.ROOT);
            if (REWRITTEN.contains(key) || (drm != null && key.equals("inputstream.adaptive.drm"))) {
                continue;
            }
            out.append("#KODIPROP:").append(line(prop.getKey())).append('=').append(line(prop.getValue())).append('\n');
        }
        out.append(line(stream.url)).append('\n');
        return out.toString();
    }

    private static String mimeType(IptvStream stream) {
        if (IptvPlayer.isDash(stream)) {
            return "application/dash+xml";
        }
        if (IptvPlayer.isSmooth(stream)) {
            return "application/vnd.ms-sstr+xml";
        }
        if (IptvPlayer.isHls(stream)) {
            return "application/vnd.apple.mpegurl";
        }
        return IptvPlayer.prop(stream.props, "mimetype");
    }

    /**
     * inputstream.adaptive.drm_legacy for the stream's DRM props: kept as is when the playlist
     * already has it; built from license_type and license_key (or drmScheme and drmLicense)
     * otherwise, with ClearKey kid:key pairs as hex. Null without DRM, or with the Kodi 22 drm JSON.
     */
    static String drmLegacy(Map<String, String> props, String encodedHeaders) {
        String legacy = IptvPlayer.prop(props, "inputstream.adaptive.drm_legacy");
        if (legacy != null) {
            return legacy;
        }
        if (IptvPlayer.prop(props, "inputstream.adaptive.drm") != null) {
            return null;
        }
        String type = IptvPlayer.prop(props, "inputstream.adaptive.license_type");
        if (type == null) {
            type = IptvPlayer.prop(props, "drmscheme");
        }
        String key = IptvPlayer.prop(props, "inputstream.adaptive.license_key");
        if (key == null) {
            key = IptvPlayer.prop(props, "drmlicense");
        }
        if (key != null && (key.equalsIgnoreCase("null") || key.equalsIgnoreCase("null:null"))) {
            key = null;
        }
        if (type == null && key == null) {
            return null;
        }
        String system = keySystem(type, key);
        if (key == null) {
            return system;
        }
        if (system.equals("org.w3.clearkey")) {
            if (key.startsWith("{")) {
                if (key.contains("\"keys\"")) {
                    return system + "|data:application/json;base64,"
                            + Base64.getEncoder().encodeToString(key.getBytes(StandardCharsets.UTF_8));
                }
                String pairs = jsonPairs(key);
                return pairs.isEmpty() ? system : system + "|" + pairs;
            }
            if (isHttp(key)) {
                return system + "|" + key;
            }
            String pairs = clearKeyPairs(key);
            return pairs.isEmpty() ? system : system + "|" + pairs;
        }
        // Widevine or PlayReady: licence URL, then its request headers (Kodi's old "url|headers|..." form).
        String[] parts = key.split("\\|", -1);
        String headers = parts.length > 1 && !parts[1].isEmpty() ? parts[1] : encodedHeaders;
        return system + "|" + parts[0] + (headers.isEmpty() ? "" : "|" + headers);
    }

    private static String keySystem(String type, String key) {
        String t = type == null ? "" : type.toLowerCase(Locale.ROOT);
        if (t.contains("widevine")) {
            return "com.widevine.alpha";
        }
        if (t.contains("playready")) {
            return "com.microsoft.playready";
        }
        if (t.contains("clearkey")) {
            return "org.w3.clearkey";
        }
        if (!t.isEmpty()) {
            return type;
        }
        return key != null && !isHttp(key) ? "org.w3.clearkey" : "com.widevine.alpha";
    }

    /** "kid:key,kid:key" with each side as 32 hex digits, de-duplicated; malformed pairs dropped. */
    static String clearKeyPairs(String value) {
        Set<String> pairs = new LinkedHashSet<>();
        for (String pair : value.split(",")) {
            String[] sides = pair.trim().split(":");
            if (sides.length != 2) {
                continue;
            }
            String kid = hexKey(sides[0]);
            String key = hexKey(sides[1]);
            if (kid != null && key != null) {
                pairs.add(kid + ":" + key);
            }
        }
        return String.join(",", pairs);
    }

    private static String jsonPairs(String json) {
        try {
            JSONObject object = new JSONObject(json);
            StringBuilder pairs = new StringBuilder();
            for (Iterator<String> it = object.keys(); it.hasNext(); ) {
                String kid = it.next();
                pairs.append(pairs.length() == 0 ? "" : ",").append(kid).append(':').append(object.optString(kid));
            }
            return clearKeyPairs(pairs.toString());
        } catch (JSONException e) {
            return "";
        }
    }

    /** A 16-byte key as lower-case hex, from 32 hex digits or 22 base64url characters; null otherwise. */
    private static String hexKey(String side) {
        String s = side.trim();
        if (s.matches("[0-9a-fA-F]{32}")) {
            return s.toLowerCase(Locale.ROOT);
        }
        if (s.matches("[A-Za-z0-9_-]{22}")) {
            byte[] bytes = Base64.getUrlDecoder().decode(s);
            StringBuilder hex = new StringBuilder(32);
            for (byte b : bytes) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        }
        return null;
    }

    // --- Helpers ---------------------------------------------------------------------------------

    /** "Name=value&Name=value" with URL-encoded values (%20 for spaces), as Kodi decodes them. */
    static String encodeHeaders(Map<String, String> headers) {
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, String> header : headers.entrySet()) {
            if (header.getValue() == null) {
                continue;
            }
            out.append(out.length() == 0 ? "" : "&").append(encode(header.getKey())).append('=')
                    .append(encode(header.getValue()));
        }
        return out.toString();
    }

    private static Map<String, String> decodeHeaders(String encoded) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (encoded == null) {
            return headers;
        }
        for (String item : encoded.split("&")) {
            int eq = item.indexOf('=');
            if (eq > 0) {
                headers.put(Uri.decode(item.substring(0, eq)), Uri.decode(item.substring(eq + 1)));
            }
        }
        return headers;
    }

    private static void putAllIgnoreCase(Map<String, String> into, Map<String, String> from) {
        for (Map.Entry<String, String> header : from.entrySet()) {
            into.keySet().removeIf(name -> name.equalsIgnoreCase(header.getKey()));
            into.put(header.getKey(), header.getValue());
        }
    }

    private static String encode(String value) {
        try {
            return URLEncoder.encode(value, "UTF-8").replace("+", "%20");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e); // UTF-8 always exists
        }
    }

    /** One playlist line: a value with a line break would end the entry early. */
    private static String line(String value) {
        return value == null ? "" : value.replace('\r', ' ').replace('\n', ' ');
    }

    static boolean isHttp(String url) {
        String scheme = IptvPlayer.scheme(url);
        return scheme.equals("http") || scheme.equals("https");
    }

    private static boolean isEmpty(String value) {
        return value == null || value.trim().isEmpty();
    }
}
