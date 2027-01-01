package dev.tvhome;

import android.content.Context;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns simple, unambiguous requests ("channel 755", "volume up", "open YouTube") into AgentTools
 * calls, so they happen at once instead of after seconds of model round trips. Anything it is not
 * sure of, or that asks for more ("open YouTube and search lofi"), gives null and goes to the model.
 * parse is plain Java over a Catalog, so it can be tested away from the TV.
 */
final class QuickCommands {

    /** What parsing needs from the TV. Each is read only when a request needs it. */
    interface Catalog {
        /** Channel number to name; empty when the channel list is unavailable. */
        Map<String, String> channels();

        /** Package to label of the launchable apps. */
        Map<String, String> apps();

        /** The app in front as "package/.Activity" or a package; "" when unknown. */
        default String foreground() {
            return "";
        }

        /** IPTV channels whose names match query, best first; empty without IPTV sources. */
        default List<IptvChannel> iptv(String query) {
            return Collections.emptyList();
        }

        /** The name of the IPTV source with this id. */
        default String iptvSource(String sourceId) {
            return "IPTV";
        }

        /** Whether there is a programme guide to open: Airtel's, on its box only. */
        default boolean guide() {
            return true;
        }
    }

    /** The tool calls for a request and what to say when they all succeed. */
    static final class Match {
        final List<LlmClient.ToolCall> calls;
        private final String reply;

        private Match(String reply, String tool, String arg, Object value) {
            String args = arg == null ? "{}" : "{\"" + arg + "\":" + (value instanceof String
                    ? "\"" + ((String) value).replace("\\", "\\\\").replace("\"", "\\\"") + "\"" : value) + "}";
            calls = Collections.singletonList(new LlmClient.ToolCall("call_quick" + IDS.incrementAndGet(), tool, args));
            this.reply = reply;
        }

        /** The reply, with the level set_volume reported when there is one. */
        String reply(String lastResult) {
            Matcher level = VOLUME_RESULT.matcher(lastResult == null ? "" : lastResult);
            LlmClient.ToolCall call = calls.get(0);
            return call.name.equals("set_volume") && !call.argsJson.contains("\"mute\"") && level.find()
                    ? "Volume " + level.group(1) + "." : reply;
        }
    }

