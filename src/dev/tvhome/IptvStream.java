package dev.tvhome;

import java.util.Collections;
import java.util.Map;

/**
 * A channel ready to play: the final URL (a Stalker link is fetched just before playing, since it
 * expires in seconds), every header to send with it, and its DRM properties.
 */
final class IptvStream {

    final IptvChannel channel;
    final String url;
    /** Source headers with the channel's own on top: User-Agent, Referer, Origin, Cookie... */
    final Map<String, String> headers;
    /** KODIPROP properties; non-empty manifest_type mpd or a license means the built-in player can't. */
    final Map<String, String> props;

    IptvStream(IptvChannel channel, String url, Map<String, String> headers, Map<String, String> props) {
        this.channel = channel;
        this.url = url;
        this.headers = headers == null ? Collections.emptyMap() : Collections.unmodifiableMap(headers);
        this.props = props == null ? Collections.emptyMap() : Collections.unmodifiableMap(props);
    }
}
