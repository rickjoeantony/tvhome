package dev.tvhome;

import android.Manifest;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.text.InputType;
import android.text.TextUtils;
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

/**
 * The assistant panel the remote's voice button opens: a translucent screen with one card at the
 * bottom (kicker, live transcript, recent turns, steps, and a row with a text field, Speak and
 * Stop) over whatever is playing. Starts listening at once when opened with voice=true.
 *
 * A request goes to AgentLoop. When TV Home's AgentService is on, the panel closes so the tools act
 * on the app underneath and the service's overlay shows progress; otherwise the panel stays and
 * shows it. AgentLoop also opens the panel with confirm=true to ask a yes/no for a risky tool.
 */
public class AssistantActivity extends Activity {

    static final String EXTRA_VOICE = "voice";
    static final String EXTRA_CONFIRM = "confirm";
    /** The box's recognizer, by name: once TV Home is the assistant, the default is our own proxy. */
    static final ComponentName GOOGLE_RECOGNIZER = new ComponentName("com.google.android.tts",
            "com.google.android.apps.speech.tts.googletts.service.GoogleTTSRecognitionService");

    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private static final int MIC_REQUEST = 1;
    private static final int CONTROL_DP = 52;
    /** Buttons follow the Corner radius setting up to this; the text field stays a pill. */
    private static final int BUTTON_RADIUS_DP = 16;
    private static final int MAX_STEP_LINES = 4;
    private static final int MAX_TURN_LINES = 4;
    private static final String PROMPT = "Ask for a channel, an app or a show";
    private static final String READY_HINT = "Press OK on Speak to talk, or type below";

    /** The open panel, so a run's progress can be drawn into it; null when it's closed. */
    private static AssistantActivity current;

    private final Runnable onConfirmChanged = this::confirmChanged;
    private Theme theme;
    private float dp;
    private LinearLayout conversation;
    private TextView transcript;
    private View levelTrack;
    private View level;
    private TextView hint;
    private LinearLayout steps;
    private LinearLayout confirmRow;
    private TextView noButton;
    private LinearLayout fieldPill;
    private EditText field;
    private TextView speakButton;
    private TextView stopButton;

    private SpeechRecognizer recognizer;
    private boolean motion;
    private boolean listening;
    private boolean working;
    private boolean visible;
    /** Opened only to ask a confirm: close again once it's answered. */
    private boolean confirmOnly;
    private boolean listenAfterPermission;
    /** The request on screen, and the finished turns shown above it. */
    private String request;
    private List<String[]> earlier = new ArrayList<>();

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        current = this;
        dp = getResources().getDisplayMetrics().density;
        theme = Theme.current(this);
        motion = !Prefs.reducedMotion(this);
        // Pan rather than resize: the TV keyboard covers the bottom, where the text field is.
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        setContentView(build());
        AgentLoop loop = AgentLoop.get(this);
        loop.setConfirmListener(onConfirmChanged);
        earlier = loop.recentTurns();
        showTurns(null);
        showPrompt();
        idle(READY_HINT);