    private static final AtomicInteger IDS = new AtomicInteger();
    private static final String AIRTEL_TV = "com.airtel.tv";
    private static final Pattern VOLUME_RESULT = Pattern.compile("^Volume (\\d+)%");
    private static final Pattern NOT_WORD = Pattern.compile("[^\\p{L}\\p{M}\\p{N}]+");
    private static final Pattern FILLER_START = Pattern.compile("^(?:(?:hey|hi|hello|ok|okay|so|now|just|kindly"
            + "|can you|could you|would you|will you|i want to|i wanna|i would like to|i d like to|let s|lets) )+");
    private static final Pattern FILLER_END = Pattern.compile("(?: (?:now|for me|thanks|thank you))+$");
    private static final String PLAYING = "(?: (?:it|this|that|video|the video|the movie|the show|the episode"
            + "|the song|the music|playback))?";
    /** Regex, tool, argument, value, reply. Rows are whole requests, so their order doesn't matter. */
    private static final String[][] FIXED = {
            {"(?:go |take me |go back |back )?(?:to )?(?:the )?home(?: screen| page)?", "press_key", "key", "home", "Opened Home."},
            {"(?:go |press (?:the )?)?back(?: button| key)?", "press_key", "key", "back", "Went back."},
            {"(?:(?:open|show|show me|go to) )?(?:the )?(?:(?:tv|airtel|programme|program|channel) )?guide"
                    + "|(?:(?:open|show) )?(?:the )?epg", "open_guide", null, null, "Opened the TV guide."},
            {"(?:(?:open|show|go to) )?(?:the )?(?:tv ?home|home|launcher)(?: s)? settings", "open_settings", "page", "tvhome",
                    "Opened TV Home settings."},
            {"(?:(?:open|show|go to) )?(?:the )?(?:(?:tv|system|android) )?settings", "open_settings", "page", "settings",
                    "Opened Settings."},
            {"mute(?: (?:the )?(?:tv|sound|volume|audio))?", "set_volume", "mute", "true", "Muted."},
            {"un ?mute(?: (?:the )?(?:tv|sound|volume|audio))?", "set_volume", "mute", "false", "Unmuted."},
            {"channel up|(?:(?:go|switch|change) to )?(?:the )?next channel", "press_key", "key", "channel_up", "Channel up."},
            {"channel down|(?:(?:go|switch|change) to )?(?:the )?previous channel", "press_key", "key", "channel_down",
                    "Channel down."},
            {"pause" + PLAYING, "media_control", "action", "pause", "Paused."},
            {"(?:play|resume|unpause)" + PLAYING, "media_control", "action", "play", "Playing."},
            {"stop" + PLAYING, "media_control", "action", "stop", "Stopped."},
            {"(?:play |skip to |go to )?(?:the )?next(?: one| video| episode| song| track)?", "media_control", "action",
                    "next", "Skipped to the next one."},
            {"(?:play |go to |go back to )?(?:the )?previous(?: one| video| episode| song| track)?", "media_control",
                    "action", "previous", "Back to the previous one."},
            {"(?:fast ?forward|forward)" + PLAYING, "media_control", "action", "fast_forward", "Fast forwarding."},
            {"rewind" + PLAYING, "media_control", "action", "rewind", "Rewinding."},
    };
    private static final Pattern[] FIXED_PATTERNS = new Pattern[FIXED.length];
    private static final Pattern VOLUME_UP = Pattern.compile("(?:(?:turn up|increase|raise) (?:the )?volume"
            + "|(?:turn )?(?:the )?volume up|(?:make it )?louder)(?: by (.+?))?(?: percent)?");
    private static final Pattern VOLUME_DOWN = Pattern.compile("(?:(?:turn down|decrease|lower|reduce) (?:the )?volume"
            + "|(?:turn )?(?:the )?volume down|(?:make it )?(?:quieter|softer))(?: by (.+?))?(?: percent)?");
    private static final Pattern VOLUME_LEVEL = Pattern.compile(
            "(?:(?:set|turn|change|put|make) )?(?:the )?volume (?:level )?(?:to |at )?(.+?)(?: percent)?");
    private static final int VOLUME_STEP = 10;
    /** Longer verbs first, so "tune to 755" is not "tune" + "to 755". */
    private static final Pattern REQUEST = Pattern.compile("(?:(tune in to|tune into|tune to|tune|turn on|turn to"
            + "|put on|switch to|change to|go to|channel|watch|play|open|launch|start|run) )?(?:the )?(.+)");
    private static final List<String> CHANNEL_VERBS = Arrays.asList("tune in to", "tune into", "tune to", "tune",
            "turn on", "turn to", "put on", "switch to", "change to", "go to", "channel", "watch", "play", "open");
    private static final List<String> APP_VERBS = Arrays.asList("open", "launch", "start", "run", "go to", "switch to");
    private static final Pattern CHANNEL_WORD = Pattern.compile("(?:channel(?: number| no)?|number) (.+)");
    private static final Map<String, Integer> NUMBERS = new HashMap<>();
    /** Spoken app names, without spaces, to their package. */
    private static final Map<String, String> ALIASES = new HashMap<>();

    static {
        for (int i = 0; i < FIXED.length; i++) {
            FIXED_PATTERNS[i] = Pattern.compile(FIXED[i][0]);
        }
        String[] small = {"zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten",
                "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen"};
        for (int i = 0; i < small.length; i++) {
            NUMBERS.put(small[i], i);
        }
        String[] tens = {"twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety"};
        for (int i = 0; i < tens.length; i++) {
            NUMBERS.put(tens[i], 20 + 10 * i);
        }
        NUMBERS.put("oh", 0);
        NUMBERS.put("o", 0);
        String[][] aliases = {
                {"com.google.android.youtube.tv", "youtube"},
                {"in.startv.hotstar", "hotstar", "jiohotstar", "disneyhotstar"},
                {"tv.airtel.xstream.tvapp", "xstream", "xstreamplay", "airtelxstream", "airtelxstreamplay"},
                {"org.videolan.vlc", "vlc", "vlcplayer"},
                {"org.xbmc.kodi", "kodi"},
                {"com.lagradost.cloudstream3", "cloudstream"},
                {"org.mozilla.firefox", "firefox", "browser"},
        };
        for (String[] app : aliases) {
            for (int i = 1; i < app.length; i++) {
                ALIASES.put(app[i], app[0]);
            }
        }
    }

    private QuickCommands() {
    }

