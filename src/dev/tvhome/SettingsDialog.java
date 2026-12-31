package dev.tvhome;

import android.Manifest;
import android.app.Activity;
import android.app.Dialog;
import android.app.role.RoleManager;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.Voice;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.method.PasswordTransformationMethod;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.animation.DecelerateInterpolator;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * TV Home's settings, a full-screen page in the same visual language as Home and the channel
 * browser, laid out like Android TV's settings: a rail of categories on the left and the chosen
 * category's rows in a panel on the right, under a breadcrumb and title. Driven by the D-pad
 * alone: UP/DOWN move, RIGHT or OK enters the panel, OK opens a page or steps a value, LEFT/RIGHT
 * step a value ("‹ Normal ›"), LEFT at the panel's edge returns to the rail, and BACK goes up a
 * page, then to the rail, then closes.
 *
 * Every change is saved immediately and the page redraws in the new theme, so Look & feel's live
 * preview, the theme grid and the background update as you move, with no stale old-theme Home
 * showing behind a side panel. onChanged runs once when settings close, so Home rebuilds in the
 * new look without losing the dialog.
 */
final class SettingsDialog {

    private static final int SIDE_DP = 48;
    private static final int TOP_DP = 24;
    private static final int BOTTOM_DP = 24;
    private static final int RAIL_DP = 216;
    private static final int RAIL_GAP_DP = 24;
    private static final int RAIL_ITEM_DP = 48;
    private static final int PANEL_PAD_DP = 8;
    private static final int ROW_HEIGHT_DP = 56;
    private static final int TALL_ROW_DP = 68;
    private static final int PREVIEW_ROW_DP = 82;
    private static final int THEME_CELL_DP = 124;
    private static final int ACCENT_CELL_DP = 86;
    /** The rail; each category's own page is titled with its name. */
    private static final String[] CATEGORIES = {"Look & feel", "Home", "TV channels", "Assistant", "System",
            "Backup & about"};
    private static final int TV_CHANNELS = 2;
    private static final String BACKUP_NAME = "tvhome-settings.json";

    /** Each reads at 5.7:1 or more on Midnight; Theme.accentFor adjusts them where they would not show. */
    private static final int[] ACCENTS = {0xFF4F8CFF, 0xFF22D3EE, 0xFF2DD4BF, 0xFF4ADE80, 0xFFA3E635,
            0xFFFACC15, 0xFFFB923C, 0xFFF87171, 0xFFF472B6, 0xFFE879F9, 0xFFA78BFA, 0xFFFFFFFF};
    private static final String[] ACCENT_NAMES = {"Blue", "Cyan", "Teal", "Green", "Lime", "Yellow",
            "Orange", "Red", "Pink", "Magenta", "Violet", "White"};
    private static final int[] RADII = {-1, 0, 8, 12, 16, 24};
    private static final int[] DIMS = {0, 20, 40, 60, 80};
    private static final String[] BLUR_NAMES = {"Off", "Soft", "Strong"};
    private static final float[] UI_SCALES = {0.9f, 1f, 1.1f};
    private static final String[] UI_SCALE_NAMES = {"Compact", "Normal", "Large"};
    private static final float[] ZOOMS = {1f, 1.05f, 1.10f, 1.15f};
    private static final String[] ZOOM_NAMES = {"Off", "Subtle", "Normal", "Big"};
    private static final int[] GLOWS = {0, 30, 60, 100};
    private static final String[] GLOW_NAMES = {"Off", "Low", "Medium", "High"};
    private static final String[] CLOCK_STYLES = {"large", "compact", "hidden"};
    private static final String[] CLOCK_STYLE_NAMES = {"Large", "Compact", "Hidden"};
    private static final String[] APP_SORTS = {"az", "recent", "most"};
    private static final String[] APP_SORT_NAMES = {"A–Z", "Recent", "Most used"};
    private static final int[] IDLE_CLOCK_MINS = {0, 5, 10, 30};
    private static final String[] IDLE_CLOCK_NAMES = {"Off", "After 5 min", "After 10 min", "After 30 min"};
    private static final int[] SLEEP_MINS = {0, 15, 30, 45, 60, 90};
    private static final String[] SLEEP_NAMES = {"Off", "15 min", "30 min", "45 min", "60 min", "90 min"};
    private static final String[] PROVIDERS = {AgentPrefs.ANTHROPIC, AgentPrefs.OPENAI, AgentPrefs.OPENROUTER,
            AgentPrefs.KILO, AgentPrefs.OPENCODE};
    private static final String[] PROVIDER_NAMES = {"Claude compatible", "OpenAI compatible", "OpenRouter",
            "Kilo Code", "OpenCode"};
    private static final String[] RECOGNIZERS = {AgentPrefs.RECOGNIZER_GOOGLE,
            AgentPrefs.RECOGNIZER_GROQ, AgentPrefs.RECOGNIZER_DEEPGRAM, AgentPrefs.RECOGNIZER_GEMINI,
            AgentPrefs.RECOGNIZER_SARVAM};
    private static final String[] RECOGNIZER_NAMES = {"Google", "Groq Whisper", "Deepgram Nova-3", "Gemini",
            "Sarvam Saaras"};
    private static final String[] GROQ_SPEECH_MODELS = {"whisper-large-v3-turbo", "whisper-large-v3"};
    private static final String[] GROQ_SPEECH_NAMES = {"Whisper large-v3 turbo", "Whisper large-v3"};
    private static final String[] GEMINI_SPEECH_MODELS = {"gemini-3.5-transcribe", "gemini-transcribe-1",
            "gemini-3.5-flash-lite", "gemini-2.5-flash"};
    private static final String[] GEMINI_SPEECH_NAMES = {"Gemini 3.5 Transcribe", "Gemini Transcribe 1",
            "Gemini 3.5 Flash-Lite", "Gemini 2.5 Flash"};
    private static final String[] SARVAM_SPEECH_MODELS = {"saaras:v4", "saaras:v3"};
    private static final String[] SARVAM_SPEECH_NAMES = {"Saaras v4 · Tanglish codemix", "Saaras v3"};
    private static final String[] VOICE_ENGINES = {AgentPrefs.VOICE_SYSTEM, AgentPrefs.VOICE_SARVAM};
    private static final String[] VOICE_ENGINE_NAMES = {"System voices", "Sarvam cloud"};
    private static final String[] SARVAM_VOICES = {"", "meenakshi_ta_narration", "thenmozhi_ta_customer",
            "nila_ta_customer", "gokul_ta_narration", "vijay_ta_narration", "aravind_ta_ads",
            "arun_ta_customer", "ilango_ta_customer", "senthil_ta_documentary", "simran_en_conversation",
            "aditi_en_stories", "shubh_en_narration", "dev_en_conversational"};
    private static final String[] SARVAM_VOICE_NAMES = {"Auto (by language)",
            "Meenakshi · Tamil narration", "Thenmozhi · Tamil customer", "Nila · Tamil customer",
            "Gokul · Tamil narration", "Vijay · Tamil narration", "Aravind · Tamil ads",
            "Arun · Tamil customer", "Ilango · Tamil customer", "Senthil · Tamil documentary",
            "Simran · English conversation", "Aditi · English stories", "Shubh · English narration",
            "Dev · English conversation"};
    private static final int[] MAX_STEPS = {10, 15, 25, 40};
    private static final String[] MAX_STEP_NAMES = {"10", "15", "25", "40"};
    private static final float[] VOICE_SPEEDS = {0.8f, 1f, 1.2f, 1.4f};
    private static final String[] VOICE_SPEED_NAMES = {"0.8×", "Normal", "1.2×", "1.4×"};
    private static final float[] VOICE_PITCHES = {0.8f, 1f, 1.2f};
    private static final String[] VOICE_PITCH_NAMES = {"Lower", "Normal", "Higher"};
    private static final String[] PANEL_POSITIONS = {AgentPrefs.BOTTOM, AgentPrefs.TOP, AgentPrefs.SIDE};
    private static final String[] PANEL_POSITION_NAMES = {"Bottom", "Top", "Right side"};
    private static final String[] PANEL_STYLES = {AgentPrefs.FOLLOW, AgentPrefs.SOLID, AgentPrefs.TRANSLUCENT};
    private static final String[] PANEL_STYLE_NAMES = {"Follow TV Home", "Solid", "Translucent"};
    private static final float[] TEXT_SCALES = {1f, 1.15f, 1.3f};
    private static final String[] TEXT_SCALE_NAMES = {"Normal", "Large", "Extra large"};
    private static final String[] CORNERS = {AgentPrefs.BOTTOM_RIGHT, AgentPrefs.BOTTOM_LEFT, AgentPrefs.TOP_RIGHT,
            AgentPrefs.TOP_LEFT};
    private static final String[] CORNER_NAMES = {"Bottom right", "Bottom left", "Top right", "Top left"};
    private static final int[] HOLD_SECONDS = {4, 8, 15, 30, 60, 0};
    private static final String[] HOLD_NAMES = {"4 s", "8 s", "15 s", "30 s", "60 s", "Until next request"};
    private static final String[] IPTV_TYPES = {IptvSource.M3U, IptvSource.XTREAM, IptvSource.STALKER};
    /** IPTV source page titles by type; "New " in front while one is being added. */
    private static final String[] IPTV_TYPE_TITLES = {"M3U playlist", "Xtream Codes account", "Stalker portal"};
    private static final String[] IPTV_PLAYER_NAMES = {"Auto", "Built-in", "VLC", "Kodi"};
    private static final String IPTV_EASIER = "Easier from a computer: tools/iptv-config.sh";
    /** Model rows drawn at most: OpenRouter lists over 300 models, and each row is a few views. */
    private static final int MAX_MODELS = 300;

    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private static final Typeface BOLD = Typeface.create("sans-serif", Typeface.BOLD);

    private final Activity activity;
    private final Runnable onChanged;
    private final Dialog dialog;
    private final LinearLayout shell;
    private final LinearLayout rail;
    private final List<TextView> railItems = new ArrayList<>();
    /** The theme the rail was drawn in; a theme change draws it again. */
    private Theme railTheme;
    private final FrameLayout pageHost;
    private final float dp;
    private Theme theme;
    /** The rail category whose pages the panel shows, and where settings open next time. */
    private int category;
    private static int lastCategory;
    /** A category page waiting to be drawn while the rail moves, so a held key draws only the last. */
    private Runnable pendingCategory;
    /**
     * False until the window first has focus. Focus asked for before the first layout is dropped and
     * the first rail item gets it instead, so the rail ignores focus until then and the window
     * focuses the start row itself: the rail item, or the panel when startInContent.
     */
    private boolean started;
    private boolean startInContent;
    /** BACK from a category's own page: focus returns to its rail item. */
    private final Runnable toRail = this::focusRail;
    /** Leaves the page on screen; toRail on a category's own page. */
    private Runnable back;
    /** Draws the page on screen again after a change. */
    private Runnable redraw;
    private String pageTitle;
    /** Titles from the category's own page down to the page on screen, for the breadcrumb. */
    private final List<String> trail = new ArrayList<>();
    /** Where RIGHT or OK from the rail lands: the page's preferred, remembered or first row. */
    private View pageFocus;
    /** The last view focused in the panel, so LEFT then RIGHT comes back to it. */
    private View lastContentFocus;
    /** Per page title, the row index and label to focus when that page is drawn again. */
    private final Map<String, Integer> focusByPage = new HashMap<>();
    private final Map<String, String> focusLabelByPage = new HashMap<>();
    /** Redraws a source list or source page once per batch of IptvStore changes. */
    private final Runnable redrawSources = this::redrawSourcePage;
    private final Runnable onIptvChanged = this::iptvChanged;
    /** The last export, import or reset, shown on the Backup page. */
    private String backupStatus;
    private boolean changed;
    /** Assistant page: the last Test connection result, null before one runs. */
    private String testStatus;
    /** Models page: the list fetched for modelsFor (provider, URL, key and filter), or its error. */
    private String modelsFor;
    private List<LlmClient.Model> models;
    private String modelsError;
    /** Permissions page: whether local ADB works (null until checked), the line under it, a check running. */
    private Boolean adbOk;
    private String adbDetail;
    private boolean adbBusy;
    /** 1 while the primary key page waits for a key, 2 for the secondary key, 0 normally. */
    private volatile int captureTarget;
    /** The key whose UP is swallowed after capture or cancel so it can't act on the next page. */
    private int captureSwallowKey;
    /** Shown under the key capture heading when a reserved key is pressed. */
    private String captureMessage;
    /** Reply voice page: engine voices loaded once for the speech language, and its own connection. */
    private TextToSpeech voicesTts;
    private List<Voice> voices;
    private String voicesLocale = "";
    private boolean voicesLoading;
    private String voicesError;
    /** Test voice page: the recording while one runs, its outcome, and the last sample's report. */
    private VoiceInput voiceTest;
    private String voiceTestStatus;
    private String voiceSampleStatus;
    /** IPTV pages: the saved source being edited, or a new one not saved yet (then iptvId is null). */
    private String iptvId;
    private IptvSource iptvDraft;
    /** The last Refresh of the source being edited failed with this, or null. */
    private String iptvError;
    /** The source a Refresh from here is loading, or null. */
    private String iptvLoading;
    /** Extra headers page: the header being edited, null when adding one. */
    private String iptvHeader;
    /** TV provider page: the last error or note, and the type they belong to. */
    private String providerError;
    private String providerNotice;
    private String providerErrorType;
    /** A sign-in, OTP or sign-out running, and the provider type it runs for. One at a time. */
    private String providerBusy;
    private String providerBusyType;
    /** TV provider page: secret typed on this screen, kept in memory until sign-in succeeds. */
    private String providerSecret = "";

    private static volatile SettingsDialog openSettings;
    /** Draws pattern and picture wallpapers off the main thread, one at a time. */
    private static final ExecutorService WALLPAPERS = Executors.newSingleThreadExecutor(
            r -> new Thread(r, "wallpaper"));
    /** Counts showWallpaper() calls, so a render a later change replaced is skipped. */
    private volatile int wallpaperRequests;

    /** True while the key binding page in Settings is waiting for a remote key. */
    static boolean capturingKey() {
        SettingsDialog panel = openSettings;
        return panel != null && panel.captureTarget != 0;
    }

