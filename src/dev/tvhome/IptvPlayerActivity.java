package dev.tvhome;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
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
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.IOException;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * The built-in IPTV player: MediaPlayer on a SurfaceView with the source's headers, and the TV
 * controls around it (channel banner, zapping, number entry, channel and group lists, options),
 * all on the D-pad. IptvPlayer.chain() picks the players to try; when MediaPlayer fails before the
 * first frame the stream is checked once (HTTP status, playlist or web page) and the next player in
 * the chain gets it, and a live stream that drops is reconnected a few times. Own task, released on
 * stop, so Home and the Airtel app get the decoder back.
 */
public final class IptvPlayerActivity extends Activity implements SurfaceHolder.Callback {

    static final String EXTRA_KEY = "key";
    /** Set once the key was looked up off the main thread, so a missing channel is reported, not retried. */
    private static final String EXTRA_LOOKED_UP = "looked_up";

    private static final long ZAP_DELAY_MS = 500;
    private static final long DIGIT_PAUSE_MS = 2000;
    private static final long BANNER_MS = 4000;
    private static final long NOT_FOUND_MS = 2500;
    /** No onPrepared by then is a failure (research-playback.md 1.8). */
    private static final long HLS_PREPARE_MS = 10_000;
    private static final long TS_PREPARE_MS = 12_000;
    private static final long FIRST_FRAME_MS = 5000;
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
    private static final String[] ASPECTS = {"Fit", "Fill", "Zoom"};
    private static final String KEY_ASPECT = "aspect";
    private static final int NONE = 0, CHANNELS = 1, GROUPS = 2, OPTIONS = 3;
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
    private final Runnable hideDigits = () -> this.digitsView.setVisibility(View.GONE);
    private final Runnable prepareTimeout = () -> builtinFailed(NO_CODE, false, "The stream didn't start in time");
    private final Runnable firstFrameTimeout = this::noFirstFrame;
    private final Runnable stallTimeout = this::reconnect;
    private final StringBuilder digits = new StringBuilder();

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
    private TextView digitsView;
    private TextView subtitleView;
    private LinearLayout panel;
    private TextView panelTitle;
    private TextView panelSubtitle;
    private ListView list;
    private Rows rows;
    private int overlay = NONE;

    // Channels
    private List<IptvChannel> zap = new ArrayList<>();
    private IptvChannel current;
    private IptvChannel previous;
    /** The zap list position the banner shows while a zap waits to tune; -1 for none. */
    private int pendingIndex = -1;
    /** Channels the list overlay shows (the zap list, a group, or all). */
    private List<IptvChannel> listChannels = Collections.emptyList();
    private List<String> groupNames = Collections.emptyList();
    private List<Option> options = Collections.emptyList();

    // Playback of current; generation changes with every tune and stop, so late results are dropped.
    private int generation;
    private MediaPlayer player;
    private IptvStream stream;
    private IptvSource source;
    private long resolvedAt;
    /** The built-in player has opened stream: a Stalker link or a connection slot is spent. */
    private boolean streamUsed;
    private List<String> chain;
    private int step;
    /** The first external player in the chain that isn't installed, for "needs Kodi". */
    private String missing;
    /** {title, detail} of the built-in player's failure, shown if nothing else can play it. */
    private String[] failure;
    private boolean deliberate;
    /** The tune that opened the activity: an external player then replaces it. */
    private boolean launchTune;
    private boolean surfaceReady;
    private boolean waitingForSurface;
    /** A new surface was asked for because setDisplay failed; failing again gives up. */
    private boolean renewingSurface;
    private boolean prepared;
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
        tune(channel, true, true);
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

    /**
     * Plays channel from the start of its chain. deliberate (a pick from a list, a number, the
     * launch) opens an external player at once; a zap shows a card and waits for OK instead, so
     * zapping past a VLC channel doesn't leave TV Home.
     */
    private void tune(IptvChannel channel, boolean deliberate, boolean launch) {
        handler.removeCallbacks(zapTune);
        handler.removeCallbacks(endNumber);
        pendingIndex = -1;
        if (current != null && !current.key().equals(channel.key())) {
            previous = current;
        }
        current = channel;
        this.deliberate = deliberate;
        launchTune = launch;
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
        showBanner(channel);
        resolveAndPlay();
    }

