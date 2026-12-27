package dev.tvhome;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Plays IPTV channels: the entry point the channel browser, Home and the assistant call. The
 * built-in player takes what Android's MediaPlayer can play with the source's headers; other
 * streams go to VLC or Kodi. chain() holds the rules for which player gets a stream (DASH and DRM
 * to Kodi, UDP and RTMP to VLC, the rest built in with VLC and Kodi behind it), and the player
 * remembers per channel when the built-in one could not play it, so the next tune goes straight on.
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
        Intent intent = new Intent(c, IptvPlayerActivity.class)
                .putExtra(IptvPlayerActivity.EXTRA_KEY, channel.key());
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
     * DRM always goes to Kodi and the built-in setting can't keep a stream MediaPlayer can't open.
     */
    static List<String> chain(Context c, IptvStream stream, IptvSource source) {
        List<String> auto = autoChain(stream);
        String forced = source == null ? IptvSource.PLAYER_AUTO : source.player;
        if (isDrm(stream) || KODI.equals(forced)) {
            return Collections.singletonList(KODI);
        }
        if (VLC.equals(forced)) {
            return Collections.singletonList(VLC);
        }
        if (BUILTIN.equals(forced) && auto.contains(BUILTIN)) {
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
            return Collections.singletonList(KODI);
        }
        if (isDash(stream) || isSmooth(stream)) {
            return Arrays.asList(KODI, VLC);
        }
        if (EXTERNAL_SCHEMES.contains(scheme(stream.url))) {
            return Arrays.asList(VLC, KODI);
        }
        if (wantsInputstream(stream)) {
            return Arrays.asList(KODI, BUILTIN, VLC);
        }
        return needsKodiHeaders(stream) ? Arrays.asList(BUILTIN, KODI, VLC) : Arrays.asList(BUILTIN, VLC, KODI);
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

    /** The player that worked for this channel after the built-in one could not, or null. */
    static String remembered(Context c, String key) {
        return prefs(c).getString(key, null);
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
