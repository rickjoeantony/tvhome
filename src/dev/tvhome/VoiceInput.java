package dev.tvhome;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * Speech to text for the assistant panel.
 *
 * Google's on-device recogniser needs about 2.5 s on this box to load its model and then reopens the
 * microphone, so whatever the user said right after pressing the voice button was lost. On Android 13+
 * this records the remote's microphone itself from the moment listening starts and streams that audio
 * into the recogniser through a pipe (EXTRA_AUDIO_SOURCE): nothing is lost while the model loads, and
 * "speak now" can show as soon as the microphone delivers audio. Older Android lets the recogniser
 * record by itself.
 *
 * The piped recogniser only finishes once the audio ends and then often sends empty final results,
 * so capture stops at its end of speech and the last partial result stands in for an empty final one.
 */
final class VoiceInput {

    /** Called on the main thread. */
    interface Listener {
        /** The microphone is opening: not ready for speech yet. */
        void onPreparing();

        /** Audio is being captured: the user can speak. */
        void onListening();

        /** Speech started. */
        void onHearing();

        /** Loudness, 0 to 1. */
        void onLevel(float level);

        void onPartial(String text);

        /** Recording ended; the result is on its way. */
        void onEndOfSpeech();

        /** What was said; never empty. */
        void onFinal(String text);

        /** A SpeechRecognizer.ERROR_* code. */
        void onError(int error);
    }

    /** The box's recognizer, by name: once TV Home is the assistant, the default is our own proxy. */
    static final ComponentName GOOGLE_RECOGNIZER = new ComponentName("com.google.android.tts",
            "com.google.android.apps.speech.tts.googletts.service.GoogleTTSRecognitionService");
    private static final int RATE = 16000;
    /** 100 ms of 16-bit mono audio. */
    private static final int CHUNK = RATE / 10 * 2;
    private static final long NO_SPEECH_MS = 7000;
    /** The panel's start chime is 260 ms. */
    private static final long CHIME_MS = 350;
    /** Long enough for a paragraph or a long list of requests in one go. */
    private static final long MAX_LISTEN_MS = 60000;
    /** Pauses up to about two seconds inside a sentence don't end the input. */
    private static final long END_SILENCE_MS = 2000;
    private static final long POSSIBLY_COMPLETE_SILENCE_MS = 1200;
    /** How long to wait for results once the audio has ended. */
    private static final long RESULT_WAIT_MS = 4000;
    private static final byte[] END = new byte[0];

