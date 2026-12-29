package dev.tvhome;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Catch-up links for M3U and Xtream channels: Kodi's catchup attributes and templates (append,
 * shift, flussonic, xc/timeshift, ${start} and {utc} style tokens). Pure string work so it runs in
 * JVM tests; IptvStore adds the source's headers and player properties around the URL.
 */
final class Catchup {

    static final String DAYS = "catchup-days";
    static final String SOURCE = "catchup-source";
    static final String MODE = "catchup";
    static final String TYPE = "catchup-type";
    static final String CORRECTION = "catchup-correction";
    private static final long DAY_MS = 24 * 60 * 60 * 1000L;

    private Catchup() {
    }

    /** Days of catch-up a playlist channel advertises; 0 when it has none. */
    static int days(IptvChannel channel) {
        Map<String, String> props = channel == null ? null : channel.props;
        if (props == null || props.isEmpty()) {
            return 0;
        }
        int days = (int) number(props.get(DAYS));
        if (days <= 0) {
            days = (int) number(props.get("tvg-rec"));
        }
        if (days <= 0) {
            days = (int) number(props.get("timeshift"));
        }
        if (days <= 0) {
            return 0;
        }
        return Math.min(days, 31);
    }

    /** The source's own catch-up window is irrelevant for playlists; the channel's is the answer. */
    static int days(IptvSource source, IptvChannel channel) {
        return days(channel);
    }

    /**
     * The catch-up URL for an M3U channel from start to end (milliseconds), applying
     * catchup-correction hours to the guide start. Throws with a short reason when the channel or
     * playlist carries no usable catch-up rule.
     */
    static String url(IptvChannel channel, long start, long end, long nowMs) throws IOException {
        Map<String, String> props = channel.props;
        if (props == null || props.isEmpty()) {
            throw new IOException("This channel has no catch-up");
        }
        String mode = lower(trim(props.get(MODE)));
        String type = lower(trim(props.get(TYPE)));
        if (mode.isEmpty() && !type.isEmpty()) {
            mode = type;
        }
        if (mode.isEmpty() && type.isEmpty()) {
            mode = "default";
        }
        if (mode.equals("0") || mode.equals("none") || mode.equals("false") || mode.equals("off")) {
            throw new IOException("This channel has no catch-up");
        }
        String source = trim(props.get(SOURCE));
        double correction = decimal(props.get(CORRECTION));
        long startMs = correctedStart(start, correction);
        long nowSec = nowMs / 1000;
        long startSec = startMs / 1000;
        String expanded = source.isEmpty() ? "" : template(source, start, end, correction, nowMs);
        boolean fullUrl = expanded.startsWith("http://") || expanded.startsWith("https://");
        if (fullUrl) {
            return expanded;
        }
        if (expanded.startsWith("/") && (mode.equals("default") || mode.equals("append")
                || mode.startsWith("flussonic") || mode.equals("xc") || mode.equals("timeshift"))) {
            String origin = origin(channel.url);
            if (!origin.isEmpty()) {
                return origin + expanded;
            }
        }
        switch (mode) {
            case "append":
                if (source.isEmpty()) {
                    throw new IOException("This channel has no catch-up source");
                }
                return appendQuery(channel.url, expanded);
            case "shift":
                return appendQuery(channel.url, "utc=" + startSec + "&lutc=" + nowSec);
            case "flussonic":
            case "flussonic-hls":
            case "flussonic-ts":
            case "fs":
                return flussonic(channel.url, expanded, startSec);
            case "xc":
            case "timeshift":
            case "xtream":
                if (!expanded.isEmpty() && expanded.contains("/")) {
                    return expanded;
                }
                return xcFromChannelUrl(channel.url, startMs, end - start);
            case "default":
            default:
                if (!expanded.isEmpty()) {
                    return appendQuery(channel.url, expanded);
                }
                if (source.isEmpty() && mode.equals("default")) {
                    return appendQuery(channel.url, "utc=" + startSec + "&lutc=" + nowSec);
                }
                throw new IOException("This channel's catch-up type isn't supported");
        }
    }

