package dev.tvhome;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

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
        String provider = intent.getStringExtra("provider");
        if (provider == null) {
            provider = AgentPrefs.provider(context);
        } else if (!AgentPrefs.known(provider)) {
            setResultData("unknown provider " + provider);
            return;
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
}
