package dev.tvhome;

import android.os.Build;

/**
 * User-Agent templates for IPTV sources: providers often allow only the players they support,
 * so a source can pretend to be TiviMate, OTT Navigator, Kodi and so on, or send its own string.
 */
final class UserAgents {

    static final String DEFAULT = "default", CUSTOM = "custom";
    static final String[] IDS = {DEFAULT, "tivimate", "ottnav", "sparkle", "authoiptv", "kodi", "nsplayer",
            "vlc", "smarters", "exoplayer", "mag", "chrome", "jiotv", CUSTOM};
    static final String[] NAMES = {"TV Home", "TiviMate", "OTT Navigator", "Sparkle TV", "AuthoIPTV", "Kodi",
            "NS Player", "VLC", "IPTV Smarters", "ExoPlayer", "MAG box", "Chrome", "JioTV", "Custom"};

    private UserAgents() {
    }

    /** The User-Agent for a template id; custom returns custom, unknown ids the default. */
    static String forTemplate(String id, String custom) {
        String rel = Build.VERSION.RELEASE;
        switch (id == null ? DEFAULT : id) {
            case CUSTOM:
                return custom == null || custom.trim().isEmpty() ? forTemplate(DEFAULT, null) : custom.trim();
            default:
                return "TVHome/2.22 (Linux; Android " + rel + ")";
        }
    }
}
