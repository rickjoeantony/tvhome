package dev.tvhome;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.MediaPlayer.TrackInfo;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.media3.common.MimeTypes;

import java.io.IOException;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * The built-in IPTV player on a SurfaceView: ExoPlayer with MediaPlayer as its fallback, the
 * source's headers and DRM, and the TV controls around it (channel banner with the current guide
 * entry, zapping, number entry, channel and group lists, options, a guide with catch-up playback,
 * seek and pause), all on the D-pad. IptvPlayer.chain() picks the players to try; when the built-in
 * engines fail before the first frame the stream is checked once (HTTP status, playlist or web
 * page) and the next player in the chain gets it, and a live stream that drops is reconnected a
 * few times. Own task, released on stop, so Home and the Airtel app get the decoder back.
 */
public final class IptvPlayerActivity extends Activity implements SurfaceHolder.Callback, Engine.Listener {


    static final String EXTRA_KEY = "key";
    static final String EXTRA_CATCHUP_START = "catchup_start";
    static final String EXTRA_CATCHUP_END = "catchup_end";
    static final String EXTRA_CATCHUP_TITLE = "catchup_title";
    /** Set once the key was looked up off the main thread, so a missing channel is reported, not retried. */
    private static final String EXTRA_LOOKED_UP = "looked_up";

    private static final long ZAP_DELAY_MS = 500;
    private static final long DIGIT_PAUSE_MS = 2000;
    private static final long BANNER_MS = 4000;
    /** How close to the end of today's guide the banner looks in tomorrow's for the next programme. */
    private static final long FOLLOWING_MS = 3 * 60 * 60 * 1000L;
    private static final long NOT_FOUND_MS = 2500;
    /** No onPrepared by then is a failure (research-playback.md 1.8). */
    private static final long HLS_PREPARE_MS = 10_000;
    private static final long TS_PREPARE_MS = 12_000;
    private static final long EXO_PREPARE_MS = 20_000;
    private static final long CATCHUP_SKIP_MS = 10_000;
    private static final long CATCHUP_FAST_SKIP_MS = 60_000;
    private static final long FIRST_FRAME_MS = 5000;
    /**
     * A DRM stream's first picture waits for its licence and the secure decoder, and Tata Play's
     * live streams change period (and licence) every few seconds while they start.
     */
    private static final long FIRST_FRAME_DRM_MS = 15000;
    /** A live TS rebuffer waits for 15 s of data before resuming; reconnecting is quicker. */
    private static final long TS_STALL_MS = 5000;
    private static final long HLS_STALL_MS = 12_000;
    private static final int MAX_RECONNECTS = 3;
    /** Playing this long without a drop starts the reconnect count again. */
    private static final long STABLE_MS = 30_000;
    /** A stream resolved longer ago than this is resolved again before an external player gets it. */
    private static final long FRESH_MS = 3000;
    private static final int PROBE_BYTES = 64 * 1024;
    private static final int MAX_DIGITS = 4;
    private static final int FIT = 0, FILL = 1, ZOOM = 2;
    private static final String[] ASPECTS = {"Fit", "Stretch", "Zoom"};
    private static final String[] QUALITIES = {"Auto", "1080p", "720p", "480p"};
    private static final String KEY_ASPECT = "aspect";
    private static final String KEY_QUALITY = "quality";
    private static final String TAG = "TVHome";
    private static final int NONE = 0, CHANNELS = 1, GROUPS = 2, OPTIONS = 3, GUIDE = 4;
    /** MediaPlayer error extras: status_t values from frameworks/av MediaErrors.h. */
    private static final int ERROR_IO = -1004, ERROR_MALFORMED = -1007, ERROR_UNSUPPORTED = -1010,
            ERROR_TIMED_OUT = -110;
    /** builtinFailed() for TV Home's own checks (timeouts, no video track): no error code to show. */
    private static final int NO_CODE = 0;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final Typeface LIGHT = Typeface.create("sans-serif-light", Typeface.NORMAL);
    private static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private static final AudioAttributes ATTRIBUTES = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build();

