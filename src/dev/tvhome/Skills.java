package dev.tvhome;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Resources;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * The assistant's knowledge of this TV, kept apart from AgentLoop so the always-on part of the
 * prompt stays small: a core (res/raw/tv_skill) that rides on every request plus a one-line index
 * of skills the model loads by name when a request needs one. Built-in skills ship as
 * res/raw/skill_NAME.md; the user's (from a computer) and the assistant's learned ones are
 * markdown files in files/skills. Used from the agent thread, Settings and the config receiver,
 * so every entry point is synchronized.
 */
final class Skills {

    static final String BUILT_IN = "built-in";
    static final String USER = "user";
    static final String LEARNED = "learned";
    /** A loaded skill must fit in one tool result, which AgentTools cuts at 6,000 characters. */
    static final int MAX_BODY = 5500;
    static final int MAX_DESCRIPTION = 200;
    /** User and learned skills together. */
    static final int MAX_OWN = 40;
    /** Looked up by name, so a missing res/raw file drops that skill instead of breaking the build. */
    private static final String[] BUILT_IN_NAMES = {"live_tv", "apps_and_search", "youtube_and_music",
            "playback_and_volume", "settings_pages", "screen_navigation", "device_tasks",
            "troubleshooting", "tamil_requests", "live_facts", "power_and_sleep", "files_and_casting",
            "tv_home", "iptv"};
    /** Built-in skills about Airtel's live TV, left out on other devices. */
    private static final List<String> AIRTEL_SKILLS = Collections.singletonList("live_tv");
    /** Built-in lines starting so are only for the Airtel box, or only for other devices (forDevice). */
    private static final String AIRTEL_LINE = "[airtel] ", OTHER_LINE = "[other] ";

    /** One skill; immutable, so lists can be handed to any thread. */
    static final class Skill {
        final String name;
        final String description;
        final String source;
        final String body;

        Skill(String name, String description, String source, String body) {
            this.name = name;
            this.description = description;
            this.source = source;
            this.body = body;
        }
    }

    private static List<Skill> all;
    private static String section;

    private Skills() {
    }

    /** The core plus the skill index, for every system prompt; "" when the build has neither. */
    static synchronized String promptSection(Context c) {
        if (section == null) {
            StringBuilder text = new StringBuilder(forDevice(c, readRaw(c, "tv_skill")));
            String index = index(c);
            if (!index.isEmpty()) {
                text.append("\n\nSkills (load_skill with the name):\n").append(index);
            }
            section = text.toString().trim();
        }
        return section;
    }

    /** "- name: description" per skill; the user's are marked [yours], the assistant's [learned]. */
    static synchronized String index(Context c) {
        StringBuilder out = new StringBuilder();
        for (Skill skill : all(c)) {
            out.append("- ").append(skill.name)
                    .append(USER.equals(skill.source) ? " [yours]" : LEARNED.equals(skill.source) ? " [learned]" : "")
                    .append(": ").append(skill.description).append('\n');
        }
        return out.toString().trim();
    }

    /** Built-in skills first, then the user's, then learned ones, each group by name. */
    static synchronized List<Skill> all(Context c) {
        if (all == null) {
            List<Skill> skills = new ArrayList<>();
            for (String name : BUILT_IN_NAMES) {
                if (AIRTEL_SKILLS.contains(name) && !AirtelTv.isAirtelBox(c)) {
                    continue;
                }
                String text = forDevice(c, readRaw(c, "skill_" + name));
                if (!text.isEmpty()) {
                    skills.add(parse(name, BUILT_IN, text));
                }
            }
            List<Skill> own = new ArrayList<>();
            File[] files = dir(c).listFiles();
            for (File file : files == null ? new File[0] : files) {
                String name = file.getName();
                if (!name.endsWith(".md") || isBuiltIn(name.substring(0, name.length() - 3))) {
                    continue;
                }
                try {
                    own.add(parse(name.substring(0, name.length() - 3), null, read(file)));
                } catch (IOException e) {
                    // an unreadable file is left out of the index
                }
            }
            own.sort((a, b) -> a.source.equals(b.source) ? a.name.compareTo(b.name)
                    : USER.equals(a.source) ? -1 : 1);
            skills.addAll(own);
            all = Collections.unmodifiableList(skills);
        }
        return all;
    }

