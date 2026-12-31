package dev.tvhome;

import android.content.Context;
import android.net.Uri;
import android.util.Log;
import android.view.SurfaceView;

import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.common.text.Cue;
import androidx.media3.common.text.CueGroup;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.datasource.TransferListener;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager;
import androidx.media3.exoplayer.drm.ExoMediaDrm;
import androidx.media3.exoplayer.drm.FrameworkMediaDrm;
import androidx.media3.exoplayer.drm.HttpMediaDrmCallback;
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback;
import androidx.media3.exoplayer.drm.MediaDrmCallback;
import androidx.media3.exoplayer.drm.MediaDrmCallbackException;
import androidx.media3.exoplayer.source.BehindLiveWindowException;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.source.MediaSource;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.CookieHandler;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * ExoPlayer (AndroidX Media3) engine for IptvPlayerActivity: HTTP headers for manifests, segments
 * and licence requests, Widevine and ClearKey DRM, live start at the live edge, behind-live-window
 * recovery and track selection through the Tracks API. One instance plays one IptvStream; the
 * activity creates it on the main thread and releases it there too.
 */
final class ExoEngine implements Engine, Player.Listener {

    private static final String TAG = "TVHome.Exo";

    /** Set while one of this engine's HTTP requests opens, so the cookie jar below serves only the player. */
    private static final ThreadLocal<Boolean> PLAYER_REQUEST = new ThreadLocal<>();

    static {
        // CDNs such as Tata Play's set a short-lived token cookie on the manifest that the
        // segment and init requests must send back. The jar is process-wide, so it stays out of
        // every other request: provider clients keep their own cookies and sign-outs.
        if (CookieHandler.getDefault() == null) {
            CookieHandler.setDefault(new CookieManager(null, CookiePolicy.ACCEPT_ALL) {
                @Override
                public Map<String, List<String>> get(URI uri, Map<String, List<String>> headers)
                        throws IOException {
                    return Boolean.TRUE.equals(PLAYER_REQUEST.get())
                            ? super.get(uri, headers) : Collections.emptyMap();
                }

                @Override
                public void put(URI uri, Map<String, List<String>> headers) throws IOException {
                    if (Boolean.TRUE.equals(PLAYER_REQUEST.get())) {
                        super.put(uri, headers);
                    }
                }
            });
        }
    }
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 15_000;
    private static final int MAX_BEHIND_LIVE_RETRIES = 5;
    private static final UUID WIDEVINE = new UUID(0xedef8ba979d64aceL, 0xa3c827dcd51d21edL);
    private static final AudioAttributes ATTRIBUTES = new AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build();

    private final Context context;
    private final SurfaceView surface;
    private final Listener listener;
    private final boolean catchup;
    private final ExoPlayer player;
    private final Engine.Failure setupFailure;
    private final String streamHost;

    // Player.Listener calls
    private boolean prepared;
    private boolean released;
    private int behindLiveRetries;
    private float volume = 1f;
    private int quality = Engine.QUALITY_AUTO;

    ExoEngine(Context context, SurfaceView surface, IptvStream stream, boolean catchup,
            String mimeHint, Listener listener) {
        this.context = context;
        this.surface = surface;
        this.catchup = catchup;
        this.listener = listener;
        this.streamHost = host(stream.url);
        String mime = mimeHint != null ? mimeHint : mimeType(stream);
        Log.i(TAG, "init host=" + streamHost + " mime=" + mime + " catchup=" + catchup
                + " dash=" + IptvPlayer.isDash(stream) + " hls=" + IptvPlayer.isHls(stream)
                + " drm=" + IptvPlayer.drmKind(stream));
        Map<String, String> headers = headers(stream);
        DataSource.Factory http = httpFactory(headers);
        DefaultMediaSourceFactory factory = null;
        DefaultDrmSessionManager drm = null;
        Engine.Failure failure = null;
        try {
            DrmSetup setup = IptvPlayer.isDrm(stream) ? drmSetup(stream, headers) : null;
            if (setup != null) {
                drm = setup.manager;
            }
            factory = new DefaultMediaSourceFactory(http);
            if (drm != null) {
                DefaultDrmSessionManager manager = drm;
                factory.setDrmSessionManagerProvider(item -> manager);
            }
        } catch (DrmSetupException e) {
            failure = new Engine.Failure(e.title, e.detail, true, false, true);
        }
        if (failure != null) {
            this.setupFailure = failure;
            this.player = null;
            return;
        }
        this.setupFailure = null;
        MediaItem item = new MediaItem.Builder()
                .setUri(stream.url)
                .setMimeType(mime)
                .build();
        MediaSource source = factory.createMediaSource(item);
        ExoPlayer exo = new ExoPlayer.Builder(context)
                .setMediaSourceFactory(factory)
                .setAudioAttributes(ATTRIBUTES, false)
                .build();
        exo.setMediaSource(source);
        this.player = exo;
    }

    @Override
    public void start() {
        if (setupFailure != null) {
            listener.onEngineError(this, setupFailure);
            return;
        }
        player.addListener(this);
        player.setVideoSurfaceView(surface);
        player.setVolume(volume);
        player.setPlayWhenReady(true);
        player.prepare();
    }