    static void show(Activity activity, Runnable onChanged) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        new SettingsDialog(activity, onChanged).open(lastCategory);
    }

    /** Opens settings at TV channels, on the first IPTV source: the channel browser's Manage IPTV sources. */
    static void openIptvSources(Activity activity, Runnable onChanged) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        SettingsDialog settings = new SettingsDialog(activity, onChanged);
        settings.open(TV_CHANNELS);
        settings.showChannelSources("iptv");
        settings.enterContent();
    }

    /** Opens settings at TV channels, on the first TV provider. */
    static void openTvProviders(Activity activity, Runnable onChanged) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        SettingsDialog settings = new SettingsDialog(activity, onChanged);
        settings.open(TV_CHANNELS);
        settings.showChannelSources("providers");
        settings.enterContent();
    }

    /** Opens one TV provider's page, or the TV providers list when the type is unknown. */
    static void openTvProvider(Activity activity, Runnable onChanged, String type) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        OttProvider provider = OttProviders.get(type);
        if (provider == null) {
            openTvProviders(activity, onChanged);
            return;
        }
        SettingsDialog settings = new SettingsDialog(activity, onChanged);
        settings.open(TV_CHANNELS);
        settings.openProviderPage(provider);
        settings.enterContent();
    }

    /** Closes settings if they are showing (the Home key calls this). */
    static void dismissOpen() {
        SettingsDialog panel = openSettings;
        if (panel != null) {
            panel.dialog.dismiss();
        }
    }

    private SettingsDialog(Activity activity, Runnable onChanged) {
        this.activity = activity;
        this.onChanged = onChanged;
        dp = activity.getResources().getDisplayMetrics().density;
        theme = Theme.current(activity);

        FrameLayout root = new FrameLayout(activity);
        shell = new LinearLayout(activity);
        FrameLayout.LayoutParams shellParams = new FrameLayout.LayoutParams(MATCH, MATCH);
        shellParams.setMargins(px(SIDE_DP), px(TOP_DP), px(SIDE_DP), px(BOTTOM_DP));
        root.addView(shell, shellParams);
        // UP and DOWN stay on the rail; RIGHT lands on the panel's remembered or first row.
        rail = new LinearLayout(activity) {
            @Override
            public View focusSearch(View focused, int direction) {
                if (direction == View.FOCUS_RIGHT) {
                    flushCategory();
                    return contentTarget();
                }
                View next = super.focusSearch(focused, direction);
                return next != null && inside(this, next) ? next : null;
            }
        };
        rail.setOrientation(LinearLayout.VERTICAL);
        shell.addView(rail, new LinearLayout.LayoutParams(px(RAIL_DP), MATCH));
        // Focus never wanders out of the panel, except LEFT at its edge, which returns to the rail.
        pageHost = new FrameLayout(activity) {
            @Override
            public View focusSearch(View focused, int direction) {
                View next = super.focusSearch(focused, direction);
                if (next != null && inside(this, next)) {
                    return next;
                }
                return direction == View.FOCUS_LEFT ? railItems.get(category) : null;
            }
        };
        LinearLayout.LayoutParams hostParams = new LinearLayout.LayoutParams(0, MATCH, 1);
        hostParams.leftMargin = px(RAIL_GAP_DP);
        shell.addView(pageHost, hostParams);

        dialog = new Dialog(activity, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen);
        dialog.setContentView(root);
        Window window = dialog.getWindow();
        window.setBackgroundDrawable(Wallpaper.background(activity, theme));
        window.setWindowAnimations(0); // the page fades in itself, unless motion is reduced
        dialog.setOnKeyListener((d, keyCode, event) -> {
            if (captureTarget != 0 && captureKey(keyCode, event)) {
                return true;
            }
            if (captureSwallowKey != 0) {
                if (keyCode == captureSwallowKey) {
                    if (event.getAction() == KeyEvent.ACTION_UP) {
                        captureSwallowKey = 0;
                    }
                    return true;
                }
                if (event.getAction() == KeyEvent.ACTION_DOWN) {
                    captureSwallowKey = 0;
                }
            }
            if (keyCode != KeyEvent.KEYCODE_BACK) {
                return false;
            }
            if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) {
                if (rail.hasFocus() || back == null) {
                    dialog.dismiss();
                } else {
                    back.run();
                }
            }
            return true;
        });
        dialog.setOnDismissListener(d -> {
            if (openSettings == this) {
                openSettings = null;
            }
            IptvStore.removeListener(onIptvChanged);
            if (changed && !activity.isDestroyed()) {
                onChanged.run();
            }
            stopVoiceTest();
            shutdownVoices();
            AgentService.refreshBubble();
        });
        ViewTreeObserver observer = window.getDecorView().getViewTreeObserver();
        observer.addOnWindowFocusChangeListener(hasFocus -> {
            if (!hasFocus) {
                return;
            }
            if (!started) {
                started = true;
                View target = startInContent ? contentTarget() : railItems.get(category);
                if (target == null || !target.requestFocus()) {
                    focusRail();
                }
            }
            // Back from Accessibility settings, the microphone prompt or the TV's debugging prompt.
            if ("Permissions".equals(pageTitle)) {
                redraw.run();
            }
        });
        observer.addOnGlobalFocusChangeListener((oldFocus, newFocus) -> {
            if (newFocus != null && inside(pageHost, newFocus)) {
                lastContentFocus = newFocus;
            }
        });
        IptvStore.addListener(onIptvChanged);
        openSettings = this;
    }

    /** Shows settings with focus on the category's rail item and its page in the panel. */
    private void open(int start) {
        category = start;
        dialog.show();
        buildRail();
        showCategory(start);
        focusRail();
        if (!Prefs.reducedMotion(activity)) {
            shell.setAlpha(0f);
            shell.setTranslationY(px(12));
            shell.animate().alpha(1f).translationY(0).setDuration(200)
                    .setInterpolator(new DecelerateInterpolator()).start();
        }
    }

    // --- Rail ------------------------------------------------------------------------------------

    /** The rail: "Settings" level with the page titles, then a row per category. */
    private void buildRail() {
        railTheme = theme;
        rail.removeAllViews();
        railItems.clear();
        rail.addView(titleBlock("", "Settings", "TV Home " + versionName()));
        ColorStateList labels = new ColorStateList(new int[][]{{android.R.attr.state_focused},
                {android.R.attr.state_selected}, {}}, new int[]{theme.text, theme.text, theme.textSecondary});
        for (int i = 0; i < CATEGORIES.length; i++) {
            int index = i;
            TextView item = text(CATEGORIES[i], 17, theme.text, MEDIUM);
            item.setTextColor(labels);
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.setSingleLine(true);
            item.setEllipsize(TextUtils.TruncateAt.END);
            item.setPadding(px(16), 0, px(12), 0);
            item.setFocusable(true);
            item.setClickable(true);
            item.setDefaultFocusHighlightEnabled(false);
            item.setBackground(railBackground());
            item.setSelected(i == category);
            item.setOnClickListener(v -> enterContent());
            item.setOnFocusChangeListener((v, hasFocus) -> {
                if (hasFocus && started && index != category) {
                    selectCategory(index);
                }
            });
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH, px(RAIL_ITEM_DP));
            params.bottomMargin = px(4);
            rail.addView(item, params);
            railItems.add(item);
        }
    }

    /** The rail moved: the panel shows the category's page once the rail stops (or RIGHT is pressed). */
    private void selectCategory(int index) {
        category = index;
        for (int i = 0; i < railItems.size(); i++) {
            railItems.get(i).setSelected(i == index);
        }
        pageHost.removeCallbacks(pendingCategory);
        pendingCategory = () -> {
            pendingCategory = null;
            showCategory(index);
        };
        pageHost.postDelayed(pendingCategory, 60);
    }

    private void flushCategory() {
        if (pendingCategory != null) {
            pageHost.removeCallbacks(pendingCategory);
            pendingCategory.run();
        }
    }

    private void showCategory(int index) {
        lastCategory = index;
        switch (index) {
            case 0: showLookAndFeel(); break;
            case 1: showHome(); break;
            case TV_CHANNELS: showChannelSources(); break;
            case 3: showAssistant(); break;
            case 4: showSystem(); break;
            default: showBackupAbout(); break;
        }
    }

    private void focusRail() {
        railItems.get(category).requestFocus();
    }

    /** RIGHT or OK on the rail: into the panel, on the row last focused there or the page's own pick. */
    private void enterContent() {
        startInContent |= !started;
        flushCategory();
        View target = contentTarget();
        if (target != null) {
            target.requestFocus();
        }
    }

    private View contentTarget() {
        if (lastContentFocus != null && inside(pageHost, lastContentFocus) && lastContentFocus.isFocusable()) {
            return lastContentFocus;
        }
        return pageFocus != null && inside(pageHost, pageFocus) ? pageFocus : firstFocusable(pageHost);
    }

    private static boolean inside(ViewGroup parent, View view) {
        for (Object p = view.getParent(); p instanceof View; p = ((View) p).getParent()) {
            if (p == parent) {
                return true;
            }
        }
        return false;
    }

    // --- Pages -----------------------------------------------------------------------------------

    /** Theme, accent, wallpaper, shape and motion, under a live preview of Home. */
    private void showLookAndFeel() {
        LinearLayout rows = page("Look & feel", this::showLookAndFeel, toRail);
        int columns = Math.max(3, Math.min(Prefs.columns(activity), 7));
        int inner = panelWidth() - 2 * px(14);
        int gap = px(10);
        int tileWidth = (inner - (columns - 1) * gap) / columns;
        int tileHeight = Math.round(tileWidth * 9 / 16f);
        LinearLayout.LayoutParams previewParams = new LinearLayout.LayoutParams(MATCH,
                2 * px(14) + px(64) + px(8) + tileHeight);
        previewParams.bottomMargin = px(8);
        rows.addView(previewCard(columns, tileWidth, tileHeight), previewParams);

        groupLabel(rows, "Theme");
        link(rows, "Theme", null, theme.label(activity), this::showThemes);
        int accent = Prefs.accentOverride(activity);
        row(rows, dot(theme.accent, 12), "Accent colour", null, valueWithChevron(accentName(accent)),
                this::showAccents);

        groupLabel(rows, "Background");
        boolean wallpaperOn = Prefs.wallpaperEnabled(activity);
        link(rows, "Wallpaper", wallpaperOn ? null : "Wallpaper is off",
                Wallpaper.name(Prefs.wallpaper(activity)), this::showWallpapers);
        // Dim and blur only change a shown wallpaper, and blur only a pattern or picture.
        if (wallpaperOn) {
            String[] dims = new String[DIMS.length];
            for (int i = 0; i < DIMS.length; i++) {
                dims[i] = DIMS[i] == 0 ? "Off" : DIMS[i] + " %";
            }
            choiceRow(rows, "Wallpaper dim", dims, nearest(DIMS, Prefs.wallpaperDim(activity)), i -> {
                Prefs.setWallpaperDim(activity, DIMS[i]);
                saved();
            });
        }
        if (wallpaperOn && Wallpaper.blurs(Prefs.wallpaper(activity))) {
            choiceRow(rows, "Background blur", BLUR_NAMES, Prefs.backgroundBlur(activity), i -> {
                Prefs.setBackgroundBlur(activity, i);
                saved();
            });
        }
        toggleRow(rows, "Translucent panels", "Let the background show through panels and cards",
                Prefs.translucentPanels(activity), on -> Prefs.setTranslucentPanels(activity, on));

        groupLabel(rows, "Shape & scale");
        String[] radii = new String[RADII.length];
        for (int i = 0; i < RADII.length; i++) {
            radii[i] = RADII[i] < 0 ? "Theme (" + Theme.find(theme.id).cornerRadiusDp + ")" : RADII[i] + " dp";
        }
        choiceRow(rows, "Corner radius", radii, nearest(RADII, Prefs.cornerRadiusOverride(activity)), i -> {
            Prefs.setCornerRadiusOverride(activity, RADII[i]);
            saved();
        });
        choiceRow(rows, "UI scale", UI_SCALE_NAMES, nearest(UI_SCALES, Prefs.uiScale(activity)), i -> {
            Prefs.setUiScale(activity, UI_SCALES[i]);
            saved();
        });

        groupLabel(rows, "Motion");
        choiceRow(rows, "Focus zoom", ZOOM_NAMES, nearest(ZOOMS, Prefs.focusScale(activity)), i -> {
            Prefs.setFocusScale(activity, ZOOMS[i]);
            saved();
        });
        choiceRow(rows, "Glow", GLOW_NAMES, nearest(GLOWS, Prefs.glowStrength(activity)), i -> {
            Prefs.setGlowStrength(activity, GLOWS[i]);
            saved();
        });
        toggleRow(rows, "Reduced motion", "Turns off the zoom, slide-ins and fades",
                Prefs.reducedMotion(activity), on -> Prefs.setReducedMotion(activity, on));
        focus(rows, null);
    }

    private void showThemes() {
        LinearLayout rows = page("Theme", this::showThemes, this::showLookAndFeel);
        List<View> cells = new ArrayList<>();
        View current = null;
        for (Theme option : Theme.all()) {
            View cell = themeCell(option);
            cells.add(cell);
            if (option.id.equals(theme.id)) {
                current = cell;
            }
        }
        addGrid(rows, cells, 2, THEME_CELL_DP, 12, 6, 12);
        focus(rows, current);
    }

    private void showAccents() {
        LinearLayout rows = page("Accent colour", this::showAccents, this::showLookAndFeel);
        int accent = Prefs.accentOverride(activity);
        List<View> cells = new ArrayList<>();
        View current = null;
        View themeDefault = accentCell("Theme default", Theme.find(theme.id).accent, accent == 0, 0);
        cells.add(themeDefault);
        if (accent == 0) {
            current = themeDefault;
        }
        for (int i = 0; i < ACCENTS.length; i++) {
            // Each swatch shows the colour as this theme will use it (lifted or darkened to show).
            View cell = accentCell(ACCENT_NAMES[i], Theme.find(theme.id).accentFor(ACCENTS[i]),
                    accent == ACCENTS[i], ACCENTS[i]);
            cells.add(cell);
            if (accent == ACCENTS[i]) {
                current = cell;
            }
        }
        addGrid(rows, cells, 4, ACCENT_CELL_DP, 10, 4, 6);
        focus(rows, current);
    }

    private void showWallpapers() {
        LinearLayout rows = page("Wallpaper", this::showWallpapers, this::showLookAndFeel);
        toggleRow(rows, "Enable wallpaper", "Show the picked background behind Home and menus",
                Prefs.wallpaperEnabled(activity), on -> Prefs.setWallpaperEnabled(activity, on));
        String chosen = Prefs.wallpaper(activity);
        File image = Wallpaper.customImage(activity);
        View current = null;
        for (String id : Wallpaper.IDS) {
            boolean custom = Wallpaper.CUSTOM.equals(id);
            Bitmap picture = Wallpaper.optionPreview(activity, theme, id, px(112), px(63));
            View preview = thumb(picture, Math.min(theme.cornerRadiusDp, 8));
            // Preview has no LayoutParams yet, which row() reads as "this is a wide preview row".
            String detail = !custom ? null : image != null ? image.getName() : "No picture found";
            TextView tick = text(id.equals(chosen) ? "✓" : "", 20, theme.accentText);
            tick.setTypeface(BOLD);
            View row = row(rows, preview, Wallpaper.name(id), detail, tick, () -> {
                if (custom && Wallpaper.customImage(activity) == null) {
                    Toast.makeText(activity, "Put a picture at " + shown(Wallpaper.customImagePlaces(activity).get(0))
                            + " first", Toast.LENGTH_LONG).show();
                    return;
                }
                if (custom && Prefs.wallpaperDim(activity) == 0) {
                    Prefs.setWallpaperDim(activity, 40); // keeps text readable over a photo
                }
                // Picking the custom image again reloads it after a new one is pushed.
                Prefs.setWallpaper(activity, id);
                Prefs.setWallpaperEnabled(activity, true);
                saved();
            });
            if (id.equals(chosen)) {
                current = row;
            }
        }
        rows.addView(line("Custom image: a JPG, PNG or WebP at", 14, theme.textSecondary));
        rows.addView(line(shown(Wallpaper.customImagePlaces(activity).get(0)), 14, theme.text));
        rows.addView(line("Pick it again after replacing the file. Bright pictures are dimmed a little"
                + " more than the Wallpaper dim setting, so text on them stays readable.", 14, theme.textSecondary));
        focus(rows, current);
    }

    /** Home's rows and tiles, then its clock and status. */
    private void showHome() {
        LinearLayout rows = page("Home", this::showHome, toRail);
        groupLabel(rows, "Rows and tiles");
        link(rows, "Sections", "Show, hide and reorder Home's rows",
                Prefs.sections(activity).size() + " of " + Prefs.SECTION_IDS.size(), this::showSections);
        String[] columns = new String[Prefs.MAX_COLUMNS - Prefs.MIN_COLUMNS + 1];
        for (int i = 0; i < columns.length; i++) {
            columns[i] = String.valueOf(Prefs.MIN_COLUMNS + i);
        }
        choiceRow(rows, "Tiles per row", columns, Prefs.columns(activity) - Prefs.MIN_COLUMNS, i -> {
            Prefs.setColumns(activity, Prefs.MIN_COLUMNS + i);
            saved();
        });
        choiceRow(rows, "App order", APP_SORT_NAMES, indexOf(APP_SORTS, Prefs.appSort(activity)), i -> {
            Prefs.setAppSort(activity, APP_SORTS[i]);
            saved();
        });
        toggleRow(rows, "App names on banners", Prefs.showAppLabels(activity),
                on -> Prefs.setShowAppLabels(activity, on));
        toggleRow(rows, "Channel logos", Prefs.showChannelLogos(activity),
                on -> Prefs.setShowChannelLogos(activity, on));

        groupLabel(rows, "Clock and status");
        choiceRow(rows, "Clock", CLOCK_STYLE_NAMES, indexOf(CLOCK_STYLES, Prefs.clockStyle(activity)), i -> {
            Prefs.setClockStyle(activity, CLOCK_STYLES[i]);
            saved();
        });
        if (!"hidden".equals(Prefs.clockStyle(activity))) {
            toggleRow(rows, "24-hour clock", Prefs.clock24h(activity), on -> Prefs.setClock24h(activity, on));
        }
        toggleRow(rows, "Network status", Prefs.showNetwork(activity), on -> Prefs.setShowNetwork(activity, on));
        // Home with no key press for a while dims under a large clock; any key brings it back.
        choiceRow(rows, "Idle clock", IDLE_CLOCK_NAMES, nearest(IDLE_CLOCK_MINS, Prefs.idleClockMinutes(activity)),
                i -> {
                    Prefs.setIdleClockMinutes(activity, IDLE_CLOCK_MINS[i]);
                    saved();
                });
        focus(rows, null);
    }

    private void showSections() {
        showSections(null, 0);
    }

    /** focusId and focusPart: after a move, the section and button to focus (-1 up, 1 down). */
    private void showSections(String focusId, int focusPart) {
        LinearLayout rows = page("Sections", this::showSections, this::showHome);
        rows.addView(line("OK shows or hides a row. ↑ and ↓ move it. Assistant suggestions are the chips"
                + " that open the assistant with a request.", 14, theme.textSecondary));
        List<String> order = Prefs.sectionOrder(activity);
        View target = null;
        for (int i = 0; i < order.size(); i++) {
            String id = order.get(i);
            boolean shown = Prefs.sectionShown(activity, id);
            LinearLayout line = new LinearLayout(activity);
            line.setGravity(Gravity.CENTER_VERTICAL);
            line.setClipChildren(false);
            LinearLayout row = buildRow(null, sectionName(id), null, toggle(shown), () -> {
                if (shown && Prefs.sections(activity).size() == 1) {
                    Toast.makeText(activity, "Home needs at least one row", Toast.LENGTH_SHORT).show();
                    return;
                }
                Prefs.setSectionShown(activity, id, !shown);
                saved();
            });
            row.setLayoutParams(new LinearLayout.LayoutParams(0, MATCH, 1));
            rememberFocus(row, rows.getChildCount(), sectionName(id));
            line.addView(row);
            View up = moveButton(line, "↑", i > 0, () -> moveSection(id, -1));
            View down = moveButton(line, "↓", i < order.size() - 1, () -> moveSection(id, 1));
            if (id.equals(focusId)) {
                View button = focusPart < 0 ? up : down;
                target = button.getVisibility() == View.VISIBLE ? button : row;
            }
            rows.addView(line, rowParams(ROW_HEIGHT_DP));
        }
        focus(rows, target);
    }

    private void moveSection(String id, int delta) {
        List<String> order = Prefs.sectionOrder(activity);
        int from = order.indexOf(id);
        Collections.swap(order, from, from + delta);
        Prefs.setSectionOrder(activity, order);
        changed = true;
        showSections(id, delta);
    }

    /** The sleep timer, pinned and hidden apps, and the remote's Home key. */
    private void showSystem() {
        LinearLayout rows = page("System", this::showSystem, toRail);
        Scheduler.Job sleep = Scheduler.sleepJob(activity);
        long left = sleep == null ? 0 : sleep.at - System.currentTimeMillis();
        int selected = 0;
        if (left > 0) {
            selected = nearest(SLEEP_MINS, (int) Math.round(left / 60000.0));
            if (selected == 0) {
                selected = 1; // a running timer is never shown as Off
            }
        }
        choiceRow(rows, "Sleep timer", SLEEP_NAMES, selected, i -> {
            Scheduler.setSleep(activity, SLEEP_MINS[i]);
            redraw.run();
        });
        if (left > 0) {
            rows.addView(line("Ends in " + Math.max(1, (left + 59999) / 60000) + " min", 16, theme.accentText));
        }
        rows.addView(line("When the time is up, the box goes to standby and the TV turns off. A minute before,"
                + " the assistant says so.", 14, theme.textSecondary));

        groupLabel(rows, "Apps");
        // Home redraws when settings close, not under the page.
        link(rows, "Pin apps…", "Add apps to the My apps row", "",
                () -> AppMenu.showPinApps(activity, new AppStore(activity), () -> changed = true));
        link(rows, "Hidden apps…", "Show apps you hid from Home", "",
                () -> AppMenu.showHiddenApps(activity, new AppStore(activity), () -> changed = true));
        rows.addView(line("Hold OK on an app tile on Home to pin, move, hide or uninstall it.",
                14, theme.textSecondary));

        groupLabel(rows, "Home button");
        link(rows, "Accessibility settings", "Turn on “" + activity.getString(R.string.home_key_service_label)
                + "” so the remote's Home key opens TV Home", "",
                () -> start(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        focus(rows, null);
    }

    /** Export, import or reset settings, then the version and the first-run tips. */
    private void showBackupAbout() {
        LinearLayout rows = page("Backup & about", this::showBackupAbout, toRail);
        groupLabel(rows, "Backup");
        File file = backupFile();
        row(rows, null, "Export settings", "Theme, layout, background, favourites, hidden apps", null,
                this::exportSettings);
        row(rows, null, "Import settings", file != null && file.isFile() ? "From the saved file" : "No file yet",
                null, this::importSettings);
        link(rows, "Reset to defaults", "Favourites and hidden apps stay", "", this::showReset);
        if (backupStatus != null) {
            rows.addView(line(backupStatus, 16, theme.accentText));
        }
        if (file != null) {
            rows.addView(line("File: " + shown(file), 14, theme.textSecondary));
        }
        rows.addView(line("A backup also holds recent channels and when apps were opened. Assistant keys"
                + " are never in it.", 14, theme.textSecondary));

        groupLabel(rows, "About");
        rows.addView(line("TV Home " + versionName(), 16, theme.text));
        row(rows, null, "Show tips again", "Closes settings and shows the first-run tips on Home", null, () -> {
            Prefs.setTipsSeen(activity, false);
            changed = true;
            dialog.dismiss();
        });
        focus(rows, null);
    }

    private void showReset() {
        LinearLayout rows = page("Reset settings", this::showReset, this::showBackupAbout);
        rows.addView(line("Put theme, wallpaper, layout, motion and background style back to the defaults? "
                + "Favourite channels, My apps, hidden apps and recent channels are kept.", 16,
                theme.textSecondary));
        View cancel = row(rows, null, "Cancel", null, null, this::showBackupAbout);
        row(rows, null, "Reset", null, null, () -> {
            Prefs.reset(activity);
            backupStatus = "Settings reset";
            changed = true;
            theme = Theme.current(activity);
            showWallpaper();
            showBackupAbout();
        });
        focus(rows, cancel); // the safe choice
    }

    // --- Assistant -------------------------------------------------------------------------------
    // Saved in AgentPrefs, not Prefs: Home draws nothing from these (so no rebuild on close), and
    // the API key must stay out of the settings backup.

    private void showAssistant() {
        LinearLayout rows = page("Assistant", this::showAssistant, toRail);
        String provider = AgentPrefs.provider(activity);
        String url = AgentPrefs.baseUrl(activity, provider);
        boolean defaultUrl = url.equals(AgentPrefs.defaultBaseUrl(provider));
        String key = AgentPrefs.apiKey(activity, provider);

        link(rows, "Personalise", "Name, language, voice, panel and status card", AgentPrefs.assistantName(activity),
                this::showPersonalise);

        groupLabel(rows, "Assistant keys");
        link(rows, "Primary key", "Opens the assistant; default is the remote's voice key",
                keyName(activity, AgentPrefs.primaryKey(activity), true), () -> showKeyCapture(true));
        link(rows, "Secondary key", "Another remote key that opens the assistant",
                keyName(activity, AgentPrefs.secondaryKey(activity), false), () -> showKeyCapture(false));

        groupLabel(rows, "Voice input");
        choiceRow(rows, "Speech recognizer", RECOGNIZER_NAMES,
                indexOf(RECOGNIZERS, AgentPrefs.recognizer(activity)), i -> {
                    AgentPrefs.setRecognizer(activity, RECOGNIZERS[i]);
                    redraw.run();
                });
        String recognizer = AgentPrefs.recognizer(activity);
        if (!AgentPrefs.RECOGNIZER_GOOGLE.equals(recognizer)) {
            String speechKey = AgentPrefs.speechApiKey(activity, recognizer);
            link(rows, "Speech API key",
                    AgentPrefs.RECOGNIZER_GEMINI.equals(recognizer)
                            ? "Uses the assistant Gemini key when empty"
                            : AgentPrefs.RECOGNIZER_SARVAM.equals(recognizer)
                            ? "Shared with Sarvam cloud voice; kept on this TV only, never in backups"
                            : "Kept on this TV only, never in backups",
                    speechKey.isEmpty() ? "Not set" : masked(speechKey), this::showSpeechKey);
            if (AgentPrefs.RECOGNIZER_GROQ.equals(recognizer)) {
                choiceRow(rows, "Speech model", GROQ_SPEECH_NAMES,
                        indexOf(GROQ_SPEECH_MODELS, AgentPrefs.speechModel(activity, recognizer)), i -> {
                            AgentPrefs.setSpeechModel(activity, recognizer, GROQ_SPEECH_MODELS[i]);
                            redraw.run();
                        });
                rows.addView(line("Groq's free tier runs Whisper in the cloud: fast, about 8 audio hours a day."
                        + " Key from console.groq.com/keys. Turbo is fastest; large-v3 is slightly more accurate.",
                        14, theme.textSecondary));
            } else if (AgentPrefs.RECOGNIZER_GEMINI.equals(recognizer)) {
                choiceRow(rows, "Speech model", GEMINI_SPEECH_NAMES,
                        indexOf(GEMINI_SPEECH_MODELS, AgentPrefs.speechModel(activity, recognizer)), i -> {
                            AgentPrefs.setSpeechModel(activity, recognizer, GEMINI_SPEECH_MODELS[i]);
                            redraw.run();
                        });
                rows.addView(line("Gemini transcribes the recorded WAV through your Gemini API key."
                        + " Transcribe models are fastest; Flash models also work.", 14, theme.textSecondary));
            } else if (AgentPrefs.RECOGNIZER_SARVAM.equals(recognizer)) {
                choiceRow(rows, "Speech model", SARVAM_SPEECH_NAMES,
                        indexOf(SARVAM_SPEECH_MODELS, AgentPrefs.speechModel(activity, recognizer)), i -> {
                            AgentPrefs.setSpeechModel(activity, recognizer, SARVAM_SPEECH_MODELS[i]);
                            redraw.run();
                        });
                rows.addView(line("Sarvam Saaras runs in the cloud and handles mixed Tamil + English"
                        + " (Tanglish). Codemix keeps English words in English and Tamil in Tamil."
                        + " Key from dashboard.sarvam.ai.", 14, theme.textSecondary));
            } else {
                rows.addView(line("Deepgram Nova-3 runs in the cloud and comes with $200 free credit."
                        + " Get a key at console.deepgram.com.", 14, theme.textSecondary));
            }
        }
        link(rows, "Test voice", "Record 5 seconds and see what the recognizer hears, or hear the reply voice",
                "", this::showTestVoice);

        groupLabel(rows, "Model provider");
        choiceRow(rows, "Provider", PROVIDER_NAMES, indexOf(PROVIDERS, provider), i -> {
            AgentPrefs.setProvider(activity, PROVIDERS[i]);
            testStatus = null;
            redraw.run();
        });
        link(rows, "Base URL", url, defaultUrl ? "Default" : "Custom", this::showBaseUrl);
        String keyValue = !key.isEmpty() ? masked(key)
                : (AgentPrefs.KILO.equals(provider) || AgentPrefs.OPENCODE.equals(provider)) && defaultUrl
                ? "Not needed"
                : defaultUrl ? "Not set" : "Not set, fine for a local server";
        link(rows, "API key", keyValue, "", this::showApiKey);
        link(rows, "Model", AgentPrefs.model(activity, provider), "", () -> {
            if (modelsError != null) {
                modelsFor = null; // fetch again
            }
            showModels();
        });
        if (AgentPrefs.OPENROUTER.equals(provider) || AgentPrefs.KILO.equals(provider)
                || AgentPrefs.OPENCODE.equals(provider)) {
            quietToggle(rows, "Free models only", AgentPrefs.KILO.equals(provider)
                    ? "Only models that cost nothing; Kilo's free models need no key"
                    : AgentPrefs.OPENCODE.equals(provider)
                    ? "Only models that cost nothing; OpenCode's free models need no key"
                    : "The model list shows only models that cost nothing",
                    AgentPrefs.freeOnly(activity), on -> AgentPrefs.setFreeOnly(activity, on));
        }
        if (AgentPrefs.ANTHROPIC.equals(provider)) {
            quietToggle(rows, "Claude auth: Bearer token",
                    "Send Authorization: Bearer, as ANTHROPIC_AUTH_TOKEN does, instead of x-api-key",
                    AgentPrefs.anthropicBearer(activity), on -> AgentPrefs.setAnthropicBearer(activity, on));
        }
        if (AgentPrefs.KILO.equals(provider)) {
            rows.addView(line("Kilo's free models need no key, share a quota per internet connection and may"
                    + " train on what you say. Paid models need a key from app.kilo.ai/profile.",
                    14, theme.textSecondary));
        }
        if (AgentPrefs.OPENCODE.equals(provider)) {
            rows.addView(line("OpenCode's free models need no key and share a free quota per internet"
                    + " connection. Paid models need a key from opencode.ai/console.", 14, theme.textSecondary));
        }
        row(rows, null, "Test connection", "Sends one short message with this key and model", null,
                this::testConnection);
        // Always added, so the rows below keep their place in the focus memory.
        TextView result = line(testStatus == null ? "" : testStatus, 14,
                testStatus != null && testStatus.startsWith("OK") ? theme.accentText : theme.text);
        result.setVisibility(testStatus == null ? View.GONE : View.VISIBLE);
        rows.addView(result);
        if (testStatus != null) { // under the focused Test row, which may sit at the bottom edge
            result.post(() -> result.requestRectangleOnScreen(
                    new Rect(0, 0, result.getWidth(), result.getHeight()), Prefs.reducedMotion(activity)));
        }

        groupLabel(rows, "Behaviour");
        row(rows, null, "New chat", "Forget earlier requests and replies; the next request starts fresh",
                null, () -> {
                    AgentLoop.get(activity).reset();
                    if (AgentService.instance() != null && AgentService.instance().overlay() != null) {
                        AgentService.instance().overlay().hide();
                    }
                    testStatus = "Started a new chat";
                    redraw.run();
                });
        quietToggle(rows, "Send screenshots to the model", "Vision models see the screen; off keeps pictures on the TV",
                AgentPrefs.sendScreenshots(activity), on -> AgentPrefs.setSendScreenshots(activity, on));
        quietToggle(rows, "Allow shell commands", "Lets the assistant run adb shell commands on this TV",
                AgentPrefs.allowShell(activity), on -> AgentPrefs.setAllowShell(activity, on));
        quietToggle(rows, "Confirm risky actions", "Ask on screen before a command that deletes or changes things",
                AgentPrefs.confirmRisky(activity), on -> AgentPrefs.setConfirmRisky(activity, on));
        quietToggle(rows, "Unrestricted mode", AgentPrefs.unrestricted(activity)
                        ? "On: does anything you ask, even change TV Home; risky commands ask first"
                        : "Off: won't change TV Home itself or the services it runs on",
                AgentPrefs.unrestricted(activity), on -> AgentPrefs.setUnrestricted(activity, on));
        choiceRow(rows, "Max steps", MAX_STEP_NAMES, nearest(MAX_STEPS, AgentPrefs.maxSteps(activity)), i -> {
            AgentPrefs.setMaxSteps(activity, MAX_STEPS[i]);
            redraw.run();
        });

        groupLabel(rows, "Setup");
        link(rows, "Permissions", "Microphone, screen control, voice button and local ADB", "", () -> {
            adbOk = null; // checked again on the way in
            adbDetail = null;
            showPermissions();
        });
        int scheduled = Scheduler.list(activity).size();
        link(rows, "Scheduled", "Sleep timer, reminders and timed requests",
                scheduled == 0 ? "None" : String.valueOf(scheduled), this::showScheduled);
        focus(rows, null);
    }

    /** What the assistant scheduled; OK on a row removes it. */
    private void showScheduled() {
        LinearLayout rows = page("Scheduled", this::showScheduled, this::showAssistant);
        List<Scheduler.Job> jobs = Scheduler.list(activity);
        if (jobs.isEmpty()) {
            TextView empty = line("Nothing scheduled. Ask the assistant, for example \"turn off in 30 minutes\","
                    + " \"remind me at 9 pm to take the medicine\" or \"at 9 pm put on Sun News\".",
                    16, theme.textSecondary);
            empty.setFocusable(true); // so focus stays on this page, and BACK goes up from here
            empty.setBackground(focusBackground());
            rows.addView(empty, new LinearLayout.LayoutParams(MATCH, WRAP));
        }
        for (Scheduler.Job job : jobs) {
            row(rows, null, Scheduler.describe(job), "OK removes it", null, () -> {
                Scheduler.cancel(activity, job.id);
                redraw.run();
            });
        }
        focus(rows, null);
    }

    /** Waits for one remote key press and saves it as the primary or secondary assistant key. */
    private void showKeyCapture(boolean primary) {
        captureTarget = primary ? 1 : 2;
        LinearLayout rows = page(primary ? "Primary key" : "Secondary key",
                () -> showKeyCapture(primary), this::cancelCapture);
        groupLabel(rows, "Press a key");
        String instruction = captureMessage != null ? captureMessage
                : "Press the remote key you want for the " + (primary ? "primary" : "secondary")
                + " assistant button. D-pad moves, BACK cancels.";
        TextView hint = line(instruction, 16, theme.text);
        hint.setPadding(px(16), px(6), px(16), px(12));
        rows.addView(hint, new LinearLayout.LayoutParams(MATCH, WRAP));
        int current = primary ? AgentPrefs.primaryKey(activity) : AgentPrefs.secondaryKey(activity);
        rows.addView(line("Now: " + keyName(activity, current, primary), 16, theme.textSecondary));
        if (primary && current != 0) {
            link(rows, "Reset primary key", "Use the voice assistant key again", "Default", () -> {
                captureTarget = 0;
                captureMessage = null;
                AgentPrefs.setPrimaryKey(activity, 0);
                showAssistant();
            });
        } else if (!primary && current != 0) {
            link(rows, "Remove secondary key", "No secondary key", "None", () -> {
                captureTarget = 0;
                captureMessage = null;
                AgentPrefs.setSecondaryKey(activity, 0);
                showAssistant();
            });
        }
        View cancel = link(rows, "Cancel", "Keep the current key", "", this::cancelCapture);
        String note = "Number, channel and playback keys stay as they are, and so do volume, power, Home,"
                + " Menu and Settings. Hotkeys such as Netflix, YouTube and Hotstar can be bound.";
        if (AgentService.instance() == null) {
            note += " Hotkeys need Screen control on (Assistant > Permissions).";
        }
        rows.addView(line(note, 14, theme.textSecondary));
        focus(rows, cancel); // OK on the safe choice does nothing surprising
    }

    private void cancelCapture() {
        captureTarget = 0;
        captureSwallowKey = 0;
        captureMessage = null;
        showAssistant();
    }

    /**
     * Handles a key press on the capture page from the dialog itself. D-pad, OK, ENTER and BACK
     * return false so focus still moves between the rows and BACK goes up.
     */
    private boolean captureKey(int keyCode, KeyEvent event) {
        if (navigationKey(keyCode)) {
            return false;
        }
        if (event.getAction() != KeyEvent.ACTION_DOWN || event.getRepeatCount() > 0) {
            return true;
        }
        if (reservedKey(keyCode)) {
            captureMessage = "That button stays reserved. Press another key, or BACK to cancel.";
            showKeyCapture(captureTarget == 1);
            return true;
        }
        acceptCapturedKey(keyCode);
        return true;
    }

    /** D-pad, OK, ENTER and BACK stay usable on the key capture page. */
    static boolean navigationKey(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_BACK:
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
                return true;
            default:
                return false;
        }
    }

    /**
     * A hardware key passed by AgentService's key filter while capturing. This catches global
     * hotkeys such as Netflix, YouTube, Guide and Live TV before the system launches their app.
     */
    static void captureHardwareKey(int keyCode) {
        SettingsDialog panel = openSettings;
        if (panel != null && panel.captureTarget != 0 && !navigationKey(keyCode)) {
            panel.activity.runOnUiThread(() -> {
                if (panel.captureTarget != 0) {
                    panel.captureHardware(keyCode);
                }
            });
        }
    }

    private void captureHardware(int keyCode) {
        if (reservedKey(keyCode)) {
            captureMessage = "That button stays reserved. Press another key, or BACK to cancel.";
            showKeyCapture(captureTarget == 1);
            return;
        }
        acceptCapturedKey(keyCode);
        captureSwallowKey = 0; // AgentService swallows this key's UP itself
    }

    private void acceptCapturedKey(int keyCode) {
        int target = captureTarget;
        captureTarget = 0;
        captureSwallowKey = keyCode;
        captureMessage = null;
        if (target == 1) {
            AgentPrefs.setPrimaryKey(activity, keyCode);
        } else {
            AgentPrefs.setSecondaryKey(activity, keyCode);
        }
        showAssistant();
    }

    /**
     * Keys the assistant can't take: AgentService consumes a bound key everywhere, so a digit would
     * stop channel entry box-wide, CH+/CH- zapping and play/pause every player.
     */
    static boolean reservedKey(int keyCode) {
        if ((keyCode >= KeyEvent.KEYCODE_0 && keyCode <= KeyEvent.KEYCODE_9)
                || (keyCode >= KeyEvent.KEYCODE_NUMPAD_0 && keyCode <= KeyEvent.KEYCODE_NUMPAD_9)) {
            return true;
        }
        switch (keyCode) {
            case KeyEvent.KEYCODE_CHANNEL_UP:
            case KeyEvent.KEYCODE_CHANNEL_DOWN:
            case KeyEvent.KEYCODE_DEL:
            case KeyEvent.KEYCODE_FORWARD_DEL:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_PLAY:
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_STOP:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
            case KeyEvent.KEYCODE_MEDIA_NEXT:
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
            case KeyEvent.KEYCODE_TV_POWER:
            case KeyEvent.KEYCODE_TV_INPUT:
            case KeyEvent.KEYCODE_ESCAPE:
            case KeyEvent.KEYCODE_UNKNOWN:
            case KeyEvent.KEYCODE_BACK:
            case KeyEvent.KEYCODE_HOME:
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_VOLUME_UP:
            case KeyEvent.KEYCODE_VOLUME_DOWN:
            case KeyEvent.KEYCODE_VOLUME_MUTE:
            case KeyEvent.KEYCODE_POWER:
            case KeyEvent.KEYCODE_SLEEP:
            case KeyEvent.KEYCODE_WAKEUP:
            case KeyEvent.KEYCODE_SETTINGS:
            case KeyEvent.KEYCODE_MENU:
                return true;
            default:
                return false;
        }
    }

    /** Friendly name for a bound key code; 0 is the default voice key (primary) or None (secondary). */
    private static String keyName(Context context, int keyCode, boolean primary) {
        if (keyCode == 0) {
            return primary ? "Voice assistant" : "None";
        }
        String name = KeyEvent.keyCodeToString(keyCode);
        if (name.startsWith("KEYCODE_")) {
            name = name.substring("KEYCODE_".length());
        }
        // The BUTTON_ names are the Airtel remote's hotkeys; elsewhere they are plain "Button 2".
        switch (name.startsWith("BUTTON_") && !AirtelTv.isAirtelBox(context) ? "" : name) {
            case "PROG_RED": return "Red";
            case "PROG_GREEN": return "Green";
            case "PROG_YELLOW": return "Yellow";
            case "PROG_BLUE": return "Blue";
            case "CHANNEL_UP": return "Channel up";
            case "CHANNEL_DOWN": return "Channel down";
            case "MEDIA_PLAY_PAUSE": return "Play/Pause";
            case "MEDIA_FAST_FORWARD": return "Fast forward";
            case "MEDIA_REWIND": return "Rewind";
            case "GUIDE": return "Guide";
            case "INFO": return "Info";
            case "CAPTIONS": return "Captions";
            case "BUTTON_1": return "Hotstar";
            case "BUTTON_2": return "Airtel Settings";
            case "BUTTON_3": return "Netflix";
            case "BUTTON_4": return "YouTube";
            case "BUTTON_8": return "Notifications";
            case "BUTTON_9": return "Prime Video";
            case "BUTTON_10": return "Catch-up";
            case "BUTTON_11": return "News";
            case "BUTTON_12": return "Sports";
            case "BUTTON_13": return "Specials";
            default:
                break;
        }
        StringBuilder out = new StringBuilder();
        for (String word : name.split("_")) {
            if (word.isEmpty()) {
                continue;
            }
            if (out.length() > 0) {
                out.append(' ');
            }
            boolean shortCode = word.length() <= 2 && !Character.isLetter(word.charAt(0));
            boolean fKey = word.length() == 2 && word.charAt(0) == 'F' && Character.isDigit(word.charAt(1));
            out.append(shortCode || fKey ? word
                    : Character.toUpperCase(word.charAt(0)) + word.substring(1).toLowerCase(Locale.ROOT));
        }
        return out.toString();
    }

    /** The assistant's name, voice and look; each change is saved and the page redrawn. */
    private void showPersonalise() {
        LinearLayout rows = page("Personalise", this::showPersonalise, this::showAssistant);
        groupLabel(rows, "Identity");
        link(rows, "Name", "Shown on the panel and the status card; the model answers to it",
                AgentPrefs.assistantName(activity), this::showAssistantName);
        String instructions = AgentPrefs.customInstructions(activity);
        link(rows, "Custom instructions", instructions.isEmpty() ? "None. Say how you like replies, favourite channels…"
                : instructions.replace('\n', ' '), instructions.isEmpty() ? "" : "Set", this::showInstructions);
        quietToggle(rows, "JARVIS style",
                "Concise, calm, lightly witty replies that call you sir, like Tony Stark's assistant",
                AgentPrefs.jarvisStyle(activity), on -> AgentPrefs.setJarvisStyle(activity, on));
        link(rows, "Skills", "Know-how the assistant loads when a request needs it",
                String.valueOf(Skills.all(activity).size()), this::showSkills);

        groupLabel(rows, "Listening");
        choiceRow(rows, "Speech language", AgentPrefs.SPEECH_LANGUAGE_NAMES,
                indexOf(AgentPrefs.SPEECH_LANGUAGES, AgentPrefs.speechLanguage(activity)), i -> {
                    AgentPrefs.setSpeechLanguage(activity, AgentPrefs.SPEECH_LANGUAGES[i]);
                    redraw.run();
                });
        quietToggle(rows, "Listen when the panel opens", "The voice button starts listening at once; off, it opens on Speak",
                AgentPrefs.listenOnOpen(activity), on -> AgentPrefs.setListenOnOpen(activity, on));
        quietToggle(rows, "Chime when listening starts", "A soft tone the moment you can speak",
                AgentPrefs.listenChime(activity), on -> AgentPrefs.setListenChime(activity, on));
        quietToggle(rows, "Instant commands",
                "Simple requests such as channel 755, volume up or open YouTube run at once, without the AI",
                AgentPrefs.instantCommands(activity), on -> AgentPrefs.setInstantCommands(activity, on));
        quietToggle(rows, "Live conversation",
                "Press the voice button once, then talk back and forth; BACK or 25 seconds of quiet ends it",
                AgentPrefs.liveConversation(activity), on -> AgentPrefs.setLiveConversation(activity, on));

        groupLabel(rows, "Reply voice");
        quietToggle(rows, "Speak replies", "Read answers aloud with the TV's voice",
                AgentPrefs.speakReplies(activity), on -> AgentPrefs.setSpeakReplies(activity, on));
        quietToggle(rows, "Speak progress updates",
                "Say “Sure, let me do it” and short updates during long waits or retries",
                AgentPrefs.speakProgress(activity), on -> AgentPrefs.setSpeakProgress(activity, on));
        choiceRow(rows, "Speed", VOICE_SPEED_NAMES, nearest(VOICE_SPEEDS, AgentPrefs.voiceSpeed(activity)), i -> {
            AgentPrefs.setVoiceSpeed(activity, VOICE_SPEEDS[i]);
            redraw.run();
        });
        choiceRow(rows, "Pitch", VOICE_PITCH_NAMES, nearest(VOICE_PITCHES, AgentPrefs.voicePitch(activity)), i -> {
            AgentPrefs.setVoicePitch(activity, VOICE_PITCHES[i]);
            redraw.run();
        });
        String ttsVoice = AgentPrefs.ttsVoice(activity);
        boolean cloudVoice = AgentPrefs.VOICE_SARVAM.equals(AgentPrefs.ttsProvider(activity));
        String voiceDetail = cloudVoice
                ? "Sarvam " + sarvamVoiceName(AgentPrefs.ttsSarvamVoice(activity))
                : (ttsVoice.isEmpty() ? "Default" : ttsVoice);
        link(rows, "Voice", "Engine, voice and cloud provider for spoken replies",
                voiceDetail, this::showReplyVoice);
        row(rows, null, "Hear a sample", "Speaks one line with this voice, speed and pitch", null,
                this::previewVoice);

        groupLabel(rows, "Panel");
        choiceRow(rows, "Position", PANEL_POSITION_NAMES, indexOf(PANEL_POSITIONS, AgentPrefs.panelPosition(activity)),
                i -> {
                    AgentPrefs.setPanelPosition(activity, PANEL_POSITIONS[i]);
                    redraw.run();
                });
        choiceRow(rows, "Style", PANEL_STYLE_NAMES, indexOf(PANEL_STYLES, AgentPrefs.panelStyle(activity)), i -> {
            AgentPrefs.setPanelStyle(activity, PANEL_STYLES[i]);
            redraw.run();
        });
        choiceRow(rows, "Text size", TEXT_SCALE_NAMES, nearest(TEXT_SCALES, AgentPrefs.textScale(activity)), i -> {
            AgentPrefs.setTextScale(activity, TEXT_SCALES[i]);
            redraw.run();
        });
        int accent = AgentPrefs.accent(activity);
        row(rows, dot(AgentPrefs.theme(activity).accent, 12), "Accent colour", null,
                valueWithChevron(accent == 0 ? "Theme accent" : accentName(accent)), this::showAssistantAccent);
        quietToggle(rows, "Show earlier turns", "Recent requests and replies above the new one",
                AgentPrefs.showEarlierTurns(activity), on -> AgentPrefs.setShowEarlierTurns(activity, on));
        row(rows, null, "Preview the panel", "Opens it over this page without listening. BACK returns here",
                valueWithChevron(""), () -> start(new Intent(activity, AssistantActivity.class)));

        groupLabel(rows, "Status card");
        choiceRow(rows, "Corner", CORNER_NAMES, indexOf(CORNERS, AgentPrefs.overlayCorner(activity)), i -> {
            AgentPrefs.setOverlayCorner(activity, CORNERS[i]);
            AgentService.refreshBubble();
            redraw.run();
        });
        quietToggle(rows, "Always-on bubble",
                "Idle circle in the Status card corner; tap it or use the assistant key to open the panel",
                AgentPrefs.assistantBubble(activity), on -> {
                    AgentPrefs.setAssistantBubble(activity, on);
                    AgentService.refreshBubble();
                });
        choiceRow(rows, "Keep replies on screen", HOLD_NAMES,
                nearest(HOLD_SECONDS, AgentPrefs.replyHoldSeconds(activity)), i -> {
                    AgentPrefs.setReplyHoldSeconds(activity, HOLD_SECONDS[i]);
                    redraw.run();
                });
        rows.addView(line("Long replies stay longer automatically, about 12 characters a second."
                + " \"Until next request\" keeps the card up until you ask something else.", 14,
                theme.textSecondary));
        quietToggle(rows, "Show step details", "List each key press and app it opens; off, it just says it's working",
                AgentPrefs.overlaySteps(activity), on -> AgentPrefs.setOverlaySteps(activity, on));
        focus(rows, null);
    }

    /** Picks the reply voice engine, then either system voices or Sarvam cloud voices. */
    private void showReplyVoice() {
        LinearLayout rows = page("Reply voice", this::showReplyVoice, this::showPersonalise);
        String engine = AgentPrefs.ttsProvider(activity);
        choiceRow(rows, "Voice engine", VOICE_ENGINE_NAMES, indexOf(VOICE_ENGINES, engine), i -> {
            AgentPrefs.setTtsProvider(activity, VOICE_ENGINES[i]);
            redraw.run();
        });
        if (AgentPrefs.VOICE_SARVAM.equals(engine)) {
            String key = AgentPrefs.sarvamApiKey(activity);
            link(rows, "Sarvam API key",
                    "Shared with Sarvam speech input; kept on this TV only, never in backups",
                    key.isEmpty() ? "Not set" : masked(key), this::showVoiceKey);
            link(rows, "Sarvam voice", "Bulbul v4 Flash; natural Tamil, English and Tanglish",
                    sarvamVoiceName(AgentPrefs.ttsSarvamVoice(activity)), this::showSarvamVoice);
            rows.addView(line("Sarvam Bulbul is a cloud voice: replies need the internet and use the"
                    + " shared Sarvam API key. If the cloud call fails, TV Home falls back to the TV's"
                    + " own voice.", 14, theme.textSecondary));
            link(rows, "Hear a sample", "Speaks one line with the selected voice", "", this::previewVoice);
            focus(rows, null);
            return;
        }
        String current = AgentPrefs.ttsVoice(activity);
        radioRow(rows, "Default voice", "Let the engine pick for the reply language",
                current.isEmpty(), () -> {
                    AgentPrefs.setTtsVoice(activity, "");
                    previewVoice();
                    redraw.run();
                });
        String tag = AgentPrefs.speechLanguage(activity);
        Locale wanted = tag.isEmpty() ? Locale.getDefault() : Locale.forLanguageTag(tag);
        String localeKey = wanted.getLanguage();
        if (!localeKey.equals(voicesLocale) || (voices == null && !voicesLoading && voicesError == null)) {
            loadVoices(wanted);
        }
        if (voicesError != null) {
            rows.addView(line(voicesError, 14, theme.text));
        } else if (voices == null) {
            rows.addView(line("Loading voices…", 14, theme.textSecondary));
        } else {
            groupLabel(rows, "Voices (" + wanted.getDisplayLanguage(Locale.getDefault()) + ")");
            int shown = 0;
            for (Voice voice : voices) {
                if (shown++ >= 40) {
                    break;
                }
                String name = voice.getName();
                boolean chosen = name.equals(current);
                String label = voiceLabel(voice, shown);
                String detail = name + " · " + voice.getLocale().toLanguageTag()
                        + (voice.isNetworkConnectionRequired() ? " · internet" : " · on TV");
                radioRow(rows, label, detail, chosen, () -> {
                    AgentPrefs.setTtsVoice(activity, name);
                    previewVoice();
                    redraw.run();
                });
            }
        }
        link(rows, "Hear a sample", "Speaks one line with the selected voice", "", this::previewVoice);
        rows.addView(line("Cloud voices are usually the most natural and need the internet. On-device"
                + " voices work offline. The selection applies to the next spoken reply.", 14,
                theme.textSecondary));
        focus(rows, null);
    }

    /** Sarvam Bulbul v4 Flash speakers; Tamil voices first, then English. */
    private void showSarvamVoice() {
        LinearLayout rows = page("Sarvam voice", this::showSarvamVoice, this::showReplyVoice);
        String current = AgentPrefs.ttsSarvamVoice(activity);
        radioRow(rows, SARVAM_VOICE_NAMES[0], "Pick the right voice for each reply language",
                current.isEmpty(), () -> {
                    AgentPrefs.setTtsSarvamVoice(activity, "");
                    previewVoice();
                    redraw.run();
                });
        groupLabel(rows, "Tamil voices");
        for (int i = 1; i < SARVAM_VOICES.length; i++) {
            if (!SARVAM_VOICES[i].contains("_ta_")) {
                continue;
            }
            final String id = SARVAM_VOICES[i];
            boolean chosen = id.equals(current);
            radioRow(rows, SARVAM_VOICE_NAMES[i], id, chosen, () -> {
                AgentPrefs.setTtsSarvamVoice(activity, id);
                previewVoice();
                redraw.run();
            });
        }
        groupLabel(rows, "English voices");
        for (int i = 1; i < SARVAM_VOICES.length; i++) {
            if (!SARVAM_VOICES[i].contains("_en_")) {
                continue;
            }
            final String id = SARVAM_VOICES[i];
            boolean chosen = id.equals(current);
            radioRow(rows, SARVAM_VOICE_NAMES[i], id, chosen, () -> {
                AgentPrefs.setTtsSarvamVoice(activity, id);
                previewVoice();
                redraw.run();
            });
        }
        rows.addView(line("Sarvam Bulbul v4 Flash speaks Tamil, English and code-mixed Tanglish."
                + " Each reply is read in the language it is written in: the chosen voice reads its own"
                + " language, Auto picks a voice for the others. Picking a voice previews it using your"
                + " Sarvam key.", 14, theme.textSecondary));
        focus(rows, null);
    }

    /** "live_tv" as "Live TV": the name the model uses, readable on a settings row. */
    private static String skillLabel(String name) {
        StringBuilder label = new StringBuilder();
        for (String word : name.split("[_-]+")) {
            if (word.isEmpty()) {
                continue;
            }
            if (label.length() > 0) {
                label.append(' ');
            }
            boolean acronym = word.equals("tv") || word.equals("iptv");
            label.append(acronym ? word.toUpperCase(Locale.ROOT) : label.length() == 0
                    ? Character.toUpperCase(word.charAt(0)) + word.substring(1) : word);
        }
        return label.length() == 0 ? name : label.toString();
    }

    private static String sarvamVoiceName(String id) {
        int index = indexOf(SARVAM_VOICES, id == null ? "" : id);
        return index < 0 ? id : SARVAM_VOICE_NAMES[index];
    }

    private void showVoiceKey() {
        String key = AgentPrefs.sarvamApiKey(activity);
        LinearLayout rows = textEntry("Sarvam API key",
                key.isEmpty() ? "Type or paste the key" : "Current key " + masked(key), "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, text -> {
                    if (!text.isEmpty()) {
                        AgentPrefs.setSarvamApiKey(activity, text);
                    }
                }, this::showVoiceKey, this::showReplyVoice);
        if (!key.isEmpty()) {
            row(rows, null, "Remove key", "Speech input and cloud voice stop using Sarvam", null, () -> {
                AgentPrefs.setSarvamApiKey(activity, "");
                showReplyVoice();
            });
        }
        rows.addView(line("One key covers Sarvam speech input and cloud voice output. Kept on this TV"
                + " only, never in a settings backup. From a computer: tools/assistant-config.sh voice"
                + " sarvam KEY [VOICE]", 14, theme.textSecondary));
    }

    private void loadVoices(Locale locale) {
        shutdownVoices();
        voicesLocale = locale.getLanguage();
        voicesLoading = true;
        TextToSpeech[] holder = new TextToSpeech[1];
        holder[0] = new TextToSpeech(activity, status -> activity.runOnUiThread(() -> {
            if (holder[0] == null || voicesTts != holder[0]) {
                return;
            }
            voicesLoading = false;
            if (status == TextToSpeech.SUCCESS) {
                try {
                    holder[0].setLanguage(locale);
                    Set<Voice> all = holder[0].getVoices();
                    List<Voice> list = new ArrayList<>();
                    if (all != null) {
                        for (Voice voice : all) {
                            if (locale.getLanguage().equals(voice.getLocale().getLanguage())) {
                                list.add(voice);
                            }
                        }
                    }
                    Collections.sort(list, (a, b) -> {
                        boolean matchA = a.getLocale().equals(locale);
                        boolean matchB = b.getLocale().equals(locale);
                        if (matchA != matchB) {
                            return matchA ? -1 : 1;
                        }
                        int quality = Integer.compare(b.getQuality(), a.getQuality());
                        if (quality != 0) {
                            return quality;
                        }
                        if (a.isNetworkConnectionRequired() != b.isNetworkConnectionRequired()) {
                            return a.isNetworkConnectionRequired() ? -1 : 1;
                        }
                        int loc = a.getLocale().toLanguageTag().compareToIgnoreCase(b.getLocale().toLanguageTag());
                        return loc != 0 ? loc : a.getName().compareToIgnoreCase(b.getName());
                    });
                    voices = list;
                    if (list.isEmpty()) {
                        voicesError = "No voices found for " + locale.getDisplayLanguage(Locale.getDefault());
                    }
                } catch (RuntimeException e) {
                    voicesError = "Couldn't read this TV's voices.";
                }
            } else {
                voicesError = "The TV's speech engine didn't start.";
            }
            if (dialog.isShowing() && "Reply voice".equals(pageTitle)) {
                redraw.run();
            }
        }));
        voicesTts = holder[0];
    }

    private static String voiceLabel(Voice voice, int index) {
        int quality = voice.getQuality();
        String label = quality >= 500 ? "Very high" : quality >= 400 ? "High"
                : quality >= 300 ? "Normal" : "Low";
        return (voice.isNetworkConnectionRequired() ? "Cloud" : "On-device") + " voice " + index
                + " · " + label;
    }

    /**
     * Speaks a line in the selected voice's language: replies get a voice by the script they are
     * written in, so an English line would never play a Tamil voice.
     */
    private void previewVoice() {
        String chosen = AgentPrefs.ttsSarvamVoice(activity);
        String[] parts = chosen.split("_");
        String language = AgentPrefs.VOICE_SARVAM.equals(AgentPrefs.ttsProvider(activity)) && parts.length >= 3
                ? parts[1] : Locale.forLanguageTag(AgentPrefs.speechLanguage(activity)).getLanguage();
        AgentLoop.get(activity).speak(voiceSample(language));
    }

    private String voiceSample(String language) {
        switch (language) {
            case "ta": return "வணக்கம்! நான் உங்க TV assistant. இன்னைக்கு என்ன பார்க்கலாம்?";
            case "hi": return "नमस्ते! मैं आपका TV assistant हूँ। आज क्या देखना है?";
            case "te": return "నమస్కారం! నేను మీ TV assistant. ఈ రోజు ఏం చూద్దాం?";
            case "ml": return "നമസ്കാരം! ഞാൻ നിങ്ങളുടെ TV assistant ആണ്.";
            case "kn": return "ನಮಸ್ಕಾರ! ನಾನು ನಿಮ್ಮ TV assistant.";
            default: return "Hi, I'm " + AgentPrefs.assistantName(activity) + ". This is how my replies will sound.";
        }
    }

    /**
     * Records five seconds with the chosen recognizer and shows what it measured and heard, and
     * plays Tamil and English samples with the reply voice, reporting which voice spoke and how fast.
     */
    private void showTestVoice() {
        LinearLayout rows = page("Test voice", this::showTestVoice, () -> {
            stopVoiceTest();
            showAssistant();
        });
        groupLabel(rows, "Voice input");
        String recognizer = AgentPrefs.recognizer(activity);
        row(rows, null, voiceTest != null ? "Recording… press OK to stop" : "Record 5 seconds",
                "With " + AgentPrefs.recognizerName(recognizer) + ". Press OK, then talk as you would to the assistant",
                null, this::recordVoiceTest);
        if (voiceTestStatus != null) {
            rows.addView(line(voiceTestStatus, 15, theme.text));
        }
        groupLabel(rows, "Reply voice");
        row(rows, null, "Hear Tamil sample", "A Tamil line with the reply voice, speed and pitch", null,
                () -> hearVoiceSample("ta"));
        row(rows, null, "Hear English sample", "An English line with the reply voice", null,
                () -> hearVoiceSample("en"));
        if (voiceSampleStatus != null) {
            rows.addView(line(voiceSampleStatus, 15, theme.text));
        }
        rows.addView(line("Timings also go to the log: adb logcat -s TVHome.voice", 14, theme.textSecondary));
        focus(rows, null);
    }

    private void recordVoiceTest() {
        if (voiceTest != null) {
            voiceTest.stop();
            return;
        }
        if (!granted(Manifest.permission.RECORD_AUDIO)) {
            voiceTestStatus = "TV Home can't use the microphone yet. Allow it under Assistant > Permissions";
            redraw.run();
            return;
        }
        VoiceInput[] test = new VoiceInput[1];
        float[] peak = {0f};
        test[0] = new VoiceInput(activity, new VoiceInput.Listener() {
            @Override
            public void onPreparing() {
                progress("Opening the microphone…");
            }

            @Override
            public void onListening() {
                progress("Recording for 5 seconds: speak now");
            }

            @Override
            public void onHearing() {
                progress("Hearing you…");
            }

            @Override
            public void onLevel(float level) {
                peak[0] = Math.max(peak[0], level);
            }

            @Override
            public void onPartial(String text) {
            }

            @Override
            public void onEndOfSpeech() {
                progress("Recognising…");
            }

            @Override
            public void onFinal(String text) {
                finished("Heard: “" + text + "”");
            }

            @Override
            public void onError(int error) {
                String noise = test[0].stats().noise;
                finished(error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                        ? noise.isEmpty() ? "Heard no words" : "Dropped “" + noise + "” as noise"
                        : "Recognizer error " + error);
            }

            @Override
            public void onErrorText(String message) {
                finished(message);
            }

            private void progress(String text) {
                if (voiceTest == test[0]) {
                    voiceTestStatus = text;
                    redrawIf("Test voice");
                }
            }

            private void finished(String outcome) {
                if (voiceTest != test[0]) {
                    return;
                }
                voiceTest = null;
                voiceTestStatus = outcome + "\n" + voiceTestReport(test[0].stats(), peak[0]);
                redrawIf("Test voice");
            }
        });
        String problem = test[0].problem();
        if (problem != null) {
            voiceTestStatus = problem;
            redraw.run();
            return;
        }
        voiceTest = test[0];
        voiceTestStatus = "Opening the microphone…";
        redraw.run();
        voiceTest.startTest(AgentPrefs.speechLanguage(activity), 5000);
    }

    private static String voiceTestReport(VoiceInput.Stats stats, float peak) {
        StringBuilder out = new StringBuilder("Recognizer: ").append(stats.recognizer);
        out.append("\nMicrophone open after ").append(stats.micMs < 0 ? "never" : stats.micMs + " ms");
        if (stats.speechMs >= 0) {
            out.append(", speech at ").append(String.format(Locale.ROOT, "%.1f s", stats.speechMs / 1000f));
        }
        if (stats.floor >= 0) {
            out.append(String.format(Locale.ROOT, "\nRoom level %.2f, speech threshold %.2f, loudest %.2f"
                    + " (0 silent, 1 very loud)", stats.floor, stats.threshold, peak));
        }
        if (stats.resultMs >= 0) {
            out.append("\nText ").append(stats.resultMs).append(" ms after recording ended");
        }
        if (!stats.language.isEmpty()) {
            out.append(", language ").append(stats.language);
        }
        return out.toString();
    }

    private void stopVoiceTest() {
        if (voiceTest != null) {
            voiceTest.cancel();
            voiceTest = null;
            voiceTestStatus = null;
        }
    }

    private void hearVoiceSample(String language) {
        voiceSampleStatus = "Speaking…";
        redraw.run();
        AgentLoop loop = AgentLoop.get(activity);
        loop.speak(voiceSample(language), null, () -> {
            voiceSampleStatus = loop.voiceReport();
            redrawIf("Test voice");
        });
    }

    private void shutdownVoices() {
        if (voicesTts != null) {
            voicesTts.shutdown();
            voicesTts = null;
        }
        voices = null;
        voicesLocale = "";
        voicesLoading = false;
        voicesError = null;
    }

    private void showAssistantName() {
        textEntry("Assistant name", AgentPrefs.DEFAULT_NAME, AgentPrefs.assistantName(activity),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS,
                text -> AgentPrefs.setAssistantName(activity, text), this::showAssistantName, this::showPersonalise)
                .addView(line("Up to 24 letters. Empty means " + AgentPrefs.DEFAULT_NAME + ".", 14, theme.textSecondary));
    }

    private void showInstructions() {
        LinearLayout rows = textEntry("Custom instructions", "For example: keep replies to one sentence",
                AgentPrefs.customInstructions(activity), InputType.TYPE_CLASS_TEXT
                        | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES | InputType.TYPE_TEXT_FLAG_MULTI_LINE,
                text -> AgentPrefs.setCustomInstructions(activity, text), this::showInstructions, this::showPersonalise);
        if (!AgentPrefs.customInstructions(activity).isEmpty()) {
            row(rows, null, "Clear", "Remove the instructions", null, () -> {
                AgentPrefs.setCustomInstructions(activity, "");
                showPersonalise();
            });
        }
        rows.addView(line("Sent to the model with every request, after TV Home's own rules. Favourite"
                + " channels, how to address you, the reply language: anything you'd tell a helper.", 14,
                theme.textSecondary));
    }

    /** The skill index: yours and learned ones first (view, delete), then the built-in ones (view). */
    private void showSkills() {
        LinearLayout rows = page("Skills", this::showSkills, this::showPersonalise);
        quietToggle(rows, "Let the assistant save learned skills",
                "After a task works it may offer to save the steps; you approve each one on screen",
                Skills.learningAllowed(activity), on -> Skills.setLearningAllowed(activity, on));
        List<Skills.Skill> skills = Skills.all(activity);
        String[] sources = {Skills.USER, Skills.LEARNED, Skills.BUILT_IN};
        String[] groups = {"Yours", "Learned", "Built in"};
        for (int i = 0; i < sources.length; i++) {
            boolean labelled = false;
            for (Skills.Skill skill : skills) {
                if (!skill.source.equals(sources[i])) {
                    continue;
                }
                if (!labelled) {
                    groupLabel(rows, groups[i]);
                    labelled = true;
                }
                link(rows, skillLabel(skill.name), skill.description, "", () -> showSkill(skill.name));
            }
        }
        rows.addView(line("Add your own from a computer: tools/assistant-config.sh skill add NAME FILE.md"
                + " [DESCRIPTION]. A skill is a short markdown list of steps and facts; the assistant sees"
                + " its name and description, and reads it when a request matches.", 14, theme.textSecondary));
        focus(rows, null);
    }

    /** One skill's text, a focusable line per paragraph so the D-pad can scroll it; Delete unless built in. */
    private void showSkill(String name) {
        Skills.Skill skill = Skills.find(activity, name);
        if (skill == null) {
            showSkills();
            return;
        }
        LinearLayout rows = page(skillLabel(skill.name), () -> showSkill(name), this::showSkills);
        rows.addView(line(skill.description, 16, theme.text));
        if (!Skills.BUILT_IN.equals(skill.source)) {
            row(rows, null, "Delete", Skills.LEARNED.equals(skill.source) ? "Learned by the assistant"
                    : "Added by you", null, () -> showDeleteSkill(name));
        }
        for (String paragraph : skill.body.split("\n")) {
            if (paragraph.trim().isEmpty()) {
                continue;
            }
            TextView text = line(paragraph, 14, theme.textSecondary);
            text.setFocusable(true);
            text.setBackground(focusBackground());
            rows.addView(text, new LinearLayout.LayoutParams(MATCH, WRAP));
        }
        focus(rows, null);
    }

    private void showDeleteSkill(String name) {
        LinearLayout rows = page("Delete skill", () -> showDeleteSkill(name), () -> showSkill(name));
        rows.addView(line("Delete the skill " + name + "? The assistant can't load it afterwards.", 16,
                theme.textSecondary));
        View cancel = row(rows, null, "Cancel", null, null, () -> showSkill(name));
        row(rows, null, "Delete", null, null, () -> {
            Skills.delete(activity, name);
            showSkills();
        });
        focus(rows, cancel); // the safe choice
    }

    /** Home's accent grid, saving the assistant's own colour; the first swatch follows the theme. */
    private void showAssistantAccent() {
        LinearLayout rows = page("Assistant accent", this::showAssistantAccent, this::showPersonalise);
        int picked = AgentPrefs.accent(activity);
        List<View> cells = new ArrayList<>();
        View current = null;
        for (int i = -1; i < ACCENTS.length; i++) {
            int choice = i < 0 ? 0 : ACCENTS[i];
            View cell = accentCell(i < 0 ? "Theme accent" : ACCENT_NAMES[i],
                    i < 0 ? theme.accent : Theme.find(theme.id).accentFor(choice), picked == choice, choice);
            cell.setOnClickListener(v -> { // in place of Home's accent
                AgentPrefs.setAccent(activity, choice);
                redraw.run();
            });
            cells.add(cell);
            if (picked == choice) {
                current = cell;
            }
        }
        addGrid(rows, cells, 4, ACCENT_CELL_DP, 10, 4, 6);
        focus(rows, current);
    }

    private void testConnection() {
        if (!AgentPrefs.configured(activity)) {
            testStatus = "Add an API key first";
            redraw.run();
            return;
        }
        LlmClient.Config config = AgentPrefs.config(activity);
        testStatus = "Testing " + config.model + "…";
        redraw.run();
        background(() -> {
            String outcome;
            try {
                outcome = LlmClient.test(config);
            } catch (LlmClient.LlmException e) {
                outcome = "Failed: " + e.getMessage(); // LlmClient blanks the key out of its messages
            }
            String shown = outcome;
            activity.runOnUiThread(() -> {
                testStatus = shown;
                redrawIf("Assistant");
            });
        });
    }

    private void showBaseUrl() {
        String provider = AgentPrefs.provider(activity);
        String fallback = AgentPrefs.defaultBaseUrl(provider);
        LinearLayout rows = textEntry("Base URL", fallback, AgentPrefs.baseUrl(activity, provider),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, text -> {
                    AgentPrefs.setBaseUrl(activity, provider, text);
                    testStatus = null;
                }, this::showBaseUrl, this::showAssistant);
        row(rows, null, "Reset to default", fallback, null, () -> {
            AgentPrefs.setBaseUrl(activity, provider, "");
            testStatus = null;
            showAssistant();
        });
        String help;
        switch (provider) {
            case AgentPrefs.ANTHROPIC:
                help = "The server's root, without /v1/messages. Proxies and gateways that speak Claude's"
                        + " Messages API work too.";
                break;
            case AgentPrefs.OPENAI:
                help = "Any OpenAI-compatible server, usually ending in /v1. Ollama on your network, for"
                        + " example: http://192.168.1.10:11434/v1";
                break;
            case AgentPrefs.KILO:
                help = "Kilo Code's AI Gateway. Free models work without a key; paid models need a personal"
                        + " access token from app.kilo.ai/profile.";
                break;
            case AgentPrefs.OPENCODE:
                help = "OpenCode's OpenAI-compatible gateway. Free models need no key; paid models use"
                        + " a key from opencode.ai/console. A local OpenAI-compatible relay works too.";
                break;
            default:
                help = "OpenRouter's API. Change it only for a gateway that copies it.";
        }
        rows.addView(line(help, 14, theme.textSecondary));
    }

    private void showSpeechKey() {
        String recognizer = AgentPrefs.recognizer(activity);
        String key = AgentPrefs.speechApiKey(activity, recognizer);
        LinearLayout rows = textEntry("Speech API key",
                key.isEmpty() ? "Type or paste the key" : "Current key " + masked(key), "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, text -> {
                    if (!text.isEmpty()) {
                        AgentPrefs.setSpeechApiKey(activity, recognizer, text);
                    }
                }, this::showSpeechKey, this::showAssistant);
        if (!key.isEmpty()) {
            row(rows, null, "Remove key", "Use another key or switch back to Google", null, () -> {
                AgentPrefs.setSpeechApiKey(activity, recognizer, "");
                showAssistant();
            });
        }
        rows.addView(line("Kept on this TV only, never in a settings backup. Leave the field empty to keep"
                + " the current key. From a computer: tools/assistant-config.sh speech " + recognizer + " KEY",
                14, theme.textSecondary));
    }

    private void showApiKey() {
        String provider = AgentPrefs.provider(activity);
        String key = AgentPrefs.apiKey(activity, provider);
        // The field starts empty: the saved key never goes on screen, where get_screen could read it.
        LinearLayout rows = textEntry("API key", key.isEmpty() ? "Type or paste the key" : "Current key " + masked(key),
                "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, text -> {
                    if (!text.isEmpty()) {
                        AgentPrefs.setApiKey(activity, provider, text);
                        testStatus = null;
                    }
                }, this::showApiKey, this::showAssistant);
        if (!key.isEmpty()) {
            String removeDetail = AgentPrefs.KILO.equals(provider) || AgentPrefs.OPENCODE.equals(provider)
                    ? "Free models need no key" : "For a local server that needs none";
            row(rows, null, "Remove key", removeDetail, null, () -> {
                AgentPrefs.setApiKey(activity, provider, "");
                testStatus = null;
                showAssistant();
            });
        }
        rows.addView(line("Kept on this TV only, never in a settings backup. Leave the field empty to keep"
                + " the current key. From a computer, adb shell input text YOUR_KEY types into the field.",
                14, theme.textSecondary));
    }

    private void showModels() {
        LinearLayout rows = page("Model", this::showModels, this::showAssistant);
        String provider = AgentPrefs.provider(activity);
        String current = AgentPrefs.model(activity, provider);
        link(rows, "Type a model id", current, "", this::showModelId);

        LlmClient.Config config = AgentPrefs.config(activity);
        boolean freeOnly = (AgentPrefs.OPENROUTER.equals(provider) || AgentPrefs.KILO.equals(provider)
                || AgentPrefs.OPENCODE.equals(provider)) && AgentPrefs.freeOnly(activity);
        String key = provider + "|" + config.baseUrl + "|" + config.apiKey.hashCode() + "|" + freeOnly;
        if (!key.equals(modelsFor)) {
            loadModels(key, config, freeOnly);
        }
        List<LlmClient.Model> list = models;
        String status;
        if (modelsError != null) {
            status = modelsError;
        } else if (list == null) {
            status = "Loading models…";
        } else if (list.isEmpty()) {
            status = "No models found. Type the model id instead.";
        } else {
            status = list.size() + (list.size() == 1 ? " model" : " models") + (freeOnly ? ", free only" : "")
                    + (list.size() > MAX_MODELS ? ". The first " + MAX_MODELS + " are shown." : "");
        }
        rows.addView(line(status, 14, modelsError != null ? theme.text : theme.textSecondary));

        if (list != null) {
            List<LlmClient.Model> ordered = new ArrayList<>(list.size());
            for (LlmClient.Model model : list) {
                if (model.id.equals(current)) {
                    ordered.add(model); // the current model first, one DOWN away
                }
            }
            for (LlmClient.Model model : list) {
                if (!model.id.equals(current)) {
                    ordered.add(model);
                }
            }
            for (int i = 0; i < Math.min(MAX_MODELS, ordered.size()); i++) {
                LlmClient.Model model = ordered.get(i);
                TextView tick = text(model.id.equals(current) ? "✓" : "", 20, theme.accentText);
                tick.setTypeface(BOLD);
                row(rows, null, model.name, modelDetail(model), tick, () -> {
                    AgentPrefs.setModel(activity, provider, model.id);
                    testStatus = null;
                    showAssistant();
                });
            }
        }
        focus(rows, null);
    }

    private void loadModels(String key, LlmClient.Config config, boolean freeOnly) {
        modelsFor = key;
        models = null;
        modelsError = null;
        background(() -> {
            List<LlmClient.Model> list = null;
            String error = null;
            try {
                list = LlmClient.listModels(config, freeOnly);
            } catch (LlmClient.LlmException e) {
                error = e.getMessage();
            }
            List<LlmClient.Model> found = list;
            String problem = error;
            activity.runOnUiThread(() -> {
                if (!key.equals(modelsFor)) {
                    return; // the provider, URL or key changed meanwhile
                }
                models = found;
                modelsError = problem;
                redrawIf("Model");
            });
        });
    }

    private void showModelId() {
        String provider = AgentPrefs.provider(activity);
        String fallback = AgentPrefs.defaultModel(provider);
        LinearLayout rows = textEntry("Model id", fallback, AgentPrefs.model(activity, provider),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
                text -> {
                    AgentPrefs.setModel(activity, provider, text);
                    testStatus = null;
                }, this::showModelId, this::showModels);
        rows.addView(line("The id as the provider's model list spells it. Empty means " + fallback + ".",
                14, theme.textSecondary));
    }

    private void showPermissions() {
        LinearLayout rows = page("Permissions", this::showPermissions, this::showAssistant);
        boolean mic = granted(Manifest.permission.RECORD_AUDIO);
        statusRow(rows, "Microphone", mic, mic ? "Voice requests can use the remote's mic"
                : "OK asks for it, or: adb shell pm grant dev.tvhome android.permission.RECORD_AUDIO", () -> {
            if (mic) {
                showPermissions();
            } else {
                activity.requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 0);
            }
        });
        boolean screen = AgentService.instance() != null;
        statusRow(rows, "Screen control", screen, screen ? "The assistant can read the screen and press keys"
                : "OK opens Accessibility: turn on " + activity.getString(R.string.agent_service_label), () -> {
            if (screen) {
                showPermissions();
            } else {
                start(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            }
        });
        boolean voice = holdsAssistantRole();
        statusRow(rows, "Voice button", voice, voice ? "The remote's voice button opens TV Home's assistant"
                : "adb shell cmd role add-role-holder android.app.role.ASSISTANT dev.tvhome 0", this::showPermissions);
        if (adbOk == null && !adbBusy) {
            checkAdb();
        }
        statusRow(rows, "Local ADB", adbBusy ? null : adbOk,
                adbDetail != null ? adbDetail : "Lets the assistant press keys and run shell commands", this::connectAdb);
        boolean secure = granted(Manifest.permission.WRITE_SECURE_SETTINGS);
        statusRow(rows, "Secure settings", secure, secure ? "The assistant can change system settings"
                : "adb shell pm grant dev.tvhome android.permission.WRITE_SECURE_SETTINGS", this::showPermissions);
        rows.addView(line("OK on a row checks it again. From a computer, tools/assistant-setup.sh sets up"
                + " all of these at once.", 14, theme.textSecondary));
        focus(rows, null);
    }

    /** A quiet check: available() never brings up the TV's "Allow debugging?" prompt. */
    private void checkAdb() {
        adbBusy = true;
        Context app = activity.getApplicationContext();
        background(() -> {
            boolean ok = LocalAdb.available(app);
            activity.runOnUiThread(() -> {
                adbBusy = false;
                adbOk = ok;
                adbDetail = ok ? "The assistant can press keys and run shell commands"
                        : "OK connects. Accept the prompt on screen and tick Always allow";
                redrawIf("Permissions");
            });
        });
    }

    /** Runs a no-op command, which shows the TV's prompt for a new key, and waits up to a minute for it. */
    private void connectAdb() {
        if (adbBusy) {
            return;
        }
        adbBusy = true;
        adbDetail = "Accept the prompt on screen and tick Always allow";
        redraw.run();
        Context app = activity.getApplicationContext();
        background(() -> {
            String problem = null;
            try {
                LocalAdb.shell(app, "true", 60000);
            } catch (IOException | RuntimeException e) {
                problem = e.getMessage() != null ? e.getMessage() : e.toString();
            }
            String error = problem;
            activity.runOnUiThread(() -> {
                adbBusy = false;
                adbOk = error == null;
                adbDetail = error == null ? "Connected: the assistant can press keys and run shell commands"
                        : error.startsWith("no adbd")
                        ? "Nothing on port 5555: run adb tcpip 5555 from a computer (a reboot turns it off)"
                        : "Not connected: " + error + ". OK tries again";
                redrawIf("Permissions");
            });
        });
    }

    // --- TV channels -----------------------------------------------------------------------------
    // Sign-in state and passwords live in IptvStore's own preferences, never in the settings backup.
    // Provider pages are driven by OttProvider metadata, so a new provider needs no page of its own.

    private void showChannelSources() {
        showChannelSources(null);
    }

    /**
     * Every channel source on one page: the default, Airtel TV, the TV providers and the IPTV
     * sources with their status, and Add source. start ("providers" or "iptv") picks the row to
     * focus for the channel browser's shortcuts.
     */
    private void showChannelSources(String start) {
        iptvDraft = null;
        LinearLayout rows = page("TV channels", this::showChannelSources, toRail);
        String saved = ChannelBrowser.savedSourceId(activity);
        String current = ChannelBrowser.defaultSourceId(activity);
        boolean airtel = AirtelTv.isAirtelBox(activity);
        link(rows, "Default source", current.isEmpty() && !airtel ? "Add a TV provider or an IPTV source below"
                : saved.isEmpty() || saved.equals(current) ? "Live TV and the channel browser open on this source"
                : defaultSourceGone(saved), ChannelBrowser.sourceName(activity, current), this::showDefaultSource);
        toggleRow(rows, "Auto-tune typed numbers", "Tunes 3 seconds after the last digit; Back cancels",
                Prefs.autoTuneNumbers(activity), on -> Prefs.setAutoTuneNumbers(activity, on));

        if (airtel) {
            groupLabel(rows, "TV box");
            link(rows, "Airtel TV", "Channels from the box's own Airtel subscription", "Built in",
                    this::showAirtelTvInfo);
        }

        groupLabel(rows, "TV providers");
        View firstProvider = null;
        for (OttProvider p : OttProviders.ALL) {
            IptvSource source = IptvStore.providerSource(activity, p);
            boolean signed = IptvStore.providerUsable(activity, source);
            String detail = p.type().equals(providerBusyType) ? providerBusy
                    : !p.ready() || signed ? IptvStore.providerStatus(activity, p)
                    : "Not signed in · " + signInHow(p);
            String value = !p.ready() ? "Coming soon" : signed ? "Signed in" : "Sign in";
            View row = row(rows, dot(signed ? theme.accent : theme.mutedFill, 10), p.brand(), detail,
                    valueWithChevron(value), () -> openProviderPage(p));
            if (firstProvider == null) {
                firstProvider = row;
            }
        }

        groupLabel(rows, "IPTV sources");
        View firstIptv = null;
        for (IptvSource source : IptvStore.sources(activity)) {
            if (source.isProvider()) {
                continue;
            }
            String status = source.id.equals(iptvLoading) ? "Loading…" : IptvStore.status(activity, source.id);
            String kind = IPTV_TYPE_TITLES[indexOf(IPTV_TYPES, source.type)].split(" ")[0];
            View row = row(rows, dot(source.enabled ? theme.accent : theme.mutedFill, 10), source.label(),
                    status.isEmpty() ? kind : kind + " · " + status, valueWithChevron(source.enabled ? "" : "Off"),
                    () -> {
                        iptvId = source.id;
                        iptvError = null;
                        forgetFocus(iptvTitle(source)); // another source's row
                        showIptvSource();
                    });
            if (firstIptv == null) {
                firstIptv = row;
            }
        }
        View add = link(rows, "Add source", "M3U playlist, Xtream Codes account or Stalker portal", "",
                this::showIptvAdd);
        rows.addView(line("TV providers play your own subscriptions; IPTV sources play in TV Home's player, VLC"
                + " or Kodi. Switch sources in the channel browser with Menu, or OK on its title.", 14,
                theme.textSecondary));
        rows.addView(line(IPTV_EASIER + " add-m3u NAME URL, add-xtream NAME SERVER USER PASS, add-stalker NAME"
                + " PORTAL MAC; providers, provider-login and provider-otp sign in.", 14, theme.textSecondary));
        focus(rows, "providers".equals(start) ? firstProvider
                : "iptv".equals(start) ? (firstIptv != null ? firstIptv : add) : null);
    }

    /** "Mobile number and OTP": what signing in to the provider needs. */
    private static String signInHow(OttProvider p) {
        switch (p.signInMethod()) {
            case MOBILE_OTP:
                return p.accountLabel() + " and OTP";
            case TOKEN_PASTE:
                return "A token from the provider";
            default:
                return p.accountLabel() + " and " + p.secretLabel().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * Why the saved default isn't used: Live TV and the channel browser fall back to Airtel TV, or
     * off the Airtel box to the first usable source.
     */
    private String defaultSourceGone(String saved) {
        String current = ChannelBrowser.defaultSourceId(activity);
        String used = AirtelTv.isAirtelBox(activity) ? ", so Airtel TV is used"
                : current.isEmpty() ? ", and no other source is ready"
                : ", so " + ChannelBrowser.sourceName(activity, current) + " is used";
        IptvSource source = IptvStore.source(activity, saved);
        if (source == null) {
            return "The source you picked was removed" + used;
        }
        String name = ChannelBrowser.sourceName(activity, saved);
        return name + (source.isProvider() && source.enabled ? " is signed out" : " is off") + used;
    }

    /** Pick the source the channel browser opens on: Airtel TV (on its box), a signed-in provider or an IPTV source. */
    private void showDefaultSource() {
        LinearLayout rows = page("Default source", this::showDefaultSource, this::showChannelSources);
        String saved = ChannelBrowser.savedSourceId(activity);
        String current = ChannelBrowser.defaultSourceId(activity);
        if (!saved.isEmpty() && !saved.equals(current)) {
            rows.addView(line(defaultSourceGone(saved) + ".", 14, theme.accentText));
        }
        View checked = !AirtelTv.isAirtelBox(activity) ? null
                : radioRow(rows, "Airtel TV", "Channels from the TV box", current.isEmpty(), () -> {
                    ChannelBrowser.saveSourceId(activity, "");
                    saved();
                });
        boolean providerHeading = false;
        for (OttProvider p : OttProviders.ALL) {
            IptvSource source = IptvStore.providerSource(activity, p);
            if (!p.ready() || !source.enabled || !IptvStore.providerUsable(activity, source)) {
                continue;
            }
            if (!providerHeading) {
                groupLabel(rows, "TV providers");
                providerHeading = true;
            }
            View row = radioRow(rows, p.brand(), IptvStore.status(activity, source.id), p.type().equals(current),
                    () -> {
                        ChannelBrowser.saveSourceId(activity, p.type());
                        saved();
                    });
            checked = p.type().equals(current) ? row : checked;
        }
        boolean iptvHeading = false;
        for (IptvSource source : IptvStore.sources(activity)) {
            if (source.isProvider() || !source.enabled) {
                continue;
            }
            if (!iptvHeading) {
                groupLabel(rows, "IPTV sources");
                iptvHeading = true;
            }
            View row = radioRow(rows, source.label(), IptvStore.status(activity, source.id),
                    source.id.equals(current), () -> {
                        ChannelBrowser.saveSourceId(activity, source.id);
                        saved();
                    });
            checked = source.id.equals(current) ? row : checked;
        }
        if (!providerHeading && !iptvHeading && !AirtelTv.isAirtelBox(activity)) {
            rows.addView(line("No TV provider is signed in and no IPTV source is on yet.", 16, theme.text));
            checked = link(rows, "Add source", "M3U playlist, Xtream Codes account or Stalker portal", "",
                    this::showIptvAdd);
        }
        rows.addView(line("Live TV resumes the last channel played from this source, or opens the channel browser"
                + " on it. Picking a source in the browser changes this too. Signed-out providers and IPTV sources"
                + " that are off aren't listed.", 14, theme.textSecondary));
        focus(rows, checked);
    }

    private void showAirtelTvInfo() {
        LinearLayout rows = page("Airtel TV", this::showAirtelTvInfo, this::showChannelSources);
        rows.addView(line("Airtel TV's channels come from the TV box and its Airtel subscription, and play"
                + " through the box just as they always have. Nothing needs signing in here.", 16, theme.text));
        boolean isDefault = ChannelBrowser.defaultSourceId(activity).isEmpty();
        radioRow(rows, "Default source", "Live TV and the channel browser open on Airtel TV", isDefault, () -> {
            ChannelBrowser.saveSourceId(activity, "");
            saved();
        });
        rows.addView(line("In the channel browser, Airtel TV is the first source in the source list.", 14,
                theme.textSecondary));
        focus(rows, null);
    }

    private void openProviderPage(OttProvider p) {
        if (!p.type().equals(providerErrorType)) { // the last error stays until this provider's next try
            providerError = null;
            providerNotice = null;
            providerErrorType = p.type();
        }
        providerSecret = "";
        forgetFocus(p.brand()); // start on the next step, not where another visit left off
        showTvProvider(p);
    }

    /** A provider's status, then its sign-in steps in order, then its channel options. */
    private void showTvProvider(OttProvider p) {
        if (!p.type().equals(providerErrorType)) {
            providerError = null;
            providerNotice = null;
            providerSecret = "";
            providerErrorType = p.type();
        }
        IptvSource source = IptvStore.providerSource(activity, p);
        LinearLayout rows = page(p.brand(), () -> showTvProvider(p), this::showChannelSources);
        boolean signed = IptvStore.providerUsable(activity, source);
        boolean busy = p.type().equals(providerBusyType);
        String status = busy ? providerBusy : p.type().equals(iptvLoading) ? "Loading channels…"
                : signed ? "Signed in · " + IptvStore.providerStatus(activity, p) : IptvStore.providerStatus(activity, p);
        rows.addView(statusLine(signed, status));
        if (providerError != null) {
            rows.addView(line(providerError, 14, theme.accentText));
        }
        if (providerNotice != null) {
            rows.addView(line(providerNotice, 14, theme.text));
        }
        rows.addView(line(p.about(), 14, theme.textSecondary));
        // The device page link may carry a token in its path or query, so only its host goes on screen.
        String helpHost = Uri.parse(IptvStore.providerHelpUrl(activity, p)).getHost();
        if (helpHost != null && !helpHost.isEmpty()) {
            rows.addView(line("Remove a device on " + helpHost + ", signed in to your " + p.brand()
                    + " account, then sign in here again.", 14, theme.text));
        }
        if (!p.ready()) {
            focus(rows, null);
            return;
        }
        OttProvider.SignIn method = p.signInMethod();
        View next = null; // the step to start on
        groupLabel(rows, signed ? "Account" : "Sign in");
        if (p.accountLabel() != null) {
            View account = link(rows, p.accountLabel(), null, source.username.isEmpty() ? "Not set" : source.username,
                    () -> {
                        if (providerIdle()) {
                            showProviderAccount(p);
                        }
                    });
            next = source.username.isEmpty() ? account : null;
        }
        if (method == OttProvider.SignIn.MOBILE_OTP) {
            View send = row(rows, null, "Send OTP", source.username.isEmpty()
                    ? "Enter the " + p.accountLabel().toLowerCase(Locale.ROOT) + " first"
                    : "Texts a code to the number above", null, () -> sendOtpProvider(p));
            link(rows, "OTP code", null, providerSecret.isEmpty() ? "Not entered" : masked(providerSecret), () -> {
                if (providerIdle()) {
                    showProviderSecret(p);
                }
            });
            View verify = row(rows, null, "Verify", "Sign in with the code", null, () -> verifyOtpProvider(p));
            next = next != null ? next : providerSecret.isEmpty() ? send : verify;
        } else {
            boolean token = method == OttProvider.SignIn.TOKEN_PASTE;
            String secretValue;
            if (!providerSecret.isEmpty()) {
                secretValue = token ? masked(providerSecret) : "Typed, not saved yet";
            } else if (!source.password.isEmpty()) {
                secretValue = "Saved " + masked(source.password);
            } else {
                secretValue = token ? "Not entered" : "Not set";
            }
            View secret = link(rows, p.secretLabel(), null, secretValue, () -> {
                if (providerIdle()) {
                    showProviderSecret(p);
                }
            });
            View signIn = row(rows, null, "Sign in", token ? "Use this token on this TV"
                    : "Load your subscription's channels", null, () -> signInProvider(p));
            next = next != null ? next : providerSecret.isEmpty() && source.password.isEmpty() ? secret : signIn;
        }
        if (!p.languages().isEmpty() || signed) {
            groupLabel(rows, "Channels");
        }
        if (!p.languages().isEmpty()) {
            List<String> selected = selectedLanguages(p, source);
            boolean all = source.languages.trim().isEmpty();
            link(rows, "Languages", languagesSummary(p, source),
                    all ? "All" : selected.size() + " of " + p.languages().size(), () -> {
                        if (providerIdle()) {
                            showProviderLanguages(p);
                        }
                    });
        }
        if (signed) {
            next = row(rows, null, "Refresh channels", "Load the channel list again", null, () -> refreshProvider(p));
            row(rows, null, "Sign out", "Forget this TV's sign-in; the account stays filled in", null,
                    () -> signOutProvider(p));
        }
        rows.addView(line(method == OttProvider.SignIn.MOBILE_OTP
                ? IPTV_EASIER + " provider-otp " + p.type() + " ACCOUNT sends the code, provider-verify "
                        + p.type() + " CODE signs in and provider-logout " + p.type() + " signs out."
                : IPTV_EASIER + " provider-login " + p.type() + (p.accountLabel() != null ? " ACCOUNT " : " ")
                        + p.secretLabel().toUpperCase(Locale.ROOT) + " signs in and provider-logout " + p.type()
                        + " signs out.", 14, theme.textSecondary));
        focus(rows, hasFocusMemory(p.brand()) ? null : next);
    }

    /** False, with a note, while a sign-in, OTP or sign-out is still running. */
    private boolean providerIdle() {
        if (providerBusy == null) {
            return true;
        }
        Toast.makeText(activity, providerBusy, Toast.LENGTH_SHORT).show();
        return false;
    }

    private void showProviderAccount(OttProvider p) {
        IptvSource source = IptvStore.providerSource(activity, p);
        OttProvider.SignIn method = p.signInMethod();
        String label = p.accountLabel() == null ? "Account" : p.accountLabel();
        // The phone keypad has no letters, so only a number-only account gets it ("or email" needs a keyboard).
        boolean email = label.toLowerCase(Locale.ROOT).contains("email");
        int type = email ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
                : method == OttProvider.SignIn.MOBILE_OTP || method == OttProvider.SignIn.MOBILE_PASSWORD
                ? InputType.TYPE_CLASS_PHONE
                : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
        LinearLayout rows = textEntry(label, label, source.username, type, value -> {
            IptvStore.providerSetAccount(activity, p, value);
            providerError = null;
            providerErrorType = p.type();
            changed = true;
            if (!value.isEmpty()) { // back on the provider page, start on the next step
                rememberFocus(p.brand(), method == OttProvider.SignIn.MOBILE_OTP ? "Send OTP" : p.secretLabel());
            }
        }, () -> showProviderAccount(p), () -> showTvProvider(p));
        rows.addView(line("Your own account with " + p.brand() + ". Kept on this TV only.", 14,
                theme.textSecondary));
    }

    private void showProviderSecret(OttProvider p) {
        boolean otp = p.signInMethod() == OttProvider.SignIn.MOBILE_OTP;
        String title = otp ? "OTP code" : p.secretLabel();
        String placeholder = otp ? "Code from the SMS" : "Type the " + p.secretLabel().toLowerCase(Locale.ROOT);
        int type = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
        LinearLayout rows = textEntry(title, placeholder, "", type, value -> {
            providerSecret = value;
            providerError = null;
            providerErrorType = p.type();
            if (!value.isEmpty()) {
                rememberFocus(p.brand(), otp ? "Verify" : "Sign in");
            }
        }, () -> showProviderSecret(p), () -> showTvProvider(p));
        rows.addView(line(otp ? "The code stays on this screen until Verify checks it. Nothing is shown again."
                : "Kept in memory until Sign in succeeds, then saved on this TV only. Never shown on screen.",
                14, theme.textSecondary));
    }

    private List<String> selectedLanguages(OttProvider p, IptvSource source) {
        List<String> all = p.languages();
        List<String> selected = new ArrayList<>();
        String raw = source.languages.trim();
        if (raw.isEmpty()) {
            selected.addAll(all);
            return selected;
        }
        for (String part : raw.split(",")) {
            String lang = part.trim().toLowerCase(Locale.ROOT);
            if (all.contains(lang) && !selected.contains(lang)) {
                selected.add(lang);
            }
        }
        if (selected.isEmpty()) {
            selected.addAll(all);
        }
        return selected;
    }

    private String languagesSummary(OttProvider p, IptvSource source) {
        if (source.languages.trim().isEmpty()) {
            return "All languages";
        }
        List<String> selected = selectedLanguages(p, source);
        List<String> names = new ArrayList<>();
        for (String lang : selected) {
            names.add(lang.substring(0, 1).toUpperCase(Locale.ROOT) + lang.substring(1));
        }
        return String.join(", ", names);
    }

    private void showProviderLanguages(OttProvider p) {
        IptvSource source = IptvStore.providerSource(activity, p);
        List<String> all = p.languages();
        List<String> selected = selectedLanguages(p, source);
        boolean allSelected = source.languages.trim().isEmpty();
        LinearLayout rows = page("Languages", () -> showProviderLanguages(p), () -> showTvProvider(p));
        rows.addView(line("Pick the languages to list in the channel browser. Every language is shown until"
                + " you pick a few.", 14, theme.textSecondary));
        row(rows, null, "All languages", "List every language the provider has", toggle(allSelected), () -> {
            if (!allSelected) {
                IptvStore.providerSetLanguages(activity, p, "");
                changed = true;
                redraw.run();
            }
        });
        for (String lang : all) {
            String name = lang.substring(0, 1).toUpperCase(Locale.ROOT) + lang.substring(1);
            boolean on = selected.contains(lang);
            row(rows, null, name, null, toggle(on), () -> {
                List<String> next = new ArrayList<>();
                for (String option : all) {
                    boolean keep = selected.contains(option);
                    if (option.equals(lang)) {
                        keep = !on;
                    }
                    if (keep) {
                        next.add(option);
                    }
                }
                if (next.isEmpty()) {
                    Toast.makeText(activity, "Pick at least one language, or All languages", Toast.LENGTH_SHORT)
                            .show();
                    return;
                }
                String value = next.size() == all.size() ? "" : String.join(",", next);
                IptvStore.providerSetLanguages(activity, p, value);
                changed = true;
                redraw.run();
            });
        }
        rows.addView(line(IPTV_EASIER + " set " + p.type() + " languages tamil,telugu (or leave empty for all).",
                14, theme.textSecondary));
        focus(rows, null);
    }

    private void signInProvider(OttProvider p) {
        if (!providerIdle()) {
            return;
        }
        IptvSource source = IptvStore.providerSource(activity, p);
        String account = p.accountLabel() == null ? "" : source.username.trim();
        String secret = !providerSecret.isEmpty() ? providerSecret : source.password;
        if (p.accountLabel() != null && account.isEmpty()) {
            providerError = "Enter the " + p.accountLabel().toLowerCase(Locale.ROOT);
            providerErrorType = p.type();
            redraw.run();
            return;
        }
        if (secret == null || secret.isEmpty()) {
            providerError = "Enter the " + p.secretLabel().toLowerCase(Locale.ROOT);
            providerErrorType = p.type();
            redraw.run();
            return;
        }
        providerBusy = "Signing in…";
        providerBusyType = p.type();
        providerError = null;
        providerNotice = null;
        providerErrorType = p.type();
        redraw.run();
        Context app = activity.getApplicationContext();
        background(() -> {
            String error = null;
            try {
                IptvStore.providerLogin(app, p, account, secret);
            } catch (IOException | RuntimeException e) {
                error = providerProblem(e, secret);
            }
            String result = error;
            activity.runOnUiThread(() -> {
                providerDone();
                if (result == null) {
                    providerSecret = "";
                } else {
                    providerError = result;
                    providerErrorType = p.type();
                }
                changed = true;
                redrawProvider(p);
            });
        });
    }

    private void sendOtpProvider(OttProvider p) {
        if (!providerIdle()) {
            return;
        }
        IptvSource source = IptvStore.providerSource(activity, p);
        String account = source.username.trim();
        if (account.isEmpty()) {
            providerError = "Enter the " + (p.accountLabel() == null ? "mobile number"
                    : p.accountLabel().toLowerCase(Locale.ROOT));
            providerErrorType = p.type();
            redraw.run();
            return;
        }
        providerBusy = "Sending OTP…";
        providerBusyType = p.type();
        providerError = null;
        providerNotice = null;
        providerErrorType = p.type();
        redraw.run();
        Context app = activity.getApplicationContext();
        background(() -> {
            String error = null;
            try {
                IptvStore.providerSendOtp(app, p, account);
            } catch (IOException | RuntimeException e) {
                error = providerProblem(e, null);
            }
            String result = error;
            activity.runOnUiThread(() -> {
                providerDone();
                if (result == null) {
                    providerNotice = "OTP sent. Enter the code, then Verify.";
                    rememberFocus(p.brand(), "OTP code");
                } else {
                    providerError = result;
                    providerErrorType = p.type();
                }
                changed = true;
                redrawProvider(p);
            });
        });
    }

    private void verifyOtpProvider(OttProvider p) {
        if (!providerIdle()) {
            return;
        }
        String code = providerSecret.trim();
        if (code.isEmpty()) {
            providerError = "Enter the " + p.secretLabel().toLowerCase(Locale.ROOT);
            providerErrorType = p.type();
            redraw.run();
            return;
        }
        providerBusy = "Verifying…";
        providerBusyType = p.type();
        providerError = null;
        providerNotice = null;
        providerErrorType = p.type();
        redraw.run();
        Context app = activity.getApplicationContext();
        background(() -> {
            String error = null;
            try {
                IptvStore.providerVerifyOtp(app, p, code);
            } catch (IOException | RuntimeException e) {
                error = providerProblem(e, code);
            }
            String result = error;
            activity.runOnUiThread(() -> {
                providerDone();
                if (result == null) {
                    providerSecret = "";
                } else {
                    providerError = result;
                    providerErrorType = p.type();
                }
                changed = true;
                redrawProvider(p);
            });
        });
    }

    private void refreshProvider(OttProvider p) {
        if (!providerIdle() || p.type().equals(iptvLoading)) {
            return;
        }
        iptvLoading = p.type();
        providerError = null;
        providerErrorType = p.type();
        changed = true;
        redraw.run();
        IptvStore.refresh(activity, p.type(), error -> {
            if (p.type().equals(iptvLoading)) {
                iptvLoading = null;
            }
            if (error != null) {
                providerError = error;
                providerErrorType = p.type();
            }
            changed = true;
            redrawProvider(p);
        });
    }

    private void signOutProvider(OttProvider p) {
        if (!providerIdle()) {
            return;
        }
        providerBusy = "Signing out…";
        providerBusyType = p.type();
        providerError = null;
        providerNotice = null;
        providerErrorType = p.type();
        redraw.run();
        Context app = activity.getApplicationContext();
        background(() -> {
            IptvStore.providerLogout(app, p);
            activity.runOnUiThread(() -> {
                providerDone();
                providerSecret = "";
                changed = true;
                forgetFocus(p.brand()); // Refresh and Sign out are gone: start on the first sign-in step
                redrawProvider(p);
            });
        });
    }

    private void providerDone() {
        providerBusy = null;
        providerBusyType = null;
    }

    /** Redraws the provider's page or the source list, whichever is on screen. */
    private void redrawProvider(OttProvider p) {
        redrawIf(p.brand());
        redrawIf("TV channels");
    }

    /** A provider error with no URL or secret in it. */
    private static String providerProblem(Throwable e, String secret) {
        String message = e.getMessage();
        if (message == null || message.trim().isEmpty() || message.contains("://")
                || secret != null && !secret.isEmpty() && message.contains(secret)) {
            return e instanceof IOException ? "Sign-in failed" : "Sign-in failed ("
                    + e.getClass().getSimpleName() + ")";
        }
        return message;
    }

    // --- IPTV sources ----------------------------------------------------------------------------
    // Saved by IptvStore in its own preferences, never in the settings backup: URLs, passwords and
    // MACs are credentials. Field names are IptvConfigReceiver's, which also parses the text.

    private void showIptvAdd() {
        LinearLayout rows = page("Add source", this::showIptvAdd, this::showChannelSources);
        String[] details = {"A playlist link: .m3u, .m3u8 or a panel's get.php",
                "A server URL with a username and password", "A portal URL and a MAC address, like a MAG box"};
        for (int i = 0; i < IPTV_TYPES.length; i++) {
            String type = IPTV_TYPES[i];
            link(rows, IPTV_TYPE_TITLES[i], details[i], "", () -> {
                iptvDraft = new IptvSource();
                iptvDraft.type = type;
                if (IptvSource.STALKER.equals(type)) {
                    iptvDraft.uaTemplate = "mag"; // what a portal expects unless told otherwise
                }
                iptvId = null;
                iptvError = null;
                forgetFocus(iptvTitle(iptvDraft));
                showIptvSource();
            });
        }
        rows.addView(line(IPTV_EASIER + " add-m3u NAME URL [--ua tivimate] [--referer URL] [--header 'Name: value']."
                + " tools/iptv-config.sh uas lists the User-Agent templates.", 14, theme.textSecondary));
        focus(rows, null);
    }

    /** The new source, else the saved one being edited; null if it's gone. */
    private IptvSource iptvSource() {
        return iptvDraft != null ? iptvDraft : iptvId != null ? IptvStore.source(activity, iptvId) : null;
    }

    /**
     * Saves a change to a saved source; a new one waits for Save and load channels. A source removed
     * meanwhile (from a computer) stays removed, and the next redraw leaves its page.
     */
    private void saveIptv(IptvSource source) {
        if (source != iptvDraft && IptvStore.source(activity, source.id) != null) {
            IptvStore.save(activity, source);
            changed = true; // Home's Live TV and Continue rows
        }
    }

    private String iptvTitle(IptvSource source) {
        return (source == iptvDraft ? "New " : "") + IPTV_TYPE_TITLES[indexOf(IPTV_TYPES, source.type)];
    }

    /** One source's fields, its HTTP identity and player, then Save (new) or Refresh and Delete. */
    private void showIptvSource() {
        IptvSource source = iptvSource();
        if (source == null) {
            showChannelSources();
            return;
        }
        boolean draft = source == iptvDraft;
        LinearLayout rows = page(iptvTitle(source), this::showIptvSource, draft ? this::showIptvAdd : this::showChannelSources);
        iptvLink(rows, "Name", source.name.isEmpty() ? null : source.name, "name");
        String urlLabel = IptvSource.M3U.equals(source.type) ? "Playlist URL"
                : IptvSource.XTREAM.equals(source.type) ? "Server URL" : "Portal URL";
        iptvLink(rows, urlLabel, source.url.isEmpty() ? null : IptvConfigReceiver.shownUrl(source.url), "url");
        if (IptvSource.STALKER.equals(source.type)) {
            iptvLink(rows, "MAC address", source.mac.isEmpty() ? null : IptvConfigReceiver.maskedMac(source.mac), "mac");
        }
        if (!IptvSource.M3U.equals(source.type)) {
            String optional = IptvSource.STALKER.equals(source.type) ? "Optional: " : "";
            iptvLink(rows, "Username", source.username.isEmpty() ? optional + "Not set" : source.username, "username");
            iptvLink(rows, "Password", source.password.isEmpty() ? optional + "Not set" : masked(source.password),
                    "password");
        }

        groupLabel(rows, "How TV Home asks for it");
        choiceRow(rows, "User-Agent", UserAgents.NAMES, indexOf(UserAgents.IDS, source.uaTemplate), i -> {
            source.uaTemplate = UserAgents.IDS[i];
            saveIptv(source);
            redraw.run();
        });
        if (UserAgents.CUSTOM.equals(source.uaTemplate)) {
            iptvLink(rows, "Custom User-Agent", source.userAgent.isEmpty() ? null : source.userAgent, "user_agent");
        }
        rows.addView(line("Sends " + UserAgents.forTemplate(source.uaTemplate, source.userAgent), 14,
                theme.textSecondary));
        iptvLink(rows, "Referer", source.referer.isEmpty() ? "None" : source.referer, "referer");
        iptvLink(rows, "Origin", source.origin.isEmpty() ? "None" : source.origin, "origin");
        int headers = source.extraHeaders.size();
        link(rows, "Extra headers", headers == 0 ? "None" : String.join(", ", source.extraHeaders.keySet()),
                String.valueOf(headers), this::showIptvHeaders);
        if (IptvSource.STALKER.equals(source.type)) {
            link(rows, "Advanced", "Serial number, device IDs and signature", "", this::showIptvIdentity);
        }

        groupLabel(rows, "Channels");
        iptvLink(rows, "EPG URL", source.epgUrl.isEmpty() ? (IptvSource.M3U.equals(source.type)
                ? "The playlist's own guide" : "The server's own guide") : IptvConfigReceiver.shownUrl(source.epgUrl),
                "epg_url");
        choiceRow(rows, "Player", IPTV_PLAYER_NAMES, indexOf(IptvConfigReceiver.PLAYERS, source.player), i -> {
            source.player = IptvConfigReceiver.PLAYERS[i];
            saveIptv(source);
            redraw.run();
        });
        quietToggle(rows, "Only live channels", "Leave out films and series", source.liveOnly, on -> {
            source.liveOnly = on;
            saveIptv(source);
        });
        quietToggle(rows, "Show in the channel browser", null, source.enabled, on -> {
            source.enabled = on;
            saveIptv(source);
        });

        if (draft) {
            row(rows, null, "Save and load channels", null, null, this::saveIptvDraft);
            row(rows, null, "Cancel", null, null, this::showIptvAdd);
            rows.addView(line(IPTV_EASIER + " add-" + source.type + ", with every field in one command.", 14,
                    theme.textSecondary));
        } else {
            String status = source.id.equals(iptvLoading) ? "Loading…" : IptvStore.status(activity, source.id);
            row(rows, null, "Refresh now", status.isEmpty() ? "Load the channel list again" : status, null, () -> {
                refreshIptv(source.id);
                redraw.run();
            });
            if (iptvError != null) {
                rows.addView(line("Last refresh: " + iptvError, 14, theme.accentText));
            }
            row(rows, null, "Delete", "Remove this source and its channels", null, this::showIptvDelete);
            rows.addView(line("Changes apply the next time the channels load. " + IPTV_EASIER + " set " + source.id
                    + " FIELD VALUE (ls lists sources and their IDs).", 14, theme.textSecondary));
        }
        focus(rows, null);
    }

    /** A source field row: OK opens its text page; detail is its value, or Not set. */
    private void iptvLink(LinearLayout rows, String label, String detail, String field) {
        link(rows, label, detail == null ? "Not set" : detail, "", () -> showIptvField(field));
    }

    /** The text page for one field. Passwords and MACs start empty, so they never show on screen. */
    private void showIptvField(String field) {
        IptvSource source = iptvSource();
        if (source == null) {
            showChannelSources();
            return;
        }
        boolean identity = field.equals("serial") || field.equals("device_id") || field.equals("device_id2")
                || field.equals("signature");
        boolean secret = field.equals("password") || field.equals("mac");
        int text = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
        int uri = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI;
        String title;
        String placeholder;
        String initial;
        String note;
        int type = text;
        switch (field) {
            case "name":
                title = "Source name";
                placeholder = source.label().isEmpty() ? "For example: Tamil channels" : source.label();
                initial = source.name;
                note = "What the channel browser calls it. Empty uses the server's name.";
                type = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS;
                break;
            case "url":
                title = IptvSource.M3U.equals(source.type) ? "Playlist URL"
                        : IptvSource.XTREAM.equals(source.type) ? "Server URL" : "Portal URL";
                placeholder = IptvSource.M3U.equals(source.type) ? "https://example.com/playlist.m3u"
                        : IptvSource.XTREAM.equals(source.type) ? "http://example.com:8080" : "http://example.com/c/";
                initial = source.url;
                note = IptvSource.M3U.equals(source.type)
                        ? "The playlist's full link. An Xtream panel's get.php link works too."
                        : IptvSource.XTREAM.equals(source.type)
                        ? "The server and port the provider gave, without player_api.php."
                        : "The portal link as the provider gave it, often ending in /c/ or /stalker_portal/c/.";
                type = uri;
                break;
            case "username":
                title = "Username";
                placeholder = "Your login";
                initial = source.username;
                note = IptvSource.STALKER.equals(source.type)
                        ? "Only for portals that ask for a login as well as the MAC address." : "From your provider.";
                break;
            case "password":
                title = "Password";
                placeholder = source.password.isEmpty() ? "Type the password" : "Current password " + masked(source.password);
                initial = "";
                note = "Kept on this TV only, never in a settings backup. Leave the field empty to keep the current one.";
                type = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
                break;
            case "mac":
                title = "MAC address";
                placeholder = source.mac.isEmpty() ? "00:1A:79:XX:XX:XX"
                        : "Current MAC " + IptvConfigReceiver.maskedMac(source.mac);
                initial = "";
                note = "Six pairs of hex digits, usually starting 00:1A:79, as your provider has it. Colons are"
                        + " optional. Leave the field empty to keep the current one.";
                type = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
                break;
            case "user_agent":
                title = "Custom User-Agent";
                placeholder = "For example: TiviMate/5.3.3 (Android 14)";
                initial = source.userAgent;
                note = "The exact string your provider allows. Channels that set their own still send theirs.";
                break;
            case "referer":
                title = "Referer";
                placeholder = "https://example.com/";
                initial = source.referer;
                note = "Sent as the Referer header when the provider checks where requests come from.";
                type = uri;
                break;
            case "origin":
                title = "Origin";
                placeholder = "https://example.com";
                initial = source.origin;
                note = "Sent as the Origin header, for providers that check it.";
                type = uri;
                break;
            case "epg_url":
                title = "EPG URL";
                placeholder = "https://example.com/guide.xml.gz";
                initial = source.epgUrl;
                note = "An XMLTV guide (.xml or .xml.gz). Empty uses the one the playlist or server names.";
                type = uri;
                break;
            case "serial":
                title = "Serial number";
                placeholder = "Not sent";
                initial = source.serial;
                note = "The MAG box's serial, from its System info.";
                break;
            case "device_id":
                title = "Device ID";
                placeholder = "Not sent";
                initial = source.deviceId;
                note = "Device ID 1 from the MAG box or another app the portal already knows.";
                break;
            case "device_id2":
                title = "Device ID 2";
                placeholder = "Not sent";
                initial = source.deviceId2;
                note = "Device ID 2, if the portal wants it.";
                break;
            default:
                title = "Signature";
                placeholder = "Not sent";
                initial = source.signature;
                note = "The signature the portal wants, if any.";
                break;
        }
        Runnable parent = identity ? this::showIptvIdentity : this::showIptvSource;
        LinearLayout rows = textEntry(title, placeholder, initial, type, value -> {
            if (secret && value.isEmpty()) {
                return; // keeps the current one
            }
            String error = IptvConfigReceiver.set(source, field, value);
            if (error != null) {
                Toast.makeText(activity, error, Toast.LENGTH_LONG).show();
                return;
            }
            saveIptv(source);
        }, () -> showIptvField(field), parent);
        if (!secret && !initial.isEmpty() || field.equals("password") && !source.password.isEmpty()) {
            row(rows, null, field.equals("password") ? "Remove password" : "Clear", null, null, () -> {
                IptvConfigReceiver.set(source, field, "");
                saveIptv(source);
                parent.run();
            });
        }
        rows.addView(line(note, 14, theme.textSecondary));
        rows.addView(line(iptvEasier(source, field), 14, theme.textSecondary));
    }

    private String iptvEasier(IptvSource source, String field) {
        String value = field.equals("headers") ? "'Name: value'" : "VALUE";
        return IPTV_EASIER + (source == iptvDraft ? " add-" + source.type + " sets every field in one command."
                : " set " + source.id + " " + field + " " + value);
    }

    private void showIptvHeaders() {
        IptvSource source = iptvSource();
        if (source == null) {
            showChannelSources();
            return;
        }
        LinearLayout rows = page("Extra headers", this::showIptvHeaders, this::showIptvSource);
        for (Map.Entry<String, String> header : source.extraHeaders.entrySet()) {
            String name = header.getKey();
            link(rows, name, header.getValue(), "", () -> {
                iptvHeader = name;
                showIptvHeader();
            });
        }
        link(rows, "Add header", "Cookie, X-Forwarded-For or any other the server wants", "", () -> {
            iptvHeader = null;
            showIptvHeader();
        });
        rows.addView(line("Sent with every playlist, guide and stream request. A channel's own headers win."
                + " User-Agent, Referer and Origin have their own rows.", 14, theme.textSecondary));
        rows.addView(line(iptvEasier(source, "headers"), 14, theme.textSecondary));
        focus(rows, null);
    }

    /** One header as "Name: value"; saving it under a new name replaces the old one. */
    private void showIptvHeader() {
        IptvSource source = iptvSource();
        if (source == null) {
            showChannelSources();
            return;
        }
        String name = iptvHeader;
        String initial = name == null ? "" : name + ": " + source.extraHeaders.get(name);
        LinearLayout rows = textEntry("Header", "Name: value", initial,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, text -> {
                    int colon = text.indexOf(':');
                    if (text.isEmpty()) {
                        return;
                    }
                    if (colon <= 0) {
                        Toast.makeText(activity, "Write the header as Name: value", Toast.LENGTH_LONG).show();
                        return;
                    }
                    Map<String, String> headers = new LinkedHashMap<>(source.extraHeaders);
                    if (name != null) {
                        headers.remove(name);
                    }
                    headers.put(text.substring(0, colon).trim(), text.substring(colon + 1).trim());
                    source.extraHeaders = headers;
                    saveIptv(source);
                }, this::showIptvHeader, this::showIptvHeaders);
        if (name != null) {
            row(rows, null, "Remove header", name, null, () -> {
                Map<String, String> headers = new LinkedHashMap<>(source.extraHeaders);
                headers.remove(name);
                source.extraHeaders = headers;
                saveIptv(source);
                showIptvHeaders();
            });
        }
        rows.addView(line("For example Cookie: session=abc123", 14, theme.textSecondary));
        rows.addView(line(iptvEasier(source, "headers"), 14, theme.textSecondary));
    }

    /** Stalker's serial and device IDs, with the warning about portals that lock to the first ones. */
    private void showIptvIdentity() {
        IptvSource source = iptvSource();
        if (source == null) {
            showChannelSources();
            return;
        }
        LinearLayout rows = page("Stalker identity", this::showIptvIdentity, this::showIptvSource);
        rows.addView(line("Leave these empty unless the portal refuses without them. A portal remembers the first"
                + " serial and device IDs it sees for a MAC, so made-up values can lock out the MAG box that"
                + " MAC belongs to. Copy them from that box or from the provider.", 16, theme.text));
        iptvLink(rows, "Serial number", source.serial.isEmpty() ? "Not sent" : source.serial, "serial");
        iptvLink(rows, "Device ID", source.deviceId.isEmpty() ? "Not sent" : source.deviceId, "device_id");
        iptvLink(rows, "Device ID 2", source.deviceId2.isEmpty() ? "Not sent" : source.deviceId2, "device_id2");
        iptvLink(rows, "Signature", source.signature.isEmpty() ? "Not sent" : source.signature, "signature");
        quietToggle(rows, "Derive IDs from the MAC", "Only if the portal asks for IDs and you have none to copy",
                source.deriveIds, on -> {
                    source.deriveIds = on;
                    saveIptv(source);
                });
        quietToggle(rows, "Include adult channels", "Lists parental-locked genres too", source.adult, on -> {
            source.adult = on;
            saveIptv(source);
        });
        rows.addView(line(iptvEasier(source, "device_id"), 14, theme.textSecondary));
        focus(rows, null);
    }

    private void showIptvDelete() {
        IptvSource source = iptvSource();
        if (source == null) {
            showChannelSources();
            return;
        }
        LinearLayout rows = page("Delete source", this::showIptvDelete, this::showIptvSource);
        rows.addView(line("Delete " + source.label() + "? Its channels, favourites and recent channels go from"
                + " TV Home. Add it again to get them back.", 16, theme.textSecondary));
        View cancel = row(rows, null, "Cancel", null, null, this::showIptvSource);
        row(rows, null, "Delete", null, null, () -> {
            IptvStore.remove(activity, source.id);
            changed = true;
            iptvId = null;
            showChannelSources();
        });
        focus(rows, cancel); // the safe choice
    }

    /** Saves the new source once it has what it needs, then loads its channels. */
    private void saveIptvDraft() {
        IptvSource source = iptvDraft;
        String missing = IptvConfigReceiver.missing(source);
        if (missing != null) {
            Toast.makeText(activity, "Not saved: " + missing, Toast.LENGTH_LONG).show();
            return;
        }
        IptvStore.save(activity, source); // gives it its id
        changed = true;
        iptvDraft = null;
        iptvId = source.id;
        refreshIptv(source.id);
        showIptvSource();
    }

    private void refreshIptv(String id) {
        iptvError = null;
        iptvLoading = id;
        IptvStore.refresh(activity, id, error -> {
            if (id.equals(iptvLoading)) {
                iptvLoading = null;
            }
            if (id.equals(iptvId)) {
                iptvError = error;
            }
            changed = true;
            redrawSourcePage();
        });
    }

    private boolean holdsAssistantRole() {
        if (Build.VERSION.SDK_INT >= 29) {
            RoleManager roles = activity.getSystemService(RoleManager.class);
            return roles != null && roles.isRoleHeld(RoleManager.ROLE_ASSISTANT);
        }
        String service = Settings.Secure.getString(activity.getContentResolver(), "voice_interaction_service");
        return service != null && service.startsWith(activity.getPackageName() + "/");
    }

    private boolean granted(String permission) {
        return activity.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * A page with one text field: OK opens the TV keyboard, its Done key or the Save row saves and
     * goes to parent, and BACK goes there without saving. Returns the rows, for a note or a reset row.
     * With TYPE_TEXT_FLAG_MULTI_LINE the field wraps over several lines and the card grows with it.
     */
    private LinearLayout textEntry(String title, String placeholder, String initial, int inputType,
            Consumer<String> save, Runnable self, Runnable parent) {
        boolean multiLine = (inputType & InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0;
        LinearLayout rows = page(title, self, parent);
        LinearLayout card = new LinearLayout(activity);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(px(20), px(multiLine ? 14 : 0), px(14), px(multiLine ? 14 : 0));
        card.setMinimumHeight(px(ROW_HEIGHT_DP));
        card.setBackground(fieldBackground());
        card.setAddStatesFromChildren(true); // the card draws the field's focus ring

        EditText field = new EditText(activity);
        field.setBackground(null);
        field.setPadding(0, 0, 0, 0);
        field.setTextSize(17);
        field.setTextColor(theme.text);
        field.setHint(placeholder);
        field.setHintTextColor(theme.textSecondary);
        field.setTypeface(MEDIUM); // before the input type, so key fields keep their monospace
        field.setInputType(inputType);
        if (multiLine) {
            field.setHorizontallyScrolling(false);
            field.setMaxLines(6);
            // The keyboard is told it's one line, so its key stays Done rather than a new line.
            field.setRawInputType(inputType & ~InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        } else {
            field.setSingleLine(true);
            if ((inputType & InputType.TYPE_MASK_VARIATION) == InputType.TYPE_TEXT_VARIATION_PASSWORD) {
                field.setTransformationMethod(PasswordTransformationMethod.getInstance()); // setSingleLine dropped it
            }
        }
        field.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        field.setShowSoftInputOnFocus(false); // only on OK, so DOWN can pass to Save
        field.setHighlightColor(theme.accentSoft);
        field.setDefaultFocusHighlightEnabled(false);
        if (Build.VERSION.SDK_INT >= 29) {
            GradientDrawable cursor = rounded(theme.accent, 1);
            cursor.setSize(px(2), px(20));
            field.setTextCursorDrawable(cursor);
        }
        field.setText(initial);
        field.setSelection(field.getText().length());

        Runnable commit = () -> {
            hideKeyboard(field);
            save.accept(field.getText().toString().trim());
            parent.run();
        };
        field.setOnClickListener(v -> showKeyboard(field));
        field.setOnKeyListener((v, keyCode, event) -> {
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER && event.getAction() == KeyEvent.ACTION_DOWN) {
                showKeyboard(field);
                return true;
            }
            return false;
        });
        field.setOnEditorActionListener((v, actionId, event) -> {
            boolean enter = event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    && event.getAction() == KeyEvent.ACTION_DOWN;
            if (enter || actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_GO) {
                commit.run();
                return true;
            }
            return false;
        });
        card.addView(field, new LinearLayout.LayoutParams(0, WRAP, 1));
        LinearLayout.LayoutParams cardParams = rowParams(ROW_HEIGHT_DP);
        if (multiLine) {
            cardParams.height = WRAP;
        }
        rows.addView(card, cardParams);
        row(rows, null, "Save", null, null, commit);
        focus(rows, field);
        return rows;
    }

    private void showKeyboard(EditText field) {
        field.postDelayed(() -> {
            InputMethodManager imm = (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (field.hasFocus() && imm != null) {
                imm.showSoftInput(field, 0);
            }
        }, 80);
    }

    private void hideKeyboard(View view) {
        InputMethodManager imm = (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.hideSoftInputFromWindow(view.getWindowToken(), 0);
        }
    }

    /**
     * A toggle for an assistant setting: saved, and the page redrawn without marking Home for a
     * rebuild when settings close.
     */
    private void quietToggle(LinearLayout rows, String label, String detail, boolean on, Consumer<Boolean> save) {
        row(rows, null, label, detail, toggle(on), () -> {
            save.accept(!on);
            redraw.run();
        });
    }

    /** A permission row: a dot, On or Off ("Checking…" while on is null), and what to do about it. */
    private void statusRow(LinearLayout rows, String label, Boolean on, String detail, Runnable onClick) {
        String state = on == null ? "Checking…" : on ? "On" : "Off";
        row(rows, dot(Boolean.TRUE.equals(on) ? theme.accent : theme.mutedFill, 12), label, detail, value(state),
                onClick);
    }

    /** Draws the page again if it is still the one on screen. */
    private void redrawIf(String title) {
        if (dialog.isShowing() && title.equals(pageTitle)) {
            redraw.run();
        }
    }

    /** Network and ADB work: off the main thread, reporting back with activity.runOnUiThread. */
    private static void background(Runnable work) {
        new Thread(work, "settings").start();
    }

    /** ••••abcd: enough to tell keys apart, not enough to read one off the screen. */
    private static String masked(String key) {
        return "••••" + (key.length() > 8 ? key.substring(key.length() - 4) : "");
    }

    /** "id · free · tools · vision · 128K", leaving out what the provider didn't say. */
    private static String modelDetail(LlmClient.Model model) {
        List<String> parts = new ArrayList<>();
        if (!model.id.equals(model.name)) {
            parts.add(model.id);
        }
        if (model.free) {
            parts.add("free");
        }
        if (model.tools) {
            parts.add("tools");
        }
        if (model.images) {
            parts.add("vision");
        }
        if (model.contextLength >= 1_000_000) {
            parts.add(String.format(Locale.US, "%.1f", model.contextLength / 1_000_000.0).replace(".0", "") + "M");
        } else if (model.contextLength > 0) {
            parts.add(Math.max(1, Math.round(model.contextLength / 1000f)) + "K");
        }
        return parts.isEmpty() ? null : TextUtils.join(" · ", parts);
    }

    /**
     * Clears the panel for a page and draws its breadcrumb and title; returns the list to fill with
     * rows. self draws the page again after a change; parent is where BACK goes: toRail on a
     * category's own page.
     */
    private LinearLayout page(String title, Runnable self, Runnable parent) {
        // Leaving the key capture or voice test page any way at all (the rail too) ends it.
        if (captureTarget != 0 && !title.equals(pageTitle)) {
            captureTarget = 0;
            captureMessage = null;
        }
        if ("Test voice".equals(pageTitle) && !title.equals(pageTitle)) {
            stopVoiceTest();
        }
        if (parent == toRail) {
            trail.clear();
        }
        int at = trail.indexOf(title);
        if (at >= 0) {
            trail.subList(at + 1, trail.size()).clear();
        } else {
            trail.add(title);
        }
        pageTitle = title;
        redraw = self;
        back = parent;
        if (railTheme != theme) {
            buildRail();
        }
        // Removing the focused row would hand focus to the first rail item and switch category.
        boolean hadFocus = pageHost.hasFocus();
        if (hadFocus) {
            rail.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        }
        pageHost.removeAllViews();
        if (hadFocus) {
            rail.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
        }
        pageFocus = null;

        LinearLayout column = new LinearLayout(activity);
        column.setOrientation(LinearLayout.VERTICAL);
        String path = trail.size() > 1 ? TextUtils.join("  ›  ", trail.subList(0, trail.size() - 1)) : "";
        column.addView(titleBlock(path, title, hintFor(title)));

        ScrollView scroll = new ScrollView(activity);
        scroll.setFocusable(false); // a focused ScrollView shows a grey box and no row ring
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setVerticalFadingEdgeEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setSmoothScrollingEnabled(!Prefs.reducedMotion(activity));
        // ScrollView scrolls a focused row to its edge, not its padding: rows may draw in the padding,
        // and the panel's rounded outline clips them.
        scroll.setPadding(px(PANEL_PAD_DP), px(PANEL_PAD_DP), px(PANEL_PAD_DP), px(PANEL_PAD_DP));
        scroll.setClipToPadding(false);
        GradientDrawable panel = rounded(theme.surface, Math.min(theme.cornerRadiusDp, 16));
        panel.setStroke(px(1), theme.outline);
        scroll.setBackground(panel);
        scroll.setClipToOutline(true);
        LinearLayout rows = new LinearLayout(activity);
        rows.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(rows, new ScrollView.LayoutParams(MATCH, WRAP));
        column.addView(scroll, new LinearLayout.LayoutParams(MATCH, 0, 1));
        pageHost.addView(column, new FrameLayout.LayoutParams(MATCH, MATCH));
        return rows;
    }

    /** A kicker, title and hint, each one line, so the rail's heading and every page's line up. */
    private View titleBlock(String kicker, String title, String hint) {
        LinearLayout block = new LinearLayout(activity);
        block.setOrientation(LinearLayout.VERTICAL);
        TextView top = caps(kicker, 12, theme.accentText);
        top.setMaxLines(1); // setSingleLine would drop the capitals
        top.setEllipsize(TextUtils.TruncateAt.END);
        block.addView(top);
        TextView heading = text(title, 24, theme.text, MEDIUM);
        heading.setSingleLine(true);
        heading.setEllipsize(TextUtils.TruncateAt.END);
        block.addView(heading);
        TextView sub = text(hint, 14, theme.textSecondary);
        sub.setSingleLine(true);
        sub.setEllipsize(TextUtils.TruncateAt.END);
        block.addView(sub);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH, WRAP);
        params.bottomMargin = px(14);
        block.setLayoutParams(params);
        return block;
    }

    /** The panel's inner width, for pages that size their own cells. */
    private int panelWidth() {
        return activity.getResources().getDisplayMetrics().widthPixels - 2 * px(SIDE_DP) - px(RAIL_DP)
                - px(RAIL_GAP_DP) - 2 * px(PANEL_PAD_DP);
    }

    private static String hintFor(String title) {
        switch (title) {
            case "Look & feel": return "Theme, accent, wallpaper, shape and motion";
            case "Home": return "Rows, tiles, clock and status";
            case "TV channels": return "Where channels come from, and where Live TV opens";
            case "System": return "Sleep timer, apps and the Home button";
            case "Backup & about": return "Export, import or reset settings";
            case "Theme": return "Pick a palette for every screen";
            case "Accent colour": return "Choose the highlight colour";
            case "Wallpaper": return "Choose a background for Home and menus";
            case "Sections": return "Show, hide and reorder Home rows";
            case "Reset settings": return "Put theme, layout and motion back to defaults";
            case "Assistant": return "The AI that the voice button talks to";
            case "Primary key": return "Press a key to open the assistant";
            case "Secondary key": return "Press an extra key to open the assistant";
            case "Speech API key": return "Key for the cloud speech recognizer";
            case "Sarvam API key": return "Key for Sarvam speech input and cloud voice";
            case "Reply voice": return "Pick the voice replies speak with";
            case "Sarvam voice": return "Pick a Bulbul cloud voice for replies";
            case "Base URL": return "Where the assistant sends its requests";
            case "API key": return "Your provider's key, kept on this TV only";
            case "Model": return "The model the assistant thinks with";
            case "Model id": return "Type the exact id the provider uses";
            case "Permissions": return "What the assistant needs on this TV";
            case "Personalise": return "Name, language, voice and how the assistant looks";
            case "Assistant name": return "What the assistant calls itself";
            case "Custom instructions": return "Your own rules, added to every request";
            case "Assistant accent": return "The assistant's highlight colour";
            case "Skills": return "Know-how the assistant loads when a request needs it";
            case "Scheduled": return "Sleep timer, reminders and requests set for later";
            case "Test voice": return "Check the microphone, the recognizer and the reply voice";
            case "Delete skill": return "Remove a skill you added or the assistant learned";
            case "Default source": return "Where Live TV and the channel browser open";
            case "Airtel TV": return "Channels from the TV box, built in";
            case "Mobile number or subscriber ID": return "The mobile number or Tata Play subscriber ID";
            case "SunNXT": return "Live TV from your SunNXT subscription";
            case "JioTV": return "Live TV from your JioTV subscription";
            case "Tata Play": return "Live TV from your Tata Play subscription";
            case "ZEE5": return "Live TV from your ZEE5 subscription";
            case "JioHotstar": return "Live TV from your JioHotstar subscription";
            case "Languages": return "Languages shown in the channel browser";
            case "Mobile number": return "The mobile number on your account";
            case "Mobile number or email": return "The mobile number or email you sign in with";
            case "Email": return "The email on your account";
            case "OTP": return "The one-time code the provider sent";
            case "OTP code": return "The one-time code the provider sent";
            case "Token": return "A token copied from the provider's app or website";
            case "Add source": return "Pick the kind of IPTV service";
            case "M3U playlist": return "A playlist link and how to fetch it";
            case "Xtream Codes account": return "A server login and how to fetch its channels";
            case "Stalker portal": return "A portal, its MAC address and how to fetch its channels";
            case "New M3U playlist":
            case "New Xtream Codes account":
            case "New Stalker portal": return "Fill in the fields, then Save and load channels";
            case "Source name": return "What the channel browser calls this source";
            case "Playlist URL": return "Where the M3U playlist is";
            case "Server URL": return "The Xtream Codes server's address";
            case "Portal URL": return "The Stalker portal's address";
            case "Username": return "The login your provider gave you";
            case "Password": return "Kept on this TV only";
            case "MAC address": return "The MAC your portal subscription is for";
            case "Custom User-Agent": return "The exact User-Agent your provider allows";
            case "Referer": return "Sent as the Referer header";
            case "Origin": return "Sent as the Origin header";
            case "EPG URL": return "An XMLTV guide for these channels";
            case "Extra headers": return "Other headers sent with every request";
            case "Header": return "One header, written Name: value";
            case "Stalker identity": return "Serial and device IDs some portals ask for";
            case "Serial number":
            case "Device ID":
            case "Device ID 2":
            case "Signature": return "Copy it from the MAG box or your provider";
            case "Delete source": return "Remove the source and its channels";
            default: return "";
        }
    }

    /**
     * Focuses preferred, else the row focused when this page was last drawn (by its label, as
     * status lines above it come and go, else by position), else the first. While the rail has
     * focus the panel only notes the row, for RIGHT; focus never moves without a key press.
     */
    private void focus(LinearLayout rows, View preferred) {
        View target = preferred != null && preferred.isFocusable() ? preferred : null;
        String label = focusLabelByPage.get(pageTitle);
        if (target == null && label != null) {
            target = firstFocusable(rows.findViewWithTag(label));
        }
        Integer index = focusByPage.get(pageTitle);
        if (target == null && index != null && index < rows.getChildCount()) {
            target = firstFocusable(rows.getChildAt(index));
        }
        if (target == null) {
            target = firstFocusable(rows);
        }
        pageFocus = target;
        if (rail.hasFocus()) {
            return;
        }
        if (target == null || !target.requestFocus()) {
            focusRail(); // a page with nothing to focus
        }
    }

    private static View firstFocusable(View view) {
        if (view == null || view.getVisibility() != View.VISIBLE) {
            return null;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = firstFocusable(group.getChildAt(i));
                if (found != null) {
                    return found;
                }
            }
        }
        return view.isFocusable() ? view : null;
    }

    private void rememberFocus(View row, int index, String label) {
        String title = pageTitle;
        row.setTag(label);
        row.setOnFocusChangeListener((v, hasFocus) -> {
            if (hasFocus) {
                focusByPage.put(title, index);
                focusLabelByPage.put(title, label);
            }
        });
    }

    /** Sets the row a page focuses when it is next drawn, such as the next sign-in step. */
    private void rememberFocus(String title, String label) {
        focusByPage.remove(title);
        focusLabelByPage.put(title, label);
    }

    private void forgetFocus(String title) {
        focusByPage.remove(title);
        focusLabelByPage.remove(title);
    }

    private boolean hasFocusMemory(String title) {
        return focusByPage.containsKey(title) || focusLabelByPage.containsKey(title);
    }

    private void iptvChanged() {
        pageHost.removeCallbacks(redrawSources);
        pageHost.post(redrawSources);
    }

    /**
     * After a source change: draws the source list, Default source, a provider's page or a source's
     * page again, and leaves a source's page once the source is gone. Text pages keep what is typed.
     */
    private void redrawSourcePage() {
        if (!dialog.isShowing() || redraw == null) {
            return;
        }
        // A saved source's page is titled by its type alone; "New ..." drafts aren't saved yet.
        boolean sourcePage = "TV channels".equals(pageTitle) || "Default source".equals(pageTitle)
                || Arrays.asList(IPTV_TYPE_TITLES).contains(pageTitle);
        for (OttProvider p : OttProviders.ALL) {
            sourcePage |= p.brand().equals(pageTitle);
        }
        if (sourcePage) {
            redraw.run();
        }
    }

    /** After a change is saved: tells Home on close, picks up theme overrides and redraws the page. */
    private void saved() {
        changed = true;
        theme = Theme.current(activity);
        showWallpaper();
        AgentService.refreshBubble(); // theme, accent or corner may have changed
        redraw.run();
    }

    /**
     * Puts the new wallpaper (and theme, blur, transparency) behind this page and Home: at once when
     * it needs no drawing, else once it is drawn on WALLPAPERS. Only the latest change is drawn, so
     * holding a key on Wallpaper dim doesn't queue a render per step.
     */
    private void showWallpaper() {
        int request = ++wallpaperRequests;
        Drawable ready = Wallpaper.backgroundIfReady(activity, theme);
        if (ready != null) {
            setWallpaper(ready);
            return;
        }
        Theme wanted = theme;
        WALLPAPERS.execute(() -> {
            if (request != wallpaperRequests) {
                return; // a later change replaced this one
            }
            Wallpaper.background(activity, wanted);
            activity.runOnUiThread(() -> {
                if (request == wallpaperRequests && dialog.isShowing() && !activity.isDestroyed()) {
                    setWallpaper(Wallpaper.background(activity, theme)); // drawn now, so quick
                    if ("Look & feel".equals(pageTitle)) {
                        redraw.run(); // the preview card
                    }
                }
            });
        });
    }

    private void setWallpaper(Drawable wallpaper) {
        dialog.getWindow().setBackgroundDrawable(wallpaper);
        Drawable home = Wallpaper.backgroundIfReady(activity, theme); // its own: a drawable has one set of bounds
        if (home != null) {
            activity.getWindow().setBackgroundDrawable(home);
        }
    }

    // --- Rows ------------------------------------------------------------------------------------

    /** A row that opens a page: label, optional detail below it, and the current value with "›". */
    private View link(LinearLayout rows, String label, String detail, String current, Runnable open) {
        return row(rows, null, label, detail, valueWithChevron(current), open);
    }

    /** A row that picks one of a list: a tick on the chosen one, no chevron. */
    private View radioRow(LinearLayout rows, String label, String detail, boolean checked, Runnable onClick) {
        TextView tick = text(checked ? "✓" : "", 20, theme.accentText, BOLD);
        return row(rows, null, label, detail, tick, onClick);
    }

    private void groupLabel(LinearLayout rows, String label) {
        TextView view = caps(label, 12, theme.textSecondary);
        // The first group sits under the panel's padding; later ones get a gap above.
        view.setPadding(px(16), px(rows.getChildCount() == 0 ? 6 : 16), px(16), px(6));
        rows.addView(view, new LinearLayout.LayoutParams(MATCH, WRAP));
    }

    /** A provider's state as a dot and one line, not a row: there is nothing to press. */
    private View statusLine(boolean on, String status) {
        LinearLayout line = new LinearLayout(activity);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.setPadding(px(16), px(8), px(16), px(8));
        line.addView(dot(on ? theme.accent : theme.mutedFill, 10));
        TextView text = text(status, 16, theme.text, MEDIUM);
        text.setSingleLine(true);
        text.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, WRAP, 1);
        params.leftMargin = px(12);
        line.addView(text, params);
        return line;
    }

    /**
     * A focusable card row. leading (a dot, or a wallpaper preview with no LayoutParams), detail
     * and value may be null. A detail line or preview makes the row taller.
     */
    private View row(LinearLayout rows, View leading, String label, String detail, View value, Runnable onClick) {
        // Read this before buildRow() attaches the leading view, which gives it LayoutParams.
        boolean preview = leading != null && leading.getLayoutParams() == null;
        LinearLayout row = buildRow(leading, label, detail, value, onClick);
        int height = preview ? PREVIEW_ROW_DP : detail != null ? TALL_ROW_DP : ROW_HEIGHT_DP;
        rememberFocus(row, rows.getChildCount(), label);
        rows.addView(row, rowParams(height));
        return row;
    }

    /** Builds a row without adding it anywhere, so a section row can sit beside its ↑/↓ buttons. */
    private LinearLayout buildRow(View leading, String label, String detail, View value, Runnable onClick) {
        boolean preview = leading != null && leading.getLayoutParams() == null;
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(px(preview ? 10 : 16), 0, px(14), 0);
        row.setFocusable(true);
        row.setClickable(true);
        row.setDefaultFocusHighlightEnabled(false);
        row.setBackground(rowBackground());
        row.setOnClickListener(v -> onClick.run());
        if (leading != null) {
            LinearLayout.LayoutParams params = preview
                    ? new LinearLayout.LayoutParams(px(112), px(63))
                    : new LinearLayout.LayoutParams(leading.getLayoutParams());
            params.rightMargin = px(14);
            row.addView(leading, params);
        }
        TextView name = text(label, 17, theme.text, MEDIUM);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        if (detail == null) {
            row.addView(name, new LinearLayout.LayoutParams(0, WRAP, 1));
        } else {
            LinearLayout labels = new LinearLayout(activity);
            labels.setOrientation(LinearLayout.VERTICAL);
            labels.addView(name);
            TextView sub = text(detail, 14, theme.textSecondary);
            sub.setSingleLine(true);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            labels.addView(sub);
            row.addView(labels, new LinearLayout.LayoutParams(0, WRAP, 1));
        }
        if (value != null) {
            LinearLayout.LayoutParams params = value.getLayoutParams() instanceof LinearLayout.LayoutParams
                    ? (LinearLayout.LayoutParams) value.getLayoutParams()
                    : new LinearLayout.LayoutParams(WRAP, WRAP);
            params.leftMargin = px(12);
            row.addView(value, params);
        }
        return row;
    }

    private void toggleRow(LinearLayout rows, String label, boolean on, Consumer<Boolean> save) {
        toggleRow(rows, label, null, on, save);
    }

    private void toggleRow(LinearLayout rows, String label, String detail, boolean on, Consumer<Boolean> save) {
        row(rows, null, label, detail, toggle(on), () -> {
            save.accept(!on);
            saved();
        });
    }

    /** A small ↑/↓ button beside a section row; hidden when the row can't move further. */
    private View moveButton(LinearLayout parent, String glyph, boolean enabled, Runnable onClick) {
        TextView button = text(glyph, 20, theme.textSecondary, MEDIUM);
        button.setGravity(Gravity.CENTER);
        button.setFocusable(true);
        button.setClickable(true);
        button.setDefaultFocusHighlightEnabled(false);
        button.setBackground(focusBackground());
        button.setContentDescription(glyph.equals("↑") ? "Move up" : "Move down");
        button.setOnClickListener(v -> onClick.run());
        button.setVisibility(enabled ? View.VISIBLE : View.INVISIBLE);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(px(44), px(48));
        params.leftMargin = px(6);
        parent.addView(button, params);
        return button;
    }

    /** One of names, shown "‹ Normal ›": LEFT/RIGHT step, OK steps forward and wraps. */
    private void choiceRow(LinearLayout rows, String label, String[] names, int index, IntConsumer choose) {
        LinearLayout value = new LinearLayout(activity);
        value.setGravity(Gravity.CENTER_VERTICAL);
        value.addView(arrow("‹", index > 0), new LinearLayout.LayoutParams(px(24), WRAP));
        TextView current = text(names[index], 15, theme.text, MEDIUM);
        current.setGravity(Gravity.CENTER);
        current.setSingleLine(true);
        current.setEllipsize(TextUtils.TruncateAt.END);
        current.setMinWidth(px(128)); // fits "Claude compatible", so the arrows line up row to row
        value.addView(current, new LinearLayout.LayoutParams(WRAP, WRAP));
        value.addView(arrow("›", index < names.length - 1), new LinearLayout.LayoutParams(px(24), WRAP));
        View row = row(rows, null, label, null, value, () -> choose.accept((index + 1) % names.length));
        row.setOnKeyListener((v, keyCode, event) -> {
            int step = keyCode == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : 0;
            if (step == 0) {
                return false;
            }
            int next = index + step;
            if (next < 0 && event.getRepeatCount() == 0) {
                return false; // a fresh LEFT at the first value goes to the rail; a held one stops here
            }
            if (event.getAction() == KeyEvent.ACTION_DOWN && next >= 0 && next < names.length) {
                choose.accept(next);
            }
            return true;
        });
    }

    // --- Cards: Appearance preview, theme grid, accent grid --------------------------------------

    /** A live miniature of Home's top shelf in the current theme, accent, wallpaper, blur and dim. */
    private View previewCard(int columns, int tileWidth, int tileHeight) {
        FrameLayout card = new FrameLayout(activity);
        int radius = Math.min(theme.cornerRadiusDp, 24);
        GradientDrawable base = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{theme.backgroundTop, theme.backgroundBottom});
        base.setDither(true);
        base.setCornerRadius(px(radius));
        card.setBackground(base);
        card.setClipToOutline(true);

        // The wallpaper behind Home, scaled down: nothing is drawn again for the preview. While a new
        // one is still being drawn (showWallpaper) the card shows the theme gradient.
        Drawable wallpaper = Wallpaper.backgroundIfReady(activity, theme);
        if (wallpaper != null) {
            // Show the top of the full 16:9 wallpaper, as Home does, not a squashed centre strip.
            View band = new View(activity) {
                @Override
                protected void onDraw(Canvas canvas) {
                    wallpaper.setBounds(0, 0, getWidth(), getWidth() * 9 / 16);
                    wallpaper.draw(canvas);
                }
            };
            card.addView(band, new FrameLayout.LayoutParams(MATCH, MATCH));
        }

        // Border as a foreground so the wallpaper cannot hide it.
        GradientDrawable border = rounded(0x00000000, radius);
        border.setStroke(px(1), Theme.blend(theme.surface, theme.text, 0.22f));
        card.setForeground(border);
        card.setForegroundGravity(Gravity.FILL);

        LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(px(14), px(12), px(14), px(12));
        // The focused tile's ring and glow reach past the tile row and into this padding.
        content.setClipChildren(false);
        content.setClipToPadding(false);

        LinearLayout header = new LinearLayout(activity);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout titles = new LinearLayout(activity);
        titles.setOrientation(LinearLayout.VERTICAL);
        // Home's Live TV shelf, for the default source.
        String sourceId = ChannelBrowser.defaultSourceId(activity);
        String[] live = HomeActivity.liveLines(activity, sourceId,
                sourceId.isEmpty() ? null : HomeActivity.lastPlayed(activity, sourceId));
        titles.addView(caps(live[0], 10, theme.accentText));
        titles.addView(text("Live TV", 24, theme.text, MEDIUM));
        TextView detail = text(live[1], 13, theme.textSecondary);
        detail.setSingleLine(true);
        detail.setEllipsize(TextUtils.TruncateAt.END);
        titles.addView(detail);
        header.addView(titles, new LinearLayout.LayoutParams(0, WRAP, 1));

        LinearLayout clock = new LinearLayout(activity);
        clock.setOrientation(LinearLayout.VERTICAL);
        clock.setGravity(Gravity.END);
        java.util.Date now = new java.util.Date();
        String timeFormat = Prefs.clock24h(activity) ? "HH:mm" : "h:mm a";
        TextView time = text(new java.text.SimpleDateFormat(timeFormat, java.util.Locale.getDefault()).format(now),
                22, theme.text);
        time.setGravity(Gravity.END);
        clock.addView(time, new LinearLayout.LayoutParams(WRAP, WRAP));
        TextView date = text(new java.text.SimpleDateFormat("EEE d MMM", java.util.Locale.getDefault()).format(now),
                12, theme.textSecondary);
        date.setGravity(Gravity.END);
        clock.addView(date, new LinearLayout.LayoutParams(WRAP, WRAP));
        LinearLayout.LayoutParams clockParams = new LinearLayout.LayoutParams(WRAP, WRAP);
        clockParams.leftMargin = px(12);
        header.addView(clock, clockParams);
        clock.setVisibility("hidden".equals(Prefs.clockStyle(activity)) ? View.GONE : View.VISIBLE);
        content.addView(header, new LinearLayout.LayoutParams(MATCH, WRAP));

        List<Channel> favourites = FavouriteChannels.channelsNow(activity);
        LinearLayout tiles = new LinearLayout(activity);
        tiles.setClipChildren(false);
        tiles.setClipToPadding(false);
        LinearLayout.LayoutParams tilesParams = new LinearLayout.LayoutParams(MATCH, tileHeight + px(2));
        tilesParams.topMargin = px(8);
        content.addView(tiles, tilesParams);
        int gap = px(10);
        for (int i = 0; i < columns; i++) {
            TileView tile;
            if (i == 0) {
                tile = previewTile(theme.liveFill(), theme.live, true);
                TextView badge = text("LIVE", 11, theme.readableOn(theme.live), Typeface.DEFAULT_BOLD);
                badge.setLetterSpacing(0.08f);
                badge.setIncludeFontPadding(false);
                badge.setPadding(px(6), px(2), px(7), px(2));
                badge.setBackground(rounded(theme.live, Math.max(4, theme.cornerRadiusDp / 3)));
                FrameLayout.LayoutParams badgeParams = new FrameLayout.LayoutParams(WRAP, WRAP,
                        Gravity.TOP | Gravity.START);
                badgeParams.setMargins(px(8), px(8), 0, 0);
                tile.addView(badge, badgeParams);
                addTileCaption(tile, "Live TV", theme.text);
            } else if (i == 1) {
                tile = previewTile(theme.accentFill(), theme.accent, false);
                addTileIcon(tile, R.drawable.ic_star);
                addTileCaption(tile, "Favourites", theme.text);
                if (!favourites.isEmpty()) {
                    TextView count = text(String.valueOf(favourites.size()), 11, theme.onAccent,
                            Typeface.DEFAULT_BOLD);
                    count.setGravity(Gravity.CENTER);
                    count.setIncludeFontPadding(false);
                    count.setFontFeatureSettings("tnum");
                    count.setMinWidth(px(18));
                    count.setPadding(px(5), px(2), px(5), px(2));
                    count.setBackground(rounded(theme.accent, theme.cornerRadiusDp / 2));
                    FrameLayout.LayoutParams countParams = new FrameLayout.LayoutParams(WRAP, WRAP,
                            Gravity.TOP | Gravity.END);
                    countParams.setMargins(0, px(7), px(7), 0);
                    tile.addView(count, countParams);
                }
            } else if (i == 2) {
                tile = previewTile(new int[]{Theme.blend(theme.surface, theme.text, 0.05f), theme.surface},
                        theme.accent, false);
                addTileIcon(tile, R.drawable.ic_channels);
                addTileCaption(tile, "All channels", theme.text);
            } else if (i - 3 < favourites.size()) {
                Channel channel = favourites.get(i - 3);
                String title = channel.name.isEmpty() ? "Channel " + channel.number : channel.name;
                int hue = Color.HSVToColor(new float[]{Math.floorMod(title.hashCode(), 360), 0.55f, 0.75f});
                tile = previewTile(theme.hueFill(hue), hue, false);
                TextView number = text(channel.number, 20, theme.text, Typeface.DEFAULT_BOLD);
                number.setFontFeatureSettings("tnum");
                number.setPadding(px(8), px(6), px(8), 0);
                tile.addView(number, new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP | Gravity.START));
                TextView name = text(channel.name.isEmpty() ? "Channel" : channel.name, 12, theme.text, MEDIUM);
                name.setSingleLine(true);
                name.setEllipsize(TextUtils.TruncateAt.END);
                FrameLayout.LayoutParams nameParams = new FrameLayout.LayoutParams(MATCH, WRAP,
                        Gravity.BOTTOM | Gravity.START);
                nameParams.setMargins(px(8), 0, px(8), px(7));
                tile.addView(name, nameParams);
            } else {
                View spacer = new View(activity);
                LinearLayout.LayoutParams spacerParams = new LinearLayout.LayoutParams(0, 1, 1);
                if (i > 0) {
                    spacerParams.leftMargin = gap;
                }
                tiles.addView(spacer, spacerParams);
                continue;
            }
            LinearLayout.LayoutParams tileParams = new LinearLayout.LayoutParams(0, tileHeight, 1);
            if (i > 0) {
                tileParams.leftMargin = gap;
            }
            tiles.addView(tile, tileParams);
        }

        card.addView(content, new FrameLayout.LayoutParams(MATCH, MATCH));
        return card;
    }

    /** A non-interactive TileView so the preview shows Home's real tile surface and focus effect. */
    private TileView previewTile(int[] colors, int glowColor, boolean focused) {
        TileView tile = new TileView(activity, theme, colors, "preview", "", "");
        tile.setFocusable(false);
        tile.setClickable(false);
        tile.setGlow(glowColor);
        tile.setPreviewFocus(focused);
        return tile;
    }

    private void addTileIcon(TileView tile, int iconRes) {
        ImageView icon = new ImageView(activity);
        icon.setImageResource(iconRes);
        icon.setColorFilter(theme.text);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(px(18), px(18), Gravity.TOP | Gravity.START);
        params.setMargins(px(9), px(9), 0, 0);
        tile.addView(icon, params);
    }

    private void addTileCaption(TileView tile, String caption, int colour) {
        TextView label = text(caption, 14, colour, MEDIUM);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM | Gravity.START);
        params.setMargins(px(8), 0, px(8), px(8));
        tile.addView(label, params);
    }

    /** A wallpaper preview bitmap centre-cropped inside a rounded thumbnail, clipped by its outline. */
    private View thumb(Bitmap picture, int radiusDp) {
        View view = new View(activity) {
            private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
            private final RectF dest = new RectF();

            @Override
            protected void onDraw(Canvas canvas) {
                if (picture == null) {
                    return;
                }
                int width = getWidth();
                int height = getHeight();
                float scale = Math.max(width / (float) picture.getWidth(),
                        height / (float) picture.getHeight());
                float drawWidth = picture.getWidth() * scale;
                float drawHeight = picture.getHeight() * scale;
                float left = (width - drawWidth) / 2f;
                float top = (height - drawHeight) / 2f;
                dest.set(left, top, left + drawWidth, top + drawHeight);
                canvas.drawBitmap(picture, null, dest, paint);
            }
        };
        GradientDrawable background = rounded(theme.raised, radiusDp);
        background.setStroke(px(1), Theme.blend(theme.raised, theme.text, 0.18f));
        view.setBackground(background);
        view.setClipToOutline(true);
        view.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override
            public void getOutline(View v, android.graphics.Outline outline) {
                outline.setRoundRect(0, 0, v.getWidth(), v.getHeight(), px(radiusDp));
            }
        });
        return view;
    }

    /** One theme card drawn in its own palette, with a miniature Home and four palette dots. */
    private View themeCell(Theme option) {
        FrameLayout cell = new FrameLayout(activity);
        cell.setFocusable(true);
        cell.setClickable(true);
        cell.setDefaultFocusHighlightEnabled(false);
        cell.setPadding(px(3), px(3), px(3), px(3));
        int radius = Math.max(8, Math.min(18, option.cornerRadiusDp));
        GradientDrawable focus = rounded(0x00000000, radius + 3); // concentric with the card inside
        focus.setStroke(px(2), theme.focusRing);
        cell.setBackground(states(focus, new ColorDrawable(Color.TRANSPARENT)));

        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable cardBackground = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{option.backgroundTop, option.backgroundBottom});
        cardBackground.setCornerRadius(px(radius));
        cardBackground.setStroke(px(1), option.outline);
        card.setBackground(cardBackground);
        card.setPadding(px(12), px(10), px(12), px(9));

        LinearLayout top = new LinearLayout(activity);
        top.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout titles = new LinearLayout(activity);
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView kicker = text("LIVE TV", 10, option.accentText, MEDIUM);
        kicker.setAllCaps(true);
        kicker.setLetterSpacing(0.1f);
        titles.addView(kicker);
        titles.addView(text("Live TV", 14, option.text, MEDIUM));
        top.addView(titles, new LinearLayout.LayoutParams(0, WRAP, 1));
        TextView live = text("LIVE", 10, option.onLive, BOLD);
        live.setPadding(px(6), px(2), px(6), px(2));
        GradientDrawable liveBg = rounded(option.live, 5);
        live.setBackground(liveBg);
        top.addView(live, new LinearLayout.LayoutParams(WRAP, WRAP));
        card.addView(top, new LinearLayout.LayoutParams(MATCH, WRAP));

        LinearLayout tiles = new LinearLayout(activity);
        tiles.setClipChildren(false);
        addThemeTile(tiles, option.liveFill(), option, 0, 0, 0);
        addThemeTile(tiles, option.accentFill(), option, option.focusRing, 2, 8);
        addThemeTile(tiles, new int[]{Theme.blend(option.surface, option.text, 0.05f), option.surface},
                option, option.outline, 1, 8);
        LinearLayout.LayoutParams tileParams = new LinearLayout.LayoutParams(MATCH, 0, 1);
        tileParams.setMargins(0, px(6), 0, px(6));
        card.addView(tiles, tileParams);

        LinearLayout footer = new LinearLayout(activity);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = text(option.label(activity), 14, option.text, MEDIUM);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        footer.addView(name, new LinearLayout.LayoutParams(0, WRAP, 1));
        if (option.id.equals(theme.id)) {
            TextView tick = text("✓", 14, option.accentText, BOLD);
            tick.setPadding(0, 0, px(6), 0);
            footer.addView(tick);
        }
        for (int colour : new int[]{option.surface, option.accent, option.live, option.textSecondary}) {
            View dot = new View(activity);
            GradientDrawable circle = new GradientDrawable();
            circle.setShape(GradientDrawable.OVAL);
            circle.setColor(colour);
            circle.setStroke(px(1), option.outline);
            dot.setBackground(circle);
            LinearLayout.LayoutParams dotParams = new LinearLayout.LayoutParams(px(8), px(8));
            dotParams.leftMargin = px(4);
            footer.addView(dot, dotParams);
        }
        card.addView(footer, new LinearLayout.LayoutParams(MATCH, WRAP));
        cell.addView(card, new FrameLayout.LayoutParams(MATCH, MATCH));

        cell.setOnClickListener(v -> {
            if (!option.id.equals(theme.id)) {
                Theme.setCurrent(activity, option.id);
                saved();
            }
        });
        return cell;
    }

    private void addThemeTile(LinearLayout row, int[] colors, Theme option, int strokeColour, int strokeDp,
            int leftMarginDp) {
        FrameLayout tile = new FrameLayout(activity);
        GradientDrawable background = new GradientDrawable(GradientDrawable.Orientation.TL_BR, colors);
        background.setCornerRadius(px(Math.max(4, Math.min(10, option.cornerRadiusDp))));
        if (strokeDp > 0) {
            background.setStroke(px(strokeDp), strokeColour);
        }
        tile.setBackground(background);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, MATCH, 1);
        params.leftMargin = px(leftMarginDp);
        row.addView(tile, params);
    }

    /** One accent swatch in a 4-column grid; the current colour shows a tick. */
    private View accentCell(String name, int colour, boolean current, int override) {
        FrameLayout cell = new FrameLayout(activity);
        cell.setFocusable(true);
        cell.setClickable(true);
        cell.setDefaultFocusHighlightEnabled(false);
        cell.setPadding(px(3), px(3), px(3), px(3));
        GradientDrawable focus = rounded(0x00000000, Math.min(theme.cornerRadiusDp, 16));
        focus.setStroke(px(2), theme.focusRing);
        cell.setBackground(states(focus, new ColorDrawable(Color.TRANSPARENT)));

        LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER_HORIZONTAL);
        content.setPadding(0, px(8), 0, 0);
        FrameLayout circle = new FrameLayout(activity);
        GradientDrawable dotBackground = new GradientDrawable();
        dotBackground.setShape(GradientDrawable.OVAL);
        dotBackground.setColor(colour);
        dotBackground.setStroke(px(2), theme.outline);
        circle.setBackground(dotBackground);
        if (current) {
            TextView tick = text("✓", 18, theme.readableOn(colour), BOLD);
            tick.setGravity(Gravity.CENTER);
            circle.addView(tick, new FrameLayout.LayoutParams(MATCH, MATCH));
        }
        content.addView(circle, new LinearLayout.LayoutParams(px(38), px(38)));
        TextView label = text(name, 14, current ? theme.text : theme.textSecondary, MEDIUM);
        label.setGravity(Gravity.CENTER);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams labelParams = new LinearLayout.LayoutParams(MATCH, WRAP);
        labelParams.topMargin = px(6);
        content.addView(label, labelParams);
        cell.addView(content, new FrameLayout.LayoutParams(MATCH, MATCH));
        cell.setOnClickListener(v -> {
            if (!current) {
                Prefs.setAccentOverride(activity, override);
                saved();
            }
        });
        return cell;
    }

    /** Lays cells out in equally spaced columns; a short last row is padded with empty spacers. */
    private void addGrid(LinearLayout rows, List<View> cells, int columns, int cellHeightDp, int gapDp,
            int sidePadDp, int topPadDp) {
        LinearLayout row = null;
        for (int i = 0; i < cells.size(); i++) {
            if (i % columns == 0) {
                row = new LinearLayout(activity);
                row.setClipChildren(false);
                row.setPadding(px(sidePadDp), 0, px(sidePadDp), 0);
                LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(MATCH, WRAP);
                rowParams.topMargin = px(topPadDp);
                rows.addView(row, rowParams);
            }
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, px(cellHeightDp), 1);
            if (i % columns > 0) {
                params.leftMargin = px(gapDp);
            }
            row.addView(cells.get(i), params);
        }
        if (row != null) {
            int remainder = cells.size() % columns;
            if (remainder != 0) {
                for (int i = remainder; i < columns; i++) {
                    View spacer = new View(activity);
                    LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, px(cellHeightDp), 1);
                    params.leftMargin = px(gapDp);
                    row.addView(spacer, params);
                }
            }
        }
    }

    // --- Actions ---------------------------------------------------------------------------------

    private void exportSettings() {
        File file = backupFile();
        if (file == null) {
            backupStatus = "Storage isn't available";
        } else {
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(Prefs.exportJson(activity).getBytes(StandardCharsets.UTF_8));
                backupStatus = "Exported";
            } catch (IOException e) {
                backupStatus = "Couldn't write the file";
            }
        }
        redraw.run();
    }

    private void importSettings() {
        File file = backupFile();
        if (file == null || !file.isFile()) {
            backupStatus = "Export first, or copy a backup to the path below";
            redraw.run();
            return;
        }
        try {
            String json = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            if (!Prefs.importJson(activity, json)) {
                backupStatus = "That file isn't a TV Home backup";
                redraw.run();
                return;
            }
        } catch (IOException e) {
            backupStatus = "Couldn't read the file";
            redraw.run();
            return;
        }
        backupStatus = "Imported";
        saved();
    }

    // --- Views -----------------------------------------------------------------------------------

    private TextView value(String text) {
        return text(text, 15, theme.textSecondary, MEDIUM);
    }

    /** The current value in secondary text with an accent chevron after it. */
    private TextView valueWithChevron(String current) {
        SpannableStringBuilder shown = new SpannableStringBuilder(current == null ? "" : current);
        int start = shown.length();
        if (shown.length() > 0) {
            shown.append("  ");
        }
        shown.append("›");
        shown.setSpan(new ForegroundColorSpan(theme.accentText), start, shown.length(),
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        TextView view = value(shown.toString());
        view.setText(shown);
        view.setSingleLine(true);
        return view;
    }

    /** A step arrow beside a choice, faint when there's nothing further that way. */
    private TextView arrow(String glyph, boolean enabled) {
        TextView arrow = text(glyph, 20, theme.textSecondary, MEDIUM);
        arrow.setGravity(Gravity.CENTER);
        arrow.setAlpha(enabled ? 1f : 0.28f);
        return arrow;
    }

    private View toggle(boolean on) {
        FrameLayout track = new FrameLayout(activity);
        GradientDrawable trackBackground = rounded(on ? theme.accent : theme.mutedFill, 13);
        if (!on) {
            trackBackground.setStroke(px(1), theme.outline);
        }
        track.setBackground(trackBackground);
        View knob = new View(activity);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(on ? theme.onAccent : theme.textSecondary);
        knob.setBackground(circle);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(px(20), px(20),
                Gravity.CENTER_VERTICAL | (on ? Gravity.END : Gravity.START));
        params.setMargins(px(3), 0, px(3), 0);
        track.addView(knob, params);
        track.setLayoutParams(new LinearLayout.LayoutParams(px(46), px(26)));
        return track;
    }

    private View dot(int colour, int sizeDp) {
        View dot = new View(activity);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(colour);
        circle.setStroke(px(1), 0x40000000 | (theme.text & 0xFFFFFF)); // shows a dot the panel's colour
        dot.setBackground(circle);
        dot.setLayoutParams(new LinearLayout.LayoutParams(px(sizeDp), px(sizeDp)));
        return dot;
    }

    private TextView line(String text, int sizeSp, int colour) {
        TextView line = text(text, sizeSp, colour);
        line.setSingleLine(false);
        line.setLineSpacing(px(2), 1f);
        line.setPadding(px(16), px(4), px(16), px(8)); // lined up with the row labels
        return line;
    }

    private TextView text(String text, int sizeSp, int colour) {
        return text(text, sizeSp, colour, Typeface.DEFAULT);
    }

    private TextView text(String text, int sizeSp, int colour, Typeface typeface) {
        TextView view = new TextView(activity);
        view.setText(text);
        view.setTextSize(sizeSp);
        view.setTextColor(colour);
        view.setTypeface(typeface);
        return view;
    }

    /** Small letter-spaced capitals, for kickers, group labels and key names. */
    private TextView caps(String value, float sp, int colour) {
        TextView view = text(value, Math.round(sp), colour, MEDIUM);
        view.setTextSize(sp);
        view.setAllCaps(true);
        view.setLetterSpacing(0.16f);
        return view;
    }

    private LinearLayout.LayoutParams rowParams(int heightDp) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH, px(heightDp));
        params.bottomMargin = px(2);
        return params;
    }

    /** Rows sit on the panel with no fill of their own; focused, an accent tint and a 2 dp ring. */
    private Drawable rowBackground() {
        GradientDrawable focused = rounded(theme.tint(theme.surface, theme.accent, 0.12f),
                Math.min(theme.cornerRadiusDp, 12));
        focused.setStroke(px(2), theme.focusRing);
        return states(focused, new ColorDrawable(Color.TRANSPARENT));
    }

    /** A rail item: the row's focus look, and the panel's fill while its category is on screen. */
    private Drawable railBackground() {
        int radius = Math.min(theme.cornerRadiusDp, 12);
        GradientDrawable focused = rounded(theme.tint(theme.surface, theme.accent, 0.12f), radius);
        focused.setStroke(px(2), theme.focusRing);
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused}, focused);
        states.addState(new int[]{android.R.attr.state_selected}, rounded(theme.surface, radius));
        states.addState(new int[0], new ColorDrawable(Color.TRANSPARENT));
        return states;
    }

    /** A text field: a raised well with a hairline, so it shows on the panel before it is focused. */
    private Drawable fieldBackground() {
        int radius = Math.min(theme.cornerRadiusDp, 12);
        GradientDrawable normal = rounded(theme.raised, radius);
        normal.setStroke(px(1), theme.outline);
        GradientDrawable focused = rounded(theme.tint(theme.surface, theme.accent, 0.12f), radius);
        focused.setStroke(px(2), theme.focusRing);
        return states(focused, normal);
    }

    /** Accent-tinted fill and a ring while focused, transparent otherwise, for small buttons. */
    private Drawable focusBackground() {
        GradientDrawable focused = rounded(theme.accentSoft, Math.min(theme.cornerRadiusDp, 12));
        focused.setStroke(px(2), theme.focusRing);
        return states(focused, new ColorDrawable(Color.TRANSPARENT));
    }

    private static Drawable states(Drawable focused, Drawable normal) {
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused}, focused);
        states.addState(new int[0], normal);
        return states;
    }

    private GradientDrawable rounded(int colour, int radiusDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(colour);
        drawable.setCornerRadius(px(radiusDp));
        return drawable;
    }

    // --- Helpers ---------------------------------------------------------------------------------

    private static String sectionName(String id) {
        switch (id) {
            case "live": return "Live TV";
            case "suggestions": return "Assistant suggestions";
            case "recent": return "Continue";
            case "favourites": return "My apps";
            default: return "All apps";
        }
    }

    private static String accentName(int accent) {
        if (accent == 0) {
            return "Theme default";
        }
        for (int i = 0; i < ACCENTS.length; i++) {
            if (ACCENTS[i] == accent) {
                return ACCENT_NAMES[i];
            }
        }
        return String.format("#%06X", accent & 0xFFFFFF); // set by an edited backup
    }

    private static int indexOf(String[] values, String value) {
        for (int i = 0; i < values.length; i++) {
            if (values[i].equals(value)) {
                return i;
            }
        }
        return 0;
    }

    /** The choice closest to a stored value, which an edited backup may have set to anything. */
    private static int nearest(int[] values, int value) {
        int best = 0;
        for (int i = 1; i < values.length; i++) {
            if (Math.abs(values[i] - value) < Math.abs(values[best] - value)) {
                best = i;
            }
        }
        return best;
    }

    private static int nearest(float[] values, float value) {
        int best = 0;
        for (int i = 1; i < values.length; i++) {
            if (Math.abs(values[i] - value) < Math.abs(values[best] - value)) {
                best = i;
            }
        }
        return best;
    }

    private File backupFile() {
        File folder = activity.getExternalFilesDir(null);
        return folder == null ? null : new File(folder, BACKUP_NAME);
    }

    /** A path as adb and file managers know it: /sdcard rather than /storage/emulated/0. */
    private static String shown(File file) {
        return file.getPath().replace(Environment.getExternalStorageDirectory().getPath(), "/sdcard");
    }

    private String versionName() {
        try {
            return activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return "";
        }
    }

    private void start(Intent intent) {
        try {
            activity.startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException e) {
            Toast.makeText(activity, "Can't open that", Toast.LENGTH_SHORT).show();
        }
    }

    private int px(int dps) {
        return Math.round(dps * dp);
    }
}
