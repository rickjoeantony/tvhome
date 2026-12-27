package dev.tvhome;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.speech.SpeechRecognizer;
import android.text.InputType;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The assistant panel the remote's voice button opens: a translucent screen with one card over
 * whatever is playing, at the bottom, the top or as a tall panel on the right (Personalise). The
 * card has a voice orb, the assistant's name, recent turns, the live transcript or the reply, the
 * agent's steps, and a row with a text field, Speak and Stop. Starts listening at once when opened
 * with voice=true, unless the user turned that off.
 *
 * A request goes to AgentLoop. When TV Home's AgentService is on, the panel closes so the tools act
 * on the app underneath and the service's overlay shows progress; otherwise the panel stays and
 * shows it. AgentLoop also opens the panel with confirm=true to ask a yes/no for a risky tool.
 */
public class AssistantActivity extends Activity {

    static final String EXTRA_VOICE = "voice";
    static final String EXTRA_CONFIRM = "confirm";
    /** AgentLoop's ask_user: show and speak its question, then listen for the answer. */
    static final String EXTRA_ASK = "ask";
    static final String EXTRA_LIVE = "live_followup";
    static final String EXTRA_REQUEST = "request";
    /** How long an automatic live follow-up waits for speech before closing the session. */
    private static final long LIVE_IDLE_MS = 25000;
    /** A live handoff whose reply never starts to sound waits this long before listening anyway. */
    private static final long LIVE_START_WAIT_MS = 15000;
    static final int VOICE_IDLE = 0, VOICE_PREPARING = 1, VOICE_LISTENING = 2, VOICE_HEARING = 3;
    /** Orb looks beyond the voice states. */
    private static final int ORB_WORKING = 4, ORB_ERROR = 5;

    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private static final int MIC_REQUEST = 1;
    private static final int CONTROL_DP = 52;
    /** The card keeps this far from the top and bottom of the screen (TV safe area). */
    private static final int SAFE_Y_DP = 27;
    /** Buttons follow the Corner radius setting up to this; the text field stays a pill. */
    private static final int BUTTON_RADIUS_DP = 16;
    private static final String PROMPT = "Ask for a channel, an app or a show";
    private static final String READY_HINT = "Press OK on Speak to talk, or type below";
    private static final int CHIME_RATE = 22050;
    private static final short[] CHIME = chimeSamples();

    /** The open panel, so a run's progress can be drawn into it; null when it's closed. */
    private static AssistantActivity current;

    /** True while the assistant panel is on screen; the idle bubble hides behind it. */
    static boolean panelShowing() {
        AssistantActivity panel = current;
        return panel != null && panel.visible && !panel.isFinishing();
    }

    private final Runnable onConfirmChanged = this::confirmChanged;
    private final Runnable fit = this::fit;
    private Theme theme;
    /** The card's fill, and error text that reads on it. */
    private int fill;
    private int errorColour;
    private float dp;
    private float textScale;
    /** The tall panel on the right rather than a wide one at the bottom or top. */
    private boolean side;
    private String name;
    /** What the panel was drawn with (look()). */
    private String look;
    /** Width of the YOU / name labels in front of turns, so their text lines up. */
    private int labelWidth;
    private LinearLayout panel;
    private GradientDrawable cardBackground;
    private Orb orb;
    private LinearLayout conversation;
    private LinearLayout requestRow;
    private TextView requestText;
    private View divider;
    private TextView transcript;
    private TextView hint;
    private LinearLayout steps;
    /** The step running now: the last row in steps, and its label. Null between runs. */
    private LinearLayout liveRow;
    private TextView liveStep;
    private LinearLayout confirmRow;
    private TextView noButton;
    private LinearLayout fieldPill;
    private EditText field;
    private TextView speakButton;
    private TextView newChatButton;
    private TextView stopButton;

    private boolean motion;
    private boolean listening;
    private boolean working;
    private boolean visible;
    /** Opened only to ask a confirm: close again once it's answered. */
    private boolean confirmOnly;
    /** This panel is the automatic next listening turn of Live conversation mode. */
    private boolean liveFollowUp;
    private boolean listenAfterPermission;
    /** The request being submitted was spoken, not typed: only spoken ones continue Live conversation. */
    private boolean spoken;
    /** This panel closed to let a run work: the live handoff that run arms is not this panel's to cancel. */
    private boolean submitted;
    private int voice = VOICE_IDLE;
    /** The transcript shows the user's words, not "Speak now" or a prompt. */
    private boolean heard;
    /** The request on screen, and the finished turns shown above it. */
    private String request;
    private List<String[]> earlier = new ArrayList<>();

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        VoiceInput.restoreMuteIfNeeded(this);
        current = this;
        dp = getResources().getDisplayMetrics().density;
        theme = AgentPrefs.theme(this);
        fill = AgentPrefs.panelColour(this, theme);
        errorColour = AgentPrefs.errorText(theme, fill);
        textScale = AgentPrefs.textScale(this);
        side = AgentPrefs.SIDE.equals(AgentPrefs.panelPosition(this));
        name = AgentPrefs.assistantName(this);
        look = look(this);
        motion = !Prefs.reducedMotion(this);
        // Pan rather than resize: the TV keyboard covers the bottom, where the text field is.
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        setContentView(build());
        AgentLoop loop = AgentLoop.get(this);
        loop.setConfirmListener(onConfirmChanged);
        earlier = loop.recentTurns();
        showTurns();
        showPrompt();
        idle(READY_HINT);