    /** The TV's channel list and apps for parse. Call off the main thread. */
    static Catalog catalog(Context context) {
        Context app = context.getApplicationContext();
        return new Catalog() {
            @Override
            public Map<String, String> channels() {
                if (AirtelTv.isAirtelBox(app)) {
                    return AirtelTv.channelNames(app);
                }
                // Elsewhere the default source's, whose numbers tune_channel and digits on Home use.
                Map<String, String> names = new HashMap<>();
                String id = ChannelBrowser.defaultSourceId(app);
                for (IptvChannel channel : id.isEmpty() ? Collections.<IptvChannel>emptyList()
                        : IptvStore.channels(app, id)) {
                    if (!channel.number.isEmpty()) {
                        names.putIfAbsent(ChannelStore.normalize(channel.number), channel.name);
                    }
                }
                return names;
            }

            @Override
            public Map<String, String> apps() {
                AppStore store = new AppStore(app);
                Map<String, String> apps = new HashMap<>();
                for (AppEntry entry : store.load("az")) {
                    apps.put(entry.packageName, entry.label);
                }
                for (AppEntry entry : store.hidden()) {
                    apps.put(entry.packageName, entry.label);
                }
                return apps;
            }

            @Override
            public String foreground() {
                AgentService service = AgentService.instance();
                String shown = service == null ? null : service.foreground();
                return shown == null ? "" : shown;
            }

            @Override
            public List<IptvChannel> iptv(String query) {
                return IptvStore.search(app, query);
            }

            @Override
            public String iptvSource(String sourceId) {
                IptvSource source = IptvStore.source(app, sourceId);
                return source == null ? "IPTV" : AgentTools.sourceName(source);
            }

            @Override
            public boolean guide() {
                return AirtelTv.isAirtelBox(app);
            }
        };
    }

    /**
     * True for a short reply that is more likely an answer to the assistant's question than a
     * command: "thirty", "the HD one", "stop". "channel 755" or "volume up" still say what they are.
     */
    static boolean looksLikeAnswer(String request) {
        String text = normalize(request);
        return text.split(" ").length <= 3
                && !text.matches("(?:channel|tune|volume|mute|unmute|open|launch|start|put on) .*");
    }

    /** A tool result that means the request should go to the model instead. */
    static boolean failed(String result) {
        return result == null || result.startsWith("Error") || result.startsWith("No ");
    }

    /**
     * The calls for request, or null when it isn't a simple command this is sure about. Callers skip
     * this while the assistant waits for an answer, so "thirty" or "stop" reach the model.
     */
    static Match parse(String request, Catalog catalog) {
        String text = normalize(request);
        if (text.isEmpty()) {
            return null;
        }
        for (int i = 0; i < FIXED.length; i++) {
            if (FIXED_PATTERNS[i].matcher(text).matches()) {
                if ("open_guide".equals(FIXED[i][1]) && !catalog.guide()) {
                    return null; // no guide to open: the model answers
                }
                if ("media_control".equals(FIXED[i][1]) && catalog.foreground().startsWith(AIRTEL_TV)) {
                    // Airtel's live player has no media session: media keys do nothing there.
                    switch (FIXED[i][3]) {
                        case "next": return new Match("Channel up.", "press_key", "key", "channel_up");
                        case "previous": return new Match("Channel down.", "press_key", "key", "channel_down");
                        default: return null;
                    }
                }
                return new Match(FIXED[i][4], FIXED[i][1], FIXED[i][2], FIXED[i][3]);
            }
        }
        Match volume = volume(text);
        if (volume != null) {
            return volume;
        }
        Matcher parts = REQUEST.matcher(text);
        if (!parts.matches()) {
            return null;
        }
        String verb = parts.group(1) == null ? "" : parts.group(1);
        String target = parts.group(2);
        boolean tv = verb.isEmpty() || CHANNEL_VERBS.contains(verb);
        Matcher keyword = CHANNEL_WORD.matcher(target);
        String number = number(keyword.matches() ? keyword.group(1) : target);
        if (tv && number != null) {
            // Without the list to check against, a bare "two" may be an answer to the model, not a channel.
            Map<String, String> channels = catalog.channels();
            boolean asked = !verb.isEmpty() || keyword.matches();
            return channels.containsKey(number) || channels.isEmpty() && asked
                    ? tune(number, channels.get(number)) : null;
        }
        if (verb.isEmpty()) {
            return null; // a bare name could be anything
        }
        String spoken = target.replaceFirst("^channel ", "").replaceFirst(" channel$", "");
        Match channel = tv ? channel(spoken, catalog.channels()) : null;
        Match app = APP_VERBS.contains(verb) ? app(target.replaceFirst(" (?:app|application)$", ""), catalog.apps()) : null;
        if (tv && channel == null && app == null) {
            return iptv(spoken, catalog);
        }
        return channel != null && app != null ? null : channel != null ? channel : app;
    }