    @Override
    public void release() {
        if (released) {
            return;
        }
        released = true;
        if (player != null) {
            player.removeListener(this);
            player.release();
        }
    }

    @Override
    public boolean releaseOnMainThread() {
        return true;
    }

    @Override
    public void detachSurface() {
        if (player != null) {
            player.clearVideoSurfaceView(surface);
        }
    }

    @Override
    public void setVolume(float volume) {
        this.volume = volume;
        if (player != null) {
            player.setVolume(volume);
        }
    }

    @Override
    public boolean isPlaying() {
        return player != null && player.isPlaying();
    }

    @Override
    public boolean isPaused() {
        return player != null && prepared && !player.getPlayWhenReady();
    }

    @Override
    public void pause() {
        if (player != null) {
            player.pause();
        }
    }

    @Override
    public void play() {
        if (player != null) {
            player.play();
        }
    }

    @Override
    public long position() {
        try {
            return player == null ? 0 : Math.max(0, player.getCurrentPosition());
        } catch (RuntimeException e) {
            return 0;
        }
    }

    @Override
    public long duration() {
        if (player == null) {
            return -1;
        }
        long duration = player.getDuration();
        return duration <= 0 || duration == C.TIME_UNSET ? -1 : duration;
    }

    @Override
    public boolean isLive() {
        if (player == null || catchup) {
            return false;
        }
        try {
            return player.isCurrentMediaItemLive() || player.getDuration() == C.TIME_UNSET;
        } catch (RuntimeException e) {
            return true;
        }
    }

    @Override
    public void seekTo(long positionMs) {
        if (player != null) {
            player.seekTo(Math.max(0, positionMs));
        }
    }

    @Override
    public void setSpeed(float speed) {
        if (player != null) {
            player.setPlaybackSpeed(speed);
        }
    }

