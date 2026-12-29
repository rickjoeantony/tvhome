package dev.tvhome;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.MediaDrm;
import android.net.Uri;

import java.util.UUID;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Plays IPTV channels: the entry point the channel browser, Home and the assistant call. The
 * built-in player uses ExoPlayer (HLS, DASH, progressive and Widevine/ClearKey) with MediaPlayer as
 * its fallback; other streams go to VLC or Kodi. chain() holds the rules for which player gets a
 * stream (DASH and supported DRM first built in with Kodi behind it, Smooth Streaming to Kodi, UDP
 * and RTMP to VLC), and the player remembers per channel when the built-in one could not play it,
 * so the next tune goes straight on. It also opens catch-up programmes from the guide.
 */
final class IptvPlayer {

    static final String BUILTIN = IptvSource.PLAYER_BUILTIN, VLC = IptvSource.PLAYER_VLC,
            KODI = IptvSource.PLAYER_KODI;
    /** Schemes MediaPlayer has no source for; on this box only VLC opens them. */
    private static final List<String> EXTERNAL_SCHEMES = Arrays.asList("udp", "rtp", "rtmp", "rtmps",
            "rtmpe", "rtmpt", "rtmpte", "mms", "mmsh", "mmst", "srt");
    /** Request headers VLC can't send (it has only http-user-agent and http-referrer) are any others. */
    private static final List<String> VLC_HEADERS = Arrays.asList("user-agent", "referer", "accept",
            "accept-language", "connection", "icy-metadata");
    private static final String PREFS = "iptv_player";

    private static List<IptvChannel> zapList;
    private static String zapKey;

    private IptvPlayer() {
    }

    /** Starts playing channel full screen; channel up and down move within its source and group. */
    static void play(Context c, IptvChannel channel) {
        play(c, channel, null);
    }

    /**
     * As play(c, channel), with channel up and down moving through zapList (the list the user
     * picked it from, in its order) instead of the channel's group.
     */
    static void play(Context c, IptvChannel channel, List<IptvChannel> zapList) {
        synchronized (IptvPlayer.class) {
            IptvPlayer.zapList = zapList == null ? null : new ArrayList<>(zapList);
            zapKey = channel.key();
        }
        open(c, channel.key());
    }

    /**
     * Plays the channel with this IptvChannel.key() (TuneHistory's recall). The player looks it
     * up, off the main thread if its source isn't read yet, and says so if it has gone.
     */
    static void play(Context c, String key) {
        synchronized (IptvPlayer.class) {
            zapList = null;
            zapKey = null;
        }
        open(c, key);
    }

