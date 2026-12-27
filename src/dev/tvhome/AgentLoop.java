package dev.tvhome;

import android.content.Context;
import android.content.Intent;
import android.content.res.Resources;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Runs one spoken or typed request through the chosen model: the model asks for tools, AgentTools
 * runs them on the TV, and the results go back until the model answers in words. One per process,
 * so a follow-up within three minutes ("no, the other one") still has the conversation, whether it
 * comes from the assistant panel or the voice button. Also owns the yes/no confirm that risky tools
 * block on, and the TextToSpeech that reads replies when the panel has already closed.
 */
final class AgentLoop {

    interface Listener {
        /** All called on the main thread. */
        void onStatus(String text);

        void onStep(String toolName, String args, String result);

        void onReply(String text);

        void onError(String message);
    }

    private static final String TAG = "TVHome";
    private static final long FOLLOW_UP_MS = 3 * 60 * 1000;
    private static final long CONFIRM_MS = 30 * 1000;
    private static final long TTS_IDLE_MS = 3 * 60 * 1000;
    /** Requests kept in the conversation, the current one included. */
    private static final int KEEP_REQUESTS = 4;
    /** Tool results from earlier steps are cut to this; the newest stay whole. */
    private static final int OLD_RESULT_CHARS = 1200;

    /** Follows "You are " and, when the user named the assistant, the name. */
    private static final String PROMPT = "the assistant built into TV Home, the launcher on"
            + " this Airtel Xstream Android TV box (Android 14, 1920x1080, D-pad remote, no touch)."
            + " The user talks to you from across the room with the remote's voice button. You"
            + " control the TV through the tools.\n"
            + "- For TV actions, act with the tools and then say what you did. For casual"
            + " conversation, general questions, jokes, explanations, advice or follow-ups, answer"
            + " directly in words with no tool calls at all.\n"
            + "- When you call tools, first write one short natural sentence saying what you will do"
            + " (for example \"Sure, let me open YouTube and search for lofi music.\"); it may be"
            + " spoken as a progress update. If a tool fails and you retry, say so briefly.\n"
            + "- Prefer direct tools (tune_channel, launch_app, search_in_app, open_url,"
            + " media_control, set_volume) over pressing keys one at a time.\n"
            + "- Only use get_screen when the request acts on the TV or depends on what is on the"
            + " current screen. Never call get_screen just to have context for a chat, question or"
            + " follow-up. In a TV task, after navigating or opening something, call get_screen to"
            + " check where you are before the next step.\n"
            + "- For complex or multi-step TV/device tasks in another app or terminal (for example"
            + " opening Termux, writing a file with nano, installing a package and running it), call"
            + " get_screen before and after every step, handle prompts and focus on screen, and"
            + " keep going until the screen shows the actual result. Never say it is opened,"
            + " installed, written or done until you have verified it on screen; if a step failed,"
            + " say what you see and try another way.\n"
            + "- Live TV channels play only in the Airtel TV app: use list_channels and"
            + " tune_channel for them.\n"
            + "- Your reply is shown on the TV and read aloud: one or two short sentences, plain"
            + " text, no markdown or lists.\n"
            + "- Reply in the language the user spoke or typed, even when it differs from the voice"
            + " input language below.\n"
            + "- Ask for confirmation only before destructive actions (uninstalling, clearing data,"
            + " deleting files, factory reset). Otherwise just do it.\n"
            + "- If something fails, try another way once or twice, then say what went wrong.";

    private static AgentLoop instance;

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private AgentTools tools;

    /** The conversation so far, in consistent states only: never a tool call without its result. */
    private final List<LlmClient.Message> history = new ArrayList<>();
    private long lastTurnAt;
    /** Bumped by every run and cancel; a worker whose number is stale stops and reports nothing. */
    private volatile int generation;
    private Thread worker;
    private String skill;

    private volatile Confirmation confirmation;
    private Runnable confirmListener;

    private TextToSpeech tts;
    private boolean ttsReady;
    /** Locale and chosen voice the current TTS connection uses, so the same pair isn't set twice. */
    private String ttsKey = "";
    private String ttsPending;
    private String ttsPendingId;
    private String pendingDoneId;
    private Runnable pendingDone;
    private int utteranceSeq;
    private MediaPlayer cloudPlayer;
    private File cloudFile;
    private String cloudText;
    private int cloudSeq;
    private boolean cloudBusy;
    private final Runnable ttsShutdown = this::shutdownTtsWhenIdle;

