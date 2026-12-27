# TV Home Assistant: build spec (shared by all subagents)

Goal: replace Google Assistant (com.google.android.katniss) on the Airtel Xstream box with an
AI agent built into TV Home (package `dev.tvhome`). The remote's voice button opens it; the user
speaks or types a request; an LLM chosen in Settings drives the TV through tools until done.

## Ground rules

- Source tree: `~/tv-debloat/launcher` (git repo, baseline commit = TV Home 2.0). Package
  `dev.tvhome`, flat (no sub-packages), plain Android framework Views, no libraries, no Gradle.
  Java 11 language level (`javac --release 11`), compiled against android-35 `android.jar`,
  minSdk 26, targetSdk 34. JSON with `org.json`. HTTP with `HttpURLConnection`.
- Build: `BUILD_DIR=build-<yourname> ./build.sh` (aapt2, javac, d8, sign). Use your own BUILD_DIR.
  Other subagents edit other files at the same time; if the build fails only in files you do not
  own, that is expected mid-way: fix errors in your files only.
- Do NOT install on the TV or change TV settings unless your task says so. Read-only adb is fine:
  `export ANDROID_SERIAL=192.168.1.2:5555`.
- Match the existing code: final classes, package-private, short Javadoc on each class saying
  why it exists, comments only where the code is not obvious, no em dashes in comments/UI text.
- Never log API keys. Never put API keys in `Prefs` (that file is exported by Settings backup).
- Do not edit files you do not own. Need a change elsewhere? Write it in your final report.
- Parallel work (2.21 on): each agent gets a git worktree `~/tv-debloat/wt/<name>` on branch
  `wt/<name>`, commits there, and the lead merges the branches into master, then adds one
  integration commit for the glue between them.

## Device facts (verified 2026-12-26)

- Vantiva XstreamIPTV1-VT, Android 14 (API 34), 1920x1080 at 320 dpi (960x540 dp), Amlogic.
- Remote voice button: BT "Airtel Keyboard" kl maps scan 217 to `ASSIST` (KEYCODE_ASSIST 219);
  IR remote maps 217 to `SEARCH` (84). Pressing it runs the ASSISTANT role holder's
  VoiceInteractionService (`showSession`); today that is katniss
  (`com.google.android.katniss/.search.serviceapi.KatnissVoiceInteractionService`).
- `voice_recognition_service` = `com.google.android.tts/com.google.android.apps.speech.tts.googletts.service.GoogleTTSRecognitionService`
  (keep using it, by explicit ComponentName). Audio input "Built-In Mic" exists.
- adbd listens on TCP 5555 (`service.adb.tcp.port=5555`, runtime prop, may reset on reboot),
  `ro.adb.secure=1`, so an app can open `127.0.0.1:5555` and speak the ADB protocol after the
  user accepts the RSA key prompt once ("Always allow").
- Existing accessibility service `dev.tvhome/.HomeKeyService` (leave it as is).
- Live TV only plays inside `com.airtel.tv`; `AirtelTv.tune(ctx, "123")` tunes a channel,
  `ChannelStore.all/search/find` lists channels, `AirtelTv.openGuide`, `AirtelTv.openLiveTv`.
- Third-party apps: Hotstar `in.startv.hotstar`, Xstream `tv.airtel.xstream.tvapp`, VLC, Kodi,
  CloudStream, Firefox, LocalSend, X-plore, F-Droid, Termux, AIDA64, TV Quick Actions.

## Components and ownership

| File | Owner |
| --- | --- |
| `Theme.java`, `TileView.java`, `GlowView.java`, `Wallpaper.java`, `HomeActivity.java`, `ChannelBrowser.java`, `ChannelSearch.java`, `ChannelGrid.java`, `AppMenu.java`, `SettingsDialog.java` (phase 1), `DESIGN.md`, `THEME_AUDIT.md` | theme |
| `LlmClient.java` | llm |
| `LocalAdb.java` | adb |
| `AgentService.java`, `AgentOverlay.java`, `AgentTools.java`, `ShellPolicy.java`, `Scheduler.java`, `ScheduleReceiver.java`, `res/xml/agent_service.xml`, `res/values/agent_strings.xml` | control |
| `AgentLoop.java`, `AgentPrefs.java`, `QuickCommands.java`, `AssistantActivity.java`, `AssistService.java`, `AssistSessionService.java`, `AssistRecognitionService.java`, `res/xml/assist_service.xml`, `res/values/assist_strings.xml`, later the Assistant pages in `SettingsDialog.java` | assistant |
| `VoiceInput.java`, `VoiceText.java`, `SarvamTts.java` (and the speech half of `AgentLoop.java`) | voice |
| `~/tv-debloat/skills/airtel-tv-control/SKILL.md`, `res/raw/tv_skill.md`, `res/raw/skill_*.md`, `Skills.java` | skill |
| `AndroidManifest.xml`, `build.sh`, `Prefs.java`, `tools/`, final integration | lead |