    private final Handler handler = new Handler(Looper.getMainLooper());
    /** Resolving, probing and releasing, in order: a player is released before the next one starts. */
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "iptv-player");
        thread.setDaemon(true);
        return thread;
    });
    private final Runnable finishLater = this::finish;
    private final Runnable zapTune = this::zapNow;
    private final Runnable endNumber = this::endNumber;
    private final Runnable hideBanner = () -> fadeOut(this.banner);
    private final Runnable hideDigits = () -> this.digitsBox.setVisibility(View.GONE);
    private final Runnable autoTuneTick = this::autoTuneTick;
    private final Runnable prepareTimeout = this::onPrepareTimeout;
    private final Runnable firstFrameTimeout = this::noFirstFrame;
    private final Runnable stallTimeout = this::reconnect;
    private final StringBuilder digits = new StringBuilder();
    private final Map<String, List<Programme>> programmeCache =
            new LinkedHashMap<String, List<Programme>>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, List<Programme>> eldest) {
                    return size() > 32;
                }
            };

    private Theme theme;
    private float dp;
    private boolean motion;
    private AudioManager audio;
    private AudioFocusRequest focus;
    private float volume = 1f;

    // Views
    private FrameLayout root;
    private SurfaceView surface;
    /** Black over the surface until the new channel's first frame: the last one's picture stays on it. */
    private View shutter;
    private View radioPanel;
    private ImageView radioLogo;
    private TextView radioName;
    private LinearLayout status;
    private TextView statusText;
    private LinearLayout card;
    private TextView cardTitle;
    private TextView cardDetail;
    private LinearLayout cardHints;
    private LinearLayout banner;
    private ImageView bannerLogo;
    private TextView bannerInitials;
    private TextView bannerNumber;
    private TextView bannerName;
    private TextView bannerDetails;
    private LinearLayout bannerHints;
    /** Which hints bannerHints shows (live, preview, playing, paused or card), so a re-show doesn't rebuild them. */
    private String bannerHintsMode;
    private LinearLayout bannerNow;
    private TextView bannerNowText;
    private ProgressBar bannerNowProgress;
    private TextView bannerNext;
    /** The typed number, and under it the auto-tune countdown (Prefs.autoTuneNumbers). */
    private LinearLayout digitsBox;
    private TextView digitsView;
    private TextView digitsHint;
    /** With auto-tune, when the typed number tunes (uptime). */
    private long autoTuneAt;
    private TextView subtitleView;
    private LinearLayout panel;
    private TextView panelTitle;
    private TextView panelSubtitle;
    private HorizontalScrollView guideScroll;
    private LinearLayout guideTabs;
    private LinearLayout panelHints;
    private ListView list;
    private LinearLayout catchupBar;
    private TextView catchupKicker;
    private TextView catchupTitle;
    private TextView catchupTime;
    private ProgressBar catchupProgress;
    private TextView bannerBadge;
    private Rows rows;
    private int overlay = NONE;

    // Channels
    private List<IptvChannel> zap = new ArrayList<>();
    private IptvChannel current;
    /**
     * BACK went down here, so its UP acts (a press begun in another window doesn't), and it was
     * held past the long-press time.
     */
    private boolean backPressed;
    private boolean backHeld;
    /** The zap list position the banner shows while a zap waits to tune; -1 for none. */
    private int pendingIndex = -1;
    /** Channels the list overlay shows (the zap list, a group, or all). */
    private List<IptvChannel> listChannels = Collections.emptyList();
    private List<String> groupNames = Collections.emptyList();
    private List<Option> options = Collections.emptyList();

    // Playback of current; generation changes with every tune and stop, so late results are dropped.
    private int generation;
    private Engine engine;
    private IptvStream stream;
    private IptvSource source;
    private long resolvedAt;
    /** The built-in player has opened stream: a Stalker link or a connection slot is spent. */
    private boolean streamUsed;
    private List<String> chain;
    private int step;
    /** The first external player in the chain that isn't installed, for "needs Kodi". */
    private String missing;
    /** Why the built-in player failed, shown if nothing else can play it. */
    private Engine.Failure failure;
    /** The built-in engines already tried for this stream: ExoPlayer first, MediaPlayer next. */
    private boolean triedExo;
    private boolean triedMp;
    /** The probe found a playlist or manifest at an extensionless URL: hint the engine's MIME type. */
    private boolean forceHls;
    private boolean forceDash;
    private boolean pendingSurfaceRetry;
    /** Set in catch-up: the programme being played from the guide; null for live TV. */
    private Programme catchupProgramme;
    /** Days of catch-up the channel offers, or 0. */
    private int catchupDays;
    /** Guide state for the overlay: selected day (0 today), programmes and load state. */
    private int guideDay;
    private List<Programme> guideProgrammes = Collections.emptyList();
    private boolean guideLoading;
    private String guideError;
    /** Today's guide for the playing channel, for the banner's now and next and pause restart. */
    private List<Programme> todayProgrammes = Collections.emptyList();
    /** Near midnight, the first programme in tomorrow's guide: what comes after today's last one. */
    private Programme following;
    /** Live was paused and the card offers restarting the current programme from catch-up. */
    private boolean pausedLiveCard;
    /** Where a VOD or catch-up stream that dropped picks up again once reconnected; 0 for the start. */
    private long resumeAt;
    /** When the timeline bar fades while playing (uptime); paused, it stays. */
    private long catchupBarUntil;
    private final Runnable catchupTick = new Runnable() {
        @Override
        public void run() {
            updateCatchupBar();
            if (catchupBar == null || catchupBar.getVisibility() != View.VISIBLE) {
                return;
            }
            boolean paused = engine != null && prepared && engine.isPaused();
            if (!paused && SystemClock.uptimeMillis() >= catchupBarUntil) {
                fadeOut(catchupBar);
                return;
            }
            handler.postDelayed(this, 500);
        }
    };
    private boolean deliberate;
    /** The tune that opened the activity: an external player then replaces it. */
    private boolean launchTune;
    private boolean surfaceReady;
    private boolean waitingForSurface;
    private boolean catchupCapable;
    /** A new surface was asked for because setDisplay failed; failing again gives up. */
    private boolean renewingSurface;
    private boolean prepared;
    /** When the engine started now must have shown its first picture (uptime); 0 before READY. */
    private long firstFrameDeadline;
    private boolean played;
    private boolean watched;
    private boolean probed;
    private boolean useWrapper;
    private String wrapperUrl;
    private boolean radio;
    private boolean hls;
    private int reconnects;
    /** Media server crashes on this tune: a stream that crashes it twice goes to the next player. */
    private int serverDeaths;
    private long playingSince;
    private int videoWidth;
    private int videoHeight;
    private int aspect;
    private int quality;
    /** The audio language picked in Options and its channel's key, kept for reconnects to it. */
    private String audioLanguage;
    private String audioChannel;
    /** What OK does while the card shows: try again, open in VLC... */
    private Runnable pendingAction;
    /** An external player took the channel; coming back shows its card instead of tuning again. */
    private String handedOff;
    private boolean stopped;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        theme = Theme.current(this);
        dp = getResources().getDisplayMetrics().density;
        motion = !Prefs.reducedMotion(this);
        audio = getSystemService(AudioManager.class);
        aspect = prefs().getInt(KEY_ASPECT, FIT);
        quality = prefs().getInt(KEY_QUALITY, Engine.QUALITY_AUTO);
        if (quality < 0 || quality >= QUALITIES.length) {
            quality = Engine.QUALITY_AUTO;
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        buildViews();
        setContentView(root);
        root.requestFocus();
        open(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        stopped = false; // onStart must not tune the old channel again
        handedOff = null;
        closeOverlay();
        open(intent);
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (!stopped || current == null) {
            return;
        }
        stopped = false;
        if (handedOff != null) {
            String player = handedOff;
            handedOff = null;
            showBanner(current);
            showHandedOff(player);
        } else {
            tune(current, false);
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (isChangingConfigurations()) {
            return;
        }
        stopped = true;
        generation++;
        handler.removeCallbacksAndMessages(null);
        releasePlayer();
        abandonFocus();
        // Home, the Airtel app or anything else in front ends the player; VLC and Kodi come back to it.
        if (handedOff == null) {
            finish();
        }
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        releasePlayer();
        worker.shutdown();
        super.onDestroy();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        LogoCache.trimMemory(level);
    }

    /** Tunes the intent's channel, with the zap list the caller gave or the channel's group. */
    private void open(Intent intent) {
        handler.removeCallbacks(finishLater);
        String key = intent.getStringExtra(EXTRA_KEY);
        List<IptvChannel> given = key == null ? null : IptvPlayer.takeZapList(key);
        IptvChannel channel = key == null ? null : IptvStore.find(this, key);
        if (channel == null && given != null) {
            channel = channels(given, key);
        }
        if (channel == null && key != null && !intent.getBooleanExtra(EXTRA_LOOKED_UP, false)) {
            // After a restart the source's cache isn't read yet: read it off the main thread, then retry.
            intent.putExtra(EXTRA_LOOKED_UP, true);
            Context app = getApplicationContext();
            new Thread(() -> {
                IptvStore.find(app, key);
                runOnUiThread(() -> {
                    if (!isFinishing() && intent == getIntent()) {
                        open(intent);
                    }
                });
            }, "iptv-find").start();
            return;
        }
        if (channel == null) {
            showCard("Channel not found", "It may have left its playlist. Refresh the source in Settings.");
            handler.postDelayed(finishLater, NOT_FOUND_MS);
            return;
        }
        zap = given != null && indexOf(given, channel) >= 0 ? given : groupList(channel);
        if (indexOf(zap, channel) < 0) {
            zap = new ArrayList<>(zap);
            zap.add(0, channel);
        }
        long catchupStart = intent.getLongExtra(EXTRA_CATCHUP_START, -1);
        if (catchupStart >= 0) {
            Programme programme = new Programme(intent.getStringExtra(EXTRA_CATCHUP_TITLE), "",
                    catchupStart, intent.getLongExtra(EXTRA_CATCHUP_END, catchupStart), true, "");
            beginPlayback(channel, true, true, programme);
        } else {
            beginPlayback(channel, true, true, null);
        }
    }

    private List<IptvChannel> groupList(IptvChannel channel) {
        List<IptvChannel> group = channel.group.isEmpty() ? Collections.emptyList()
                : IptvStore.inGroup(this, channel.sourceId, channel.group);
        return group.isEmpty() ? IptvStore.channels(this, channel.sourceId) : group;
    }

    // --- Tuning ----------------------------------------------------------------------------------

    private void tune(IptvChannel channel, boolean deliberate) {
        tune(channel, deliberate, false);
    }

    private void tune(IptvChannel channel, boolean deliberate, boolean launch) {
        beginPlayback(channel, deliberate, launch, null);
    }

    /**
     * Plays channel from the start of its chain, live or (when programme is given) that catch-up
     * programme. deliberate (a pick from a list, a number, the launch) opens an external player at
     * once; a zap shows a card and waits for OK instead, so zapping past a VLC channel doesn't
     * leave TV Home.
     */
    private void beginPlayback(IptvChannel channel, boolean deliberate, boolean launch, Programme programme) {
        handler.removeCallbacks(zapTune);
        clearNumber(); // a number being typed would tune over this channel, or stay on screen
        pendingIndex = -1;
        current = channel;
        this.deliberate = deliberate;
        launchTune = launch;
        catchupProgramme = programme;
        generation++;
        releasePlayer();
        stream = null;
        source = IptvStore.source(this, channel.sourceId);
        chain = null;
        step = 0;
        missing = null;
        failure = null;
        reconnects = 0;
        serverDeaths = 0;
        played = false;
        watched = false;
        probed = false;
        useWrapper = false;
        forceHls = false;
        forceDash = false;
        pendingSurfaceRetry = false;
        pausedLiveCard = false;
        resumeAt = 0;
        pendingAction = null;
        handedOff = null;
        videoWidth = 0;
        videoHeight = 0;
        applyAspect();
        radio = isRadio(channel);
        showRadio(radio);
        shutter.setVisibility(View.VISIBLE);
        hideCard();
        showStatus("Tuning");
        try {
            catchupDays = Math.max(0, IptvStore.catchupDays(this, channel));
        } catch (RuntimeException e) {
            catchupDays = 0;
        }
        long today = dayStart(0);
        todayProgrammes = cachedProgrammes(channel, today);
        if (!todayProgrammes.isEmpty()) {
            catchupCapable = true;
        }
        showCatchupBar(programme != null);
        showBanner(channel);
        fetchTodayProgrammes(channel, generation, today);
        resolveAndPlay();
    }

    private void resolveAndPlay() {
        int gen = generation;
        IptvChannel channel = current;
        Programme programme = catchupProgramme;
        Context app = getApplicationContext();
        background(() -> {
            IptvStream resolved = null;
            String error = null;
            try {
                resolved = programme == null ? IptvStore.resolve(app, channel)
                        : IptvStore.resolve(app, channel, programme.start, programme.end);
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "resolve failed: " + e.getClass().getSimpleName());
                error = e.getMessage();
            }
            IptvStream result = resolved;
            String message = error;
            handler.post(() -> {
                if (gen == generation) {
                    onResolved(result, message);
                }
            });
        });
    }

    private void onResolved(IptvStream resolved, String error) {
        if (resolved == null) {
            fail("Couldn't load " + title(current), shown(error, "The source didn't answer."), true);
            return;
        }
        stream = resolved;
        resolvedAt = SystemClock.elapsedRealtime();
        streamUsed = false;
        if (chain == null) {
            chain = IptvPlayer.chain(this, resolved, source);
            step = 0;
        }
        triedExo = false;
        triedMp = false;
        playStep();
    }

    /** Starts the chain's current player, skipping external ones that aren't installed. */
    private void playStep() {
        while (step < chain.size()) {
            String next = chain.get(step);
            if (IptvPlayer.BUILTIN.equals(next)) {
                startBuiltin();
                return;
            }
            if (ExternalPlayers.installed(this, next)) {
                external(next);
                return;
            }
            if (missing == null) {
                missing = next;
            }
            step++;
        }
        if (failure != null) {
            String note = "";
            if (missing != null) {
                String name = ExternalPlayers.name(missing);
                note = failure.detail.contains(name + " may play it")
                        ? " " + name + " is not installed."
                        : " " + name + " may play it, but it is not installed.";
            }
            fail(failure.title, failure.detail + note, true);
            return;
        }
        String reason = IptvPlayer.reason(stream);
        String needed = missing != null ? ExternalPlayers.name(missing) : "VLC or Kodi";
        fail("This channel needs " + needed + (reason != null ? " (" + reason + ")" : ""),
                needed + " is not installed on this TV.", false);
    }

    private void external(String player) {
        hideStatus();
        if (deliberate) {
            handOff(player);
            return;
        }
        String name = ExternalPlayers.name(player);
        String reason = IptvPlayer.reason(stream);
        String detail = failure != null && failure.detail.contains("Widevine") ? failure.detail
                : reason != null ? "This channel needs " + name + " (" + reason + ")."
                : failure != null ? "TV Home's player couldn't play it." : "This channel plays best in " + name + ".";
        showCard("Plays in " + name, detail, "OK", "Open in " + name, "▲▼", "Other channels");
        pendingAction = () -> handOff(player);
    }

    /** Gives the channel to VLC or Kodi with a fresh link (a Stalker link works once). */
    private void handOff(String player) {
        int gen = ++generation;
        releasePlayer();
        hideCard();
        showStatus("Opening in " + ExternalPlayers.name(player));
        if (stream != null && !streamUsed && SystemClock.elapsedRealtime() - resolvedAt < FRESH_MS) {
            launch(player, stream);
            return;
        }
        IptvChannel channel = current;
        Programme programme = catchupProgramme;
        Context app = getApplicationContext();
        background(() -> {
            IptvStream resolved = null;
            String error = null;
            try {
                resolved = programme == null ? IptvStore.resolve(app, channel)
                        : IptvStore.resolve(app, channel, programme.start, programme.end);
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "resolve failed: " + e.getClass().getSimpleName());
                error = e.getMessage();
            }
            IptvStream result = resolved;
            String message = error;
            handler.post(() -> {
                if (gen != generation) {
                    return;
                }
                if (result == null) {
                    fail("Couldn't load " + title(channel), shown(message, "The source didn't answer."), true);
                } else {
                    stream = result;
                    launch(player, result);
                }
            });
        });
    }

    private void launch(String player, IptvStream ready) {
        String name = ExternalPlayers.name(player);
        if (!ExternalPlayers.open(this, player, ready)) {
            fail("Couldn't open " + name, name + " is not installed or wouldn't start.", true);
            return;
        }
        noteWatched();
        hideStatus();
        if (launchTune) {
            finish(); // BACK in VLC or Kodi then returns to where the channel was picked
            return;
        }
        handedOff = player;
        showHandedOff(player);
    }

    private void showHandedOff(String player) {
        String name = ExternalPlayers.name(player);
        showCard("Opened in " + name, title(current), "OK", "Open again", "▲▼", "Other channels");
        pendingAction = () -> handOff(player);
    }

    // --- Built-in player -------------------------------------------------------------------------

    /** Starts the built-in player for stream: ExoPlayer first, MediaPlayer when Exo fails on format or decoder. */
    private void startBuiltin() {
        if (surface.getVisibility() != View.VISIBLE) {
            surface.setVisibility(View.VISIBLE);
        }
        if (!surfaceReady) {
            waitingForSurface = true;
            return;
        }
        waitingForSurface = false;
        streamUsed = true;
        hls = IptvPlayer.isHls(stream) || useWrapper || forceHls;
        requestFocus();
        boolean mediaPlayerFirst = "mp".equals(IptvPlayer.rememberedEngine(this, current.key()));
        if (mediaPlayerFirst && !triedMp) {
            triedMp = true;
            startMediaPlayer();
        } else if (!triedExo) {
            triedExo = true;
            startExo();
        } else if (!triedMp) {
            triedMp = true;
            startMediaPlayer();
        } else {
            startExo();
        }
    }

    private void startExo() {
        prepared = false;
        firstFrameDeadline = 0;
        String mimeHint = forceDash ? MimeTypes.APPLICATION_MPD
                : hls ? MimeTypes.APPLICATION_M3U8 : null;
        ExoEngine exo;
        try {
            exo = new ExoEngine(this, surface, stream, catchupProgramme != null, mimeHint, this);
        } catch (RuntimeException e) {
            builtinFailed(new Engine.Failure("Couldn't play " + title(current),
                    "TV Home's player couldn't start.", true, false));
            return;
        }
        engine = exo;
        exo.setVolume(volume);
        exo.setQuality(quality);
        if (current != null && current.key().equals(audioChannel)) {
            exo.setPreferredAudio(audioLanguage);
        }
        exo.start();
        if (engine != exo) {
            return; // setup failed synchronously and was handled
        }
        boolean slow = hls || IptvPlayer.isDash(stream) || IptvPlayer.isDrm(stream);
        handler.postDelayed(prepareTimeout, slow ? EXO_PREPARE_MS : TS_PREPARE_MS);
        showStatus(played ? "Reconnecting" : "Connecting");
    }

    private void startMediaPlayer() {
        prepared = false;
        firstFrameDeadline = 0;
        MpEngine mp = new MpEngine();
        engine = mp;
        mp.start();
    }

    @Override
    public void onEnginePrepared(Engine e) {
        if (e != engine) {
            return;
        }
        prepared = true;
        handler.removeCallbacks(prepareTimeout);
        if (resumeAt > 0) {
            e.seekTo(resumeAt);
            resumeAt = 0;
        }
        if (played) {
            if (banner.getVisibility() == View.VISIBLE) {
                updateBannerBadge(current);
            }
            return;
        }
        if (radio) {
            started();
        } else {
            handler.removeCallbacks(firstFrameTimeout); // READY again after buffering keeps the first deadline
            if (firstFrameDeadline == 0) {
                firstFrameDeadline = SystemClock.uptimeMillis()
                        + (IptvPlayer.isDrm(stream) ? FIRST_FRAME_DRM_MS : FIRST_FRAME_MS);
            }
            handler.postAtTime(firstFrameTimeout, firstFrameDeadline);
        }
    }

    @Override
    public void onEngineFirstFrame(Engine e) {
        if (e != engine) {
            return;
        }
        shutter.setVisibility(View.GONE);
        started();
    }

    @Override
    public void onEngineBuffering(Engine e, boolean buffering) {
        if (e != engine) {
            return;
        }
        if (buffering) {
            if (prepared) {
                showStatus("Buffering");
                handler.removeCallbacks(stallTimeout);
                handler.postDelayed(stallTimeout, hls || IptvPlayer.isDash(stream) ? HLS_STALL_MS : TS_STALL_MS);
            }
        } else {
            handler.removeCallbacks(stallTimeout);
            if (played) {
                hideStatus();
            }
        }
    }

    @Override
    public void onEngineError(Engine e, Engine.Failure f) {
        if (e != engine) {
            return;
        }
        if (!played) {
            if (e instanceof ExoEngine && f.fallback && !triedMp) {
                triedMp = true;
                releasePlayer();
                startMediaPlayer();
                return;
            }
            if (e instanceof MpEngine && f.fallback && !triedExo) {
                triedExo = true;
                releasePlayer();
                startExo();
                return;
            }
            releasePlayer();
            giveUp(f);
            return;
        }
        reconnect();
    }

    @Override
    public void onEngineEnded(Engine e) {
        if (e != engine) {
            return;
        }
        if (e.isLive() && !isCatchup()) {
            reconnect();
            return;
        }
        releasePlayer();
        hideCatchupBar();
        if (isCatchup() && catchupProgramme != null) {
            String programme = catchupProgramme.title.isEmpty() ? title(current) : catchupProgramme.title;
            showCard("Finished", programme, "OK", "Play again", "▲▼", "Other channels");
            pendingAction = () -> {
                Programme replay = catchupProgramme;
                if (replay != null) {
                    beginPlayback(current, true, false, replay);
                }
            };
        } else {
            showCard("Finished", title(current), "OK", "Play again", "▲▼", "Other channels");
            pendingAction = () -> tune(current, true);
        }
    }

    @Override
    public void onEngineVideoSize(Engine e, int width, int height) {
        if (e != engine) {
            return;
        }
        videoWidth = width;
        videoHeight = height;
        applyAspect();
        if (width > 0 && height > 0) {
            showRadio(false);
        }
        if (overlay == OPTIONS) {
            panelSubtitle.setText(playingInfo());
        }
    }

    @Override
    public void onEngineTracks(Engine e) {
        if (e != engine) {
            return;
        }
        if (overlay == OPTIONS) {
            refreshOptions();
        }
    }

    @Override
    public void onEngineSubtitle(Engine e, String text) {
        if (e != engine) {
            return;
        }
        subtitleView.setText(text == null ? "" : text);
    }

    /** The first frame (or, for radio, the start): playback is on. */
    private void started() {
        handler.removeCallbacks(firstFrameTimeout);
        hideStatus();
        hideCard();
        if (banner.getVisibility() == View.VISIBLE) {
            armBanner();
        }
        long now = SystemClock.elapsedRealtime();
        if (now - playingSince > STABLE_MS) {
            reconnects = 0;
        }
        playingSince = now;
        if (!played) {
            played = true;
            IptvPlayer.remember(this, current.key(), IptvPlayer.BUILTIN);
            IptvPlayer.rememberEngine(this, current.key(),
                    engine instanceof MpEngine ? "mp" : "exo");
            noteWatched();
        }
        pausedLiveCard = false;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (isSeekable()) {
            showCatchupBar(true);
        }
        if (current != null && banner.getVisibility() == View.VISIBLE) {
            updateBannerBadge(current);
        }
    }

    /** The stream's headers, always with a User-Agent: MediaPlayer's own Dalvik one is often refused. */
    private static Map<String, String> playHeaders(IptvStream stream) {
        Map<String, String> headers = new LinkedHashMap<>(stream.headers);
        if (IptvPlayer.header(headers, "User-Agent") == null) {
            headers.put("User-Agent", UserAgents.forTemplate(UserAgents.DEFAULT, null));
        }
        return headers;
    }

    private void noFirstFrame() {
        Engine e = engine;
        if (e == null) {
            return;
        }
        boolean playing = e.isPlaying() && e.position() > 0;
        Log.w(TAG, "no first frame: drm=" + IptvPlayer.isDrm(stream) + " playing=" + playing + " video="
                + videoWidth + "x" + videoHeight + " position=" + e.position());
        if (playing && videoWidth == 0) {
            // Sound but no picture: HEVC in TS, or a radio stream not marked as one.
            builtinFailed(new Engine.Failure("Couldn't play " + title(current),
                    "No picture: the video is probably HEVC.", true, false));
        } else {
            builtinFailed(new Engine.Failure("Couldn't play " + title(current),
                    "No picture in time.", false, false));
        }
    }

    /** The built-in engine failed: a channel that has played reconnects, one that never started gives up. */
    private void builtinFailed(Engine.Failure f) {
        if (played) {
            reconnect();
            return;
        }
        releasePlayer();
        giveUp(f);
    }

    /**
     * The built-in player can't play current. Once per tune the stream is fetched to see why (an
     * HTTP error, a web page, a playlist at a URL without "m3u8", fMP4 or DASH); then the next
     * player in the chain gets it. Stalker links are never fetched twice.
     */
    private void giveUp(Engine.Failure f) {
        failure = f;
        if (!probed && !f.skipProbe && ExternalPlayers.isHttp(stream.url) && !isStalker()) {
            probed = true;
            showStatus("Checking the stream");
            probe();
            return;
        }
        next(f.certain);
    }

    private void probe() {
        int gen = generation;
        IptvStream checked = stream;
        background(() -> {
            LoopbackServer.Fetched fetched = null;
            String text = "";
            String error = null;
            try {
                Map<String, String> headers = playHeaders(checked);
                fetched = LoopbackServer.fetch(checked.url, headers, PROBE_BYTES);
                text = fetched.text();
                // A master playlist says nothing about segments: look at its first variant too.
                String variant = fetched.code == 200 ? firstVariant(text) : null;
                if (variant != null) {
                    text += "\n" + LoopbackServer.fetch(new URL(fetched.url, variant).toString(),
                            headers, PROBE_BYTES).text();
                }
            } catch (IOException | RuntimeException e) {
                error = e.getMessage();
            }
            LoopbackServer.Fetched result = fetched;
            String body = text;
            String message = error;
            handler.post(() -> {
                if (gen == generation) {
                    onProbe(result, body, message);
                }
            });
        });
    }

    private void onProbe(LoopbackServer.Fetched fetched, String body, String error) {
        if (fetched == null) {
            fail("Couldn't reach the server", shown(error, "No answer."), true);
            return;
        }
        if (fetched.code >= 400) {
            fail("Couldn't play: HTTP " + fetched.code, httpAdvice(fetched.code), true);
            return;
        }
        String lower = body.toLowerCase(Locale.ROOT);
        String start = lower.replace("﻿", "").trim();
        if (start.startsWith("#extm3u")) {
            if (lower.contains("keyformat=") && (lower.contains("widevine") || lower.contains("playready")
                    || lower.contains("streamingkeydelivery") || lower.contains("edef8ba9"))) {
                chain = Collections.singletonList(IptvPlayer.KODI);
                step = 0;
                IptvPlayer.remember(this, current.key(), IptvPlayer.KODI);
                failure = new Engine.Failure("This channel needs Kodi (DRM)",
                        "Its HLS stream is encrypted with DRM.", true, false, true);
                playStep();
                return;
            }
            if (lower.contains("#ext-x-map") && triedExo && triedMp) {
                failure = new Engine.Failure("Couldn't play " + title(current),
                        "Its HLS stream uses fMP4 segments, which Android's player can't read.", true, false, true);
                next(true);
                return;
            }
            if (!hls && !forceHls) {
                forceHls = true;
                useWrapper = true;
                triedExo = false;
                triedMp = false;
                startBuiltin();
                return;
            }
            next(failure.certain);
            return;
        }
        if (lower.contains("<mpd")) {
            if (!forceDash) {
                forceDash = true;
                triedExo = false;
                triedMp = false;
                useWrapper = false;
                startBuiltin();
                return;
            }
            chain = Arrays.asList(IptvPlayer.KODI, IptvPlayer.VLC);
            step = 0;
            IptvPlayer.remember(this, current.key(), IptvPlayer.KODI);
            playStep();
            return;
        }
        if (start.startsWith("<!doctype html") || start.startsWith("<html") || lower.contains("<body")) {
            fail("Couldn't play: the server sent a web page",
                    "The link may need a login, or another User-Agent in Settings.", true);
            return;
        }
        if (fetched.body.length == 0) {
            fail("Couldn't play: the server sent nothing", "The channel may be offline.", true);
            return;
        }
        next(failure.certain);
    }

    private static String firstVariant(String playlist) {
        boolean variant = false;
        for (String line : playlist.split("\r?\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("#EXT-X-STREAM-INF")) {
                variant = true;
            } else if (variant && !trimmed.isEmpty() && !trimmed.startsWith("#")) {
                return trimmed;
            }
        }
        return null;
    }

    /** The next player in the chain; certain failures (not a timeout) remember it for this channel. */
    private void next(boolean certain) {
        step++;
        if (certain && step < chain.size() && ExternalPlayers.installed(this, chain.get(step))) {
            IptvPlayer.remember(this, current.key(), chain.get(step));
        }
        playStep();
    }

    /** A live stream dropped or stalled: start it again, a few times, waiting 1, 2 then 4 s. */
    private void reconnect() {
        if (engine != null && played && isSeekable()) {
            resumeAt = engine.position(); // VOD and catch-up come back where they dropped, not at 0
        }
        releasePlayer();
        if (SystemClock.elapsedRealtime() - playingSince > STABLE_MS) {
            reconnects = 0;
        }
        if (reconnects >= MAX_RECONNECTS) {
            fail("Lost " + title(current), "The stream stopped and didn't come back.", true);
            return;
        }
        reconnects++;
        showStatus("Reconnecting (" + reconnects + " of " + MAX_RECONNECTS + ")");
        int gen = generation;
        handler.postDelayed(() -> {
            if (gen == generation) {
                resolveAndPlay();
            }
        }, 1000L << (reconnects - 1));
    }

    /** Ends the built-in engine, if any. MediaPlayer's release can block on a stuck connection. */
    private void releasePlayer() {
        handler.removeCallbacks(prepareTimeout);
        handler.removeCallbacks(firstFrameTimeout);
        handler.removeCallbacks(stallTimeout);
        waitingForSurface = false;
        prepared = false;
        Engine e = engine;
        engine = null;
        if (e != null) {
            if (e.releaseOnMainThread()) {
                e.release();
            } else {
                background(e::release);
            }
        }
        if (wrapperUrl != null) {
            LoopbackServer.revoke(wrapperUrl);
            wrapperUrl = null;
        }
        if (subtitleView != null) {
            subtitleView.setText("");
        }
    }

    /** MediaPlayer as the built-in fallback engine, with the old play/pause, tracks and timeouts. */
    private final class MpEngine implements Engine {
        private MediaPlayer mp;
        private boolean released;
        private boolean paused;
        /** Prepared: before that getDuration and getCurrentPosition post error -38 and fail the tune. */
        private boolean ready;

        @Override
        public void start() {
            Map<String, String> headers = playHeaders(stream);
            String url = stream.url;
            if (hls && !url.toLowerCase(Locale.ROOT).contains("m3u8")) {
                wrapperUrl = LoopbackServer.wrapHls(stream);
                if (wrapperUrl == null) {
                    onEngineError(this, new Engine.Failure("Couldn't play " + title(current),
                            "TV Home couldn't open its local playlist server.", true, false));
                    return;
                }
                url = wrapperUrl;
            }
            MediaPlayer mp = new MediaPlayer();
            this.mp = mp;
            prepared = false;
            mp.setAudioAttributes(ATTRIBUTES);
            mp.setVolume(volume, volume);
            mp.setOnPreparedListener(this::onPrepared);
            mp.setOnInfoListener(this::onInfo);
            mp.setOnErrorListener(this::onError);
            mp.setOnCompletionListener(this::onCompletion);
            mp.setOnVideoSizeChangedListener(this::onVideoSize);
            mp.setOnTimedTextListener((p, text) -> {
                if (p == this.mp) {
                    onEngineSubtitle(MpEngine.this, text == null ? "" : text.getText());
                }
            });
            try {
                mp.setDataSource(IptvPlayerActivity.this, Uri.parse(url), headers);
            } catch (IOException | RuntimeException e) {
                onEngineError(this, new Engine.Failure("Couldn't play " + title(current),
                        "The stream address is not valid.", true, false));
                return;
            }
            try {
                mp.setDisplay(surface.getHolder());
                renewingSurface = false;
            } catch (RuntimeException e) {
                if (renewingSurface) {
                    renewingSurface = false;
                    onEngineError(this, new Engine.Failure("Couldn't play " + title(current),
                            "Android's player couldn't use the screen.", true, false));
                    return;
                }
                // Still tied to a media server that died: hiding the view gives a new surface.
                renewingSurface = true;
                this.mp = null;
                background(mp::release);
                surface.setVisibility(View.GONE);
                waitingForSurface = true;
                pendingSurfaceRetry = true;
                if (engine == this) {
                    engine = null;
                }
                handler.postDelayed(() -> surface.setVisibility(View.VISIBLE), 300);
                return;
            }
            try {
                mp.prepareAsync();
            } catch (IllegalStateException e) {
                onEngineError(this, new Engine.Failure("Couldn't play " + title(current),
                        "Android's player wouldn't start.", true, false));
                return;
            }
            handler.postDelayed(prepareTimeout, hls ? HLS_PREPARE_MS : TS_PREPARE_MS);
            showStatus(played ? "Reconnecting" : "Connecting");
        }

        private void onPrepared(MediaPlayer mp) {
            if (mp != this.mp) {
                return;
            }
            paused = false;
            ready = true;
            // HLS lists only alternate renditions here, so a missing video track counts for TS and files.
            if (!hls && !radio && !hasTrack(mp, TrackInfo.MEDIA_TRACK_TYPE_VIDEO)
                    && hasTrack(mp, TrackInfo.MEDIA_TRACK_TYPE_AUDIO)) {
                onEngineError(this, new Engine.Failure("Couldn't play " + title(current),
                        "No picture: the video is probably HEVC.", true, true));
                return;
            }
            mp.start();
            onEnginePrepared(this);
        }

        private boolean onInfo(MediaPlayer mp, int what, int extra) {
            if (mp != this.mp) {
                return false;
            }
            if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                onEngineFirstFrame(this);
            } else if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) {
                onEngineBuffering(this, true);
            } else if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END) {
                onEngineBuffering(this, false);
            }
            return false;
        }

        private boolean onError(MediaPlayer mp, int what, int extra) {
            if (mp != this.mp) {
                return true;
            }
            if (what == MediaPlayer.MEDIA_ERROR_SERVER_DIED) {
                // The surface's buffer queue stays tied to the dead server; the next start makes a new one.
                surface.setVisibility(View.GONE);
                if (++serverDeaths >= 2) {
                    onEngineError(this, new Engine.Failure("Couldn't play " + title(current),
                            "This stream makes Android's media service crash.", true, false));
                    return true;
                }
            }
            if (played) {
                onEngineError(this, new Engine.Failure("Lost " + title(current),
                        "The stream stopped and didn't come back.", false, false));
                return true;
            }
            if (what == MediaPlayer.MEDIA_ERROR_SERVER_DIED) {
                onEngineError(this, new Engine.Failure("Couldn't play " + title(current),
                        "Android's media service restarted (error " + extra + ").", false, false));
            } else {
                boolean certain = extra == ERROR_MALFORMED || extra == ERROR_UNSUPPORTED;
                onEngineError(this, new Engine.Failure("Couldn't play " + title(current),
                        describe(extra) + " (error " + extra + ").", certain, certain));
            }
            return true;
        }

        private void onCompletion(MediaPlayer mp) {
            if (mp != this.mp) {
                return;
            }
            onEngineEnded(this);
        }

        private void onVideoSize(MediaPlayer mp, int width, int height) {
            if (mp != this.mp) {
                return;
            }
            onEngineVideoSize(this, width, height);
        }

        @Override
        public void release() {
            if (released) {
                return;
            }
            released = true;
            MediaPlayer mp = this.mp;
            this.mp = null;
            if (mp != null) {
                mp.release();
            }
        }

        @Override
        public boolean releaseOnMainThread() {
            return false;
        }

        @Override
        public void detachSurface() {
            if (mp != null) {
                try {
                    mp.setDisplay(null);
                } catch (RuntimeException e) {
                    // its media server is gone
                }
            }
        }

        @Override
        public void setVolume(float volume) {
            if (mp != null) {
                try {
                    mp.setVolume(volume, volume);
                } catch (RuntimeException e) {
                    // released
                }
            }
        }

        @Override
        public boolean isPlaying() {
            try {
                return mp != null && mp.isPlaying();
            } catch (RuntimeException e) {
                return false;
            }
        }

        @Override
        public boolean isPaused() {
            return paused;
        }

        @Override
        public void pause() {
            paused = true;
            if (mp != null) {
                try {
                    mp.pause();
                } catch (RuntimeException e) {
                    // not prepared after all
                }
            }
        }

        @Override
        public void play() {
            paused = false;
            if (mp != null) {
                try {
                    mp.start();
                } catch (RuntimeException e) {
                    // not prepared after all
                }
            }
        }

        @Override
        public long position() {
            try {
                return mp == null || !ready ? 0 : Math.max(0, mp.getCurrentPosition());
            } catch (RuntimeException e) {
                return 0;
            }
        }

        @Override
        public long duration() {
            try {
                long duration = mp == null || !ready ? -1 : mp.getDuration();
                return duration > 0 ? duration : -1;
            } catch (RuntimeException e) {
                return -1;
            }
        }

        @Override
        public boolean isLive() {
            return duration() <= 0;
        }

        @Override
        public void seekTo(long positionMs) {
            if (mp != null) {
                try {
                    mp.seekTo((int) Math.max(0, positionMs));
                } catch (RuntimeException e) {
                    // not seekable after all
                }
            }
        }

        @Override
        public void setSpeed(float speed) {
            // not used for MediaPlayer
        }

        @Override
        public List<Track> tracks(int type) {
            List<Track> out = new ArrayList<>();
            MediaPlayer mp = this.mp;
            if (mp == null) {
                return out;
            }
            int wanted = type == AUDIO ? TrackInfo.MEDIA_TRACK_TYPE_AUDIO : TrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT;
            int selected = -1;
            try {
                selected = mp.getSelectedTrack(wanted);
            } catch (RuntimeException e) {
                selected = -1;
            }
            try {
                TrackInfo[] infos = mp.getTrackInfo();
                for (int i = 0; i < infos.length; i++) {
                    if (infos[i] != null && infos[i].getTrackType() == wanted) {
                        String language = infos[i].getLanguage();
                        out.add(new Track(type, language == null ? "" : language, "", i == selected, i));
                    }
                }
            } catch (RuntimeException e) {
                out.clear();
            }
            return out;
        }

        @Override
        public void selectTrack(int type, Track track) {
            MediaPlayer mp = this.mp;
            if (mp == null) {
                return;
            }
            try {
                if (type == AUDIO) {
                    if (track != null) {
                        mp.selectTrack((Integer) track.tag);
                    }
                    return;
                }
                int selected = -1;
                try {
                    selected = mp.getSelectedTrack(TrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT);
                } catch (RuntimeException e) {
                    selected = -1;
                }
                if (selected >= 0 && (track == null || selected != (Integer) track.tag)) {
                    mp.deselectTrack(selected);
                }
                if (track != null) {
                    mp.selectTrack((Integer) track.tag);
                } else {
                    subtitleView.setText("");
                }
            } catch (RuntimeException e) {
                // the stream changed under us
            }
        }
    }

    private void fail(String title, String detail, boolean retry) {
        releasePlayer();
        hideStatus();
        hideCatchupBar();
        pausedLiveCard = false;
        if (retry) {
            showCard(title, detail, "OK", "Try again", "▲▼", "Other channels");
            pendingAction = catchupProgramme != null
                    ? () -> beginPlayback(current, true, false, catchupProgramme)
                    : () -> tune(current, true);
        } else {
            showCard(title, detail, "▲▼", "Other channels", "Back", "Close");
            pendingAction = null;
        }
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    private void noteWatched() {
        if (!watched) {
            watched = true;
            IptvStore.noteWatched(this, current.key());
            TuneHistory.addIptv(this, current.key());
        }
    }

    private boolean isStalker() {
        return source != null && IptvSource.STALKER.equals(source.type);
    }

    private static boolean isRadio(IptvChannel channel) {
        if (channel.radio) {
            return true;
        }
        String text = (" " + channel.group + " " + channel.name + " ").toLowerCase(Locale.ROOT);
        return text.matches(".*[^a-z](radio|fm)[^a-z].*");
    }

    private static boolean hasTrack(MediaPlayer mp, int type) {
        try {
            for (TrackInfo track : mp.getTrackInfo()) {
                if (track.getTrackType() == type) {
                    return true;
                }
            }
        } catch (RuntimeException e) {
            // no track list: assume there is one
            return true;
        }
        return false;
    }

    private static String describe(int extra) {
        switch (extra) {
            case ERROR_IO:
                return "The stream didn't load";
            case ERROR_MALFORMED:
                return "Android's player can't read this stream's format";
            case ERROR_UNSUPPORTED:
                return "The stream uses something Android's player doesn't support";
            case ERROR_TIMED_OUT:
                return "The stream timed out";
            default:
                return "Android's player couldn't open the stream";
        }
    }

    private static String httpAdvice(int code) {
        if (code == 401 || code == 403) {
            return "Try another User-Agent in Settings.";
        }
        if (code == 404 || code == 410) {
            return "The channel may be offline, or the playlist needs a refresh.";
        }
        if (code == 429 || code == 458 || code == 509) {
            return "Too many connections: close other players on this account and try again.";
        }
        if (code >= 500) {
            return "The server has a problem. Try again later.";
        }
        return "The server refused the stream.";
    }

    private void requestFocus() {
        if (focus != null) {
            return;
        }
        focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(ATTRIBUTES)
                .setOnAudioFocusChangeListener(this::onFocusChange, handler)
                .build();
        audio.requestAudioFocus(focus);
    }

    /** The assistant speaking ducks the channel, listening mutes it; another app taking over stops it. */
    private void onFocusChange(int change) {
        if (change == AudioManager.AUDIOFOCUS_LOSS) {
            abandonFocus();
            generation++;
            releasePlayer();
            showCard("Stopped for another app", title(current), "OK", "Play again", "▲▼", "Other channels");
            pendingAction = () -> tune(current, true);
            return;
        }
        volume = change == AudioManager.AUDIOFOCUS_GAIN ? 1f
                : change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ? 0.2f : 0f;
        if (engine != null) {
            engine.setVolume(volume);
        }
    }

    private void abandonFocus() {
        if (focus != null) {
            audio.abandonAudioFocusRequest(focus);
            focus = null;
        }
        volume = 1f;
    }

    private void background(Runnable task) {
        try {
            worker.execute(task);
        } catch (RejectedExecutionException e) {
            // destroyed: nothing left to do
        }
    }

    // --- Surface ---------------------------------------------------------------------------------

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
        if (waitingForSurface && stream != null) {
            if (pendingSurfaceRetry) {
                pendingSurfaceRetry = false;
                triedMp = true;
                startMediaPlayer();
            } else {
                startBuiltin();
            }
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        if (engine != null) {
            engine.detachSurface();
        }
    }

    /** Sizes the surface for the aspect mode: fit letterboxes, fill stretches, zoom crops. */
    private void applyAspect() {
        if (surface == null) {
            return;
        }
        int width = root.getWidth() > 0 ? root.getWidth() : getResources().getDisplayMetrics().widthPixels;
        int height = root.getHeight() > 0 ? root.getHeight() : getResources().getDisplayMetrics().heightPixels;
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER);
        if (videoWidth > 0 && videoHeight > 0 && aspect != FILL) {
            float scaleX = (float) width / videoWidth;
            float scaleY = (float) height / videoHeight;
            float scale = aspect == ZOOM ? Math.max(scaleX, scaleY) : Math.min(scaleX, scaleY);
            params.width = Math.round(videoWidth * scale);
            params.height = Math.round(videoHeight * scale);
        }
        surface.setLayoutParams(params);
    }

    // --- Keys ------------------------------------------------------------------------------------

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        boolean first = down && event.getRepeatCount() == 0;
        switch (code) {
            case KeyEvent.KEYCODE_BACK:
                // Held, BACK recalls the channel before. Both act on release: a channel opened
                // while BACK is down would get the rest of the press, and Airtel's player acts on its UP.
                if (first) {
                    backPressed = true;
                    backHeld = false;
                } else if (down && event.isLongPress()) {
                    backHeld = true;
                } else if (event.getAction() == KeyEvent.ACTION_UP) {
                    if (backPressed && !event.isCanceled()) {
                        if (backHeld && digits.length() == 0) {
                            recallPrevious();
                        } else {
                            back(); // a number being typed closes first, held or not
                        }
                    }
                    backPressed = false;
                }
                return true;
            case KeyEvent.KEYCODE_CHANNEL_UP:
            case KeyEvent.KEYCODE_CHANNEL_DOWN:
                if (down) {
                    closeOverlay();
                    zap(code == KeyEvent.KEYCODE_CHANNEL_UP ? 1 : -1);
                }
                return true;
            case KeyEvent.KEYCODE_LAST_CHANNEL:
                if (first) {
                    recallPrevious();
                }
                return true;
            case KeyEvent.KEYCODE_INFO:
                if (first) {
                    closeOverlay();
                    if (banner.getVisibility() == View.VISIBLE) {
                        fadeOut(banner);
                    } else {
                        showBanner(current);
                        if (isSeekable()) {
                            showCatchupBar(true);
                        }
                    }
                }
                return true;
            case KeyEvent.KEYCODE_MENU:
                if (first) {
                    if (overlay == OPTIONS) {
                        closeOverlay();
                    } else {
                        showOptions();
                    }
                }
                return true;
            case KeyEvent.KEYCODE_GUIDE:
                if (first) {
                    if (overlay == CHANNELS) {
                        closeOverlay();
                    } else {
                        showZapList();
                    }
                }
                return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_PLAY:
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_STOP:
                if (first) {
                    playPause(code);
                }
                return true;
            default:
                break;
        }
        int digit = digitOf(code);
        if (digit >= 0) {
            if (first && overlay == NONE) {
                typeDigit(digit);
            }
            return true;
        }
        // Only while it plays: a finished or failed catch-up's card keeps LEFT for groups, RIGHT for options.
        if (overlay == NONE && engine != null && isSeekable()
                && (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT)) {
            if (down) {
                long step = event.getRepeatCount() >= 3 ? CATCHUP_FAST_SKIP_MS : CATCHUP_SKIP_MS;
                seekCatchup(code == KeyEvent.KEYCODE_DPAD_RIGHT ? step : -step);
            }
            return true;
        }
        if (overlay != NONE) {
            return overlayKey(event) || super.dispatchKeyEvent(event);
        }
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (down) {
                    zap(code == KeyEvent.KEYCODE_DPAD_UP ? 1 : -1);
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                // On release, so the list it opens doesn't see this press's UP as a click.
                if (event.getAction() == KeyEvent.ACTION_UP) {
                    ok();
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                if (first) {
                    showGroups();
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (first) {
                    showOptions();
                }
                return true;
            default:
                return super.dispatchKeyEvent(event);
        }
    }

    /**
     * LEFT and RIGHT in a panel: back a level or close; the list keeps UP, DOWN and OK. The
     * channel and group lists wrap: UP on the first row goes to the last, DOWN on the last to
     * the first, on a fresh press (held, the list stops at the end).
     */
    private boolean overlayKey(KeyEvent event) {
        int code = event.getKeyCode();
        if ((overlay == CHANNELS || overlay == GROUPS)
                && (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN)) {
            boolean down = code == KeyEvent.KEYCODE_DPAD_DOWN;
            int last = list.getCount() - 1;
            if (event.getAction() != KeyEvent.ACTION_DOWN || event.getRepeatCount() > 0 || last < 1
                    || list.getSelectedItemPosition() != (down ? last : 0)) {
                return false;
            }
            list.setSelection(down ? 0 : last);
            return true;
        }
        if (code != KeyEvent.KEYCODE_DPAD_LEFT && code != KeyEvent.KEYCODE_DPAD_RIGHT) {
            return false;
        }
        if (event.getAction() != KeyEvent.ACTION_DOWN || event.getRepeatCount() > 0) {
            return true;
        }
        boolean left = code == KeyEvent.KEYCODE_DPAD_LEFT;
        if (overlay == GUIDE) {
            cycleGuideDay(left ? -1 : 1);
            return true;
        }
        if (overlay == CHANNELS && left) {
            showGroups();
        } else if (overlay == GROUPS && !left) {
            onListClick(list.getSelectedItemPosition());
        } else if (overlay != OPTIONS || left) {
            closeOverlay();
        }
        return true;
    }

    private void back() {
        if (digits.length() > 0) {
            clearNumber();
        } else if (overlay != NONE) {
            closeOverlay();
        } else if (pendingIndex >= 0) {
            handler.removeCallbacks(zapTune);
            pendingIndex = -1;
            showBanner(current);
        } else if (card.getVisibility() == View.VISIBLE && engine != null && played) {
            hideCard(); // a note over the picture ("VLC is not installed"), not a stopped channel
        } else {
            finish();
        }
    }

    /**
     * Long BACK and LAST_CHANNEL: the channel watched before this one (TuneHistory), tuned here,
     * or in Airtel's player when it was an Airtel channel. Doing it again goes back, as this
     * channel is then the one before.
     */
    private void recallPrevious() {
        closeOverlay();
        String id = TuneHistory.before(this, current != null ? current.key() : null);
        if (id == null) {
            Toast.makeText(this, "No earlier channel to go back to", Toast.LENGTH_SHORT).show();
            return;
        }
        TuneHistory.play(this, id);
    }

    private void ok() {
        if (digits.length() > 0) {
            endNumber();
        } else if (pendingIndex >= 0) {
            handler.removeCallbacks(zapTune);
            zapNow();
        } else if (pendingAction != null && card.getVisibility() == View.VISIBLE) {
            Runnable action = pendingAction;
            pendingAction = null;
            action.run();
        } else if (engine != null && isSeekable()) {
            toggleCatchupPause();
        } else {
            showZapList();
        }
    }

    /** Shows the next or previous channel at once; tunes it once the presses stop. */
    private void zap(int delta) {
        if (zap.isEmpty()) {
            return;
        }
        int at = pendingIndex >= 0 ? pendingIndex : indexOf(zap, current);
        int next = at < 0 ? (delta > 0 ? 0 : zap.size() - 1) : Math.floorMod(at + delta, zap.size());
        pendingIndex = next;
        hideCard();
        showBanner(zap.get(next));
        handler.removeCallbacks(zapTune);
        handler.postDelayed(zapTune, ZAP_DELAY_MS);
    }

    private void zapNow() {
        int at = pendingIndex;
        pendingIndex = -1;
        if (at >= 0 && at < zap.size()) {
            IptvChannel next = zap.get(at);
            if (current != null && next.key().equals(current.key()) && (engine != null || handedOff != null)) {
                showBanner(current);
                return;
            }
            tune(next, false);
        }
    }

    private void playPause(int code) {
        Engine e = engine;
        boolean playing = e != null && prepared && e.isPlaying();
        boolean play = code == KeyEvent.KEYCODE_MEDIA_PLAY || (code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE && !playing);
        if (e != null && isSeekable()) {
            if (prepared) {
                if (play) {
                    e.play();
                } else {
                    e.pause();
                }
                showCatchupBar(true);
                if (banner.getVisibility() == View.VISIBLE) {
                    updateBannerBadge(current);
                }
            }
            return;
        }
        if (!play && e != null) {
            // Live: pausing would make the server drop the connection, so stop and start again.
            // A guide alone isn't enough: restarting needs the channel's catch-up.
            Programme now = catchupDays > 0 ? currentProgramme() : null;
            generation++;
            releasePlayer();
            hideCatchupBar();
            if (now != null) {
                pausedLiveCard = true;
                showCard("Paused", now.title.isEmpty() ? title(current) : now.title,
                        "OK", "Restart this programme", "▲▼", "Other channels", "MENU", "Go live");
                pendingAction = () -> beginPlayback(current, true, false, now);
            } else {
                showCard("Stopped", title(current), "OK", "Play", "▲▼", "Other channels");
                pendingAction = () -> tune(current, true);
            }
            return;
        }
        if (play && e == null && pausedLiveCard && current != null) {
            pausedLiveCard = false;
            tune(current, true);
            return;
        }
        if (play && e == null && pendingAction != null) {
            ok();
        }
    }

    private void typeDigit(int digit) {
        if (digits.length() == MAX_DIGITS) {
            digits.setLength(0);
        }
        digits.append(digit);
        handler.removeCallbacks(hideDigits);
        handler.removeCallbacks(endNumber);
        handler.removeCallbacks(autoTuneTick);
        if (Prefs.autoTuneNumbers(this)) {
            autoTuneAt = SystemClock.uptimeMillis() + Prefs.AUTO_TUNE_MS;
            autoTuneTick();
        } else {
            digitsHint.setVisibility(View.GONE);
            handler.postDelayed(endNumber, DIGIT_PAUSE_MS);
        }
        SpannableStringBuilder text = new SpannableStringBuilder("CH ");
        text.setSpan(new RelativeSizeSpan(0.4f), 0, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        text.setSpan(new ForegroundColorSpan(theme.accentText), 0, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        text.append(digits);
        if (digits.length() < MAX_DIGITS) {
            text.append("_", new ForegroundColorSpan(Theme.blend(theme.textSecondary, theme.panel, 0.5f)),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        digitsView.setText(text);
        digitsBox.setVisibility(View.VISIBLE);
    }

    /** Auto-tune: counts the seconds down under the number, then tunes it. */
    private void autoTuneTick() {
        long left = autoTuneAt - SystemClock.uptimeMillis();
        if (left <= 0) {
            endNumber();
            return;
        }
        long seconds = (left + 999) / 1000;
        digitsHint.setText("Tuning in " + seconds + " s  ·  Back cancels");
        digitsHint.setVisibility(View.VISIBLE);
        handler.postDelayed(autoTuneTick, left - (seconds - 1) * 1000);
    }

    /** Drops a number being typed, and its countdown. */
    private void clearNumber() {
        handler.removeCallbacks(endNumber);
        handler.removeCallbacks(autoTuneTick);
        digits.setLength(0);
        digitsBox.setVisibility(View.GONE);
    }

    private void endNumber() {
        handler.removeCallbacks(endNumber);
        handler.removeCallbacks(autoTuneTick);
        digitsHint.setVisibility(View.GONE);
        String number = digits.toString();
        digits.setLength(0);
        if (number.isEmpty()) {
            return;
        }
        IptvChannel found = byNumber(zap, number);
        if (found == null && current != null) {
            List<IptvChannel> all = IptvStore.channels(this, current.sourceId);
            found = byNumber(all, number);
            if (found != null) {
                zap = all;
            }
        }
        if (found == null) {
            SpannableStringBuilder text = new SpannableStringBuilder("No channel ");
            text.setSpan(new RelativeSizeSpan(0.4f), 0, 10, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            text.setSpan(new ForegroundColorSpan(theme.textSecondary), 0, 10, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            text.append(number);
            digitsView.setText(text);
            handler.postDelayed(hideDigits, 1500);
            return;
        }
        digitsBox.setVisibility(View.GONE);
        tune(found, true);
    }

    private static IptvChannel byNumber(List<IptvChannel> channels, String number) {
        String wanted = number.replaceFirst("^0+(?=.)", "");
        for (IptvChannel channel : channels) {
            if (channel.number.replaceFirst("^0+(?=.)", "").equals(wanted)) {
                return channel;
            }
        }
        return null;
    }

    private static int digitOf(int keyCode) {
        if (keyCode >= KeyEvent.KEYCODE_0 && keyCode <= KeyEvent.KEYCODE_9) {
            return keyCode - KeyEvent.KEYCODE_0;
        }
        if (keyCode >= KeyEvent.KEYCODE_NUMPAD_0 && keyCode <= KeyEvent.KEYCODE_NUMPAD_9) {
            return keyCode - KeyEvent.KEYCODE_NUMPAD_0;
        }
        return -1;
    }

    // --- Catch-up and guide ---------------------------------------------------------------------

    private boolean isCatchup() {
        return catchupProgramme != null;
    }

    /** A VOD stream: not catch-up, with a known duration and not live. */
    private boolean isVod() {
        Engine e = engine;
        return !isCatchup() && e != null && !e.isLive() && e.duration() > 0;
    }

    /** Catch-up programmes and VOD can pause, seek and skip. */
    private boolean isSeekable() {
        return isCatchup() || isVod();
    }

    private void onPrepareTimeout() {
        if (engine != null) {
            builtinFailed(new Engine.Failure("Couldn't play " + title(current),
                    "The stream didn't start in time.", false, false));
        }
    }

    /** Local midnight of the day daysAgo before today. */
    private static long dayStart(int daysAgo) {
        Calendar day = Calendar.getInstance();
        day.set(Calendar.HOUR_OF_DAY, 0);
        day.set(Calendar.MINUTE, 0);
        day.set(Calendar.SECOND, 0);
        day.set(Calendar.MILLISECOND, 0);
        day.add(Calendar.DAY_OF_YEAR, -daysAgo);
        return day.getTimeInMillis();
    }

    private static String dayLabel(int daysAgo) {
        if (daysAgo == 0) {
            return "Today";
        }
        if (daysAgo == 1) {
            return "Yesterday";
        }
        Calendar day = Calendar.getInstance();
        day.setTimeInMillis(dayStart(daysAgo));
        return String.format(Locale.ENGLISH, "%ta %<te", day); // "Sat 26"
    }

    /** "m:ss" or "h:mm:ss" for a playback position. */
    private static String clock(long millis) {
        long total = Math.max(0, millis) / 1000;
        long hours = total / 3600;
        long minutes = (total % 3600) / 60;
        long seconds = total % 60;
        if (hours > 0) {
            return String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds);
        }
        return String.format(Locale.ROOT, "%d:%02d", minutes, seconds);
    }

    private static String timeOfDay(long millis) {
        Calendar time = Calendar.getInstance();
        time.setTimeInMillis(millis);
        return String.format(Locale.ROOT, "%02d:%02d",
                time.get(Calendar.HOUR_OF_DAY), time.get(Calendar.MINUTE));
    }

    private static String cacheKey(IptvChannel channel, long dayStart) {
        return channel.key() + "|" + dayStart;
    }

    private List<Programme> cachedOrNull(IptvChannel channel, long dayStart) {
        return programmeCache.get(cacheKey(channel, dayStart));
    }

    private List<Programme> cachedProgrammes(IptvChannel channel, long dayStart) {
        List<Programme> cached = cachedOrNull(channel, dayStart);
        return cached == null ? Collections.emptyList() : cached;
    }

    private void cacheProgrammes(IptvChannel channel, long dayStart, List<Programme> programmes) {
        programmeCache.put(cacheKey(channel, dayStart),
                Collections.unmodifiableList(new ArrayList<>(programmes)));
    }

    /** Loads today's guide for channel in the background; updates the banner, pause and guide when it lands. */
    private void fetchTodayProgrammes(IptvChannel channel, int gen, long today) {
        List<Programme> cached = cachedOrNull(channel, today);
        if (cached != null) {
            todayProgrammes = cached;
            catchupCapable = !cached.isEmpty() || catchupDays > 0;
            refreshBannerFor(channel);
            fetchFollowing(channel, gen, cached);
            return;
        }
        Context app = getApplicationContext();
        background(() -> {
            List<Programme> loaded = null;
            String error = null;
            try {
                loaded = IptvStore.programmes(app, channel, today);
            } catch (IOException | RuntimeException e) {
                error = e.getMessage();
            }
            List<Programme> result = loaded;
            String message = error;
            handler.post(() -> {
                if (gen != generation) {
                    return;
                }
                List<Programme> programmes = result == null
                        ? Collections.emptyList() : new ArrayList<>(result);
                if (result != null) {
                    cacheProgrammes(channel, today, programmes);
                }
                todayProgrammes = programmes;
                catchupCapable = !programmes.isEmpty() || catchupDays > 0;
                refreshBannerFor(channel);
                fetchFollowing(channel, gen, programmes);
                if (overlay == GUIDE && guideDay == 0 && guideLoading) {
                    guideProgrammes = programmes;
                    guideLoading = false;
                    guideError = result == null
                            ? shown(message, "Couldn't load the guide.") : null;
                    updateGuidePanel();
                }
            });
        });
    }

    /**
     * Within a few hours of today's last programme ending, the one after it is in tomorrow's guide:
     * looks it up so the banner still says what is next.
     */
    private void fetchFollowing(IptvChannel channel, int gen, List<Programme> today) {
        following = null;
        if (today.isEmpty()) {
            return;
        }
        long lastEnd = today.get(today.size() - 1).end;
        if (lastEnd - System.currentTimeMillis() > FOLLOWING_MS) {
            return;
        }
        long tomorrow = dayStart(-1);
        List<Programme> cached = cachedOrNull(channel, tomorrow);
        if (cached != null) {
            following = firstFrom(cached, lastEnd);
            refreshBannerFor(channel);
            return;
        }
        Context app = getApplicationContext();
        background(() -> {
            List<Programme> loaded;
            try {
                loaded = IptvStore.programmes(app, channel, tomorrow);
            } catch (IOException | RuntimeException e) {
                return; // no guide for tomorrow: the banner just has no Next line
            }
            handler.post(() -> {
                if (gen != generation) {
                    return;
                }
                cacheProgrammes(channel, tomorrow, loaded);
                following = firstFrom(loaded, lastEnd);
                refreshBannerFor(channel);
            });
        });
    }

    /** The first programme starting at or after from (a minute's slack), or null. */
    private static Programme firstFrom(List<Programme> programmes, long from) {
        for (Programme p : programmes) {
            if (p.start >= from - 60_000) {
                return p;
            }
        }
        return null;
    }

    private void refreshBannerFor(IptvChannel channel) {
        if (channel == null || current == null || !channel.key().equals(current.key())) {
            return;
        }
        if (banner.getVisibility() == View.VISIBLE) {
            updateBannerBadge(channel);
            updateBannerDetails(channel);
        }
    }

    private Programme currentProgramme() {
        long now = System.currentTimeMillis();
        for (Programme p : todayProgrammes) {
            if (p.live(now)) {
                return p;
            }
        }
        return null;
    }

    private Programme nextProgramme() {
        long now = System.currentTimeMillis();
        for (Programme p : todayProgrammes) {
            if (p.start > now) {
                return p;
            }
        }
        return following != null && following.start > now ? following : null;
    }

    private void showCatchupBar(boolean show) {
        if (catchupBar == null) {
            return;
        }
        handler.removeCallbacks(catchupTick);
        if (!show || !isSeekable() || overlay != NONE) {
            catchupBar.setVisibility(View.GONE);
            return;
        }
        String name = isCatchup() && catchupProgramme != null && !catchupProgramme.title.isEmpty()
                ? catchupProgramme.title : title(current);
        catchupTitle.setText(name);
        catchupBar.animate().cancel();
        catchupBar.setAlpha(1f);
        catchupBar.setVisibility(View.VISIBLE);
        catchupBarUntil = SystemClock.uptimeMillis() + BANNER_MS;
        updateCatchupBar();
        handler.postDelayed(catchupTick, 500);
    }

    private void hideCatchupBar() {
        handler.removeCallbacks(catchupTick);
        if (catchupBar != null) {
            catchupBar.setVisibility(View.GONE);
        }
    }

    private void updateCatchupBar() {
        if (catchupBar == null || !isSeekable() || catchupBar.getVisibility() != View.VISIBLE) {
            return;
        }
        long total = catchupDuration();
        long at = Math.max(0, catchupPosition());
        if (total > 0) {
            at = Math.min(at, total);
        }
        boolean paused = engine != null && prepared && engine.isPaused();
        String kind = isCatchup() && catchupProgramme != null
                ? "Catch-up  ·  " + timeOfDay(catchupProgramme.start) + " - " + timeOfDay(catchupProgramme.end)
                : isCatchup() ? "Catch-up" : "VOD";
        catchupKicker.setText(paused ? "Paused  ·  " + kind : kind);
        catchupTime.setText(clock(at) + " / " + clock(total));
        int progress = total > 0 ? (int) Math.min(1000, at * 1000 / total) : 0;
        catchupProgress.setProgress(progress);
    }

    private long catchupDuration() {
        if (engine != null) {
            long duration = engine.duration();
            if (duration > 0) {
                return duration;
            }
        }
        if (catchupProgramme == null) {
            return 0;
        }
        return Math.max(0, catchupProgramme.end - catchupProgramme.start);
    }

    private long catchupPosition() {
        return engine == null ? 0 : Math.max(0, engine.position());
    }

    private void seekCatchup(long delta) {
        Engine e = engine;
        if (e == null || !prepared || !isSeekable()) {
            return;
        }
        long total = catchupDuration();
        long target = catchupPosition() + delta;
        target = Math.max(0, total > 0 ? Math.min(total, target) : target);
        e.seekTo(target);
        showCatchupBar(true);
    }

    private void toggleCatchupPause() {
        Engine e = engine;
        if (e == null || !prepared) {
            return;
        }
        if (e.isPaused()) {
            e.play();
        } else {
            e.pause();
        }
        showCatchupBar(true);
        if (banner.getVisibility() == View.VISIBLE) {
            updateBannerBadge(current);
        }
    }

    private void goLive() {
        if (current == null) {
            return;
        }
        pausedLiveCard = false;
        closeOverlay();
        hideCard();
        beginPlayback(current, true, false, null);
    }

    private void showGuide() {
        if (current == null) {
            return;
        }
        overlay = GUIDE;
        panelTitle.setText(title(current));
        openPanel(Gravity.START, 0);
        int day = 0; // opens on the day of the catch-up programme playing, if any
        while (catchupProgramme != null && day < catchupDays && catchupProgramme.start < dayStart(day)) {
            day++;
        }
        loadGuide(day);
    }

    /** Shows the guide for day (0 today, up to catchupDays back), loading it off the main thread. */
    private void loadGuide(int day) {
        if (current == null) {
            return;
        }
        guideDay = Math.max(0, Math.min(Math.max(0, catchupDays), day));
        renderGuideTabs();
        long start = dayStart(guideDay);
        List<Programme> cached = cachedOrNull(current, start);
        if (cached == null && guideDay == 0 && !todayProgrammes.isEmpty()) {
            cached = todayProgrammes;
        }
        if (cached != null) {
            guideProgrammes = cached;
            guideLoading = false;
            guideError = null;
            updateGuidePanel();
            return;
        }
        guideProgrammes = Collections.emptyList();
        guideLoading = true;
        guideError = null;
        updateGuidePanel();
        int gen = generation;
        int dayAt = guideDay;
        IptvChannel channel = current;
        Context app = getApplicationContext();
        background(() -> {
            List<Programme> loaded = null;
            String error = null;
            try {
                loaded = IptvStore.programmes(app, channel, start);
            } catch (IOException | RuntimeException e) {
                error = e.getMessage();
            }
            List<Programme> result = loaded;
            String message = error;
            handler.post(() -> {
                if (gen != generation) {
                    return;
                }
                if (result != null) {
                    cacheProgrammes(channel, start, result);
                }
                if (overlay == GUIDE && guideDay == dayAt) {
                    guideProgrammes = result == null ? Collections.emptyList() : result;
                    guideLoading = false;
                    guideError = result == null
                            ? shown(message, "Couldn't load the guide.") : null;
                    updateGuidePanel();
                }
                if (dayAt == 0) {
                    todayProgrammes = result == null ? Collections.emptyList() : result;
                    catchupCapable = !todayProgrammes.isEmpty() || catchupDays > 0;
                    refreshBannerFor(channel);
                }
            });
        });
    }

    private void updateGuidePanel() {
        if (overlay != GUIDE) {
            return;
        }
        panelSubtitle.setText(guideSubtitle());
        rows.notifyDataSetChanged();
        // Opens on the catch-up programme playing, else today's programme on now, else the day's start.
        int at = 0;
        long now = System.currentTimeMillis();
        for (int i = 0; i < guideProgrammes.size(); i++) {
            Programme p = guideProgrammes.get(i);
            if (isPlayingCatchup(p)) {
                at = i;
                break;
            }
            if (guideDay == 0 && !isCatchup() && p.live(now)) {
                at = i;
            }
        }
        list.setSelectionFromTop(at, px(120));
    }

    private boolean isPlayingCatchup(Programme p) {
        return catchupProgramme != null && p.start == catchupProgramme.start && p.end == catchupProgramme.end;
    }

    private String guideSubtitle() {
        StringBuilder out = new StringBuilder(dayLabel(guideDay));
        if (guideLoading) {
            out.append("  ·  Loading…");
        } else if (guideError != null) {
            out.append("  ·  ").append(guideError);
        } else if (!guideProgrammes.isEmpty()) { // empty, the row below says so
            int count = guideProgrammes.size();
            out.append("  ·  ").append(count).append(count == 1 ? " programme" : " programmes");
        }
        return out.toString();
    }

    private void renderGuideTabs() {
        if (guideTabs == null) {
            return;
        }
        guideTabs.removeAllViews();
        int days = Math.max(0, catchupDays);
        for (int day = 0; day <= days; day++) {
            boolean chosen = day == guideDay;
            TextView tab = text(dayLabel(day), 15, chosen ? theme.onAccent : theme.textSecondary,
                    chosen ? MEDIUM : Typeface.DEFAULT);
            tab.setPadding(px(12), px(6), px(12), px(6));
            tab.setBackground(rounded(chosen ? theme.accent : theme.mutedFill, Math.min(theme.cornerRadiusDp, 10)));
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(WRAP, WRAP);
            if (day > 0) {
                params.leftMargin = px(8);
            }
            guideTabs.addView(tab, params);
        }
        // The tabs don't take focus, so keep the chosen day in view on long catch-up windows.
        View chosen = guideTabs.getChildAt(guideDay);
        guideScroll.post(() -> guideScroll.scrollTo(
                Math.max(0, chosen.getRight() + px(16) - guideScroll.getWidth()), 0));
    }

    private void cycleGuideDay(int delta) {
        int next = Math.max(0, Math.min(Math.max(0, catchupDays), guideDay + delta));
        if (next != guideDay) {
            loadGuide(next);
        }
    }

    // --- Panels ----------------------------------------------------------------------------------

    private void showZapList() {
        String group = null;
        for (IptvChannel channel : zap) {
            if (group == null) {
                group = channel.group;
            } else if (!group.equals(channel.group)) {
                group = "";
                break;
            }
        }
        showChannels(zap, TextUtils.isEmpty(group) ? "Channels" : group);
    }

    private void showChannels(List<IptvChannel> channels, String title) {
        overlay = CHANNELS;
        listChannels = channels;
        panelTitle.setText(title);
        panelSubtitle.setText(channels.size() + (channels.size() == 1 ? " channel" : " channels"));
        rows.notifyDataSetChanged();
        openPanel(Gravity.START, Math.max(0, indexOf(channels, current)));
    }

    private void showGroups() {
        if (current == null) {
            return;
        }
        List<String> names = new ArrayList<>();
        names.add("All channels");
        names.addAll(IptvStore.groups(this, current.sourceId));
        overlay = GROUPS;
        groupNames = names;
        panelTitle.setText(source != null ? source.label() : "Groups");
        panelSubtitle.setText((names.size() - 1) + (names.size() == 2 ? " group" : " groups"));
        rows.notifyDataSetChanged();
        int at = current.group.isEmpty() ? 0 : names.indexOf(current.group);
        openPanel(Gravity.START, Math.max(0, at));
    }

    private void showOptions() {
        if (current == null) {
            return;
        }
        overlay = OPTIONS;
        options = buildOptions();
        panelTitle.setText(title(current));
        panelSubtitle.setText(playingInfo());
        rows.notifyDataSetChanged();
        openPanel(Gravity.END, 0);
    }

    private void refreshOptions() {
        if (overlay != OPTIONS) {
            return;
        }
        int at = list.getSelectedItemPosition();
        View selected = list.getSelectedView();
        int top = selected == null ? 0 : selected.getTop(); // stay put: setSelection would scroll the row to the top
        options = buildOptions();
        panelSubtitle.setText(playingInfo());
        rows.notifyDataSetChanged();
        list.setSelectionFromTop(Math.max(0, Math.min(at, options.size() - 1)), top);
    }

    private void openPanel(int side, int selection) {
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) panel.getLayoutParams();
        params.gravity = side | Gravity.TOP;
        params.width = px(overlay == GUIDE ? 500 : 440); // programme titles need the room more than channel names
        panel.setLayoutParams(params);
        // The screen-edge side keeps the focus ring 32 dp in and the text at the 48 dp safe margin.
        boolean left = side == Gravity.START;
        panel.setPadding(px(left ? 32 : 16), px(32), px(left ? 16 : 32), px(24));
        handler.removeCallbacks(hideBanner);
        banner.setVisibility(View.GONE);
        handler.removeCallbacks(catchupTick);
        catchupBar.setVisibility(View.GONE);
        if (card.getVisibility() == View.VISIBLE) {
            card.setVisibility(View.INVISIBLE); // back when the panel closes, not showing through it
        }
        guideTabs.setVisibility(overlay == GUIDE ? View.VISIBLE : View.GONE);
        if (overlay == CHANNELS) {
            fillHints(panelHints, "OK", "Watch", "◀", "Groups", "Back", "Close");
        } else if (overlay == GROUPS) {
            fillHints(panelHints, "OK", "Open", "Back", "Close");
        } else if (overlay == GUIDE) {
            fillHints(panelHints, "OK", "Watch", "◀ ▶", "Day", "Back", "Close");
        } else {
            fillHints(panelHints, "OK", "Change", "Back", "Close");
        }
        panel.setVisibility(View.VISIBLE);
        list.setAdapter(rows);
        list.requestFocus();
        list.setSelectionFromTop(selection, px(160));
    }

    private void closeOverlay() {
        if (overlay == NONE) {
            return;
        }
        overlay = NONE;
        guideTabs.setVisibility(View.GONE);
        panel.setVisibility(View.GONE);
        list.setAdapter(null);
        root.requestFocus();
        if (card.getVisibility() == View.INVISIBLE) {
            card.setVisibility(View.VISIBLE);
        }
        if (isSeekable()) {
            showCatchupBar(true);
        }
    }

    private void onListClick(int position) {
        if (position < 0) {
            return;
        }
        if (overlay == CHANNELS && position < listChannels.size()) {
            IptvChannel picked = listChannels.get(position);
            zap = listChannels;
            closeOverlay();
            if (picked.key().equals(current.key()) && engine != null) {
                showBanner(current);
            } else {
                tune(picked, true);
            }
        } else if (overlay == GROUPS && position < groupNames.size()) {
            String group = groupNames.get(position);
            showChannels(position == 0 ? IptvStore.channels(this, current.sourceId)
                    : IptvStore.inGroup(this, current.sourceId, group), group);
        } else if (overlay == OPTIONS && position < options.size()) {
            options.get(position).action.run();
        } else if (overlay == GUIDE && current != null) {
            if (guideProgrammes.isEmpty()) {
                if (!guideLoading && guideError != null) {
                    loadGuide(guideDay);
                }
                return;
            }
            if (position >= guideProgrammes.size()) {
                return;
            }
            Programme p = guideProgrammes.get(position);
            long now = System.currentTimeMillis();
            if (isPlayingCatchup(p)) {
                closeOverlay(); // already on it: OK doesn't start it over
            } else if (p.live(now) && guideDay == 0) {
                closeOverlay();
                if (isCatchup()) {
                    goLive();
                } else {
                    showBanner(current);
                }
            } else if (p.end <= now && p.catchup) {
                closeOverlay();
                beginPlayback(current, true, false, p);
            }
        }
    }

    /** One row of the options panel. */
    private static final class Option {
        final String label;
        final String value;
        final Runnable action;
        /** The value is a note ("Not installed"), not a setting: secondary text, not accent. */
        final boolean muted;

        Option(String label, String value, Runnable action) {
            this(label, value, action, false);
        }

        Option(String label, String value, Runnable action, boolean muted) {
            this.label = label;
            this.value = value;
            this.action = action;
            this.muted = muted;
        }
    }

    private List<Option> buildOptions() {
        List<Option> list = new ArrayList<>();
        if (current == null) {
            return list;
        }
        Engine e = prepared ? engine : null;
        List<Engine.Track> audioTracks = e == null ? Collections.emptyList() : e.tracks(Engine.AUDIO);
        final int selectedAudio = selectedTrackIndex(audioTracks);
        final int shownAudio = selectedAudio < 0 ? 0 : selectedAudio;
        if (audioTracks.size() > 1) {
            list.add(new Option("Audio", trackLabel(audioTracks.get(shownAudio), shownAudio) + "  ("
                    + (shownAudio + 1) + " of " + audioTracks.size() + ")", () -> {
                        if (engine != null) {
                            int next = selectedAudio < 0 ? 0 : (shownAudio + 1) % audioTracks.size();
                            engine.selectTrack(Engine.AUDIO, audioTracks.get(next));
                            audioLanguage = audioTracks.get(next).language;
                            audioChannel = current.key();
                        }
                        refreshOptions();
                    }));
        }
        List<Engine.Track> textTracks = e == null ? Collections.emptyList() : e.tracks(Engine.TEXT);
        final int selectedText = selectedTrackIndex(textTracks);
        if (!textTracks.isEmpty()) {
            list.add(new Option("Subtitles", selectedText < 0 ? "Off"
                    : trackLabel(textTracks.get(selectedText), selectedText), () -> {
                        if (engine != null) {
                            int next = selectedText < 0 ? 0
                                    : selectedText + 1 < textTracks.size() ? selectedText + 1 : -1;
                            engine.selectTrack(Engine.TEXT, next < 0 ? null : textTracks.get(next));
                        }
                        refreshOptions();
                    }));
        }
        if (engine != null && engine.supportsQuality()) {
            list.add(new Option("Video quality", QUALITIES[quality], () -> {
                quality = (quality + 1) % QUALITIES.length;
                prefs().edit().putInt(KEY_QUALITY, quality).apply();
                if (engine != null) {
                    engine.setQuality(quality);
                }
                refreshOptions();
            }));
        }
        list.add(new Option("Picture", ASPECTS[aspect], () -> {
            aspect = (aspect + 1) % ASPECTS.length;
            prefs().edit().putInt(KEY_ASPECT, aspect).apply();
            applyAspect();
            refreshOptions();
        }));
        if (current != null && (isCatchup() || pausedLiveCard)) {
            // First when the Paused card sent MENU here for it.
            list.add(pausedLiveCard ? 0 : list.size(), new Option("Go live", "Live TV", this::goLive));
        }
        if (engine != null && isSeekable()) {
            // OK pauses and LEFT skips here, so the channel list opens from this panel.
            list.add(new Option("Channel list", "", this::showZapList));
        }
        if (current != null && (catchupCapable || catchupDays > 0 || !todayProgrammes.isEmpty())) {
            list.add(new Option(catchupDays > 0 ? "Guide and catch-up" : "Guide", "", this::showGuide));
        }
        for (String player : new String[]{IptvPlayer.VLC, IptvPlayer.KODI}) {
            String name = ExternalPlayers.name(player);
            boolean installed = ExternalPlayers.installed(this, player);
            list.add(new Option("Open in " + name, installed ? "" : "Not installed", () -> {
                closeOverlay();
                if (installed) {
                    launchTune = false;
                    handOff(player);
                } else {
                    showCard(name + " is not installed", "Install " + name + " on this TV to play channels in it.",
                            "Back", "Close");
                }
            }, !installed));
        }
        String key = current.key();
        boolean favourite = IptvStore.isFavourite(this, key);
        list.add(new Option(favourite ? "Remove from favourites" : "Add to favourites", favourite ? "★" : "", () -> {
            IptvStore.toggleFavourite(this, key);
            refreshOptions();
        }));
        return list;
    }

    private static int selectedTrackIndex(List<Engine.Track> tracks) {
        for (int i = 0; i < tracks.size(); i++) {
            if (tracks.get(i).selected) {
                return i;
            }
        }
        return -1;
    }

    private static String trackLabel(Engine.Track track, int position) {
        String code = track.language;
        if (code == null || code.isEmpty() || code.equalsIgnoreCase("und")) {
            return track.label.isEmpty() ? "Track " + (position + 1) : track.label;
        }
        String name = new Locale(code).getDisplayLanguage(Locale.ENGLISH);
        if (name.isEmpty() || name.equalsIgnoreCase(code)) {
            name = code.toUpperCase(Locale.ROOT);
        }
        if (!track.label.isEmpty() && !track.label.equalsIgnoreCase(name)) {
            return name + " (" + track.label + ")";
        }
        return name;
    }

    /** "1280×720 · HLS" for the options panel. */
    private String playingInfo() {
        List<String> parts = new ArrayList<>();
        if (videoWidth > 0) {
            parts.add(videoWidth + "×" + videoHeight);
        } else if (radio) {
            parts.add("Radio");
        }
        if (stream != null) {
            parts.add(hls ? "HLS" : IptvPlayer.isDash(stream) ? "DASH" : IptvPlayer.scheme(stream.url).toUpperCase(Locale.ROOT));
        }
        if (source != null) {
            parts.add(source.label());
        }
        return TextUtils.join("  ·  ", parts);
    }

    /** Rows for the channel, group and options lists, whichever is open. */
    private final class Rows extends BaseAdapter {

        @Override
        public int getCount() {
            return overlay == CHANNELS ? listChannels.size() : overlay == GROUPS ? groupNames.size()
                    : overlay == OPTIONS ? options.size()
                    : overlay == GUIDE ? Math.max(1, guideProgrammes.size()) : 0;
        }

        @Override
        public Object getItem(int position) {
            return position;
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convert, ViewGroup parent) {
            LinearLayout row = (LinearLayout) convert;
            if (row == null) {
                row = new LinearLayout(IptvPlayerActivity.this);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(px(16), 0, px(16), 0);
                row.setLayoutParams(new ListView.LayoutParams(MATCH, px(54)));
                TextView number = text("", 18, theme.textSecondary, MEDIUM);
                number.setFontFeatureSettings("tnum");
                row.addView(number, new LinearLayout.LayoutParams(px(64), WRAP));
                TextView name = text("", 20, theme.text, Typeface.DEFAULT);
                name.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(name, new LinearLayout.LayoutParams(0, WRAP, 1));
                TextView value = text("", 16, theme.accentText, MEDIUM);
                LinearLayout.LayoutParams valueParams = new LinearLayout.LayoutParams(WRAP, WRAP);
                valueParams.leftMargin = px(12);
                row.addView(value, valueParams);
            }
            TextView number = (TextView) row.getChildAt(0);
            TextView name = (TextView) row.getChildAt(1);
            TextView value = (TextView) row.getChildAt(2);
            number.setTextColor(theme.textSecondary);
            name.setTextColor(theme.text);
            value.setTextColor(theme.accentText);
            number.setVisibility(overlay == CHANNELS || overlay == GUIDE ? View.VISIBLE : View.GONE);
            String numberText = "";
            String nameText;
            String valueText;
            if (overlay == CHANNELS) {
                IptvChannel channel = listChannels.get(position);
                numberText = channel.number;
                nameText = title(channel);
                boolean playing = current != null && channel.key().equals(current.key());
                valueText = (IptvStore.isFavourite(IptvPlayerActivity.this, channel.key()) ? "★" : "")
                        + (playing ? "  ▶" : "");
            } else if (overlay == GROUPS) {
                nameText = groupNames.get(position);
                valueText = current != null && nameText.equals(current.group) ? "▶" : "";
            } else if (overlay == GUIDE) {
                nameText = "";
                valueText = "";
                if (guideProgrammes.isEmpty()) {
                    name.setVisibility(View.VISIBLE);
                    nameText = guideLoading ? "Loading guide…" : "No guide for this day";
                    valueText = !guideLoading && guideError != null ? "Retry" : "";
                    name.setTextColor(theme.textSecondary);
                    value.setTextColor(theme.textSecondary);
                } else {
                    Programme p = guideProgrammes.get(position);
                    long now = System.currentTimeMillis();
                    numberText = timeOfDay(p.start);
                    nameText = p.title.isEmpty() ? "No title" : p.title;
                    if (isPlayingCatchup(p)) {
                        valueText = "▶  Playing";
                    } else if (guideDay == 0 && p.live(now)) {
                        valueText = "Now";
                        value.setTextColor(theme.accentText);
                    } else if (p.end <= now && p.catchup) {
                        valueText = "Catch-up";
                    } else if (p.end <= now) {
                        valueText = "Ended";
                        name.setTextColor(theme.textSecondary);
                        value.setTextColor(theme.textSecondary);
                    } else {
                        valueText = "Upcoming";
                        name.setTextColor(theme.textSecondary);
                        value.setTextColor(theme.textSecondary);
                    }
                }
            } else {
                Option option = options.get(position);
                nameText = option.label;
                valueText = option.value;
                if (option.muted) {
                    value.setTextColor(theme.textSecondary);
                }
            }
            number.setText(numberText);
            name.setText(nameText);
            value.setText(valueText.trim());
            value.setVisibility(valueText.trim().isEmpty() ? View.GONE : View.VISIBLE);
            return row;
        }
    }

    // --- Banner, status and cards ----------------------------------------------------------------

    private void showBanner(IptvChannel channel) {
        if (channel == null || overlay != NONE) {
            return;
        }
        bannerInitials.setText(initials(channel.name));
        bannerInitials.setVisibility(View.VISIBLE);
        LogoCache.into(bannerLogo, channel.logoUrl, () -> bannerInitials.setVisibility(View.GONE));
        bannerNumber.setText(channel.number);
        bannerNumber.setVisibility(channel.number.isEmpty() ? View.GONE : View.VISIBLE);
        boolean favourite = IptvStore.isFavourite(this, channel.key());
        bannerName.setText((favourite ? "★  " : "") + title(channel));
        updateBannerBadge(channel);
        updateBannerDetails(channel);
        banner.animate().cancel();
        banner.setAlpha(1f);
        banner.setVisibility(View.VISIBLE);
        // The tuning channel's banner stays until it plays or fails; a zap preview hides on its own.
        if (channel != current || status.getVisibility() != View.VISIBLE) {
            armBanner();
        } else {
            handler.removeCallbacks(hideBanner);
        }
    }

    /**
     * Catch-up, VOD or Live once the playing stream says which; a zap preview or a channel still
     * tuning shows none, so a film doesn't flash LIVE before it turns out to be VOD.
     */
    private void updateBannerBadge(IptvChannel channel) {
        boolean mine = channel != null && current != null && channel.key().equals(current.key());
        boolean replay = mine && isCatchup();
        boolean known = mine && engine != null && (prepared || played); // ExoPlayer's first frame can come before READY
        boolean vod = known && isVod();
        bannerBadge.setVisibility(replay || known ? View.VISIBLE : View.GONE);
        bannerBadge.setText(replay ? "Catch-up" : vod ? "VOD" : "Live");
        bannerBadge.setTextColor(replay || vod ? theme.onAccent : theme.onLive);
        bannerBadge.setBackground(rounded(replay || vod ? theme.accent : theme.live,
                Math.min(theme.cornerRadiusDp, 6)));
        // The keys that matter now: tune for a zap preview, pause and skip for catch-up and VOD; none
        // over a card, whose own hints say what OK does.
        String hints = !mine ? "preview" : card.getVisibility() == View.VISIBLE ? "card"
                : engine == null || !isSeekable() ? "live"
                : prepared && engine.isPaused() ? "paused" : "playing";
        if (hints.equals(bannerHintsMode)) {
            return;
        }
        bannerHintsMode = hints;
        if (hints.equals("card")) {
            bannerHints.removeAllViews();
        } else if (hints.equals("preview")) {
            fillHints(bannerHints, "OK", "Watch", "Back", "Cancel");
        } else if (hints.equals("live")) {
            fillHints(bannerHints, "OK", "Channels", "◀", "Groups", "▶", "Options");
        } else {
            fillHints(bannerHints, "OK", hints.equals("paused") ? "Play" : "Pause", "◀ ▶", "Skip",
                    "Menu", "Options");
        }
    }

    private void updateBannerDetails(IptvChannel channel) {
        if (channel == null) {
            return;
        }
        List<String> meta = new ArrayList<>();
        if (!channel.group.isEmpty()) {
            meta.add(channel.group);
        }
        IptvSource from = IptvStore.source(this, channel.sourceId);
        if (from != null) {
            meta.add(from.label());
        }
        if (channel.radio) {
            meta.add("Radio");
        }
        bannerDetails.setText(TextUtils.join("  ·  ", meta));
        Programme now = null;
        Programme next = null;
        boolean mine = current != null && channel.key().equals(current.key());
        if (mine && isCatchup()) {
            now = catchupProgramme;
        } else if (mine) {
            now = currentProgramme();
            next = nextProgramme();
        }
        bannerNow.setVisibility(now == null ? View.GONE : View.VISIBLE);
        bannerNext.setVisibility(next == null ? View.GONE : View.VISIBLE);
        bannerNowProgress.setVisibility(now == null || isCatchup() ? View.GONE : View.VISIBLE);
        if (now != null) {
            String name = now.title.isEmpty() ? title(channel) : now.title;
            bannerNowText.setText(guideLine(timeOfDay(now.start) + " - " + timeOfDay(now.end), name));
            long length = Math.max(1, now.end - now.start);
            bannerNowProgress.setProgress((int) Math.max(0, Math.min(1000,
                    (System.currentTimeMillis() - now.start) * 1000 / length)));
        }
        if (next != null) {
            bannerNext.setText(guideLine("Next " + timeOfDay(next.start),
                    next.title.isEmpty() ? "Untitled" : next.title));
        }
    }

    /** "21:00 - 22:00  Title": the times in secondary text, the title in full text. */
    private CharSequence guideLine(String when, String title) {
        SpannableStringBuilder line = new SpannableStringBuilder(when);
        line.setSpan(new ForegroundColorSpan(theme.textSecondary), 0, when.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        line.append("   ").append(title);
        return line;
    }

    private void armBanner() {
        handler.removeCallbacks(hideBanner);
        handler.postDelayed(hideBanner, BANNER_MS);
    }

    private void showRadio(boolean show) {
        radioPanel.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show && current != null) {
            radioName.setText(title(current));
            LogoCache.into(radioLogo, current.logoUrl);
        }
    }

    private void showStatus(String text) {
        statusText.setText(text + "…");
        status.setVisibility(View.VISIBLE);
    }

    private void hideStatus() {
        status.setVisibility(View.GONE);
    }

    private void showCard(String title, String detail, String... hints) {
        hideStatus();
        cardTitle.setText(title);
        cardDetail.setText(detail);
        cardDetail.setVisibility(TextUtils.isEmpty(detail) ? View.GONE : View.VISIBLE);
        fillHints(cardHints, hints);
        cardHints.setVisibility(hints.length == 0 ? View.GONE : View.VISIBLE);
        card.setVisibility(overlay == NONE ? View.VISIBLE : View.INVISIBLE);
        if (banner.getVisibility() == View.VISIBLE) {
            armBanner();
            if (pendingIndex < 0) {
                updateBannerBadge(current);
            }
        }
    }

    private void hideCard() {
        card.setVisibility(View.GONE);
        pendingAction = null;
    }

    private void fadeOut(View view) {
        if (view.getVisibility() != View.VISIBLE) {
            return;
        }
        if (!motion) {
            view.setVisibility(View.GONE);
            return;
        }
        view.animate().alpha(0f).setDuration(250).withEndAction(() -> {
            view.setVisibility(View.GONE);
            view.setAlpha(1f);
        }).start();
    }

    // --- Views -----------------------------------------------------------------------------------

    private void buildViews() {
        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);
        // Focused from the start, so leaving touch mode (adb, a phone) doesn't swallow the first key.
        root.setFocusable(true);
        root.setFocusableInTouchMode(true);
        root.setDefaultFocusHighlightEnabled(false);
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (r - l != or - ol || b - t != ob - ot) {
                applyAspect();
            }
        });

        surface = new SurfaceView(this);
        surface.getHolder().addCallback(this);
        root.addView(surface, new FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER));
        shutter = new View(this);
        shutter.setBackgroundColor(0xFF000000);
        root.addView(shutter, new FrameLayout.LayoutParams(MATCH, MATCH));

        // Radio: the logo and name over the theme's dark background.
        LinearLayout radioColumn = new LinearLayout(this);
        radioColumn.setOrientation(LinearLayout.VERTICAL);
        radioColumn.setGravity(Gravity.CENTER);
        radioColumn.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{theme.backgroundTop | 0xFF000000, theme.backgroundBottom | 0xFF000000}));
        radioLogo = new ImageView(this);
        radioLogo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        radioColumn.addView(radioLogo, new LinearLayout.LayoutParams(px(320), px(180)));
        radioName = text("", 32, theme.text, MEDIUM);
        radioName.setPadding(0, px(24), 0, 0);
        radioColumn.addView(radioName, new LinearLayout.LayoutParams(WRAP, WRAP));
        TextView radioKicker = text("RADIO", 14, theme.accentText, MEDIUM);
        radioKicker.setLetterSpacing(0.12f);
        radioKicker.setPadding(0, px(8), 0, 0);
        radioColumn.addView(radioKicker, new LinearLayout.LayoutParams(WRAP, WRAP));
        radioPanel = radioColumn;
        radioPanel.setVisibility(View.GONE);
        root.addView(radioPanel, new FrameLayout.LayoutParams(MATCH, MATCH));

        subtitleView = text("", 26, 0xFFFFFFFF, MEDIUM);
        subtitleView.setSingleLine(false);
        subtitleView.setGravity(Gravity.CENTER);
        subtitleView.setShadowLayer(px(4), 0, px(1), 0xFF000000);
        FrameLayout.LayoutParams subtitleParams = new FrameLayout.LayoutParams(WRAP, WRAP,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        subtitleParams.bottomMargin = px(56);
        root.addView(subtitleView, subtitleParams);

        status = new LinearLayout(this);
        status.setOrientation(LinearLayout.VERTICAL);
        status.setGravity(Gravity.CENTER);
        status.setPadding(px(28), px(24), px(28), px(20));
        status.setBackground(rounded(overlayFill(), Math.min(theme.cornerRadiusDp, 20)));
        ProgressBar spinner = new ProgressBar(this);
        spinner.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(theme.accent));
        status.addView(spinner, new LinearLayout.LayoutParams(px(48), px(48)));
        statusText = text("", 20, theme.text, MEDIUM);
        statusText.setPadding(0, px(14), 0, 0);
        status.addView(statusText, new LinearLayout.LayoutParams(WRAP, WRAP));
        status.setVisibility(View.GONE);
        root.addView(status, new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER));

        card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(px(32), px(28), px(32), px(24));
        GradientDrawable cardFill = rounded(overlayFill(), Math.min(theme.cornerRadiusDp, 20));
        cardFill.setStroke(px(1), theme.outline);
        card.setBackground(cardFill);
        cardTitle = text("", 26, theme.text, MEDIUM);
        cardTitle.setSingleLine(false);
        card.addView(cardTitle);
        cardDetail = text("", 18, theme.textSecondary, Typeface.DEFAULT);
        cardDetail.setSingleLine(false);
        cardDetail.setPadding(0, px(8), 0, 0);
        card.addView(cardDetail);
        cardHints = new LinearLayout(this);
        cardHints.setGravity(Gravity.CENTER_VERTICAL);
        cardHints.setPadding(0, px(20), 0, 0);
        card.addView(cardHints);
        card.setVisibility(View.GONE);
        root.addView(card, new FrameLayout.LayoutParams(px(620), WRAP, Gravity.CENTER));

        root.addView(buildBanner(), bannerParams());
        root.addView(buildCatchupBar(), catchupBarParams());

        digitsBox = new LinearLayout(this);
        digitsBox.setOrientation(LinearLayout.VERTICAL);
        digitsBox.setPadding(px(24), px(10), px(24), px(12));
        digitsBox.setBackground(rounded(overlayFill(), Math.min(theme.cornerRadiusDp, 16)));
        digitsView = text("", 44, theme.text, LIGHT);
        digitsView.setFontFeatureSettings("tnum");
        digitsBox.addView(digitsView);
        digitsHint = text("", 15, theme.textSecondary, Typeface.DEFAULT);
        digitsHint.setFontFeatureSettings("tnum");
        digitsHint.setVisibility(View.GONE);
        digitsBox.addView(digitsHint);
        digitsBox.setVisibility(View.GONE);
        FrameLayout.LayoutParams digitParams = new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP | Gravity.END);
        digitParams.topMargin = px(32);
        digitParams.rightMargin = px(48);
        root.addView(digitsBox, digitParams);

        root.addView(buildPanel(), new FrameLayout.LayoutParams(px(440), MATCH, Gravity.START | Gravity.TOP));
    }

    private View buildBanner() {
        banner = new LinearLayout(this);
        banner.setGravity(Gravity.CENTER_VERTICAL);
        banner.setPadding(px(20), px(16), px(28), px(16));
        GradientDrawable fill = rounded(overlayFill(), Math.min(theme.cornerRadiusDp, 20));
        fill.setStroke(px(1), theme.outline);
        banner.setBackground(fill);

        FrameLayout logo = new FrameLayout(this);
        logo.setBackground(rounded(theme.logoBand, Math.min(theme.cornerRadiusDp, 12)));
        bannerInitials = text("", 28, theme.textSecondary, MEDIUM);
        bannerInitials.setGravity(Gravity.CENTER);
        logo.addView(bannerInitials, new FrameLayout.LayoutParams(MATCH, MATCH));
        bannerLogo = new ImageView(this);
        bannerLogo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        bannerLogo.setPadding(px(8), px(6), px(8), px(6));
        logo.addView(bannerLogo, new FrameLayout.LayoutParams(MATCH, MATCH));
        banner.addView(logo, new LinearLayout.LayoutParams(px(144), px(81)));

        bannerNumber = text("", 40, theme.accentText, LIGHT);
        bannerNumber.setFontFeatureSettings("tnum");
        LinearLayout.LayoutParams numberParams = new LinearLayout.LayoutParams(WRAP, WRAP);
        numberParams.leftMargin = px(24);
        banner.addView(bannerNumber, numberParams);

        // The name gets the whole width; the key hints share the line below with the group and source.
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        LinearLayout nameRow = new LinearLayout(this);
        nameRow.setGravity(Gravity.CENTER_VERTICAL);
        bannerBadge = text("Live", 13, theme.onLive, MEDIUM);
        bannerBadge.setAllCaps(true);
        bannerBadge.setLetterSpacing(0.08f);
        bannerBadge.setPadding(px(8), px(3), px(8), px(3));
        bannerBadge.setBackground(rounded(theme.live, Math.min(theme.cornerRadiusDp, 6)));
        LinearLayout.LayoutParams badgeParams = new LinearLayout.LayoutParams(WRAP, WRAP);
        badgeParams.rightMargin = px(12);
        nameRow.addView(bannerBadge, badgeParams);
        bannerName = text("", 30, theme.text, MEDIUM);
        bannerName.setEllipsize(TextUtils.TruncateAt.END);
        nameRow.addView(bannerName, new LinearLayout.LayoutParams(0, WRAP, 1));
        titles.addView(nameRow, new LinearLayout.LayoutParams(MATCH, WRAP));

        LinearLayout metaRow = new LinearLayout(this);
        metaRow.setGravity(Gravity.CENTER_VERTICAL);
        bannerDetails = text("", 16, theme.textSecondary, Typeface.DEFAULT);
        bannerDetails.setEllipsize(TextUtils.TruncateAt.END);
        metaRow.addView(bannerDetails, new LinearLayout.LayoutParams(0, WRAP, 1));
        bannerHints = new LinearLayout(this);
        bannerHints.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hintParams = new LinearLayout.LayoutParams(WRAP, WRAP);
        hintParams.leftMargin = px(16);
        metaRow.addView(bannerHints, hintParams);
        LinearLayout.LayoutParams metaParams = new LinearLayout.LayoutParams(MATCH, WRAP);
        metaParams.topMargin = px(4);
        titles.addView(metaRow, metaParams);

        bannerNow = new LinearLayout(this);
        bannerNow.setGravity(Gravity.CENTER_VERTICAL);
        bannerNowText = text("", 17, theme.text, Typeface.DEFAULT);
        bannerNowText.setEllipsize(TextUtils.TruncateAt.END);
        bannerNowText.setFontFeatureSettings("tnum");
        bannerNow.addView(bannerNowText, new LinearLayout.LayoutParams(0, WRAP, 1));
        bannerNowProgress = track();
        LinearLayout.LayoutParams nowProgressParams = new LinearLayout.LayoutParams(px(120), px(4));
        nowProgressParams.leftMargin = px(16);
        bannerNow.addView(bannerNowProgress, nowProgressParams);
        LinearLayout.LayoutParams nowParams = new LinearLayout.LayoutParams(MATCH, WRAP);
        nowParams.topMargin = px(10);
        titles.addView(bannerNow, nowParams);
        bannerNext = text("", 17, theme.text, Typeface.DEFAULT);
        bannerNext.setEllipsize(TextUtils.TruncateAt.END);
        bannerNext.setFontFeatureSettings("tnum");
        LinearLayout.LayoutParams nextParams = new LinearLayout.LayoutParams(MATCH, WRAP);
        nextParams.topMargin = px(2);
        titles.addView(bannerNext, nextParams);

        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(0, WRAP, 1);
        titleParams.leftMargin = px(20);
        banner.addView(titles, titleParams);
        banner.setVisibility(View.GONE);
        return banner;
    }

    /** A thin rounded progress track in the theme's accent, max 1000. */
    private ProgressBar track() {
        ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        int radius = Math.min(theme.cornerRadiusDp, 3);
        LayerDrawable layers = new LayerDrawable(new Drawable[]{rounded(theme.mutedFill, radius),
                new ClipDrawable(rounded(theme.accent, radius), Gravity.START, ClipDrawable.HORIZONTAL)});
        layers.setId(0, android.R.id.background);
        layers.setId(1, android.R.id.progress);
        bar.setProgressDrawable(layers);
        return bar;
    }

    private View buildCatchupBar() {
        catchupBar = new LinearLayout(this);
        catchupBar.setOrientation(LinearLayout.VERTICAL);
        catchupBar.setPadding(px(20), px(14), px(20), px(16));
        GradientDrawable fill = rounded(overlayFill(), Math.min(theme.cornerRadiusDp, 16));
        fill.setStroke(px(1), theme.outline);
        catchupBar.setBackground(fill);
        catchupKicker = text("", 12, theme.accentText, MEDIUM);
        catchupKicker.setAllCaps(true);
        catchupKicker.setLetterSpacing(0.1f);
        catchupKicker.setFontFeatureSettings("tnum");
        catchupBar.addView(catchupKicker);
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        catchupTitle = text("", 20, theme.text, MEDIUM);
        catchupTitle.setEllipsize(TextUtils.TruncateAt.END);
        top.addView(catchupTitle, new LinearLayout.LayoutParams(0, WRAP, 1));
        catchupTime = text("", 17, theme.text, Typeface.DEFAULT);
        catchupTime.setFontFeatureSettings("tnum");
        catchupTime.setPadding(px(16), 0, 0, 0);
        top.addView(catchupTime, new LinearLayout.LayoutParams(WRAP, WRAP));
        LinearLayout.LayoutParams topParams = new LinearLayout.LayoutParams(MATCH, WRAP);
        topParams.topMargin = px(2);
        catchupBar.addView(top, topParams);
        catchupProgress = track();
        LinearLayout.LayoutParams progressParams = new LinearLayout.LayoutParams(MATCH, px(6));
        progressParams.topMargin = px(10);
        catchupBar.addView(catchupProgress, progressParams);
        catchupBar.setVisibility(View.GONE);
        return catchupBar;
    }

    private FrameLayout.LayoutParams catchupBarParams() {
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(px(560), WRAP,
                Gravity.TOP | Gravity.START);
        params.leftMargin = px(48);
        params.topMargin = px(32);
        return params;
    }

    private FrameLayout.LayoutParams bannerParams() {
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM);
        params.leftMargin = px(48);
        params.rightMargin = px(48);
        params.bottomMargin = px(32);
        return params;
    }

    private View buildPanel() {
        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(px(20), px(32), px(20), px(24));
        panel.setBackgroundColor(overlayFill());
        panelTitle = text("", 26, theme.text, MEDIUM);
        panelTitle.setEllipsize(TextUtils.TruncateAt.END);
        panelTitle.setPadding(px(16), 0, px(16), 0);
        panel.addView(panelTitle);
        panelSubtitle = text("", 15, theme.textSecondary, MEDIUM);
        panelSubtitle.setEllipsize(TextUtils.TruncateAt.END);
        panelSubtitle.setPadding(px(16), px(4), px(16), px(16));
        panel.addView(panelSubtitle);
        guideScroll = new HorizontalScrollView(this);
        guideScroll.setHorizontalScrollBarEnabled(false);
        guideScroll.setVerticalScrollBarEnabled(false);
        guideTabs = new LinearLayout(this);
        guideTabs.setOrientation(LinearLayout.HORIZONTAL);
        guideTabs.setGravity(Gravity.CENTER_VERTICAL);
        guideTabs.setPadding(px(16), 0, px(16), px(12));
        guideTabs.setVisibility(View.GONE);
        guideScroll.addView(guideTabs, new ViewGroup.LayoutParams(WRAP, WRAP));
        panel.addView(guideScroll, new LinearLayout.LayoutParams(MATCH, WRAP));
        list = new ListView(this);
        list.setDivider(null);
        list.setDividerHeight(px(2));
        list.setVerticalScrollBarEnabled(false);
        list.setItemsCanFocus(false);
        list.setSmoothScrollbarEnabled(motion);
        GradientDrawable selector = rounded(theme.accentSoft, Math.min(theme.cornerRadiusDp, 12));
        selector.setStroke(px(2), theme.focusRing);
        list.setSelector(selector);
        list.setOnItemClickListener((parent, view, position, id) -> onListClick(position));
        rows = new Rows();
        panel.addView(list, new LinearLayout.LayoutParams(MATCH, 0, 1));
        View rule = new View(this);
        rule.setBackgroundColor(theme.outline);
        LinearLayout.LayoutParams ruleParams = new LinearLayout.LayoutParams(MATCH, Math.max(1, px(1)));
        ruleParams.setMargins(px(16), px(4), px(16), 0);
        panel.addView(rule, ruleParams);
        panelHints = new LinearLayout(this);
        panelHints.setGravity(Gravity.CENTER_VERTICAL);
        panelHints.setPadding(px(16), px(14), px(16), 0);
        panel.addView(panelHints, new LinearLayout.LayoutParams(MATCH, WRAP));
        panel.setVisibility(View.GONE);
        return panel;
    }

    /** Keycap pills with their action beside them, as on the channel browser. Pairs of key and action. */
    private void fillHints(LinearLayout row, String... pairs) {
        row.removeAllViews();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            TextView key = text(pairs[i], 13, theme.text, MEDIUM);
            key.setAllCaps(true);
            key.setLetterSpacing(0.06f);
            key.setGravity(Gravity.CENTER);
            key.setPadding(px(7), px(3), px(7), px(3));
            GradientDrawable cap = rounded(theme.mutedFill, Math.min(theme.cornerRadiusDp, 6));
            cap.setStroke(px(1), theme.outline);
            key.setBackground(cap);
            LinearLayout.LayoutParams keyParams = new LinearLayout.LayoutParams(WRAP, WRAP);
            if (i > 0) {
                keyParams.leftMargin = px(16);
            }
            row.addView(key, keyParams);
            TextView action = text(pairs[i + 1], 15, theme.textSecondary, Typeface.DEFAULT);
            LinearLayout.LayoutParams actionParams = new LinearLayout.LayoutParams(WRAP, WRAP);
            actionParams.leftMargin = px(6);
            row.addView(action, actionParams);
        }
    }

    /** The theme's panel, nearly opaque so text reads over any picture. */
    private int overlayFill() {
        return (theme.panel & 0x00FFFFFF) | 0xEB000000;
    }

    private TextView text(String text, int sizeSp, int colour, Typeface typeface) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(sizeSp);
        view.setTextColor(colour);
        view.setTypeface(typeface);
        view.setSingleLine(true);
        return view;
    }

    private GradientDrawable rounded(int colour, int radiusDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(colour);
        drawable.setCornerRadius(px(radiusDp));
        return drawable;
    }

    private int px(int dps) {
        return Math.round(dps * dp);
    }

    // --- Helpers ---------------------------------------------------------------------------------

    private SharedPreferences prefs() {
        return getSharedPreferences("iptv_player", MODE_PRIVATE);
    }

    /**
     * message when it is short plain text, else fallback: an exception or server message can carry a
     * URL, a JSON or HTML body, an email, a MAC or a long id.
     */
    static String shown(String message, String fallback) {
        String m = message == null ? "" : message.trim();
        return OttProviders.showable(m) ? m : fallback;
    }

    private static String title(IptvChannel channel) {
        if (channel == null) {
            return "";
        }
        return channel.name.isEmpty() ? "Channel " + channel.number : channel.name;
    }

    private static String initials(String name) {
        StringBuilder out = new StringBuilder();
        for (String word : name.trim().split("\\s+")) {
            if (!word.isEmpty() && out.length() < 2 && Character.isLetterOrDigit(word.charAt(0))) {
                out.append(Character.toUpperCase(word.charAt(0)));
            }
        }
        return out.toString();
    }

    private static int indexOf(List<IptvChannel> channels, IptvChannel channel) {
        if (channel == null) {
            return -1;
        }
        String key = channel.key();
        for (int i = 0; i < channels.size(); i++) {
            if (channels.get(i).key().equals(key)) {
                return i;
            }
        }
        return -1;
    }

    private static IptvChannel channels(List<IptvChannel> channels, String key) {
        for (IptvChannel channel : channels) {
            if (channel.key().equals(key)) {
                return channel;
            }
        }
        return null;
    }
}
