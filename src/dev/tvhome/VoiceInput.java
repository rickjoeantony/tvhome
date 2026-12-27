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
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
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

        /** A cloud recognizer failure, already worded for the panel. */
        void onErrorText(String message);
    }

    /** The box's recognizer, by name: once TV Home is the assistant, the default is our own proxy. */
    static final ComponentName GOOGLE_RECOGNIZER = new ComponentName("com.google.android.tts",
            "com.google.android.apps.speech.tts.googletts.service.GoogleTTSRecognitionService");
    private static final int RATE = 16000;
    /** 100 ms of 16-bit mono audio. */
    private static final int CHUNK = RATE / 10 * 2;
    static final long NO_SPEECH_MS = 7000;
    /** The panel's start chime is 260 ms. */
    private static final long CHIME_MS = 350;
    /** Long enough for a paragraph or a long list of requests in one go. */
    private static final long MAX_LISTEN_MS = 60000;
    /** Pauses up to about two seconds inside a sentence don't end the input. */
    private static final long END_SILENCE_MS = 2000;
    /** How long to wait for the last recognizer result after the turn ends. */
    private static final long RESULT_WAIT_MS = 1500;
    /** Cloud STT ends after this much quiet (the upload itself takes well under a second). */
    private static final long CLOUD_SILENCE_MS = 1600;
    /** Audio level (0..1) above which a chunk counts as speech. */
    private static final float SPEECH_LEVEL = 0.15f;
    private static final byte[] END = new byte[0];

    private final Context context;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());

    /** One listening session; replaced on each start so late events from an old one are ignored. */
    private Engine session;

    private interface Engine {
        void start();

        void endAudio();

        void close();
    }

    VoiceInput(Context context, Listener listener) {
        this.context = context;
        this.listener = listener;
    }

    /** Null when the chosen recognizer can run, else a line for the panel. */
    String problem() {
        String recognizer = AgentPrefs.recognizer(context);
        if (!AgentPrefs.RECOGNIZER_GOOGLE.equals(recognizer)) {
            if (AgentPrefs.speechApiKey(context, recognizer).trim().isEmpty()) {
                return "Add the " + AgentPrefs.recognizerName(recognizer)
                        + " API key in TV Home Settings > Assistant";
            }
            return null;
        }
        try {
            context.getPackageManager().getServiceInfo(GOOGLE_RECOGNIZER, 0);
            return null;
        } catch (PackageManager.NameNotFoundException e) {
            return SpeechRecognizer.isRecognitionAvailable(context) ? null
                    : "Voice input isn't available on this TV. Type your request instead";
        }
    }

    /** True when the chosen recognizer is ready. */
    boolean available() {
        return problem() == null;
    }

    /** Starts listening, in language (a BCP-47 tag) or the TV's language when empty. */
    void start(String language) {
        start(language, NO_SPEECH_MS);
    }

    /** Starts listening, ending after noSpeechMs of silence when nobody speaks. */
    void start(String language, long noSpeechMs) {
        cancel();
        String recognizer = AgentPrefs.recognizer(context);
        if (AgentPrefs.RECOGNIZER_GOOGLE.equals(recognizer)) {
            session = new Session(language, noSpeechMs);
        } else {
            session = new CloudSession(recognizer, language, noSpeechMs);
        }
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

    private final class Session implements RecognitionListener, Engine {

        private final String language;
        private final long noSpeechMs;
        /** Chunks recorded by the mic, waiting to be sent to the current recognizer segment. */
        private LinkedBlockingQueue<byte[]> audio = new LinkedBlockingQueue<>();
        private SpeechRecognizer recognizer;
        private AudioManager audioManager;
        private AudioFocusRequest focus;
        private AudioRecord record;
        private ParcelFileDescriptor pipeRead;
        private volatile boolean capturing;
        private boolean closed;
        private boolean ended;
        private boolean muted;
        private volatile boolean heard;
        private boolean segmentActive;
        private boolean queueSwapped;
        private boolean silenceRunning;
        private long listenStartedAt;
        private volatile long lastVoiceAt;
        /** Completed recognizer segments, and the live partial of the current one. */
        private final StringBuilder doneText = new StringBuilder();
        private String partialText = "";

        private final Runnable noSpeech = () -> {
            if (!heard) {
                beginEnd();
            }
        };
        private final Runnable maxListen = this::beginEnd;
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
        /** Ends the turn only after END_SILENCE_MS of quiet, so pauses in a paragraph are kept. */
        private final Runnable silenceTick = new Runnable() {
            @Override
            public void run() {
                if (closed || ended) {
                    return;
                }
                if (heard && System.currentTimeMillis() - lastVoiceAt >= END_SILENCE_MS) {
                    beginEnd();
                    return;
                }
                main.postDelayed(this, 100);
            }
        };
        private final Runnable resultTimeout = () -> {
            String text = joined();
            if (!text.isEmpty()) {
                finishText(text);
            } else {
                finish(SpeechRecognizer.ERROR_SPEECH_TIMEOUT);
            }
        };

        Session(String language, long noSpeechMs) {
            this.language = language;
            this.noSpeechMs = noSpeechMs;
        }

        @Override
        public void start() {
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
            if (Build.VERSION.SDK_INT >= 33 && openOwnMicrophone()) {
                listenStartedAt = System.currentTimeMillis();
                main.postDelayed(maxListen, MAX_LISTEN_MS);
                startSegment();
            } else {
                recognizer.startListening(intent(null));
            }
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

        private Intent intent(ParcelFileDescriptor pipe) {
            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                    .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.getPackageName());
            if (language != null && !language.isEmpty()) {
                intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, language);
            }
            if (pipe != null) {
                intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe)
                        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, RATE)
                        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1);
            }
            return intent;
        }

        /** Records into a pipe the recognizer reads; false leaves the recording to the recognizer. */
        private boolean openOwnMicrophone() {
            AudioRecord mic;
            try {
                int buffer = Math.max(AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT), CHUNK * 4);
                mic = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, buffer);
                if (mic.getState() != AudioRecord.STATE_INITIALIZED) {
                    mic.release();
                    return false;
                }
            } catch (RuntimeException e) {
                return false;
            }
            record = mic;
            capturing = true;
            new Thread(() -> recordLoop(mic), "VoiceInput-mic").start();
            return true;
        }

        /** Starts one recognizer segment reading the current audio queue through a fresh pipe. */
        private void startSegment() {
            if (closed || ended) {
                return;
            }
            partialText = "";
            queueSwapped = false;
            segmentActive = true;
            closePipeRead();
            ParcelFileDescriptor[] pipe;
            try {
                pipe = ParcelFileDescriptor.createPipe();
            } catch (IOException e) {
                finish(SpeechRecognizer.ERROR_CLIENT);
                return;
            }
            pipeRead = pipe[0];
            final LinkedBlockingQueue<byte[]> queue = currentQueue();
            new Thread(() -> pipeLoop(queue, new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])),
                    "VoiceInput-pipe").start();
            recognizer.startListening(intent(pipe[0]));
        }

        private synchronized LinkedBlockingQueue<byte[]> currentQueue() {
            return audio;
        }

        private synchronized void offerAudio(byte[] chunk) {
            audio.offer(chunk);
        }

        /** Gives chunks captured from now on to the next recognizer segment. */
        private synchronized void swapQueue() {
            LinkedBlockingQueue<byte[]> old = audio;
            audio = new LinkedBlockingQueue<>();
            old.offer(END);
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
                    offerAudio(read == CHUNK ? chunk : Arrays.copyOf(chunk, read));
                    if (first) {
                        first = false;
                        main.post(() -> {
                            if (session == this && !closed) {
                                listener.onListening();
                                main.postDelayed(noSpeech, noSpeechMs);
                                main.postDelayed(mute, CHIME_MS);
                            }
                        });
                    }
                    long now = System.currentTimeMillis();
                    if (now - lastLevel >= 80) {
                        lastLevel = now;
                        float level = level(chunk, read);
                        if (heard && level >= SPEECH_LEVEL) {
                            lastVoiceAt = now;
                        }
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
                offerAudio(END);
            }
        }

        private void pipeLoop(LinkedBlockingQueue<byte[]> queue, OutputStream out) {
            try (OutputStream pipe = out) {
                while (true) {
                    byte[] chunk = queue.take();
                    if (chunk == END) {
                        break;
                    }
                    pipe.write(chunk);
                }
            } catch (IOException | InterruptedException e) {
                // the recognizer closed its end, or the session moved on
            }
        }

        /** Ends the turn now: Stop, max length, or the silence timeout. */
        @Override
        public void endAudio() {
            beginEnd();
        }

        private void beginEnd() {
            if (closed || ended) {
                return;
            }
            ended = true;
            main.removeCallbacks(noSpeech);
            main.removeCallbacks(maxListen);
            main.removeCallbacks(silenceTick);
            releaseFocus();
            listener.onEndOfSpeech();
            if (record == null) {
                if (recognizer != null && !closed) {
                    recognizer.stopListening();
                }
                return;
            }
            if (capturing) {
                capturing = false;
                stopRecord();
            }
            if (!segmentActive) {
                finishText(joined());
                return;
            }
            main.postDelayed(resultTimeout, RESULT_WAIT_MS);
        }

        private String joined() {
            String first = doneText.toString().trim();
            String second = partialText == null ? "" : partialText.trim();
            if (first.isEmpty()) {
                return second;
            }
            return second.isEmpty() ? first : first + " " + second;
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

        private void finish(int error) {
            if (closed) {
                return;
            }
            String text = joined();
            if (!text.isEmpty()) {
                finishText(text);
                return;
            }
            close();
            if (session == this) {
                session = null;
            }
            listener.onError(error);
        }

        private void finishText(String text) {
            if (closed) {
                return;
            }
            String said = text == null ? "" : text.trim();
            close();
            if (session == this) {
                session = null;
            }
            if (!said.isEmpty()) {
                listener.onFinal(said);
            } else {
                listener.onError(SpeechRecognizer.ERROR_NO_MATCH);
            }
        }

        private void closePipeRead() {
            if (pipeRead != null) {
                try {
                    pipeRead.close();
                } catch (IOException e) {
                    // already closed
                }
                pipeRead = null;
            }
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            releaseFocus();
            main.removeCallbacks(noSpeech);
            main.removeCallbacks(maxListen);
            main.removeCallbacks(silenceTick);
            main.removeCallbacks(resultTimeout);
            capturing = false;
            offerAudio(END);
            if (record != null) {
                stopRecord(); // ends the read loop, which releases it
            }
            if (recognizer != null) {
                recognizer.destroy();
            }
            closePipeRead();
        }

        @Override
        public void onReadyForSpeech(Bundle params) {
            if (record == null && !closed) {
                listener.onListening(); // the recognizer records by itself
            }
        }

        @Override
        public void onBeginningOfSpeech() {
            if (!closed && !ended) {
                heard = true;
                lastVoiceAt = System.currentTimeMillis();
                main.removeCallbacks(noSpeech);
                if (!silenceRunning) {
                    silenceRunning = true;
                    main.postDelayed(silenceTick, 100);
                }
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
            if (closed || ended) {
                return;
            }
            if (record == null) {
                beginEnd();
                return;
            }
            if (!queueSwapped) {
                swapQueue();
                queueSwapped = true;
            }
        }

        @Override
        public void onError(int error) {
            if (closed) {
                return;
            }
            String text = joined();
            if (ended || !text.isEmpty()) {
                finishText(text);
            } else {
                finish(error);
            }
        }

        @Override
        public void onResults(Bundle results) {
            if (closed) {
                return;
            }
            String text = first(results);
            if (!text.isEmpty()) {
                partialText = text;
            }
            if (ended) {
                finishText(joined());
                return;
            }
            if (!partialText.trim().isEmpty()) {
                if (doneText.length() > 0) {
                    doneText.append(' ');
                }
                doneText.append(partialText.trim());
                partialText = "";
                listener.onPartial(doneText.toString());
            }
            segmentActive = false;
            closePipeRead();
            if (System.currentTimeMillis() - listenStartedAt >= MAX_LISTEN_MS) {
                beginEnd();
                return;
            }
            if (record != null && !queueSwapped) {
                swapQueue();
                queueSwapped = true;
            }
            startSegment();
        }

        @Override
        public void onPartialResults(Bundle partialResults) {
            String text = first(partialResults);
            if (!closed && !ended && !text.isEmpty()) {
                heard = true;
                lastVoiceAt = System.currentTimeMillis();
                main.removeCallbacks(noSpeech);
                if (!silenceRunning) {
                    silenceRunning = true;
                    main.postDelayed(silenceTick, 100);
                }
                partialText = text;
                listener.onPartial(joined());
            }
        }

        @Override
        public void onEvent(int eventType, Bundle params) {
        }
    }

    /**
     * Records locally, ends after CLOUD_SILENCE_MS of quiet and uploads a WAV to Groq Whisper or
     * Deepgram Nova-3. No on-device recognizer model loads, so speech is heard from the first word
     * and long paragraphs are not split by Google's endpointer.
     */
    private final class CloudSession implements Engine {

        private final String recognizer, language;
        private final long noSpeechMs;
        private final ByteArrayOutputStream pcm = new ByteArrayOutputStream(64 * 1024);
        private AudioManager audioManager;
        private AudioFocusRequest focus;
        private AudioRecord record;
        private volatile boolean capturing, closed, ended, heard;
        private boolean muted, silenceRunning;
        private long lastVoiceAt;

        private final Runnable noSpeech = () -> {
            if (!heard) {
                finish(SpeechRecognizer.ERROR_NO_MATCH);
            }
        };
        private final Runnable maxListen = this::beginEnd;
        private final Runnable mute = () -> {
            if (!closed && !ended && !audioManager.isStreamMute(AudioManager.STREAM_MUSIC)) {
                audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0);
                muted = true;
            }
        };
        private final Runnable silenceTick = new Runnable() {
            @Override
            public void run() {
                if (closed || ended) {
                    return;
                }
                if (heard && System.currentTimeMillis() - lastVoiceAt >= CLOUD_SILENCE_MS) {
                    beginEnd();
                    return;
                }
                main.postDelayed(this, 100);
            }
        };

        CloudSession(String recognizer, String language, long noSpeechMs) {
            this.recognizer = recognizer;
            this.language = language;
            this.noSpeechMs = noSpeechMs;
        }

        @Override
        public void start() {
            listener.onPreparing();
            audioManager = context.getSystemService(AudioManager.class);
            focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    .build();
            audioManager.requestAudioFocus(focus);
            AudioRecord mic;
            try {
                int buffer = Math.max(AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT), CHUNK * 4);
                mic = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, buffer);
                if (mic.getState() != AudioRecord.STATE_INITIALIZED) {
                    mic.release();
                    finish(SpeechRecognizer.ERROR_AUDIO);
                    return;
                }
            } catch (RuntimeException e) {
                finish(SpeechRecognizer.ERROR_AUDIO);
                return;
            }
            record = mic;
            capturing = true;
            main.postDelayed(maxListen, MAX_LISTEN_MS);
            new Thread(this::recordLoop, "VoiceInput-cloud-mic").start();
        }

        private void recordLoop() {
            try {
                record.startRecording();
                boolean first = true;
                long firstChunkAt = 0;
                long lastLevel = 0;
                while (capturing) {
                    byte[] chunk = new byte[CHUNK];
                    int read = record.read(chunk, 0, CHUNK);
                    if (read <= 0) {
                        break;
                    }
                    long now = System.currentTimeMillis();
                    if (first) {
                        first = false;
                        firstChunkAt = now;
                        main.post(() -> {
                            if (session == this && !closed) {
                                listener.onListening();
                                main.postDelayed(noSpeech, noSpeechMs);
                                main.postDelayed(mute, CHIME_MS);
                            }
                        });
                    }
                    if (firstChunkAt == 0) {
                        firstChunkAt = now;
                    }
                    // Drop the TV audio and start chime before the show is muted.
                    if (now - firstChunkAt >= CHIME_MS) {
                        synchronized (pcm) {
                            pcm.write(chunk, 0, read);
                        }
                        if (now - lastLevel >= 80) {
                            lastLevel = now;
                            float level = level(chunk, read);
                            if (level >= SPEECH_LEVEL) {
                                lastVoiceAt = now;
                                if (!heard) {
                                    main.post(() -> {
                                        if (session == this && !closed && !heard) {
                                            heard = true;
                                            main.removeCallbacks(noSpeech);
                                            if (!silenceRunning) {
                                                silenceRunning = true;
                                                main.postDelayed(silenceTick, 100);
                                            }
                                            listener.onHearing();
                                        }
                                    });
                                }
                            }
                            main.post(() -> {
                                if (session == this && !closed) {
                                    listener.onLevel(level);
                                }
                            });
                        }
                    }
                }
            } catch (RuntimeException e) {
                // stopped under us
            } finally {
                record.release();
            }
        }

        private void beginEnd() {
            if (closed || ended) {
                return;
            }
            ended = true;
            main.removeCallbacks(noSpeech);
            main.removeCallbacks(maxListen);
            main.removeCallbacks(silenceTick);
            releaseFocus();
            listener.onEndOfSpeech();
            capturing = false;
            if (record != null) {
                try {
                    record.stop();
                } catch (RuntimeException e) {
                    // never started
                }
            }
            byte[] raw;
            synchronized (pcm) {
                if (pcm.size() < CHUNK * 2) {
                    finish(SpeechRecognizer.ERROR_NO_MATCH);
                    return;
                }
                raw = pcm.toByteArray();
            }
            String key = AgentPrefs.speechApiKey(context, recognizer).trim();
            if (key.isEmpty()) {
                finishError("Add the " + AgentPrefs.recognizerName(recognizer)
                        + " API key in TV Home Settings > Assistant");
                return;
            }
            String provider = recognizer;
            String model = AgentPrefs.speechModel(context, provider);
            byte[] wave = wav(raw);
            new Thread(() -> {
                try {
                    String text;
                    if (AgentPrefs.RECOGNIZER_SARVAM.equals(provider)) {
                        text = sarvamChunks(raw, key, model, language);
                    } else if (AgentPrefs.RECOGNIZER_GROQ.equals(provider)) {
                        text = groq(wave, key, model);
                    } else if (AgentPrefs.RECOGNIZER_GEMINI.equals(provider)) {
                        text = gemini(wave, key, model);
                    } else {
                        text = deepgram(wave, key, language);
                    }
                    main.post(() -> finishText(text));
                } catch (CloudError e) {
                    main.post(() -> finishError(e.getMessage()));
                } catch (IOException e) {
                    main.post(() -> finishError(AgentPrefs.recognizerName(provider)
                            + " speech needs the internet. Check the connection, or type below"));
                }
            }, "VoiceInput-cloud").start();
        }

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

        private void finish(int error) {
            if (closed) {
                return;
            }
            close();
            if (session == this) {
                session = null;
            }
            listener.onError(error);
        }

        private void finishText(String text) {
            if (closed) {
                return;
            }
            String said = text == null ? "" : text.trim();
            close();
            if (session == this) {
                session = null;
            }
            if (!said.isEmpty()) {
                listener.onFinal(said);
            } else {
                listener.onError(SpeechRecognizer.ERROR_NO_MATCH);
            }
        }

        private void finishError(String message) {
            if (closed) {
                return;
            }
            close();
            if (session == this) {
                session = null;
            }
            listener.onErrorText(message);
        }

        @Override
        public void endAudio() {
            beginEnd();
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            releaseFocus();
            main.removeCallbacks(noSpeech);
            main.removeCallbacks(maxListen);
            main.removeCallbacks(silenceTick);
            capturing = false;
            if (record != null) {
                try {
                    record.stop();
                } catch (RuntimeException e) {
                    // never started
                }
            }
        }
    }

    private static final class CloudError extends Exception {
        final int status;

        CloudError(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private static void write(ByteArrayOutputStream out, byte[] bytes) {
        out.write(bytes, 0, bytes.length);
    }

    private static byte[] wav(byte[] pcm) {
        int channels = 1, bits = 16;
        int byteRate = RATE * channels * bits / 8;
        int dataLen = pcm.length;
        ByteArrayOutputStream out = new ByteArrayOutputStream(44 + dataLen);
        write(out, "RIFF".getBytes(StandardCharsets.US_ASCII));
        le32(out, 36 + dataLen);
        write(out, "WAVEfmt ".getBytes(StandardCharsets.US_ASCII));
        le32(out, 16);
        le16(out, 1);
        le16(out, channels);
        le32(out, RATE);
        le32(out, byteRate);
        le16(out, channels * bits / 8);
        le16(out, bits);
        write(out, "data".getBytes(StandardCharsets.US_ASCII));
        le32(out, dataLen);
        write(out, pcm);
        return out.toByteArray();
    }

    private static void le16(ByteArrayOutputStream out, int value) {
        out.write(value & 0xff);
        out.write((value >> 8) & 0xff);
    }

    private static void le32(ByteArrayOutputStream out, int value) {
        out.write(value & 0xff);
        out.write((value >> 8) & 0xff);
        out.write((value >> 16) & 0xff);
        out.write((value >> 24) & 0xff);
    }

    private static HttpURLConnection openCloud(String url, String key, boolean token, String contentType,
            byte[] body) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(15000);
        connection.setReadTimeout(30000);
        connection.setRequestMethod("POST");
        connection.setRequestProperty("Authorization", (token ? "Token " : "Bearer ") + key);
        connection.setRequestProperty("Content-Type", contentType);
        connection.setRequestProperty("Accept", "application/json");
        connection.setRequestProperty("User-Agent", "TVHome/2.8 (Android)");
        connection.setDoOutput(true);
        connection.setFixedLengthStreamingMode(body.length);
        try (OutputStream out = connection.getOutputStream()) {
            out.write(body);
        }
        return connection;
    }

    private static String cloudReply(HttpURLConnection connection, String provider) throws IOException, CloudError {
        int status = connection.getResponseCode();
        InputStream in = status < 400 ? connection.getInputStream() : connection.getErrorStream();
        String text = readAll(in);
        if (status >= 400) {
            String detail = "";
            try {
                JSONObject json = new JSONObject(text);
                JSONObject error = json.optJSONObject("error");
                detail = error != null ? error.optString("message")
                        : json.optString("err_msg", json.optString("message"));
            } catch (JSONException e) {
                detail = text.trim();
            }
            if (detail != null && detail.length() > 160) {
                detail = detail.substring(0, 157) + "...";
            }
            if (status == 401 || status == 403) {
                throw new CloudError(status, provider + " rejected the API key. Check it in TV Home Settings > Assistant");
            }
            if (status == 402) {
                throw new CloudError(status, provider + " says the account is out of credit. Add credit or"
                        + " switch speech provider in TV Home Settings > Assistant");
            }
            if (status == 429) {
                throw new CloudError(status, provider + " is rate limiting. Wait a minute and try again");
            }
            throw new CloudError(status, provider + " speech failed: "
                    + (detail == null || detail.isEmpty() ? "HTTP " + status : detail));
        }
        return text;
    }

    private static String readAll(InputStream in) throws IOException {
        if (in == null) {
            return "";
        }
        try (InputStream stream = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            for (int n; (n = stream.read(buffer)) != -1; ) {
                out.write(buffer, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static String groq(byte[] wave, String key, String model) throws IOException, CloudError {
        String boundary = "----TVHome" + System.nanoTime();
        ByteArrayOutputStream body = new ByteArrayOutputStream(wave.length + 512);
        write(body, ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\n"
                + (model == null || model.isEmpty() ? "whisper-large-v3-turbo" : model) + "\r\n")
                .getBytes(StandardCharsets.UTF_8));
        write(body, ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"response_format\"\r\n\r\n"
                + "json\r\n").getBytes(StandardCharsets.UTF_8));
        write(body, ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\";"
                + " filename=\"speech.wav\"\r\nContent-Type: audio/wav\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        write(body, wave);
        write(body, ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        HttpURLConnection connection = openCloud("https://api.groq.com/openai/v1/audio/transcriptions",
                key, false, "multipart/form-data; boundary=" + boundary, body.toByteArray());
        String text = cloudReply(connection, "Groq");
        try {
            return new JSONObject(text).optString("text", "").trim();
        } catch (JSONException e) {
            throw new CloudError(0, "Groq sent something unreadable. Try again");
        }
    }

    /** Gemini's native generateContent with an inline WAV, returning only the transcript text. */
    private static String gemini(byte[] wave, String key, String model) throws IOException, CloudError {
        try {
            JSONObject inline = new JSONObject().put("mime_type", "audio/wav")
                    .put("data", Base64.encodeToString(wave, Base64.NO_WRAP));
            JSONArray parts = new JSONArray()
                    .put(new JSONObject().put("inline_data", inline))
                    .put(new JSONObject().put("text", "Transcribe the speech in this audio clip."
                            + " Reply with only the spoken text, with no extra commentary."));
            JSONArray contents = new JSONArray().put(new JSONObject().put("parts", parts));
            byte[] payload = new JSONObject().put("contents", contents).toString()
                    .getBytes(StandardCharsets.UTF_8);
            String name = model == null || model.isEmpty() ? "gemini-3.5-transcribe" : model;
            String url = "https://generativelanguage.googleapis.com/v1beta/models/"
                    + URLEncoder.encode(name, "UTF-8").replace("+", "%20") + ":generateContent";
            HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
            connection.setConnectTimeout(15000);
            connection.setReadTimeout(30000);
            connection.setRequestMethod("POST");
            connection.setRequestProperty("x-goog-api-key", key);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("User-Agent", "TVHome/2.8 (Android)");
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(payload.length);
            try (OutputStream out = connection.getOutputStream()) {
                out.write(payload);
            }
            String text = cloudReply(connection, "Gemini");
            JSONObject json = new JSONObject(text);
            JSONArray candidates = json.optJSONArray("candidates");
            JSONObject first = candidates == null ? null : candidates.optJSONObject(0);
            JSONObject content = first == null ? null : first.optJSONObject("content");
            JSONArray resultParts = content == null ? null : content.optJSONArray("parts");
            StringBuilder said = new StringBuilder();
            for (int i = 0; resultParts != null && i < resultParts.length(); i++) {
                JSONObject part = resultParts.optJSONObject(i);
                if (part == null || part.optBoolean("thought", false)) {
                    continue;
                }
                String piece = part.optString("text", "").trim();
                if (!piece.isEmpty()) {
                    if (said.length() > 0) {
                        said.append(' ');
                    }
                    said.append(piece);
                }
            }
            return said.toString();
        } catch (JSONException e) {
            throw new CloudError(0, "Gemini sent something unreadable. Try again");
        }
    }

    /** Sarvam's REST endpoint accepts up to 30 s per clip; send 25 s pieces and join them. */
    private static String sarvamChunks(byte[] raw, String key, String model, String language)
            throws IOException, CloudError {
        int maxBytes = RATE * 2 * 25;
        StringBuilder said = new StringBuilder();
        for (int start = 0; start < raw.length; start += maxBytes) {
            int length = Math.min(maxBytes, raw.length - start);
            if (length <= 1) {
                break;
            }
            length -= length % 2;
            byte[] piece = Arrays.copyOfRange(raw, start, start + length);
            String part = sarvam(wav(piece), key, model, sarvamLanguage(language));
            if (part.isEmpty()) {
                continue;
            }
            if (said.length() > 0) {
                said.append(' ');
            }
            said.append(part);
        }
        return said.toString();
    }

    private static String sarvamLanguage(String tag) {
        if (tag == null || tag.isEmpty()) {
            return "unknown";
        }
        if (tag.startsWith("en")) {
            return "en-IN";
        }
        if (tag.startsWith("or")) {
            return "od-IN";
        }
        return tag;
    }

    /**
     * Sarvam Saaras v4/v3 in codemix mode: Tamil (and other Indic) words stay in their own script,
     * English words stay English. Auto language detection handles mid-sentence code-switching.
     */
    private static String sarvam(byte[] wave, String key, String model, String language)
            throws IOException, CloudError {
        String boundary = "----TVHome" + System.nanoTime();
        ByteArrayOutputStream body = new ByteArrayOutputStream(wave.length + 768);
        String name = model == null || model.isEmpty() ? "saaras:v4" : model;
        write(body, ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\n"
                + name + "\r\n").getBytes(StandardCharsets.UTF_8));
        write(body, ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"mode\"\r\n\r\n"
                + "codemix\r\n").getBytes(StandardCharsets.UTF_8));
        write(body, ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"language_code\"\r\n\r\n"
                + language + "\r\n").getBytes(StandardCharsets.UTF_8));
        write(body, ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\";"
                + " filename=\"speech.wav\"\r\nContent-Type: audio/wav\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        write(body, wave);
        write(body, ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        byte[] payload = body.toByteArray();
        HttpURLConnection connection = (HttpURLConnection) new URL(
                "https://api.sarvam.ai/speech-to-text").openConnection();
        connection.setConnectTimeout(15000);
        connection.setReadTimeout(45000);
        connection.setRequestMethod("POST");
        connection.setRequestProperty("api-subscription-key", key);
        connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
        connection.setRequestProperty("Accept", "application/json");
        connection.setRequestProperty("User-Agent", "TVHome/2.20 (Android)");
        connection.setDoOutput(true);
        connection.setFixedLengthStreamingMode(payload.length);
        try (OutputStream out = connection.getOutputStream()) {
            out.write(payload);
        }
        String text = cloudReply(connection, "Sarvam");
        try {
            return new JSONObject(text).optString("transcript", "").trim();
        } catch (JSONException e) {
            throw new CloudError(0, "Sarvam sent something unreadable. Try again");
        }
    }

    private static String deepgram(byte[] wave, String key, String language) throws IOException, CloudError {
        String tag = language == null || language.isEmpty() ? Locale.getDefault().toLanguageTag() : language;
        String url = "https://api.deepgram.com/v1/listen?model=nova-3&smart_format=true";
        if (!tag.isEmpty()) {
            url += "&language=" + URLEncoder.encode(tag, "UTF-8");
        }
        HttpURLConnection connection = openCloud(url, key, true, "audio/wav", wave);
        String text = cloudReply(connection, "Deepgram");
        try {
            JSONObject json = new JSONObject(text);
            JSONObject results = json.optJSONObject("results");
            JSONObject channel = results == null || results.optJSONArray("channels") == null ? null
                    : results.optJSONArray("channels").optJSONObject(0);
            JSONObject alternative = channel == null || channel.optJSONArray("alternatives") == null ? null
                    : channel.optJSONArray("alternatives").optJSONObject(0);
            return alternative == null ? "" : alternative.optString("transcript", "").trim();
        } catch (JSONException e) {
            throw new CloudError(0, "Deepgram sent something unreadable. Try again");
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