    /**
     * Xtream panel archive URL: /timeshift/USER/PASS/MINUTES/YYYY-MM-DD:HH-MM/ID.ts. The panel reads
     * the time in its own zone, timezone (player_api's server_info.timezone); the TV's zone when that
     * is null, empty or unknown, as for a playlist's xc catch-up, which has no server info.
     */
    static String xcUrl(String base, String user, String pass, String streamId, long start, long end,
            String timezone) {
        long duration = Math.max(0, end - start);
        long minutes = Math.max(1, duration / 60000);
        ZoneId zone = ZoneId.systemDefault();
        if (timezone != null && !timezone.trim().isEmpty()) {
            try {
                zone = ZoneId.of(timezone.trim());
            } catch (java.time.DateTimeException e) {
                // Keep the TV's.
            }
        }
        String date = LocalDateTime.ofInstant(Instant.ofEpochMilli(start), zone)
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd:HH-mm", Locale.US));
        return base + "/timeshift/" + XtreamClient.segment(user) + "/" + XtreamClient.segment(pass) + "/"
                + minutes + "/" + date + "/" + XtreamClient.segment(streamId) + ".ts";
    }

    /**
     * Expands Kodi's catchup template tokens: start/end/now unix seconds, duration, offset,
     * local time letters and formatted dates (Kodi or Java style, or strftime with %).
     */
    static String template(String text, long startMs, long endMs, double correctionHours, long nowMs) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        long effStart = correctedStart(startMs, correctionHours);
        long durationMs = Math.max(0, endMs - startMs);
        long startSec = effStart / 1000;
        long durationSec = durationMs / 1000;
        long endSec = startSec + durationSec;
        long effEnd = effStart + durationMs;
        long nowSec = nowMs / 1000;
        StringBuilder out = new StringBuilder(text.length() + 32);
        for (int i = 0; i < text.length(); ) {
            char ch = text.charAt(i);
            boolean dollar = ch == '$' && i + 1 < text.length() && text.charAt(i + 1) == '{';
            if (dollar || ch == '{') {
                int open = dollar ? i + 1 : i;
                int close = text.indexOf('}', open + 1);
                if (close > open) {
                    String token = text.substring(open + 1, close);
                    String value = token(token, effStart, effEnd, startSec, endSec, nowSec, durationSec);
                    if (value != null) {
                        out.append(value);
                        i = close + 1;
                        continue;
                    }
                }
            }
            out.append(ch);
            i++;
        }
        return out.toString();
    }

    private static String token(String token, long effStart, long effEnd, long startSec, long endSec,
            long nowSec, long durationSec) {
        int colon = token.indexOf(':');
        String name = colon < 0 ? token : token.substring(0, colon);
        String arg = colon < 0 ? "" : token.substring(colon + 1);
        switch (name) {
            case "start":
            case "utc":
                return colon < 0 ? String.valueOf(startSec) : formatTime(effStart, arg);
            case "end":
            case "utcend":
                return colon < 0 ? String.valueOf(endSec) : formatTime(effEnd, arg);
            case "timestamp":
            case "now":
            case "lutc":
                return colon < 0 ? String.valueOf(nowSec) : formatTime(nowSec * 1000, arg);
            case "duration": {
                long divisor = colon < 0 ? 1 : Math.max(1, (long) decimal(arg));
                return String.valueOf(durationSec / divisor);
            }
            case "offset": {
                long divisor = colon < 0 ? 1 : Math.max(1, (long) decimal(arg));
                return String.valueOf((nowSec - startSec) / divisor);
            }
            default:
                break;
        }
        if (colon < 0) {
            if (token.matches("[YymdHMS]+")) {
                return formatTime(effStart, token);
            }
            if (token.matches("[YymdHMS0: /.-]+") && token.matches(".*[YymdHMS].*")) {
                return formatTime(effStart, token);
            }
        }
        return null;
    }

    static long correctedStart(long startMs, double correctionHours) {
        return startMs - Math.round(correctionHours * 3600000.0);
    }

    /** Kodi's format letters, Java-like patterns, and strftime with %, in the TV's local time. */
    static String formatTime(long epochMs, String format) {
        if (format == null || format.isEmpty()) {
            return String.valueOf(epochMs / 1000);
        }
        LocalDateTime dt = LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), ZoneId.systemDefault());
        if (format.indexOf('%') >= 0) {
            return strftime(dt, format);
        }
        boolean javaStyle = format.contains("YYYY") || format.contains("yyyy") || format.contains("yy")
                || format.contains("MMM") || format.contains("MM") || format.contains("DD")
                || format.contains("dd") || format.contains("HH") || format.contains("hh")
                || format.contains("mm") || format.contains("ss");
        StringBuilder out = new StringBuilder(format.length() + 8);
        for (int i = 0; i < format.length(); ) {
            char ch = format.charAt(i);
            if (javaStyle) {
                int run = 1;
                while (i + run < format.length() && format.charAt(i + run) == ch) {
                    run++;
                }
                String repl = null;
                switch (ch) {
                    case 'Y':
                    case 'y':
                        repl = run >= 4 ? pad(dt.getYear(), 4) : pad(dt.getYear() % 100, 2);
                        break;
                    case 'M':
                        repl = run >= 4 ? monthName(dt, 4) : run == 3 ? monthName(dt, 3)
                                : run == 2 ? pad(dt.getMonthValue(), 2) : String.valueOf(dt.getMonthValue());
                        break;
                    case 'D':
                    case 'd':
                        repl = run >= 2 ? pad(dt.getDayOfMonth(), 2) : String.valueOf(dt.getDayOfMonth());
                        break;
                    case 'H':
                        repl = run >= 2 ? pad(dt.getHour(), 2) : String.valueOf(dt.getHour());
                        break;
                    case 'h':
                        repl = pad(dt.getHour() % 12 == 0 ? 12 : dt.getHour() % 12, 2);
                        break;
                    case 'm':
                        repl = run >= 2 ? pad(dt.getMinute(), 2) : String.valueOf(dt.getMinute());
                        break;
                    case 's':
                        repl = run >= 2 ? pad(dt.getSecond(), 2) : String.valueOf(dt.getSecond());
                        break;
                    default:
                        break;
                }
                if (repl != null) {
                    out.append(repl);
                    i += run;
                    continue;
                }
                out.append(ch);
                i++;
                continue;
            }
            String repl = null;
            switch (ch) {
                case 'Y':
                    repl = pad(dt.getYear(), 4);
                    break;
                case 'y':
                    repl = pad(dt.getYear() % 100, 2);
                    break;
                case 'm':
                    repl = pad(dt.getMonthValue(), 2);
                    break;
                case 'd':
                    repl = pad(dt.getDayOfMonth(), 2);
                    break;
                case 'H':
                    repl = pad(dt.getHour(), 2);
                    break;
                case 'M':
                    repl = pad(dt.getMinute(), 2);
                    break;
                case 'S':
                    repl = pad(dt.getSecond(), 2);
                    break;
                default:
                    break;
            }
            if (repl != null) {
                out.append(repl);
            } else {
                out.append(ch);
            }
            i++;
        }
        return out.toString();
    }

    private static String strftime(LocalDateTime dt, String format) {
        StringBuilder out = new StringBuilder(format.length() + 8);
        for (int i = 0; i < format.length(); i++) {
            char ch = format.charAt(i);
            if (ch != '%' || i + 1 >= format.length()) {
                out.append(ch);
                continue;
            }
            char code = format.charAt(++i);
            switch (code) {
                case 'Y':
                    out.append(pad(dt.getYear(), 4));
                    break;
                case 'y':
                    out.append(pad(dt.getYear() % 100, 2));
                    break;
                case 'm':
                    out.append(pad(dt.getMonthValue(), 2));
                    break;
                case 'd':
                    out.append(pad(dt.getDayOfMonth(), 2));
                    break;
                case 'H':
                    out.append(pad(dt.getHour(), 2));
                    break;
                case 'I':
                    out.append(pad(dt.getHour() % 12 == 0 ? 12 : dt.getHour() % 12, 2));
                    break;
                case 'M':
                    out.append(pad(dt.getMinute(), 2));
                    break;
                case 'S':
                    out.append(pad(dt.getSecond(), 2));
                    break;
                case 's':
                    out.append(dt.atZone(ZoneId.systemDefault()).toEpochSecond());
                    break;
                case '%':
                    out.append('%');
                    break;
                default:
                    out.append('%').append(code);
                    break;
            }
        }
        return out.toString();
    }

    private static String monthName(LocalDateTime dt, int chars) {
        String name = dt.getMonth().name();
        name = name.substring(0, 1) + name.substring(1).toLowerCase(Locale.ROOT);
        return chars >= 4 ? name : name.substring(0, 3);
    }

    private static String pad(int n, int width) {
        return String.format(Locale.US, "%0" + width + "d", n);
    }

    private static String flussonic(String live, String expanded, long startSec) {
        String query = "";
        int q = live.indexOf('?');
        String base = q < 0 ? live : live.substring(0, q);
        if (q >= 0) {
            query = live.substring(q);
        }
        int slash = base.lastIndexOf('/');
        String dir = slash < 0 ? "" : base.substring(0, slash + 1);
        String file = slash < 0 ? base : base.substring(slash + 1);
        if (!expanded.isEmpty()) {
            if (expanded.startsWith("timeshift_abs-") || expanded.startsWith("timeshift_rel-")
                    || expanded.startsWith("archive-")) {
                return dir + expanded + query;
            }
            if (expanded.startsWith("/")) {
                return expanded + (expanded.contains("?") || query.isEmpty() ? "" : query);
            }
        }
        int dot = file.lastIndexOf('.');
        String ext = dot < 0 ? ".m3u8" : file.substring(dot);
        return dir + "timeshift_abs-" + startSec + ext + query;
    }

    private static String xcFromChannelUrl(String live, long startMs, long durationMs) throws IOException {
        URL url;
        try {
            url = new URL(live);
        } catch (MalformedURLException e) {
            throw new IOException("This channel has no catch-up");
        }
        String path = url.getPath();
        List<String> segments = new ArrayList<>();
        for (String part : path.split("/")) {
            if (!part.isEmpty()) {
                segments.add(part);
            }
        }
        int liveAt = -1;
        for (int i = 0; i < segments.size(); i++) {
            if (segments.get(i).equalsIgnoreCase("live")) {
                liveAt = i;
                break;
            }
        }
        int userAt = liveAt >= 0 ? liveAt + 1 : segments.size() - 3;
        if (userAt < 0 || segments.size() < userAt + 3) {
            throw new IOException("This channel has no catch-up");
        }
        String user = segments.get(userAt);
        String pass = segments.get(userAt + 1);
        String last = segments.get(userAt + 2);
        int dot = last.lastIndexOf('.');
        String id = dot < 0 ? last : last.substring(0, dot);
        if (id.isEmpty()) {
            throw new IOException("This channel has no catch-up");
        }
        String base = url.getProtocol() + "://" + url.getAuthority();
        return xcUrl(base, decodeSegment(user), decodeSegment(pass), id,
                startMs, startMs + Math.max(0, durationMs), null);
    }

    private static String decodeSegment(String s) {
        return M3uParser.decode(s, false);
    }

    private static String appendQuery(String base, String query) {
        String q = query == null ? "" : query.trim();
        while (q.startsWith("?") || q.startsWith("&")) {
            q = q.substring(1);
        }
        if (q.isEmpty()) {
            return base;
        }
        return base + (base.indexOf('?') >= 0 ? "&" : "?") + q;
    }

    private static String origin(String url) {
        try {
            URL u = new URL(url);
            return u.getProtocol() + "://" + u.getAuthority();
        } catch (MalformedURLException e) {
            return "";
        }
    }

    private static long number(String text) {
        if (text == null) {
            return 0;
        }
        String s = text.trim();
        if (s.isEmpty()) {
            return 0;
        }
        try {
            return (long) Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static double decimal(String text) {
        if (text == null) {
            return 0;
        }
        try {
            return Double.parseDouble(text.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    private static String lower(String s) {
        return s.toLowerCase(Locale.ROOT);
    }
}
