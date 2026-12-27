package dev.tvhome;

import android.os.Build;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * User-Agent templates for IPTV sources: providers often allow only the players they support,
 * so a source can pretend to be TiviMate, OTT Navigator, Kodi and so on, or send its own string.
 * The strings are the ones those apps were seen sending (research-m3u.md section 6), filled in
 * with this box's Android version and model.
 */
final class UserAgents {

    static final String DEFAULT = "default", CUSTOM = "custom", MAG = "mag";
    static final String[] IDS = {DEFAULT, "tivimate", "ottnav", "sparkle", "authoiptv", "kodi", "nsplayer",
            "vlc", "smarters", "exoplayer", MAG, "chrome", "jiotv", CUSTOM};
    static final String[] NAMES = {"TV Home", "TiviMate", "OTT Navigator", "Sparkle TV", "AuthoIPTV", "Kodi",
            "NS Player", "VLC", "IPTV Smarters", "ExoPlayer", "MAG box", "Chrome", "JioTV", "Custom"};

    /** What a MAG box sends; Stalker portals expect it together with MAG_X_USER_AGENT. */
    static final String MAG_UA = "Mozilla/5.0 (QtEmbedded; U; Linux; C) AppleWebKit/533.3 (KHTML, like Gecko) "
            + "MAG200 stbapp ver: 2 rev: 250 Safari/533.3";
    static final String MAG_X_USER_AGENT = "Model: MAG250; Link: WiFi";
    /** The string AuthoIPTV's developer published for providers to allow. */
    private static final String AUTHO = "AuthoIPTV (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) autho-iptv/0.5.4-beta.1 Electron/34.4.0";
    private static final String CHROME = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/159.0.0.0 Safari/537.36";

    /** OTT Navigator's per-install id; IptvStore sets a random one kept in its preferences. */
    static volatile String installId;

    private UserAgents() {
    }

    /** The User-Agent for a template id; custom returns custom, unknown ids the default. */
    static String forTemplate(String id, String custom) {
        return template(id, custom, false);
    }

    /** As forTemplate, for the stream itself: OTT Navigator sends a different string there. */
    static String forStream(String id, String custom) {
        return template(id, custom, true);
    }

    /**
     * The source's own headers, lowest priority first: its User-Agent (plus X-User-Agent for the
     * MAG template), Referer, Origin, then its extra headers.
     */
    static Map<String, String> sourceHeaders(IptvSource s, boolean stream) {
        Map<String, String> h = new LinkedHashMap<>();
        IptvHttp.putHeader(h, "User-Agent", stream ? forStream(s.uaTemplate, s.userAgent)
                : forTemplate(s.uaTemplate, s.userAgent));
        if (MAG.equals(s.uaTemplate)) {
            IptvHttp.putHeader(h, "X-User-Agent", MAG_X_USER_AGENT);
        }
        IptvHttp.putHeader(h, "Referer", s.referer);
        IptvHttp.putHeader(h, "Origin", s.origin);
        IptvHttp.putHeaders(h, s.extraHeaders);
        return h;
    }

    private static String template(String id, String custom, boolean stream) {
        String rel = release();
        switch (id == null ? DEFAULT : id) {
            case CUSTOM:
                return custom == null || custom.trim().isEmpty() ? template(DEFAULT, null, stream) : custom.trim();
            case "tivimate":
                return "TiviMate/5.3.3 (Android " + rel + ")";
            case "ottnav":
                return stream ? "OTT Navigator/1.7.6.1 (Linux;Android " + rel + "; " + installId() + ") ExoPlayerLib/2.15.1"
                        : "OTT Navigator/1.7.6.1 (Linux;Android " + rel + "; " + Locale.getDefault().getLanguage()
                        + "; " + installId() + ")";
            case "sparkle":
                return "SparkleTV/2.1.3 (" + text(Build.MODEL, "Android TV") + ", Android " + rel + ")";
            case "authoiptv":
                return AUTHO;
            case "kodi":
                return kodi(rel);
            case "vlc":
                return "VLC/3.0.24 LibVLC/3.0.24";
            case "smarters":
                return "IPTVSmartersPlayer";
            case "exoplayer":
                return "ExoPlayerLib/2.19.1 (Linux;Android " + rel + ") ExoPlayerLib/2.19.1";
            case MAG:
                return MAG_UA;
            case "chrome":
                return CHROME;
            case "jiotv":
                return "plaYtv/7.1.8 (Linux;Android " + rel + ") ExoPlayerLib/2.11.7";
            case "nsplayer":
                // NS Player's own string was never published; its playlists set one per channel.
            default:
                return "TVHome/2.22 (Linux; Android " + rel + ")";
        }
    }

    /** What Kodi's CSysInfo::GetUserAgent builds on an Android TV box. */
    private static String kodi(String rel) {
        String[] parts = rel.split("\\.");
        String rel3 = parts.length >= 3 ? rel : parts.length == 2 ? rel + ".0" : rel + ".0.0";
        String rel3m = rel3.endsWith(".0") ? rel3.substring(0, rel3.length() - 2) : rel3;
        String arch = text(System.getProperty("os.arch"), "aarch64");
        return "Kodi/21.3 (Linux; Android " + rel3m + "; " + text(Build.MODEL, "Android TV") + " Build/"
                + text(Build.ID, "UP1A") + ") Android TV/" + rel3 + " Sys_CPU/" + arch + " App_Bitness/"
                + (arch.contains("64") ? 64 : 32) + " Version/21.3-(21.3.0)-Git:20251031-a3a448d26b";
    }

    private static String installId() {
        String id = installId;
        if (id == null) {
            long h = text(Build.FINGERPRINT, "tvhome").hashCode() & 0xFFFFFFFFL;
            id = Long.toString(h | 0x80000000L, 36);
        }
        return id;
    }

    /** Build fields are null off the device, in unit tests. */
    private static String release() {
        return text(Build.VERSION.RELEASE, "14");
    }

    private static String text(String s, String fallback) {
        return s == null || s.isEmpty() ? fallback : s;
    }
}