    static synchronized Skill find(Context c, String name) {
        String wanted = sanitise(name);
        for (Skill skill : all(c)) {
            if (skill.name.equals(wanted)) {
                return skill;
            }
        }
        return null;
    }

    /** load_skill's result: the skill's body under a header, or the index when there's no such skill. */
    static synchronized String load(Context c, String name) {
        Skill skill = find(c, name);
        if (skill == null) {
            return "No skill named \"" + name + "\". Skills:\n" + index(c);
        }
        return "Skill " + skill.name + " (" + skill.source + "):\n"
                + (LEARNED.equals(skill.source) ? "Learned from an earlier task; check the screen at each"
                        + " step, things may have changed.\n" : "")
                + skill.body;
    }

    /** Why a skill can't be saved under name from source, or null when it can. */
    static synchronized String problem(Context c, String source, String name, String body) {
        String clean = sanitise(name);
        if (clean.isEmpty()) {
            return "the name needs letters or digits";
        }
        if (isBuiltIn(clean)) {
            return clean + " is a built-in skill and can't be replaced";
        }
        String text = body == null ? "" : body.trim();
        if (text.isEmpty()) {
            return "the skill is empty";
        }
        if (text.length() > MAX_BODY) {
            return "the skill is " + text.length() + " characters; the most is " + MAX_BODY;
        }
        Skill old = find(c, clean);
        if (old != null && LEARNED.equals(source) && USER.equals(old.source)) {
            return "the user has a skill named " + clean + "; pick another name";
        }
        int own = 0;
        for (Skill skill : all(c)) {
            own += BUILT_IN.equals(skill.source) ? 0 : 1;
        }
        if (old == null && own >= MAX_OWN) {
            return "there are already " + MAX_OWN + " skills; delete one first";
        }
        return null;
    }

