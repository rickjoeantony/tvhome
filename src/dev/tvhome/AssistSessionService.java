package dev.tvhome;

import android.content.Intent;
import android.os.Bundle;
import android.service.voice.VoiceInteractionSession;
import android.service.voice.VoiceInteractionSessionService;
import android.util.Log;

/**
 * Gives the system a session for each voice button press. The session draws nothing itself: it
 * opens AssistantActivity listening, then hides, so the panel is an ordinary activity that keys,
 * the TV keyboard and AgentLoop's confirms all work with.
 */
public class AssistSessionService extends VoiceInteractionSessionService {

    @Override
    public VoiceInteractionSession onNewSession(Bundle args) {
        return new Session(this);
    }

    private static final class Session extends VoiceInteractionSession {

        Session(AssistSessionService service) {
            super(service);
        }

        @Override
        public void onShow(Bundle args, int showFlags) {
            super.onShow(args, showFlags);
            Intent intent = new Intent(getContext(), AssistantActivity.class)
                    .putExtra(AssistantActivity.EXTRA_VOICE, true);
            try {
                startAssistantActivity(intent); // allowed only while the session is shown
            } catch (RuntimeException e) {
                Log.w("TVHome", "startAssistantActivity failed, starting the panel directly", e);
                getContext().startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            }
            hide();
        }
    }
}