    /** Lower case, punctuation as spaces, without "please", "hey", "can you" and the like. */
    static String normalize(String request) {
        String text = " " + NOT_WORD.matcher(request.toLowerCase(Locale.ROOT)).replaceAll(" ") + " ";
        text = text.replaceAll(" (?:please )+", " ").trim();
        text = FILLER_START.matcher(text).replaceFirst("");
        return FILLER_END.matcher(text).replaceFirst("").trim();
    }

    private static Match volume(String text) {
        for (Pattern pattern : new Pattern[]{VOLUME_UP, VOLUME_DOWN}) {
            Matcher m = pattern.matcher(text);
            if (m.matches()) {
                String by = m.group(1) == null ? String.valueOf(VOLUME_STEP) : number(m.group(1));
                if (by == null || Integer.parseInt(by) > 100) {
                    return null;
                }
                boolean up = pattern == VOLUME_UP;
                return new Match(up ? "Volume up." : "Volume down.", "set_volume", "delta",
                        up ? Integer.parseInt(by) : -Integer.parseInt(by));
            }
        }
        Matcher m = VOLUME_LEVEL.matcher(text);
        String level = m.matches() ? number(m.group(1)) : null;
        return level == null || Integer.parseInt(level) > 100 ? null
                : new Match("Volume " + level + ".", "set_volume", "level", Integer.parseInt(level));
    }

    private static Match tune(String number, String name) {
        return new Match(name == null || name.isEmpty() ? "Tuned to channel " + number + "."
                : "Tuned to " + name + ", " + number + ".", "tune_channel", "number", number);
    }

    /**
     * The one channel the name means: equal to its name without spaces, HD or TV, else the start of
     * exactly one name that no other name contains. An SD and HD pair counts as one; the HD one unless
     * the user said SD (the household watches HD, and the assistant's guide says the same).
     */
    private static Match channel(String spoken, Map<String, String> channels) {
        String wanted = channelKey(spoken);
        if (wanted.isEmpty()) {
            return null;
        }
        List<String> exact = new ArrayList<>();
        List<String> prefix = new ArrayList<>();
        boolean shared = false;
        for (Map.Entry<String, String> channel : channels.entrySet()) {
            String key = channelKey(channel.getValue());
            if (key.equals(wanted)) {
                exact.add(channel.getKey());
            } else if (key.startsWith(wanted)) {
                prefix.add(channel.getKey());
            } else if (squash(channel.getValue()).contains(wanted)) {
                shared = true;
            }
        }
        List<String> found = !exact.isEmpty() ? exact : wanted.length() >= 3 && !shared ? prefix
                : Collections.<String>emptyList();
        String sd = null;
        String hd = null;
        for (String number : found) {
            boolean isHd = words(channels.get(number)).contains("hd");
            if (isHd ? hd != null : sd != null) {
                return null; // two channels that sound the same
            }
            if (isHd) {
                hd = number;
            } else {
                sd = number;
            }
        }
        if (sd != null && hd != null && !channelKey(channels.get(sd)).equals(channelKey(channels.get(hd)))) {
            return null; // two different channels starting the same way
        }
        String number = words(spoken).contains("sd") ? (sd != null ? sd : hd) : (hd != null ? hd : sd);
        return number == null ? null : tune(number, channels.get(number));
    }