    /**
     * Adds or replaces a user or learned skill. body may start with its own front matter, which
     * then supplies the description when none is given. Returns null when saved, else why not.
     */
    static synchronized String save(Context c, String source, String name, String description, String body) {
        Skill given = parse(sanitise(name), source, body == null ? "" : body);
        String problem = problem(c, source, name, given.body);
        if (problem != null) {
            return problem;
        }
        String about = oneLine(description);
        if (about.isEmpty()) {
            about = given.description;
        }
        String text = "---\nname: " + given.name + "\ndescription: " + about + "\nsource: " + source
                + "\n---\n" + given.body.trim() + "\n";
        File dir = dir(c);
        File file = new File(dir, given.name + ".md");
        File temp = new File(dir, given.name + ".md.tmp");
        try {
            if (!dir.isDirectory() && !dir.mkdirs()) {
                return "can't create the skills folder";
            }
            try (FileOutputStream out = new FileOutputStream(temp)) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
            }
            if (!temp.renameTo(file)) {
                temp.delete();
                return "can't write the skill file";
            }
        } catch (IOException e) {
            temp.delete();
            return "can't write the skill file: " + e.getMessage();
        } finally {
            changed();
        }
        return null;
    }

    /** Removes a user or learned skill; false for built-in or unknown names. */
    static synchronized boolean delete(Context c, String name) {
        Skill skill = find(c, name);
        if (skill == null || BUILT_IN.equals(skill.source)) {
            return false;
        }
        boolean deleted = new File(dir(c), skill.name + ".md").delete();
        changed();
        return deleted;
    }

    static boolean isBuiltIn(String name) {
        return Arrays.asList(BUILT_IN_NAMES).contains(name);
    }

    /** Lower case letters, digits, _ and -, at most 40; spaces become _. */
    static String sanitise(String name) {
        String clean = name == null ? "" : name.trim().toLowerCase(Locale.ROOT)
                .replaceAll("\\s+", "_").replaceAll("[^a-z0-9_-]", "");
        return clean.length() <= 40 ? clean : clean.substring(0, 40);
    }

    /** Whether save_skill is offered to the model; on by default, as every save is confirmed on screen. */
    static boolean learningAllowed(Context c) {
        return prefs(c).getBoolean("learn", true);
    }

    static void setLearningAllowed(Context c, boolean on) {
        prefs(c).edit().putBoolean("learn", on).apply();
    }

    /** res/raw/name read as UTF-8, looked up by name so TV Home builds without it. */
    static String readRaw(Context c, String name) {
        int id = c.getResources().getIdentifier(name, "raw", c.getPackageName());
        if (id == 0) {
            return "";
        }
        try (InputStream in = c.getResources().openRawResource(id)) {
            return readAll(in).trim();
        } catch (IOException | Resources.NotFoundException e) {
            return "";
        }
    }

    /** A built-in text's lines for this device: AIRTEL_LINE ones on the Airtel box, OTHER_LINE ones elsewhere, unmarked ones on both. */
    private static String forDevice(Context c, String text) {
        boolean airtel = AirtelTv.isAirtelBox(c);
        String mine = airtel ? AIRTEL_LINE : OTHER_LINE;
        String theirs = airtel ? OTHER_LINE : AIRTEL_LINE;
        List<String> lines = new ArrayList<>();
        for (String line : text.split("\n", -1)) {
            if (!line.startsWith(theirs)) {
                lines.add(line.startsWith(mine) ? line.substring(mine.length()) : line);
            }
        }
        return String.join("\n", lines).trim();
    }

    // --- Files -----------------------------------------------------------------------------------

    /**
     * Splits optional front matter ("---", "key: value" lines, "---") from the body. The name
     * always comes from the file or caller; a missing description falls back to the first line.
     */
    private static Skill parse(String name, String source, String text) {
        String body = text.replace("\r\n", "\n").trim();
        String description = "";
        String declared = "";
        if (body.startsWith("---\n")) {
            int end = body.indexOf("\n---", 3);
            if (end > 0) {
                for (String line : body.substring(4, Math.max(4, end)).split("\n")) {
                    int colon = line.indexOf(':');
                    String key = colon < 0 ? "" : line.substring(0, colon).trim();
                    String value = colon < 0 ? "" : line.substring(colon + 1).trim();
                    if (key.equals("description")) {
                        description = value;
                    } else if (key.equals("source")) {
                        declared = value;
                    }
                }
                int next = body.indexOf('\n', end + 1);
                body = next < 0 ? "" : body.substring(next + 1).trim();
            }
        }
        if (source == null) {
            source = LEARNED.equals(declared) ? LEARNED : USER;
        }
        if (body.length() > MAX_BODY) {
            body = body.substring(0, MAX_BODY);
        }
        description = oneLine(description);
        if (description.isEmpty()) {
            description = oneLine(body.split("\n", 2)[0].replaceFirst("^[#\\-*\\s]+", ""));
        }
        return new Skill(name, description, source, body);
    }

    private static String oneLine(String text) {
        String line = text == null ? "" : text.replaceAll("\\s+", " ").trim();
        return line.length() <= MAX_DESCRIPTION ? line : line.substring(0, MAX_DESCRIPTION);
    }

    private static void changed() {
        all = null;
        section = null;
    }

    private static File dir(Context c) {
        return new File(c.getFilesDir(), "skills");
    }

    private static String read(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            return readAll(in);
        }
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int n; (n = in.read(buffer)) > 0; ) {
            out.write(buffer, 0, n);
        }
        return out.toString("UTF-8");
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("skills", Context.MODE_PRIVATE);
    }
}
