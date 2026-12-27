package dev.tvhome;

import android.content.Context;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Sarvam Bulbul cloud voice. Returns a WAV clip for a short piece of a reply; the key is the shared
 * Sarvam API key kept in the assistant preferences (never in a settings backup). Short phrases that
 * repeat (progress lines, "Started a new chat.") are kept on disk, so they cost no credit or wait.
 */
final class SarvamTts {

    private static final String URL = "https://api.sarvam.ai/text-to-speech";
    /** Phrases up to this long are cached, at most CACHE_FILES of them, least recently used first out. */
    private static final int CACHE_CHARS = 100;
    private static final int CACHE_FILES = 64;

    /** A request Sarvam refused (status is the HTTP status), worded for a one-line notice. */
    static final class Failure extends IOException {
        final int status;

        Failure(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    /** A clip on disk; a kept one belongs to the phrase cache and must not be deleted after playing. */
    static final class Clip {
        final File file;
        final boolean kept;

        Clip(File file, boolean kept) {
            this.file = file;
            this.kept = kept;
        }

        /** Deletes the file unless the cache keeps it. */
        void discard() {
            if (!kept) {
                file.delete();
            }
        }
    }

    private SarvamTts() {
    }

    /** text as a WAV file, from the phrase cache when it was said before with the same voice. Blocking. */
    static Clip clip(Context c, String key, String text, String language, String speaker, String model,
            float speed, float pitch) throws IOException, JSONException {
        String clean = text == null ? "" : text.trim();
        String code = languageCode(language);
        String voice = speaker(speaker);
        String name = model(model);
        if (clean.length() > CACHE_CHARS) {
            byte[] wav = synthesize(key, clean, code, voice, name, speed, pitch);
            File file = new File(c.getCacheDir(), "voice-" + System.nanoTime() + ".wav");
            write(file, wav);
            return new Clip(file, false);
        }
        File dir = new File(c.getCacheDir(), "voice-cache");
        File file = new File(dir, sha1(name + "|" + voice + "|" + code + "|"
                + String.format(Locale.ROOT, "%.2f|%.2f|", speed, pitch) + clean) + ".wav");
        if (file.length() > 44) {
            file.setLastModified(System.currentTimeMillis());
            return new Clip(file, true);
        }
        byte[] wav = synthesize(key, clean, code, voice, name, speed, pitch);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            File temp = new File(c.getCacheDir(), "voice-" + System.nanoTime() + ".wav");
            write(temp, wav);
            return new Clip(temp, false);
        }
        File temp = new File(dir, file.getName() + "." + System.nanoTime() + ".tmp");
        write(temp, wav);
        if (!temp.renameTo(file)) {
            return new Clip(temp, false);
        }
        trimCache(dir);
        return new Clip(file, true);
    }

    /** The WAV bytes for text. Blocking. */
    static byte[] synthesize(String key, String text, String language, String speaker, String model,
            float speed, float pitch) throws IOException, JSONException {
        String clean = text == null ? "" : text.trim();
        if (clean.length() > 2500) {
            int cut = Character.isLowSurrogate(clean.charAt(2497)) ? 2496 : 2497;
            clean = clean.substring(0, cut) + "...";
        }
        JSONObject body = new JSONObject()
                .put("text", clean)
                .put("language_code", languageCode(language))
                .put("speaker", speaker(speaker))
                .put("model", model(model))
                .put("pace", Math.max(0.5, Math.min(2.0, speed)))
                .put("pitch", Math.max(-0.5, Math.min(0.5, pitch)))
                .put("speech_sample_rate", 22050);
        byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
        HttpURLConnection connection = (HttpURLConnection) new URL(URL).openConnection();
        try {
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(10000); // Sarvam takes 1 to 7 s; past 10 the TV voice beats silence
            connection.setRequestMethod("POST");
            connection.setRequestProperty("api-subscription-key", key);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("User-Agent", "TVHome/2.21 (Android)");
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(payload.length);
            try (OutputStream out = connection.getOutputStream()) {
                out.write(payload);
            }
            int status = connection.getResponseCode();
            InputStream in = status < 400 ? connection.getInputStream() : connection.getErrorStream();
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            if (in != null) {
                try (InputStream stream = in) {
                    byte[] buffer = new byte[4096];
                    for (int n; (n = stream.read(buffer)) != -1; ) {
                        bytes.write(buffer, 0, n);
                    }
                }
            }
            String reply = new String(bytes.toByteArray(), StandardCharsets.UTF_8);
            if (status >= 400) {
                throw failure(status, reply);
            }
            JSONArray audios = new JSONObject(reply).optJSONArray("audios");
            if (audios == null || audios.length() == 0) {
                throw new IOException("Sarvam TTS returned no audio");
            }
            List<byte[]> clips = new ArrayList<>();
            for (int i = 0; i < audios.length(); i++) {
                clips.add(Base64.decode(audios.optString(i), Base64.DEFAULT));
            }
            byte[] wav = join(clips);
            if (wav.length <= 44) {
                throw new IOException("Sarvam TTS returned an empty clip");
            }
            return wav;
        } finally {
            connection.disconnect();
        }
    }

