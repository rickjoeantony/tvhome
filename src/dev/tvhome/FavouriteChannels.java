package dev.tvhome;

import android.content.Context;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The Airtel channels of the first of the user's lists (FavouriteLists), in order: the favourites
 * Home, the assistant and voice input know. Before lists they were kept comma-joined under
 * "favourites" in SharedPreferences "channels", the box owner's original four until the user
 * changed anything; FavouriteLists reads that once to make the first list.
 */
final class FavouriteChannels {

    private static final String KEY = "favourites";
    private static final List<String> DEFAULT = Arrays.asList("755", "759", "453", "449");

    private FavouriteChannels() {
    }

    /** A copy the caller may change. */
    static List<String> numbers(Context context) {
        List<String> numbers = new ArrayList<>();
        for (String item : FavouriteLists.first(context).items) {
            if (!FavouriteLists.isKey(item)) {
                numbers.add(item);
            }
        }
        return numbers;
    }

    /** The favourites as channels, in order; one missing from Airtel's list has no name, genre or logo. */
    static List<Channel> channels(Context context) {
        return FavouriteLists.channels(context, numbers(context), false);
    }

    /** As channels(), but never queries the TV provider: names and logos only once ChannelStore has loaded. */
    static List<Channel> channelsNow(Context context) {
        return FavouriteLists.channels(context, numbers(context), true);
    }

    static boolean contains(Context context, String number) {
        return FavouriteLists.first(context).items.contains(number);
    }

    /** Adds the number at the end of the first list, or removes it if it's already a favourite. */
    static void toggle(Context context, String number) {
        FavouriteLists.toggle(context, FavouriteLists.first(context).id, number);
    }

    /** The favourites saved before lists: comma-joined numbers, or the default four when never changed. */
    static List<String> legacyNumbers(Context context) {
        return parseNumbers(context,
                Prefs.getString(context.getSharedPreferences("channels", Context.MODE_PRIVATE), KEY, null));
    }

    /** "755,759" as saved before lists; null, never saved, is the default four on the Airtel box and none elsewhere. */
    static List<String> parseNumbers(Context context, String saved) {
        if (saved == null) {
            return AirtelTv.isAirtelBox(context) ? new ArrayList<>(DEFAULT) : new ArrayList<>();
        }
        List<String> numbers = new ArrayList<>();
        for (String number : saved.split(",")) {
            if (!number.isEmpty()) {
                numbers.add(number);
            }
        }
        return numbers;
    }
}