    /** Spoken progress while a model run works, taken from the model's own line or the step. */
    private static final long PROGRESS_FIRST_MS = 7000;
    private static final long PROGRESS_EVERY_MS = 12000;
    private int progressRun = -1;
    private long lastProgressAt;
    private String lastAction = "";
    private String lastProgress = "";
    private volatile boolean retryPending;
    private final Runnable progressTicker = new Runnable() {
        @Override
        public void run() {
            if (progressRun != generation || !AgentPrefs.speakProgress(app)
                    || !AgentPrefs.speakReplies(app)) {
                return;
            }
            if (confirmation == null) {
                String line = lastAction.isEmpty() ? "One moment, still working on it."
                        : "Still " + lowerFirst(stripEndDot(lastAction)) + ", one moment.";
                speakProgressText(line);
            }
            main.postDelayed(this, PROGRESS_EVERY_MS);
        }
    };

    private static final class Confirmation {
        final String question;
        final CountDownLatch answered = new CountDownLatch(1);
        volatile boolean yes;

        Confirmation(String question) {
            this.question = question;
        }
    }

    static synchronized AgentLoop get(Context c) {
        if (instance == null) {
            instance = new AgentLoop(c.getApplicationContext());
        }
        return instance;
    }

    private AgentLoop(Context app) {
        this.app = app;
    }

    // --- Runs ------------------------------------------------------------------------------------

    /** Starts request on a background thread, cancelling any run still going. Main thread only. */
    void run(String request, Listener listener) {
        cancel();
        prepareSpeech(); // warm the TTS engine while the model works so the reply speaks at once
        if (isNewChat(request)) {
            reset();
            int run = generation;
            post(run, () -> listener.onReply("Started a new chat."));
            return;
        }
        if (tools == null) {
            tools = new AgentTools(app);
            tools.setConfirm(this::confirm);
        }
        int run = generation;
        worker = new Thread(() -> {
            if (!instant(run, request, listener)) {
                startProgress(run);
                loop(run, request, listener);
            }
        }, "assistant");
        worker.start();
    }

    /**
     * Runs a simple request QuickCommands recognises without the model, reported and remembered as
     * the model's runs are. False to ask the model instead: not recognised, turned off, or a tool failed.
     */
    private boolean instant(int run, String request, Listener listener) {
        QuickCommands.Match match;
        try {
            match = AgentPrefs.instantCommands(app) ? QuickCommands.parse(request, QuickCommands.catalog(app)) : null;
        } catch (RuntimeException e) {
            Log.w(TAG, "Instant command parsing failed", e);
            match = null;
        }
        if (match == null) {
            return false;
        }
        List<LlmClient.Message> messages;
        synchronized (this) {
            if (System.currentTimeMillis() - lastTurnAt > FOLLOW_UP_MS) {
                history.clear();
            }
            messages = new ArrayList<>(history);
        }
        messages.add(LlmClient.Message.user(request));
        messages.add(LlmClient.Message.assistant(null, match.calls));
        String lastResult = null;
        for (LlmClient.ToolCall call : match.calls) {
            if (run != generation) {
                return true;
            }
            post(run, () -> listener.onStatus(describe(call.name, call.argsJson)));
            LlmClient.Message result = runTool(call);
            if (run != generation) {
                return true; // cancelled mid-tool: report nothing, ask no model
            }
            if (QuickCommands.failed(result.text)) {
                return false;
            }
            messages.add(result);
            String resultText = result.text;
            lastResult = resultText;
            post(run, () -> listener.onStep(call.name, call.argsJson, resultText));
        }
        String text = match.reply(lastResult);
        messages.add(LlmClient.Message.assistant(text, null));
        trim(messages);
        commit(run, messages);
        post(run, () -> listener.onReply(text));
        return true;
    }

    /** Stops the current run; it reports nothing more. Main thread only. */
    void cancel() {
        generation++;
        stopProgress();
        if (worker != null) {
            worker.interrupt(); // ends a confirm or wait; an HTTP call finishes and is dropped
            worker = null;
        }
    }

    /** True for short phrases that ask to clear the conversation and start over. */
    static boolean isNewChat(String request) {
        if (request == null) {
            return false;
        }
        String s = request.toLowerCase(Locale.ROOT).replaceAll("[^a-z ]", " ")
                .replaceAll("\\s+", " ").trim();
        switch (s) {
            case "new chat":
            case "new chat please":
            case "new conversation":
            case "start a new chat":
            case "start new chat":
            case "start a new conversation":
            case "clear chat":
            case "clear the chat":
            case "reset chat":
            case "fresh chat":
            case "forget this chat":
            case "forget the chat":
            case "start over":
                return true;
            default:
                return false;
        }
    }

    /** Cancels and forgets the conversation. Main thread only. */
    void reset() {
        cancel();
        synchronized (this) {
            history.clear();
            lastTurnAt = 0;
        }
    }

    /** Finished requests and their replies from the last three minutes, oldest first. */
    synchronized List<String[]> recentTurns() {
        List<String[]> turns = new ArrayList<>();
        if (System.currentTimeMillis() - lastTurnAt > FOLLOW_UP_MS) {
            return turns;
        }
        String request = null;
        for (LlmClient.Message m : history) {
            if (isRequest(m)) {
                request = m.text;
            } else if ("assistant".equals(m.role) && (m.toolCalls == null || m.toolCalls.isEmpty())
                    && request != null) {
                turns.add(new String[]{request, m.text == null ? "" : m.text});
                request = null;
            }
        }
        return turns;
    }

