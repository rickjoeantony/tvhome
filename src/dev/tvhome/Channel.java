package dev.tvhome;

import java.util.Collections;
import java.util.List;

/**
 * One channel in the browser and on Home: an Airtel channel, as com.airtel.tv publishes it to the
 * TV provider, or an IPTV channel from a playlist or portal (iptv non-null).
 */
final class Channel {

    final String number;
    final String name;
    /** Airtel's genre text, e.g. "News", "Regional", "Entertainment,Music"; may be empty. */
    final String genre;
    /** Logo image URL on Airtel's CDN, or null. */
    final String logoUrl;
    /** The browser tabs this channel is listed under, e.g. ["Entertainment", "Music"]; empty if none. */
    final List<String> genres;
    /** The IPTV channel this stands for, or null for an Airtel channel. */
    final IptvChannel iptv;

    Channel(String number, String name, String genre, String logoUrl) {
        this.number = number;
        this.name = name;
        this.genre = genre;
        this.logoUrl = logoUrl;
        this.genres = ChannelStore.splitGenres(genre);
        this.iptv = null;
    }

    Channel(IptvChannel iptv) {
        this.number = iptv.number;
        this.name = iptv.name;
        this.genre = iptv.group;
        this.logoUrl = iptv.logoUrl;
        this.genres = iptv.group.isEmpty() ? Collections.emptyList()
                : Collections.singletonList(iptv.group);
        this.iptv = iptv;
    }
}
