package dev.tvhome;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Base64;

import java.nio.charset.StandardCharsets;

/**
 * Sets up the assistant's AI provider from a computer, so a long API key needn't be typed with the
 * remote. Only callers holding DUMP (adb shell) can reach it; tools/assistant-setup.sh sends:
 *
 *   am broadcast -n dev.tvhome/.AssistantConfigReceiver --es provider anthropic
 *       --es base_url https://... --es api_key ... --es model ... --ez bearer true
 *
 * Every extra is optional; provider defaults to the current one. --es request "..." also runs a
 * request, as if spoken (handy for testing from a computer).
 */
public final class AssistantConfigReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent.hasExtra("skill_name") || intent.hasExtra("skill_remove") || intent.hasExtra("skill_list")) {
            setResultData(skills(context, intent));
            return;
        }
        String provider = intent.getStringExtra("provider");
        if (provider == null) {
            provider = AgentPrefs.provider(context);
        } else if (!AgentPrefs.known(provider)) {
            setResultData("unknown provider " + provider);
            return;
        }
        for (String extra : new String[]{"primary_key", "secondary_key"}) {
            // OK, BACK or the D-pad as the assistant key would leave nothing on the box selectable.
            int key = intent.getIntExtra(extra, 0);
            if (key != 0 && !AgentService.bindableKey(key)) {
                setResultData(extra + " " + key + " is a navigation or reserved key; nothing changed");
                return;
            }
        }
        AgentPrefs.setProvider(context, provider);
        if (intent.hasExtra("base_url")) {
            AgentPrefs.setBaseUrl(context, provider, intent.getStringExtra("base_url"));
        }
        if (intent.hasExtra("api_key")) {
            AgentPrefs.setApiKey(context, provider, intent.getStringExtra("api_key"));
        }
        if (intent.hasExtra("model")) {
            AgentPrefs.setModel(context, provider, intent.getStringExtra("model"));
        }
        if (intent.hasExtra("bearer")) {
            AgentPrefs.setAnthropicBearer(context, intent.getBooleanExtra("bearer", false));
        }
        if (intent.hasExtra("free_only")) {
            AgentPrefs.setFreeOnly(context, intent.getBooleanExtra("free_only", true));
        }
        if (intent.hasExtra("primary_key")) {
            AgentPrefs.setPrimaryKey(context, intent.getIntExtra("primary_key", 0));
        }
        if (intent.hasExtra("secondary_key")) {
            AgentPrefs.setSecondaryKey(context, intent.getIntExtra("secondary_key", 0));
        }
        if (intent.hasExtra("recognizer")) {
            String recognizer = intent.getStringExtra("recognizer");
            if (AgentPrefs.RECOGNIZER_GOOGLE.equals(recognizer) || AgentPrefs.RECOGNIZER_GROQ.equals(recognizer)
                    || AgentPrefs.RECOGNIZER_DEEPGRAM.equals(recognizer)
                    || AgentPrefs.RECOGNIZER_GEMINI.equals(recognizer)
                    || AgentPrefs.RECOGNIZER_SARVAM.equals(recognizer)) {
                AgentPrefs.setRecognizer(context, recognizer);
            }
        }
        if (intent.hasExtra("speech_key")) {
            AgentPrefs.setSpeechApiKey(context, AgentPrefs.recognizer(context),
                    intent.getStringExtra("speech_key"));
        }
        if (intent.hasExtra("speech_model")) {
            AgentPrefs.setSpeechModel(context, AgentPrefs.recognizer(context),
                    intent.getStringExtra("speech_model"));
        }
        if (intent.hasExtra("bubble")) {
            AgentPrefs.setAssistantBubble(context, intent.getBooleanExtra("bubble", false));
            AgentService.refreshBubble();
        }
        if (intent.hasExtra("live")) {
            AgentPrefs.setLiveConversation(context, intent.getBooleanExtra("live", false));
        }
        if (intent.hasExtra("jarvis")) {
            AgentPrefs.setJarvisStyle(context, intent.getBooleanExtra("jarvis", false));
        }
        if (intent.hasExtra("tts_provider")) {
            String voice = intent.getStringExtra("tts_provider");
            if (AgentPrefs.VOICE_SYSTEM.equals(voice) || AgentPrefs.VOICE_SARVAM.equals(voice)) {
                AgentPrefs.setTtsProvider(context, voice);
            }
        }
        if (intent.hasExtra("sarvam_key")) {
            AgentPrefs.setSarvamApiKey(context, intent.getStringExtra("sarvam_key"));
        }
        if (intent.hasExtra("tts_sarvam_voice")) {
            AgentPrefs.setTtsSarvamVoice(context, intent.getStringExtra("tts_sarvam_voice"));
        }
        String request = intent.getStringExtra("request");
        if (request != null) {
            // Runs like a spoken request: progress and the reply on the overlay card.
            AgentLoop.get(context).run(request, new AssistantActivity.Relay(context.getApplicationContext()));
        }
        setResultData(provider + " " + AgentPrefs.baseUrl(context, provider) + " "
                + AgentPrefs.model(context, provider) + (AgentPrefs.configured(context) ? " ready" : " needs a key"));
    }

    /**
     * User skills: skill_name with skill_body (or skill_body_b64, UTF-8 in base64, which survives
     * two shells) and an optional skill_description adds or replaces one; skill_remove deletes one.
     * Answers with what happened and every skill as "name (source)" on one line.
     */
    private static String skills(Context context, Intent intent) {
        String done = "";
        String name = intent.getStringExtra("skill_name");
        if (name != null) {
            String body = intent.getStringExtra("skill_body");
            String b64 = intent.getStringExtra("skill_body_b64");
            if (b64 != null) {
                try {
                    body = new String(Base64.decode(b64, Base64.DEFAULT), StandardCharsets.UTF_8);
                } catch (IllegalArgumentException e) {
                    body = null;
                }
            }
            String error = body == null ? "no skill_body or bad skill_body_b64"
                    : Skills.save(context, Skills.USER, name, intent.getStringExtra("skill_description"), body);
            done = error == null ? "saved " + Skills.sanitise(name) + "; " : "error: " + error + "; ";
        }
        String remove = intent.getStringExtra("skill_remove");
        if (remove != null) {
            done += Skills.delete(context, remove) ? "removed " + Skills.sanitise(remove) + "; "
                    : "error: no user or learned skill " + Skills.sanitise(remove) + "; ";
        }
        StringBuilder list = new StringBuilder(done).append("skills:");
        for (Skills.Skill skill : Skills.all(context)) {
            list.append(' ').append(skill.name).append(" (").append(skill.source).append(')');
        }
        return list.toString();
    }
}
