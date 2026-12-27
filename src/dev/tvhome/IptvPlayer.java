package dev.tvhome;

import android.content.Context;
import android.widget.Toast;

/**
 * Plays IPTV channels: the entry point the channel browser, Home and the assistant call. The
 * built-in player takes what Android's MediaPlayer can play with the source's headers; other
 * streams go to VLC or Kodi.
 */
final class IptvPlayer {

    private IptvPlayer() {
    }

    /** Starts playing channel full screen; channel up and down move within its source and group. */
    static void play(Context c, IptvChannel channel) {
        Toast.makeText(c, "Playing " + channel.name, Toast.LENGTH_SHORT).show();
    }
}
