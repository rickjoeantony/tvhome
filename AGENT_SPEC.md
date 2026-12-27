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
| `AgentService.java`, `AgentOverlay.java`, `AgentTools.java`, `res/xml/agent_service.xml`, `res/values/agent_strings.xml` | control |
| `AgentLoop.java`, `AgentPrefs.java`, `AssistantActivity.java`, `AssistService.java`, `AssistSessionService.java`, `AssistRecognitionService.java`, `res/xml/assist_service.xml`, `res/values/assist_strings.xml`, later the Assistant pages in `SettingsDialog.java` | assistant |
| `~/tv-debloat/skills/airtel-tv-control/SKILL.md`, `res/raw/tv_skill.md` | skill |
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
    static String apiKey(Context c, String provider);
    static void setApiKey(Context c, String provider, String key);
    static String model(Context c, String provider);
    static void setModel(Context c, String provider, String model);
    static boolean freeOnly(Context c);             // OpenRouter model list filter, default true
    static void setFreeOnly(Context c, boolean on);
    static int primaryKey(Context c);               // 0 = default voice assistant key
    static int secondaryKey(Context c);             // 0 = none
    static boolean isAssistantKey(Context c, int keyCode);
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
    static String sarvamSpeaker(Context c, String language);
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
        static Message user(String text);
        static Message assistant(String text, List<ToolCall> calls);
        static Message toolResult(String toolCallId, String toolName, String text);
    }
    static final class Tool { final String name, description; final JSONObject schema; Tool(...); }
    static final class Reply { final String text; final List<ToolCall> toolCalls; final String stopReason; }
    static final class LlmException extends Exception { final int status; }

    /** Blocking; call off the main thread. */
    static Reply chat(Config config, String system, List<Message> messages, List<Tool> tools)
            throws LlmException;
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

### LocalAdb (adb)

ADB wire protocol client to the box's own adbd at `127.0.0.1:5555` (legacy TCP, no TLS).
RSA 2048 key generated once and kept in `context.getFilesDir()` (`adbkey`, `adbkey.pub`).

```java
final class LocalAdb {
    static final class Result { final String output; final int exitCode; /* -1 unknown */ }
    /** Blocking. Opens "shell:" + command, appends "; echo __rc=$?" to get the exit code. */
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
flagRequestFilterKeyEvents, typeWindowStateChanged|typeWindowContentChanged events.

```java
final class AgentService extends AccessibilityService {   // (cannot be final if manifest needs; ok)
    static AgentService instance();          // null when not enabled
    String foreground();                     // "package/activity" from last window state event
    String dumpUi(int maxNodes);             // compact numbered tree of the active window
    boolean click(int nodeId); boolean focus(int nodeId);
    boolean setText(int nodeId, String text); boolean scroll(int nodeId, boolean forward);
    int findText(String text);               // node id or -1, case-insensitive contains
    boolean global(String action);           // back home recents notifications dpad_up ... dpad_center
    void screenshot(java.util.function.Consumer<android.graphics.Bitmap> done); // API 30 takeScreenshot
    AgentOverlay overlay();                  // TYPE_ACCESSIBILITY_OVERLAY status card
}
final class AgentOverlay {                   // non-focusable, non-touchable card bottom-right
    void show(String kicker, String text);   // e.g. ("Assistant", "Pressing DOWN")
    void reply(String text, long holdMs);    // final answer, fades after holdMs
    void hide();
}
final class AgentTools {
    AgentTools(Context c);                   // application context
    List<LlmClient.Tool> tools();            // JSON-schema tool list
    /** Runs on the agent thread (not main). Returns text for the model; may attach a screenshot. */
    LlmClient.Message run(LlmClient.ToolCall call);
    interface Confirm { boolean ask(String question); }  // blocking yes/no shown on TV
    void setConfirm(Confirm c);
}
```

The key filter in AgentService: KEYCODE_SEARCH (IR remote voice key) opens AssistantActivity
with `voice=true`, consumed. Everything else passes through.

Tools (names fixed): `get_screen`, `press_key`, `click`, `click_text`, `type_text`, `scroll`,
`launch_app`, `list_apps`, `open_url`, `search_in_app`, `tune_channel`, `list_channels`,
`open_guide`, `set_volume`, `media_control`, `open_settings`, `adb_shell`, `wait`, `set_theme`.
Key presses: LocalAdb `input keyevent` when available, else AgentService global actions
(API 33 GLOBAL_ACTION_DPAD_*), AudioManager for volume, `AudioManager.dispatchMediaKeyEvent`
for media keys.

### AgentLoop, AssistantActivity, VoiceInteraction (assistant)

```java
final class AgentLoop {
    interface Listener {            // all called on the main thread
        void onStatus(String text);                 // "Thinking", "Pressing DOWN"
        void onStep(String toolName, String args, String result);
        void onReply(String text);                  // final answer
        void onError(String message);
    }
    static AgentLoop get(Context c);                // process singleton, keeps history 3 minutes
    void run(String request, Listener l);           // background thread, cancels a running one
    void cancel();
    void reset();
}
```

- `AssistantActivity`: translucent full-screen activity, bottom panel in Theme colours
  (kicker ASSISTANT, transcript, last turns, input field, mic button). Opens listening at once when
  `voice=true`. SpeechRecognizer with explicit Google TTS ComponentName, partial results shown live.
  On submit: finish the activity (so tools act on the app underneath) and let AgentService's
  overlay show progress; if AgentService is off, keep the activity and show progress there.
  TextToSpeech for replies when `speakReplies`.
- `AssistService extends VoiceInteractionService`, `AssistSessionService` returns a session whose
  `onShow` calls `startAssistantActivity(new Intent(..., AssistantActivity).putExtra("voice", true))`
  then `hide()`. `AssistRecognitionService extends RecognitionService` proxies to the Google TTS
  recognizer so system-wide voice search keeps working while TV Home holds the assistant role.
- Settings: a new "Assistant" page in SettingsDialog: provider (Claude-compatible / OpenAI-
  compatible / OpenRouter / Kilo Code / OpenCode), base URL, API key (masked; not needed for Kilo
  Code and OpenCode free models), model picker (fetched list, "Free only" toggle for OpenRouter,
  Kilo Code and OpenCode, manual entry), Test connection, toggles from AgentPrefs, Permissions
  status (accessibility, mic, assistant role, local ADB) with fix buttons.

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
- Settings > Assistant > Personalise > Skills lists them (view; delete user and learned) and holds
  the "Let the assistant save learned skills" switch.

## Permissions the lead grants over adb

`RECORD_AUDIO`, `POST_NOTIFICATIONS`, `WRITE_SECURE_SETTINGS`, `READ_LOGS`, `PACKAGE_USAGE_STATS`
(appops), `SYSTEM_ALERT_WINDOW` (appops), `WRITE_SETTINGS` (appops), accessibility services,
`cmd role add-role-holder android.app.role.ASSISTANT dev.tvhome`, voice_interaction_service.
