package dev.tvhome;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The user's channel lists, in the user's order, each with its own channel order. An item is an
 * Airtel channel number or an IPTV or TV provider channel's IptvChannel.key(), which always holds
 * a "/". They are kept as JSON under "lists" in SharedPreferences "channels", which Settings'
 * backup carries: [{"id": "...", "name": "Favourites", "items": ["755", "s32tc09/aurora-news-hd"]}].
 * There is always at least one list.
 *
 * The first list is the favourites: Home's Live TV row and CH+ and CH- on Home follow it, and
 * FavouriteChannels and IptvStore's favourites read and change it for their other callers.
 * Before lists, Airtel favourites were FavouriteChannels' "favourites" in the same file and IPTV
 * favourites IptvStore's; the first read without "lists" makes one list, Favourites, of both
 * (Airtel first, each in its own order) and leaves the old keys as they were.
 */
final class FavouriteLists {

    static final String FIRST_NAME = "Favourites";
    /** Longest list name: a tab chip shows about this much. */
    static final int MAX_NAME = 24;
    private static final String KEY = "lists";

    /** "lists" as last read and its lists, so reading costs nothing until it changes (an import too). */
    private static String parsedJson;
    private static List<ChannelList> parsed;

    private FavouriteLists() {
    }

    /** One list as saved. Immutable. */
    static final class ChannelList {

        /** Stays the same through renames and moves. */
        final String id;
        final String name;
        /** In the user's order. */
        final List<String> items;

        ChannelList(String id, String name, List<String> items) {
            this.id = id;
            this.name = name;
            this.items = Collections.unmodifiableList(new ArrayList<>(new LinkedHashSet<>(items)));
        }
    }

    /** Every list, in the user's order; never empty. */
    static synchronized List<ChannelList> all(Context context) {
        SharedPreferences prefs = prefs(context);
        String json = Prefs.getString(prefs, KEY, null);
        if (json == null) {
            List<String> items = FavouriteChannels.legacyNumbers(context);
            items.addAll(IptvStore.legacyFavourites(context));
            json = toJson(Collections.singletonList(new ChannelList(newId(), FIRST_NAME, items)));
            prefs.edit().putString(KEY, json).apply();
        }
        if (!json.equals(parsedJson)) {
            parsed = parse(json);
            parsedJson = json;
        }
        return parsed;
    }

    static ChannelList first(Context context) {
        return all(context).get(0);
    }

    /** The list with this id, or null. */
    static ChannelList find(Context context, String id) {
        for (ChannelList list : all(context)) {
            if (list.id.equals(id)) {
                return list;
            }
        }
        return null;
    }

    /** The items of every list: what the browser marks with a star. */
    static Set<String> listed(Context context) {
        Set<String> items = new HashSet<>();
        for (ChannelList list : all(context)) {
            items.addAll(list.items);
        }
        return items;
    }

    /** What a list holds for this channel: its key for IPTV, else its number. */
    static String item(Channel channel) {
        return channel.iptv != null ? channel.iptv.key() : channel.number;
    }

    /** Whether an item is an IPTV or TV provider channel's key rather than an Airtel number. */
    static boolean isKey(String item) {
        return item.indexOf('/') >= 0;
    }

    /**
     * The items as channels, in order. An Airtel number missing from Airtel's list has no name or
     * logo; IPTV channels of sources that are off, signed out, gone or still loading are left out,
     * as are Airtel numbers on other devices. now looks Airtel channels up only in the list already
     * in memory, never querying.
     */
    static List<Channel> channels(Context context, List<String> items, boolean now) {
        List<Channel> channels = new ArrayList<>(items.size());
        boolean airtel = AirtelTv.isAirtelBox(context);
        for (String item : items) {
            if (isKey(item)) {
                IptvChannel channel = IptvStore.find(context, item);
                if (channel != null && ChannelBrowser.usable(context, IptvStore.source(context, channel.sourceId))) {
                    channels.add(new Channel(channel));
                }
            } else if (airtel) {
                Channel channel = now ? ChannelStore.peek(item) : ChannelStore.find(context, item);
                channels.add(channel != null ? channel : new Channel(item, "", "", null));
            }
        }
        return channels;
    }

    /** Adds item at the end of the list, or removes it if the list has it. */
    static synchronized void toggle(Context context, String id, String item) {
        ChannelList list = find(context, id);
        if (list == null) {
            return;
        }
        List<String> items = new ArrayList<>(list.items);
        if (!items.remove(item)) {
            items.add(item);
        }
        setItems(context, id, items);
    }

    /** A removed IPTV source or provider: its channels leave every list. */
    static synchronized void forgetSource(Context context, String sourceId) {
        String prefix = sourceId + "/";
        List<ChannelList> next = new ArrayList<>();
        boolean changed = false;
        for (ChannelList list : all(context)) {
            List<String> items = new ArrayList<>(list.items);
            changed |= items.removeIf(item -> item.startsWith(prefix));
            next.add(new ChannelList(list.id, list.name, items));
        }
        if (changed) {
            save(context, next);
        }
    }