## Interfaces (code against these exactly)

### AgentPrefs (assistant)

SharedPreferences file `"assistant"` (not part of the Settings backup).

```java
final class AgentPrefs {
    static final String ANTHROPIC = "anthropic", OPENAI = "openai", OPENROUTER = "openrouter",
            KILO = "kilo", OPENCODE = "opencode";
    static String provider(Context c);              // default OPENROUTER
    static void setProvider(Context c, String id);
    static String baseUrl(Context c, String provider);   // defaults below
    static void setBaseUrl(Context c, String provider, String url);
    /** "" unless the base URL's origin still matches the one the key was saved for. */
    static String apiKey(Context c, String provider);
    static void setApiKey(Context c, String provider, String key);   // also saves <provider>_key_origin
    static String origin(String url);               // "https://host:443", lower case
    static String model(Context c, String provider);
    static void setModel(Context c, String provider, String model);
    static boolean freeOnly(Context c);             // OpenRouter model list filter, default true
    static void setFreeOnly(Context c, boolean on);
    static int primaryKey(Context c);               // 0 = default voice assistant key
    static int secondaryKey(Context c);             // 0 = none
    static boolean isAssistantKey(Context c, int keyCode);
    static boolean isVoiceKey(int keyCode);          // SEARCH, ASSIST, VOICE_ASSIST, BUTTON_14
    static void setPrimaryKey(Context c, int keyCode);
    static void setSecondaryKey(Context c, int keyCode);
    static final String RECOGNIZER_GOOGLE = "google", RECOGNIZER_GROQ = "groq",
            RECOGNIZER_DEEPGRAM = "deepgram", RECOGNIZER_GEMINI = "gemini",
            RECOGNIZER_SARVAM = "sarvam";
    static String recognizer(Context c);
    static void setRecognizer(Context c, String recognizer);
    static String speechApiKey(Context c, String recognizer);
    static void setSpeechApiKey(Context c, String recognizer, String key);
    static String speechModel(Context c, String recognizer);
    static void setSpeechModel(Context c, String recognizer, String model);
    static String sarvamApiKey(Context c);           // shared speech input + cloud voice key
    static void setSarvamApiKey(Context c, String key);
    static boolean assistantBubble(Context c);       // default false
    static void setAssistantBubble(Context c, boolean on);
    static final String VOICE_SYSTEM = "system", VOICE_SARVAM = "sarvam";
    static String ttsProvider(Context c);            // reply voice engine, default system
    static void setTtsProvider(Context c, String provider);
    static String ttsVoice(Context c);               // "" = engine default
    static void setTtsVoice(Context c, String name);
    static String ttsSarvamVoice(Context c);         // "" = auto by language
    static void setTtsSarvamVoice(Context c, String name);
    /** The chosen Sarvam voice when its id (name_lang_style) speaks language, else the auto one. */
    static String sarvamSpeaker(Context c, String language);
    static boolean voiceMuted(Context c);            // listening has the TV muted; see VoiceInput
    static void setVoiceMuted(Context c, boolean on); // commit(), so it is on disk before the mute
    static boolean speakProgress(Context c);         // short spoken updates, default true
    static void setSpeakProgress(Context c, boolean on);
    static boolean liveConversation(Context c);      // auto-listen after replies, default false
    static void setLiveConversation(Context c, boolean on);
    static boolean jarvisStyle(Context c);           // concise witty JARVIS style, default false
    static void setJarvisStyle(Context c, boolean on);
    static boolean anthropicBearer(Context c);      // send Authorization: Bearer instead of x-api-key
    static void setAnthropicBearer(Context c, boolean on);
    static boolean speakReplies(Context c);         // TextToSpeech, default true
    static boolean confirmRisky(Context c);         // confirm risky shell commands, default true
    static boolean allowShell(Context c);           // adb_shell tool, default true
    static boolean sendScreenshots(Context c);      // screenshots to vision models, default false
    static int maxSteps(Context c);                 // default 25
    static LlmClient.Config config(Context c);      // current provider's config
}
```

Defaults: anthropic base `https://api.anthropic.com`, model `claude-sonnet-5-5`; openai base
`https://api.openai.com/v1`, model `gpt-4o-mini`; openrouter base `https://openrouter.ai/api/v1`,
model `openrouter/auto` until one is picked; kilo base `https://ai-gateway.kilo.ai/api/v1`, model
`kilo-auto/free`; opencode base `https://opencode.ai/inference/openai/v1`, model `big-pickle`.
Kilo Code and OpenCode free models need no key. OpenCode chat uses raw Conscrypt TLS with Bun's 17
cipher suites and ALPN http/1.1, OpenCode client/session headers, `stream: true`, a `read`
placeholder tool and an `<env>` system block, and parses SSE replies (see LlmClient.OpenCode).
Keys are bound to the base URL's origin (pref `<provider>_key_origin`): changing the host from
Settings, the config receiver or a shell hides the key until it is saved again; keys saved before
2.21 bind to the URL in use on first read.

