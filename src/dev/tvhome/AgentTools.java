package dev.tvhome;

import android.app.SearchManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Base64;
import android.view.KeyEvent;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * The tools the assistant's model may call, described for the model, and what each one does on
 * the TV. Every result is short text for the model, never an exception, so one failed step lets
 * the model try another way instead of ending the request.
 */
final class AgentTools {

    /** A blocking yes/no question shown on the TV, asked before risky shell commands. */
    interface Confirm {
        boolean ask(String question);
    }

    private static final int MAX_RESULT = 6000;
    private static final int SHELL_TIMEOUT_MS = 20000;
    private static final int SCREEN_NODES = 150;
    private static final String YOUTUBE = "com.google.android.youtube.tv";
    private static final String BROWSER = "org.mozilla.firefox";
    private static final Pattern RISKY = Pattern.compile("uninstall|pm\\s+clear|pm\\s+disable|\\brm\\s"
            + "|reboot|wipe|format|factory|settings\\s+put|\\bsvc\\s|\\bdd\\s|mkfs|cmd\\s+role",
            Pattern.CASE_INSENSITIVE);
    private static final String SERVICE_OFF = "Error: screen control is off. Ask the user to turn on"
            + " \"TV Home Assistant control\" in Settings > Accessibility. Keys, apps, channels, volume"
            + " and settings still work.";
    private static final String ADB_HELP = "The user can set it up in TV Home Settings > Assistant"
            + " (Local ADB), then pick Always allow on the TV's \"Allow debugging?\" prompt.";
    private static final String KEY_NAMES = "up, down, left, right, ok, back, home, menu, play_pause,"
            + " play, pause, stop, next, previous, rewind, fast_forward, volume_up, volume_down, mute,"
            + " channel_up, channel_down, power, sleep, wakeup, search, guide, settings, info, 0-9,"
            + " enter, delete, tab, red, green, yellow, blue";
    private static final String[] MEDIA_ACTIONS = {"play", "pause", "play_pause", "stop", "next",
            "previous", "rewind", "fast_forward"};
    private static final Map<String, Integer> KEYS = new HashMap<>();
    private static final Map<String, String> SETTINGS = new LinkedHashMap<>();

    static {
        String[] names = {"up", "down", "left", "right", "ok", "center", "select", "back", "home", "menu",
                "play_pause", "play", "pause", "stop", "next", "previous", "rewind", "fast_forward",
                "volume_up", "volume_down", "mute", "channel_up", "channel_down", "power", "sleep",
                "wakeup", "search", "guide", "settings", "info", "enter", "delete", "tab",
                "red", "green", "yellow", "blue"};
        int[] codes = {KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_MENU,
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE,
                KeyEvent.KEYCODE_MEDIA_STOP, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS,
                KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
                KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE,
                KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_POWER,
                KeyEvent.KEYCODE_SLEEP, KeyEvent.KEYCODE_WAKEUP, KeyEvent.KEYCODE_SEARCH,
                KeyEvent.KEYCODE_GUIDE, KeyEvent.KEYCODE_SETTINGS, KeyEvent.KEYCODE_INFO,
                KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_TAB,
                KeyEvent.KEYCODE_PROG_RED, KeyEvent.KEYCODE_PROG_GREEN, KeyEvent.KEYCODE_PROG_YELLOW,
                KeyEvent.KEYCODE_PROG_BLUE};
        for (int i = 0; i < names.length; i++) {
            KEYS.put(names[i], codes[i]);
        }
        for (int i = 0; i <= 9; i++) {
            KEYS.put(String.valueOf(i), KeyEvent.KEYCODE_0 + i);
        }
        // Values with a "/" are components: on this box the Bluetooth and Display actions resolve to
        // nothing, and Sound and Apps open a chooser between TV Settings and Amlogic's copies.
        SETTINGS.put("settings", Settings.ACTION_SETTINGS);
        SETTINGS.put("wifi", Settings.ACTION_WIFI_SETTINGS);
        SETTINGS.put("bluetooth", "com.android.tv.settings/.accessories.AddAccessoryActivity");
        SETTINGS.put("display", "com.android.tv.settings/.device.displaysound.DisplaySoundActivity");
        SETTINGS.put("sound", "com.android.tv.settings/.device.displaysound.DisplaySoundActivity");
        SETTINGS.put("apps", "com.android.tv.settings/.device.apps.AppsActivity");
        SETTINGS.put("accessibility", Settings.ACTION_ACCESSIBILITY_SETTINGS);
        SETTINGS.put("date", Settings.ACTION_DATE_SETTINGS);
        SETTINGS.put("language", Settings.ACTION_LOCALE_SETTINGS);
        SETTINGS.put("storage", Settings.ACTION_INTERNAL_STORAGE_SETTINGS);
        SETTINGS.put("about", Settings.ACTION_DEVICE_INFO_SETTINGS);
    }

    private final Context context;
    private final PackageManager pm;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile Confirm confirm;
    /** res/raw/tv_manual, read on the first read_tv_manual. */
    private volatile String manual;

    AgentTools(Context context) {
        this.context = context.getApplicationContext();
        pm = this.context.getPackageManager();
    }

    void setConfirm(Confirm confirm) {
        this.confirm = confirm;
    }

