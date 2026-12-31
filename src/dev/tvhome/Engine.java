package dev.tvhome;

import java.util.List;

/**
 * What IptvPlayerActivity needs from a playback engine: ExoEngine or the MediaPlayer
 * fallback, with its tracks, position and failures.
 */
interface Engine {
    int AUDIO = 1, TEXT = 2;
    int QUALITY_AUTO = 0, QUALITY_1080P = 1, QUALITY_720P = 2, QUALITY_480P = 3;

    interface Listener {
        void onEnginePrepared(Engine engine);

        void onEngineFirstFrame(Engine engine);

        void onEngineBuffering(Engine engine, boolean buffering);

        void onEngineError(Engine engine, Failure failure);

        void onEngineEnded(Engine engine);

        void onEngineVideoSize(Engine engine, int width, int height);

        void onEngineTracks(Engine engine);

        void onEngineSubtitle(Engine engine, String text);
    }

    final class Track {
        final int type;
        final String language;
        final String label;
        final boolean selected;
        final Object tag;

        Track(int type, String language, String label, boolean selected, Object tag) {
            this.type = type;
            this.language = language == null ? "" : language;
            this.label = label == null ? "" : label;
            this.selected = selected;
            this.tag = tag;
        }
    }

    final class Failure {
        final String title;
        final String detail;
        final boolean certain;
        final boolean fallback;
        final boolean skipProbe;

        Failure(String title, String detail, boolean certain, boolean fallback) {
            this(title, detail, certain, fallback, false);
        }

        Failure(String title, String detail, boolean certain, boolean fallback, boolean skipProbe) {
            this.title = title;
            this.detail = detail;
            this.certain = certain;
            this.fallback = fallback;
            this.skipProbe = skipProbe;
        }
    }

    void start();

    void release();

    boolean releaseOnMainThread();

    void detachSurface();

    void setVolume(float volume);

    boolean isPlaying();

    boolean isPaused();

    void pause();

    void play();

    long position();

    long duration();

    boolean isLive();

    void seekTo(long positionMs);

    void setSpeed(float speed);

    List<Track> tracks(int type);

    void selectTrack(int type, Track track);

    /** True when the engine can cap video quality (the ExoPlayer engine, not the MediaPlayer fallback). */
    default boolean supportsQuality() {
        return false;
    }

    /** Caps the video track height; QUALITY_AUTO lets the engine pick. */
    default void setQuality(int quality) {
    }

    /** Prefers audio in this language (a Track's language), for a new engine after a reconnect. */
    default void setPreferredAudio(String language) {
    }
}
