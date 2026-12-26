package dev.tvhome;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * The assistant's settings, kept in SharedPreferences "assistant" rather than Prefs: they hold
 * API keys, and Prefs is what a Settings backup exports. Each provider keeps its own base URL,
 * key and model, so switching provider and back loses nothing.
 */
final class AgentPrefs {

    static final String ANTHROPIC = "anthropic", OPENAI = "openai", OPENROUTER = "openrouter";

    private AgentPrefs() {
    }

    static String provider(Context c) {
        String id = prefs(c).getString("provider", OPENROUTER);
        return ANTHROPIC.equals(id) || OPENAI.equals(id) ? id : OPENROUTER;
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
            default: return "https://openrouter.ai/api/v1";
        }
    }

    static String apiKey(Context c, String provider) {
        return prefs(c).getString(provider + "_api_key", "");
    }

    static void setApiKey(Context c, String provider, String key) {
        prefs(c).edit().putString(provider + "_api_key", key == null ? "" : key.trim()).apply();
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
            default: return "openrouter/auto";
        }
    }

    /** OpenRouter's model list shows only models that cost nothing. */
    static boolean freeOnly(Context c) {
        return prefs(c).getBoolean("free_only", true);
    }

    static void setFreeOnly(Context c, boolean on) {
        putBoolean(c, "free_only", on);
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

    /** Ask on the TV before a shell command that could delete or change something. */
    static boolean confirmRisky(Context c) {
        return prefs(c).getBoolean("confirm_risky", true);
    }

    static void setConfirmRisky(Context c, boolean on) {
        putBoolean(c, "confirm_risky", on);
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

    /** A key is set, or the base URL points at a custom server, which may need none (Ollama, LM Studio). */
    static boolean configured(Context c) {
        String provider = provider(c);
        return !apiKey(c, provider).trim().isEmpty() || !baseUrl(c, provider).equals(defaultBaseUrl(provider));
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