    private final Context context;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());

    /** One listening session; replaced on each start so late events from an old one are ignored. */
    private Session session;

    VoiceInput(Context context, Listener listener) {
        this.context = context;
        this.listener = listener;
    }

    /** True when some recogniser is installed. */
    boolean available() {
        try {
            context.getPackageManager().getServiceInfo(GOOGLE_RECOGNIZER, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return SpeechRecognizer.isRecognitionAvailable(context);
        }
    }

    /** Starts listening, in language (a BCP-47 tag) or the TV's language when empty. */
    void start(String language) {
        cancel();
        session = new Session(language);
        session.start();
    }

    /** Stops recording and finishes with what was said so far. */
    void stop() {
        if (session != null) {
            session.endAudio();
        }
    }

    /** Drops the session without any further callback. */
    void cancel() {
        if (session != null) {
            session.close();
            session = null;
        }
    }

    private final class Session implements RecognitionListener {

        private final String language;
        private final LinkedBlockingQueue<byte[]> audio = new LinkedBlockingQueue<>();
        private SpeechRecognizer recognizer;
        private AudioManager audioManager;
        private AudioFocusRequest focus;
        private AudioRecord record;
        private ParcelFileDescriptor pipeRead;
        private volatile boolean capturing;
        private boolean closed;
        private boolean ended;
        private boolean muted;
        private boolean heard;
        private String lastPartial = "";

        private final Runnable noSpeech = () -> {
            if (!heard) {
                endAudio();
            }
        };
        private final Runnable maxListen = this::endAudio;
        /**
         * Silences the TV while the mic is open, for apps that ignore audio focus (CloudStream keeps
         * playing). Muting is local on this box (no HDMI-CEC volume), and every TV stream shares the
         * media volume, so it waits for the panel's start chime.
         */
        private final Runnable mute = () -> {
            if (!closed && !ended && !audioManager.isStreamMute(AudioManager.STREAM_MUSIC)) {
                audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0);
                muted = true;
            }
        };
        private final Runnable resultTimeout = () -> finish(SpeechRecognizer.ERROR_SPEECH_TIMEOUT);

        Session(String language) {
            this.language = language;
        }

        void start() {
            listener.onPreparing();
            // Pauses (or silences) what's playing while listening, like Google's assistant: the
            // remote's mic otherwise hears the show and sends its dialogue as the request.
            audioManager = context.getSystemService(AudioManager.class);
            focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    .build();
            audioManager.requestAudioFocus(focus);
            recognizer = createRecognizer();
            if (recognizer == null) {
                finish(SpeechRecognizer.ERROR_CLIENT);
                return;
            }
            recognizer.setRecognitionListener(this);
            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                    .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                            END_SILENCE_MS)
                    .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                            POSSIBLY_COMPLETE_SILENCE_MS)
                    .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 0L)
                    .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.getPackageName());
            if (language != null && !language.isEmpty()) {
                intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, language);
            }
            if (Build.VERSION.SDK_INT >= 33 && openOwnMicrophone(intent)) {
                main.postDelayed(maxListen, MAX_LISTEN_MS);
            }
            recognizer.startListening(intent);
        }

        private SpeechRecognizer createRecognizer() {
            try {
                context.getPackageManager().getServiceInfo(GOOGLE_RECOGNIZER, 0);
                return SpeechRecognizer.createSpeechRecognizer(context, GOOGLE_RECOGNIZER);
            } catch (PackageManager.NameNotFoundException e) {
                return SpeechRecognizer.isRecognitionAvailable(context)
                        ? SpeechRecognizer.createSpeechRecognizer(context) : null;
            }
        }

        /** Records into a pipe the recogniser reads; false leaves the recording to the recogniser. */
        private boolean openOwnMicrophone(Intent intent) {
            AudioRecord mic;
            ParcelFileDescriptor[] pipe;
            try {
                int buffer = Math.max(AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT), CHUNK * 4);
                mic = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, buffer);
                if (mic.getState() != AudioRecord.STATE_INITIALIZED) {
                    mic.release();
                    return false;
                }
                pipe = ParcelFileDescriptor.createPipe();
            } catch (IOException | RuntimeException e) {
                return false;
            }
            record = mic;
            pipeRead = pipe[0];
            capturing = true;
            new Thread(() -> recordLoop(mic), "VoiceInput-mic").start();
            new Thread(() -> pipeLoop(new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])),
                    "VoiceInput-pipe").start();
            intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, RATE)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1);
            return true;
        }

        /** Reads the microphone into the queue; the pipe can't block it while the model loads. */
        private void recordLoop(AudioRecord mic) {
            try {
                mic.startRecording();
                boolean first = true;
                long lastLevel = 0;
                while (capturing) {
                    byte[] chunk = new byte[CHUNK];
                    int read = mic.read(chunk, 0, CHUNK);
                    if (read <= 0) {
                        break;
                    }
                    audio.offer(read == CHUNK ? chunk : Arrays.copyOf(chunk, read));
                    if (first) {
                        first = false;
                        main.post(() -> {
                            if (session == this && !closed) {
                                listener.onListening();
                                main.postDelayed(noSpeech, NO_SPEECH_MS);
                                main.postDelayed(mute, CHIME_MS);
                            }
                        });
                    }
                    long now = System.currentTimeMillis();
                    if (now - lastLevel >= 80) {
                        lastLevel = now;
                        float level = level(chunk, read);
                        main.post(() -> {
                            if (session == this && !closed) {
                                listener.onLevel(level);
                            }
                        });
                    }
                }
            } catch (RuntimeException e) {
                // stopped under us: the pipe ends below
            } finally {
                mic.release(); // here, not in close(), so it can't happen in the middle of a read
                audio.offer(END);
            }
        }

        private void pipeLoop(OutputStream out) {
            try (OutputStream pipe = out) {
                while (true) {
                    byte[] chunk = audio.take();
                    if (chunk == END) {
                        break;
                    }
                    pipe.write(chunk);
                }
            } catch (IOException | InterruptedException e) {
                // the recogniser closed its end, or the session was dropped
            }
        }

        /** Ends the audio: the recogniser then finishes with what it heard. */
        void endAudio() {
            main.removeCallbacks(noSpeech);
            main.removeCallbacks(maxListen);
            if (!closed && !ended) {
                ended = true;
                releaseFocus();
                listener.onEndOfSpeech();
            }
            if (record == null) {
                if (recognizer != null && !closed) {
                    recognizer.stopListening();
                }
                return;
            }
            if (capturing) {
                capturing = false;
                stopRecord();
                main.postDelayed(resultTimeout, RESULT_WAIT_MS);
            }
        }

        /** Lets the paused or muted show play again. */
        private void releaseFocus() {
            main.removeCallbacks(mute);
            if (muted) {
                muted = false;
                audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0);
            }
            if (focus != null) {
                audioManager.abandonAudioFocusRequest(focus);
                focus = null;
            }
        }

        private void stopRecord() {
            try {
                record.stop();
            } catch (RuntimeException e) {
                // never started
            }
        }

        /** Delivers lastPartial if there is one, else error. */
        private void finish(int error) {
            if (closed) {
                return;
            }
            String text = lastPartial;
            close();
            if (session == this) {
                session = null;
            }
            if (!text.isEmpty()) {
                listener.onFinal(text);
            } else {
                listener.onError(error);
            }
        }

        void close() {
            if (closed) {
                return;
            }
            closed = true;
            releaseFocus();
            main.removeCallbacks(noSpeech);
            main.removeCallbacks(maxListen);
            main.removeCallbacks(resultTimeout);
            capturing = false;
            audio.offer(END);
            if (record != null) {
                stopRecord(); // ends the read loop, which releases it
            }
            if (recognizer != null) {
                recognizer.destroy();
            }
            if (pipeRead != null) {
                try {
                    pipeRead.close();
                } catch (IOException e) {
                    // already closed
                }
            }
        }

        @Override
        public void onReadyForSpeech(Bundle params) {
            if (record == null && !closed) {
                listener.onListening(); // the recogniser records by itself
            }
        }

        @Override
        public void onBeginningOfSpeech() {
            if (!closed) {
                heard = true;
                main.removeCallbacks(noSpeech);
                listener.onHearing();
            }
        }

        @Override
        public void onRmsChanged(float rmsdB) {
            if (record == null && !closed) {
                listener.onLevel(Math.max(0f, Math.min(1f, (rmsdB + 2f) / 12f)));
            }
        }

        @Override
        public void onBufferReceived(byte[] buffer) {
        }

        @Override
        public void onEndOfSpeech() {
            endAudio();
        }

        @Override
        public void onError(int error) {
            finish(error);
        }

        @Override
        public void onResults(Bundle results) {
            String text = first(results);
            if (!text.isEmpty()) {
                lastPartial = text;
            }
            finish(SpeechRecognizer.ERROR_NO_MATCH);
        }

        @Override
        public void onPartialResults(Bundle partialResults) {
            String text = first(partialResults);
            if (!text.isEmpty() && !closed) {
                lastPartial = text;
                listener.onPartial(text);
            }
        }

        @Override
        public void onEvent(int eventType, Bundle params) {
        }
    }

    private static String first(Bundle results) {
        List<String> texts = results == null ? null : results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        return texts == null || texts.isEmpty() || texts.get(0) == null ? "" : texts.get(0).trim();
    }

    /** Peak-ish loudness of 16-bit samples, on a soft log scale so speech fills most of the bar. */
    private static float level(byte[] pcm, int length) {
        long sum = 0;
        int samples = length / 2;
        for (int i = 0; i + 1 < length; i += 2) {
            int sample = (short) ((pcm[i] & 0xff) | (pcm[i + 1] << 8));
            sum += (long) sample * sample;
        }
        if (samples == 0) {
            return 0f;
        }
        double rms = Math.sqrt(sum / (double) samples);
        double db = 20 * Math.log10(Math.max(rms, 1) / 32768.0); // about -90 (silence) to 0
        return (float) Math.max(0, Math.min(1, (db + 60) / 45));
    }
}