    @Override
    public void setPreferredAudio(String language) {
        if (player == null || language == null || language.isEmpty()) {
            return;
        }
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                .setPreferredAudioLanguage(language).build());
    }

    @Override
    public boolean supportsQuality() {
        return player != null;
    }

    @Override
    public void setQuality(int quality) {
        this.quality = quality;
        if (player == null) {
            return;
        }
        TrackSelectionParameters.Builder builder = player.getTrackSelectionParameters().buildUpon();
        if (quality == Engine.QUALITY_1080P) {
            builder.setMaxVideoSize(1920, 1080);
        } else if (quality == Engine.QUALITY_720P) {
            builder.setMaxVideoSize(1280, 720);
        } else if (quality == Engine.QUALITY_480P) {
            builder.setMaxVideoSize(854, 480);
        } else {
            builder.clearVideoSizeConstraints();
        }
        player.setTrackSelectionParameters(builder.build());
    }

    @Override
    public List<Engine.Track> tracks(int type) {
        List<Engine.Track> out = new ArrayList<>();
        if (player == null) {
            return out;
        }
        int wanted = type == AUDIO ? C.TRACK_TYPE_AUDIO : C.TRACK_TYPE_TEXT;
        Map<String, TrackCandidate> unique = new LinkedHashMap<>();
        for (Tracks.Group group : player.getCurrentTracks().getGroups()) {
            if (group.getType() != wanted) {
                continue;
            }
            for (int i = 0; i < group.length; i++) {
                if (!group.isTrackSupported(i)) {
                    continue;
                }
                Format format = group.getTrackFormat(i);
                boolean selected = group.isSelected() && group.isTrackSelected(i);
                String key = trackKey(format);
                TrackCandidate candidate = unique.get(key);
                if (candidate == null) {
                    unique.put(key, new TrackCandidate(format, group.getMediaTrackGroup(), i, selected));
                } else {
                    candidate.consider(format, group.getMediaTrackGroup(), i, selected);
                }
            }
        }
        for (TrackCandidate candidate : unique.values()) {
            Format format = candidate.format;
            out.add(new Engine.Track(type, text(format.language), trackLabel(format),
                    candidate.selected, new TrackRef(candidate.group, candidate.index)));
        }
        return out;
    }

    @Override
    public void selectTrack(int type, Engine.Track track) {
        if (player == null) {
            return;
        }
        TrackSelectionParameters.Builder builder = player.getTrackSelectionParameters().buildUpon();
        if (type == AUDIO) {
            if (track == null) {
                return;
            }
            TrackRef ref = (TrackRef) track.tag;
            builder.setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false);
            builder.setOverrideForType(new TrackSelectionOverride(ref.group, ref.index));
        } else if (track == null) {
            builder.clearOverridesOfType(C.TRACK_TYPE_TEXT);
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true);
        } else {
            TrackRef ref = (TrackRef) track.tag;
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false);
            builder.setOverrideForType(new TrackSelectionOverride(ref.group, ref.index));
        }
        player.setTrackSelectionParameters(builder.build());
    }

    // --- Player.Listener -------------------------------------------------------------------------

    @Override
    public void onPlaybackStateChanged(int state) {
        if (state == Player.STATE_READY) {
            behindLiveRetries = 0;
            if (!prepared) {
                prepared = true;
                listener.onEnginePrepared(this);
            } else {
                listener.onEngineBuffering(this, false);
            }
        } else if (state == Player.STATE_BUFFERING) {
            if (prepared) {
                listener.onEngineBuffering(this, true);
            }
        } else if (state == Player.STATE_ENDED) {
            listener.onEngineEnded(this);
        }
    }

    @Override
    public void onRenderedFirstFrame() {
        listener.onEngineFirstFrame(this);
    }

    @Override
    public void onVideoSizeChanged(VideoSize size) {
        listener.onEngineVideoSize(this, size.width, size.height);
    }

    @Override
    public void onTracksChanged(Tracks tracks) {
        int video = 0, audio = 0, text = 0;
        StringBuilder selectedVideo = new StringBuilder();
        for (Tracks.Group group : tracks.getGroups()) {
            if (group.getType() == C.TRACK_TYPE_VIDEO) {
                video++;
                if (group.isSelected()) {
                    for (int i = 0; i < group.length; i++) {
                        if (!group.isTrackSelected(i)) {
                            continue;
                        }
                        Format format = group.getTrackFormat(i);
                        if (selectedVideo.length() > 0) {
                            selectedVideo.append(',');
                        }
                        selectedVideo.append(format.width).append('x').append(format.height)
                                .append(' ').append(text(format.codecs));
                    }
                }
            } else if (group.getType() == C.TRACK_TYPE_AUDIO) {
                audio++;
            } else if (group.getType() == C.TRACK_TYPE_TEXT) {
                text++;
            }
        }
        Log.i(TAG, "tracks host=" + streamHost + " videoGroups=" + video + " audioGroups=" + audio
                + " textGroups=" + text + " selectedVideo="
                + (selectedVideo.length() == 0 ? "none" : selectedVideo));
        listener.onEngineTracks(this);
    }

    @Override
    public void onCues(CueGroup cues) {
        StringBuilder text = new StringBuilder();
        for (Cue cue : cues.cues) {
            if (cue.text != null && cue.text.length() > 0) {
                if (text.length() > 0) {
                    text.append('\n');
                }
                text.append(cue.text);
            }
        }
        listener.onEngineSubtitle(this, text.toString());
    }

    @Override
    public void onPlayerError(PlaybackException error) {
        Log.w(TAG, "playback error host=" + streamHost + " code=" + error.getErrorCodeName()
                + " (" + error.errorCode + ") status=" + httpStatus(error)
                + " causes=" + causeClasses(error));
        boolean behindLive = error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW
                || hasCause(error, BehindLiveWindowException.class);
        if (behindLive && player != null && behindLiveRetries < MAX_BEHIND_LIVE_RETRIES) {
            behindLiveRetries++;
            player.seekToDefaultPosition();
            player.prepare();
            player.setPlayWhenReady(true);
            return;
        }
        listener.onEngineError(this, failureFor(error));
    }

    // --- HTTP and DRM setup ----------------------------------------------------------------------

    /** All headers for the stream: manifest_headers, stream_headers and common_headers props, then stream headers. */
    static Map<String, String> headers(IptvStream stream) {
        Map<String, String> headers = new LinkedHashMap<>();
        for (String name : new String[]{"inputstream.adaptive.common_headers",
                "inputstream.adaptive.manifest_headers", "inputstream.adaptive.stream_headers"}) {
            putDecodedHeaders(headers, IptvPlayer.prop(stream.props, name));
        }
        putAllIgnoreCase(headers, stream.headers);
        if (IptvPlayer.header(headers, "User-Agent") == null) {
            headers.put("User-Agent", UserAgents.forTemplate(UserAgents.DEFAULT, null));
        }
        return headers;
    }

    private static void putDecodedHeaders(Map<String, String> into, String encoded) {
        if (encoded == null) {
            return;
        }
        for (String item : encoded.split("&")) {
            int eq = item.indexOf('=');
            if (eq > 0) {
                addHeader(into, Uri.decode(item.substring(0, eq).trim()),
                        Uri.decode(item.substring(eq + 1).trim()));
            }
        }
    }

    private static Map<String, String> parseKodiHeaders(String spec) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (spec == null) {
            return headers;
        }
        for (String item : spec.split("&")) {
            int eq = item.indexOf('=');
            if (eq > 0) {
                headers.put(Uri.decode(item.substring(0, eq).trim()), Uri.decode(item.substring(eq + 1).trim()));
            }
        }
        return headers;
    }

    private static void addHeader(Map<String, String> headers, String name, String value) {
        if (name == null || name.isEmpty() || value == null) {
            return;
        }
        headers.keySet().removeIf(key -> key.equalsIgnoreCase(name));
        headers.put(name, value);
    }

    private static void putAllIgnoreCase(Map<String, String> into, Map<String, String> from) {
        for (Map.Entry<String, String> entry : from.entrySet()) {
            addHeader(into, entry.getKey(), entry.getValue());
        }
    }

    private static DataSource.Factory httpFactory(Map<String, String> headers) {
        String userAgent = IptvPlayer.header(headers, "User-Agent");
        if (userAgent == null || userAgent.trim().isEmpty()) {
            userAgent = UserAgents.forTemplate(UserAgents.DEFAULT, null);
        }
        Map<String, String> properties = new LinkedHashMap<>();
        for (Map.Entry<String, String> header : headers.entrySet()) {
            String name = header.getKey();
            if (header.getValue() == null || name.equalsIgnoreCase("User-Agent")
                    || name.equalsIgnoreCase("Content-Length")) {
                continue;
            }
            properties.put(name, header.getValue());
        }
        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                .setUserAgent(userAgent)
                .setDefaultRequestProperties(properties)
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(CONNECT_TIMEOUT_MS)
                .setReadTimeoutMs(READ_TIMEOUT_MS);
        return () -> new CookieDataSource(http.createDataSource());
    }

    /** Opens upstream with the cookie jar on: the request and any redirects all happen inside open(). */
    private static final class CookieDataSource implements DataSource {
        private final DataSource upstream;

        CookieDataSource(DataSource upstream) {
            this.upstream = upstream;
        }

        @Override
        public void addTransferListener(TransferListener listener) {
            upstream.addTransferListener(listener);
        }

        @Override
        public long open(DataSpec spec) throws IOException {
            PLAYER_REQUEST.set(Boolean.TRUE);
            try {
                return upstream.open(spec);
            } finally {
                PLAYER_REQUEST.remove();
            }
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            return upstream.read(buffer, offset, length);
        }

        @Override
        public Uri getUri() {
            return upstream.getUri();
        }

        @Override
        public Map<String, List<String>> getResponseHeaders() {
            return upstream.getResponseHeaders();
        }

        @Override
        public void close() throws IOException {
            upstream.close();
        }
    }

    private static String mimeType(IptvStream stream) {
        if (IptvPlayer.isDash(stream)) {
            return MimeTypes.APPLICATION_MPD;
        }
        if (IptvPlayer.isHls(stream)) {
            return MimeTypes.APPLICATION_M3U8;
        }
        return null;
    }

    private static final class DrmSetup {
        final DefaultDrmSessionManager manager;

        DrmSetup(DefaultDrmSessionManager manager) {
            this.manager = manager;
        }
    }

    private static final class DrmSetupException extends Exception {
        final String title;
        final String detail;

        DrmSetupException(String title, String detail) {
            this.title = title;
            this.detail = detail;
        }
    }

    private static DrmSetup drmSetup(IptvStream stream, Map<String, String> baseHeaders)
            throws DrmSetupException {
        Map<String, String> props = stream.props;
        if (IptvPlayer.prop(props, "inputstream.adaptive.drm") != null
                && IptvPlayer.prop(props, "inputstream.adaptive.drm_legacy") == null
                && IptvPlayer.prop(props, "inputstream.adaptive.license_key") == null
                && IptvPlayer.prop(props, "drmlicense") == null) {
            throw new DrmSetupException("This channel uses Kodi's newer DRM settings",
                    "TV Home can't read its DRM config. Kodi may play it.");
        }
        String legacy = IptvPlayer.prop(props, "inputstream.adaptive.drm_legacy");
        String type = IptvPlayer.prop(props, "inputstream.adaptive.license_type");
        if (type == null) {
            type = IptvPlayer.prop(props, "drmscheme");
        }
        String key = IptvPlayer.prop(props, "inputstream.adaptive.license_key");
        if (key == null) {
            key = IptvPlayer.prop(props, "drmlicense");
        }
        if (key != null && (key.equalsIgnoreCase("null") || key.equalsIgnoreCase("null:null"))) {
            key = null;
        }
        String system = type == null ? "" : type;
        if (legacy != null) {
            String[] parts = legacy.split("\\|", -1);
            if (system.isEmpty() && parts.length > 0) {
                system = parts[0];
            }
            String lower = system.toLowerCase(Locale.ROOT);
            String data = parts.length > 1 ? parts[1] : "";
            if (lower.contains("widevine")) {
                key = data + "|" + (parts.length > 2 ? parts[2] : "");
            } else if (lower.contains("clearkey")) {
                key = data;
            }
        }
        String lower = system.toLowerCase(Locale.ROOT);
        boolean widevine = lower.contains("widevine");
        boolean clearkey = lower.contains("clearkey");
        if (!widevine && !clearkey) {
            if (!lower.isEmpty()) {
                throw new DrmSetupException("This channel uses DRM that TV Home can't play",
                        "Its DRM system (" + system + ") is not supported here. Kodi may play it.");
            }
            if (key == null) {
                throw new DrmSetupException("This channel's DRM settings are incomplete",
                        "It has no license key. Kodi may play it.");
            }
            clearkey = looksLikeClearKey(key);
            widevine = !clearkey;
        }
        if (widevine) {
            if (key == null) {
                throw new DrmSetupException("This channel's DRM settings are incomplete",
                        "It has no Widevine license server. Kodi may play it.");
            }
            return widevineSetup(key, baseHeaders);
        }
        if (key == null) {
            throw new DrmSetupException("This channel's DRM settings are incomplete",
                    "It has no ClearKey key. Kodi may play it.");
        }
        return clearKeySetup(key, baseHeaders);
    }

    private static boolean looksLikeClearKey(String key) {
        String k = key.trim();
        if (k.startsWith("{") || k.toLowerCase(Locale.ROOT).startsWith("data:")) {
            return true;
        }
        return !k.contains("|") && !ExternalPlayers.isHttp(k) && k.contains(":");
    }

    private static boolean supported(UUID uuid) {
        try {
            return FrameworkMediaDrm.isCryptoSchemeSupported(uuid);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static DrmSetup widevineSetup(String key, Map<String, String> baseHeaders)
            throws DrmSetupException {
        String[] parts = key.split("\\|", -1);
        String url = parts[0].trim();
        if (url.isEmpty()) {
            throw new DrmSetupException("This channel's Widevine settings are incomplete",
                    "It has no license server URL. Kodi may play it.");
        }
        String bodyTemplate = parts.length > 2 ? parts[2] : "";
        String responseSpec = parts.length > 3 ? parts[3] : "";
        Map<String, String> headers = new LinkedHashMap<>(baseHeaders);
        putAllIgnoreCase(headers, parseKodiHeaders(parts.length > 1 ? parts[1] : ""));
        if (IptvPlayer.header(headers, "Content-Type") == null) {
            headers.put("Content-Type", "application/octet-stream");
        }
        if (!supported(WIDEVINE)) {
            throw new DrmSetupException("This TV doesn't have Widevine",
                    "Widevine is needed for this channel. Kodi may play it.");
        }
        // The body template can carry the provider's token: log only whether there is one.
        Log.i(TAG, "widevine setup licenseHost=" + host(url) + " headers=" + headers.size()
                + " body=" + (bodyTemplate.isEmpty() ? "raw" : "template")
                + " response=" + (responseSpec.isEmpty() ? "raw" : responseSpec.startsWith("JB") ? "JB"
                : responseSpec.substring(0, 1)));
        MediaDrmCallback callback = new WidevineCallback(url, headers, bodyTemplate, responseSpec);
        return new DrmSetup(buildManager(WIDEVINE, callback));
    }

    private static DrmSetup clearKeySetup(String key, Map<String, String> baseHeaders)
            throws DrmSetupException {
        if (!supported(C.CLEARKEY_UUID)) {
            throw new DrmSetupException("This TV doesn't support ClearKey",
                    "ClearKey DRM is not available here. Kodi may play it.");
        }
        String raw = key.trim();
        String[] parts = raw.split("\\|", -1);
        String first = parts[0].trim();
        if (ExternalPlayers.isHttp(first)) {
            Map<String, String> headers = new LinkedHashMap<>(baseHeaders);
            putAllIgnoreCase(headers, parseKodiHeaders(parts.length > 1 ? parts[1] : ""));
            if (IptvPlayer.header(headers, "Content-Type") == null) {
                headers.put("Content-Type", "application/json");
            }
            if (IptvPlayer.header(headers, "Accept") == null) {
                headers.put("Accept", "application/json");
            }
            HttpMediaDrmCallback callback = new HttpMediaDrmCallback(first, httpFactory(headers));
            callback.setKeyRequestProperty("Content-Type", IptvPlayer.header(headers, "Content-Type"));
            return new DrmSetup(buildManager(C.CLEARKEY_UUID, callback));
        }
        String json = null;
        if (first.toLowerCase(Locale.ROOT).startsWith("data:")) {
            int comma = first.indexOf(',');
            if (comma > 0) {
                String data = first.substring(comma + 1);
                try {
                    json = first.toLowerCase(Locale.ROOT).substring(0, comma).contains(";base64")
                            ? new String(Base64.getDecoder().decode(data), StandardCharsets.UTF_8)
                            : Uri.decode(data);
                } catch (IllegalArgumentException e) {
                    json = null;
                }
            }
            if (json != null) {
                json = normalizeClearKeyJson(json);
            }
        } else if (first.startsWith("{")) {
            json = normalizeClearKeyJson(first);
        } else {
            json = clearKeyPairsJson(raw);
        }
        if (json == null) {
            throw new DrmSetupException("This channel's ClearKey settings are invalid",
                    "Its key or key id isn't hex or base64. Kodi may play it.");
        }
        MediaDrmCallback callback = new LocalMediaDrmCallback(json.getBytes(StandardCharsets.UTF_8));
        return new DrmSetup(buildManager(C.CLEARKEY_UUID, callback));
    }

    private static DefaultDrmSessionManager buildManager(UUID uuid, MediaDrmCallback callback) {
        return new DefaultDrmSessionManager.Builder()
                .setUuidAndExoMediaDrmProvider(uuid, FrameworkMediaDrm.DEFAULT_PROVIDER)
                .setMultiSession(true)
                .setPlayClearSamplesWithoutKeys(true)
                .build(callback);
    }

    /** "kid:key,kid:key" as ClearKey licence JSON with JWK keys; null when no pair is valid. */
    private static String clearKeyPairsJson(String value) {
        JSONArray keys = new JSONArray();
        for (String pair : value.split(",")) {
            String[] sides = pair.trim().split(":");
            if (sides.length != 2) {
                continue;
            }
            String kid = toBase64Url(sides[0]);
            String key = toBase64Url(sides[1]);
            if (kid == null || key == null) {
                continue;
            }
            keys.put(jwk(kid, key));
        }
        return keys.length() == 0 ? null : licenseJson(keys);
    }

    private static String normalizeClearKeyJson(String raw) {
        try {
            JSONObject in = new JSONObject(raw);
            JSONArray keys = new JSONArray();
            if (in.has("keys")) {
                JSONArray given = in.optJSONArray("keys");
                if (given == null) {
                    return null;
                }
                for (int i = 0; i < given.length(); i++) {
                    JSONObject item = given.optJSONObject(i);
                    if (item == null) {
                        continue;
                    }
                    String kid = toBase64Url(item.optString("kid", ""));
                    String key = toBase64Url(item.optString("k", ""));
                    if (kid != null && key != null) {
                        keys.put(jwk(kid, key));
                    }
                }
            } else {
                for (Iterator<String> it = in.keys(); it.hasNext(); ) {
                    String name = it.next();
                    String kid = toBase64Url(name);
                    String key = toBase64Url(in.optString(name, ""));
                    if (kid != null && key != null) {
                        keys.put(jwk(kid, key));
                    }
                }
            }
            return keys.length() == 0 ? null : licenseJson(keys);
        } catch (JSONException e) {
            return null;
        }
    }

    private static JSONObject jwk(String kid, String key) {
        try {
            JSONObject object = new JSONObject();
            object.put("kty", "oct");
            object.put("kid", kid);
            object.put("k", key);
            return object;
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String licenseJson(JSONArray keys) {
        try {
            JSONObject out = new JSONObject();
            out.put("keys", keys);
            out.put("type", "temporary");
            return out.toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A 16-byte key as unpadded base64url, from hex or base64/base64url; null when invalid. */
    private static String toBase64Url(String value) {
        String text = value == null ? "" : value.trim();
        if (text.isEmpty()) {
            return null;
        }
        if (text.matches("[0-9a-fA-F]{32}")) {
            byte[] bytes = new byte[16];
            for (int i = 0; i < 16; i++) {
                bytes[i] = (byte) Integer.parseInt(text.substring(i * 2, i * 2 + 2), 16);
            }
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        }
        try {
            byte[] bytes = text.indexOf('-') >= 0 || text.indexOf('_') >= 0
                    ? Base64.getUrlDecoder().decode(text) : Base64.getDecoder().decode(text);
            if (bytes.length != 16) {
                return null;
            }
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static final class LicenseHttpException extends IOException {
        final int status;

        LicenseHttpException(int status) {
            super("License server returned HTTP " + status);
            this.status = status;
        }
    }

    /** POSTs a Widevine (or provision) request exactly as Kodi's license_key formats describe. */
    private static final class WidevineCallback implements MediaDrmCallback {
        private final String url;
        private final Map<String, String> headers;
        private final String bodyTemplate;
        private final String responseSpec;

        WidevineCallback(String url, Map<String, String> headers, String bodyTemplate,
                String responseSpec) {
            this.url = url;
            this.headers = headers;
            this.bodyTemplate = bodyTemplate;
            this.responseSpec = responseSpec;
        }

        @Override
        public MediaDrmCallback.Response executeKeyRequest(UUID uuid, ExoMediaDrm.KeyRequest request)
                throws MediaDrmCallbackException {
            String target = url.isEmpty() ? request.getLicenseServerUrl() : url;
            if (target == null || target.isEmpty()) {
                target = url;
            }
            byte[] body = buildBody(request.getData());
            Log.i(TAG, "license request host=" + host(target) + " bytes=" + body.length);
            DataSpec spec = new DataSpec.Builder()
                    .setUri(target)
                    .setHttpMethod(DataSpec.HTTP_METHOD_POST)
                    .setHttpBody(body)
                    .setFlags(DataSpec.FLAG_ALLOW_GZIP)
                    .build();
            try {
                byte[] response = post(spec, headers);
                Log.i(TAG, "license response host=" + host(target) + " bytes=" + response.length);
                return new MediaDrmCallback.Response(decodeResponse(response, responseSpec));
            } catch (IOException e) {
                Log.w(TAG, "license failed host=" + host(target)
                        + " status=" + (e instanceof LicenseHttpException ? ((LicenseHttpException) e).status : 0)
                        + " causes=" + causeClasses(e));
                throw new MediaDrmCallbackException(spec, Uri.parse(target),
                        Collections.emptyMap(), 0, e);
            }
        }

        @Override
        public MediaDrmCallback.Response executeProvisionRequest(UUID uuid,
                ExoMediaDrm.ProvisionRequest request) throws MediaDrmCallbackException {
            String target = request.getDefaultUrl();
            if (target == null || target.isEmpty()) {
                target = url;
            }
            // Media3's Widevine provisioning endpoint expects the signed request in JSON.
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            write(body, "{\"signedRequest\":\"");
            byte[] data = request.getData();
            body.write(data, 0, data.length);
            write(body, "\"}");
            // Google's provisioning server, not the provider's: none of the licence headers go there.
            Map<String, String> provisionHeaders = new LinkedHashMap<>();
            provisionHeaders.put("Content-Type", "application/json");
            DataSpec spec = new DataSpec.Builder()
                    .setUri(target)
                    .setHttpMethod(DataSpec.HTTP_METHOD_POST)
                    .setHttpBody(body.toByteArray())
                    .setFlags(DataSpec.FLAG_ALLOW_GZIP)
                    .build();
            try {
                byte[] response = post(spec, provisionHeaders);
                Log.i(TAG, "provision response host=" + host(target) + " bytes=" + response.length);
                return new MediaDrmCallback.Response(response);
            } catch (IOException e) {
                Log.w(TAG, "provision failed host=" + host(target)
                        + " status=" + (e instanceof LicenseHttpException ? ((LicenseHttpException) e).status : 0)
                        + " causes=" + causeClasses(e));
                throw new MediaDrmCallbackException(spec, Uri.parse(target),
                        Collections.emptyMap(), 0, e);
            }
        }

        /** Kodi body placeholders: R{SSM} raw, b{SSM} base64, B{SSM} URL-encoded base64. */
        private byte[] buildBody(byte[] challenge) {
            if (bodyTemplate == null || bodyTemplate.isEmpty()) {
                return challenge;
            }
            String base64 = Base64.getEncoder().encodeToString(challenge);
            String encoded;
            try {
                encoded = URLEncoder.encode(base64, "UTF-8");
            } catch (UnsupportedEncodingException e) {
                throw new IllegalStateException(e);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int i = 0;
            int length = bodyTemplate.length();
            while (i < length) {
                if (bodyTemplate.startsWith("R{SSM}", i)) {
                    out.write(challenge, 0, challenge.length);
                    i += 6;
                } else if (bodyTemplate.startsWith("b{SSM}", i)) {
                    write(out, base64);
                    i += 6;
                } else if (bodyTemplate.startsWith("B{SSM}", i)) {
                    write(out, encoded);
                    i += 6;
                } else if (bodyTemplate.startsWith("{SID}", i)) {
                    i += 5;
                } else if (bodyTemplate.startsWith("{KID}", i)) {
                    i += 5;
                } else {
                    int next = bodyTemplate.indexOf('{', i + 1);
                    int end = next < 0 ? length : next;
                    write(out, bodyTemplate.substring(i, end));
                    i = end;
                }
            }
            return out.toByteArray();
        }

        private static void write(ByteArrayOutputStream out, String text) {
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            out.write(bytes, 0, bytes.length);
        }
    }

    private static byte[] post(DataSpec spec, Map<String, String> headers) throws IOException {
        DataSource source = httpFactory(headers).createDataSource();
        try {
            source.open(spec);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[16 * 1024];
            int read;
            while ((read = source.read(buffer, 0, buffer.length)) != -1) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        } catch (HttpDataSource.InvalidResponseCodeException e) {
            Log.w(TAG, "license HTTP " + e.responseCode + " host=" + host(spec.uri.toString()));
            throw new LicenseHttpException(e.responseCode);
        } finally {
            try {
                source.close();
            } catch (IOException ignored) {
                // already closed or never opened
            }
        }
    }

    /**
     * License response formats: empty raw bytes, B base64 of the whole body, J<path> JSON field as
     * text, JB<path> JSON field as base64. Path segments are dot separated, with optional [n].
     */
    static byte[] decodeResponse(byte[] body, String spec) throws IOException {
        String format = spec == null ? "" : spec.trim();
        if (format.isEmpty()) {
            return body;
        }
        if (format.equals("B")) {
            try {
                return Base64.getMimeDecoder().decode(body);
            } catch (IllegalArgumentException e) {
                throw new IOException("License response is not base64", e);
            }
        }
        if (format.startsWith("J")) {
            boolean base64 = format.startsWith("JB");
            String path = format.substring(base64 ? 2 : 1);
            try {
                Object value = jsonPath(new JSONObject(new String(body, StandardCharsets.UTF_8)), path);
                String text = value == null || value == JSONObject.NULL ? "" : String.valueOf(value);
                if (base64) {
                    return Base64.getMimeDecoder().decode(text.trim());
                }
                return text.getBytes(StandardCharsets.UTF_8);
            } catch (JSONException | IllegalArgumentException e) {
                throw new IOException("License response can't be read from JSON path " + path, e);
            }
        }
        throw new IOException("Unknown license response format");
    }

    private static Object jsonPath(Object root, String path) throws JSONException {
        Object current = root;
        for (String token : path.split("\\.")) {
            String name = token;
            int bracket = token.indexOf('[');
            if (bracket >= 0) {
                name = token.substring(0, bracket);
                int close = token.indexOf(']', bracket);
                int index = Integer.parseInt(token.substring(bracket + 1, close));
                if (!name.isEmpty()) {
                    current = ((JSONObject) current).get(name);
                }
                current = ((JSONArray) current).get(index);
            } else if (current instanceof JSONArray) {
                current = ((JSONArray) current).get(Integer.parseInt(name));
            } else {
                current = ((JSONObject) current).get(name);
            }
        }
        return current;
    }

    private static boolean hasCause(Throwable error, Class<?> type) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (int depth = 0; error != null && depth < 16 && seen.add(error); depth++, error = error.getCause()) {
            if (type.isInstance(error)) {
                return true;
            }
        }
        return false;
    }

    private static int httpStatus(Throwable error) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (int depth = 0; error != null && depth < 16 && seen.add(error); depth++, error = error.getCause()) {
            if (error instanceof HttpDataSource.InvalidResponseCodeException) {
                return ((HttpDataSource.InvalidResponseCodeException) error).responseCode;
            }
            if (error instanceof LicenseHttpException) {
                return ((LicenseHttpException) error).status;
            }
        }
        return 0;
    }

    /** Maps a PlaybackException to the card's title, detail and whether MediaPlayer should get a turn. */
    static Engine.Failure failureFor(PlaybackException error) {
        int code = error.errorCode;
        int status = httpStatus(error);
        if (code >= 6000 && code < 7000) {
            if (status > 0) {
                return new Engine.Failure(
                        "The license server refused (HTTP " + status + ")",
                        httpAdvice(status), true, false, true);
            }
            if (code == PlaybackException.ERROR_CODE_DRM_SCHEME_UNSUPPORTED) {
                return new Engine.Failure("This TV doesn't support this channel's DRM",
                        "Its DRM system is not available on this TV. Kodi may play it.", true, false, true);
            }
            if (code == PlaybackException.ERROR_CODE_DRM_PROVISIONING_FAILED) {
                return new Engine.Failure("The license server refused",
                        "DRM setup with the license server failed.", true, false, true);
            }
            if (code == PlaybackException.ERROR_CODE_DRM_DEVICE_REVOKED) {
                return new Engine.Failure("This TV's DRM was revoked",
                        "The device can't unlock this channel.", true, false, true);
            }
            if (code == PlaybackException.ERROR_CODE_DRM_CONTENT_ERROR) {
                return new Engine.Failure("The channel's DRM content is invalid",
                        "The stream's DRM information can't be read.", true, false, true);
            }
            return new Engine.Failure("The license server refused",
                    "DRM couldn't unlock this channel.", true, false, true);
        }
        if (status > 0) {
            return httpFailure(status);
        }
        if (code >= 3000 && code < 4000) {
            String detail = code == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED
                    || code == PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED
                    ? "Its playlist or manifest can't be read." : "The stream's format can't be read.";
            return new Engine.Failure("This stream's format is not supported",
                    detail, true, true);
        }
        if (code >= 4000 && code < 6000) {
            String detail = code == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED
                    || code == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES
                    ? "The stream uses a video or audio format this TV can't decode."
                    : "The TV's video or audio decoder failed.";
            return new Engine.Failure("This TV can't decode it", detail, true, true);
        }
        if (code == PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED) {
            return new Engine.Failure("The stream address is blocked",
                    "Android doesn't allow plain HTTP for this stream.", true, false);
        }
        if (code == PlaybackException.ERROR_CODE_TIMEOUT
                || code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT) {
            return new Engine.Failure("The stream timed out",
                    "The server didn't answer in time.", false, false);
        }
        if (code >= 2000 && code < 3000) {
            return new Engine.Failure("The stream didn't load",
                    code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
                            ? "Couldn't connect to the server." : "The server didn't send the stream.",
                    false, false);
        }
        return new Engine.Failure("Couldn't play this channel",
                "TV Home's player couldn't open the stream.", true, false);
    }

    private static Engine.Failure httpFailure(int status) {
        if (status == 401 || status == 403) {
            return new Engine.Failure("Couldn't play: HTTP " + status,
                    "Try another User-Agent in Settings.", true, false);
        }
        if (status == 404 || status == 410) {
            return new Engine.Failure("Couldn't play: HTTP " + status,
                    "The channel may be offline, or the playlist needs a refresh.", true, false);
        }
        return new Engine.Failure("Couldn't play: HTTP " + status,
                httpAdvice(status), true, false);
    }

    /** Plain-language advice for an HTTP status, shared with the activity's probe. */
    static String httpAdvice(int code) {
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

    private static String trackKey(Format format) {
        return text(format.language).toLowerCase(Locale.ROOT) + "|"
                + text(format.label).toLowerCase(Locale.ROOT) + "|"
                + format.roleFlags + "|" + format.channelCount;
    }

    private static String trackLabel(Format format) {
        String label = text(format.label);
        if (!label.isEmpty()) {
            return label;
        }
        if (format.channelCount == 6) {
            return "5.1";
        }
        if (format.channelCount == 8) {
            return "7.1";
        }
        return "";
    }

    private static String host(String url) {
        try {
            String host = Uri.parse(url).getHost();
            return host == null || host.isEmpty() ? "unknown" : host;
        } catch (RuntimeException e) {
            return "unknown";
        }
    }

    private static String causeClasses(Throwable error) {
        StringBuilder out = new StringBuilder();
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (int depth = 0; error != null && depth < 8 && seen.add(error); depth++, error = error.getCause()) {
            if (out.length() > 0) {
                out.append('<');
            }
            out.append(error.getClass().getSimpleName());
        }
        return out.length() == 0 ? "none" : out.toString();
    }

    private static String text(String value) {
        return value == null ? "" : value;
    }

    private static final class TrackCandidate {
        Format format;
        TrackGroup group;
        int index;
        int bitrate;
        boolean selected;

        TrackCandidate(Format format, TrackGroup group, int index, boolean selected) {
            this.format = format;
            this.group = group;
            this.index = index;
            this.bitrate = bitrate(format);
            this.selected = selected;
        }

        void consider(Format other, TrackGroup otherGroup, int otherIndex, boolean otherSelected) {
            selected |= otherSelected;
            int otherBitrate = bitrate(other);
            if (otherBitrate > bitrate) {
                format = other;
                group = otherGroup;
                index = otherIndex;
                bitrate = otherBitrate;
            }
        }

        private static int bitrate(Format format) {
            return Math.max(format.bitrate, Math.max(format.averageBitrate, format.peakBitrate));
        }
    }

    private static final class TrackRef {
        final TrackGroup group;
        final int index;

        TrackRef(TrackGroup group, int index) {
            this.group = group;
            this.index = index;
        }
    }
}
