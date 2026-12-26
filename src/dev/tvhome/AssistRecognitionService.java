package dev.tvhome;

import android.content.Context;
import android.content.ContextParams;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.RemoteException;
import android.speech.RecognitionListener;
import android.speech.RecognitionService;
import android.speech.SpeechRecognizer;

/**
 * The speech recognizer TV Home declares as the assistant. Android requires one with every
 * VoiceInteractionService and makes it the system default while TV Home holds the ASSISTANT role,
 * so voice search in other apps comes here. It passes everything through to Google's recognizer,
 * so voice search keeps working exactly as before.
 */
public class AssistRecognitionService extends RecognitionService {

    private SpeechRecognizer recognizer;

    @Override
    protected void onStartListening(Intent intent, Callback callback) {
        release();
        Context context = this;
        if (Build.VERSION.SDK_INT >= 31) {
            // Android blames the calling app for the microphone, with TV Home as the proxy;
            // without this chain Google's recognizer is refused the mic.
            context = createContext(new ContextParams.Builder()
                    .setNextAttributionSource(callback.getCallingAttributionSource())
                    .build());
        }
        // Never the default recognizer: that is this service.
        recognizer = SpeechRecognizer.createSpeechRecognizer(context, AssistantActivity.GOOGLE_RECOGNIZER);
        recognizer.setRecognitionListener(new Forward(callback));
        recognizer.startListening(intent);
    }

    @Override
    protected void onStopListening(Callback callback) {
        if (recognizer != null) {
            recognizer.stopListening();
        }
    }

    @Override
    protected void onCancel(Callback callback) {
        release();
    }

    @Override
    public void onDestroy() {
        release();
        super.onDestroy();
    }

    private void release() {
        if (recognizer != null) {
            recognizer.destroy();
            recognizer = null;
        }
    }

    private interface Send {
        void to(Callback client) throws RemoteException;
    }

    /** Hands each event from Google's recognizer to the app that asked; a session ends at results or error. */
    private final class Forward implements RecognitionListener {

        private final Callback client;

        Forward(Callback client) {
            this.client = client;
        }

        private void send(Send event) {
            try {
                event.to(client);
            } catch (RemoteException e) {
                release(); // the caller has gone
            }
        }

        @Override
        public void onReadyForSpeech(Bundle params) {
            send(c -> c.readyForSpeech(params));
        }

        @Override
        public void onBeginningOfSpeech() {
            send(Callback::beginningOfSpeech);
        }

        @Override
        public void onRmsChanged(float rmsdB) {
            send(c -> c.rmsChanged(rmsdB));
        }

        @Override
        public void onBufferReceived(byte[] buffer) {
            send(c -> c.bufferReceived(buffer));
        }

        @Override
        public void onEndOfSpeech() {
            send(Callback::endOfSpeech);
        }

        @Override
        public void onError(int error) {
            send(c -> c.error(error));
            release();
        }

        @Override
        public void onResults(Bundle results) {
            send(c -> c.results(results));
            release();
        }

        @Override
        public void onPartialResults(Bundle partialResults) {
            send(c -> c.partialResults(partialResults));
        }

        @Override
        public void onEvent(int eventType, Bundle params) {
        }
    }
}
