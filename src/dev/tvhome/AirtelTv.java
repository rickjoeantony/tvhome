package dev.tvhome;

import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.widget.Toast;

import java.util.HashMap;
import java.util.Map;

/**
 * Opens live TV inside com.airtel.tv, the only app that can play it (IPTV tuner input, player and
 * Verimatrix DRM all live there). Uses the same DeepLinkURL extra as the box's own Live TV and Guide
 * remote keys (tv.airtel.xstream.widget.GlobalKeyReceiver); each link below was tested on the box.
 */
final class AirtelTv {

    static final String PACKAGE = "com.airtel.tv";
    private static final String MAIN = "tv.airtel.xstream.ui.home.MainActivity";
    private static final String LIVE_TV = "xstream://airtelxstream.com?type=TV_CHANNEL";
    private static final String GUIDE = "iptv://xstreamiptv.com?type=EPG_GUIDE"
            + "%26language=%26genres=All Channels%26lcn=null%26isHotKey=false";
    /** Airtel's IPTV TV input, whose channels ChannelStore reads. */
    static final String INPUT_ID = PACKAGE + "/tv.airtel.xstream.tvinputs.IPTVTunerTVInputService";
    private static final String KEY_LAST_CHANNEL = "last_channel";
    /** Airtel's own default channel (defaultChannelLcn), until something is tuned from TV Home. */
    private static final String DEFAULT_CHANNEL = "100";

    private static volatile Boolean airtelBox;

    private AirtelTv() {
    }

    /**
     * Whether this is an Airtel Xstream box: com.airtel.tv installed and enabled. Elsewhere (JioSTB,
     * Chromecast, Mi Box...) everything Airtel is left out. Read once per process.
     */
    static boolean isAirtelBox(Context context) {
        Boolean box = airtelBox;
        if (box == null) {
            try {
                box = context.getPackageManager().getApplicationInfo(PACKAGE, 0).enabled;
            } catch (PackageManager.NameNotFoundException e) {
                box = false;
            }
            airtelBox = box;
        }
        return box;
    }

    /**
     * The live player on the last channel tuned from TV Home. Airtel ignores TV_CHANNEL and
     * TUNE_CHANNEL links without a number, and keeps its own last channel private.
     */
    static void openLiveTv(Context context) {
        tune(context, lastChannel(context));
    }

    /** The channel openLiveTv resumes: the last one tuned from TV Home, else Airtel's default. */
    static String lastChannel(Context context) {
        return prefs(context).getString(KEY_LAST_CHANNEL, DEFAULT_CHANNEL);
    }

    static void openGuide(Context context) {
        open(context, GUIDE);
    }

    static void tune(Context context, String channelNumber) {
        if (open(context, LIVE_TV + "&channelNo=" + channelNumber)) { // a failed tune isn't one to resume
            prefs(context).edit().putString(KEY_LAST_CHANNEL, channelNumber).apply();
            Prefs.addRecentChannel(context, channelNumber);
            TuneHistory.addAirtel(context, channelNumber);
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("airtel", Context.MODE_PRIVATE);
    }

    /**
     * Channel number to name, from the channel list com.airtel.tv publishes to the TV provider.
     * Empty without READ_TV_LISTINGS (granted over adb) or before Airtel's first channel sync.
     */
    static Map<String, String> channelNames(Context context) {
        Map<String, String> names = new HashMap<>();
        for (Channel channel : ChannelStore.all(context)) {
            names.put(channel.number, channel.name);
        }
        return names;
    }

    /** Whether Airtel's app took the link. */
    private static boolean open(Context context, String link) {
        Intent intent = new Intent()
                .setComponent(new ComponentName(PACKAGE, MAIN))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("DeepLinkURL", link);
        try {
            context.startActivity(intent);
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            Toast.makeText(context, "Airtel TV is not available", Toast.LENGTH_SHORT).show();
            return false;
        }
    }
}
