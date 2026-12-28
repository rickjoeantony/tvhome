package dev.tvhome;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One live channel from an IPTV source (an M3U playlist, an Xtream Codes account or a Stalker
 * portal) or a TV provider (SunNXT...), as the browser lists it and the player tunes it.
 * Immutable; IptvStore caches them.
 */
final class IptvChannel {

    /** IptvSource.id of the source it came from. */
    final String sourceId;
    /** Stable within its source: tvg-id, stream_id, the portal's id, or a hash of name and URL. */
    final String id;
    /** tvg-chno, the panel's number, or its 1-based position: for display and number entry. */
    final String number;
    final String name;
    /** group-title, the Xtream category or the portal's genre; "" when none. */
    final String group;
    /** Absolute logo URL, or null. */
    final String logoUrl;
    /** Stream URL with any |pipe headers removed; for a Stalker portal, the portal's cmd. */
    final String url;
    /** Headers this channel adds over its source's (EXTVLCOPT, EXTHTTP, pipe, user-agent attributes). */
    final Map<String, String> headers;
    /** KODIPROP properties (inputstream.adaptive.manifest_type, license_type, license_key...). */
    final Map<String, String> props;
    /** tvg-id / epg_channel_id / xmltv_id for a guide, or "". */
    final String epgId;
    final boolean radio;

    IptvChannel(String sourceId, String id, String number, String name, String group, String logoUrl,
            String url, Map<String, String> headers, Map<String, String> props, String epgId, boolean radio) {
        this.sourceId = sourceId;
        this.id = id;
        this.number = number == null ? "" : number;
        this.name = name == null ? "" : name;
        this.group = group == null ? "" : group;
        this.logoUrl = logoUrl;
        this.url = url == null ? "" : url;
        this.headers = headers == null ? Collections.emptyMap() : Collections.unmodifiableMap(headers);
        this.props = props == null ? Collections.emptyMap() : Collections.unmodifiableMap(props);
        this.epgId = epgId == null ? "" : epgId;
        this.radio = radio;
    }

    /** Unique across sources: favourites, recents and the player's extras use it. */
    String key() {
        return sourceId + "/" + id;
    }

    /** The same channel under another id; the parser uses it when a tvg-id turns out not unique. */
    IptvChannel withId(String newId) {
        return new IptvChannel(sourceId, newId, number, name, group, logoUrl, url,
                headers.isEmpty() ? null : headers, props.isEmpty() ? null : props, epgId, radio);
    }

    /** Empty fields are left out; IptvStore's disk cache holds one of these per line. */
    JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("source", sourceId);
            o.put("id", id);
            putIf(o, "number", number);
            putIf(o, "name", name);
            putIf(o, "group", group);
            putIf(o, "logo", logoUrl);
            putIf(o, "url", url);
            if (!headers.isEmpty()) {
                o.put("headers", new JSONObject(headers));
            }
            if (!props.isEmpty()) {
                o.put("props", new JSONObject(props));
            }
            putIf(o, "epg", epgId);
            if (radio) {
                o.put("radio", true);
            }
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return o;
    }

    static IptvChannel fromJson(JSONObject o) {
        return fromJson(o, null, null);
    }

    /**
     * Reads toJson() output. sourceId, when given, replaces the stored one; pool, when given,
     * shares equal group names and header maps across a big list.
     */
    @SuppressWarnings("unchecked")
    static IptvChannel fromJson(JSONObject o, String sourceId, Map<Object, Object> pool) {
        String group = str(o, "group");
        Map<String, String> headers = map(o.optJSONObject("headers"));
        if (pool != null) {
            Object g = pool.putIfAbsent(group, group);
            group = g == null ? group : (String) g;
            if (headers != null) {
                Object h = pool.putIfAbsent(headers, headers);
                headers = h == null ? headers : (Map<String, String>) h;
            }
        }
        String logo = str(o, "logo");
        return new IptvChannel(sourceId != null ? sourceId : str(o, "source"), str(o, "id"), str(o, "number"),
                str(o, "name"), group, logo.isEmpty() ? null : logo, str(o, "url"), headers,
                map(o.optJSONObject("props")), str(o, "epg"), o.optBoolean("radio"));
    }

    private static void putIf(JSONObject o, String key, String value) throws JSONException {
        if (value != null && !value.isEmpty()) {
            o.put(key, value);
        }
    }

    /** opt() rather than optString(): Android's turns a JSON null into "null". */
    static String str(JSONObject o, String key) {
        Object v = o.opt(key);
        return v == null || v == JSONObject.NULL ? "" : v.toString();
    }

    static Map<String, String> map(JSONObject o) {
        if (o == null || o.length() == 0) {
            return null;
        }
        Map<String, String> m = new LinkedHashMap<>();
        for (Iterator<String> it = o.keys(); it.hasNext(); ) {
            String k = it.next();
            m.put(k, str(o, k));
        }
        return m;
    }
}