    private void loop(int run, String request, Listener listener) {
        LlmClient.Config config = AgentPrefs.config(app);
        if (!AgentPrefs.configured(app)) {
            postDone(run, () -> listener.onError("Add your " + name(config.provider)
                    + " API key in TV Home Settings > Assistant."));
            return;
        }
        List<LlmClient.Message> messages;
        synchronized (this) {
            if (System.currentTimeMillis() - lastTurnAt > FOLLOW_UP_MS) {
                history.clear();
            }
            messages = new ArrayList<>(history);
        }
        messages.add(LlmClient.Message.user(request));
        int maxSteps = AgentPrefs.maxSteps(app);
        try {
            List<LlmClient.Tool> toolList = tools.tools();
            for (int step = 0; step < maxSteps; step++) {
                if (run != generation) {
                    return;
                }
                post(run, () -> listener.onStatus("Thinking"));
                trim(messages);
                LlmClient.Reply reply = LlmClient.chat(config, systemPrompt(), messages, toolList);
                if (run != generation) {
                    return;
                }
                List<LlmClient.ToolCall> calls = reply.toolCalls;
                if (calls == null || calls.isEmpty()) {
                    String text = reply.text == null || reply.text.trim().isEmpty() ? "Done." : reply.text.trim();
                    messages.add(LlmClient.Message.assistant(text, null));
                    commit(run, messages);
                    postDone(run, () -> listener.onReply(text));
                    return;
                }
                messages.add(LlmClient.Message.assistant(reply.text, calls));
                String action = describe(calls.get(0).name, calls.get(0).argsJson);
                boolean retry = retryPending;
                retryPending = false;
                boolean screenRead = "Reading the screen".equals(action);
                String progress = progressLine(reply.text);
                if (progress.isEmpty()) {
                    progress = retry ? "That didn't work, let me try another way."
                            : action.isEmpty() || screenRead ? ""
                            : "Okay, " + lowerFirst(stripEndDot(action)) + ".";
                }
                if (!action.isEmpty() && !screenRead) {
                    main.post(() -> {
                        if (run == generation) {
                            lastAction = action;
                        }
                    });
                }
                if (!progress.isEmpty()) {
                    String line = progress;
                    post(run, () -> listener.onStatus(line));
                    main.post(() -> {
                        if (run == generation && confirmation == null) {
                            speakProgressText(line);
                        }
                    });
                }
                for (LlmClient.ToolCall call : calls) {
                    if (run != generation) {
                        return;
                    }
                    post(run, () -> listener.onStatus(describe(call.name, call.argsJson)));
                    LlmClient.Message result = runTool(call);
                    messages.add(result);
                    String resultText = result.text;
                    if (resultText != null && resultText.startsWith("Error")) {
                        retryPending = true;
                    }
                    post(run, () -> listener.onStep(call.name, call.argsJson, resultText));
                }
                commit(run, messages);
            }
            postDone(run, () -> listener.onError("I stopped after " + maxSteps
                    + " steps without finishing. Try a more specific request."));
        } catch (LlmClient.LlmException e) {
            postDone(run, () -> listener.onError(explain(e, config)));
        } catch (RuntimeException e) {
            // A bug in a tool or a reply parser must not take the launcher's process down with it.
            Log.w(TAG, "Assistant run failed", e);
            postDone(run, () -> listener.onError("Something went wrong: " + clip(String.valueOf(e.getMessage()), 120)));
        }
    }