    static synchronized void setItems(Context context, String id, List<String> items) {
        List<ChannelList> next = new ArrayList<>();
        for (ChannelList list : all(context)) {
            next.add(list.id.equals(id) ? new ChannelList(id, list.name, items) : list);
        }
        save(context, next);
    }

    /**
     * Puts the items shown (a list without the channels that couldn't be shown) in this new
     * order; the hidden ones keep their places.
     */
    static synchronized void reorder(Context context, String id, List<String> shown) {
        ChannelList list = find(context, id);
        if (list == null) {
            return;
        }
        Set<String> moving = new HashSet<>(shown);
        Iterator<String> order = shown.iterator();
        List<String> items = new ArrayList<>(list.items);
        for (int i = 0; i < items.size() && order.hasNext(); i++) {
            if (moving.contains(items.get(i))) {
                items.set(i, order.next());
            }
        }
        setItems(context, id, items);
    }

    /** Adds a list at the end, holding item if not null; returns its id. */
    static synchronized String create(Context context, String name, String item) {
        List<ChannelList> next = new ArrayList<>(all(context));
        String id = newId();
        next.add(new ChannelList(id, name, item == null ? Collections.emptyList() : Collections.singletonList(item)));
        save(context, next);
        return id;
    }

    static synchronized void rename(Context context, String id, String name) {
        List<ChannelList> next = new ArrayList<>();
        for (ChannelList list : all(context)) {
            next.add(list.id.equals(id) ? new ChannelList(id, name, list.items) : list);
        }
        save(context, next);
    }

    /** Deletes the list, unless it's the only one. */
    static synchronized void delete(Context context, String id) {
        List<ChannelList> next = new ArrayList<>(all(context));
        if (next.size() > 1 && next.removeIf(list -> list.id.equals(id))) {
            save(context, next);
        }
    }

    /** Puts the lists in the order of these ids; a list not named keeps its place at the end. */
    static synchronized void setOrder(Context context, List<String> ids) {
        List<ChannelList> rest = new ArrayList<>(all(context));
        List<ChannelList> next = new ArrayList<>();
        for (String id : ids) {
            for (Iterator<ChannelList> it = rest.iterator(); it.hasNext(); ) {
                ChannelList list = it.next();
                if (list.id.equals(id)) {
                    next.add(list);
                    it.remove();
                }
            }
        }
        next.addAll(rest);
        save(context, next);
    }

    /** Whether a list other than except (an id, or null) is called name, ignoring case. */
    static boolean nameTaken(Context context, String name, String except) {
        for (ChannelList list : all(context)) {
            if (list.name.equalsIgnoreCase(name.trim()) && !list.id.equals(except)) {
                return true;
            }
        }
        return false;
    }

    /**
     * "lists" for a backup from before lists, whose "favourites" (null without one) were Airtel's
     * only: these lists, with the first one's Airtel channels replaced by the backup's and its
     * IPTV channels, which such a backup never held, kept after them.
     */
    static synchronized String withLegacyAirtel(Context context, String favourites) {
        List<ChannelList> next = new ArrayList<>(all(context));
        ChannelList first = next.get(0);
        List<String> items = FavouriteChannels.parseNumbers(context, favourites);
        for (String item : first.items) {
            if (isKey(item)) {
                items.add(item);
            }
        }
        next.set(0, new ChannelList(first.id, first.name, items));
        return toJson(next);
    }

    private static void save(Context context, List<ChannelList> lists) {
        String json = toJson(lists);
        parsed = Collections.unmodifiableList(new ArrayList<>(lists));
        parsedJson = json;
        prefs(context).edit().putString(KEY, json).apply();
    }

    private static String newId() {
        return Long.toString(System.currentTimeMillis(), 36) + Integer.toString((int) (Math.random() * 1296), 36);
    }

    private static String toJson(List<ChannelList> lists) {
        JSONArray array = new JSONArray();
        try {
            for (ChannelList list : lists) {
                array.put(new JSONObject().put("id", list.id).put("name", list.name)
                        .put("items", new JSONArray(list.items)));
            }
        } catch (JSONException e) {
            throw new IllegalStateException(e); // only thrown for NaN or infinite numbers
        }
        return array.toString();
    }

    /** The saved lists; one empty Favourites list when there are none or the JSON can't be read. */
    private static List<ChannelList> parse(String json) {
        List<ChannelList> lists = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(json);
            for (int i = 0; i < array.length(); i++) {
                JSONObject o = array.optJSONObject(i);
                if (o == null) {
                    continue;
                }
                List<String> items = new ArrayList<>();
                JSONArray a = o.optJSONArray("items");
                for (int j = 0; a != null && j < a.length(); j++) {
                    if (!a.optString(j).isEmpty()) {
                        items.add(a.optString(j));
                    }
                }
                String id = o.optString("id");
                String name = o.optString("name").trim();
                lists.add(new ChannelList(id.isEmpty() ? newId() : id, name.isEmpty() ? FIRST_NAME : name, items));
            }
        } catch (JSONException e) {
            // An edited backup: start again with one list.
        }
        if (lists.isEmpty()) {
            lists.add(new ChannelList(newId(), FIRST_NAME, Collections.emptyList()));
        }
        return Collections.unmodifiableList(lists);
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences("channels", Context.MODE_PRIVATE);
    }
}