### LlmClient (llm)

```java
final class LlmClient {
    static final class Config {
        final String provider, baseUrl, apiKey, model; final boolean bearer;
        Config(String provider, String baseUrl, String apiKey, String model, boolean bearer);
    }
    static final class Model {
        final String id, name; final int contextLength;
        final boolean free, tools, images;
    }
    /** One tool call the model asked for. argsJson is the raw JSON object text; extra is provider
     * round-trip data such as Gemini's extra_content.thought_signature. */
    static final class ToolCall { final String id, name, argsJson; final JSONObject extra; }
    /**
     * One conversation turn in a provider-neutral form.
     * role: "user" | "assistant" | "tool". For "tool": toolCallId + text (result), optional image.
     * For "assistant": text and/or toolCalls. imagePng: optional JPEG/PNG bytes base64 already
     * (imageMime says which), sent only to providers/models that take images.
     */
    static final class Message {
        String role, text, toolCallId, toolName, imageBase64, imageMime;
        List<ToolCall> toolCalls;
        /** User turns: TV Home's facts (clock, app in front, language) sent in front of text. */
        String context;
        /** Assistant turns: OpenRouter's reasoning_details, sent back so Gemini keeps its thoughts. */
        JSONArray reasoning;
        static Message user(String text);
        static Message assistant(String text, List<ToolCall> calls);
        static Message toolResult(String toolCallId, String toolName, String text);
    }
    static final class Tool { final String name, description; final JSONObject schema; Tool(...); }
    static final class Reply {
        final String text; final List<ToolCall> toolCalls; final String stopReason;
        final JSONArray reasoning;                  // OpenRouter reasoning_details or null
        boolean cutOff();                           // stopReason length / max_tokens
    }
    static final class LlmException extends Exception { final int status; }
    static final String CANCELLED = "Cancelled";   // LlmException message after abort()
    /** One request's options; abort() from any thread closes its connection at once. */
    static final class Call {
        boolean noTools;                            // tools stay defined but tool_choice none
        int maxTokens;                              // 0 = default 4096
        volatile Consumer<String> onRetry;          // "Rate limited, trying again in 4 s"
        void abort();
    }

    /** Blocking; call off the main thread. */
    static Reply chat(Config config, String system, List<Message> messages, List<Tool> tools)
            throws LlmException;
    static Reply chat(Config config, String system, List<Message> messages, List<Tool> tools, Call call)
            throws LlmException;
    /** New conversation: OpenCode gets a new session id on the next request. */
    static void newConversation();
    /** Blocking. OpenRouter: public /models, freeOnly keeps pricing prompt=0 and completion=0. */
    static List<Model> listModels(Config config, boolean freeOnly) throws LlmException;
    /** Blocking: a one-line "OK, model replied" or throws. */
    static String test(Config config) throws LlmException;
}
```

Wire formats:
- anthropic: `POST {base}/v1/messages` (if base already ends with `/v1`, do not add it again),
  headers `x-api-key` (or `Authorization: Bearer` when `bearer`), `anthropic-version: 2023-06-01`,
  `content-type: application/json`; body `{model, max_tokens: 4096, system, messages, tools:[{name,
  description, input_schema}]}`; tool results as `{"type":"tool_result","tool_use_id",...}` blocks
  in a user message; consecutive tool results merged into one user message; images as
  `{"type":"image","source":{"type":"base64","media_type","data"}}`. Models: `GET {base}/v1/models`.
- openai / openrouter: `POST {base}/chat/completions`, `Authorization: Bearer`, body
  `{model, messages:[{role:"system"...}], tools:[{type:"function",function:{name,description,parameters}}],
  tool_choice:"auto"}`; tool results as `{role:"tool", tool_call_id, content}`; images as
  `{"type":"image_url","image_url":{"url":"data:image/jpeg;base64,..."}}` parts. OpenRouter adds
  `HTTP-Referer: https://github.com/rickjoeantony/tvhome` and `X-Title: TV Home`. Models:
  `GET {base}/models`; OpenRouter entries carry `pricing.prompt/completion`, `context_length`,
  `supported_parameters` (contains `"tools"`), `architecture.input_modalities` (contains `"image"`).
- Models that do not support tools: fall back to a text protocol: tell the model to reply with a
  single JSON object `{"tool":"name","args":{...}}` or `{"reply":"..."}` and parse it.