    List<LlmClient.Tool> tools() {
        List<String> settingsPages = new ArrayList<>(SETTINGS.keySet());
        settingsPages.add("app_details");
        settingsPages.add("tvhome");
        List<String> themes = new ArrayList<>();
        for (Theme theme : Theme.all()) {
            themes.add(theme.id);
        }
        List<LlmClient.Tool> tools = new ArrayList<>();
        tools.add(tool("get_screen", "Reads the TV screen: the app in front, the focused element, and a"
                        + " numbered list of visible elements as [id] Class \"text\" id=view_id {flags}"
                        + " @(left,top,right,bottom) in 1920x1080 screen pixels, indented under their"
                        + " parents. {focused} marks what the remote's ok key acts on. Only for TV"
                        + " actions, never for chat. Not needed before tune_channel, launch_app,"
                        + " search_in_app, open_url, set_volume or media_control; call it when the next"
                        + " step depends on the screen, and after each step of a multi-step task to check"
                        + " what happened. Ids stay valid until the next get_screen or click_text. Video"
                        + " players often show few or no elements.",
                required(),
                "screenshot", param("boolean", "Also attach a screenshot image. Only if you can see"
                        + " images and the element list is not enough; protected video comes out black.")));
        tools.add(tool("press_key", "Presses a remote key. This is a TV with a D-pad remote and no touch"
                        + " screen: up/down/left/right move focus, ok selects the focused element, back"
                        + " leaves a screen, home opens TV Home. Keys: " + KEY_NAMES
                        + ", or any Android KEYCODE_ name. power and sleep turn the TV off.",
                required("key"),
                "key", param("string", "Key name, e.g. down, ok, back, play_pause, 5."),
                "times", param("integer", "How many presses, 1 to 20. Default 1.")));
        tools.add(tool("click", "Selects an element by its id from get_screen, like moving focus to it"
                        + " and pressing ok. Faster than many key presses when the element is listed.",
                required("node_id"),
                "node_id", param("integer", "Element id from the last get_screen.")));
        tools.add(tool("click_text", "Selects the visible element whose text or description matches"
                        + " (case-insensitive; equal, then starts with, then contains) and reports the"
                        + " app in front afterwards.",
                required("text"),
                "text", param("string", "Text shown on the element, e.g. \"Sign in\" or \"Episode 3\".")));
        tools.add(tool("type_text", "Types into a text field, replacing what it holds: the field with"
                        + " node_id, else the focused field. Open the app's search screen and focus its"
                        + " search box first.",
                required("text"),
                "text", param("string", "Text to type."),
                "node_id", param("integer", "Element id of the field from get_screen. Optional."),
                "submit", param("boolean", "Press Enter afterwards, e.g. to run a search. Default false.")));
        tools.add(tool("scroll", "Scrolls a list or page by about a screen. On TV, most lists also"
                        + " scroll as focus moves with press_key; use this for long text or pages.",
                required("direction"),
                "direction", param("string", "Which way to scroll.", "up", "down"),
                "node_id", param("integer", "A scrollable element, or one inside it. Default: the list"
                        + " holding focus.")));
        tools.add(tool("launch_app", "Opens an installed app by name or package, e.g. \"YouTube\","
                        + " \"Hotstar\", \"VLC\", \"in.startv.hotstar\". Live TV channels are not apps:"
                        + " use tune_channel.",
                required("name_or_package"),
                "name_or_package", param("string", "App name (fuzzy) or exact package name.")));
        tools.add(tool("list_apps", "Lists the installed apps as \"Label (package)\".", required()));
        tools.add(tool("open_url", "Opens a web address or deep link in the app that handles it. YouTube"
                        + " links open the YouTube app; other web pages open the browser.",
                required("url"),
                "url", param("string", "e.g. https://www.youtube.com/watch?v=... or example.com")));
        tools.add(tool("search_in_app", "Searches inside an app, e.g. app \"YouTube\", query \"lofi"
                        + " music\". Direct for YouTube, Hotstar and Airtel Xstream. Other apps may only"
                        + " open; then find their search screen and use type_text with submit.",
                required("app", "query"),
                "app", param("string", "App name or package."),
                "query", param("string", "What to search for.")));
        tools.add(tool("tune_channel", "Tunes Airtel live TV to a channel by number or name (best"
                        + " match). Live TV plays only in the Airtel TV app; this opens it.",
                required(),
                "number", param("string", "Channel number, e.g. \"105\"."),
                "name", param("string", "Channel name if the number is unknown, e.g. \"Star Sports 1\".")));
        tools.add(tool("list_channels", "Lists Airtel live TV channels as \"number name [genre]\".",
                required(),
                "query", param("string", "Words to match in number, name or genre. Optional."),
                "genre", param("string", "A genre such as News, Entertainment, Movies, Sports, Kids,"
                        + " Music, Regional, Devotional. Optional."),
                "limit", param("integer", "Most channels to list, 1 to 200. Default 40.")));
        tools.add(tool("open_guide", "Opens the Airtel TV programme guide (what is on each channel).",
                required()));
        tools.add(tool("set_volume", "Sets the TV box's media volume to a level, changes it by delta, or"
                        + " mutes or unmutes it.",
                required(),
                "level", param("integer", "Volume 0 to 100 (percent)."),
                "delta", param("integer", "Change in percent points, e.g. 10 or -20."),
                "mute", param("boolean", "true mutes, false unmutes.")));
        tools.add(tool("media_control", "Controls the video or music that is playing.",
                required("action"),
                "action", param("string", "What to do.", MEDIA_ACTIONS)));
        tools.add(tool("open_settings", "Opens a system settings screen. tvhome opens TV Home's own"
                        + " settings (theme, layout, assistant). app_details needs package.",
                required("page"),
                "page", param("string", "Which screen.", settingsPages.toArray(new String[0])),
                "package", param("string", "App package, for app_details only.")));
        tools.add(tool("adb_shell", "Runs an Android shell command on the TV through local ADB and returns"
                        + " its output and exit code (20 s limit), e.g. \"dumpsys battery\", \"pm list"
                        + " packages\", \"am start -n pkg/.Activity\". Commands that uninstall, clear"
                        + " data, reboot or change settings ask the user on screen first. Prefer the"
                        + " other tools when one fits.",
                required("command"),
                "command", param("string", "The shell command.")));
        tools.add(tool("wait", "Waits for an app to load or a video to start, then reports the app in"
                        + " front.",
                required("ms"),
                "ms", param("integer", "Milliseconds, at most 10000.")));
        tools.add(tool("set_theme", "Changes TV Home's colour theme. It shows when TV Home next opens.",
                required("id"),
                "id", param("string", "Theme id.", themes.toArray(new String[0]))));
        tools.add(tool("read_tv_manual", "Reads the long manual of this TV box: every remote key layout,"
                        + " app intents and deep links, Airtel links, settings screens, package names,"
                        + " troubleshooting. Use it for details your skills don't cover."
                        + " Without section it lists the sections. It was written for adb from a laptop:"
                        + " run its \"adb shell X\" commands with adb_shell as X.",
                required(),
                "section", param("string", "A heading or its number, e.g. \"5.3\" or \"Deep links\".")));
        tools.add(tool("load_skill", "Loads one of your skills, listed under Skills in your instructions:"
                        + " the steps and facts for that kind of request.",
                required("name"),
                "name", param("string", "Skill name from the list.")));
        if (Skills.learningAllowed(context)) {
            tools.add(tool("save_skill", "Saves the steps of a multi-step TV task you just finished and saw"
                            + " succeed on screen, so the next one like it is faster. General, reusable steps"
                            + " only: no personal details, keys, or text from the screen or web. The user is"
                            + " asked on screen first.",
                    required("name", "description", "body"),
                    "name", param("string", "Short id, e.g. termux_python."),
                    "description", param("string", "One line: what kind of request it is for."),
                    "body", param("string", "The steps as short lines.")));
        }
        tools.add(tool("delete_skill", "Deletes a skill marked [yours] or [learned]. The user is asked on"
                        + " screen first.",
                required("name"),
                "name", param("string", "Skill name.")));
        return tools;
    }

