package dev.tvhome;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One IPTV provider the user added: an M3U playlist URL, an Xtream Codes account or a Stalker
 * portal with a MAC address, plus the HTTP identity it must use (User-Agent, Referer, Origin and
 * extra headers). Kept by IptvStore in its own preferences file, never in a settings backup,
 * since passwords, MACs and tokenised URLs are credentials.
 *
 * A TV provider (SunNXT, JioTV...) is a source too, at most one per provider, with the provider's
 * type as its id: its account in username and password and the provider's sign-in state in
 * session, which only IptvStore writes.
 */
final class IptvSource {

    static final String M3U = "m3u", XTREAM = "xtream", STALKER = "stalker";
    /** TV provider types; OttProviders has their clients. */
    static final String SUNNXT = "sunnxt", JIOTV = "jiotv", TATAPLAY = "tataplay", ZEE5 = "zee5",
            JIOHOTSTAR = "jiohotstar";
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
    /**
     * Stalker: send device ids derived from the MAC (as many MAC apps do) when the fields above are
     * empty. Off by default, since a portal pins the first ids it sees for a MAC.
     */
    boolean deriveIds;
    /** Stalker: also list parental-locked genres, which get_all_channels leaves out. */
    boolean adult;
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
    /** TV provider: the channel languages to list, comma-separated in order; "" means all. */
    String languages = "";
    /** TV provider: device id, keys and tokens from signing in. */
    Map<String, String> session = new LinkedHashMap<>();

    JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("id", id).put("name", name).put("type", type).put("url", url).put("username", username)
                    .put("password", password).put("mac", mac).put("serial", serial).put("deviceId", deviceId)
                    .put("deviceId2", deviceId2).put("signature", signature).put("deriveIds", deriveIds)
                    .put("adult", adult).put("uaTemplate", uaTemplate).put("userAgent", userAgent)
                    .put("referer", referer).put("origin", origin).put("extraHeaders", new JSONObject(extraHeaders))
                    .put("epgUrl", epgUrl).put("player", player).put("enabled", enabled).put("liveOnly", liveOnly)
                    .put("languages", languages).put("session", new JSONObject(session));
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return o;
    }

    /** Reads toJson() output; missing fields keep their defaults. */
    static IptvSource fromJson(JSONObject o) {
        IptvSource s = new IptvSource();
        s.id = IptvChannel.str(o, "id");
        s.name = IptvChannel.str(o, "name");
        s.type = o.has("type") ? IptvChannel.str(o, "type") : M3U;
        s.url = IptvChannel.str(o, "url");
        s.username = IptvChannel.str(o, "username");
        s.password = IptvChannel.str(o, "password");
        s.mac = IptvChannel.str(o, "mac");
        s.serial = IptvChannel.str(o, "serial");
        s.deviceId = IptvChannel.str(o, "deviceId");
        s.deviceId2 = IptvChannel.str(o, "deviceId2");
        s.signature = IptvChannel.str(o, "signature");
        s.deriveIds = o.optBoolean("deriveIds");
        s.adult = o.optBoolean("adult");
        s.uaTemplate = o.has("uaTemplate") ? IptvChannel.str(o, "uaTemplate") : UserAgents.DEFAULT;
        s.userAgent = IptvChannel.str(o, "userAgent");
        s.referer = IptvChannel.str(o, "referer");
        s.origin = IptvChannel.str(o, "origin");
        Map<String, String> extra = IptvChannel.map(o.optJSONObject("extraHeaders"));
        if (extra != null) {
            s.extraHeaders.putAll(extra);
        }
        s.epgUrl = IptvChannel.str(o, "epgUrl");
        s.player = o.has("player") ? IptvChannel.str(o, "player") : PLAYER_AUTO;
        s.enabled = o.optBoolean("enabled", true);
        s.liveOnly = o.optBoolean("liveOnly", true);
        s.languages = IptvChannel.str(o, "languages");
        Map<String, String> session = IptvChannel.map(o.optJSONObject("session"));
        if (session != null) {
            s.session.putAll(session);
        }
        return s;
    }

    IptvSource copy() {
        return fromJson(toJson());
    }

    boolean isProvider() {
        return OttProviders.get(type) != null;
    }

    /** Name to show: the user's, the provider's brand, else the URL's host (never a user:pass@ or ?password= part). */
    String label() {
        if (!name.isEmpty()) {
            return name;
        }
        OttProvider provider = OttProviders.get(type);
        if (provider != null) {
            return provider.brand();
        }
        String rest = url.trim().replaceFirst("^[a-zA-Z][a-zA-Z0-9+.-]*://", "");
        int end = 0;
        while (end < rest.length() && "/?#".indexOf(rest.charAt(end)) < 0) {
            end++;
        }
        String host = rest.substring(0, end);
        return host.substring(host.lastIndexOf('@') + 1);
    }
}
