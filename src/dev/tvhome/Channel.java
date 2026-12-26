package dev.tvhome;

import java.util.List;

/** One Airtel IPTV channel, as com.airtel.tv publishes it to the TV provider. */
final class Channel {

    final String number;
    final String name;
    /** Airtel's genre text, e.g. "News", "Regional", "Entertainment,Music"; may be empty. */
    final String genre;
    /** Logo image URL on Airtel's CDN, or null. */
    final String logoUrl;
    /** The browser tabs this channel is listed under, e.g. ["Entertainment", "Music"]; empty if none. */
    final List<String> genres;

    Channel(String number, String name, String genre, String logoUrl) {
        this.number = number;
        this.name = name;
        this.genre = genre;
        this.logoUrl = logoUrl;
        this.genres = ChannelStore.splitGenres(genre);
    }
}
