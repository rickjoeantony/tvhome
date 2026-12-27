package dev.tvhome;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Sarvam Bulbul cloud voice. Returns a WAV clip for a short reply; the key is the shared Sarvam
 * API key kept in the assistant preferences (never in a settings backup).
 */
final class SarvamTts {

    private static final String URL = "https://api.sarvam.ai/text-to-speech";

    private SarvamTts() {
    }

    static byte[] synthesize(String key, String text, String language, String speaker, String model,
            float speed, float pitch) throws IOException, JSONException {
        String clean = text == null ? "" : text.trim();
        if (clean.length() > 2500) {
            clean = clean.substring(0, 2497).replaceAll("\\s+\\S*$", "") + "...";
        }
        JSONObject body = new JSONObject()
                .put("text", clean)
                .put("language_code", languageCode(language))
                .put("speaker", speaker == null || speaker.isEmpty() ? "meenakshi_ta_narration" : speaker)
                .put("model", model == null || model.isEmpty() ? "bulbul:v4-flash" : model)
                .put("pace", Math.max(0.5, Math.min(2.0, speed)))
                .put("pitch", Math.max(-0.5, Math.min(0.5, pitch)))
                .put("speech_sample_rate", 22050);
        byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
        HttpURLConnection connection = (HttpURLConnection) new URL(URL).openConnection();
        connection.setConnectTimeout(15000);
        connection.setReadTimeout(30000);
        connection.setRequestMethod("POST");
        connection.setRequestProperty("api-subscription-key", key);
        connection.setRequestProperty("Content-Type", "application/json");
        connection.setRequestProperty("Accept", "application/json");
        connection.setRequestProperty("User-Agent", "TVHome/2.20 (Android)");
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
            String detail = "";
            try {
                JSONObject error = new JSONObject(reply).optJSONObject("error");
                detail = error == null ? "" : error.optString("message");
            } catch (JSONException ignored) {
                detail = "";
            }
            throw new IOException("Sarvam TTS HTTP " + status + (detail.isEmpty() ? "" : ": " + detail));
        }
        JSONArray audios = new JSONObject(reply).optJSONArray("audios");
        if (audios == null || audios.length() == 0) {
            throw new IOException("Sarvam TTS returned no audio");
        }
        byte[] wav = Base64.decode(audios.optString(0), Base64.DEFAULT);
        if (wav.length < 44) {
            throw new IOException("Sarvam TTS returned an empty clip");
        }
        return wav;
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
            case "or": return "od-IN";
            case "pa": return "pa-IN";
            case "ta": return "ta-IN";
            case "te": return "te-IN";
            default: return "en-IN";
        }
    }
}
