package dev.tvhome;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The voice pipeline's text and audio arithmetic, kept free of Android classes so it can be checked
 * with plain javac on a computer: which script a reply is written in, where to cut it for the cloud
 * voice, which transcripts are speech-to-text noise, speech detection on 100 ms microphone chunks,
 * and where to cut a long recording.
 */
final class VoiceText {

    /** Level (0..1, see level()) a chunk needs to count as sound at all, about -53 dBFS. */
    static final float MIN_LEVEL = 0.15f;

    /** What Whisper and friends write for silence, music or TV in the background. */
    private static final Set<String> NOISE = Set.of("you", "thank you", "thanks", "thank you very much",
            "thank you so much", "thanks for watching", "thank you for watching",
            "thank you so much for watching", "thanks for watching bye", "please subscribe", "subscribe",
            "like and subscribe", "bye", "bye bye", "subtitles by the amara org community",
            "ご視聴ありがとうございました");

    private VoiceText() {
    }

    /**
     * "ta", "hi", ... for the Indic script with the most letters in text, or null for Latin-only text.
     * Two letters are enough: a Tamil voice reads the English words of a Tanglish reply well, while an
     * English voice skips the Tamil ones.
     */
    static String scriptLanguage(String text) {
        if (text == null) {
            return null;
        }
        Map<Character.UnicodeScript, Integer> counts = new EnumMap<>(Character.UnicodeScript.class);
        int letters = 0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isLetter(cp)) {
                letters++;
                counts.merge(Character.UnicodeScript.of(cp), 1, Integer::sum);
            }
        }
        String best = null;
        int max = 0;
        for (Map.Entry<Character.UnicodeScript, Integer> e : counts.entrySet()) {
            String language = language(e.getKey());
            if (language != null && e.getValue() > max) {
                best = language;
                max = e.getValue();
            }
        }
        return max >= 2 || max > 0 && max == letters ? best : null;
    }

    private static String language(Character.UnicodeScript script) {
        switch (script) {
            case TAMIL: return "ta";
            case DEVANAGARI: return "hi";
            case TELUGU: return "te";
            case KANNADA: return "kn";
            case MALAYALAM: return "ml";
            case BENGALI: return "bn";
            case GUJARATI: return "gu";
            case GURMUKHI: return "pa";
            case ORIYA: return "or";
            default: return null;
        }
    }

    /** text as it should be read aloud: no markdown marks, links or emoji, spaces collapsed. */
    static String speakable(String text) {
        if (text == null) {
            return "";
        }
        String flat = text.replaceAll("https?://\\S+", " ").replaceAll("[*_`#>|~]+", " ");
        StringBuilder out = new StringBuilder(flat.length());
        for (int i = 0; i < flat.length(); ) {
            int cp = flat.codePointAt(i);
            i += Character.charCount(cp);
            boolean emoji = Character.getType(cp) == Character.OTHER_SYMBOL && cp != 0xB0
                    || cp == 0xFE0F || cp >= 0x1F3FB && cp <= 0x1F3FF;
            if (!emoji) {
                out.appendCodePoint(cp);
            }
        }
        return out.toString().replaceAll("\\s+", " ").trim();
    }

    /**
     * text cut for speech: whole sentences packed up to firstMax characters for the first piece, so
     * it comes back from the cloud voice quickly, then up to max for the rest. A sentence longer than
     * the limit is cut at a comma, else at a space.
     */
    static List<String> sentences(String text, int firstMax, int max) {
        List<String> pieces = new ArrayList<>();
        String flat = text == null ? "" : text.trim();
        if (flat.isEmpty()) {
            return pieces;
        }
        List<String> sentences = new ArrayList<>();
        for (String line : flat.split("\\s*\\n+\\s*")) {
            for (String sentence : line.split("(?<=[.!?।॥])\\s+")) {
                String s = sentence.trim();
                if (!s.isEmpty()) {
                    sentences.add(s);
                }
            }
        }
        StringBuilder piece = new StringBuilder();
        for (String sentence : sentences) {
            String rest = sentence;
            while (!rest.isEmpty()) {
                int limit = pieces.isEmpty() ? firstMax : max;
                int room = piece.length() == 0 ? limit : limit - piece.length() - 1;
                if (rest.length() <= room) {
                    if (piece.length() > 0) {
                        piece.append(' ');
                    }
                    piece.append(rest);
                    rest = "";
                } else if (piece.length() > 0) {
                    pieces.add(piece.toString());
                    piece.setLength(0);
                } else {
                    int cut = cutPoint(rest, limit);
                    pieces.add(rest.substring(0, cut).trim());
                    rest = rest.substring(cut).trim();
                }
            }
        }
        if (piece.length() > 0) {
            pieces.add(piece.toString());
        }
        return pieces;
    }

    /** Where to break text that is longer than limit: after a comma, else at a space, never inside a pair. */
    private static int cutPoint(String text, int limit) {
        int comma = Math.max(text.lastIndexOf(", ", limit - 1), text.lastIndexOf("; ", limit - 1));
        if (comma >= limit / 2) {
            return comma + 1;
        }
        int space = text.lastIndexOf(' ', limit);
        if (space >= limit / 3) {
            return space;
        }
        int cut = Math.min(limit, text.length());
        return cut < text.length() && Character.isLowSurrogate(text.charAt(cut)) ? cut - 1 : cut;
    }

    /** True for transcripts made up from silence or background sound, or with no words at all. */
    static boolean isNoise(String text) {
        if (text == null) {
            return true;
        }
        String flat = text.toLowerCase(Locale.ROOT).replaceAll("[\\p{P}\\p{S}\\s]+", " ").trim();
        return flat.isEmpty() || NOISE.contains(flat);
    }

    /** Loudness of 16-bit little-endian mono samples on a soft log scale: about -60 dBFS is 0, -15 is 1. */
    static float level(byte[] pcm, int offset, int length) {
        long sum = 0;
        int samples = length / 2;
        for (int i = offset; i + 1 < offset + length; i += 2) {
            int sample = (short) ((pcm[i] & 0xff) | (pcm[i + 1] << 8));
            sum += (long) sample * sample;
        }
        if (samples == 0) {
            return 0f;
        }
        double rms = Math.sqrt(sum / (double) samples);
        double db = 20 * Math.log10(Math.max(rms, 1) / 32768.0);
        return (float) Math.max(0, Math.min(1, (db + 60) / 45));
    }

    /** Windows of window bytes between from and to whose level reaches MIN_LEVEL. */
    static int loudWindows(byte[] pcm, int from, int to, int window) {
        int loud = 0;
        for (int at = from; at + window <= to; at += window) {
            if (level(pcm, at, window) >= MIN_LEVEL) {
                loud++;
            }
        }
        return loud;
    }

    /**
     * Boundaries that cut the first length bytes of pcm into pieces of about maxBytes or less: n
     * near-equal pieces, each cut moved to the quietest window within slack bytes of its target so a
     * word isn't split. Starts with 0 and ends with length; no piece is longer than
     * maxBytes + 2 * slack + window.
     */
    static int[] cuts(byte[] pcm, int length, int maxBytes, int window, int slack) {
        int n = Math.max(1, (length + maxBytes - 1) / maxBytes);
        int[] cuts = new int[n + 1];
        cuts[n] = length;
        int step = Math.max(2, window / 2) & ~1;
        for (int i = 1; i < n; i++) {
            int target = (int) ((long) length * i / n) & ~1;
            int from = Math.max(cuts[i - 1] + window, target - slack) & ~1;
            int to = Math.min(length - window, target + slack);
            int best = target;
            float quietest = Float.MAX_VALUE;
            for (int at = from; at <= to; at += step) {
                float level = level(pcm, at, window);
                if (level < quietest) {
                    quietest = level;
                    best = at + window / 2 & ~1;
                }
            }
            cuts[i] = best;
        }
        return cuts;
    }

    /**
     * Speech detection on 100 ms chunks. The first chunks measure the room (TV bleed, a fan), and
     * speech has to be MARGIN louder than that; three loud chunks within half a second count as the
     * user speaking, so a click or a cough doesn't.
     */
    static final class Gate {
        /** About 9 dB on level()'s scale. */
        private static final float MARGIN = 0.2f;
        /** The threshold never goes above about -40 dBFS, so a loud room can't make speech unheard. */
        private static final float MAX_THRESHOLD = 0.45f;
        private static final int FLOOR_CHUNKS = 3;

        private final long[] loudAt = new long[3];
        /** The measuring chunks, judged once the threshold is known. */
        private final float[] firstLevels = new float[FLOOR_CHUNKS];
        private final long[] firstTimes = new long[FLOOR_CHUNKS];
        private int measured;
        private volatile float floor = -1f;
        private volatile float threshold = MIN_LEVEL;
        private volatile int loudChunks;

        /** Takes one chunk's level; true when it is loud enough to be speech. */
        boolean feed(float level, long now) {
            if (measured < FLOOR_CHUNKS) {
                firstLevels[measured] = level;
                firstTimes[measured] = now;
                floor = floor < 0 ? level : Math.min(floor, level);
                if (++measured < FLOOR_CHUNKS) {
                    return false;
                }
                threshold = Math.max(MIN_LEVEL, Math.min(MAX_THRESHOLD, floor + MARGIN));
                for (int i = 0; i < FLOOR_CHUNKS - 1; i++) {
                    if (firstLevels[i] >= threshold) {
                        loud(firstTimes[i]);
                    }
                }
            }
            if (level < threshold) {
                return false;
            }
            loud(now);
            return true;
        }

        private void loud(long now) {
            loudAt[0] = loudAt[1];
            loudAt[1] = loudAt[2];
            loudAt[2] = now;
            loudChunks++;
        }

        /** Three loud chunks within half a second. */
        boolean burst() {
            return loudChunks >= 3 && loudAt[2] - loudAt[0] <= 500;
        }

        int loudChunks() {
            return loudChunks;
        }

        /** The room's level, -1 until measured. */
        float floor() {
            return measured >= FLOOR_CHUNKS ? floor : -1f;
        }

        float threshold() {
            return threshold;
        }
    }
}