    private LlmClient.Message runTool(LlmClient.ToolCall call) {
        try {
            LlmClient.Message result = tools.run(call);
            if (result != null) {
                return result;
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Tool " + call.name + " failed", e);
            return LlmClient.Message.toolResult(call.id, call.name, "Error: " + e);
        }
        return LlmClient.Message.toolResult(call.id, call.name, "No result");
    }

    /** Saves messages as the conversation, unless this run was cancelled meanwhile. */
    private synchronized void commit(int run, List<LlmClient.Message> messages) {
        if (run == generation) {
            history.clear();
            history.addAll(messages);
            lastTurnAt = System.currentTimeMillis();
        }
    }

    private void post(int run, Runnable callback) {
        main.post(() -> {
            if (run == generation) {
                callback.run();
            }
        });
    }

    /** A final reply or error: stops progress chatter before handing it to the UI. */
    private void postDone(int run, Runnable callback) {
        main.post(() -> {
            if (run == generation) {
                stopProgress();
                callback.run();
            }
        });
    }

    /** Keeps the request small: the last few requests, one image, and short results from earlier steps. */
    private static void trim(List<LlmClient.Message> messages) {
        int requests = 0;
        for (int i = messages.size() - 1; i > 0; i--) {
            if (isRequest(messages.get(i)) && ++requests == KEEP_REQUESTS) {
                messages.subList(0, i).clear();
                break;
            }
        }
        int lastAssistant = -1;
        for (int i = messages.size() - 1; i >= 0 && lastAssistant < 0; i--) {
            if ("assistant".equals(messages.get(i).role)) {
                lastAssistant = i;
            }
        }
        boolean imageKept = false;
        for (int i = messages.size() - 1; i >= 0; i--) {
            LlmClient.Message m = messages.get(i);
            if (m.imageBase64 != null) {
                if (imageKept) {
                    m.imageBase64 = null;
                    m.imageMime = null;
                }
                imageKept = true;
            }
            if (i < lastAssistant && "tool".equals(m.role) && m.text != null
                    && m.text.length() > OLD_RESULT_CHARS) {
                m.text = m.text.substring(0, OLD_RESULT_CHARS) + "\n[cut]";
            }
        }
    }

    private static boolean isRequest(LlmClient.Message m) {
        return "user".equals(m.role) && m.toolCallId == null;
    }

    // --- Prompt ----------------------------------------------------------------------------------

    private String systemPrompt() {
        String name = AgentPrefs.assistantName(app);
        StringBuilder prompt = new StringBuilder("You are ");
        if (!name.equals(AgentPrefs.DEFAULT_NAME)) {
            prompt.append(name).append(", ");
        }
        prompt.append(PROMPT);
        prompt.append("\n\nNow: ")
                .append(new SimpleDateFormat("EEEE d MMMM yyyy, HH:mm zzz", Locale.US).format(new Date()));
        prompt.append("\nForeground app: ").append(foreground());
        String tag = AgentPrefs.speechLanguage(app);
        prompt.append("\nVoice input language: ").append(tag.isEmpty()
                ? "the TV's (" + Locale.getDefault().toLanguageTag() + ")"
                : AgentPrefs.SPEECH_LANGUAGE_NAMES[indexOf(AgentPrefs.SPEECH_LANGUAGES, tag)] + " (" + tag + ")");
        // The user may move and rename the card, which get_screen's own note can't know.
        prompt.append("\nYour own status card on screen is headed ").append(name.toUpperCase(Locale.ROOT))
                .append(", in the ").append(AgentPrefs.overlayCorner(app).replace('_', ' '))
                .append(" corner. It is not part of the app.");
        String skillText = skill();
        if (!skillText.isEmpty()) {
            prompt.append("\n\n").append(skillText);
        }
        if (AgentPrefs.jarvisStyle(app)) {
            prompt.append("\n\nStyle: answer like JARVIS from Iron Man. Be concise, calm, capable and"
                    + " lightly witty; call the user sir or by name occasionally; keep replies to one"
                    + " or two short sentences; never be wordy or dramatic.");
        }
        String custom = AgentPrefs.customInstructions(app);
        if (!custom.isEmpty()) {
            prompt.append("\n\nUser's instructions:\n").append(custom);
        }
        return prompt.toString();
    }

    private static int indexOf(String[] values, String value) {
        for (int i = 0; i < values.length; i++) {
            if (values[i].equals(value)) {
                return i;
            }
        }
        return 0;
    }

    private static String foreground() {
        AgentService service = AgentService.instance();
        if (service == null) {
            return "unknown (TV Home's agent accessibility service is off, so reading and clicking"
                    + " the screen may not work)";
        }
        String shown = service.foreground();
        // Right after the panel closes, the last window event can still be the panel itself.
        if (shown == null || shown.isEmpty() || shown.contains("AssistantActivity")) {
            return "unknown, call get_screen";
        }
        return shown;
    }

    /** res/raw/tv_skill, looked up by name so TV Home builds without it. */
    private String skill() {
        if (skill == null) {
            int id = app.getResources().getIdentifier("tv_skill", "raw", app.getPackageName());
            skill = id == 0 ? "" : readRaw(id);
        }
        return skill;
    }

    private String readRaw(int id) {
        try (InputStream in = app.getResources().openRawResource(id)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int n; (n = in.read(buffer)) > 0; ) {
                out.write(buffer, 0, n);
            }
            return out.toString("UTF-8").trim();
        } catch (IOException | Resources.NotFoundException e) {
            return "";
        }
    }

    // --- Messages --------------------------------------------------------------------------------

