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
import android.os.SystemClock;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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

    /** One session's measurements, for the latency log and Settings > Test voice. Main thread. */
    static final class Stats {
        String recognizer = "";
        /** From the start to the first microphone audio, the first speech and the end of the turn; -1 if not reached. */
        long micMs = -1, speechMs = -1, endMs = -1;
        /** From the end of the turn to the transcript. */
        long resultMs = -1;
        float floor = -1f, threshold = -1f;
        String language = "";
        /** A transcript dropped as noise, such as "Thank you." from silence. */
        String noise = "";
    }

    /** The box's recognizer, by name: once TV Home is the assistant, the default is our own proxy. */
    static final ComponentName GOOGLE_RECOGNIZER = new ComponentName("com.google.android.tts",
            "com.google.android.apps.speech.tts.googletts.service.GoogleTTSRecognitionService");
    private static final String TAG = "TVHome.voice";
    private static final int RATE = 16000;
    /** 100 ms of 16-bit mono audio. */
    private static final int CHUNK = RATE / 10 * 2;
    static final long NO_SPEECH_MS = 7000;
    /** The panel's start chime is 260 ms: audio until then is dropped, and the TV muted after it. */
    private static final long CHIME_MS = 350;
    /** Without the chime, how soon after the microphone opens a show that ignores focus is muted. */
    private static final long MUTE_MS = 100;
    /** A microphone that delivers nothing in this time is reported as broken. */
    private static final long MIC_TIMEOUT_MS = 3000;
    /** Long enough for a paragraph or a long list of requests in one go. */
    private static final long MAX_LISTEN_MS = 60000;
    /** Pauses up to about two seconds inside a sentence don't end the input. */
    private static final long END_SILENCE_MS = 2000;
    /** How long to wait for the last recognizer result after the turn ends. */
    private static final long RESULT_WAIT_MS = 1500;
    /** Done pressed before Google's model has caught up with the audio: wait longer for its words. */
    private static final long LATE_RESULT_WAIT_MS = 4000;
    /** Cloud STT ends after this much quiet (the upload itself takes well under a second). */
    private static final long CLOUD_SILENCE_MS = 1600;
    /** Sarvam takes up to 30 s a request: 25 s pieces, each cut up to 2 s either way at a quiet moment. */
    private static final int SARVAM_PIECE_BYTES = RATE * 2 * 25;
    private static final int SARVAM_SLACK_BYTES = RATE * 2 * 2;
    /** How long the language Sarvam heard stands for the conversation. */
    private static final long LANGUAGE_MS = 2 * 60 * 1000;
    private static final long KEYTERMS_MS = 10 * 60 * 1000;
    /** Tamil channels as people say them, so Saaras writes "Sun Music" and not "son music". */
    private static final String[] TAMIL_CHANNELS = {"Sun TV", "KTV", "Sun Music", "Sun News", "Vijay TV",
            "Star Vijay", "Vijay Super", "Zee Tamil", "Colors Tamil", "Kalaignar TV", "Jaya TV", "Polimer",
            "Puthiya Thalaimurai", "Thanthi TV", "News7 Tamil", "Adithya TV", "Chutti TV", "Isaiaruvi",
            "Raj TV", "J Movies"};
    private static final byte[] END = new byte[0];

    /** The session that has the TV muted; while there is one, restoreMuteIfNeeded leaves the mute alone. */
    private static volatile Object muteOwner;
    private static volatile String detectedLanguage = "";
    private static volatile long detectedAt;
    private static List<String> keytermCache;
    private static long keytermsAt;

    private final Context context;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());

    /** One listening session; replaced on each start so late events from an old one are ignored. */
    private Engine session;
    private Stats stats = new Stats();

    private interface Engine {
        void start();

        void endAudio();

        void close();
    }

    VoiceInput(Context context, Listener listener) {
        this.context = context;
        this.listener = listener;
    }

    /**
     * Unmutes the TV when a listening session muted it and never got to unmute, because the process
     * died with the microphone open. Main thread; cheap enough for every panel open and Home resume.
     */
    static void restoreMuteIfNeeded(Context context) {
        if (muteOwner != null || !AgentPrefs.voiceMuted(context)) {
            return;
        }
        AudioManager audio = context.getSystemService(AudioManager.class);
        if (audio != null && audio.isStreamMute(AudioManager.STREAM_MUSIC)) {
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0);
            Log.i(TAG, "Unmuted the TV after a listening session that ended without cleaning up");
        }
        AgentPrefs.setVoiceMuted(context, false);
    }

    /** The language Sarvam heard in the latest voice request ("ta-IN"), or "" if unknown or over two minutes old. */
    static String lastDetectedLanguage() {
        return SystemClock.elapsedRealtime() - detectedAt < LANGUAGE_MS ? detectedLanguage : "";
    }

    /** The latest session's measurements. */
    Stats stats() {
        return stats;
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
        start(language, noSpeechMs, MAX_LISTEN_MS, false, AgentPrefs.listenChime(context));
    }

    /** Records for exactly ms, with no end at a pause and no chime, for Settings > Test voice. */
    void startTest(String language, long ms) {
        start(language, ms + 1000, ms, true, false);
    }

    private void start(String language, long noSpeechMs, long maxMs, boolean fixed, boolean chime) {
        cancel();
        restoreMuteIfNeeded(context);
        detectedLanguage = "";
        stats = new Stats();
        String recognizer = AgentPrefs.recognizer(context);
        boolean google = AgentPrefs.RECOGNIZER_GOOGLE.equals(recognizer);
        stats.recognizer = AgentPrefs.recognizerName(recognizer)
                + (google ? "" : " " + AgentPrefs.speechModel(context, recognizer));
        long skipMs = chime ? CHIME_MS : 0;
        if (google) {
            session = new Session(language, noSpeechMs, maxMs, fixed, skipMs);
        } else {
            session = new CloudSession(recognizer, language, noSpeechMs, maxMs, fixed, skipMs);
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

    /** Hands a transcript to the listener; nothing, or noise such as "Thank you." from silence, is no match. */
    private void deliver(String said, long endedAt) {
        stats.resultMs = endedAt > 0 ? SystemClock.elapsedRealtime() - endedAt : -1;
        if (VoiceText.isNoise(said)) {
            stats.noise = said;
            Log.i(TAG, "No words" + (said.isEmpty() ? "" : " (dropped " + said.length() + " chars of noise)")
                    + ", result after " + stats.resultMs + " ms");
            listener.onError(SpeechRecognizer.ERROR_NO_MATCH);
        } else {
            Log.i(TAG, "Transcript: " + said.length() + " chars, result after " + stats.resultMs + " ms"
                    + (stats.language.isEmpty() ? "" : ", language " + stats.language));
            listener.onFinal(said);
        }
    }

    /** Audio focus and the mute that keep the TV quiet while the microphone is open. Main thread. */
    private final class Quiet {
        private final AudioManager audioManager = context.getSystemService(AudioManager.class);
        private AudioFocusRequest focus;
        private boolean muted;

        /**
         * Pauses what's playing, like Google's assistant: the remote's mic otherwise hears the show
         * and sends its dialogue as the request.
         */
        void begin() {
            focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    .build();
            audioManager.requestAudioFocus(focus);
        }

        /**
         * Silences apps that ignore audio focus (CloudStream keeps playing). Muting is local on this
         * box (no HDMI-CEC volume) and every TV stream shares the media volume, so it happens only
         * while something still plays, and the flag saved first lets restoreMuteIfNeeded undo it if
         * the process dies before end().
         */
        void mute() {
            if (focus == null || muted || !audioManager.isMusicActive()
                    || audioManager.isStreamMute(AudioManager.STREAM_MUSIC)) {
                return;
            }
            AgentPrefs.setVoiceMuted(context, true);
            muteOwner = this;
            muted = true;
            audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0);
        }

        /** Lets the paused or muted show play again. */
        void end() {
            if (muted) {
                muted = false;
                audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0);
                AgentPrefs.setVoiceMuted(context, false);
            }
            if (muteOwner == this) {
                muteOwner = null;
            }
            if (focus != null) {
                audioManager.abandonAudioFocusRequest(focus);
                focus = null;
            }
        }
    }

    /**
     * What both recognizer paths share: focus and mute, the remote's microphone on its own thread,
     * the chime skip, the noise gate, and the timers for no speech, maximum length and a dead mic.
     */
    private abstract class Capture implements Engine {
        final String language;
        final long noSpeechMs, maxMs;
        /** Records for exactly maxMs, with no end at a pause (Settings > Test voice). */
        final boolean fixed;
        /** Audio dropped after the microphone opens: the chime, and the TV before it is muted. */
        final long skipMs;
        final Quiet quiet = new Quiet();
        final VoiceText.Gate gate = new VoiceText.Gate();
        final long startedAt = SystemClock.elapsedRealtime();
        long endedAt;
        AudioRecord record;
        volatile boolean capturing, closed, ended, heard;
        volatile long lastVoiceAt;
        private boolean gotAudio;

        final Runnable noSpeechTask = this::noSpeech;
        final Runnable maxListenTask = this::timeUp;
        final Runnable muteTask = () -> {
            if (!closed && !ended) {
                quiet.mute();
            }
        };
        private final Runnable watchdog = () -> {
            if (!gotAudio && !closed && !ended) {
                Log.w(TAG, "No audio from the microphone in " + MIC_TIMEOUT_MS + " ms");
                fail(SpeechRecognizer.ERROR_AUDIO);
            }
        };

        Capture(String language, long noSpeechMs, long maxMs, boolean fixed, long skipMs) {
            this.language = language;
            this.noSpeechMs = noSpeechMs;
            this.maxMs = maxMs;
            this.fixed = fixed;
            this.skipMs = skipMs;
        }

        /** Nobody spoke within noSpeechMs. */
        abstract void noSpeech();

        /** maxMs reached. */
        abstract void timeUp();

        abstract void fail(int error);

        /** A chunk after the skip; on the microphone thread. */
        abstract void audio(byte[] chunk, int length);

        /** A chunk loud enough to be speech; on the microphone thread. */
        abstract void voiced(long now);

        /** The microphone thread is ending. */
        void micClosed() {
        }

        /** Opens the remote's microphone and reads it on its own thread; false when it can't open. */
        boolean openMic() {
            AudioRecord mic;
            try {
                int buffer = Math.max(AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT), CHUNK * 10);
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
            main.postDelayed(watchdog, MIC_TIMEOUT_MS);
            new Thread(() -> recordLoop(mic), "VoiceInput-mic").start();
            return true;
        }

        /** Reads the microphone in 100 ms chunks; whatever consumes them can't block it. */
        private void recordLoop(AudioRecord mic) {
            try {
                if (!capturing) {
                    return; // closed before this thread ran: don't flash the microphone indicator
                }
                mic.startRecording();
                long firstAt = -1;
                long lastLevel = 0;
                while (capturing) {
                    byte[] chunk = new byte[CHUNK];
                    int read = mic.read(chunk, 0, CHUNK);
                    if (read <= 0) {
                        break;
                    }
                    long now = SystemClock.elapsedRealtime();
                    if (firstAt < 0) {
                        firstAt = now;
                        main.post(this::firstAudio);
                    }
                    if (now - firstAt < skipMs) {
                        continue; // the chime, and the TV before it is muted
                    }
                    audio(chunk, read);
                    float level = VoiceText.level(chunk, 0, read);
                    if (gate.feed(level, now)) {
                        voiced(now);
                    }
                    if (now - lastLevel >= 80) {
                        lastLevel = now;
                        main.post(() -> {
                            if (session == this && !closed) {
                                listener.onLevel(level);
                            }
                        });
                    }
                }
            } catch (RuntimeException e) {
                // stopped under us, or the microphone failed: see below
            } finally {
                mic.release(); // here, not in close(), so it can't happen in the middle of a read
                micClosed();
                if (capturing) {
                    main.post(this::micFailed);
                }
            }
        }

        private void firstAudio() {
            if (session != this || closed || ended) {
                return;
            }
            gotAudio = true;
            main.removeCallbacks(watchdog);
            stats.micMs = SystemClock.elapsedRealtime() - startedAt;
            Log.i(TAG, stats.recognizer + ": microphone open after " + stats.micMs + " ms");
            listener.onListening();
            main.postDelayed(noSpeechTask, noSpeechMs);
            main.postDelayed(muteTask, skipMs > 0 ? skipMs : MUTE_MS);
        }

        private void micFailed() {
            if (closed || ended) {
                return;
            }
            Log.w(TAG, "The microphone stopped delivering audio");
            if (heard) {
                endAudio();
            } else {
                fail(SpeechRecognizer.ERROR_AUDIO);
            }
        }

        void speechStarted() {
            if (stats.speechMs < 0) {
                stats.speechMs = SystemClock.elapsedRealtime() - startedAt;
                Log.i(TAG, "Speech after " + stats.speechMs + " ms");
            }
        }

        /** Records the end of the turn in the stats and the log. */
        void turnEnded() {
            endedAt = SystemClock.elapsedRealtime();
            stats.endMs = endedAt - startedAt;
            stats.floor = gate.floor();
            stats.threshold = gate.threshold();
            Log.i(TAG, String.format(Locale.ROOT, "Turn ended after %d ms: floor %.2f, threshold %.2f,"
                    + " %d loud chunks", stats.endMs, stats.floor, stats.threshold, gate.loudChunks()));
        }

        void cancelTimers() {
            main.removeCallbacks(noSpeechTask);
            main.removeCallbacks(maxListenTask);
            main.removeCallbacks(muteTask);
            main.removeCallbacks(watchdog);
        }

        void stopMic() {
            capturing = false;
            if (record != null) {
                try {
                    record.stop(); // ends the read loop, which releases it
                } catch (RuntimeException e) {
                    // never started, or already released
                }
            }
        }
    }

    private final class Session extends Capture implements RecognitionListener {

        /** Chunks recorded by the mic, waiting to be sent to the current recognizer segment. */
        private LinkedBlockingQueue<byte[]> audio = new LinkedBlockingQueue<>();
        private SpeechRecognizer recognizer;
        private ParcelFileDescriptor pipeRead;
        private boolean segmentActive;
        private boolean queueSwapped;
        private boolean silenceRunning;
        private long segmentStartedAt;
        /** Completed recognizer segments, and the live partial of the current one. */
        private final StringBuilder doneText = new StringBuilder();
        private String partialText = "";

        /** Ends the turn only after END_SILENCE_MS of quiet, so pauses in a paragraph are kept. */
        private final Runnable silenceTick = new Runnable() {
            @Override
            public void run() {
                if (closed || ended) {
                    return;
                }
                if (heard && !fixed && SystemClock.elapsedRealtime() - lastVoiceAt >= END_SILENCE_MS) {
                    beginEnd(false);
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

        Session(String language, long noSpeechMs, long maxMs, boolean fixed, long skipMs) {
            super(language, noSpeechMs, maxMs, fixed, skipMs);
        }

        @Override
        public void start() {
            listener.onPreparing();
            quiet.begin();
            recognizer = createRecognizer();
            if (recognizer == null) {
                finish(SpeechRecognizer.ERROR_CLIENT);
                return;
            }
            recognizer.setRecognitionListener(this);
            if (Build.VERSION.SDK_INT >= 33 && openMic()) {
                main.postDelayed(maxListenTask, maxMs);
                startSegment();
            } else {
                recognizer.startListening(intent(null));
            }
        }

        @Override
        void noSpeech() {
            if (!heard) {
                beginEnd(false);
            }
        }

        @Override
        void timeUp() {
            beginEnd(false);
        }

        @Override
        void fail(int error) {
            finish(error);
        }

        @Override
        void audio(byte[] chunk, int length) {
            offerAudio(length == CHUNK ? chunk : Arrays.copyOf(chunk, length));
        }

        @Override
        void voiced(long now) {
            if (heard) {
                lastVoiceAt = now;
            }
        }

        @Override
        void micClosed() {
            offerAudio(END);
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

        /** Starts one recognizer segment reading the current audio queue through a fresh pipe. */
        private void startSegment() {
            if (closed || ended) {
                return;
            }
            partialText = "";
            queueSwapped = false;
            segmentActive = true;
            segmentStartedAt = SystemClock.elapsedRealtime();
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

        /** Done: ends the turn now. */
        @Override
        public void endAudio() {
            beginEnd(true);
        }

        /** Ends the turn: Done (user), max length, no speech, or the silence timeout. */
        private void beginEnd(boolean user) {
            if (closed || ended) {
                return;
            }
            ended = true;
            cancelTimers();
            main.removeCallbacks(silenceTick);
            quiet.end();
            turnEnded();
            listener.onEndOfSpeech();
            if (record == null) {
                if (recognizer != null && !closed) {
                    recognizer.stopListening();
                }
                return;
            }
            stopMic();
            if (!segmentActive) {
                finishText(joined());
                return;
            }
            main.postDelayed(resultTimeout, user && joined().isEmpty() ? LATE_RESULT_WAIT_MS : RESULT_WAIT_MS);
        }

        private String joined() {
            String first = doneText.toString().trim();
            String second = partialText == null ? "" : partialText.trim();
            if (first.isEmpty()) {
                return second;
            }
            return second.isEmpty() ? first : first + " " + second;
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
            deliver(said, endedAt);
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
            quiet.end();
            cancelTimers();
            main.removeCallbacks(silenceTick);
            main.removeCallbacks(resultTimeout);
            offerAudio(END);
            stopMic();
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
                markHeard();
                listener.onHearing();
            }
        }

        private void markHeard() {
            heard = true;
            lastVoiceAt = SystemClock.elapsedRealtime();
            speechStarted();
            main.removeCallbacks(noSpeechTask);
            if (!silenceRunning) {
                silenceRunning = true;
                main.postDelayed(silenceTick, 100);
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
                beginEnd(false);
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
            boolean quietGiveUp = error == SpeechRecognizer.ERROR_NO_MATCH
                    || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT;
            if (!ended && !heard && text.isEmpty() && quietGiveUp && capturing
                    && SystemClock.elapsedRealtime() - segmentStartedAt >= 1000) {
                // Google gives up after a few quiet seconds; our own no-speech timer decides instead,
                // so a 25 s live window really waits 25 s.
                segmentActive = false;
                if (!queueSwapped) {
                    swapQueue();
                    queueSwapped = true;
                }
                main.post(this::startSegment); // once the recognizer has settled after its error
                return;
            }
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
            if (SystemClock.elapsedRealtime() - startedAt >= maxMs) {
                beginEnd(false);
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
                markHeard();
                partialText = text;
                listener.onPartial(joined());
            }
        }

        @Override
        public void onEvent(int eventType, Bundle params) {
        }
    }

    /**
     * Records locally, ends after CLOUD_SILENCE_MS of quiet and uploads a WAV to Groq Whisper,
     * Deepgram Nova-3, Gemini or Sarvam Saaras. No on-device recognizer model loads, so speech is
     * heard from the first word and long paragraphs are not split by Google's endpointer.
     */
    private final class CloudSession extends Capture {

        private final String recognizer;
        private final ByteArrayOutputStream pcm = new ByteArrayOutputStream(64 * 1024);
        private boolean silenceRunning;
        /** Names Saaras v4 should expect, gathered while the user speaks. */
        private volatile List<String> terms;

        private final Runnable silenceTick = new Runnable() {
            @Override
            public void run() {
                if (closed || ended) {
                    return;
                }
                if (heard && !fixed && SystemClock.elapsedRealtime() - lastVoiceAt >= CLOUD_SILENCE_MS) {
                    beginEnd();
                    return;
                }
                main.postDelayed(this, 100);
            }
        };

        CloudSession(String recognizer, String language, long noSpeechMs, long maxMs, boolean fixed, long skipMs) {
            super(language, noSpeechMs, maxMs, fixed, skipMs);
            this.recognizer = recognizer;
        }

        @Override
        public void start() {
            listener.onPreparing();
            quiet.begin();
            if (!openMic()) {
                finish(SpeechRecognizer.ERROR_AUDIO);
                return;
            }
            main.postDelayed(maxListenTask, maxMs);
            if (usesKeyterms()) {
                Context app = context.getApplicationContext();
                new Thread(() -> terms = keyterms(app), "VoiceInput-keyterms").start();
            }
        }

        private boolean usesKeyterms() {
            return AgentPrefs.RECOGNIZER_SARVAM.equals(recognizer)
                    && "saaras:v4".equals(AgentPrefs.speechModel(context, recognizer));
        }

        @Override
        void noSpeech() {
            if (!heard) {
                finish(SpeechRecognizer.ERROR_NO_MATCH);
            }
        }

        @Override
        void timeUp() {
            beginEnd();
        }

        @Override
        void fail(int error) {
            finish(error);
        }

        @Override
        void audio(byte[] chunk, int length) {
            synchronized (pcm) {
                pcm.write(chunk, 0, length);
            }
        }

        @Override
        void voiced(long now) {
            lastVoiceAt = now;
            if (!heard && gate.burst()) {
                main.post(this::heardNow);
            }
        }

        private void heardNow() {
            if (session != this || closed || ended || heard) {
                return;
            }
            heard = true;
            speechStarted();
            main.removeCallbacks(noSpeechTask);
            if (!silenceRunning) {
                silenceRunning = true;
                main.postDelayed(silenceTick, 100);
            }
            listener.onHearing();
        }

        private void beginEnd() {
            if (closed || ended) {
                return;
            }
            ended = true;
            cancelTimers();
            main.removeCallbacks(silenceTick);
            quiet.end();
            turnEnded();
            listener.onEndOfSpeech();
            stopMic();
            byte[] raw;
            synchronized (pcm) {
                raw = pcm.toByteArray();
            }
            if (raw.length < CHUNK * 2 || gate.loudChunks() < 3) {
                finish(SpeechRecognizer.ERROR_NO_MATCH); // nothing worth an upload, nor a made-up transcript
                return;
            }
            String key = AgentPrefs.speechApiKey(context, recognizer).trim();
            if (key.isEmpty()) {
                finishError("Add the " + AgentPrefs.recognizerName(recognizer)
                        + " API key in TV Home Settings > Assistant");
                return;
            }
            String provider = recognizer;
            String model = AgentPrefs.speechModel(context, provider);
            List<String> known = terms;
            boolean wantTerms = usesKeyterms();
            Context app = context.getApplicationContext();
            new Thread(() -> {
                try {
                    String text;
                    String heardLanguage = "";
                    if (AgentPrefs.RECOGNIZER_SARVAM.equals(provider)) {
                        List<String> names = known != null || !wantTerms ? known : keyterms(app);
                        String[] result = sarvamPieces(raw, key, model, language, names);
                        text = result[0];
                        heardLanguage = result[1];
                    } else if (AgentPrefs.RECOGNIZER_GROQ.equals(provider)) {
                        text = groq(wav(raw), key, model);
                    } else if (AgentPrefs.RECOGNIZER_GEMINI.equals(provider)) {
                        text = gemini(wav(raw), key, model);
                    } else {
                        text = deepgram(wav(raw), key, language);
                    }
                    String spoken = heardLanguage;
                    Log.i(TAG, AgentPrefs.recognizerName(provider) + ": uploaded " + raw.length / 1024
                            + " KB, answer after " + (SystemClock.elapsedRealtime() - endedAt) + " ms");
                    main.post(() -> {
                        if (!closed && !spoken.isEmpty()) {
                            detectedLanguage = spoken;
                            detectedAt = SystemClock.elapsedRealtime();
                            stats.language = spoken;
                        }
                        finishText(text);
                    });
                } catch (CloudError e) {
                    main.post(() -> finishError(e.getMessage()));
                } catch (SocketTimeoutException e) {
                    main.post(() -> finishError(AgentPrefs.recognizerName(provider)
                            + " didn't answer in time. Try again, or type below"));
                } catch (IOException e) {
                    main.post(() -> finishError(AgentPrefs.recognizerName(provider)
                            + " speech needs the internet. Check the connection, or type below"));
                }
            }, "VoiceInput-cloud").start();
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
            deliver(said, endedAt);
        }

        private void finishError(String message) {
            if (closed) {
                return;
            }
            Log.w(TAG, message);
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
            quiet.end();
            cancelTimers();
            main.removeCallbacks(silenceTick);
            stopMic();
        }
    }

    private static final class CloudError extends Exception {
        final int status;

        CloudError(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    /** Up to 50 names Saaras v4 should expect: the assistant's name, favourite and Tamil channels, apps. */
    private static synchronized List<String> keyterms(Context context) {
        long now = SystemClock.elapsedRealtime();
        if (keytermCache != null && now - keytermsAt < KEYTERMS_MS) {
            return keytermCache;
        }
        Map<String, String> terms = new LinkedHashMap<>();
        String name = AgentPrefs.assistantName(context);
        if (!name.equals(AgentPrefs.DEFAULT_NAME)) {
            addTerm(terms, name);
        }
        try {
            for (Channel channel : FavouriteChannels.channels(context)) {
                addTerm(terms, channel.name);
            }
        } catch (RuntimeException e) {
            // no channel list
        }
        for (String channel : TAMIL_CHANNELS) {
            addTerm(terms, channel);
        }
        try {
            for (AppEntry app : new AppStore(context).load("most")) {
                addTerm(terms, app.label);
            }
        } catch (RuntimeException e) {
            // no app list
        }
        List<String> list = new ArrayList<>(terms.values());
        keytermCache = list.size() > 50 ? new ArrayList<>(list.subList(0, 50)) : list;
        keytermsAt = now;
        return keytermCache;
    }

    private static void addTerm(Map<String, String> terms, String term) {
        String t = term == null ? "" : term.trim();
        if (!t.isEmpty() && t.length() <= 64) {
            terms.putIfAbsent(t.toLowerCase(Locale.ROOT), t);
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

    /**
     * Sarvam's REST endpoint takes up to 30 s a clip. A longer turn is cut at quiet moments into
     * near-equal pieces that upload at the same time; quiet pieces are skipped, and a piece that
     * fails costs only its own words. Returns {transcript, language of the longest piece}.
     */
    private static String[] sarvamPieces(byte[] raw, String key, String model, String language,
            List<String> keyterms) throws IOException, CloudError {
        int[] cuts = VoiceText.cuts(raw, raw.length, SARVAM_PIECE_BYTES, CHUNK, SARVAM_SLACK_BYTES);
        int n = cuts.length - 1;
        String code = sarvamLanguage(language);
        String[][] results = new String[n][];
        Exception[] errors = new Exception[n];
        Thread[] threads = new Thread[n];
        for (int i = 0; i < n; i++) {
            int from = cuts[i];
            int to = cuts[i + 1];
            int index = i;
            if (n > 1 && VoiceText.loudWindows(raw, from, to, CHUNK) < 3) {
                continue;
            }
            Runnable job = () -> {
                try {
                    results[index] = sarvam(wav(Arrays.copyOfRange(raw, from, to)), key, model, code, keyterms);
                } catch (IOException | CloudError e) {
                    errors[index] = e;
                }
            };
            if (n == 1) {
                job.run();
            } else {
                threads[i] = new Thread(job, "VoiceInput-sarvam-" + i);
                threads[i].start();
            }
        }
        for (Thread thread : threads) {
            if (thread != null) {
                try {
                    thread.join();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted");
                }
            }
        }
        StringBuilder said = new StringBuilder();
        String spoken = "";
        int longest = 0;
        Exception failure = null;
        for (int i = 0; i < n; i++) {
            if (results[i] == null) {
                if (failure == null) {
                    failure = errors[i];
                }
                continue;
            }
            String part = results[i][0];
            if (part.length() > longest) {
                longest = part.length();
                spoken = results[i][1];
            }
            if (!part.isEmpty()) {
                if (said.length() > 0) {
                    said.append(' ');
                }
                said.append(part);
            }
        }
        if (n > 1) {
            Log.i(TAG, "Sarvam: " + n + " pieces" + (failure != null ? ", some failed" : ""));
        }
        if (said.length() == 0 && failure != null) {
            if (failure instanceof CloudError) {
                throw (CloudError) failure;
            }
            throw (IOException) failure;
        }
        return new String[]{said.toString(), spoken};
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
     * English words stay English. Auto language detection handles mid-sentence code-switching, and
     * keyterms (v4 only) bias it towards channel and app names. Returns {transcript, language code}.
     */
    private static String[] sarvam(byte[] wave, String key, String model, String language, List<String> keyterms)
            throws IOException, CloudError {
        String boundary = "----TVHome" + System.nanoTime();
        ByteArrayOutputStream body = new ByteArrayOutputStream(wave.length + 2048);
        String name = model == null || model.isEmpty() ? "saaras:v4" : model;
        write(body, ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\n"
                + name + "\r\n").getBytes(StandardCharsets.UTF_8));
        write(body, ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"mode\"\r\n\r\n"
                + "codemix\r\n").getBytes(StandardCharsets.UTF_8));
        write(body, ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"language_code\"\r\n\r\n"
                + language + "\r\n").getBytes(StandardCharsets.UTF_8));
        if (keyterms != null && !keyterms.isEmpty() && "saaras:v4".equals(name)) {
            write(body, ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"keyterms\"\r\n\r\n"
                    + new JSONArray(keyterms) + "\r\n").getBytes(StandardCharsets.UTF_8));
        }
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
            JSONObject json = new JSONObject(text);
            String spoken = json.isNull("language_code") ? "" : json.optString("language_code", "");
            return new String[]{json.optString("transcript", "").trim(), spoken};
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
}