- A user message's `context` is prepended to its text on the wire only (history keeps the user's
  words), so the system prompt stays the same all conversation. Anthropic: `cache_control`
  ephemeral on the last system block and on the last assistant turn.
- Round trips: `reasoning_details` (OpenRouter replies; OpenCode stream pieces merged by index) and
  each tool call's `extra_content` (Gemini's thought_signature, also from OpenCode's stream) go back
  with the assistant turn.
- Retries: 408, 429, 5xx and OpenRouter's 200 with an error inside are tried twice more after 2 s
  then 4 s, or after Retry-After up to 20 s (longer fails at once); network errors after 1.5 s then
  3 s (UnknownHostException fails at once); OpenCode SSE errors and streams that end early count
  as retryable. Each retry calls `Call.onRetry`. Connect timeout 15 s, read 90 s.

### LocalAdb (adb)

ADB wire protocol client to the box's own adbd at `127.0.0.1:5555` (legacy TCP, no TLS).
RSA 2048 key generated once and kept in `context.getFilesDir()` (`adbkey`, `adbkey.pub`).

```java
final class LocalAdb {
    static final class Result { final String output; final int exitCode; /* -1 unknown */ }
    /**
     * Blocking. sh -c as the shell user, stdin empty, stderr mixed in. Its own connection per
     * call, so calls run in parallel; interrupting the thread ends it within a quarter second. A
     * command still running at timeoutMs returns its output so far with exit code -1.
     */
    static Result shell(Context c, String command, int timeoutMs) throws IOException;
    /** Blocking. "exec:screencap -p" PNG bytes. */
    static byte[] screencap(Context c, int timeoutMs) throws IOException;
    /** Quick probe: port open and our key authorised. Never blocks the main thread. */
    static boolean available(Context c);
    /** "ok" | "no adbd on 127.0.0.1:5555" | "waiting for the TV to allow debugging" | error text. */
    static String status(Context c);
}
```

### AgentService / AgentTools (control)

`AgentService extends AccessibilityService` (separate from HomeKeyService), config
`res/xml/agent_service.xml`: canRetrieveWindowContent, canPerformGestures, canTakeScreenshot,
canRequestFilterKeyEvents, flagReportViewIds, flagRetrieveInteractiveWindows,
flagRequestFilterKeyEvents, flagIncludeNotImportantViews; typeWindowStateChanged events only (they
feed foreground(); the screen is read on request).

```java
public class AgentService extends AccessibilityService {
    static final int GONE = 0, CLICKED = 1, PRESSED_OK = 2, REFUSED = 3;   // click() results
    static AgentService instance();          // null when not enabled
    String foreground();                     // "package/.Activity" from the last activity window event
    String screenPackage();                  // package of the window dumpUi reads, "" if none
    String dumpUi(int maxNodes);             // = dumpUi(maxNodes, false)
    /** Numbered tree, "Focused: ..." line, bounds @(l,t,r,b) only when asked; ids valid until the next dump. */
    String dumpUi(int maxNodes, boolean bounds);
    String focusBrief();                     // `Card "Sun TV HD"` for the focused node, or null
    /** ACTION_CLICK on the node or a clickable ancestor, else focus + D-pad OK. */
    int click(int nodeId);
    boolean focus(int nodeId); boolean hasFocus(int nodeId);
    String setText(int nodeId, String text); // -1 = focused or only field; text now held, or null
    boolean submit(int nodeId);              // IME Enter on a field
    boolean scroll(int nodeId, String direction);   // up, down, left, right; -1 = list with focus
    int findText(String text);               // node id or -1, case-insensitive contains
    boolean global(String action);           // back home recents notifications lock_screen dpad_up ... dpad_center
    void screenshot(java.util.function.Consumer<android.graphics.Bitmap> done); // API 30 takeScreenshot
    AgentOverlay overlay();                  // TYPE_ACCESSIBILITY_OVERLAY status card
    static boolean bindableKey(int code);    // false for D-pad, OK, BACK, Home, volume, power, Menu, Settings
}
final class AgentOverlay {                   // non-focusable, non-touchable card in the chosen corner
    void begin(String request);              // new run; null for a notice such as a reminder
    void plan(List<String> lines);           // update_plan checklist
    void show(String kicker, String text);   // e.g. ("Assistant", "Pressing DOWN")
    void step(String text, boolean failed);
    void reply(String text, long holdMs);    // final answer, fades after holdMs
    void error(String text, long holdMs);
    void hide();
    boolean showing();
}
final class AgentTools {
    AgentTools(Context c);                   // application context
    List<LlmClient.Tool> tools();            // JSON-schema tool list
    /** Runs on the agent thread (not main). Returns text for the model; may attach a screenshot. */
    LlmClient.Message run(LlmClient.ToolCall call);
    interface Confirm { boolean ask(String question); }  // blocking yes/no shown on TV
    void setConfirm(Confirm c);
    void clearTaint();                       // New chat: forget that untrusted screen text was read
    static boolean opensAssistant(int keyCode);   // SEARCH, ASSIST, VOICE_ASSIST, BUTTON_14
}
```