        Intent intent = getIntent();
        confirmOnly = intent.getBooleanExtra(EXTRA_CONFIRM, false);
        if (confirmOnly) {
            showConfirm();
        } else if (wantsVoice(intent)) {
            speakButton.requestFocus();
            startListening();
        } else {
            field.requestFocus();
        }
    }

    /** The voice button pressed again, or a confirm while the panel is up. */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent.getBooleanExtra(EXTRA_CONFIRM, false)) {
            showConfirm();
        } else if (wantsVoice(intent)) {
            startListening();
        }
    }

    private static boolean wantsVoice(Intent intent) {
        return intent.getBooleanExtra(EXTRA_VOICE, false) || Intent.ACTION_ASSIST.equals(intent.getAction())
                || Intent.ACTION_VOICE_COMMAND.equals(intent.getAction());
    }

    @Override
    protected void onStart() {
        super.onStart();
        visible = true;
    }

    @Override
    protected void onResume() {
        super.onResume();
        AgentOverlay overlay = Relay.overlay();
        if (overlay != null) {
            overlay.hide(); // it would sit on top of this panel
        }
    }

    @Override
    protected void onStop() {
        visible = false;
        if (listening) {
            cancelListening();
            idle(READY_HINT);
        }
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
        loop.stopSpeaking();
        finish();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        // The IR remote's voice key, when AgentService isn't there to catch it.
        if (keyCode == KeyEvent.KEYCODE_SEARCH) {
            if (event.getRepeatCount() == 0) {
                startListening();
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

    private void startListening() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            listenAfterPermission = true;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, MIC_REQUEST);
            return;
        }
        AgentLoop loop = AgentLoop.get(this);
        loop.cancel(); // a run still going would press keys on this panel
        loop.stopSpeaking();
        hideKeyboard();
        confirmOnly = false;
        confirmRow.setVisibility(View.GONE);
        cancelListening();
        SpeechRecognizer engine = recognizer();
        if (engine == null) {
            idle("Voice input isn't available on this TV. Type your request instead");
            field.requestFocus();
            return;
        }
        earlier = loop.recentTurns();
        request = null;
        showTurns(null);
        clearSteps();
        transcript.setTextColor(theme.text);
        transcript.setText("");
        listening = true;
        working = false;
        hint.setText("Starting the microphone…");
        level.setScaleX(0.04f);
        levelTrack.setVisibility(View.VISIBLE);
        speakLook(true);
        stopButton.setText("Stop");
        engine.startListening(new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getPackageName()));
    }

    /** Google's recognizer when it's installed, else the system default; null when there is none. */
    private SpeechRecognizer recognizer() {
        if (recognizer == null) {
            try {
                getPackageManager().getServiceInfo(GOOGLE_RECOGNIZER, 0);
                recognizer = SpeechRecognizer.createSpeechRecognizer(this, GOOGLE_RECOGNIZER);
            } catch (PackageManager.NameNotFoundException e) {
                if (SpeechRecognizer.isRecognitionAvailable(this)) {
                    recognizer = SpeechRecognizer.createSpeechRecognizer(this);
                }
            }
            if (recognizer != null) {
                recognizer.setRecognitionListener(speech);
            }
        }
        return recognizer;
    }

    /** Ends the session and drops the recognizer, so a late event from it can't reach the next one. */
    private void cancelListening() {
        listening = false;
        if (recognizer != null) {
            recognizer.destroy();
            recognizer = null;
        }
    }

    private final RecognitionListener speech = new RecognitionListener() {
        @Override
        public void onReadyForSpeech(Bundle params) {
            if (listening) {
                hint.setText("Listening…");
            }
        }

        @Override
        public void onBeginningOfSpeech() {
        }

        @Override
        public void onRmsChanged(float rmsdB) {
            if (listening) {
                float loudness = Math.max(0.04f, Math.min(1f, (rmsdB + 2f) / 12f)); // about -2 to 10 dB
                if (motion) {
                    level.animate().scaleX(loudness).setDuration(90).start();
                } else {
                    level.setScaleX(loudness);
                }
            }
        }

        @Override
        public void onBufferReceived(byte[] buffer) {
        }

        @Override
        public void onEndOfSpeech() {
            if (listening) {
                hint.setText("Got it");
                levelTrack.setVisibility(View.GONE);
            }
        }

        @Override
        public void onError(int error) {
            if (!listening) {
                return; // a cancel's late error
            }
            listening = false;
            if (transcript.getText().length() == 0) {
                showPrompt();
            }
            idle(speechError(error));
        }

        @Override
        public void onResults(Bundle results) {
            if (!listening) {
                return;
            }
            listening = false;
            String said = firstResult(results);
            if (said.isEmpty()) {
                showPrompt();
                idle("I didn't catch that. Press OK on Speak to try again");
            } else {
                transcript.setText(said);
                submit(said);
            }
        }

        @Override
        public void onPartialResults(Bundle partialResults) {
            String said = firstResult(partialResults);
            if (listening && !said.isEmpty()) {
                transcript.setText(said);
            }
        }

        @Override
        public void onEvent(int eventType, Bundle params) {
        }
    };

    private static String firstResult(Bundle results) {
        List<String> texts = results == null ? null
                : results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        return texts == null || texts.isEmpty() || texts.get(0) == null ? "" : texts.get(0).trim();
    }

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
                return "The microphone isn't working. Type your request below";
            default:
                return "Voice input failed. Press OK on Speak to try again, or type below";
        }
    }

    // --- Requests --------------------------------------------------------------------------------

    private void submit(String text) {
        String said = text == null ? "" : text.trim();
        if (said.isEmpty()) {
            return;
        }
        cancelListening();
        hideKeyboard();
        field.setText("");
        AgentLoop loop = AgentLoop.get(this);
        earlier = loop.recentTurns();
        request = said;
        if (AgentService.instance() != null) {
            finish(); // before run(): progress then goes to the overlay, not this closing panel
            loop.run(said, new Relay(getApplicationContext()));
            return;
        }
        working = true;
        showTurns(null);
        transcript.setTextColor(theme.text);
        transcript.setText(quoted(said));
        clearSteps();
        hint.setText("Thinking");
        levelTrack.setVisibility(View.GONE);
        speakLook(false);
        stopButton.setText("Stop");
        loop.run(said, new Relay(getApplicationContext()));
    }

    /** Stop while listening or working; Close when idle. */
    private void stopOrClose() {
        if (listening) {
            cancelListening();
            if (transcript.getText().length() == 0) {
                showPrompt();
            }
            idle(READY_HINT);
        } else if (working) {
            AgentLoop.get(this).cancel();
            idle("Stopped");
        } else {
            finish();
        }
    }

    private void done(String text, boolean error) {
        showTurns(request);
        transcript.setTextColor(error ? theme.live : theme.text);
        transcript.setText(text);
        idle("Press OK on Speak to follow up, or BACK to close");
    }

    private void idle(String hintText) {
        listening = false;
        working = false;
        hint.setText(hintText);
        levelTrack.setVisibility(View.GONE);
        speakLook(false);
        stopButton.setText("Close");
    }

    private void showPrompt() {
        transcript.setTextColor(theme.textSecondary);
        transcript.setText(PROMPT);
    }

    /** The finished turns from the last three minutes, then now ("You: ...") when it's done. */
    private void showTurns(String now) {
        List<String> lines = new ArrayList<>();
        for (String[] turn : earlier) {
            lines.add("You: " + turn[0]);
            lines.add(turn[1]);
        }
        if (now != null) {
            lines.add("You: " + now);
        }
        conversation.removeAllViews();
        for (int i = Math.max(0, lines.size() - MAX_TURN_LINES); i < lines.size(); i++) {
            String line = lines.get(i);
            boolean mine = line.startsWith("You: ");
            conversation.addView(text(line, 15, mine ? theme.textSecondary
                    : (theme.text & 0xFFFFFF) | 0xD9000000, Typeface.DEFAULT));
        }
        conversation.setVisibility(lines.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void addStep(String text) {
        for (int i = 0; i < steps.getChildCount(); i++) {
            ((TextView) steps.getChildAt(i)).setTextColor(theme.textSecondary);
        }
        if (steps.getChildCount() >= MAX_STEP_LINES) {
            steps.removeViewAt(0);
        }
        steps.addView(text("✓  " + text, 14, theme.text, Typeface.DEFAULT));
        steps.setVisibility(View.VISIBLE);
    }

    private void clearSteps() {
        steps.removeAllViews();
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
        hideKeyboard();
        transcript.setTextColor(theme.text);
        transcript.setText(question);
        hint.setText("Answer within 30 seconds, or it's cancelled");
        confirmRow.setVisibility(View.VISIBLE);
        noButton.requestFocus(); // the safe answer
    }

    private void answer(boolean yes) {
        AgentLoop.get(this).answerConfirm(yes);
        closeConfirm();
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
        transcript.setText(request == null ? "" : quoted(request));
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

        // Darkens the bottom of the picture so the card reads over bright video.
        View scrim = new View(this);
        GradientDrawable fade = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x00000000, (theme.backgroundBottom & 0xFFFFFF) | 0xB3000000});
        fade.setDither(true); // TVs band
        scrim.setBackground(fade);
        root.addView(scrim, new FrameLayout.LayoutParams(MATCH,
                getResources().getDisplayMetrics().heightPixels * 3 / 5, Gravity.BOTTOM));

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(px(28), px(18), px(28), px(20));
        GradientDrawable card = rounded(theme.panel, Math.min(theme.cornerRadiusDp, 24));
        card.setStroke(px(1), theme.outline);
        panel.setBackground(card);
        FrameLayout.LayoutParams panelParams = new FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM);
        panelParams.setMargins(px(48), 0, px(48), px(24)); // TV safe area
        root.addView(panel, panelParams);

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(caps("Assistant", theme.accentText), new LinearLayout.LayoutParams(0, WRAP, 1));
        TextView model = text(AgentPrefs.model(this, AgentPrefs.provider(this)), 14, theme.textSecondary,
                Typeface.DEFAULT);
        model.setMaxWidth(px(360));
        header.addView(model);
        panel.addView(header);

        conversation = new LinearLayout(this);
        conversation.setOrientation(LinearLayout.VERTICAL);
        panel.addView(conversation, margins(MATCH, WRAP, 8));

        transcript = text("", 26, theme.text, MEDIUM);
        transcript.setSingleLine(false);
        transcript.setMaxLines(3);
        transcript.setLineSpacing(px(2), 1f);
        panel.addView(transcript, margins(MATCH, WRAP, 6));

        LinearLayout status = new LinearLayout(this);
        status.setGravity(Gravity.CENTER_VERTICAL);
        FrameLayout track = new FrameLayout(this);
        track.setBackground(rounded(theme.mutedFill, 3));
        level = new View(this);
        level.setBackground(rounded(theme.accent, 3));
        level.setPivotX(0);
        track.addView(level, new FrameLayout.LayoutParams(MATCH, MATCH));
        levelTrack = track;
        LinearLayout.LayoutParams trackParams = new LinearLayout.LayoutParams(px(48), px(6));
        trackParams.rightMargin = px(12);
        status.addView(levelTrack, trackParams);
        hint = text("", 14, theme.textSecondary, Typeface.DEFAULT);
        status.addView(hint, new LinearLayout.LayoutParams(0, WRAP, 1));
        panel.addView(status, margins(MATCH, WRAP, 6));

        steps = new LinearLayout(this);
        steps.setOrientation(LinearLayout.VERTICAL);
        panel.addView(steps, margins(MATCH, WRAP, 8));

        confirmRow = new LinearLayout(this);
        confirmRow.addView(button("Yes", () -> answer(true)), new LinearLayout.LayoutParams(WRAP, px(CONTROL_DP)));
        noButton = button("No", () -> answer(false));
        LinearLayout.LayoutParams noParams = new LinearLayout.LayoutParams(WRAP, px(CONTROL_DP));
        noParams.leftMargin = px(12);
        confirmRow.addView(noButton, noParams);
        confirmRow.setVisibility(View.GONE);
        panel.addView(confirmRow, margins(MATCH, WRAP, 14));

        LinearLayout input = new LinearLayout(this);
        input.setGravity(Gravity.CENTER_VERTICAL);
        input.addView(fieldPill(), new LinearLayout.LayoutParams(0, px(CONTROL_DP), 1));
        speakButton = button("Speak", () -> {
            if (listening && recognizer != null) {
                recognizer.stopListening(); // done talking: results follow
            } else {
                startListening();
            }
        });
        speakButton.setMinWidth(px(128));
        LinearLayout.LayoutParams speakParams = new LinearLayout.LayoutParams(WRAP, px(CONTROL_DP));
        speakParams.leftMargin = px(12);
        input.addView(speakButton, speakParams);
        stopButton = button("Close", this::stopOrClose);
        LinearLayout.LayoutParams stopParams = new LinearLayout.LayoutParams(WRAP, px(CONTROL_DP));
        stopParams.leftMargin = px(12);
        input.addView(stopButton, stopParams);
        panel.addView(input, margins(MATCH, WRAP, 16));
        return root;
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
        field.setTextSize(18);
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

    /** Speak turns accent while the microphone is open. */
    private void speakLook(boolean on) {
        speakButton.setText(on ? "Listening" : "Speak");
        speakButton.setTextColor(on ? theme.onAccent : theme.text);
        if (on) {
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

    private TextView text(String value, int sp, int colour, Typeface typeface) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(sp);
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

    /** Sends a run's progress to the open panel, else AgentService's overlay, else a toast. */
    private static final class Relay implements AgentLoop.Listener {

        private final Context app;

        Relay(Context app) {
            this.app = app;
        }

        @Override
        public void onStatus(String text) {
            AssistantActivity panel = panel();
            AgentOverlay overlay = overlay();
            if (panel != null) {
                panel.hint.setText(text);
            } else if (overlay != null) {
                overlay.show("Assistant", text);
            }
        }

        @Override
        public void onStep(String toolName, String args, String result) {
            AssistantActivity panel = panel();
            if (panel != null) {
                panel.addStep(AgentLoop.describe(toolName, args));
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
            if (AgentPrefs.speakReplies(app)) {
                AgentLoop.get(app).speak(text);
            }
            AssistantActivity panel = panel();
            AgentOverlay overlay = overlay();
            if (panel != null) {
                panel.done(text, error);
            } else if (overlay != null) {
                overlay.reply(text, Math.min(15000, 4000 + 60L * text.length()));
            } else {
                Toast.makeText(app, text, Toast.LENGTH_LONG).show();
            }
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