    /** A short line for the TV while a tool runs, e.g. "Pressing DOWN x3" or "Opening YouTube". */
    static String describe(String tool, String argsJson) {
        JSONObject a;
        try {
            a = new JSONObject(argsJson == null || argsJson.trim().isEmpty() ? "{}" : argsJson);
        } catch (JSONException e) {
            a = new JSONObject();
        }
        switch (tool == null ? "" : tool) {
            case "press_key": {
                String key = arg(a, "key", "keycode", "name").toUpperCase(Locale.ROOT)
                        .replace("KEYCODE_", "").replace("DPAD_", "");
                int times = a.optInt("times", a.optInt("count", a.optInt("repeat", 1)));
                return "Pressing " + or(key, "a key") + (times > 1 ? " x" + times : "");
            }
            case "launch_app": return "Opening " + or(arg(a, "name_or_package", "name", "package"), "an app");
            case "open_url": return "Opening " + or(host(arg(a, "url")), "a web page");
            case "search_in_app": {
                String in = arg(a, "app", "name", "package");
                String query = arg(a, "query", "text");
                return "Searching" + (in.isEmpty() ? "" : " " + in) + (query.isEmpty() ? "" : " for " + query);
            }
            case "tune_channel": return "Tuning to " + or(arg(a, "channel", "number", "name", "query"), "a channel");
            case "list_channels": return "Looking up channels";
            case "list_apps": return "Checking installed apps";
            case "get_screen": return "Reading the screen";
            case "click": return "Selecting an item";
            case "click_text": return "Selecting " + or(quoted(arg(a, "text")), "an item");
            case "type_text": return "Typing " + or(quoted(arg(a, "text")), "text");
            case "scroll": return "Scrolling " + or(arg(a, "direction"), "down");
            case "open_guide": return "Opening the TV guide";
            case "set_volume": {
                String level = arg(a, "level");
                int delta = a.optInt("delta", 0);
                return !level.isEmpty() ? "Setting the volume to " + level
                        : delta != 0 ? "Turning the volume " + (delta > 0 ? "up" : "down") : "Setting the volume";
            }
            case "media_control": return capitalised(or(arg(a, "action", "command"), "media key").replace('_', ' '));
            case "open_settings": return "Opening settings";
            case "adb_shell": return "Running a system command";
            case "wait": return "Waiting";
            case "set_theme": return "Changing the theme";
            default: return capitalised(or(tool, "Working").replace('_', ' '));
        }
    }

    private static String arg(JSONObject args, String... names) {
        for (String name : names) {
            String value = args.optString(name, "").trim();
            if (!value.isEmpty()) {
                return value;
            }
        }
        return "";
    }

    private static String or(String value, String fallback) {
        return value == null || value.isEmpty() ? fallback : value;
    }

    private static String quoted(String text) {
        return text.isEmpty() ? "" : "“" + clip(text, 40) + "”";
    }

    private static String host(String url) {
        String rest = url.replaceFirst("^[a-zA-Z]+://", "");
        int end = rest.indexOf('/');
        return end < 0 ? rest : rest.substring(0, end);
    }

    private static String capitalised(String text) {
        return text.isEmpty() ? text : Character.toUpperCase(text.charAt(0)) + text.substring(1);
    }

