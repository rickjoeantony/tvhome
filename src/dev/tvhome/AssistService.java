package dev.tvhome;

import android.service.voice.VoiceInteractionService;
import android.util.Log;

/**
 * TV Home as the box's assistant (the ASSISTANT role, in place of Google's katniss), so the remote's
 * voice button opens TV Home's assistant. The system binds this while the role is held; the work is
 * in AssistSessionService, which the system asks for a session on each press.
 */
public class AssistService extends VoiceInteractionService {

    @Override
    public void onReady() {
        super.onReady();
        Log.i("TVHome", "Assistant ready: the voice button opens TV Home's assistant");
    }
}