The key filter in AgentService: the assistant keys (`AgentPrefs.isAssistantKey`; by default
SEARCH, BUTTON_14, ASSIST and VOICE_ASSIST from hardware) open AssistantActivity with
`voice=true`, consumed; injected keys from the virtual keyboard and non-bindable keys pass through.
While Settings captures a key, hardware hotkeys are saved instead, for at most 15 s
(`CAPTURE_MS`). BACK with the panel closed, no run working and a reply speaking (or a Live
conversation turn pending) stops the speech and is consumed (`backStopsReply`). On connect it
re-arms Scheduler and calls `VoiceInput.restoreMuteIfNeeded`.

Tools (names fixed): `get_screen`, `press_key`, `click`, `click_text`, `type_text`, `scroll`,
`launch_app`, `list_apps`, `open_url`, `search_in_app`, `tune_channel`, `list_channels`,
`open_guide`, `set_volume`, `media_control`, `open_settings`, `adb_shell`, `wait`,
`focus_element`, `wait_for`, `now_playing`, `schedule`, `list_schedule`, `cancel_schedule`,
`set_theme`, `read_tv_manual`, `load_skill`, `save_skill` (while learning is allowed),
`delete_skill`. AgentLoop adds `update_plan` and `ask_user` and runs them itself.
Key presses: LocalAdb `input keyevent` when available, else AgentService global actions
(API 33 GLOBAL_ACTION_DPAD_*), AudioManager for volume, `AudioManager.dispatchMediaKeyEvent`
for media keys. press_key refuses multi-digit numbers and the keys that open the assistant (SEARCH
is allowed in YouTube).

- Results: at most 6,000 characters. get_screen wraps the dump in `<screen>...</screen>` as
  untrusted data; action tools end with `Screen now: <app> · focus: <element>` (`settled`).
- Untrusted screens: reading a package outside `TRUSTED_SCREENS` (TV Home, TV Settings, Settings,
  System UI, android, Airtel TV, Xstream, Hotstar) marks the tools for `TAINT_MS` (5 min). While
  marked, every adb_shell, open_url outside `TRUSTED_LINK` and schedule kind request goes through
  Confirm.
- adb_shell: `ShellPolicy.check` first; BLOCKED returns an error, HIDDEN always confirms, ASK
  confirms while `confirmRisky`; `timeout_s` 1 to 120, default 20.

### ShellPolicy (control)

Plain Java (no Android classes), so the rules can be tested with javac on a computer.

```java
final class ShellPolicy {
    static final int SAFE = 0;     // read-only and navigation allowlist: runs at once
    static final int ASK = 1;      // anything not on the allowlist, other redirects, background &
    static final int HIDDEN = 2;   // $, backticks, backslashes, glued quotes, sh/eval/base64/xargs/...: always asks
    static final int BLOCKED = 3;  // tvhome, assistantconfig, shared_prefs, run-as, adb_keys, setprop,
                                   // cmd role, settings reset, changes to accessibility/assistant/adb settings
    static int check(String command);                       // verdict for a whole command line
    static boolean mustAsk(int verdict, boolean confirmRisky);
}
```

- Commands are split at unquoted `;`, `&&`, `||`, `|` and newlines; each segment must match the
  allowlist (dumpsys without state-changing verbs, getprop, settings get/list, pm list/path/dump,
  ls/cat/head/tail under /proc, /sys, /sdcard, /storage, /system, /vendor, /data/local/tmp, ps,
  logcat without clear/write flags, am start that isn't uninstall/reset/wipe/assist, input without
  the assist keys, ...); after a pipe only grep, head, tail, wc, sort, uniq, cut, tr.
  `> /dev/null` and `2>&1` are allowed.

### Scheduler, ScheduleReceiver (control)

```java
final class Scheduler {
    static final String SLEEP = "sleep", REMINDER = "reminder", REQUEST = "request";
    static final String ACTION_RUN = "dev.tvhome.action.RUN_SCHEDULED";
    static final class Job { final int id; final String kind; final long at; final String text; final boolean warned; }
    static long when(String at, int inMinutes, long now);  // "21:30", "9:30 pm", "9pm" or minutes; -1 if neither
    static Job add(Context c, String kind, long at, String text);   // a new sleep job replaces the old
    static List<Job> list(Context c);                       // soonest first
    static Job sleepJob(Context c);
    static void setSleep(Context c, int minutes);           // 0 cancels
    static boolean cancel(Context c, int id);
    static String describe(Job job);                        // "Sleep at 23:30", "Reminder at 21:00: ..."
    static boolean exact(Context c);                        // false: alarms may run minutes late
    static void rearm(Context c);                           // drops jobs due while the box was off
    static void fire(Context c, int id, BroadcastReceiver.PendingResult done);
}
public final class ScheduleReceiver extends BroadcastReceiver { }   // ACTION_RUN, BOOT_COMPLETED, MY_PACKAGE_REPLACED
```

