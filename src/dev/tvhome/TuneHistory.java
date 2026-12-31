package dev.tvhome;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;

import java.util.ArrayList;
import java.util.List;

/**
 * The channels watched, newest first and once each, across Airtel TV and the IPTV and provider
 * sources: long-press BACK recalls the one before the current channel, in TV Home's player, on
 * Home and (through AgentService) in Airtel's own player. An Airtel channel is "airtel:" and its
 * number, an IPTV one its IptvChannel.key(). Its own file, so a settings backup leaves it out.
 */
final class TuneHistory {

    private static final String PREFS = "tune_history";
    private static final String KEY_CHANNELS = "channels";
    private static final String AIRTEL = "airtel:";
    private static final int MAX = 20;

    private TuneHistory() {
    }

    /** An Airtel channel tuned from TV Home, or zapped to in Airtel's player as far as AgentService saw. */
    static void addAirtel(Context context, String number) {
        add(context, airtelId(number));
    }

    /** An IPTV or provider channel that started playing in TV Home's player, live or catch-up. */
    static void addIptv(Context context, String key) {
        add(context, key);
    }

    static String airtelId(String number) {
        return AIRTEL + ChannelStore.normalize(number);
    }

    /** The newest channel other than current (any channel when current is null), or null; Airtel's only on its box. */
    static String before(Context context, String current) {
        boolean airtel = AirtelTv.isAirtelBox(context);
        for (String id : read(context)) {
            if (!id.equals(current) && (airtel || !id.startsWith(AIRTEL))) {
                return id;
            }
        }
        return null;
    }

    /** The newest channel as FavouriteLists names items (an Airtel number or an IPTV key), or null. */
    static String newestItem(Context context) {
        String id = before(context, null);
        return id == null || !id.startsWith(AIRTEL) ? id : id.substring(AIRTEL.length());
    }

    /** The newest Airtel channel's number, which Airtel's player is on unless it was changed unseen; or null. */
    static String lastAirtel(Context context) {
        for (String id : read(context)) {
            if (id.startsWith(AIRTEL)) {
                return id.substring(AIRTEL.length());
            }
        }
        return null;
    }

    /** Tunes id: an Airtel channel in Airtel's player, an IPTV one in TV Home's. */
    static void play(Context context, String id) {
        if (id.startsWith(AIRTEL)) {
            AirtelTv.tune(context, id.substring(AIRTEL.length()));
        } else {
            IptvPlayer.play(context, id);
        }
    }

    private static synchronized void add(Context context, String id) {
        List<String> ids = read(context);
        ids.remove(id);
        ids.add(0, id);
        JSONArray out = new JSONArray();
        for (int i = 0; i < Math.min(ids.size(), MAX); i++) {
            out.put(ids.get(i));
        }
        prefs(context).edit().putString(KEY_CHANNELS, out.toString()).apply();
    }

    private static synchronized List<String> read(Context context) {
        List<String> ids = new ArrayList<>();
        try {
            JSONArray saved = new JSONArray(prefs(context).getString(KEY_CHANNELS, "[]"));
            for (int i = 0; i < saved.length(); i++) {
                ids.add(saved.getString(i));
            }
        } catch (JSONException e) {
            // unreadable: start again
        }
        return ids;
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