    private static Failure failure(int status, String reply) {
        String detail = "";
        try {
            JSONObject error = new JSONObject(reply).optJSONObject("error");
            detail = error == null ? "" : error.optString("message");
        } catch (JSONException ignored) {
            detail = "";
        }
        if (detail.length() > 160) {
            detail = detail.substring(0, 157) + "...";
        }
        switch (status) {
            case 401:
            case 403:
                return new Failure(status, "Sarvam rejected the API key");
            case 402:
                return new Failure(status, "Sarvam says the account is out of credit");
            case 429:
                return new Failure(status, "Sarvam is rate limiting");
            default:
                return new Failure(status, "Sarvam voice failed: HTTP " + status
                        + (detail.isEmpty() ? "" : ", " + detail));
        }
    }

    /** The API returns a list of clips; one WAV with all their samples, in order. */
    private static byte[] join(List<byte[]> clips) throws IOException {
        if (clips.size() == 1) {
            return clips.get(0);
        }
        ByteArrayOutputStream pcm = new ByteArrayOutputStream();
        byte[] header = null;
        for (byte[] clip : clips) {
            int start = dataStart(clip);
            if (header == null) {
                header = Arrays.copyOf(clip, start);
            }
            pcm.write(clip, start, clip.length - start);
        }
        byte[] data = pcm.toByteArray();
        byte[] wav = Arrays.copyOf(header, header.length + data.length);
        System.arraycopy(data, 0, wav, header.length, data.length);
        putLe32(wav, 4, wav.length - 8);
        putLe32(wav, header.length - 4, data.length);
        return wav;
    }

    /** Where the samples start in a WAV file: after the "data" chunk header. */
    private static int dataStart(byte[] wav) throws IOException {
        int at = 12;
        while (at + 8 <= wav.length) {
            int size = (wav[at + 4] & 0xff) | (wav[at + 5] & 0xff) << 8 | (wav[at + 6] & 0xff) << 16
                    | (wav[at + 7] & 0xff) << 24;
            if (wav[at] == 'd' && wav[at + 1] == 'a' && wav[at + 2] == 't' && wav[at + 3] == 'a') {
                return at + 8;
            }
            if (size < 0) {
                break;
            }
            at += 8 + size + (size & 1);
        }
        throw new IOException("Sarvam TTS returned audio that isn't WAV");
    }

    private static void putLe32(byte[] bytes, int at, int value) {
        bytes[at] = (byte) value;
        bytes[at + 1] = (byte) (value >> 8);
        bytes[at + 2] = (byte) (value >> 16);
        bytes[at + 3] = (byte) (value >> 24);
    }

    private static void write(File file, byte[] bytes) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(bytes);
        }
    }

    /** Keeps the newest CACHE_FILES clips. */
    private static synchronized void trimCache(File dir) {
        File[] files = dir.listFiles((d, name) -> name.endsWith(".wav"));
        if (files == null || files.length <= CACHE_FILES) {
            return;
        }
        Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        for (int i = CACHE_FILES; i < files.length; i++) {
            files[i].delete();
        }
    }

    private static String sha1(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(String.format(Locale.ROOT, "%02x", b));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(text.hashCode());
        }
    }

    private static String speaker(String speaker) {
        return speaker == null || speaker.isEmpty() ? "meenakshi_ta_narration" : speaker;
    }

    private static String model(String model) {
        return model == null || model.isEmpty() ? "bulbul:v4-flash" : model;
    }

    /** Bulbul supports 11 Indian language codes; English variants use en-IN. */
    static String languageCode(String tag) {
        Locale locale = tag == null || tag.isEmpty() ? Locale.getDefault() : Locale.forLanguageTag(tag);
        switch (locale.getLanguage()) {
            case "bn": return "bn-IN";
            case "gu": return "gu-IN";
            case "hi": return "hi-IN";
            case "kn": return "kn-IN";
            case "ml": return "ml-IN";
            case "mr": return "mr-IN";
            case "or":
            case "od": return "od-IN";
            case "pa": return "pa-IN";
            case "ta": return "ta-IN";
            case "te": return "te-IN";
            default: return "en-IN";
        }
    }
}
