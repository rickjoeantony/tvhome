package dev.tvhome;

import android.content.Context;
import android.content.SharedPreferences;
import android.view.KeyEvent;

/**
 * The assistant's settings, kept in SharedPreferences "assistant" rather than Prefs: they hold
 * API keys, and Prefs is what a Settings backup exports. Each provider keeps its own base URL,
 * key and model, so switching provider and back loses nothing. The assistant's name, voice and
 * look are kept here too, beside the keys, since Home draws nothing from them.
 */
final class AgentPrefs {

    static final String ANTHROPIC = "anthropic", OPENAI = "openai", OPENROUTER = "openrouter",
            KILO = "kilo", OPENCODE = "opencode";

    private AgentPrefs() {
    }

    static boolean known(String id) {
        return ANTHROPIC.equals(id) || OPENAI.equals(id) || OPENROUTER.equals(id)
                || KILO.equals(id) || OPENCODE.equals(id);
    }

    static String provider(Context c) {
        String id = prefs(c).getString("provider", OPENROUTER);
        return known(id) ? id : OPENROUTER;
    }

    static void setProvider(Context c, String id) {
        prefs(c).edit().putString("provider", id).apply();
    }

    /** The saved base URL, or the provider's public endpoint when none is set. */
    static String baseUrl(Context c, String provider) {
        String url = prefs(c).getString(provider + "_base_url", "").trim();
        return url.isEmpty() ? defaultBaseUrl(provider) : url;
    }

    static void setBaseUrl(Context c, String provider, String url) {
        prefs(c).edit().putString(provider + "_base_url", url == null ? "" : url.trim()).apply();
    }

    static String defaultBaseUrl(String provider) {
        switch (provider) {
            case ANTHROPIC: return "https://api.anthropic.com";
            case OPENAI: return "https://api.openai.com/v1";
            case KILO: return "https://ai-gateway.kilo.ai/api/v1";
            case OPENCODE: return "https://opencode.ai/inference/openai/v1";
            default: return "https://openrouter.ai/api/v1";
        }
    }

    /**
     * The provider's key, but only while the base URL still points at the server it was saved
     * for: a changed URL (from Settings, the config receiver or the assistant's own shell) must not
     * carry the key to another host. Changing the URL back makes it usable again.
     */
    static String apiKey(Context c, String provider) {
        SharedPreferences prefs = prefs(c);
        String key = prefs.getString(provider + "_api_key", "");
        if (key.isEmpty()) {
            return key;
        }
        String origin = origin(baseUrl(c, provider));
        String bound = prefs.getString(provider + "_key_origin", null);
        if (bound == null) {
            // Saved before keys were bound: bind it to the server in use now.
            prefs.edit().putString(provider + "_key_origin", origin).apply();
            return key;
        }
        return bound.equals(origin) ? key : "";
    }

    static void setApiKey(Context c, String provider, String key) {
        prefs(c).edit().putString(provider + "_api_key", key == null ? "" : key.trim())
                .putString(provider + "_key_origin", origin(baseUrl(c, provider))).apply();
    }

    /** "https://api.anthropic.com:443" style scheme, host and port of url, lower case. */
    static String origin(String url) {
        String text = url == null ? "" : url.trim();
        try {
            java.net.URI uri = new java.net.URI(text);
            if (uri.getHost() != null) {
                String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(java.util.Locale.ROOT);
                int port = uri.getPort() >= 0 ? uri.getPort() : "http".equals(scheme) ? 80 : 443;
                return scheme + "://" + uri.getHost().toLowerCase(java.util.Locale.ROOT) + ":" + port;
            }
        } catch (java.net.URISyntaxException e) {
            // compared as typed below
        }
        return text.toLowerCase(java.util.Locale.ROOT);
    }

    static String model(Context c, String provider) {
        String model = prefs(c).getString(provider + "_model", "").trim();
        return model.isEmpty() ? defaultModel(provider) : model;
    }

    static void setModel(Context c, String provider, String model) {
        prefs(c).edit().putString(provider + "_model", model == null ? "" : model.trim()).apply();
    }

    static String defaultModel(String provider) {
        switch (provider) {
            case ANTHROPIC: return "claude-sonnet-5-5";
            case OPENAI: return "gpt-4o-mini";
            case KILO: return "kilo-auto/free";
            case OPENCODE: return "big-pickle";
            default: return "openrouter/auto";
        }
    }