        Intent intent = getIntent();
        confirmOnly = intent.getBooleanExtra(EXTRA_CONFIRM, false);
        liveFollowUp = intent.getBooleanExtra(EXTRA_LIVE, false);
        String asked = takeRequest(intent);
        if (confirmOnly) {
            showConfirm();
        } else if (intent.getBooleanExtra(EXTRA_ASK, false)) {
            showQuestion();
        } else if (asked != null) {
            submit(asked);
        } else if (wantsVoice(intent)) {
            takeFocus(speakButton);
            if (liveFollowUp || AgentPrefs.listenOnOpen(this)) {
                startListening();
            }
        } else {
            takeFocus(field);
        }
    }

    /**
     * Focuses view. In onCreate the panel isn't attached yet and Android 14 won't focus a detached
     * view, so it tries again once it is.
     */
    private static void takeFocus(View view) {
        if (!view.requestFocus()) {
            view.post(view::requestFocus);
        }
    }

    /** The voice button pressed again, or a confirm while the panel is up. */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (!look.equals(look(this)) && !working && confirmRow.getVisibility() != View.VISIBLE) {
            recreate(); // Settings changed the look since this was drawn; onCreate reads the intent
            return;
        }
        liveFollowUp = intent.getBooleanExtra(EXTRA_LIVE, false);
        String asked = takeRequest(intent);
        if (intent.getBooleanExtra(EXTRA_CONFIRM, false)) {
            showConfirm();
        } else if (intent.getBooleanExtra(EXTRA_ASK, false)) {
            showQuestion();
        } else if (asked != null) {
            submit(asked);
        } else if (wantsVoice(intent)) {
            voiceKey();
        }
    }

    /** A request handed over by Home's suggestion chips; removed so a recreate doesn't run it twice. */
    private static String takeRequest(Intent intent) {
        String request = intent.getStringExtra(EXTRA_REQUEST);
        intent.removeExtra(EXTRA_REQUEST);
        return request == null || request.trim().isEmpty() ? null : request.trim();
    }

    private static boolean wantsVoice(Intent intent) {
        return intent.getBooleanExtra(EXTRA_VOICE, false) || Intent.ACTION_ASSIST.equals(intent.getAction())
                || Intent.ACTION_VOICE_COMMAND.equals(intent.getAction());
    }

    /** Everything the panel is drawn from, so a panel kept alive notices a change in Settings. */
    private static String look(Context c) {
        return Prefs.themeId(c) + Prefs.accentOverride(c) + Prefs.cornerRadiusOverride(c)
                + Prefs.translucentPanels(c) + Prefs.reducedMotion(c) + AgentPrefs.assistantName(c)
                + AgentPrefs.panelPosition(c) + AgentPrefs.panelStyle(c) + AgentPrefs.textScale(c)
                + AgentPrefs.accent(c) + AgentPrefs.showEarlierTurns(c) + AgentPrefs.model(c, AgentPrefs.provider(c));
    }

    @Override
    protected void onStart() {
        super.onStart();
        visible = true;
    }

    @Override
    protected void onResume() {
        super.onResume();
        AgentLoop.get(this).prepareSpeech(); // voice replies start with the text
        Relay.cancelHandoff();
        AgentOverlay overlay = Relay.overlay();
        if (overlay != null) {
            overlay.hide(); // it would sit on top of this panel
        }
        AgentService.refreshBubble(); // hidden while the panel is up
    }

    @Override
    protected void onStop() {
        visible = false;
        AgentLoop.get(this).resume(); // a run paused while the panel was up goes on
        if (listening) {
            cancelListening();
            if (!heard) {
                showPrompt();
            }
            idle(READY_HINT);
        }
        if (!submitted) {
            Relay.cancelHandoff();
        }
        AgentService.refreshBubble(); // back to the idle circle when closed
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        cancelListening();
        AgentLoop loop = AgentLoop.get(this);
        if (confirmRow.getVisibility() == View.VISIBLE) {
            loop.answerConfirm(false);
        }
        if (loop.confirmListener() == onConfirmChanged) {
            loop.setConfirmListener(null);
        }
        if (current == this) {
            current = null;
        }
        if (!submitted) {
            Relay.cancelHandoff();
        }
        AgentService.refreshBubble();
        super.onDestroy();
    }

    /** BACK says no to a confirm; otherwise it stops listening, any run and the reply, and closes. */
    @Override
    public void onBackPressed() {
        if (confirmRow.getVisibility() == View.VISIBLE) {
            answer(false);
            return;
        }
        if (listening) {
            cancelListening();
        }
        AgentLoop loop = AgentLoop.get(this);
        if (working) {
            loop.cancel();
        }
        loop.answerQuestion(""); // a waiting ask_user hears that the user closed it
        loop.stopSpeaking();
        Relay.cancelHandoff();
        finish();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        // The assistant key, when AgentService isn't there to catch it.
        if (AgentPrefs.isAssistantKey(this, keyCode)) {
            if (event.getRepeatCount() == 0) {
                voiceKey();
            }
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        if (requestCode != MIC_REQUEST) {
            return;
        }
        boolean granted = results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED;
        boolean listen = listenAfterPermission;
        listenAfterPermission = false;
        if (granted && listen) {
            startListening();
        } else if (!granted) {
            idle("Allow the microphone for TV Home to talk, or type your request");
            field.requestFocus();
        }
    }

    // --- Listening -------------------------------------------------------------------------------

    /**
     * The voice key or Speak: starts listening, or while listening ends the turn and sends what was
     * said, as Google's assistant does. Ignored while the microphone is still opening.
     */
    private void voiceKey() {
        if (!listening) {
            startListening();
        } else if (voice != VOICE_PREPARING) {
            voiceInput.stop();
        }
    }

    private void startListening() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            listenAfterPermission = true;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, MIC_REQUEST);
            return;
        }
        Relay.cancelHandoff(); // a pending live turn must not reopen over this one
        AgentLoop loop = AgentLoop.get(this);
        // A run still going waits rather than press keys on this panel; a new request or Stop
        // cancels it, closing the panel lets it go on.
        loop.pause();
        if (loop.pendingConfirm() != null) {
            loop.answerConfirm(false);
        }
        loop.stopSpeaking();
        loop.prepareSpeech(); // TTS is ready before the reply arrives
        hideKeyboard();
        confirmOnly = false;
        confirmRow.setVisibility(View.GONE);
        cancelListening();
        String problem = voiceInput.problem();
        if (problem != null) {
            idle(problem);
            takeFocus(field);
            return;
        }
        earlier = loop.recentTurns();
        request = null;
        working = false;
        showTurns();
        showRequest(false);
        clearSteps();
        listening = true;
        long noSpeech = liveFollowUp && AgentPrefs.liveConversation(this)
                ? LIVE_IDLE_MS : VoiceInput.NO_SPEECH_MS;
        voiceInput.start(AgentPrefs.speechLanguage(this), noSpeech); // reports PREPARING at once
        String running = loop.runningRequest();
        if (running != null && loop.pendingQuestion() == null) {
            status("Paused: " + quoted(running));
        }
    }

    /** Ends the session without callbacks, so a late event from it can't reach the next one. */
    private void cancelListening() {
        listening = false;
        voiceInput.cancel();
    }

    private final VoiceInput voiceInput = new VoiceInput(this, new VoiceInput.Listener() {
        @Override
        public void onPreparing() {
            if (listening) {
                voiceState(VOICE_PREPARING);
            }
        }

        @Override
        public void onListening() {
            if (listening) {
                voiceState(VOICE_LISTENING);
            }
        }

        @Override
        public void onHearing() {
            if (listening && voice != VOICE_HEARING) {
                voiceState(VOICE_HEARING);
            }
        }

        @Override
        public void onLevel(float level) {
            if (listening) {
                voiceLevel(level);
            }
        }

        @Override
        public void onPartial(String text) {
            if (listening) {
                if (voice != VOICE_HEARING) {
                    voiceState(VOICE_HEARING); // words before the start of speech
                }
                heard = true;
                setTranscript(text, theme.text, 26);
            }
        }

        @Override
        public void onEndOfSpeech() {
            if (listening) {
                voiceState(VOICE_IDLE);
            }
        }

        @Override
        public void onFinal(String text) {
            if (!listening) {
                return;
            }
            listening = false;
            setTranscript(text, theme.text, 26);
            spoken = true;
            submit(text);
        }

        @Override
        public void onError(int error) {
            if (!listening) {
                return;
            }
            listening = false;
            if (liveFollowUp && AgentPrefs.liveConversation(AssistantActivity.this)
                    && (error == SpeechRecognizer.ERROR_NO_MATCH
                    || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)) {
                finish(); // 25 s of quiet ends Live conversation mode
                return;
            }
            if (!heard) {
                showPrompt();
            }
            idle(speechError(error));
        }

        @Override
        public void onErrorText(String message) {
            if (!listening) {
                return;
            }
            listening = false;
            if (!heard) {
                showPrompt();
            }
            idle(message);
        }
    });

    private static String speechError(int error) {
        switch (error) {
            case SpeechRecognizer.ERROR_NO_MATCH:
            case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                return "I didn't catch that. Press OK on Speak to try again";
            case SpeechRecognizer.ERROR_NETWORK:
            case SpeechRecognizer.ERROR_NETWORK_TIMEOUT:
                return "Voice input needs the internet. Check the connection, or type below";
            case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                return "TV Home can't use the microphone. Type your request below";
            case SpeechRecognizer.ERROR_AUDIO:
                return "The remote's microphone didn't respond. Press the voice button again, or type below";
            case SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED:
            case SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE:
                return "Voice input in this language isn't installed on this TV. Choose Sarvam in"
                        + " TV Home Settings > Assistant, or another speech language";
            case SpeechRecognizer.ERROR_SERVER_DISCONNECTED:
            case SpeechRecognizer.ERROR_RECOGNIZER_BUSY:
                return "The TV's speech service restarted. Press OK on Speak to try again";
            case SpeechRecognizer.ERROR_TOO_MANY_REQUESTS:
                return "Too many voice requests in a row. Wait a moment, then try again";
            default:
                return "Voice input failed. Press OK on Speak to try again, or type below";
        }
    }

    /**
     * Every voice change on the panel goes through here: the orb, the card's ring, Speak and the
     * words. PREPARING: mic opening, not ready, say nothing yet. LISTENING: speak now. HEARING:
     * speech detected. IDLE: the microphone is closed, or closing with the last words on their way.
     */
    private void voiceState(int state) {
        int was = voice;
        voice = state;
        boolean live = state == VOICE_LISTENING || state == VOICE_HEARING;
        // After speech ends the result is still coming: the orb spins until it arrives.
        orb.setMode(state != VOICE_IDLE ? state : listening || working ? ORB_WORKING : VOICE_IDLE);
        cardBackground.setStroke(px(live ? 2 : 1), live ? theme.accent : theme.outline);
        speakLook(state);
        if (state != VOICE_IDLE) {
            stopButton.setText("Stop");
        }
        switch (state) {
            case VOICE_PREPARING:
                heard = false;
                setTranscript("Getting ready…", theme.textSecondary, 26);
                hint.setText(AgentPrefs.listenChime(this) ? "Opening the microphone. Speak after the chime"
                        : "Opening the microphone. Speak when it says Speak now");
                break;
            case VOICE_LISTENING:
                if (!heard) {
                    setTranscript("Speak now", theme.accentText, 26);
                }
                String asked = AgentLoop.get(this).pendingQuestion();
                hint.setText(asked != null ? "Answering: " + asked : PROMPT);
                if (was != VOICE_LISTENING && was != VOICE_HEARING && AgentPrefs.listenChime(this)) {
                    chime();
                }
                break;
            case VOICE_HEARING:
                if (!heard) {
                    setTranscript("…", theme.text, 26);
                }
                hint.setText("Listening. Pause when you're done");
                break;
            default:
                if (listening && was == VOICE_HEARING) {
                    hint.setText("Got it");
                }
        }
        refit();
    }

    /** 0..1 loudness while LISTENING or HEARING. */
    private void voiceLevel(float level01) {
        if (voice == VOICE_LISTENING || voice == VOICE_HEARING) {
            orb.setLevel(level01);
        }
    }

    /**
     * Two soft notes, made here so TV Home ships no sound file. A sonification sound (same volume
     * as media on a TV), so VoiceInput's check for a show still playing doesn't count the chime.
     */
    private static void chime() {
        try {
            AudioTrack track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(CHIME_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(CHIME.length * 2)
                    .build();
            track.write(CHIME, 0, CHIME.length);
            track.play();
            new Handler(Looper.getMainLooper()).postDelayed(track::release, 600);
        } catch (RuntimeException e) {
            // No audio output: "Speak now" and the orb still say it.
        }
    }

    /** A5 then E6, each with a 5 ms attack and a bell-like decay, at about a fifth of full scale. */
    private static short[] chimeSamples() {
        short[] samples = new short[CHIME_RATE * 260 / 1000];
        double[][] notes = {{0, 880}, {0.07, 1318.5}};
        for (int i = 0; i < samples.length; i++) {
            double t = i / (double) CHIME_RATE;
            double value = 0;
            for (double[] note : notes) {
                double age = t - note[0];
                if (age >= 0) {
                    value += Math.sin(2 * Math.PI * note[1] * age) * Math.min(1, age / 0.005) * Math.exp(-age * 16);
                }
            }
            double tail = Math.min(1, (samples.length - i) / (CHIME_RATE * 0.02)); // no click at the end
            samples[i] = (short) Math.round(value * tail * 0.16 * Short.MAX_VALUE);
        }
        return samples;
    }

    // --- Requests --------------------------------------------------------------------------------

    private void submit(String text) {
        String said = text == null ? "" : text.trim();
        if (said.isEmpty()) {
            return;
        }
        if (AgentLoop.isNewChat(said)) {
            startNewChat();
            AgentLoop.get(this).speak("Started a new chat.");
            return;
        }
        cancelListening();
        voiceState(VOICE_IDLE);
        hideKeyboard();
        field.setText("");
        AgentLoop loop = AgentLoop.get(this);
        if (AgentLoop.isStop(said) && loop.runningRequest() != null) {
            loop.cancel(); // only the run: "stop" is not a media key here
            request = said;
            done("Stopped.", false);
            return;
        }
        // The answer to the run's ask_user question goes to that run, which carries on.
        boolean answer = loop.answerQuestion(said);
        if (answer) {
            loop.resume();
        }
        earlier = loop.recentTurns();
        request = said;
        boolean live = spoken && AgentPrefs.liveConversation(this); // typing means the room is quiet
        spoken = false;
        if (AgentService.instance() != null) {
            submitted = true;
            finish(); // before run(): progress then goes to the overlay, not this closing panel
            if (!answer) {
                loop.run(said, new Relay(getApplicationContext(), said, live));
            }
            return;
        }
        working = true;
        showTurns();
        showRequest(false);
        setTranscript(quoted(said), theme.text, 26);
        clearSteps();
        status("Thinking");
        orb.setMode(ORB_WORKING);
        hint.setText("Working on it. Stop cancels");
        stopButton.setText("Stop");
        if (!answer) {
            loop.run(said, new Relay(getApplicationContext(), said, live));
        }
    }

    /** Stop while listening or working; Close when idle. */
    private void stopOrClose() {
        if (listening) {
            cancelListening();
            if (!heard) {
                showPrompt();
            }
            idle(READY_HINT);
        } else if (working || AgentLoop.get(this).runningRequest() != null) {
            AgentLoop.get(this).cancel();
            idle("Stopped");
        } else {
            finish();
        }
    }

    /** The reply under the request, set apart by a hairline; an error in the theme's red. */
    private void done(String text, boolean error) {
        working = false;
        clearSteps();
        showTurns();
        showRequest(request != null);
        setTranscript(text, error ? errorColour : theme.text, 22);
        idle(error ? "Press OK on Speak to try again, or BACK to close"
                : "Press OK on Speak to follow up, or BACK to close");
        if (error) {
            orb.setMode(ORB_ERROR);
        }
    }

    private void idle(String hintText) {
        listening = false;
        working = false;
        voiceState(VOICE_IDLE);
        hint.setText(hintText);
        // A run paused under this panel keeps its status and Stop, which cancels it.
        boolean running = AgentLoop.get(this).runningRequest() != null;
        stopButton.setText(running ? "Stop" : "Close");
        if (liveRow != null && !running) {
            steps.removeView(liveRow);
            liveRow = null;
            liveStep = null;
            steps.setVisibility(steps.getChildCount() > 0 ? View.VISIBLE : View.GONE);
        }
        refit();
    }

    private void showPrompt() {
        heard = false;
        setTranscript(PROMPT, theme.textSecondary, 26);
    }

    private void setTranscript(String value, int colour, int sp) {
        transcript.setText(value);
        transcript.setTextColor(colour);
        transcript.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp * textScale);
        // Replies and questions come in the smaller size and get more lines; fit() trims them
        // where the card has no room.
        transcript.setMaxLines(sp < 26 ? side ? 8 : 5 : side ? 5 : 3);
        refit();
    }

    /** The finished turns from the last three minutes, when they're on; not while a run works. */
    private void showTurns() {
        conversation.removeAllViews();
        int turns = side ? 2 : textScale > 1f ? 1 : 2;
        if (AgentPrefs.showEarlierTurns(this) && !working) {
            for (int i = Math.max(0, earlier.size() - turns); i < earlier.size(); i++) {
                String[] turn = earlier.get(i);
                conversation.addView(turnLine("You", turn[0], theme.textSecondary, theme.textSecondary, 14));
                LinearLayout reply = turnLine(name, turn[1], theme.accentText, theme.text, 14);
                if (side) { // a second line, as the side panel is narrow
                    TextView words = (TextView) reply.getChildAt(1);
                    words.setSingleLine(false);
                    words.setMaxLines(2);
                }
                conversation.addView(reply, margins(MATCH, WRAP, 2));
            }
        }
        conversation.setVisibility(conversation.getChildCount() > 0 ? View.VISIBLE : View.GONE);
        refit();
    }

    private void refit() {
        panel.removeCallbacks(fit);
        panel.post(fit);
    }

    /**
     * Keeps the card inside the TV safe area when its words outgrow it (Extra large text, the
     * narrow side panel, a long reply or many steps): drops earlier turns, oldest first, then the
     * hint, then shortens the transcript to two lines, then drops the oldest finished steps.
     */
    private void fit() {
        int room = ((View) panel.getParent()).getHeight() - px(2 * SAFE_Y_DP);
        if (panel.getWidth() == 0 || room <= 0) {
            return;
        }
        int width = View.MeasureSpec.makeMeasureSpec(panel.getWidth(), View.MeasureSpec.EXACTLY);
        int height = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
        hint.setVisibility(View.VISIBLE);
        panel.measure(width, height);
        while (panel.getMeasuredHeight() > room) {
            if (conversation.getChildCount() > 1) {
                conversation.removeViewAt(0); // a turn is two lines: YOU, then the reply
                conversation.removeViewAt(0);
            } else if (hint.getVisibility() == View.VISIBLE) {
                hint.setVisibility(View.GONE);
            } else if (transcript.getMaxLines() > 2) {
                transcript.setMaxLines(transcript.getMaxLines() - 1);
            } else if (steps.getChildCount() > (liveRow != null ? 1 : 0)) {
                steps.removeViewAt(0);
            } else {
                break;
            }
            panel.measure(width, height);
        }
        conversation.setVisibility(conversation.getChildCount() > 0 ? View.VISIBLE : View.GONE);
        panel.requestLayout();
    }

    /** YOU and the request above the hairline that sets the reply apart. */
    private void showRequest(boolean on) {
        requestText.setText(on ? quoted(request) : "");
        requestRow.setVisibility(on ? View.VISIBLE : View.GONE);
        divider.setVisibility(on ? View.VISIBLE : View.GONE);
    }

    /** What runs now, on an accent-tinted chip under the finished steps. */
    private void status(String text) {
        if (liveRow == null) {
            liveRow = stepRow("●", theme.accentText, text, true);
            liveStep = (TextView) liveRow.getChildAt(1);
            steps.addView(liveRow, stepParams());
        } else {
            liveStep.setText(text);
        }
        steps.setVisibility(View.VISIBLE);
        refit();
    }

    private void addStep(String text, boolean failed) {
        int finished = steps.getChildCount() - (liveRow != null ? 1 : 0);
        if (finished >= (side ? 4 : 3)) {
            steps.removeViewAt(0);
            finished--;
        }
        steps.addView(stepRow(failed ? "!" : "✓", failed ? errorColour : theme.accentText, text, false),
                finished, stepParams());
        if (liveStep != null) {
            liveStep.setText("Thinking"); // until the next step says what it does
        }
        steps.setVisibility(View.VISIBLE);
        refit();
    }

    private void clearSteps() {
        steps.removeAllViews();
        liveRow = null;
        liveStep = null;
        steps.setVisibility(View.GONE);
    }

    // --- Confirm ---------------------------------------------------------------------------------

    private void showConfirm() {
        String question = AgentLoop.get(this).pendingConfirm();
        if (question == null) { // already answered or timed out
            if (confirmOnly) {
                finish();
            }
            return;
        }
        cancelListening();
        voiceState(VOICE_IDLE);
        hideKeyboard();
        showRequest(false);
        setTranscript(question, theme.text, 22);
        hint.setText("Answer within 30 seconds, or it's cancelled");
        confirmRow.setVisibility(View.VISIBLE);
        takeFocus(noButton); // the safe answer
    }

    private void answer(boolean yes) {
        AgentLoop.get(this).answerConfirm(yes);
        closeConfirm();
    }

    /**
     * The run's ask_user question: shown and spoken, then the panel listens. What the user says or
     * types goes back to the run (submit), which keeps going; the question stays among the turns.
     */
    private void showQuestion() {
        AgentLoop loop = AgentLoop.get(this);
        String question = loop.pendingQuestion();
        if (question == null) {
            return; // already answered or timed out
        }
        confirmOnly = false;
        cancelListening();
        hideKeyboard();
        earlier = loop.recentTurns();
        request = null;
        working = false;
        clearSteps();
        showTurns();
        showRequest(false);
        setTranscript(question, theme.text, 22);
        hint.setText("Answer by voice, or type below");
        takeFocus(speakButton);
        if (AgentPrefs.speakReplies(this)) {
            loop.speak(question, () -> {
                if (!isFinishing() && !listening && loop.pendingQuestion() != null) {
                    startListening();
                }
            });
        } else {
            startListening();
        }
    }

    /** AgentLoop's question was answered elsewhere or timed out. */
    private void confirmChanged() {
        if (confirmRow.getVisibility() == View.VISIBLE && AgentLoop.get(this).pendingConfirm() == null) {
            closeConfirm();
        }
    }

    private void closeConfirm() {
        confirmRow.setVisibility(View.GONE);
        if (confirmOnly) {
            finish();
            return;
        }
        setTranscript(request == null ? "" : quoted(request), theme.text, 26);
        speakButton.requestFocus();
    }

    // --- Keyboard --------------------------------------------------------------------------------

    private void showKeyboard() {
        field.postDelayed(() -> {
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (field.hasFocus() && imm != null) {
                imm.showSoftInput(field, 0);
            }
        }, 80);
    }

    private void hideKeyboard() {
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.hideSoftInputFromWindow(field.getWindowToken(), 0);
        }
    }

    // --- Views -----------------------------------------------------------------------------------

    private View build() {
        FrameLayout root = new FrameLayout(this);
        DisplayMetrics metrics = getResources().getDisplayMetrics();
        boolean top = AgentPrefs.TOP.equals(AgentPrefs.panelPosition(this));
        TextView probe = caps("", theme.text);
        labelWidth = Math.min(px(120), Math.round(Math.max(probe.getPaint().measureText("YOU"),
                probe.getPaint().measureText(name.toUpperCase(Locale.ROOT)))) + px(12));

        // Darkens the picture on the card's side so it reads over bright video.
        View scrim = new View(this);
        GradientDrawable fade = new GradientDrawable(side ? GradientDrawable.Orientation.LEFT_RIGHT
                : top ? GradientDrawable.Orientation.BOTTOM_TOP : GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x00000000, (theme.backgroundBottom & 0xFFFFFF) | 0xB3000000});
        fade.setDither(true); // TVs band
        scrim.setBackground(fade);
        root.addView(scrim, side ? new FrameLayout.LayoutParams(metrics.widthPixels * 3 / 5, MATCH, Gravity.END)
                : new FrameLayout.LayoutParams(MATCH, metrics.heightPixels * 3 / 5, top ? Gravity.TOP : Gravity.BOTTOM));

        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(px(side ? 24 : 28), px(20), px(side ? 24 : 28), px(20));
        cardBackground = rounded(fill, Math.min(theme.cornerRadiusDp, 24));
        cardBackground.setStroke(px(1), theme.outline);
        panel.setBackground(cardBackground);
        FrameLayout.LayoutParams panelParams = side
                ? new FrameLayout.LayoutParams(Math.round(metrics.widthPixels * 0.4f), MATCH, Gravity.END)
                : new FrameLayout.LayoutParams(MATCH, WRAP, top ? Gravity.TOP : Gravity.BOTTOM);
        panelParams.setMargins(px(48), px(SAFE_Y_DP), px(48), px(SAFE_Y_DP)); // TV safe area
        root.addView(panel, panelParams);

        // The orb leads the text in a wide panel, and heads it beside the name in the side panel.
        orb = new Orb(this, theme, motion);
        TextView kicker = caps(name, theme.accentText);
        TextView model = text(AgentPrefs.model(this, AgentPrefs.provider(this)), 12, theme.textSecondary,
                Typeface.DEFAULT);
        newChatButton = newChatButton();
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        if (side) {
            header.addView(orb, new LinearLayout.LayoutParams(px(64), px(64)));
            LinearLayout titles = new LinearLayout(this);
            titles.setOrientation(LinearLayout.VERTICAL);
            titles.addView(kicker);
            titles.addView(model);
            LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(0, WRAP, 1);
            titleParams.leftMargin = px(10);
            header.addView(titles, titleParams);
            LinearLayout.LayoutParams newChatParams = new LinearLayout.LayoutParams(WRAP, WRAP);
            newChatParams.leftMargin = px(8);
            header.addView(newChatButton, newChatParams);
            column.addView(header);
            panel.addView(column, new LinearLayout.LayoutParams(MATCH, 0, 1));
        } else {
            header.addView(kicker, new LinearLayout.LayoutParams(0, WRAP, 1));
            model.setMaxWidth(px(360));
            header.addView(model);
            LinearLayout.LayoutParams newChatParams = new LinearLayout.LayoutParams(WRAP, WRAP);
            newChatParams.leftMargin = px(12);
            header.addView(newChatButton, newChatParams);
            column.addView(header);
            LinearLayout body = new LinearLayout(this);
            LinearLayout.LayoutParams orbParams = new LinearLayout.LayoutParams(px(72), px(72));
            orbParams.rightMargin = px(16);
            body.addView(orb, orbParams);
            body.addView(column, new LinearLayout.LayoutParams(0, WRAP, 1));
            panel.addView(body, new LinearLayout.LayoutParams(MATCH, WRAP));
        }

        conversation = new LinearLayout(this);
        conversation.setOrientation(LinearLayout.VERTICAL);
        column.addView(conversation, margins(MATCH, WRAP, 8));

        requestRow = turnLine("You", "", theme.textSecondary, theme.textSecondary, 15);
        requestText = (TextView) requestRow.getChildAt(1);
        column.addView(requestRow, margins(MATCH, WRAP, 8));
        divider = new View(this);
        divider.setBackgroundColor(theme.outline);
        column.addView(divider, margins(MATCH, Math.max(1, px(1)), 10));
        requestRow.setVisibility(View.GONE);
        divider.setVisibility(View.GONE);

        transcript = text("", 26, theme.text, MEDIUM);
        transcript.setSingleLine(false);
        transcript.setMaxLines(side ? 5 : 3);
        transcript.setLineSpacing(px(2), 1f);
        column.addView(transcript, margins(MATCH, WRAP, 8));

        hint = text("", 14, theme.textSecondary, Typeface.DEFAULT);
        hint.setSingleLine(false);
        hint.setMaxLines(2);
        column.addView(hint, margins(MATCH, WRAP, 6));

        steps = new LinearLayout(this);
        steps.setOrientation(LinearLayout.VERTICAL);
        column.addView(steps, margins(MATCH, WRAP, 10));

        confirmRow = new LinearLayout(this);
        confirmRow.addView(button("Yes", () -> answer(true)), new LinearLayout.LayoutParams(WRAP, px(CONTROL_DP)));
        noButton = button("No", () -> answer(false));
        LinearLayout.LayoutParams noParams = new LinearLayout.LayoutParams(WRAP, px(CONTROL_DP));
        noParams.leftMargin = px(12);
        confirmRow.addView(noButton, noParams);
        confirmRow.setVisibility(View.GONE);
        column.addView(confirmRow, margins(MATCH, WRAP, 14));

        fieldPill();
        speakButton = button("Speak", () -> {
            if (!listening) {
                liveFollowUp = false; // a manual try doesn't close the panel on silence
            }
            voiceKey(); // done talking: results follow
        });
        speakButton.setMinWidth(px(128));
        stopButton = button("Close", this::stopOrClose);
        LinearLayout input = new LinearLayout(this);
        input.setGravity(Gravity.CENTER_VERTICAL);
        if (side) {
            // Too narrow for all three in a row: the field gets its own.
            panel.addView(fieldPill, margins(MATCH, px(CONTROL_DP), 16));
            input.addView(speakButton, new LinearLayout.LayoutParams(0, px(CONTROL_DP), 1));
            LinearLayout.LayoutParams stopParams = new LinearLayout.LayoutParams(0, px(CONTROL_DP), 1);
            stopParams.leftMargin = px(12);
            input.addView(stopButton, stopParams);
            panel.addView(input, margins(MATCH, WRAP, 12));
        } else {
            input.addView(fieldPill, new LinearLayout.LayoutParams(0, px(CONTROL_DP), 1));
            LinearLayout.LayoutParams speakParams = new LinearLayout.LayoutParams(WRAP, px(CONTROL_DP));
            speakParams.leftMargin = px(12);
            input.addView(speakButton, speakParams);
            LinearLayout.LayoutParams stopParams = new LinearLayout.LayoutParams(WRAP, px(CONTROL_DP));
            stopParams.leftMargin = px(12);
            input.addView(stopButton, stopParams);
            panel.addView(input, margins(MATCH, WRAP, 16));
        }
        return root;
    }

    /** A caps label (YOU, or the assistant's name) and one line of text after it. */
    private LinearLayout turnLine(String who, String what, int whoColour, int whatColour, int sp) {
        LinearLayout line = new LinearLayout(this);
        TextView label = caps(who, whoColour);
        label.setWidth(labelWidth);
        line.addView(label, new LinearLayout.LayoutParams(WRAP, WRAP));
        line.addView(text(what, sp, whatColour, Typeface.DEFAULT), new LinearLayout.LayoutParams(0, WRAP, 1));
        return line;
    }

    /** A compact step: a status glyph and a line; the running one sits on an accent-tinted chip. */
    private LinearLayout stepRow(String glyph, int glyphColour, String label, boolean now) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(px(8), px(4), px(12), px(4));
        if (now) {
            row.setBackground(rounded(theme.tint(fill, theme.accent, 0.16f), Math.min(theme.cornerRadiusDp, 10)));
        }
        TextView mark = text(glyph, 14, glyphColour, MEDIUM);
        mark.setGravity(Gravity.CENTER);
        row.addView(mark, new LinearLayout.LayoutParams(px(22), WRAP));
        row.addView(text(label, now ? 15 : 14, now ? theme.text : theme.textSecondary,
                now ? MEDIUM : Typeface.DEFAULT), new LinearLayout.LayoutParams(WRAP, WRAP));
        return row;
    }

    private LinearLayout.LayoutParams stepParams() {
        return margins(WRAP, WRAP, 4);
    }

    /** A pill like the channel search field; OK opens the TV keyboard, its Go key sends. */
    private View fieldPill() {
        fieldPill = new LinearLayout(this);
        fieldPill.setGravity(Gravity.CENTER_VERTICAL);
        fieldPill.setPadding(px(22), 0, px(22), 0);
        fieldPill.setBackground(pillBackground(false));

        field = new EditText(this);
        field.setBackground(null);
        field.setPadding(0, 0, 0, 0);
        field.setSingleLine(true);
        field.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18 * textScale);
        field.setTextColor(theme.text);
        field.setHint("Type a request");
        field.setHintTextColor(theme.textSecondary);
        field.setTypeface(MEDIUM);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        field.setImeOptions(EditorInfo.IME_ACTION_GO | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        field.setShowSoftInputOnFocus(false); // only on OK, so focus can pass through to Speak
        field.setHighlightColor(theme.accentSoft);
        field.setIncludeFontPadding(false);
        field.setDefaultFocusHighlightEnabled(false);
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            GradientDrawable cursor = rounded(theme.accent, 1);
            cursor.setSize(px(2), px(20));
            field.setTextCursorDrawable(cursor);
        }
        field.setOnFocusChangeListener((v, hasFocus) -> {
            fieldPill.setBackground(pillBackground(hasFocus));
        });
        field.setOnClickListener(v -> showKeyboard());
        field.setOnKeyListener((v, keyCode, event) -> {
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER && event.getAction() == KeyEvent.ACTION_DOWN) {
                showKeyboard();
                return true;
            }
            return false;
        });
        field.setOnEditorActionListener((v, actionId, event) -> {
            boolean enter = event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    && event.getAction() == KeyEvent.ACTION_DOWN;
            if (enter || actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE
                    || actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_SEND) {
                submit(field.getText().toString());
                return true;
            }
            return false;
        });
        fieldPill.addView(field, new LinearLayout.LayoutParams(0, WRAP, 1));
        return fieldPill;
    }

    /** The small header pill that forgets the conversation and keeps the panel open fresh. */
    private TextView newChatButton() {
        TextView button = text("New chat", 13, theme.accentText, MEDIUM);
        button.setGravity(Gravity.CENTER);
        button.setPadding(px(12), px(6), px(12), px(6));
        button.setFocusable(true);
        button.setClickable(true);
        button.setDefaultFocusHighlightEnabled(false);
        button.setBackground(buttonBackground());
        button.setOnClickListener(v -> startNewChat());
        return button;
    }

    /** Clears the conversation, stops any run or speech, and resets the panel to its prompt. */
    private void startNewChat() {
        if (confirmRow.getVisibility() == View.VISIBLE) {
            AgentLoop.get(this).answerConfirm(false);
        }
        cancelListening();
        AgentLoop loop = AgentLoop.get(this);
        loop.reset();
        loop.stopSpeaking();
        AgentOverlay overlay = Relay.overlay();
        if (overlay != null) {
            overlay.hide();
        }
        earlier = loop.recentTurns();
        request = null;
        working = false;
        heard = false;
        confirmOnly = false;
        confirmRow.setVisibility(View.GONE);
        clearSteps();
        showTurns();
        showRequest(false);
        field.setText("");
        hideKeyboard();
        idle(READY_HINT);
        showPrompt();
        takeFocus(field);
    }

    private TextView button(String label, Runnable onClick) {
        TextView button = text(label, 16, theme.text, MEDIUM);
        button.setGravity(Gravity.CENTER);
        button.setPadding(px(22), 0, px(22), 0);
        button.setMinWidth(px(96));
        button.setFocusable(true);
        button.setClickable(true);
        button.setDefaultFocusHighlightEnabled(false);
        button.setBackground(buttonBackground());
        button.setOnClickListener(v -> onClick.run());
        return button;
    }

    /** Speak turns accent and says Done while the microphone is open, and waits quietly while it opens. */
    private void speakLook(int state) {
        boolean live = state == VOICE_LISTENING || state == VOICE_HEARING;
        speakButton.setText(state == VOICE_PREPARING ? "Starting" : live ? "Done" : "Speak");
        speakButton.setTextColor(live ? theme.onAccent : state == VOICE_PREPARING ? theme.textSecondary : theme.text);
        if (live) {
            int radius = Math.min(theme.cornerRadiusDp, BUTTON_RADIUS_DP);
            GradientDrawable focused = rounded(theme.accent, radius);
            focused.setStroke(px(2), theme.onAccent); // an accent ring wouldn't show on the accent fill
            speakButton.setBackground(states(focused, rounded(theme.accent, radius)));
        } else {
            speakButton.setBackground(buttonBackground());
        }
    }

    /** Card fill and hairline, accent-tinted with a 2 dp ring while focused, as in Settings. */
    private Drawable buttonBackground() {
        int radius = Math.min(theme.cornerRadiusDp, BUTTON_RADIUS_DP);
        GradientDrawable normal = rounded(theme.surface, radius);
        normal.setStroke(px(1), theme.outline);
        GradientDrawable focused = rounded(theme.tint(theme.surface, theme.accent, 0.12f), radius);
        focused.setStroke(px(2), theme.focusRing);
        return states(focused, normal);
    }

    private GradientDrawable pillBackground(boolean focused) {
        GradientDrawable background = rounded(Theme.blend(theme.surface, theme.text,
                focused ? 0.10f : 0.08f), CONTROL_DP / 2);
        background.setStroke(px(focused ? 2 : 1), focused ? theme.focusRing : theme.outline);
        return background;
    }

    private static Drawable states(Drawable focused, Drawable normal) {
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused}, focused);
        states.addState(new int[0], normal);
        return states;
    }

    /** Text at sp times the Personalise text size. */
    private TextView text(String value, int sp, int colour, Typeface typeface) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp * textScale);
        view.setTextColor(colour);
        view.setTypeface(typeface);
        view.setSingleLine(true);
        view.setEllipsize(TextUtils.TruncateAt.END);
        return view;
    }

    /** Small letter-spaced capitals, like the Settings kicker. */
    private TextView caps(String value, int colour) {
        TextView view = text(value, 12, colour, MEDIUM);
        view.setAllCaps(true);
        view.setLetterSpacing(0.16f);
        return view;
    }

    private LinearLayout.LayoutParams margins(int width, int height, int topDp) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(width, height);
        params.topMargin = px(topDp);
        return params;
    }

    private GradientDrawable rounded(int colour, int radiusDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(colour);
        drawable.setCornerRadius(px(radiusDp));
        return drawable;
    }

    private static String quoted(String text) {
        return "“" + text + "”";
    }

    private int px(int dps) {
        return Math.round(dps * dp);
    }

    /**
     * The panel's status glyph, drawn rather than shipped as images: a microphone when idle; dimmed
     * and slowly breathing while the microphone opens; an accent orb whose bars and halo follow the
     * voice while listening; a spinner while working; an alert in the theme's red on errors. With
     * reduced motion nothing moves: listening shows the microphone over a plain level bar.
     */
    private static final class Orb extends View {

        private static final float[] PROFILE = {0.55f, 0.8f, 1f, 0.8f, 0.55f};

        private final Theme theme;
        private final boolean motion;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF box = new RectF();
        private int mode = VOICE_IDLE;
        private float level;
        /** level eased towards, so bars and halo glide between the recognizer's few updates a second. */
        private float shown;

        Orb(Context context, Theme theme, boolean motion) {
            super(context);
            this.theme = theme;
            this.motion = motion;
            paint.setStrokeCap(Paint.Cap.ROUND);
        }

        void setMode(int mode) {
            if (this.mode != mode) {
                if (!live(this.mode) || !live(mode)) {
                    level = 0; // LISTENING to HEARING keeps the bars where they are
                    shown = 0;
                }
                this.mode = mode;
                invalidate();
            }
        }

        private static boolean live(int mode) {
            return mode == VOICE_LISTENING || mode == VOICE_HEARING;
        }

        void setLevel(float level) {
            this.level = level;
            if (!motion) {
                invalidate(); // with motion the frame loop picks it up
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            float room = Math.min(cx, cy);
            float r = room * 0.68f; // the rest is room for the halo
            long now = SystemClock.uptimeMillis();
            switch (mode) {
                case VOICE_PREPARING: {
                    float breath = motion ? 0.5f + 0.5f * (float) Math.sin(now * 2 * Math.PI / 1600) : 0.5f;
                    disc(canvas, cx, cy, r, theme.mutedFill);
                    mic(canvas, cx, cy, r * 0.9f, theme.textSecondary, 0.35f + 0.35f * breath);
                    break;
                }
                case VOICE_LISTENING:
                case VOICE_HEARING: {
                    shown = motion ? shown + (level - shown) * 0.25f : level;
                    float breath = motion ? 0.06f * (float) Math.sin(now * 2 * Math.PI / 1200) : 0f;
                    paint.setStyle(Paint.Style.FILL);
                    paint.setColor((theme.accent & 0xFFFFFF) | 0x38000000);
                    canvas.drawCircle(cx, cy, r + (room - r) * (motion ? 0.35f + breath + 0.6f * shown : 0.6f), paint);
                    disc(canvas, cx, cy, r, theme.accent);
                    if (motion) {
                        bars(canvas, cx, cy, r, now);
                    } else {
                        mic(canvas, cx, cy - r * 0.12f, r * 0.8f, theme.onAccent, 1f);
                        levelBar(canvas, cx, cy + r * 0.58f, r);
                    }
                    break;
                }
                case ORB_WORKING: {
                    disc(canvas, cx, cy, r, theme.accentSoft);
                    float spin = r * 0.5f;
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(r * 0.1f);
                    // accentText: raw accent can fall to 2.5:1 on accentSoft (Solarized).
                    paint.setColor((theme.accentText & 0xFFFFFF) | 0x40000000);
                    canvas.drawCircle(cx, cy, spin, paint);
                    paint.setColor(theme.accentText);
                    box.set(cx - spin, cy - spin, cx + spin, cy + spin);
                    canvas.drawArc(box, motion ? (now % 1100) * 360f / 1100 : -90, 100, false, paint);
                    break;
                }
                case ORB_ERROR: {
                    disc(canvas, cx, cy, r, theme.live);
                    paint.setStyle(Paint.Style.FILL);
                    paint.setColor(theme.onLive);
                    box.set(cx - 0.07f * r, cy - 0.45f * r, cx + 0.07f * r, cy + 0.12f * r);
                    canvas.drawRoundRect(box, 0.07f * r, 0.07f * r, paint);
                    canvas.drawCircle(cx, cy + 0.33f * r, 0.08f * r, paint);
                    break;
                }
                default: {
                    disc(canvas, cx, cy, r, theme.mutedFill);
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(Math.max(1f, r / 24));
                    paint.setColor(theme.outline);
                    canvas.drawCircle(cx, cy, r, paint);
                    mic(canvas, cx, cy, r * 0.9f, theme.text, 1f);
                }
            }
            if (motion && mode != VOICE_IDLE && mode != ORB_ERROR) {
                postInvalidateOnAnimation();
            }
        }

        private void disc(Canvas canvas, float cx, float cy, float r, int colour) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(colour);
            canvas.drawCircle(cx, cy, r, paint);
        }

        /** A microphone u tall: capsule, cradle, stem and foot. */
        private void mic(Canvas canvas, float cx, float cy, float u, int colour, float alpha) {
            paint.setColor(colour);
            paint.setAlpha(Math.round(255 * alpha));
            paint.setStyle(Paint.Style.FILL);
            box.set(cx - 0.17f * u, cy - 0.5f * u, cx + 0.17f * u, cy + 0.1f * u);
            canvas.drawRoundRect(box, 0.17f * u, 0.17f * u, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(0.08f * u);
            box.set(cx - 0.32f * u, cy - 0.3f * u, cx + 0.32f * u, cy + 0.3f * u);
            canvas.drawArc(box, 0, 180, false, paint);
            canvas.drawLine(cx, cy + 0.3f * u, cx, cy + 0.46f * u, paint);
            canvas.drawLine(cx - 0.15f * u, cy + 0.46f * u, cx + 0.15f * u, cy + 0.46f * u, paint);
        }

        /** Five bars that rise with the voice, each wavering on its own phase. */
        private void bars(Canvas canvas, float cx, float cy, float r, long now) {
            float width = r * 0.16f;
            float gap = r * 0.11f;
            float left = cx - (5 * width + 4 * gap) / 2;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(theme.onAccent);
            for (int i = 0; i < PROFILE.length; i++) {
                float waver = 0.7f + 0.3f * (float) Math.sin(now / 140.0 + i * 1.7);
                float height = r * (0.2f + 0.9f * shown * PROFILE[i] * waver);
                float x = left + i * (width + gap);
                box.set(x, cy - height / 2, x + width, cy + height / 2);
                canvas.drawRoundRect(box, width / 2, width / 2, paint);
            }
        }

        /** Reduced motion's meter: a track and a fill as long as the voice is loud. */
        private void levelBar(Canvas canvas, float cx, float y, float r) {
            float half = r * 0.42f;
            float thick = r * 0.1f;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor((theme.onAccent & 0xFFFFFF) | 0x59000000);
            box.set(cx - half, y - thick / 2, cx + half, y + thick / 2);
            canvas.drawRoundRect(box, thick / 2, thick / 2, paint);
            paint.setColor(theme.onAccent);
            box.right = cx - half + 2 * half * Math.max(0.06f, shown);
            canvas.drawRoundRect(box, thick / 2, thick / 2, paint);
        }
    }

    /** Sends a run's progress to the open panel, else AgentService's overlay, else a toast. */
    /** True while the panel is on screen and handles BACK itself. */
    static boolean showing() {
        return Relay.panel() != null;
    }

    static final class Relay implements AgentLoop.Listener {

        private final Context app;
        /** Heads the status card; null when the caller didn't say. */
        private final String request;
        /** Live conversation mode: after the spoken reply, listen again automatically. */
        private final boolean live;
        private final Handler handler = new Handler(Looper.getMainLooper());
        private boolean begun;
        private static Runnable liveCancel;

        Relay(Context app) {
            this(app, null, false);
        }

        Relay(Context app, String request) {
            this(app, request, false);
        }

        Relay(Context app, String request, boolean live) {
            this.app = app;
            this.request = request;
            this.live = live;
        }

        /** True while a reply's end will reopen the microphone (Live conversation). */
        static boolean handoffPending() {
            return liveCancel != null;
        }

        /** Cancels a pending Live conversation handoff (a manual open, BACK, or a new run). */
        static void cancelHandoff() {
            Runnable cancel = liveCancel;
            liveCancel = null;
            if (cancel != null) {
                cancel.run();
            }
        }

        @Override
        public void onStatus(String text) {
            AssistantActivity panel = panel();
            AgentOverlay overlay = panel == null ? card() : null;
            if (panel != null) {
                panel.status(text);
            } else if (overlay != null) {
                overlay.show(AgentPrefs.assistantName(app), text);
            }
        }

        @Override
        public void onStep(String toolName, String args, String result) {
            String step = AgentLoop.describe(toolName, args);
            boolean failed = AgentLoop.failed(result);
            AssistantActivity panel = panel();
            AgentOverlay overlay = panel == null ? card() : null;
            if (panel != null) {
                panel.addStep(step, failed);
            } else if (overlay != null) {
                overlay.step(step, failed);
            }
        }

        /** The panel's status line says which step is next; the overlay lists the plan. */
        @Override
        public void onPlan(List<String> steps) {
            int next = 0;
            while (next < steps.size() && (steps.get(next).startsWith("✓") || steps.get(next).startsWith("!"))) {
                next++;
            }
            String line = next >= steps.size() ? "All " + steps.size() + " steps done"
                    : "Step " + (next + 1) + " of " + steps.size() + ": " + steps.get(next).substring(2);
            AssistantActivity panel = panel();
            AgentOverlay overlay = panel == null ? card() : null;
            if (panel != null) {
                panel.status(line);
            } else if (overlay != null) {
                overlay.plan(steps);
                overlay.show(AgentPrefs.assistantName(app), line);
            }
        }

        @Override
        public void onReply(String text) {
            end(text, false);
        }

        @Override
        public void onError(String message) {
            end(message, true);
        }

        private void end(String text, boolean error) {
            AssistantActivity panel = panel();
            if (panel != null && panel.listening) {
                // The user opened the panel while this ran and is speaking now: the reply joins the
                // turns above without taking the microphone or the transcript from them.
                panel.earlier = AgentLoop.get(app).recentTurns();
                panel.clearSteps();
                panel.showTurns();
                return;
            }
            AgentOverlay overlay = panel == null ? card() : null;
            long hold = AgentPrefs.replyHoldMs(app, text);
            if (panel != null) {
                panel.done(text, error);
            } else if (overlay != null && error) {
                overlay.error(text, hold);
            } else if (overlay != null) {
                overlay.reply(text, hold);
            } else {
                Toast.makeText(app, text, Toast.LENGTH_LONG).show();
            }
            boolean continueLive = live && !error && AgentPrefs.liveConversation(app);
            if (AgentPrefs.speakReplies(app)) {
                if (continueLive) {
                    handoffAfterSpeech(text);
                } else {
                    AgentLoop.get(app).speak(text);
                }
            } else if (continueLive) {
                handoffAfterSpeech(null);
            }
        }

        /**
         * Waits for the reply speech to finish, then reopens the panel listening for the next
         * turn. A TTS done callback fires it promptly; a time estimate covers TTS failures.
         */
        private void handoffAfterSpeech(String text) {
            cancelHandoff();
            final boolean[] done = {false};
            final Runnable fire = () -> {
                if (done[0]) {
                    return;
                }
                done[0] = true;
                liveCancel = null;
                handler.removeCallbacksAndMessages(null);
                if (!AgentPrefs.liveConversation(app)) {
                    return;
                }
                AgentService service = AgentService.instance();
                if (service != null) {
                    service.openAssistant(true);
                } else {
                    app.startActivity(new Intent(app, AssistantActivity.class)
                            .putExtra(AssistantActivity.EXTRA_VOICE, true)
                            .putExtra(AssistantActivity.EXTRA_LIVE, true)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                }
            };
            liveCancel = () -> {
                done[0] = true;
                handler.removeCallbacksAndMessages(null);
            };
            if (AgentPrefs.speakReplies(app) && text != null) {
                float speed = Math.max(0.5f, AgentPrefs.voiceSpeed(app));
                long chars = text.codePointCount(0, text.length());
                long length = Math.max(3000L, (long) (chars * 95f / speed)) + 1800L;
                // The estimate starts with the audio: a slow cloud voice or voice load mustn't cut it.
                AgentLoop.get(app).speak(text, () -> {
                    if (!done[0]) {
                        handler.removeCallbacksAndMessages(null);
                        handler.postDelayed(fire, length);
                    }
                }, fire);
                handler.postDelayed(fire, LIVE_START_WAIT_MS + length);
            } else {
                handler.postDelayed(fire, 900);
            }
        }

        /** The status card, started for this run the first time it's used. */
        private AgentOverlay card() {
            AgentOverlay overlay = overlay();
            if (overlay != null && !begun) {
                overlay.begin(request);
                begun = true;
            }
            return overlay;
        }

        private static AssistantActivity panel() {
            AssistantActivity panel = current;
            return panel != null && panel.visible && !panel.isFinishing() ? panel : null;
        }

        static AgentOverlay overlay() {
            AgentService service = AgentService.instance();
            return service == null ? null : service.overlay();
        }
    }
}
