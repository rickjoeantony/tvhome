package dev.tvhome;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Sorts the assistant's adb_shell commands. Read-only and navigation commands run at once,
 * anything that touches TV Home itself is refused (the shell user could reconfigure it through
 * AssistantConfigReceiver), commands that hide what they run always ask, and the rest ask unless
 * the user turned confirmations off. An allowlist, not a denylist: an unknown command asks.
 * Plain Java, so the rules can be tested away from the TV.
 */
final class ShellPolicy {

    /** Runs without asking. */
    static final int SAFE = 0;
    /** Asks first when the user wants risky commands confirmed. */
    static final int ASK = 1;
    /** Uses shell tricks that hide the real command (expansions, quotes inside words): always asks. */
    static final int HIDDEN = 2;
    /** Never runs from the assistant. */
    static final int BLOCKED = 3;

    /** TV Home itself, its settings and keys, and what keeps its services alive. */
    private static final Pattern BLOCK = Pattern.compile("tvhome|assistantconfig|shared_prefs|run-as"
            + "|adb_keys|\\bsetprop\\b|\\bcmd\\s+role\\b|\\brole-holder\\b|\\bsettings\\s+reset\\b");
    /** Settings TV Home lives on; reading them is fine, changing them is not. */
    private static final Pattern OWN_SETTING = Pattern.compile("enabled_accessibility_services"
            + "|accessibility_enabled|voice_interaction_service|voice_recognition_service|\\bassistant\\b"
            + "|adb_enabled|adb_wifi_enabled");
    private static final Pattern CHANGE = Pattern.compile("\\b(?:put|delete|reset|insert|update|remove|disable"
            + "|enable|set)\\b");
    /** Commands that run other commands or decode them. */
    private static final Pattern TRICKS = Pattern.compile("eval|base64|xxd|exec|source|\\.|sh|bash|mksh|toybox"
            + "|busybox|xargs|env|nohup|timeout|nice|su|chroot");
    /** A path a read-only command may read: system state and shared storage. */
    private static final String PATH = "/(?:proc|sys|sdcard|storage|system|vendor|data/local/tmp)(?:/[^\\s;|&<>]*)?";
    private static final Pattern[] FIRST = {
            Pattern.compile("dumpsys(?:\\s+\\S+)*"),
            Pattern.compile("getprop(?:\\s+[\\w.-]+)?"),
            Pattern.compile("settings\\s+(?:get|list)\\s+(?:--user\\s+\\d+\\s+)?(?:system|secure|global)(?:\\s+[\\w.]+)?"),
            Pattern.compile("(?:pm|cmd\\s+package)\\s+(?:list|path|dump|resolve-activity|query-activities)\\b.*"),
            Pattern.compile("cmd\\s+media_session\\s+(?:list-sessions|dispatch\\s+\\w+)"),
            Pattern.compile("cmd\\s+wifi\\s+(?:status|list-networks|list-scan-results)"),
            Pattern.compile("ls(?:\\s+-[a-zA-Z1]+)*(?:\\s+[^\\s;|&<>-][^\\s;|&<>]*)*"),
            Pattern.compile("(?:cat|stat|wc)(?:\\s+-[a-zA-Z]+)*(?:\\s+" + PATH + ")+"),
            Pattern.compile("(?:head|tail)(?:\\s+-[nc]?\\s*\\d+)?(?:\\s+" + PATH + ")+"),
            Pattern.compile("ps(?:\\s+-{0,2}[\\w,=]+)*"),
            Pattern.compile("top(?:\\s+-b)?\\s+-n\\s*1(?:\\s+-[a-zA-Z]+(?:\\s+[\\w,]+)?)*"),
            Pattern.compile("(?:df|free)(?:\\s+-[a-zA-Z]+)*(?:\\s+" + PATH + ")*"),
            Pattern.compile("uptime|whoami|id|pwd|nproc|true|uname(?:\\s+-[a-zA-Z]+)?|date(?:\\s+\\+\\S+)?"),
            Pattern.compile("echo(?:\\s+.*)?"),
            Pattern.compile("sleep\\s+\\d{1,2}(?:\\.\\d+)?"),
            Pattern.compile("ip(?:\\s+-[46])?\\s+(?:a|addr|address|r|route|l|link|n|neigh)(?:\\s+(?:show|list|ls))?"
                    + "(?:\\s+(?:dev\\s+)?(?:wlan|eth|lo|p2p)[\\w.:-]*)?"),
            Pattern.compile("ifconfig(?:\\s+(?:wlan|eth|lo|p2p)[\\w.:-]*)?"),
            Pattern.compile("ping(?:\\s+-[cWw]\\s*\\d+)+\\s+[\\w.:-]+"),
            Pattern.compile("logcat(?:\\s+\\S+)*"),
            Pattern.compile("am\\s+start(?:-activity)?\\s+.+"),
            Pattern.compile("input(?:\\s+(?:keyboard|dpad|gamepad))?\\s+(?:keyevent|text|tap|swipe|press"
                    + "|keycombination)\\b.*"),
            Pattern.compile("wm\\s+(?:size|density)"),
    };
    /** Read-only filters after a pipe. */
    private static final Pattern FILTER = Pattern.compile("(?:grep|egrep|fgrep|head|tail|wc|sort|uniq|cut|tr)\\b.*");
    /** Flags that make logcat clear, resize or write instead of read. */
    private static final Pattern LOGCAT_WRITES = Pattern.compile("\\s-[a-zA-Z]*[cGPf]\\b|--(?:clear|prune|file"
            + "|buffer-size|rotate)");
    /** am start intents that lead to uninstalling, resetting or wiping, or open the assistant itself. */
    private static final Pattern NOT_NAVIGATION = Pattern.compile("delete|uninstall|master_clear|factory|reset"
            + "|wipe|clear|assist|voice_command", Pattern.CASE_INSENSITIVE);
    /** dumpsys arguments that make a service change state (battery, doze, ...) instead of reporting it. */
    private static final Pattern DUMPSYS_CHANGES = Pattern.compile("\\s(?:set|reset|unplug|force-\\S*|unforce"
            + "|disable|enable|step|light-step|kill\\S*|clear|put|delete|add|remove|\\S*whitelist)(?=\\s|$)");
    /** Keys that open the system assistant, which is TV Home's own listening panel. */
    private static final Pattern ASSIST_KEY = Pattern.compile("(?:^|\\s)(?:84|219|231|201|(?:KEYCODE_)?(?:SEARCH"
            + "|ASSIST|VOICE_ASSIST|BUTTON_14))(?=\\s|$)", Pattern.CASE_INSENSITIVE);
    private static final Pattern ALLOWED_REDIRECT = Pattern.compile("^(?:[012&]?>\\s*/dev/null\\b|2>&1)");