    /** OpenRouter's, Kilo Code's and OpenCode's model lists show only models that cost nothing. */
    static boolean freeOnly(Context c) {
        return prefs(c).getBoolean("free_only", true);
    }

    static void setFreeOnly(Context c, boolean on) {
        putBoolean(c, "free_only", on);
    }

    /** Primary assistant key; 0 keeps the built-in voice assistant key. */
    static int primaryKey(Context c) {
        return prefs(c).getInt("assist_primary_key", 0);
    }

    static void setPrimaryKey(Context c, int keyCode) {
        prefs(c).edit().putInt("assist_primary_key", keyCode).apply();
    }

    /** Extra assistant key; 0 means none. */
    static int secondaryKey(Context c) {
        return prefs(c).getInt("assist_secondary_key", 0);
    }

    static void setSecondaryKey(Context c, int keyCode) {
        prefs(c).edit().putInt("assist_secondary_key", keyCode).apply();
    }

    /** The voice assistant keys built into the remotes: BT ASSIST and the IR aliases. */
    static boolean isVoiceKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_SEARCH || keyCode == KeyEvent.KEYCODE_ASSIST
                || keyCode == KeyEvent.KEYCODE_VOICE_ASSIST || keyCode == KeyEvent.KEYCODE_BUTTON_14;
    }

    /** True when this hardware key opens the assistant under the current key bindings. */
    static boolean isAssistantKey(Context c, int keyCode) {
        int primary = primaryKey(c);
        if (primary != 0 ? keyCode == primary : isVoiceKey(keyCode)) {
            return true;
        }
        int secondary = secondaryKey(c);
        return secondary != 0 && keyCode == secondary;
    }

    // --- Speech recognizer -----------------------------------------------------------------------

    static final String RECOGNIZER_GOOGLE = "google", RECOGNIZER_GROQ = "groq",
            RECOGNIZER_DEEPGRAM = "deepgram", RECOGNIZER_GEMINI = "gemini",
            RECOGNIZER_SARVAM = "sarvam";

    /** google (built in), groq (Whisper), deepgram (Nova-3), gemini or sarvam (Saaras). */
    static String recognizer(Context c) {
        return oneOf(prefs(c).getString("speech_recognizer", RECOGNIZER_GOOGLE),
                RECOGNIZER_GOOGLE, RECOGNIZER_GROQ, RECOGNIZER_DEEPGRAM, RECOGNIZER_GEMINI,
                RECOGNIZER_SARVAM);
    }

    static void setRecognizer(Context c, String recognizer) {
        prefs(c).edit().putString("speech_recognizer", recognizer).apply();
    }

    static String recognizerName(String recognizer) {
        return RECOGNIZER_GROQ.equals(recognizer) ? "Groq"
                : RECOGNIZER_DEEPGRAM.equals(recognizer) ? "Deepgram"
                : RECOGNIZER_GEMINI.equals(recognizer) ? "Gemini"
                : RECOGNIZER_SARVAM.equals(recognizer) ? "Sarvam" : "Google";
    }

    /**
     * API key for a cloud speech recognizer, kept per provider and never backed up. Gemini speech
     * falls back to the assistant's Gemini key when it is the OpenAI-compatible provider. Sarvam
     * uses one key for speech input and cloud voice output.
     */
    static String speechApiKey(Context c, String recognizer) {
        if (RECOGNIZER_SARVAM.equals(recognizer)) {
            return sarvamApiKey(c);
        }
        String key = prefs(c).getString("speech_" + recognizer + "_key", "").trim();
        if (key.isEmpty() && RECOGNIZER_GEMINI.equals(recognizer)
                && baseUrl(c, OPENAI).contains("generativelanguage.googleapis.com")) {
            key = apiKey(c, OPENAI).trim();
        }
        return key;
    }

    static void setSpeechApiKey(Context c, String recognizer, String key) {
        if (RECOGNIZER_SARVAM.equals(recognizer)) {
            setSarvamApiKey(c, key);
            return;
        }
        prefs(c).edit().putString("speech_" + recognizer + "_key", key == null ? "" : key.trim()).apply();
    }

    /** Speech model for a cloud recognizer, e.g. whisper-large-v3-turbo or gemini-3.5-transcribe. */
    static String speechModel(Context c, String recognizer) {
        String saved = prefs(c).getString("speech_" + recognizer + "_model", "").trim();
        if (!saved.isEmpty()) {
            return saved;
        }
        if (RECOGNIZER_GROQ.equals(recognizer)) {
            return "whisper-large-v3-turbo";
        }
        if (RECOGNIZER_GEMINI.equals(recognizer)) {
            return "gemini-3.5-transcribe";
        }
        if (RECOGNIZER_SARVAM.equals(recognizer)) {
            return "saaras:v4";
        }
        return RECOGNIZER_DEEPGRAM.equals(recognizer) ? "nova-3" : "";
    }

    static void setSpeechModel(Context c, String recognizer, String model) {
        prefs(c).edit().putString("speech_" + recognizer + "_model", model == null ? "" : model.trim())
                .apply();
    }

    /** Shared Sarvam API key for Saaras speech input and Bulbul cloud voice output. */
    static String sarvamApiKey(Context c) {
        return prefs(c).getString("sarvam_api_key", "").trim();
    }

    static void setSarvamApiKey(Context c, String key) {
        prefs(c).edit().putString("sarvam_api_key", key == null ? "" : key.trim()).apply();
    }

    static final String VOICE_SYSTEM = "system", VOICE_SARVAM = "sarvam";

    /** Reply voice engine: the TV's TextToSpeech or a cloud voice. */
    static String ttsProvider(Context c) {
        return oneOf(prefs(c).getString("tts_provider", VOICE_SYSTEM), VOICE_SYSTEM, VOICE_SARVAM);
    }

    static void setTtsProvider(Context c, String provider) {
        prefs(c).edit().putString("tts_provider", provider).apply();
    }

    /** Preferred TTS voice name, or "" for the engine's default for the reply language. */
    static String ttsVoice(Context c) {
        return prefs(c).getString("tts_voice", "").trim();
    }

    static void setTtsVoice(Context c, String name) {
        prefs(c).edit().putString("tts_voice", name == null ? "" : name.trim()).apply();
    }

    /** Sarvam Bulbul speaker id, or "" to pick one automatically for the reply language. */
    static String ttsSarvamVoice(Context c) {
        return prefs(c).getString("tts_sarvam_voice", "").trim();
    }

    static void setTtsSarvamVoice(Context c, String name) {
        prefs(c).edit().putString("tts_sarvam_voice", name == null ? "" : name.trim()).apply();
    }

    /**
     * The Sarvam speaker for a reply language: the chosen voice when it speaks that language
     * (ids are name_language_style), else the automatic one for the language.
     */
    static String sarvamSpeaker(Context c, String language) {
        String lang = language == null ? "" : language;
        String chosen = ttsSarvamVoice(c);
        String[] parts = chosen.split("_");
        String voiceLang = parts.length >= 3 ? parts[1] : "";
        if (voiceLang.equals(lang.isEmpty() ? "en" : lang)
                || voiceLang.equals("enhi") && (lang.isEmpty() || lang.equals("en") || lang.equals("hi"))) {
            return chosen;
        }
        switch (lang) {
            case "ta": return "meenakshi_ta_narration";
            case "hi": return "kavya_hi_conversational";
            case "te": return "kavitha_te_conversation";
            case "ml": return "anagha_ml_companion";
            case "kn": return "chaitra_kn_conversation";
            case "bn": return "roopa_bn_conversational";
            case "gu": return "pooja_gu_customer";
            case "mr": return "neha_mr_narration";
            case "pa": return "harpreet_pa_narration";
            case "or": return "snigdha_or_customer";
            default: return "simran_en_conversation";
        }
    }

    /**
     * Set while listening has the TV muted, so the mute can be undone after the process dies with
     * the microphone open. Written with commit(): it must be on disk before the mute happens.
     */
    static boolean voiceMuted(Context c) {
        return prefs(c).getBoolean("voice_muted", false);
    }

    static void setVoiceMuted(Context c, boolean on) {
        prefs(c).edit().putBoolean("voice_muted", on).commit();
    }

    /** Always-on circular assistant bubble in the Status card corner while idle. */
    static boolean assistantBubble(Context c) {
        return prefs(c).getBoolean("assistant_bubble", false);
    }

    static void setAssistantBubble(Context c, boolean on) {
        putBoolean(c, "assistant_bubble", on);
    }

    /** Claude-compatible proxies that want Authorization: Bearer instead of x-api-key. */
    static boolean anthropicBearer(Context c) {
        return prefs(c).getBoolean("anthropic_bearer", false);
    }

    static void setAnthropicBearer(Context c, boolean on) {
        putBoolean(c, "anthropic_bearer", on);
    }

    static boolean speakReplies(Context c) {
        return prefs(c).getBoolean("speak_replies", true);
    }

    static void setSpeakReplies(Context c, boolean on) {
        putBoolean(c, "speak_replies", on);
    }

    /** Say short progress phrases ("Sure, let me do it") while a model run works. */
    static boolean speakProgress(Context c) {
        return prefs(c).getBoolean("speak_progress", true);
    }

    static void setSpeakProgress(Context c, boolean on) {
        putBoolean(c, "speak_progress", on);
    }

    /** After each reply, listen again for a follow-up until BACK or 25 s of quiet. */
    static boolean liveConversation(Context c) {
        return prefs(c).getBoolean("live_conversation", false);
    }

    static void setLiveConversation(Context c, boolean on) {
        putBoolean(c, "live_conversation", on);
    }

    /** Concise, dry-witted replies that call the user sir, like Tony Stark's assistant. */
    static boolean jarvisStyle(Context c) {
        return prefs(c).getBoolean("jarvis_style", false);
    }

    static void setJarvisStyle(Context c, boolean on) {
        putBoolean(c, "jarvis_style", on);
    }

    /** Ask on the TV before a shell command that could delete or change something. */
    static boolean confirmRisky(Context c) {
        return prefs(c).getBoolean("confirm_risky", true);
    }

    static void setConfirmRisky(Context c, boolean on) {
        putBoolean(c, "confirm_risky", on);
    }

    /**
     * The user lifts the assistant's own limits: commands that change TV Home itself ask instead of
     * being refused, and the prompt stops telling the model to refuse device requests. Off by
     * default, and not in the settings backup, so an imported file can't turn it on.
     */
    static boolean unrestricted(Context c) {
        return prefs(c).getBoolean("unrestricted", false);
    }

    static void setUnrestricted(Context c, boolean on) {
        putBoolean(c, "unrestricted", on);
    }

    static boolean allowShell(Context c) {
        return prefs(c).getBoolean("allow_shell", true);
    }

    static void setAllowShell(Context c, boolean on) {
        putBoolean(c, "allow_shell", on);
    }

    /** Off by default: a screenshot can show whatever is on the TV to the model's provider. */
    static boolean sendScreenshots(Context c) {
        return prefs(c).getBoolean("send_screenshots", false);
    }

    static void setSendScreenshots(Context c, boolean on) {
        putBoolean(c, "send_screenshots", on);
    }

    /** Model calls per request before the agent gives up, 1 to 100. */
    static int maxSteps(Context c) {
        return Math.max(1, Math.min(100, prefs(c).getInt("max_steps", 25)));
    }

    static void setMaxSteps(Context c, int steps) {
        prefs(c).edit().putInt("max_steps", steps).apply();
    }

    // --- Personalise -----------------------------------------------------------------------------

    static final String DEFAULT_NAME = "Assistant";
    /** BCP-47 tags for voice input and replies; "" follows the TV's language. */
    static final String[] SPEECH_LANGUAGES = {"", "en-IN", "en-US", "en-GB", "ta-IN", "hi-IN", "te-IN",
            "ml-IN", "kn-IN"};
    static final String[] SPEECH_LANGUAGE_NAMES = {"TV language", "English (India)", "English (US)",
            "English (UK)", "Tamil", "Hindi", "Telugu", "Malayalam", "Kannada"};
    static final String BOTTOM = "bottom", TOP = "top", SIDE = "side";
    static final String FOLLOW = "follow", SOLID = "solid", TRANSLUCENT = "translucent";
    static final String BOTTOM_RIGHT = "bottom_right", BOTTOM_LEFT = "bottom_left", TOP_RIGHT = "top_right",
            TOP_LEFT = "top_left";

    /** What the assistant calls itself on the panel, the status card and to the model. */
    static String assistantName(Context c) {
        String name = prefs(c).getString("assistant_name", "").trim();
        return name.isEmpty() ? DEFAULT_NAME : name;
    }

    /** Kept short: it heads the panel and the status card. */
    static void setAssistantName(Context c, String name) {
        String value = name == null ? "" : name.trim();
        prefs(c).edit().putString("assistant_name", value.length() > 24 ? value.substring(0, 24) : value).apply();
    }

    /** The user's own words for the system prompt, "" for none. */
    static String customInstructions(Context c) {
        return prefs(c).getString("custom_instructions", "").trim();
    }

    /** Sent with every request, so capped at 2000 characters. */
    static void setCustomInstructions(Context c, String text) {
        String value = text == null ? "" : text.trim();
        prefs(c).edit().putString("custom_instructions", value.length() > 2000 ? value.substring(0, 2000) : value)
                .apply();
    }

    /** A BCP-47 tag from SPEECH_LANGUAGES, or "" for the TV's language. */
    static String speechLanguage(Context c) {
        return oneOf(prefs(c).getString("speech_language", ""), SPEECH_LANGUAGES);
    }

    static void setSpeechLanguage(Context c, String tag) {
        prefs(c).edit().putString("speech_language", tag).apply();
    }

    /** TextToSpeech rate for replies, 0.8 to 1.4; 1 is the engine's normal speed. */
    static float voiceSpeed(Context c) {
        return Math.max(0.5f, Math.min(2f, prefs(c).getFloat("voice_speed", 1f)));
    }

    static void setVoiceSpeed(Context c, float speed) {
        prefs(c).edit().putFloat("voice_speed", speed).apply();
    }

    /** TextToSpeech pitch for replies, 0.8 to 1.2. */
    static float voicePitch(Context c) {
        return Math.max(0.5f, Math.min(2f, prefs(c).getFloat("voice_pitch", 1f)));
    }

    static void setVoicePitch(Context c, float pitch) {
        prefs(c).edit().putFloat("voice_pitch", pitch).apply();
    }

    /** BOTTOM, TOP or SIDE (a tall panel on the right). */
    static String panelPosition(Context c) {
        return oneOf(prefs(c).getString("panel_position", BOTTOM), BOTTOM, TOP, SIDE);
    }

    static void setPanelPosition(Context c, String position) {
        prefs(c).edit().putString("panel_position", position).apply();
    }

    /** FOLLOW (TV Home's Translucent panels setting), SOLID or TRANSLUCENT. */
    static String panelStyle(Context c) {
        return oneOf(prefs(c).getString("panel_style", FOLLOW), FOLLOW, SOLID, TRANSLUCENT);
    }

    static void setPanelStyle(Context c, String style) {
        prefs(c).edit().putString("panel_style", style).apply();
    }

    /** Multiplies every text size on the panel and the status card: 1, 1.15 or 1.3. */
    static float textScale(Context c) {
        return Math.max(1f, Math.min(1.5f, prefs(c).getFloat("text_scale", 1f)));
    }

    static void setTextScale(Context c, float scale) {
        prefs(c).edit().putFloat("text_scale", scale).apply();
    }

    /** The assistant's own accent as picked (before contrast adjustment), 0 for the theme's. */
    static int accent(Context c) {
        return prefs(c).getInt("accent", 0);
    }

    static void setAccent(Context c, int colour) {
        prefs(c).edit().putInt("accent", colour).apply();
    }

    /** Where the status card sits while the assistant works on another app: BOTTOM_RIGHT etc. */
    static String overlayCorner(Context c) {
        return oneOf(prefs(c).getString("overlay_corner", BOTTOM_RIGHT), BOTTOM_RIGHT, BOTTOM_LEFT, TOP_RIGHT,
                TOP_LEFT);
    }

    static void setOverlayCorner(Context c, String corner) {
        prefs(c).edit().putString("overlay_corner", corner).apply();
    }

    /** How long the status card keeps a reply on screen, in seconds; 0 keeps it until the next request. */
    static int replyHoldSeconds(Context c) {
        return Math.max(0, Math.min(120, prefs(c).getInt("reply_hold", 8)));
    }

    static void setReplyHoldSeconds(Context c, int seconds) {
        prefs(c).edit().putInt("reply_hold", seconds).apply();
    }

    /**
     * How long a reply stays on screen: the chosen hold, extended for long text at a slow reading
     * pace (about 12 characters a second), capped at 3 minutes. 0 means keep it until the next request.
     */
    static long replyHoldMs(Context c, String text) {
        int seconds = replyHoldSeconds(c);
        if (seconds <= 0) {
            return 0;
        }
        long base = seconds * 1000L;
        long read = (text == null ? 0 : text.length()) * 1000L / 12 + 2000L;
        return Math.min(180000L, Math.max(base, read));
    }

    /** The status card lists each step; off, it only says it's working. */
    static boolean overlaySteps(Context c) {
        return prefs(c).getBoolean("overlay_steps", true);
    }

    static void setOverlaySteps(Context c, boolean on) {
        putBoolean(c, "overlay_steps", on);
    }

    /** The voice button opens the panel already listening; off, it opens on Speak. */
    static boolean listenOnOpen(Context c) {
        return prefs(c).getBoolean("listen_on_open", true);
    }

    static void setListenOnOpen(Context c, boolean on) {
        putBoolean(c, "listen_on_open", on);
    }

    /** A soft tone the moment the microphone is ready. */
    static boolean listenChime(Context c) {
        return prefs(c).getBoolean("listen_chime", true);
    }

    static void setListenChime(Context c, boolean on) {
        putBoolean(c, "listen_chime", on);
    }

    /** Simple requests ("channel 755", "volume up", "open YouTube") run at once, without the AI. */
    static boolean instantCommands(Context c) {
        return prefs(c).getBoolean("instant_commands", true);
    }

    static void setInstantCommands(Context c, boolean on) {
        putBoolean(c, "instant_commands", on);
    }

    /** The panel shows the last few requests and replies above the new one. */
    static boolean showEarlierTurns(Context c) {
        return prefs(c).getBoolean("show_earlier_turns", true);
    }

    static void setShowEarlierTurns(Context c, boolean on) {
        putBoolean(c, "show_earlier_turns", on);
    }

    /**
     * TV Home's theme with the assistant's accent and panel style. A picked accent goes through
     * Theme.accentFor, as Home's does, so it also rings focus and stays visible on light themes.
     */
    static Theme theme(Context c) {
        Theme home = Theme.current(c);
        int picked = accent(c);
        boolean translucent = translucent(c);
        if (picked == 0 && translucent == Prefs.translucentPanels(c)) {
            return home;
        }
        int ring = picked == 0 ? home.focusRing : home.accentFor(picked);
        int surface = translucent ? (home.surface & 0xFFFFFF) | 0xCC000000 : home.surface | 0xFF000000;
        return new Theme(home.id, home.name, home.backgroundTop, home.backgroundBottom, surface,
                picked == 0 ? home.accent : ring, home.text, home.textSecondary, home.live,
                home.cornerRadiusDp, ring);
    }

    /** The panel and status card fill: 80% opaque when translucent, as TV Home's panels are. */
    static int panelColour(Context c, Theme theme) {
        return translucent(c) ? (theme.panel & 0xFFFFFF) | 0xCC000000 : theme.panel | 0xFF000000;
    }

    /** live moved towards text until it reads at 4.5:1 on fill, for error lines. */
    static int errorText(Theme theme, int fill) {
        int colour = theme.live;
        for (float amount = 0.1f; Theme.contrast(colour, fill) < 4.5 && amount <= 1f; amount += 0.1f) {
            colour = Theme.blend(theme.live, theme.text, amount);
        }
        return colour;
    }

    private static boolean translucent(Context c) {
        String style = panelStyle(c);
        return TRANSLUCENT.equals(style) || FOLLOW.equals(style) && Prefs.translucentPanels(c);
    }

    private static String oneOf(String value, String... options) {
        for (String option : options) {
            if (option.equals(value)) {
                return value;
            }
        }
        return options[0];
    }

    /**
     * A key is set, the base URL points at a custom server, which may need none (Ollama, LM Studio),
     * or the provider is Kilo Code or OpenCode, whose free models answer without a key.
     */
    static boolean configured(Context c) {
        String provider = provider(c);
        return KILO.equals(provider) || OPENCODE.equals(provider)
                || !apiKey(c, provider).trim().isEmpty()
                || !baseUrl(c, provider).equals(defaultBaseUrl(provider));
    }

    /** The current provider's endpoint, key and model. */
    static LlmClient.Config config(Context c) {
        String provider = provider(c);
        return new LlmClient.Config(provider, baseUrl(c, provider), apiKey(c, provider),
                model(c, provider), ANTHROPIC.equals(provider) && anthropicBearer(c));
    }

    private static void putBoolean(Context c, String key, boolean value) {
        prefs(c).edit().putBoolean(key, value).apply();
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("assistant", Context.MODE_PRIVATE);
    }
}