- Jobs: SharedPreferences `schedule`, key `jobs` (JSON). Alarms: `setExactAndAllowWhileIdle`
  RTC_WAKEUP (USE_EXACT_ALARM; SCHEDULE_EXACT_ALARM up to API 32), else inexact.
- sleep: one-minute spoken warning while the TV is on, then LocalAdb `input keyevent KEYCODE_SLEEP`,
  else `AgentService.global("lock_screen")`, else `HomeKeyService.lockScreen()`. A sleep job due
  while the box was off is dropped (more than 5 s late).
- reminder: "Reminder: <text>" on the status card (Toast without AgentService), spoken when
  `speakReplies`. request: `AgentLoop.run(text, new AssistantActivity.Relay(...))`. Both are
  skipped while the screen is off and dropped when found over 10 min late.
- Re-armed by ScheduleReceiver after boot and updates, and by HomeKeyService and AgentService on
  connect. TV Home's Settings sleep timer and the gear's quick settings call `setSleep`; Settings >
  Assistant > Scheduled lists jobs and cancels one on OK.

### AgentLoop, AssistantActivity, VoiceInteraction (assistant)

```java
final class AgentLoop {
    interface Listener {            // all called on the main thread
        void onStatus(String text);                 // "Thinking", "Pressing DOWN", "Rate limited, ..."
        void onStep(String toolName, String args, String result);
        void onReply(String text);                  // final answer
        void onError(String message);
        default void onPlan(List<String> steps) {}  // update_plan: "✓ done", "● doing", "! failed", "○ to do"
    }
    static AgentLoop get(Context c);                // process singleton, keeps history 3 minutes
    void run(String request, Listener l);           // background thread, cancels a running one
    void cancel();                                  // aborts the open model call too
    void reset();                                   // cancel, forget history, clear taint, new OpenCode session
    String runningRequest();                        // null between runs
    void pause();                                   // panel up: tools wait, progress speech stops
    void resume();
    static boolean isStop(String request);          // "stop", "cancel", "never mind", ...
    static boolean isNewChat(String request);
    List<String[]> recentTurns();                   // {request, reply} pairs; a pending question last
    String pendingConfirm(); void answerConfirm(boolean yes);
    String pendingQuestion();                       // ask_user question the run waits on, or null
    boolean answerQuestion(String answer);          // "" = closed unanswered; false if none waits
    void setConfirmListener(Runnable listener);     // main thread, when a confirm or question ends
    static String describe(String tool, String argsJson);   // "Opening YouTube", "Planning", ...
    static String planLine(String status, String text);
    static boolean failed(String result);           // Error, Skipped, Could not, No channel, ...
    // Speech, main thread only:
    void speak(String text); void speak(String text, Runnable onDone);
    void speak(String text, Runnable onStart, Runnable onDone);   // onStart at first audio
    void prepareSpeech();                           // warm TTS while listening or working
    boolean isSpeaking();
    void stopSpeaking();                            // also cancels a pending Live conversation turn
    String voiceReport();                           // how the last reply was spoken (Test voice)
}
```

- A run: QuickCommands first (skipped while an answer is awaited and `QuickCommands.looksLikeAnswer`;
  a failed instant command goes to the model with its result), then model steps. The system
  prompt is built once per run (`PROMPT`, `Skills.promptSection`, JARVIS line, custom
  instructions) and stays the same all conversation; the request carries `Message.context`
  (`turnContext`: clock, foreground, voice input language, `VoiceInput.lastDetectedLanguage`,
  last channel from `Prefs.recentChannels`, status card name and corner).
- Limits: `maxSteps` (default 25), `STEP_MS` 120 s per model call, `RUN_MS` 5 min per run without
  time waiting on the user, `MAX_CALLS` 8 per step. At the limit, or after `LOOP_STOP` (5)
  identical call+result pairs (`LOOP_WARN` 3 adds a note), one `noTools` call writes the summary.
- Empty or cut-off replies are asked again once with `EMPTY_NUDGE` (8192 tokens when cut off);
  still empty fails with "The model gave no answer." / "ran out of room", never a fake "Done.".
- A failed call skips the rest of its batch; calls after ask_user are skipped until the answer.
- `trim`: last 4 requests; older results cut once to 1,200 (newest `load_skill` and
  `read_tv_manual` to 6,000); only the newest screenshot; over 60,000 characters results shrink to
  200, then earlier requests and old steps go (never the newest or the update_plan step).