    private ShellPolicy() {
    }

    /** SAFE, ASK, HIDDEN or BLOCKED for a whole command line. */
    static int check(String command) {
        String text = command == null ? "" : command.trim();
        if (text.isEmpty()) {
            return ASK;
        }
        String plain = text.toLowerCase(Locale.ROOT).replaceAll("[\"'\\\\]", "").replaceAll("\\s+", " ");
        if (BLOCK.matcher(plain).find() || OWN_SETTING.matcher(plain).find() && CHANGE.matcher(plain).find()) {
            return BLOCKED;
        }
        List<String> segments = new ArrayList<>();
        int verdict = split(text, segments);
        if (verdict == HIDDEN) {
            return HIDDEN;
        }
        for (String segment : segments) {
            boolean filter = segment.startsWith("|");
            String part = (filter ? segment.substring(1) : segment).trim();
            String word = part.split("\\s+", 2)[0];
            if (TRICKS.matcher(word.substring(word.lastIndexOf('/') + 1)).matches()
                    || part.matches(".*\\s-(?:exec|execdir|ok)\\s.*")) {
                return HIDDEN;
            }
            if (filter ? !FILTER.matcher(part).matches() : !part.isEmpty() && !first(part)) {
                verdict = ASK;
            }
        }
        return verdict;
    }

    /** True when a check() verdict needs the user's yes before running. */
    static boolean mustAsk(int verdict, boolean confirmRisky) {
        return verdict == HIDDEN || verdict == ASK && confirmRisky;
    }

    private static boolean first(String part) {
        for (Pattern pattern : FIRST) {
            if (pattern.matcher(part).matches()) {
                if (part.startsWith("logcat")) {
                    return !LOGCAT_WRITES.matcher(part).find();
                }
                if (part.startsWith("am")) {
                    return !NOT_NAVIGATION.matcher(part).find();
                }
                if (part.startsWith("dumpsys")) {
                    return !DUMPSYS_CHANGES.matcher(part).find();
                }
                if (part.startsWith("input")) {
                    return !ASSIST_KEY.matcher(part).find();
                }
                return !part.contains("..");
            }
        }
        return false;
    }

    /**
     * Splits text into simple commands at unquoted ; && || | and newlines; a segment after a pipe
     * starts with "|". Redirections to /dev/null are dropped. Returns SAFE when the segments decide,
     * ASK for other redirections or a background &, HIDDEN for expansions, escapes, control
     * characters or quotes glued to a word.
     */
    private static int split(String text, List<String> segments) {
        StringBuilder current = new StringBuilder();
        int result = SAFE;
        char quote = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            char prev = i > 0 ? text.charAt(i - 1) : ' ';
            char next = i + 1 < text.length() ? text.charAt(i + 1) : ' ';
            if (c < ' ' && c != '\n' && c != '\t') {
                return HIDDEN;
            }
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                    if (!boundary(next)) {
                        return HIDDEN; // 'p'm
                    }
                } else if (quote == '"' && (c == '$' || c == '`' || c == '\\')) {
                    return HIDDEN;
                }
                current.append(c);
                continue;
            }
            if (c == '\'' || c == '"') {
                if (!boundary(prev)) {
                    return HIDDEN; // p''m
                }
                quote = c;
                current.append(c);
            } else if (c == '$' || c == '`' || c == '\\') {
                return HIDDEN;
            } else if (c == ';' || c == '\n' || c == '&' && next == '&' || c == '|' && next == '|') {
                segments.add(current.toString());
                current.setLength(0);
                if (c == '&' || c == '|') {
                    i++;
                }
            } else if (c == '|') {
                segments.add(current.toString());
                current.setLength(0);
                current.append('|');
            } else if (c == '>' || c == '<' || c == '&') {
                boolean fd = c == '>' && i > 0 && prev >= '0' && prev <= '2'
                        && (i < 2 || Character.isWhitespace(text.charAt(i - 2)));
                int start = fd ? i - 1 : i;
                Matcher redirect = ALLOWED_REDIRECT.matcher(text.substring(start));
                if (c != '<' && redirect.find()) {
                    if (fd) {
                        current.setLength(current.length() - 1);
                    }
                    i = start + redirect.end() - 1;
                } else {
                    result = ASK; // writes a file, reads one in, or runs in the background
                }
            } else {
                current.append(c);
            }
        }
        if (quote != 0) {
            return HIDDEN;
        }
        segments.add(current.toString());
        return result;
    }

    private static boolean boundary(char c) {
        return Character.isWhitespace(c) || c == '|' || c == ';' || c == '&' || c == '(' || c == ')';
    }
}