    private void resolveAndPlay() {
        int gen = generation;
        IptvChannel channel = current;
        Context app = getApplicationContext();
        background(() -> {
            IptvStream resolved = null;
            String error = null;
            try {
                resolved = IptvStore.resolve(app, channel);
            } catch (IOException | RuntimeException e) {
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
            fail("Couldn't load " + title(current), TextUtils.isEmpty(error) ? "The source didn't answer." : error, true);
            return;
        }
        stream = resolved;
        resolvedAt = SystemClock.elapsedRealtime();
        streamUsed = false;
        if (chain == null) {
            chain = IptvPlayer.chain(this, resolved, source);
            step = 0;
        }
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
            fail(failure[0], failure[1] + (missing == null ? ""
                    : " " + ExternalPlayers.name(missing) + " may play it, but it is not installed."), true);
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
        String detail = reason != null ? "This channel needs " + name + " (" + reason + ")."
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
        Context app = getApplicationContext();
        background(() -> {
            IptvStream resolved = null;
            String error = null;
            try {
                resolved = IptvStore.resolve(app, channel);
            } catch (IOException | RuntimeException e) {
                error = e.getMessage();
            }
            IptvStream result = resolved;
            String message = error;
            handler.post(() -> {
                if (gen != generation) {
                    return;
                }
                if (result == null) {
                    fail("Couldn't load " + title(channel), TextUtils.isEmpty(message) ? "The source didn't answer." : message, true);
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
        hls = IptvPlayer.isHls(stream) || useWrapper;
        Map<String, String> headers = playHeaders(stream);
        String url = stream.url;
        if (hls) {
            headers.put("x-hide-urls-from-log", "1"); // HTTPLiveSource drops it; Xtream URLs carry passwords
            if (!url.toLowerCase(Locale.ROOT).contains("m3u8")) {
                wrapperUrl = LoopbackServer.wrapHls(stream);
                if (wrapperUrl == null) {
                    builtinFailed(ERROR_IO, false, "TV Home couldn't open its local playlist server");
                    return;
                }
                url = wrapperUrl;
            }
        }
        requestFocus();
        MediaPlayer mp = new MediaPlayer();
        player = mp;
        prepared = false;
        mp.setAudioAttributes(ATTRIBUTES);
        mp.setVolume(volume, volume);
        mp.setOnPreparedListener(this::onPrepared);
        mp.setOnInfoListener(this::onInfo);
        mp.setOnErrorListener(this::onError);
        mp.setOnCompletionListener(this::onCompletion);
        mp.setOnVideoSizeChangedListener(this::onVideoSize);
        mp.setOnTimedTextListener((p, text) -> {
            if (p == player) {
                subtitleView.setText(text == null ? "" : text.getText());
            }
        });
        try {
            mp.setDataSource(this, Uri.parse(url), headers);
        } catch (IOException | RuntimeException e) {
            builtinFailed(ERROR_IO, false, "The stream address is not valid");
            return;
        }
        try {
            mp.setDisplay(surface.getHolder());
            renewingSurface = false;
        } catch (RuntimeException e) {
            if (renewingSurface) {
                renewingSurface = false;
                builtinFailed(ERROR_IO, false, "Android's player couldn't use the screen");
                return;
            }
            // Still tied to a media server that died: hiding the view gives a new surface.
            renewingSurface = true;
            player = null;
            background(mp::release);
            surface.setVisibility(View.GONE);
            waitingForSurface = true;
            handler.postDelayed(() -> surface.setVisibility(View.VISIBLE), 300);
            return;
        }
        try {
            mp.prepareAsync();
        } catch (IllegalStateException e) {
            builtinFailed(ERROR_IO, false, "Android's player wouldn't start");
            return;
        }
        handler.postDelayed(prepareTimeout, hls ? HLS_PREPARE_MS : TS_PREPARE_MS);
        showStatus(played ? "Reconnecting" : "Connecting");
    }

    /** The stream's headers, always with a User-Agent: MediaPlayer's own Dalvik one is often refused. */
    private static Map<String, String> playHeaders(IptvStream stream) {
        Map<String, String> headers = new LinkedHashMap<>(stream.headers);
        if (IptvPlayer.header(headers, "User-Agent") == null) {
            headers.put("User-Agent", UserAgents.forTemplate(UserAgents.DEFAULT, null));
        }
        return headers;
    }

    private void onPrepared(MediaPlayer mp) {
        if (mp != player) {
            return;
        }
        prepared = true;
        handler.removeCallbacks(prepareTimeout);
        // HLS lists only alternate renditions here, so a missing video track counts for TS and files.
        if (!hls && !radio && !hasTrack(mp, TrackInfo.MEDIA_TRACK_TYPE_VIDEO)
                && hasTrack(mp, TrackInfo.MEDIA_TRACK_TYPE_AUDIO)) {
            builtinFailed(NO_CODE, true, "No picture: the video is probably HEVC");
            return;
        }
        mp.start();
        if (radio) {
            started();
        } else {
            handler.postDelayed(firstFrameTimeout, FIRST_FRAME_MS);
        }
    }

    private boolean onInfo(MediaPlayer mp, int what, int extra) {
        if (mp != player) {
            return false;
        }
        if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
            shutter.setVisibility(View.GONE);
            started();
        } else if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START && prepared) {
            showStatus("Buffering");
            handler.removeCallbacks(stallTimeout);
            handler.postDelayed(stallTimeout, hls ? HLS_STALL_MS : TS_STALL_MS);
        } else if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END) {
            handler.removeCallbacks(stallTimeout);
            if (played) {
                hideStatus();
            }
        }
        return false;
    }

    private boolean onError(MediaPlayer mp, int what, int extra) {
        if (mp != player) {
            return true;
        }
        if (what == MediaPlayer.MEDIA_ERROR_SERVER_DIED) {
            // The surface's buffer queue stays tied to the dead server; the next start makes a new one.
            surface.setVisibility(View.GONE);
            if (++serverDeaths >= 2) {
                releasePlayer();
                giveUp(NO_CODE, true, "This stream makes Android's media service crash");
                return true;
            }
        }
        if (played) {
            reconnect();
        } else if (what == MediaPlayer.MEDIA_ERROR_SERVER_DIED) {
            builtinFailed(extra, false, "Android's media service restarted");
        } else {
            builtinFailed(extra, extra == ERROR_MALFORMED || extra == ERROR_UNSUPPORTED, describe(extra));
        }
        return true;
    }

    private void onCompletion(MediaPlayer mp) {
        if (mp != player) {
            return;
        }
        if (mp.getDuration() <= 0) {
            reconnect(); // a live stream that ends has dropped
            return;
        }
        releasePlayer();
        showCard("Finished", title(current), "OK", "Play again", "▲▼", "Other channels");
        pendingAction = () -> tune(current, true);
    }

    private void onVideoSize(MediaPlayer mp, int width, int height) {
        if (mp != player) {
            return;
        }
        videoWidth = width;
        videoHeight = height;
        applyAspect();
        if (width > 0 && height > 0) {
            showRadio(false);
        }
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
            noteWatched();
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    private void noFirstFrame() {
        MediaPlayer mp = player;
        if (mp == null) {
            return;
        }
        boolean playing;
        try {
            playing = mp.isPlaying() && mp.getCurrentPosition() > 0;
        } catch (IllegalStateException e) {
            playing = false;
        }
        if (playing && videoWidth == 0) {
            // Sound but no picture: HEVC in TS, or a radio stream not marked as one.
            builtinFailed(NO_CODE, true, "No picture: the video is probably HEVC");
        } else {
            builtinFailed(NO_CODE, false, "No picture in time");
        }
    }

    /** MediaPlayer failed: a channel that has played reconnects, one that never started gives up. */
    private void builtinFailed(int extra, boolean certain, String why) {
        releasePlayer();
        if (played) {
            reconnect();
            return;
        }
        giveUp(extra, certain, why);
    }

    /**
     * The built-in player can't play current. Once per tune the stream is fetched to see why (an
     * HTTP error, a web page, a playlist at a URL without "m3u8", fMP4 or DASH); then the next
     * player in the chain gets it. Stalker links are never fetched twice.
     */
    private void giveUp(int extra, boolean certain, String why) {
        failure = new String[]{"Couldn't play " + title(current), why + (extra == NO_CODE ? "." : " (error " + extra + ").")};
        if (!probed && ExternalPlayers.isHttp(stream.url) && !isStalker()) {
            probed = true;
            showStatus("Checking the stream");
            probe(extra, certain);
            return;
        }
        next(certain);
    }

    private void probe(int extra, boolean certain) {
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
                    onProbe(result, body, message, extra, certain);
                }
            });
        });
    }