    /**
     * An IPTV channel named exactly as spoken (the HD twin unless the user said SD), when no Airtel
     * channel name (elsewhere the default source's) has the words in it: Airtel comes first, and
     * among a playlist's thousands of names only an equal one is sure enough. Not without Airtel's
     * list, which can't say Airtel lacks it.
     */
    private static Match iptv(String spoken, Catalog catalog) {
        String wanted = channelKey(spoken);
        Map<String, String> channels = catalog.channels();
        if (wanted.isEmpty() || channels.isEmpty()) {
            return null;
        }
        for (String name : channels.values()) {
            if (channelKey(name).startsWith(wanted) || squash(name).contains(wanted)) {
                return null;
            }
        }
        boolean sd = words(spoken).contains("sd");
        IptvChannel best = null;
        for (IptvChannel channel : catalog.iptv(spoken)) {
            if (channelKey(channel.name).equals(wanted) && (best == null
                    || words(best.name).contains("hd") == sd && words(channel.name).contains("hd") != sd)) {
                best = channel;
            }
        }
        return best == null ? null : new Match("Playing " + best.name + " from " + catalog.iptvSource(best.sourceId)
                + ".", "tune_channel", "key", best.key());
    }

    /** "Sun TV HD" is "sun", "KTV" is "k", "Star Sports 1" is "starsports1", as is "star sports one". */
    private static String channelKey(String name) {
        StringBuilder key = new StringBuilder();
        for (String word : words(name)) {
            Integer n = NUMBERS.get(word);
            if (!word.equals("hd") && !word.equals("sd") && !word.equals("tv")) {
                key.append(n != null && n > 0 && n < 10 ? String.valueOf(n) : word);
            }
        }
        String joined = key.toString();
        return joined.length() > 2 && joined.endsWith("tv") ? joined.substring(0, joined.length() - 2) : joined;
    }

    /** An installed app by alias or by its exact label, ignoring spaces and punctuation. */
    private static Match app(String spoken, Map<String, String> apps) {
        String wanted = squash(spoken);
        String pkg = ALIASES.get(wanted);
        if (pkg == null) {
            for (Map.Entry<String, String> app : apps.entrySet()) {
                if (squash(app.getValue()).equals(wanted)) {
                    if (pkg != null) {
                        return null;
                    }
                    pkg = app.getKey();
                }
            }
        }
        String label = pkg == null ? null : apps.get(pkg);
        return label == null ? null : new Match("Opened " + label + ".", "launch_app", "name_or_package", pkg);
    }

    /**
     * Digits for "755", "7 55", "seven five five", "seven fifty five", "seven double five" or "seven
     * hundred and fifty five"; null when text is anything else.
     */
    static String number(String text) {
        String[] words = text.split(" ");
        StringBuilder digits = new StringBuilder();
        for (int i = 0; i < words.length; i++) {
            String word = words[i];
            Integer value = NUMBERS.get(word);
            Integer next = i + 1 < words.length ? NUMBERS.get(words[i + 1]) : null;
            if (word.matches("\\d+")) {
                digits.append(word);
            } else if ((word.equals("double") || word.equals("triple")) && next != null && next < 10) {
                digits.append(next).append(next).append(word.equals("triple") ? String.valueOf(next) : "");
                i++;
            } else if (value == null) {
                return null;
            } else if (value < 10 && i + 1 < words.length && words[i + 1].equals("hundred")) {
                int from = i + 2 < words.length && words[i + 2].equals("and") ? i + 3 : i + 2;
                int below = from == words.length ? 0 : belowHundred(Arrays.copyOfRange(words, from, words.length));
                if (below < 0) {
                    return null;
                }
                digits.append(value * 100 + below);
                break;
            } else if (value >= 20 && next != null && next > 0 && next < 10) {
                digits.append(value + next);
                i++;
            } else {
                digits.append(value);
            }
        }
        if (digits.length() == 0 || digits.length() > 4) {
            return null;
        }
        return digits.toString().replaceFirst("^0+(?=\\d)", "");
    }

    /** "fifty five" is 55, "twelve" 12, "five" 5; -1 for anything else. */
    private static int belowHundred(String[] words) {
        Integer first = NUMBERS.get(words[0]);
        if (first == null || words.length > 2) {
            return -1;
        }
        if (words.length == 1) {
            return first;
        }
        Integer unit = NUMBERS.get(words[1]);
        return first >= 20 && unit != null && unit > 0 && unit < 10 ? first + unit : -1;
    }

    private static List<String> words(String text) {
        return Arrays.asList(NOT_WORD.matcher(text.toLowerCase(Locale.ROOT)).replaceAll(" ").trim().split(" "));
    }

    /** "F-Droid" is "fdroid", so "f droid" finds it. */
    private static String squash(String text) {
        return NOT_WORD.matcher(text.toLowerCase(Locale.ROOT)).replaceAll("");
    }
}
