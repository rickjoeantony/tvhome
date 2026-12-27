package dev.tvhome;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One IPTV provider the user added: an M3U playlist URL, an Xtream Codes account or a Stalker
 * portal with a MAC address, plus the HTTP identity it must use (User-Agent, Referer, Origin and
 * extra headers). Kept by IptvStore in its own preferences file, never in a settings backup,
 * since passwords, MACs and tokenised URLs are credentials.
 */
final class IptvSource {

    static final String M3U = "m3u", XTREAM = "xtream", STALKER = "stalker";
    /** Player choice: the built-in player first, else VLC or Kodi; or always one of them. */
    static final String PLAYER_AUTO = "auto", PLAYER_BUILTIN = "builtin", PLAYER_VLC = "vlc",
            PLAYER_KODI = "kodi";

    String id = "";
    String name = "";
    String type = M3U;
    /** Playlist URL (M3U), server URL (Xtream) or portal URL (Stalker). */
    String url = "";
    /** Xtream Codes account, or a Stalker portal's optional login. */
    String username = "";
    String password = "";
    /** Stalker: 00:1A:79:XX:XX:XX. */
    String mac = "";
    /** Stalker identity overrides; empty sends none (portals lock to the first ones they see). */
    String serial = "";
    String deviceId = "";
    String deviceId2 = "";
    String signature = "";
    /** A UserAgents template id, or UserAgents.CUSTOM with userAgent holding the string. */
    String uaTemplate = UserAgents.DEFAULT;
    String userAgent = "";
    String referer = "";
    String origin = "";
    /** Any other request headers, e.g. Cookie or X-Forwarded-For. */
    Map<String, String> extraHeaders = new LinkedHashMap<>();
    /** XMLTV guide URL; "" uses the playlist's own x-tvg-url. */
    String epgUrl = "";
    String player = PLAYER_AUTO;
    boolean enabled = true;
    /** Leave out VOD and series entries (Xtream m3u_plus playlists carry thousands). */
    boolean liveOnly = true;

    /** Name to show: the user's, else the URL's host. */
    String label() {
        if (!name.isEmpty()) {
            return name;
        }
        String rest = url.replaceFirst("^[a-zA-Z]+://", "");
        int end = rest.indexOf('/');
        return end < 0 ? rest : rest.substring(0, end);
    }
}