    private void onProbe(LoopbackServer.Fetched fetched, String body, String error, int extra, boolean certain) {
        if (fetched == null) {
            fail("Couldn't reach the server", TextUtils.isEmpty(error) ? "No answer." : error, true);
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
                failure = new String[]{"This channel needs Kodi (DRM)", "Its HLS stream is encrypted with DRM."};
                playStep();
                return;
            }
            if (lower.contains("#ext-x-map")) {
                failure[1] = "Its HLS stream uses fMP4 segments, which Android's player can't read.";
                next(true);
                return;
            }
            if (!hls) {
                useWrapper = true; // a playlist at a URL without "m3u8": MediaPlayer needs the wrapper
                startBuiltin();
                return;
            }
            next(certain);
            return;
        }
        if (lower.contains("<mpd")) {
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
        next(certain);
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

    /** Ends the built-in player, if any. release() can block on a stuck connection: off the main thread. */
    private void releasePlayer() {
        handler.removeCallbacks(prepareTimeout);
        handler.removeCallbacks(firstFrameTimeout);
        handler.removeCallbacks(stallTimeout);
        waitingForSurface = false;
        prepared = false;
        MediaPlayer mp = player;
        player = null;
        if (mp != null) {
            background(mp::release);
        }
        if (wrapperUrl != null) {
            LoopbackServer.revoke(wrapperUrl);
            wrapperUrl = null;
        }
        if (subtitleView != null) {
            subtitleView.setText("");
        }
    }

    private void fail(String title, String detail, boolean retry) {
        releasePlayer();
        hideStatus();
        if (retry) {
            showCard(title, detail, "OK", "Try again", "▲▼", "Other channels");
            pendingAction = () -> tune(current, true);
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
        if (player != null) {
            player.setVolume(volume, volume);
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
            startBuiltin();
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        if (player != null) {
            try {
                player.setDisplay(null);
            } catch (RuntimeException e) {
                // its media server is gone
            }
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
                if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) {
                    back();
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
                    closeOverlay();
                    if (previous != null) {
                        tune(previous, false);
                    }
                }
                return true;
            case KeyEvent.KEYCODE_INFO:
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

    /** LEFT and RIGHT in a panel: back a level or close; the list keeps UP, DOWN and OK. */
    private boolean overlayKey(KeyEvent event) {
        int code = event.getKeyCode();
        if (code != KeyEvent.KEYCODE_DPAD_LEFT && code != KeyEvent.KEYCODE_DPAD_RIGHT) {
            return false;
        }
        if (event.getAction() != KeyEvent.ACTION_DOWN || event.getRepeatCount() > 0) {
            return true;
        }
        boolean left = code == KeyEvent.KEYCODE_DPAD_LEFT;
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
            handler.removeCallbacks(endNumber);
            digits.setLength(0);
            digitsView.setVisibility(View.GONE);
        } else if (overlay != NONE) {
            closeOverlay();
        } else if (pendingIndex >= 0) {
            handler.removeCallbacks(zapTune);
            pendingIndex = -1;
            showBanner(current);
        } else {
            finish();
        }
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
            if (current != null && next.key().equals(current.key()) && (player != null || handedOff != null)) {
                showBanner(current);
                return;
            }
            tune(next, false);
        }
    }

    private void playPause(int code) {
        MediaPlayer mp = player;
        boolean playing = mp != null && prepared && mp.isPlaying();
        boolean play = code == KeyEvent.KEYCODE_MEDIA_PLAY || (code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE && !playing);
        if (mp != null && prepared && mp.getDuration() > 0) {
            if (play) {
                mp.start();
            } else {
                mp.pause();
            }
        } else if (!play && mp != null) {
            // Live: pausing would make the server drop the connection, so stop and start again.
            generation++;
            releasePlayer();
            showCard("Stopped", title(current), "OK", "Play", "▲▼", "Other channels");
            pendingAction = () -> tune(current, true);
        } else if (play && mp == null && pendingAction != null) {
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
        handler.postDelayed(endNumber, DIGIT_PAUSE_MS);
        SpannableStringBuilder text = new SpannableStringBuilder("CH ");
        text.setSpan(new RelativeSizeSpan(0.4f), 0, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        text.setSpan(new ForegroundColorSpan(theme.accentText), 0, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        text.append(digits);
        if (digits.length() < MAX_DIGITS) {
            text.append("_", new ForegroundColorSpan(Theme.blend(theme.textSecondary, theme.panel, 0.5f)),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        digitsView.setText(text);
        digitsView.setVisibility(View.VISIBLE);
    }

    private void endNumber() {
        handler.removeCallbacks(endNumber);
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
            digitsView.setText("No channel " + number);
            handler.postDelayed(hideDigits, 1500);
            return;
        }
        digitsView.setVisibility(View.GONE);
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
        int at = list.getSelectedItemPosition();
        options = buildOptions();
        panelSubtitle.setText(playingInfo());
        rows.notifyDataSetChanged();
        list.setSelection(Math.max(0, Math.min(at, options.size() - 1)));
    }

    private void openPanel(int side, int selection) {
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) panel.getLayoutParams();
        params.gravity = side | Gravity.TOP;
        panel.setLayoutParams(params);
        handler.removeCallbacks(hideBanner);
        banner.setVisibility(View.GONE);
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
        panel.setVisibility(View.GONE);
        list.setAdapter(null);
        root.requestFocus();
    }

    private void onListClick(int position) {
        if (position < 0) {
            return;
        }
        if (overlay == CHANNELS && position < listChannels.size()) {
            IptvChannel picked = listChannels.get(position);
            zap = listChannels;
            closeOverlay();
            if (picked.key().equals(current.key()) && player != null) {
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
        }
    }

    /** One row of the options panel. */
    private static final class Option {
        final String label;
        final String value;
        final Runnable action;

        Option(String label, String value, Runnable action) {
            this.label = label;
            this.value = value;
            this.action = action;
        }
    }

    private List<Option> buildOptions() {
        List<Option> list = new ArrayList<>();
        MediaPlayer mp = prepared ? player : null;
        TrackInfo[] tracks = new TrackInfo[0];
        if (mp != null) {
            try {
                tracks = mp.getTrackInfo();
            } catch (RuntimeException e) {
                // no tracks to offer
            }
        }
        List<Integer> audioTracks = tracksOf(tracks, TrackInfo.MEDIA_TRACK_TYPE_AUDIO);
        if (audioTracks.size() > 1) {
            int selected = audioTracks.indexOf(selectedTrack(mp, TrackInfo.MEDIA_TRACK_TYPE_AUDIO));
            int shown = Math.max(0, selected);
            list.add(new Option("Audio", language(tracks[audioTracks.get(shown)], shown) + "  ("
                    + (shown + 1) + " of " + audioTracks.size() + ")", () -> {
                        selectTrack(audioTracks.get((shown + 1) % audioTracks.size()));
                        refreshOptions();
                    }));
        }
        List<Integer> textTracks = tracksOf(tracks, TrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT);
        if (!textTracks.isEmpty()) {
            int selected = textTracks.indexOf(selectedTrack(mp, TrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT));
            list.add(new Option("Subtitles", selected < 0 ? "Off" : language(tracks[textTracks.get(selected)], selected),
                    () -> {
                        if (selected >= 0) {
                            deselectTrack(textTracks.get(selected));
                        }
                        if (selected + 1 < textTracks.size()) {
                            selectTrack(textTracks.get(selected + 1));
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
        for (String player : new String[]{IptvPlayer.VLC, IptvPlayer.KODI}) {
            String name = ExternalPlayers.name(player);
            boolean installed = ExternalPlayers.installed(this, player);
            list.add(new Option("Open in " + name, installed ? "" : "Not installed", () -> {
                closeOverlay();
                if (installed) {
                    launchTune = false;
                    handOff(player);
                } else {
                    showCard(name + " is not installed", "Install " + name + " on this TV to play channels in it.");
                }
            }));
        }
        String key = current.key();
        boolean favourite = IptvStore.isFavourite(this, key);
        list.add(new Option(favourite ? "Remove from favourites" : "Add to favourites", favourite ? "★" : "", () -> {
            IptvStore.toggleFavourite(this, key);
            refreshOptions();
        }));
        return list;
    }

    private static List<Integer> tracksOf(TrackInfo[] tracks, int type) {
        List<Integer> indices = new ArrayList<>();
        for (int i = 0; i < tracks.length; i++) {
            if (tracks[i] != null && tracks[i].getTrackType() == type) {
                indices.add(i);
            }
        }
        return indices;
    }

    private static int selectedTrack(MediaPlayer mp, int type) {
        try {
            return mp == null ? -1 : mp.getSelectedTrack(type);
        } catch (RuntimeException e) {
            return -1;
        }
    }

    private void selectTrack(int index) {
        try {
            if (player != null) {
                player.selectTrack(index);
            }
        } catch (RuntimeException e) {
            // the stream changed under us
        }
    }

    private void deselectTrack(int index) {
        try {
            if (player != null) {
                player.deselectTrack(index);
            }
        } catch (RuntimeException e) {
            // not selected after all
        }
        subtitleView.setText("");
    }

    private static String language(TrackInfo track, int position) {
        String code = track.getLanguage();
        if (code == null || code.isEmpty() || code.equals("und")) {
            return "Track " + (position + 1);
        }
        String name = new Locale(code).getDisplayLanguage(Locale.ENGLISH);
        return name.isEmpty() || name.equalsIgnoreCase(code) ? code.toUpperCase(Locale.ROOT) : name;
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
                    : overlay == OPTIONS ? options.size() : 0;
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
            } else {
                Option option = options.get(position);
                nameText = option.label;
                valueText = option.value;
            }
            number.setVisibility(overlay == CHANNELS ? View.VISIBLE : View.GONE);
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
        List<String> details = new ArrayList<>();
        if (!channel.group.isEmpty()) {
            details.add(channel.group);
        }
        IptvSource from = IptvStore.source(this, channel.sourceId);
        if (from != null) {
            details.add(from.label());
        }
        if (channel.radio) {
            details.add("Radio");
        }
        bannerDetails.setText(TextUtils.join("  ·  ", details));
        bannerDetails.setVisibility(details.isEmpty() ? View.GONE : View.VISIBLE);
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
        card.setVisibility(View.VISIBLE);
        if (banner.getVisibility() == View.VISIBLE) {
            armBanner();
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

        digitsView = text("", 44, theme.text, LIGHT);
        digitsView.setFontFeatureSettings("tnum");
        digitsView.setPadding(px(24), px(10), px(24), px(12));
        digitsView.setBackground(rounded(overlayFill(), Math.min(theme.cornerRadiusDp, 16)));
        digitsView.setVisibility(View.GONE);
        FrameLayout.LayoutParams digitParams = new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP | Gravity.END);
        digitParams.topMargin = px(32);
        digitParams.rightMargin = px(48);
        root.addView(digitsView, digitParams);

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

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        bannerName = text("", 30, theme.text, MEDIUM);
        bannerName.setEllipsize(TextUtils.TruncateAt.END);
        titles.addView(bannerName);
        bannerDetails = text("", 17, theme.textSecondary, Typeface.DEFAULT);
        bannerDetails.setEllipsize(TextUtils.TruncateAt.END);
        bannerDetails.setPadding(0, px(2), 0, 0);
        titles.addView(bannerDetails);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(0, WRAP, 1);
        titleParams.leftMargin = px(20);
        banner.addView(titles, titleParams);

        LinearLayout hints = new LinearLayout(this);
        hints.setGravity(Gravity.CENTER_VERTICAL);
        fillHints(hints, "OK", "Channels", "◀", "Groups", "▶", "Options");
        LinearLayout.LayoutParams hintParams = new LinearLayout.LayoutParams(WRAP, WRAP);
        hintParams.leftMargin = px(16);
        banner.addView(hints, hintParams);
        banner.setVisibility(View.GONE);
        return banner;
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
