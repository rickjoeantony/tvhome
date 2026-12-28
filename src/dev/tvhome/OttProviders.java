package dev.tvhome;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Every TV provider TV Home knows, in the order the channel browser's source picker and Settings
 * list them. A new provider is its client class plus one entry here.
 */
final class OttProviders {

    static final List<OttProvider> ALL = Collections.unmodifiableList(Arrays.asList(
            new SunNxtClient(), new JioTvClient(), new TataPlayClient(), new Zee5Client(), new JioHotstarClient()));

    /** Eight or more digits, spaces allowed between them: a phone number, subscriber id or account id. */
    private static final Pattern LONG_NUMBER = Pattern.compile("\\d(?: ?\\d){7,}");
    private static final Pattern EMAIL = Pattern.compile("[^\\s@]+@[^\\s@]+\\.[^\\s@]+");
    private static final Pattern MAC = Pattern.compile("(?:[0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}");

    private OttProviders() {
    }

    /** Whether a provider's own error message can be shown: short, and nothing personal() finds. */
    static boolean showable(String message) {
        return message != null && !message.trim().isEmpty() && message.length() <= 160 && !personal(message);
    }

    /**
     * Whether text carries an address, a JSON or HTML body, an email, a MAC or a long number:
     * things a server may echo that never belong in a status line, an error card or the assistant.
     */
    static boolean personal(String text) {
        return text.contains("://") || text.indexOf('{') >= 0 || text.indexOf('<') >= 0
                || EMAIL.matcher(text).find() || MAC.matcher(text).find() || LONG_NUMBER.matcher(text).find();
    }

    /** The provider with this IptvSource type, or null for M3U, Xtream and Stalker. */
    static OttProvider get(String type) {
        for (OttProvider p : ALL) {
            if (p.type().equals(type)) {
                return p;
            }
        }
        return null;
    }

    /** By type or brand, ignoring case, spaces and dashes ("sunnxt", "Tata Play", "jio-hotstar"). */
    static OttProvider find(String name) {
        String wanted = name == null ? "" : name.replaceAll("[\\s_-]", "").toLowerCase(Locale.ROOT);
        for (OttProvider p : ALL) {
            if (p.type().equals(wanted) || p.brand().replaceAll("[\\s_-]", "").toLowerCase(Locale.ROOT).equals(wanted)) {
                return p;
            }
        }
        return null;
    }
}