    private static String clip(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max - 1) + "…";
    }

    private static String name(String provider) {
        switch (provider) {
            case AgentPrefs.ANTHROPIC: return "Claude";
            case AgentPrefs.OPENAI: return "OpenAI";
            case AgentPrefs.KILO: return "Kilo Code";
            case AgentPrefs.OPENCODE: return "OpenCode";
            default: return "OpenRouter";
        }
    }

    /** What went wrong, in words someone on the sofa can act on. */
    private static String explain(LlmClient.LlmException e, LlmClient.Config config) {
        String name = name(config.provider);
        String detail = e.getMessage() == null ? "" : e.getMessage();
        if (e.status == 0 && detail.startsWith("Network error")) { // LlmClient's words for an IOException
            return "I can't reach " + name + ". Check the TV's internet connection.";
        }
        switch (e.status) {
            case 401:
            case 403:
                if (AgentPrefs.OPENCODE.equals(config.provider)) {
                    return "OpenCode didn't accept the request. Free models need no key; paid models"
                            + " need your Console key in TV Home Settings > Assistant.";
                }
                if (AgentPrefs.KILO.equals(config.provider) && config.apiKey.isEmpty()) {
                    return "Kilo Code needs a key for paid models. Pick a free model, or add your key in"
                            + " TV Home Settings > Assistant.";
                }
                return name + " didn't accept the API key. Check it in TV Home Settings > Assistant.";
            case 402:
                return name + " says the account is out of credit. Add credit, or pick a free model"
                        + " in TV Home Settings > Assistant.";
            case 404:
                return name + " doesn't know the model " + config.model
                        + ". Pick another in TV Home Settings > Assistant.";
            case 429:
                if (AgentPrefs.OPENCODE.equals(config.provider)
                        && (detail.contains("FreeUsageLimit") || detail.contains("Free usage limit"))) {
                    return "OpenCode's free limit is used up for now. Wait a while, or add a Console key"
                            + " in TV Home Settings > Assistant.";
                }
                return name + " is rate limiting requests. Wait a minute, or pick another model.";
            default:
                return name + " failed" + (detail.isEmpty() ? "." : ": " + clip(detail, 160));
        }
    }

    // --- Confirm ---------------------------------------------------------------------------------

    /**
     * AgentTools' yes/no, on the agent thread: shows the question in AssistantActivity (opening it
     * if it's closed) and waits for an answer. No answer in 30 s, or a cancel, counts as no.
     */
    private boolean confirm(String question) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return false; // never block the UI thread
        }
        Confirmation asked = new Confirmation(question);
        confirmation = asked;
        main.post(() -> {
            try {
                // Delivered to onNewIntent when the panel is already up.
                app.startActivity(new Intent(app, AssistantActivity.class)
                        .putExtra(AssistantActivity.EXTRA_CONFIRM, true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (RuntimeException e) {
                Log.w(TAG, "Can't show the confirm", e);
                answerConfirm(false);
            }
        });
        try {
            asked.answered.await(CONFIRM_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (confirmation == asked) {
            confirmation = null;
        }
        main.post(() -> {
            if (confirmListener != null) {
                confirmListener.run();
            }
        });
        return asked.yes;
    }

    /** The question a tool is waiting on, or null. */
    String pendingConfirm() {
        Confirmation asked = confirmation;
        return asked == null ? null : asked.question;
    }

    void answerConfirm(boolean yes) {
        Confirmation asked = confirmation;
        if (asked != null) {
            asked.yes = yes;
            asked.answered.countDown();
        }
    }

    /** Runs on the main thread when a question is answered or times out; null to stop. */
    void setConfirmListener(Runnable listener) {
        confirmListener = listener;
    }

    Runnable confirmListener() {
        return confirmListener;
    }

    // --- Speech ----------------------------------------------------------------------------------

    /**
     * Reads text aloud with the system TTS engine. Held here, not by the panel, so replies are
     * spoken after it closes; released after a minute of silence. Main thread only.
     */
    void speak(String text) {
        speak(text, null);
    }

    /** Speaks text, then runs onDone on the main thread when the final utterance finishes. */
    void speak(String text, Runnable onDone) {
        if (text == null || text.trim().isEmpty()) {
            if (onDone != null) {
                onDone.run();
            }
            return;
        }
        prepareSpeech();
        String id;
        if (onDone != null) {
            pendingDone = onDone;
            pendingDoneId = "finish-" + (++utteranceSeq);
            id = pendingDoneId;
        } else {
            pendingDone = null;
            pendingDoneId = null;
            id = "reply";
        }
        if (useCloudSpeech()) {
            stopLocalSpeechOnly();
            sayCloud(text, id);
        } else {
            sayLocal(text, id);
        }
    }

    private boolean useCloudSpeech() {
        return AgentPrefs.speakReplies(app)
                && AgentPrefs.VOICE_SARVAM.equals(AgentPrefs.ttsProvider(app))
                && !AgentPrefs.sarvamApiKey(app).isEmpty();
    }

    /**
     * Starts the TTS engine early, while the panel listens or the model works, so the first word
     * plays with the reply text instead of a second or two after it. Main thread only.
     */
    void prepareSpeech() {
        if (!AgentPrefs.speakReplies(app)) {
            return;
        }
        main.removeCallbacks(ttsShutdown);
        main.postDelayed(ttsShutdown, TTS_IDLE_MS);
        if (!useCloudSpeech()) {
            prepareLocalSpeech();
        }
    }

    private void prepareLocalSpeech() {
        main.removeCallbacks(ttsShutdown);
        main.postDelayed(ttsShutdown, TTS_IDLE_MS);
        if (tts != null) {
            return;
        }
        ttsReady = false;
        ttsKey = "";
        tts = new TextToSpeech(app, status -> {
            if (tts == null) {
                return;
            }
            ttsReady = status == TextToSpeech.SUCCESS;
            if (ttsReady) {
                // Load the voice now, while the panel listens or the model works. Switching
                // language at reply time made Google TTS load the en-in voice for 7 s first.
                applyVoice(preferredLocale());
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override
                    public void onStart(String utteranceId) {
                    }

                    @Override
                    public void onDone(String utteranceId) {
                        main.post(() -> utteranceDone(utteranceId));
                    }

                    @Override
                    public void onError(String utteranceId) {
                        main.post(() -> utteranceDone(utteranceId));
                    }
                });
            }
            if (ttsReady && ttsPending != null) {
                String queued = ttsPending;
                String id = ttsPendingId != null ? ttsPendingId : "reply";
                ttsPending = null;
                ttsPendingId = null;
                sayLocalNow(queued, id);
            } else if (!ttsReady) {
                ttsPending = null;
                ttsPendingId = null;
                pendingDone = null;
                pendingDoneId = null;
            }
        });
    }

    /** Queues a line for the system TTS, starting the engine first if needed. */
    private void sayLocal(String text, String id) {
        cancelCloudSpeech();
        main.removeCallbacks(ttsShutdown);
        main.postDelayed(ttsShutdown, TTS_IDLE_MS);
        ttsPending = text;
        ttsPendingId = id;
        if (ttsReady) {
            ttsPending = null;
            ttsPendingId = null;
            sayLocalNow(text, id);
        } else {
            prepareLocalSpeech();
        }
    }

    private void stopLocalSpeechOnly() {
        ttsPending = null;
        ttsPendingId = null;
        if (tts != null && ttsReady) {
            tts.stop();
        }
    }

    /** Speaks a line through Sarvam Bulbul, falling back to the system voice on failure. */
    private void sayCloud(String text, String id) {
        cancelCloudSpeech();
        int gen = ++cloudSeq;
        cloudBusy = true;
        cloudText = text;
        main.removeCallbacks(ttsShutdown);
        main.postDelayed(ttsShutdown, TTS_IDLE_MS);
        String key = AgentPrefs.sarvamApiKey(app);
        Locale locale = voiceLocale(text);
        String language = locale.toLanguageTag();
        String speaker = AgentPrefs.sarvamSpeaker(app, locale.getLanguage());
        float speed = AgentPrefs.voiceSpeed(app);
        float pitch = (AgentPrefs.voicePitch(app) - 1f) * 0.5f;
        new Thread(() -> {
            try {
                byte[] wav = SarvamTts.synthesize(key, text, language, speaker, "bulbul:v4-flash",
                        speed, pitch);
                if (gen != cloudSeq) {
                    return;
                }
                File file = new File(app.getCacheDir(), "voice-" + gen + ".wav");
                try (FileOutputStream out = new FileOutputStream(file)) {
                    out.write(wav);
                }
                main.post(() -> {
                    if (gen != cloudSeq) {
                        file.delete();
                        return;
                    }
                    playCloud(file, text, id, gen);
                });
            } catch (Exception e) {
                Log.w(TAG, "Sarvam voice failed, using the system voice", e);
                main.post(() -> {
                    if (gen != cloudSeq) {
                        return;
                    }
                    cloudBusy = false;
                    cloudText = null;
                    sayLocal(text, id); // falls back to the TV's own voice
                });
            }
        }, "speech-sarvam").start();
    }

    private void playCloud(File file, String text, String id, int gen) {
        if (gen != cloudSeq) {
            file.delete();
            return;
        }
        releaseCloudPlayer();
        MediaPlayer player = new MediaPlayer();
        cloudPlayer = player;
        cloudFile = file;
        try {
            player.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build());
            player.setDataSource(file.getAbsolutePath());
            player.setOnCompletionListener(mp -> {
                if (mp == cloudPlayer && gen == cloudSeq) {
                    cloudDone(id);
                }
            });
            player.setOnErrorListener((mp, what, extra) -> {
                main.post(() -> {
                    if (gen == cloudSeq) {
                        cloudBusy = false;
                        cloudText = null;
                        sayLocal(text, id);
                    }
                });
                return true;
            });
            player.prepare();
            player.start();
        } catch (Exception e) {
            Log.w(TAG, "Couldn't play Sarvam voice, using the system voice", e);
            cloudBusy = false;
            cloudText = null;
            releaseCloudPlayer();
            sayLocal(text, id);
        }
    }

    private void cloudDone(String id) {
        cloudBusy = false;
        cloudText = null;
        releaseCloudPlayer();
        main.removeCallbacks(ttsShutdown);
        main.postDelayed(ttsShutdown, TTS_IDLE_MS);
        utteranceDone(id);
    }

    private void releaseCloudPlayer() {
        MediaPlayer player = cloudPlayer;
        cloudPlayer = null;
        if (player != null) {
            try {
                player.setOnCompletionListener(null);
                player.setOnErrorListener(null);
                if (player.isPlaying()) {
                    player.stop();
                }
            } catch (RuntimeException ignored) {
                // already stopped
            }
            try {
                player.release();
            } catch (RuntimeException ignored) {
                // already released
            }
        }
        File file = cloudFile;
        cloudFile = null;
        if (file != null) {
            file.delete();
        }
    }

    private void cancelCloudSpeech() {
        cloudSeq++;
        cloudBusy = false;
        cloudText = null;
        releaseCloudPlayer();
    }

    private boolean isSpeaking() {
        if (cloudBusy) {
            return true;
        }
        if (cloudPlayer != null) {
            try {
                if (cloudPlayer.isPlaying()) {
                    return true;
                }
            } catch (RuntimeException ignored) {
                // released
            }
        }
        return tts != null && ttsReady && tts.isSpeaking();
    }

    /** Fires the callback waiting for a final reply once its TTS utterance finishes. */
    private void utteranceDone(String id) {
        if (pendingDoneId != null && pendingDoneId.equals(id)) {
            Runnable done = pendingDone;
            pendingDone = null;
            pendingDoneId = null;
            if (done != null) {
                done.run();
            }
        }
    }

    /** The language the next reply is likely to use: the chosen speech language, else the TV's. */
    private Locale preferredLocale() {
        String tag = AgentPrefs.speechLanguage(app);
        return tag.isEmpty() ? Locale.getDefault() : Locale.forLanguageTag(tag);
    }

    private void applyVoice(Locale locale) {
        tts.setSpeechRate(AgentPrefs.voiceSpeed(app));
        tts.setPitch(AgentPrefs.voicePitch(app));
        String chosen = AgentPrefs.ttsVoice(app);
        String key = locale.toLanguageTag() + "|" + chosen;
        if (key.equals(ttsKey)) {
            return;
        }
        boolean set = false;
        if (!chosen.isEmpty()) {
            try {
                Set<Voice> voices = tts.getVoices();
                if (voices != null) {
                    for (Voice voice : voices) {
                        if (chosen.equals(voice.getName())
                                && voice.getLocale().getLanguage().equals(locale.getLanguage())
                                && tts.setVoice(voice) == TextToSpeech.SUCCESS) {
                            set = true;
                            break;
                        }
                    }
                }
            } catch (RuntimeException e) {
                set = false;
            }
        }
        if (!set && tts.setLanguage(locale) < TextToSpeech.LANG_AVAILABLE) {
            tts.setLanguage(Locale.getDefault()); // no voice for it on this TV
        }
        ttsKey = key;
    }

    /** Speaks with the voice settings as they are now, so a change in Settings applies at once. */
    private void sayLocalNow(String text, String utteranceId) {
        applyVoice(voiceLocale(text));
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId);
    }

    /**
     * The speech language, or the TV's when none is set. A reply with only Latin letters (to a typed
     * English request, say) gets the TV's voice too, rather than a Tamil or Hindi one reading English.
     */
    private Locale voiceLocale(String text) {
        String tag = AgentPrefs.speechLanguage(app);
        boolean latinOnly = text.codePoints().noneMatch(cp -> Character.isLetter(cp)
                && Character.UnicodeScript.of(cp) != Character.UnicodeScript.LATIN);
        return tag.isEmpty() || latinOnly && !tag.startsWith("en") ? Locale.getDefault() : Locale.forLanguageTag(tag);
    }

    /** Before listening, so the microphone doesn't hear the last reply. */
    void stopSpeaking() {
        ttsPending = null;
        ttsPendingId = null;
        pendingDone = null;
        pendingDoneId = null;
        cancelCloudSpeech();
        if (tts != null && ttsReady) {
            tts.stop();
        }
    }

    /** Starts spoken progress for a model run; main thread only. */
    private void startProgress(int run) {
        main.post(() -> {
            if (run != generation || !AgentPrefs.speakProgress(app) || !AgentPrefs.speakReplies(app)) {
                return;
            }
            progressRun = run;
            lastProgressAt = 0;
            lastAction = "";
            lastProgress = "";
            retryPending = false;
            main.removeCallbacks(progressTicker);
            main.postDelayed(progressTicker, PROGRESS_FIRST_MS);
        });
    }

    private void stopProgress() {
        progressRun = -1;
        main.removeCallbacks(progressTicker);
    }

    /** Speaks the model's own progress line or the real action, never cutting speech or a confirm. */
    private void speakProgressText(String text) {
        if (!AgentPrefs.speakProgress(app) || !AgentPrefs.speakReplies(app)) {
            return;
        }
        if (isSpeaking() || confirmation != null) {
            return;
        }
        String line = progressLine(text);
        if (line.isEmpty() || line.equals(lastProgress)) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastProgressAt < 1200) {
            return;
        }
        lastProgressAt = now;
        lastProgress = line;
        if (useCloudSpeech()) {
            stopLocalSpeechOnly();
            sayCloud(line, "progress");
        } else {
            sayLocal(line, "progress");
        }
    }

    private static String progressLine(String text) {
        if (text == null) {
            return "";
        }
        String flat = text.replaceAll("[*_`#>]+", "").replaceAll("\\s+", " ").trim();
        if (flat.length() > 140) {
            flat = flat.substring(0, 140).replaceAll("\\s+\\S*$", "") + ".";
        }
        return flat;
    }

    private static String lowerFirst(String text) {
        return text.isEmpty() ? text : Character.toLowerCase(text.charAt(0)) + text.substring(1);
    }

    private static String stripEndDot(String text) {
        return text.endsWith(".") ? text.substring(0, text.length() - 1) : text;
    }

    private void shutdownTtsWhenIdle() {
        if (cloudBusy || ttsPending != null || isSpeaking() || (tts != null && !ttsReady)) {
            main.postDelayed(ttsShutdown, TTS_IDLE_MS);
            return;
        }
        if (tts != null) {
            tts.shutdown();
            tts = null;
            ttsReady = false;
            ttsKey = "";
        }
        ttsPending = null;
        ttsPendingId = null;
        pendingDone = null;
        pendingDoneId = null;
        cancelCloudSpeech();
    }
}
