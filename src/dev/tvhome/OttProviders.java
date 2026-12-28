package dev.tvhome;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Every TV provider TV Home knows, in the order the channel browser's source picker and Settings
 * list them. A new provider is its client class plus one entry here.
 */
final class OttProviders {

    static final List<OttProvider> ALL = Collections.unmodifiableList(Arrays.asList(
            new SunNxtClient(), new JioTvClient(), new TataPlayClient(), new Zee5Client(), new JioHotstarClient()));

    private OttProviders() {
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
