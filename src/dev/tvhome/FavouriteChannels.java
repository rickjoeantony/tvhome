package dev.tvhome;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * The user's favourite channel numbers, in order, kept comma-joined in SharedPreferences "channels".
 * Until the user changes anything, the box owner's original four.
 */
final class FavouriteChannels {

    private static final String KEY = "favourites";
    private static final List<String> DEFAULT = Arrays.asList("755", "759", "453", "449");

    private FavouriteChannels() {
    }

    /** A copy the caller may change. */
    static List<String> numbers(Context context) {
        String saved = Prefs.getString(prefs(context), KEY, null);
        if (saved == null) {
            return new ArrayList<>(DEFAULT);
        }
        List<String> numbers = new ArrayList<>();
        for (String number : saved.split(",")) {
            if (!number.isEmpty()) {
                numbers.add(number);
            }
        }
        return numbers;
    }

    /** The favourites as channels, in order; one missing from Airtel's list has no name, genre or logo. */
    static List<Channel> channels(Context context) {
        List<Channel> channels = new ArrayList<>();
        for (String number : numbers(context)) {
            Channel channel = ChannelStore.find(context, number);
            channels.add(channel != null ? channel : new Channel(number, "", "", null));
        }
        return channels;
    }

    /** As channels(), but never queries the TV provider: names and logos only once ChannelStore has loaded. */
    static List<Channel> channelsNow(Context context) {
        List<Channel> channels = new ArrayList<>();
        for (String number : numbers(context)) {
            Channel channel = ChannelStore.peek(number);
            channels.add(channel != null ? channel : new Channel(number, "", "", null));
        }
        return channels;
    }

    static boolean contains(Context context, String number) {
        return numbers(context).contains(number);
    }

    /** Adds the number at the end, or removes it if it's already a favourite. */
    static void toggle(Context context, String number) {
        List<String> numbers = numbers(context);
        if (!numbers.remove(number)) {
            numbers.add(number);
        }
        set(context, numbers);
    }

    /** Whether move(number, delta) would do anything. */
    static boolean canMove(Context context, String number, int delta) {
        List<String> numbers = numbers(context);
        int from = numbers.indexOf(number);
        return from >= 0 && from + delta >= 0 && from + delta < numbers.size();
    }

    /** Moves a favourite one place left (-1) or right (+1). */
    static void move(Context context, String number, int delta) {
        List<String> numbers = numbers(context);
        int from = numbers.indexOf(number);
        int to = from + delta;
        if (from >= 0 && to >= 0 && to < numbers.size()) {
            Collections.swap(numbers, from, to);
            set(context, numbers);
        }
    }

    static void set(Context context, List<String> numbers) {
        prefs(context).edit().putString(KEY, String.join(",", numbers)).apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("channels", Context.MODE_PRIVATE);
    }
}