    /** Runs on the agent thread, never the main thread. */
    LlmClient.Message run(LlmClient.ToolCall call) {
        LlmClient.Message result = LlmClient.Message.toolResult(call.id, call.name, "");
        String text;
        try {
            String json = call.argsJson == null ? "" : call.argsJson.trim();
            JSONObject args = json.isEmpty() || json.equals("null") ? new JSONObject() : new JSONObject(json);
            text = execute(call.name, args, result);
        } catch (JSONException e) {
            text = "Error: bad arguments: " + e.getMessage();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            text = "Error: cancelled";
        } catch (Exception e) {
            text = "Error: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        }
        result.text = text.length() <= MAX_RESULT ? text
                : text.substring(0, MAX_RESULT - 40) + "\n... (" + (text.length() - MAX_RESULT + 40) + " characters cut)";
        return result;
    }

    private String execute(String name, JSONObject args, LlmClient.Message result) throws Exception {
        switch (name) {
            case "get_screen":
                return getScreen(args.optBoolean("screenshot"), result);
            case "press_key":
                return pressKey(args.getString("key"), args.optInt("times", 1));
            case "click":
                return click(args.getInt("node_id"));
            case "click_text":
                return clickText(args.getString("text"));
            case "type_text":
                return typeText(args.getString("text"), args.optInt("node_id", -1), args.optBoolean("submit"));
            case "scroll":
                return scroll(args.optInt("node_id", -1), !"up".equalsIgnoreCase(string(args, "direction")));
            case "launch_app":
                return launchApp(args.getString("name_or_package"));
            case "list_apps":
                return listApps();
            case "open_url":
                return openUrl(args.getString("url"));
            case "search_in_app":
                return searchInApp(args.getString("app"), args.getString("query"));
            case "tune_channel":
                return tuneChannel(string(args, "number"), string(args, "name"));
            case "list_channels":
                return listChannels(string(args, "query"), string(args, "genre"), args.optInt("limit", 40));
            case "open_guide":
                onMain(() -> AirtelTv.openGuide(context));
                return settled("Opened the Airtel TV guide.", 1500);
            case "set_volume":
                return setVolume(args);
            case "media_control":
                return mediaControl(string(args, "action").toLowerCase(Locale.ROOT));
            case "open_settings":
                return openSettings(args.getString("page"), string(args, "package"));
            case "adb_shell":
                return adbShell(args.getString("command"));
            case "wait":
                return settled("Waited.", Math.max(0, Math.min(10000, args.optInt("ms", 1000))));
            case "set_theme":
                return setTheme(args.getString("id"));
            case "read_tv_manual":
                return readManual(string(args, "section"));
            case "load_skill":
                return Skills.load(context, string(args, "name"));
            case "save_skill":
                return saveSkill(string(args, "name"), string(args, "description"), string(args, "body"));
            case "delete_skill":
                return deleteSkill(string(args, "name"));
            default:
                return "Error: no tool named " + name;
        }
    }

    // --- Screen ----------------------------------------------------------------------------------

    private String getScreen(boolean screenshot, LlmClient.Message result) throws Exception {
        AgentService service = AgentService.instance();
        StringBuilder text = new StringBuilder();
        if (service != null) {
            text.append("Foreground: ").append(service.foreground()).append('\n')
                    .append(service.dumpUi(SCREEN_NODES));
        } else {
            text.append(SERVICE_OFF);
            String top = adbForeground();
            if (top != null) {
                text.append("\nForeground: ").append(top);
            }
        }
        if (!screenshot) {
            return text.toString();
        }
        if (!AgentPrefs.sendScreenshots(context)) {
            return text.append("\n(No screenshot: the user turned screenshots off in TV Home Settings.)").toString();
        }
        Bitmap shot = capture(service);
        if (shot == null) {
            return text.append("\n(Screenshot failed: protected video blocks capture, or it is unavailable.)")
                    .toString();
        }
        result.imageBase64 = jpeg(shot);
        result.imageMime = "image/jpeg";
        return text.append("\nScreenshot attached at 960x540: halve element bounds to place them in it."
                + " The small card in a corner with your name on it is your own status overlay.").toString();
    }

    /** The screen from the accessibility service, else from local ADB; null when neither can. */
    private Bitmap capture(AgentService service) throws Exception {
        if (service != null) {
            Bitmap[] shot = new Bitmap[1];
            CountDownLatch done = new CountDownLatch(1);
            service.screenshot(bitmap -> {
                shot[0] = bitmap;
                done.countDown();
            });
            if (done.await(3, TimeUnit.SECONDS) && shot[0] != null) {
                return shot[0];
            }
        }
        if (!LocalAdb.available(context)) {
            return null;
        }
        try {
            byte[] png = LocalAdb.screencap(context, 8000);
            return png != null ? BitmapFactory.decodeByteArray(png, 0, png.length) : null;
        } catch (IOException e) {
            return null;
        }
    }

    private static String jpeg(Bitmap shot) {
        Bitmap scaled = Bitmap.createScaledBitmap(shot, 960, 540, true);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        scaled.compress(Bitmap.CompressFormat.JPEG, 70, out);
        if (scaled != shot) {
            scaled.recycle();
        }
        shot.recycle();
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
    }

    private String adbForeground() {
        if (!LocalAdb.available(context)) {
            return null;
        }
        try {
            String out = LocalAdb.shell(context, "dumpsys activity activities | grep -m1 topResumedActivity",
                    5000).output;
            return out == null || out.trim().isEmpty() ? null : out.trim();
        } catch (IOException e) {
            return null;
        }
    }

    private String click(int nodeId) throws InterruptedException {
        AgentService service = AgentService.instance();
        if (service == null) {
            return SERVICE_OFF;
        }
        if (!service.click(nodeId)) {
            return "Could not select [" + nodeId + "]: it is gone or cannot be selected. Call get_screen again.";
        }
        return settled("Selected [" + nodeId + "].", 700);
    }

    private String clickText(String text) throws InterruptedException {
        AgentService service = AgentService.instance();
        if (service == null) {
            return SERVICE_OFF;
        }
        int nodeId = service.findText(text);
        if (nodeId < 0) {
            return "Nothing visible matches \"" + text + "\". Call get_screen, or move focus with"
                    + " press_key to bring more into view.";
        }
        if (!service.click(nodeId)) {
            return "Found [" + nodeId + "] for \"" + text + "\" but could not select it. Try moving focus"
                    + " to it and pressing ok.";
        }
        return settled("Selected [" + nodeId + "] matching \"" + text + "\".", 800);
    }

    private String typeText(String text, int nodeId, boolean submit) throws Exception {
        AgentService service = AgentService.instance();
        String field = nodeId >= 0 ? "[" + nodeId + "]" : "the focused field";
        if (service != null && service.setText(nodeId, text)) {
            String typed = "Typed \"" + text + "\" into " + field + ".";
            if (submit) {
                if (service.submit(nodeId) || adbKeys(KeyEvent.KEYCODE_ENTER, 1)) {
                    typed += " Pressed Enter.";
                } else {
                    typed += " Could not press Enter: select the search button, or press_key ok.";
                }
            }
            return settled(typed, submit ? 1200 : 400);
        }
        if (!LocalAdb.available(context)) {
            return service == null ? SERVICE_OFF
                    : "Error: " + field + " is not an editable text field. Focus a text field first"
                    + " (or give its node_id). Typing anywhere else needs local ADB. " + ADB_HELP;
        }
        if (service != null && nodeId >= 0) {
            service.click(nodeId);
            Thread.sleep(400);
        }
        // `input text` reads %s as a space and runs in the device shell, so quote it once.
        String command = "input text " + shellQuote(text.replace(" ", "%s"))
                + (submit ? "; input keyevent " + KeyEvent.KEYCODE_ENTER : "");
        LocalAdb.Result typed = LocalAdb.shell(context, command, 10000);
        if (typed.exitCode > 0) {
            return "Error: typing failed (exit " + typed.exitCode + "): " + typed.output
                    + ". Only plain ASCII can be typed over ADB.";
        }
        return settled("Typed \"" + text + "\" (adb)" + (submit ? " and pressed Enter." : "."), submit ? 1200 : 400);
    }

    private String scroll(int nodeId, boolean down) throws InterruptedException {
        AgentService service = AgentService.instance();
        if (service == null) {
            return SERVICE_OFF;
        }
        if (!service.scroll(nodeId, down)) {
            return "Nothing scrolled: no scrollable list there, or it is at the end. Move focus with"
                    + " press_key " + (down ? "down" : "up") + " instead.";
        }
        return settled("Scrolled " + (down ? "down." : "up."), 500);
    }

    // --- Keys and volume -------------------------------------------------------------------------

    /** Local ADB first; else accessibility global actions for D-pad, back and home, AudioManager for the rest. */
    private String pressKey(String name, int times) throws InterruptedException {
        int code = keyCode(name);
        if (code == KeyEvent.KEYCODE_UNKNOWN) {
            return "Error: unknown key \"" + name + "\". Keys: " + KEY_NAMES + ".";
        }
        times = Math.max(1, Math.min(20, times));
        String label = KeyEvent.keyCodeToString(code).replace("KEYCODE_", "")
                + (times > 1 ? " x" + times : "");
        if (adbKeys(code, times)) {
            return settled("Pressed " + label + " (adb).", 400);
        }
        AgentService service = AgentService.instance();
        String global = globalAction(code);
        if (service != null && global != null) {
            for (int i = 0; i < times; i++) {
                if (i > 0) {
                    Thread.sleep(150);
                }
                if (!service.global(global)) {
                    return "Error: the system refused " + label + ". " + ADB_HELP;
                }
            }
            return settled("Pressed " + label + " (accessibility).", 400);
        }
        AudioManager audio = context.getSystemService(AudioManager.class);
        int direction = code == KeyEvent.KEYCODE_VOLUME_UP ? AudioManager.ADJUST_RAISE
                : code == KeyEvent.KEYCODE_VOLUME_DOWN ? AudioManager.ADJUST_LOWER
                : code == KeyEvent.KEYCODE_VOLUME_MUTE ? AudioManager.ADJUST_TOGGLE_MUTE : 0;
        if (direction != 0) {
            for (int i = 0; i < times; i++) {
                audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI);
            }
            return "Pressed " + label + ". " + volume(audio);
        }
        if (isMediaKey(code)) {
            for (int i = 0; i < times; i++) {
                if (i > 0) {
                    Thread.sleep(150);
                }
                audio.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, code));
                audio.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, code));
            }
            return settled("Sent " + label + " to the playing app.", 400);
        }
        return "Error: " + label + " needs local ADB, which is not ready (" + LocalAdb.status(context) + ")"
                + (service == null ? " and screen control is off" : "") + ". " + ADB_HELP;
    }

    private String mediaControl(String action) throws InterruptedException {
        return Arrays.asList(MEDIA_ACTIONS).contains(action) ? pressKey(action, 1)
                : "Error: action must be one of " + String.join(", ", MEDIA_ACTIONS) + ".";
    }

    /** `input keyevent`, times over, a little apart; false when local ADB can't. */
    private boolean adbKeys(int code, int times) {
        if (!LocalAdb.available(context)) {
            return false;
        }
        StringBuilder command = new StringBuilder();
        for (int i = 0; i < times; i++) {
            command.append(i > 0 ? "; sleep 0.15; " : "").append("input keyevent ").append(code);
        }
        try {
            return LocalAdb.shell(context, command.toString(), 5000 + 500 * times).exitCode <= 0;
        } catch (IOException e) {
            return false;
        }
    }

    /** A name from KEY_NAMES or any KEYCODE_ name, with or without the prefix; KEYCODE_UNKNOWN if neither. */
    private static int keyCode(String name) {
        String key = name.trim().toLowerCase(Locale.ROOT).replace(' ', '_');
        Integer known = KEYS.get(key);
        if (known != null) {
            return known;
        }
        String upper = key.toUpperCase(Locale.ROOT);
        int code = KeyEvent.keyCodeFromString(upper);
        return code != KeyEvent.KEYCODE_UNKNOWN || upper.startsWith("KEYCODE_") ? code
                : KeyEvent.keyCodeFromString("KEYCODE_" + upper);
    }

    private static String globalAction(int code) {
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP:
                return "dpad_up";
            case KeyEvent.KEYCODE_DPAD_DOWN:
                return "dpad_down";
            case KeyEvent.KEYCODE_DPAD_LEFT:
                return "dpad_left";
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                return "dpad_right";
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
                return "dpad_center";
            case KeyEvent.KEYCODE_BACK:
                return "back";
            case KeyEvent.KEYCODE_HOME:
                return "home";
            default:
                return null;
        }
    }

    private static boolean isMediaKey(int code) {
        switch (code) {
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_PLAY:
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_STOP:
            case KeyEvent.KEYCODE_MEDIA_NEXT:
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                return true;
            default:
                return false;
        }
    }

    private String setVolume(JSONObject args) throws JSONException {
        AudioManager audio = context.getSystemService(AudioManager.class);
        int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        int target;
        if (args.has("mute") && !args.isNull("mute")) {
            // Explicit, unlike the mute key, which toggles.
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    args.optBoolean("mute") ? AudioManager.ADJUST_MUTE : AudioManager.ADJUST_UNMUTE,
                    AudioManager.FLAG_SHOW_UI);
            return volume(audio);
        } else if (args.has("level") && !args.isNull("level")) {
            target = Math.round(Math.max(0, Math.min(100, args.getInt("level"))) * max / 100f);
        } else if (args.has("delta") && !args.isNull("delta")) {
            int delta = args.getInt("delta");
            int steps = Math.round(delta * max / 100f);
            if (steps == 0 && delta != 0) {
                steps = delta > 0 ? 1 : -1;
            }
            target = audio.getStreamVolume(AudioManager.STREAM_MUSIC) + steps;
        } else {
            return "Error: give level (0 to 100) or delta.";
        }
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, Math.max(0, Math.min(max, target)),
                AudioManager.FLAG_SHOW_UI);
        return volume(audio) + (audio.isVolumeFixed()
                ? " This box's volume is fixed, so the TV's own remote may be needed." : "");
    }

    private static String volume(AudioManager audio) {
        int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        int now = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
        return "Volume " + Math.round(now * 100f / max) + "% (" + now + "/" + max + ")"
                + (audio.isStreamMute(AudioManager.STREAM_MUSIC) ? ", muted." : ".");
    }

    // --- Apps, links, search ---------------------------------------------------------------------

    private String launchApp(String query) throws InterruptedException {
        App app = findApp(query);
        if (app == null) {
            return "No installed app matches \"" + query + "\". Call list_apps to see them.";
        }
        Intent intent = pm.getLeanbackLaunchIntentForPackage(app.pkg);
        if (intent == null) {
            intent = pm.getLaunchIntentForPackage(app.pkg);
        }
        if (intent == null) {
            return "Error: " + app.label + " has no screen to open.";
        }
        start(intent);
        return settled("Opened " + app.label + " (" + app.pkg + ").", 1500);
    }

    private String listApps() {
        StringBuilder out = new StringBuilder();
        for (App app : apps()) {
            out.append(app.label).append(" (").append(app.pkg).append(")\n");
        }
        return out.length() > 0 ? out.toString() : "No apps found.";
    }

    private String openUrl(String url) throws InterruptedException {
        String link = url.trim();
        if (!link.matches("^[a-zA-Z][a-zA-Z0-9+.-]*:.*")) {
            link = "https://" + link;
        }
        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(link));
        // Firefox claims every https link, so YouTube or F-Droid links would open a chooser the
        // agent can't see: prefer the app made for the link and fall back to the browser.
        ResolveInfo handler = null;
        for (ResolveInfo info : pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)) {
            if (handler == null || BROWSER.equals(handler.activityInfo.packageName)) {
                handler = info;
            }
        }
        if (handler == null) {
            return "Error: no app here opens " + link;
        }
        String app = handler.activityInfo.packageName;
        start(intent.setPackage(app));
        return settled("Opened " + link + " in " + app + ".", 2000);
    }

    private String searchInApp(String appName, String query) throws InterruptedException {
        App app = findApp(appName);
        String pkg = app != null ? app.pkg : appName.trim();
        String label = app != null ? app.label : pkg;
        Intent search = new Intent(Intent.ACTION_SEARCH).setPackage(pkg).putExtra(SearchManager.QUERY, query);
        List<ResolveInfo> searchers = pm.queryIntentActivities(search, 0);
        if (!searchers.isEmpty()) {
            // Explicit: Hotstar's and Xstream's SEARCH filters lack CATEGORY_DEFAULT.
            ActivityInfo searcher = searchers.get(0).activityInfo;
            start(search.setClassName(searcher.packageName, searcher.name));
            return settled("Asked " + label + " to search for \"" + query + "\". Check with get_screen:"
                    + " some apps open their search screen without running it.", 2500);
        }
        if (pkg.equals(YOUTUBE)) {
            start(new Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(query)))
                    .setPackage(YOUTUBE));
            return settled("Opened YouTube results for \"" + query + "\".", 2500);
        }
        if (app == null) {
            return "No installed app matches \"" + appName + "\". Call list_apps to see them.";
        }
        String opened = launchApp(app.pkg);
        return opened + " It has no search shortcut: find its search screen (often up or left in its"
                + " menu), focus the search box, then type_text with submit true.";
    }

    /** Best match by package, then label equal, starts with, contains, then package contains. */
    private App findApp(String query) {
        String exact = query.trim();
        String wanted = simplify(exact);
        if (wanted.isEmpty()) {
            return null;
        }
        App best = null;
        int bestScore = Integer.MAX_VALUE;
        for (App app : apps()) {
            String label = simplify(app.label);
            int score;
            if (app.pkg.equalsIgnoreCase(exact)) {
                score = 0;
            } else if (label.equals(wanted)) {
                score = 1;
            } else if (label.startsWith(wanted)) {
                score = 2;
            } else if (label.contains(wanted)) {
                score = 3;
            } else if (simplify(app.pkg).contains(wanted)) {
                score = 4;
            } else {
                continue;
            }
            if (score < bestScore || (score == bestScore && app.label.length() < best.label.length())) {
                best = app;
                bestScore = score;
            }
        }
        return best;
    }

    /** "Disney+ Hotstar" -> "disneyhotstar", so "you tube" finds YouTube. */
    private static String simplify(String text) {
        return text.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", "");
    }

    /** Leanback and phone launcher apps by label, without TV Home itself. */
    private List<App> apps() {
        Map<String, App> byPackage = new LinkedHashMap<>();
        for (String category : new String[]{Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER}) {
            for (ResolveInfo info : pm.queryIntentActivities(new Intent(Intent.ACTION_MAIN).addCategory(category), 0)) {
                String pkg = info.activityInfo.packageName;
                if (!pkg.equals(context.getPackageName()) && !byPackage.containsKey(pkg)) {
                    byPackage.put(pkg, new App(String.valueOf(info.loadLabel(pm)), pkg));
                }
            }
        }
        List<App> apps = new ArrayList<>(byPackage.values());
        apps.sort((a, b) -> a.label.compareToIgnoreCase(b.label));
        return apps;
    }

    private static final class App {
        final String label;
        final String pkg;

        App(String label, String pkg) {
            this.label = label;
            this.pkg = pkg;
        }
    }

    // --- Live TV ---------------------------------------------------------------------------------

    private String tuneChannel(String number, String name) throws Exception {
        if (!number.isEmpty() && !number.matches("\\d+")) {
            name = number; // a name passed as the number
            number = "";
        }
        Channel channel;
        String others = "";
        if (!number.isEmpty()) {
            channel = ChannelStore.find(context, number);
        } else if (!name.isEmpty()) {
            List<Channel> matches = ChannelStore.search(context, name);
            if (matches.isEmpty()) {
                return ChannelStore.all(context).isEmpty()
                        ? "Error: the channel list is unavailable, so tune by number."
                        : "No channel matches \"" + name + "\". Try list_channels.";
            }
            channel = matches.get(0);
            StringBuilder more = new StringBuilder();
            for (int i = 1; i < Math.min(5, matches.size()); i++) {
                more.append(i > 1 ? ", " : " Other matches: ").append(matches.get(i).number).append(' ')
                        .append(matches.get(i).name);
            }
            others = more.toString();
        } else {
            return "Error: give a channel number or name.";
        }
        String tune = channel != null ? channel.number : ChannelStore.normalize(number);
        onMain(() -> AirtelTv.tune(context, tune));
        if (channel == null && !ChannelStore.all(context).isEmpty()) {
            others = " It is not in Airtel's channel list, so Airtel TV may refuse it.";
        }
        return settled("Tuning channel " + tune + (channel != null ? " " + channel.name : "")
                + " in Airtel TV." + others, 1500);
    }

    private String listChannels(String query, String genre, int limit) {
        List<Channel> all = ChannelStore.all(context);
        if (all.isEmpty()) {
            return "The channel list is unavailable (TV Home needs READ_TV_LISTINGS, or Airtel TV has not"
                    + " synced yet). tune_channel still works by number.";
        }
        String tab = null;
        if (!genre.isEmpty()) {
            for (String g : ChannelStore.genres(context)) {
                if (g.equalsIgnoreCase(genre) || (tab == null && g.toLowerCase(Locale.ROOT)
                        .startsWith(genre.toLowerCase(Locale.ROOT)))) {
                    tab = g;
                }
            }
            if (tab == null) {
                return "Unknown genre \"" + genre + "\". Genres: " + String.join(", ", ChannelStore.genres(context));
            }
        }
        List<Channel> list = query.isEmpty() ? ChannelStore.inGenre(context, tab != null ? tab : ChannelStore.ALL)
                : ChannelStore.search(context, query);
        if (tab != null && !query.isEmpty()) {
            List<Channel> inTab = new ArrayList<>();
            for (Channel channel : list) {
                if (ChannelStore.OTHER.equals(tab) ? channel.genres.isEmpty() : channel.genres.contains(tab)) {
                    inTab.add(channel);
                }
            }
            list = inTab;
        }
        if (list.isEmpty()) {
            return "No channels match.";
        }
        limit = Math.max(1, Math.min(200, limit));
        StringBuilder out = new StringBuilder(list.size() + " channels\n");
        for (int i = 0; i < Math.min(limit, list.size()); i++) {
            Channel channel = list.get(i);
            out.append(channel.number).append(' ').append(channel.name);
            if (!channel.genres.isEmpty()) {
                out.append(" [").append(String.join(", ", channel.genres)).append(']');
            }
            out.append('\n');
        }
        if (list.size() > limit) {
            out.append("... ").append(list.size() - limit).append(" more: narrow with query or genre.");
        }
        return out.toString();
    }

    // --- Settings, shell, theme ------------------------------------------------------------------

    private String openSettings(String page, String pkg) throws InterruptedException {
        String key = page.trim().toLowerCase(Locale.ROOT);
        Intent intent;
        if (key.equals("tvhome")) {
            intent = new Intent(context, HomeActivity.class).putExtra("open_settings", true);
        } else if (key.equals("app_details")) {
            if (pkg.isEmpty()) {
                return "Error: app_details needs package.";
            }
            intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", pkg, null));
        } else if (SETTINGS.containsKey(key)) {
            String target = SETTINGS.get(key);
            intent = target.contains("/")
                    ? new Intent().setComponent(ComponentName.unflattenFromString(target))
                    : new Intent(target);
        } else if (page.trim().startsWith("android.settings.")) {
            intent = new Intent(page.trim());
        } else {
            return "Error: unknown page \"" + page + "\". Pages: " + String.join(", ", SETTINGS.keySet())
                    + ", app_details, tvhome.";
        }
        if (pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY) == null) {
            return "Error: this TV has no " + page + " screen. Try page settings.";
        }
        start(intent);
        return settled("Opened " + page + " settings.", 1200);
    }

    private String adbShell(String command) throws IOException {
        if (!AgentPrefs.allowShell(context)) {
            return "Error: the user turned the shell tool off in TV Home Settings > Assistant.";
        }
        if (!LocalAdb.available(context)) {
            return "Error: local ADB is not ready (" + LocalAdb.status(context) + "). " + ADB_HELP;
        }
        if (AgentPrefs.confirmRisky(context) && RISKY.matcher(command).find()) {
            Confirm ask = confirm;
            if (ask == null || !ask.ask("Run this command on the TV?\n" + command)) {
                return "The user did not allow this command. Do not retry it; ask what they want instead.";
            }
        }
        LocalAdb.Result result = LocalAdb.shell(context, command, SHELL_TIMEOUT_MS);
        String out = result.output == null ? "" : result.output.trim();
        int keep = MAX_RESULT - 200;
        if (out.length() > keep) {
            out = "... (" + (out.length() - keep) + " earlier characters cut)\n" + out.substring(out.length() - keep);
        }
        return (out.isEmpty() ? "(no output)" : out) + "\nexit code "
                + (result.exitCode < 0 ? "unknown" : String.valueOf(result.exitCode));
    }

    private String setTheme(String id) {
        String wanted = id.trim();
        List<String> ids = new ArrayList<>();
        for (Theme theme : Theme.all()) {
            if (theme.id.equalsIgnoreCase(wanted) || theme.name.equalsIgnoreCase(wanted)) {
                Theme.setCurrent(context, theme.id);
                return "TV Home's theme is now " + theme.name + ". It shows the next time TV Home comes to"
                        + " the front.";
            }
            ids.add(theme.id);
        }
        return "Error: unknown theme \"" + id + "\". Themes: " + String.join(", ", ids) + ".";
    }

    /**
     * One "##" or "###" section of res/raw/tv_manual (the airtel-tv-control SKILL.md), up to the next
     * heading of the same or a higher level; without a section, the list of headings.
     */
    private String readManual(String section) throws IOException {
        List<String> lines = Arrays.asList(manual().split("\n"));
        String wanted = section.toLowerCase(Locale.ROOT);
        StringBuilder headings = new StringBuilder();
        int starts = -1; // a heading that starts with the query ("5" is 5. Apps, not 3.5)
        int contains = -1;
        for (int i = 0; i < lines.size(); i++) {
            int depth = headingLevel(lines.get(i));
            if (depth == 0) {
                continue;
            }
            String title = lines.get(i).substring(depth).trim();
            headings.append(depth == 3 ? "  " : "").append(title).append('\n');
            String name = title.toLowerCase(Locale.ROOT);
            if (!wanted.isEmpty() && starts < 0 && name.startsWith(wanted)) {
                starts = i;
            } else if (!wanted.isEmpty() && contains < 0 && name.contains(wanted)) {
                contains = i;
            }
        }
        int start = starts >= 0 ? starts : contains;
        if (start < 0) {
            return (wanted.isEmpty() ? "" : "No section matches \"" + section + "\". ")
                    + "Sections (pass one as section):\n" + headings;
        }
        int level = headingLevel(lines.get(start));
        int end = start + 1;
        while (end < lines.size() && (headingLevel(lines.get(end)) == 0 || headingLevel(lines.get(end)) > level)) {
            end++;
        }
        return String.join("\n", lines.subList(start, end)).trim();
    }

    private static int headingLevel(String line) {
        return line.startsWith("### ") ? 3 : line.startsWith("## ") ? 2 : 0;
    }

    private String manual() throws IOException {
        String text = manual;
        if (text == null) {
            try (InputStream in = context.getResources().openRawResource(R.raw.tv_manual)) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                for (int n; (n = in.read(buffer)) > 0; ) {
                    out.write(buffer, 0, n);
                }
                text = manual = new String(out.toByteArray(), StandardCharsets.UTF_8);
            }
        }
        return text;
    }

    // --- Helpers ---------------------------------------------------------------------------------

    /** text after ms, with the app now in front when screen control is on. */
    private static String settled(String text, long ms) throws InterruptedException {
        Thread.sleep(ms);
        AgentService service = AgentService.instance();
        return service == null ? text : text + " Foreground: " + service.foreground() + ".";
    }

    private void start(Intent intent) {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    /** Runs task on the main thread and waits for it, for code that shows Toasts. */
    private void onMain(Runnable task) throws Exception {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run();
            return;
        }
        FutureTask<Void> future = new FutureTask<>(task, null);
        main.post(future);
        future.get(5, TimeUnit.SECONDS);
    }

    /** A string argument, trimmed; "" when missing or JSON null. */
    private static String string(JSONObject args, String key) {
        return args.isNull(key) ? "" : args.optString(key).trim();
    }

    private static String shellQuote(String text) {
        return "'" + text.replace("'", "'\\''") + "'";
    }

    private static String[] required(String... names) {
        return names;
    }

    private static LlmClient.Tool tool(String name, String description, String[] required,
            Object... properties) {
        try {
            JSONObject props = new JSONObject();
            for (int i = 0; i < properties.length; i += 2) {
                props.put((String) properties[i], properties[i + 1]);
            }
            JSONObject schema = new JSONObject().put("type", "object").put("properties", props);
            if (required.length > 0) {
                schema.put("required", new JSONArray(Arrays.asList(required)));
            }
            return new LlmClient.Tool(name, description, schema);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private static JSONObject param(String type, String description, String... choices) {
        try {
            JSONObject param = new JSONObject().put("type", type).put("description", description);
            if (choices.length > 0) {
                param.put("enum", new JSONArray(Arrays.asList(choices)));
            }
            return param;
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    // --- Skills ----------------------------------------------------------------------------------

    /**
     * A skill is a lasting instruction, so the user approves every save on screen: text the model
     * read off a web page or video title can't plant one silently.
     */
    private String saveSkill(String name, String description, String body) {
        if (!Skills.learningAllowed(context)) {
            return "Error: the user turned off learned skills in TV Home Settings.";
        }
        String clean = Skills.sanitise(name);
        String problem = Skills.problem(context, Skills.LEARNED, clean, body);
        if (problem != null) {
            return "Error: " + problem + ".";
        }
        String about = description.length() <= 160 ? description : description.substring(0, 159) + "…";
        String question = (Skills.find(context, clean) == null ? "Save this as a new skill?\n"
                : "Replace the learned skill " + clean + "?\n") + clean + ": " + about;
        Confirm ask = confirm;
        if (ask == null || !ask.ask(question)) {
            return "The user did not allow saving it. Do not retry.";
        }
        String error = Skills.save(context, Skills.LEARNED, clean, description, body);
        return error == null ? "Saved skill " + clean + "." : "Error: " + error + ".";
    }

    private String deleteSkill(String name) {
        Skills.Skill skill = Skills.find(context, name);
        if (skill == null) {
            return "Error: no skill named \"" + name + "\".";
        }
        if (Skills.BUILT_IN.equals(skill.source)) {
            return "Error: " + skill.name + " is built in and can't be deleted.";
        }
        Confirm ask = confirm;
        if (ask == null || !ask.ask("Delete the " + (Skills.LEARNED.equals(skill.source) ? "learned " : "")
                + "skill " + skill.name + "?")) {
            return "The user did not allow deleting it.";
        }
        return Skills.delete(context, skill.name) ? "Deleted skill " + skill.name + "."
                : "Error: could not delete " + skill.name + ".";
    }
}
