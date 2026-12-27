package dev.tvhome;

import android.content.Context;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

/**
 * The user's IPTV sources and their channels: saved sources, channel lists loaded in the
 * background and cached on disk, favourites and recently watched IPTV channels, and turning a
 * channel into a playable IptvStream. Every method is safe on the main thread except resolve().
 */
final class IptvStore {

    private IptvStore() {
    }

    // --- Sources ---------------------------------------------------------------------------------

    static List<IptvSource> sources(Context c) {
        return new ArrayList<>();
    }

    static IptvSource source(Context c, String id) {
        return null;
    }

    /** Adds the source, or replaces the one with the same id; a new source gets an id here. */
    static void save(Context c, IptvSource source) {
    }

    static void remove(Context c, String id) {
    }

    // --- Channels --------------------------------------------------------------------------------

    /** The source's channels from memory or the disk cache; empty until a refresh has loaded them. */
    static List<IptvChannel> channels(Context c, String sourceId) {
        return Collections.emptyList();
    }

    /** Groups in playlist order. */
    static List<String> groups(Context c, String sourceId) {
        return Collections.emptyList();
    }

    static List<IptvChannel> inGroup(Context c, String sourceId, String group) {
        return Collections.emptyList();
    }

    /** Channels of every enabled source whose name matches query, best first. */
    static List<IptvChannel> search(Context c, String query) {
        return Collections.emptyList();
    }

    /** The channel with this IptvChannel.key(), or null. */
    static IptvChannel find(Context c, String key) {
        return null;
    }

    /**
     * Loads the source's channels again in the background; done runs on the main thread with null
     * on success or a short error for the user ("Portal rejected the MAC address").
     */
    static void refresh(Context c, String sourceId, Consumer<String> done) {
        if (done != null) {
            done.accept("Not built yet");
        }
    }

    /** One line for Settings: "649 channels, updated 5 min ago", "Loading..." or the last error. */
    static String status(Context c, String sourceId) {
        return "";
    }

    /** Worker thread only: the URL and headers to play now (a Stalker portal makes a fresh link). */
    static IptvStream resolve(Context c, IptvChannel channel) throws IOException {
        throw new IOException("Not built yet");
    }

    // --- Favourites and recent -------------------------------------------------------------------

    static List<String> favourites(Context c) {
        return Collections.emptyList();
    }

    static boolean isFavourite(Context c, String key) {
        return false;
    }

    static void toggleFavourite(Context c, String key) {
    }

    /** The player calls this when a channel starts playing. */
    static void noteWatched(Context c, String key) {
    }

    /** Recently watched channel keys, newest first. */
    static List<String> recent(Context c) {
        return Collections.emptyList();
    }
}