- ask_user: opens AssistantActivity with `EXTRA_ASK`, waits `ASK_MS` (45 s); the wait doesn't count
  against `RUN_MS`.
- Speech: `VoiceText.speakable`, voice locale from `VoiceText.scriptLanguage`; Sarvam in pieces
  (120 then 500 characters) through `SarvamTts.clip`, system TTS as fallback; 401/402/403 pause
  Sarvam 5 min with one Toast, network or 429 one minute; replies take
  `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`. Log tag `TVHome.voice`.

- `AssistantActivity`: translucent full-screen activity, bottom panel in Theme colours
  (kicker ASSISTANT, transcript, last turns, input field, mic button). Opens listening at once when
  `voice=true`. SpeechRecognizer with explicit Google TTS ComponentName, partial results shown live.
  On submit: finish the activity (so tools act on the app underneath) and let AgentService's
  overlay show progress; if AgentService is off, keep the activity and show progress there.
  TextToSpeech for replies when `speakReplies`. Extras: `EXTRA_VOICE` "voice", `EXTRA_CONFIRM`
  "confirm", `EXTRA_ASK` "ask" (show, speak and listen for the pending question), `EXTRA_LIVE`
  "live_followup", `EXTRA_REQUEST` "request" (Home's suggestion chips: submit this text at once).
  Listening pauses a running run ("Paused: ..."); Stop or a new request cancels it; `isStop` text
  cancels only the run; an answer goes to `answerQuestion` and resumes the run. onCreate calls
  `VoiceInput.restoreMuteIfNeeded`. `Relay` is the Listener that feeds the status card and speech
  (`handoffPending`, `cancelHandoff` for Live conversation).
- `AssistService extends VoiceInteractionService`, `AssistSessionService` returns a session whose
  `onShow` calls `startAssistantActivity(new Intent(..., AssistantActivity).putExtra("voice", true))`
  then `hide()`. `AssistRecognitionService extends RecognitionService` proxies to the Google TTS
  recognizer so system-wide voice search keeps working while TV Home holds the assistant role.
- Settings: a new "Assistant" page in SettingsDialog: provider (Claude-compatible / OpenAI-
  compatible / OpenRouter / Kilo Code / OpenCode), base URL, API key (masked; not needed for Kilo
  Code and OpenCode free models), model picker (fetched list, "Free only" toggle for OpenRouter,
  Kilo Code and OpenCode, manual entry), Test connection, toggles from AgentPrefs, Permissions
  status (accessibility, mic, assistant role, local ADB) with fix buttons.

### VoiceInput, VoiceText, SarvamTts (voice)

```java
final class VoiceInput {
    interface Listener {            // main thread
        void onPreparing(); void onListening(); void onHearing(); void onLevel(float level);
        void onPartial(String text); void onEndOfSpeech(); void onFinal(String text);   // never empty
        void onError(int speechRecognizerError); void onErrorText(String message);
    }
    static final class Stats { String recognizer, language, noise; long micMs, speechMs, endMs, resultMs; float floor, threshold; }
    VoiceInput(Context c, Listener l);
    static void restoreMuteIfNeeded(Context c);      // unmute after a session died muted (AgentPrefs.voiceMuted)
    static String lastDetectedLanguage();            // Sarvam's "ta-IN" for 2 min, else ""
    String problem(); boolean available();
    void start(String language); void start(String language, long noSpeechMs);
    void startTest(String language, long ms);        // Settings > Test voice: fixed length, no chime
    void stop(); void cancel();
    Stats stats();
}
```

- Mutes STREAM_MUSIC only while media plays and the stream isn't muted already, after the chime
  (350 ms) or 100 ms without it; saves `voice_muted` first. `MIC_TIMEOUT_MS` 3 s with no audio
  fails with ERROR_AUDIO. Google: a quiet give-up restarts the segment so TV Home's own timer
  decides. Sarvam: pieces cut at quiet points (`VoiceText.cuts`, 25 s, 2 s slack) sent in parallel,
  `keyterms` for saaras:v4 (assistant name, favourites, Tamil channels, top apps; 50 max, cached
  10 min). Transcripts that `VoiceText.isNoise` are delivered as ERROR_NO_MATCH.

```java
final class VoiceText {             // plain Java: testable with javac on a computer
    static final float MIN_LEVEL = 0.15f;
    static String scriptLanguage(String text);       // "ta", "hi", ... for 2+ letters of an Indic script, else null
    static String speakable(String text);            // no markdown marks, links or emoji
    static List<String> sentences(String text, int firstMax, int max);   // pieces for the cloud voice
    static boolean isNoise(String text);             // "you", "Thank you.", "Thanks for watching", ...
    static float level(byte[] pcm, int offset, int length);   // ~-60 dBFS = 0, -15 dBFS = 1
    static int loudWindows(byte[] pcm, int from, int to, int window);
    static int[] cuts(byte[] pcm, int length, int maxBytes, int window, int slack);
    static final class Gate {        // 3 chunks measure the floor; +~9 dB, capped ~-40 dBFS
        boolean feed(float level, long now); boolean burst();   // 3 loud chunks within 500 ms
        int loudChunks(); float floor(); float threshold();
    }
}
final class SarvamTts {
    static final class Failure extends IOException { final int status; }
    static final class Clip { final File file; final boolean kept; void discard(); }
    /** WAV for a piece; phrases up to 100 chars cached in cache/voice-cache (64 files, LRU). Blocking. */
    static Clip clip(Context c, String key, String text, String language, String speaker, String model,
            float speed, float pitch) throws IOException, JSONException;
    static byte[] synthesize(String key, String text, String language, String speaker, String model,
            float speed, float pitch) throws IOException, JSONException;   // 5 s connect, 10 s read
    static String languageCode(String tag);          // Bulbul's 11 codes; English variants en-IN
}
```

### Skills (skills)

The assistant's TV knowledge. The system prompt carries `AgentLoop.PROMPT` (behaviour rules), then
`Skills.promptSection`: the core `res/raw/tv_skill.md` (household facts, safety) plus a one-line
index of every skill. Bodies reach the model only through the `load_skill` tool.

```java
final class Skills {
    static final String BUILT_IN = "built-in", USER = "user", LEARNED = "learned";
    static final int MAX_BODY = 5500;               // fits one tool result (AgentTools cuts at 6,000)
    static final int MAX_OWN = 40;                  // user + learned
    static final class Skill { final String name, description, source, body; }
    static String promptSection(Context c);         // core + "Skills: ..." index; cached
    static String index(Context c);                 // "- name [yours|learned]: description" lines
    static List<Skill> all(Context c);              // built-in, user, learned; cached
    static Skill find(Context c, String name);
    static String load(Context c, String name);     // load_skill's result; unknown name lists the index
    static String problem(Context c, String source, String name, String body); // null if savable
    static String save(Context c, String source, String name, String description, String body); // null or error
    static boolean delete(Context c, String name);  // user and learned only
    static boolean learningAllowed(Context c);      // SharedPreferences "skills", key learn, default true
    static void setLearningAllowed(Context c, boolean on);
}
```

- Built-in skills are `res/raw/skill_<name>.md`, read through a fixed name list with
  `getIdentifier`, so a missing file only drops that skill. User and learned skills are
  `files/skills/<name>.md`. Every file may start with front matter (`---`, `name:`, `description:`,
  `source:`, `---`). Names are `[a-z0-9_-]`, at most 40; built-in names can't be reused. All entry
  points are synchronized; the cache clears on every save or delete.
- Tools: `load_skill(name)`; `save_skill(name, description, body)`, offered only while learning is
  allowed, and `delete_skill(name)`; both always ask through `AgentTools.Confirm`, so text read off
  the screen can't plant a lasting instruction silently.
- From a computer: `AssistantConfigReceiver` extras `skill_name` + `skill_body` or `skill_body_b64`
  (+ `skill_description`), `skill_remove`, `--ez skill_list true`; result data lists every skill.
  `tools/assistant-config.sh skill add NAME FILE.md [DESCRIPTION] | skill rm NAME | skill ls`.
- Settings > Assistant > Personalise > Skills lists them under readable names ("Live TV"; view;
  delete user and learned) and holds the "Let the assistant save learned skills" switch.
- `AgentLoop.trim` keeps the newest `load_skill` result up to 6,000 characters, so a loaded skill
  survives the next step.

## Permissions the lead grants over adb

`RECORD_AUDIO`, `POST_NOTIFICATIONS`, `WRITE_SECURE_SETTINGS`, `READ_LOGS`, `PACKAGE_USAGE_STATS`
(appops `GET_USAGE_STATS`, also needed for Home's Continue row), `SYSTEM_ALERT_WINDOW` (appops),
`WRITE_SETTINGS` (appops), accessibility services, `cmd role add-role-holder
android.app.role.ASSISTANT dev.tvhome`, voice_interaction_service. RECEIVE_BOOT_COMPLETED and
USE_EXACT_ALARM (2.21, Scheduler) are granted at install.

On the emulator, for assistant tests:

```sh
adb shell settings put secure enabled_accessibility_services dev.tvhome/dev.tvhome.HomeKeyService:dev.tvhome/dev.tvhome.AgentService
adb shell settings put secure accessibility_enabled 1
adb shell appops set dev.tvhome GET_USAGE_STATS allow
```

The emulator's YouTube needs an update and won't open, so YouTube flows can only be tested on the TV.
