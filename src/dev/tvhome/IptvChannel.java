package dev.tvhome;

import java.util.Collections;
import java.util.Map;

/**
 * One live channel from an IPTV source (an M3U playlist, an Xtream Codes account or a Stalker
 * portal), as the browser lists it and the player tunes it. Immutable; IptvStore caches them.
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
}