    private static void open(Context c, String key) {
        Intent intent = new Intent(c, IptvPlayerActivity.class).putExtra(IptvPlayerActivity.EXTRA_KEY, key);
        if (!(c instanceof Activity)) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }
        c.startActivity(intent);
    }

    /** Opens channel playing programme from the guide (its start and end in milliseconds). */
    static void playCatchup(Context c, IptvChannel channel, Programme programme) {
        synchronized (IptvPlayer.class) {
            zapList = null;
            zapKey = null;
        }
        Intent intent = new Intent(c, IptvPlayerActivity.class)
                .putExtra(IptvPlayerActivity.EXTRA_KEY, channel.key())
                .putExtra(IptvPlayerActivity.EXTRA_CATCHUP_START, programme.start)
                .putExtra(IptvPlayerActivity.EXTRA_CATCHUP_END, programme.end)
                .putExtra(IptvPlayerActivity.EXTRA_CATCHUP_TITLE, programme.title);
        if (!(c instanceof Activity)) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }
        c.startActivity(intent);
    }

    /** The list play() was given for key, once; null when there was none or after process death. */
    static synchronized List<IptvChannel> takeZapList(String key) {
        List<IptvChannel> list = key.equals(zapKey) ? zapList : null;
        zapList = null;
        zapKey = null;
        return list;
    }

    // --- Which player ----------------------------------------------------------------------------

    /**
     * The players to try for stream, in order: the built-in one fails over to the next, an external
     * one is the last stop when it's installed. Follows the source's player setting, except that
     * Kodi and VLC as a forced player always win, and a forced built-in only applies when the
     * built-in player can take the stream at all.
     */
    static List<String> chain(Context c, IptvStream stream, IptvSource source) {
        resetPlayerHintsOnce(c);
        List<String> auto = autoChain(stream);
        String forced = source == null ? IptvSource.PLAYER_AUTO : source.player;
        if (KODI.equals(forced)) {
            return Collections.singletonList(KODI);
        }
        if (VLC.equals(forced)) {
            return Collections.singletonList(VLC);
        }
        if (BUILTIN.equals(forced) && auto.contains(BUILTIN)) {
            return Collections.singletonList(BUILTIN);
        }
        if (source != null && source.isProvider() && auto.contains(BUILTIN)) {
            // A TV provider's stream needs its session: CDN cookies (Tata Play), licence headers and
            // tokens that only the built-in player carries, so Kodi and VLC would open it and fail.
            // Options still offers them by hand; a remembered one from an earlier failure is ignored.
            return Collections.singletonList(BUILTIN);
        }
        String known = remembered(c, stream.channel.key());
        List<String> chain = new ArrayList<>(auto);
        if (known != null && chain.remove(known)) {
            chain.add(0, known);
        }
        return chain;
    }

    private static List<String> autoChain(IptvStream stream) {
        if (isDrm(stream)) {
            // ExoPlayer plays Widevine and ClearKey; other DRM systems only Kodi knows.
            return drmKind(stream) != null && drmSupported(stream)
                    ? Arrays.asList(BUILTIN, KODI, VLC)
                    : Arrays.asList(KODI, BUILTIN, VLC);
        }
        if (isSmooth(stream)) {
            return Arrays.asList(KODI, VLC);
        }
        if (isDash(stream)) {
            return Arrays.asList(BUILTIN, KODI, VLC);
        }
        if (EXTERNAL_SCHEMES.contains(scheme(stream.url))) {
            return Arrays.asList(VLC, KODI);
        }
        return Arrays.asList(BUILTIN, VLC, KODI);
    }

    /** Why a stream needs an external player, for "This channel needs Kodi (DRM)"; null if it doesn't. */
    static String reason(IptvStream stream) {
        if (isDrm(stream)) {
            return "DRM";
        }
        if (isDash(stream)) {
            return "DASH";
        }
        if (isSmooth(stream)) {
            return "Smooth Streaming";
        }
        String scheme = scheme(stream.url);
        return EXTERNAL_SCHEMES.contains(scheme) ? scheme.toUpperCase(Locale.ROOT) : null;
    }

    /** One-time cleanup after the Widevine cookie fix: earlier failures left Kodi/MediaPlayer hints. */
    private static void resetPlayerHintsOnce(Context c) {
        SharedPreferences p = prefs(c);
        if (p.getBoolean("playerHintsReset", false)) {
            return;
        }
        SharedPreferences.Editor editor = p.edit();
        for (String key : new ArrayList<>(p.getAll().keySet())) {
            Object value = p.getAll().get(key);
            if (key.startsWith("engine:") || KODI.equals(value) || VLC.equals(value)
                    || BUILTIN.equals(value)) {
                editor.remove(key);
            }
        }
        editor.putBoolean("playerHintsReset", true).apply();
    }

    /** The player that worked for this channel after the built-in one could not, or null. */
    static String remembered(Context c, String key) {
        return prefs(c).getString(key, null);
    }

    /** The built-in engine that worked last for this channel ("mp" after ExoPlayer fell back), or null. */
    static String rememberedEngine(Context c, String key) {
        return prefs(c).getString("engine:" + key, null);
    }

    /** Remembers the built-in engine for the channel; "exo" (or null) clears the MediaPlayer hint. */
    static void rememberEngine(Context c, String key, String engine) {
        SharedPreferences.Editor editor = prefs(c).edit();
        if (engine == null || "exo".equals(engine)) {
            editor.remove("engine:" + key);
        } else {
            editor.putString("engine:" + key, engine);
        }
        editor.apply();
    }

    /** Remembers player for the channel; the built-in player clears it. */
    static void remember(Context c, String key, String player) {
        SharedPreferences.Editor editor = prefs(c).edit();
        if (player == null || BUILTIN.equals(player)) {
            editor.remove(key);
        } else {
            editor.putString(key, player);
        }
        editor.apply();
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // --- Stream types ----------------------------------------------------------------------------

    /** A licence, a key or a DRM system in the KODIPROPs (or the pipe's drmScheme). */
    static boolean isDrm(IptvStream stream) {
        Map<String, String> props = stream.props;
        String key = prop(props, "inputstream.adaptive.license_key");
        if (key == null) {
            key = prop(props, "drmlicense");
        }
        boolean hasKey = key != null && !key.equalsIgnoreCase("null") && !key.equalsIgnoreCase("null:null");
        return hasKey || prop(props, "inputstream.adaptive.license_type") != null
                || prop(props, "drmscheme") != null
                || prop(props, "inputstream.adaptive.drm_legacy") != null
                || prop(props, "inputstream.adaptive.drm") != null;
    }

    /**
     * "widevine" for Widevine, "clearkey" for ClearKey, null for DRM this player doesn't know
     * (PlayReady, Kodi's drm JSON, or nothing recognisable). Only ExoPlayer-backed systems count.
     */
    static String drmKind(IptvStream stream) {
        Map<String, String> props = stream.props;
        String legacy = prop(props, "inputstream.adaptive.drm_legacy");
        String type = prop(props, "inputstream.adaptive.license_type");
        if (type == null) {
            type = prop(props, "drmscheme");
        }
        String key = prop(props, "inputstream.adaptive.license_key");
        if (key == null) {
            key = prop(props, "drmlicense");
        }
        if (key != null && (key.equalsIgnoreCase("null") || key.equalsIgnoreCase("null:null"))) {
            key = null;
        }
        if (legacy != null) {
            String[] parts = legacy.split("\\|", -1);
            if (type == null && parts.length > 0) {
                type = parts[0];
            }
            if (key == null && parts.length > 1) {
                key = parts[1];
            }
        }
        if (prop(props, "inputstream.adaptive.drm") != null) {
            return null;
        }
        String t = type == null ? "" : type.toLowerCase(Locale.ROOT);
        if (t.contains("widevine")) {
            return "widevine";
        }
        if (t.contains("clearkey")) {
            return "clearkey";
        }
        if (!t.isEmpty()) {
            return null;
        }
        if (key == null || scheme(key).equals("http") || scheme(key).equals("https")) {
            return key == null ? null : "widevine";
        }
        return "clearkey";
    }

    /** True when this TV has the MediaDrm plugin for the stream's DRM (Widevine or ClearKey). */
    static boolean drmSupported(IptvStream stream) {
        String kind = drmKind(stream);
        if (kind == null) {
            return false;
        }
        try {
            return MediaDrm.isCryptoSchemeSupported("widevine".equals(kind)
                    ? C_WIDEVINE : C_CLEARKEY);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static final UUID C_WIDEVINE = new UUID(0xedef8ba979d64aceL,
            0xa3c827dcd51d21edL);
    private static final UUID C_CLEARKEY = new UUID(0xe2719d58a985b3c9L, 0x781ab030af78d30eL);

    static boolean isDash(IptvStream stream) {
        String path = path(stream.url);
        String type = manifestType(stream);
        return path.endsWith(".mpd") || type.contains("dash") || type.equals("mpd");
    }

    static boolean isSmooth(IptvStream stream) {
        String path = path(stream.url);
        String type = manifestType(stream);
        return path.contains(".ism/") || path.endsWith(".ism") || path.endsWith(".isml")
                || type.contains("sstr") || type.equals("ism");
    }

    /** HLS by URL ("m3u8" anywhere, as MediaPlayer itself decides) or by the declared type. */
    static boolean isHls(IptvStream stream) {
        String type = manifestType(stream);
        return stream.url.toLowerCase(Locale.ROOT).contains("m3u8") || type.contains("mpegurl")
                || type.equals("hls") || type.equals("m3u8");
    }

    /** KODIPROPs that ask for inputstream.adaptive: Kodi plays these with the stream's own settings. */
    static boolean wantsInputstream(IptvStream stream) {
        for (Map.Entry<String, String> prop : stream.props.entrySet()) {
            String key = prop.getKey().toLowerCase(Locale.ROOT);
            if (key.startsWith("inputstream.adaptive.")
                    || (key.startsWith("inputstream") && "inputstream.adaptive".equalsIgnoreCase(prop.getValue().trim()))) {
                return true;
            }
        }
        return false;
    }

    /** Headers beyond User-Agent and Referer: Kodi can send them, VLC can't. */
    static boolean needsKodiHeaders(IptvStream stream) {
        for (String name : stream.headers.keySet()) {
            if (!VLC_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    /** "mimetype" or manifest_type, lower case; "" when neither is set. */
    private static String manifestType(IptvStream stream) {
        String type = prop(stream.props, "mimetype");
        if (type == null) {
            type = prop(stream.props, "inputstream.adaptive.manifest_type");
        }
        return type == null ? "" : type.toLowerCase(Locale.ROOT);
    }

    /** props[key] matched without case, trimmed; null when missing or blank. */
    static String prop(Map<String, String> props, String key) {
        for (Map.Entry<String, String> prop : props.entrySet()) {
            if (prop.getKey().equalsIgnoreCase(key) && prop.getValue() != null) {
                String value = prop.getValue().trim();
                return value.isEmpty() ? null : value;
            }
        }
        return null;
    }

    /** headers[name] matched without case; null when missing. */
    static String header(Map<String, String> headers, String name) {
        for (Map.Entry<String, String> header : headers.entrySet()) {
            if (header.getKey().equalsIgnoreCase(name)) {
                return header.getValue();
            }
        }
        return null;
    }

    static String scheme(String url) {
        String scheme = Uri.parse(url).getScheme();
        return scheme == null ? "" : scheme.toLowerCase(Locale.ROOT);
    }

    private static String path(String url) {
        String path = Uri.parse(url).getPath();
        return path == null ? "" : path.toLowerCase(Locale.ROOT);
    }
}
