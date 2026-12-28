package dev.abotmaker.ramblerenhancements;

import android.content.Context;
import android.os.SystemClock;
import android.util.Base64;

import dev.abotmaker.ramblerenhancements.RamblerWritingToolsByokClient.CallResult;
import dev.abotmaker.ramblerenhancements.RamblerWritingToolsByokClient.HttpResponse;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Asks Gemini to transcribe one recording. Uses the Gemini key saved for the AI service. The key
 * goes only into a request header, and neither it nor the words are ever logged.
 */
final class RamblerGeminiTranscribeClient {
    /** Gemini takes 20 MB per request, and base64 adds a third. */
    static final int MAX_AUDIO_BYTES = 14 * 1024 * 1024;

    private static final int CONNECT_TIMEOUT_MS = 8_000;
    private static final int TEST_TIMEOUT_MS = 15_000;
    private static final String REFUSED = "Refused";
    private static final String INCOMPLETE = "Incomplete response";
    private static final int MAX_RESPONSE_BYTES = 2 * 1024 * 1024;

    interface Transport {
        /** Sends a POST, or a GET when there is no body. */
        HttpResponse send(String url, String apiKey, byte[] body, int readTimeoutMs)
                throws Exception;
    }

    private static volatile Transport transport = RamblerGeminiTranscribeClient::sendViaHttp;

    private RamblerGeminiTranscribeClient() {
    }

    static void setTransportForTesting(Transport override) {
        transport = override == null ? RamblerGeminiTranscribeClient::sendViaHttp : override;
    }

    /** The saved Gemini keys in the order to try them. Empty when there are none. */
    static List<String> readKeys(Context context) {
        List<String> keys = new ArrayList<>();
        String first = RamblerWritingToolsByokClient.readProviderApiKey(
                context, RamblerWritingToolsByokClient.PRESET_ID_GEMINI);
        if (first != null && !first.trim().isEmpty()) {
            keys.add(first.trim());
        }
        for (String extra : RamblerWritingToolsByokClient.readExtraKeys(
                context, RamblerWritingToolsByokClient.PRESET_ID_GEMINI)) {
            if (!extra.isEmpty() && !keys.contains(extra)) {
                keys.add(extra);
            }
        }
        return keys;
    }

    static CallResult transcribe(
            List<String> keys, String model, byte[] oggOpus, List<String> vocabulary) {
        return transcribe(keys, model, oggOpus, vocabulary, Collections.<String>emptyList());
    }

    /** Without {@code languageCodes}, Gemini finds out the language by itself. */
    static CallResult transcribe(
            List<String> keys, String model, byte[] oggOpus,
            List<String> vocabulary, List<String> languageCodes) {
        if (oggOpus.length > MAX_AUDIO_BYTES) {
            return CallResult.fail("Recording too long", 413, 0);
        }
        byte[] body;
        try {
            body = requestJson(oggOpus, vocabulary, languageCodes).getBytes(StandardCharsets.UTF_8);
        } catch (JSONException impossible) {
            return CallResult.fail("JSONException", 0, 0);
        }
        return call(keys, modelUrl(model) + ":generateContent", body,
                timeoutMs(oggOpus.length), true);
    }

    /** Checks the key and the model without sending any sound. */
    static CallResult testConnection(List<String> keys, String model) {
        return call(keys, modelUrl(model), null, TEST_TIMEOUT_MS, false);
    }

    private static CallResult call(
            List<String> keys, String url, byte[] body, int timeoutMs, boolean wantsText) {
        long start = SystemClock.elapsedRealtime();
        CallResult result = CallResult.fail("API key missing", 401, 0);
        for (String key : keys) {
            result = callOnce(key, url, body, timeoutMs, wantsText, start);
            if (result.success) {
                return result;
            }
            RamblerByokError.Kind kind = RamblerByokError.classify(result);
            if (kind != RamblerByokError.Kind.BAD_KEY
                    && kind != RamblerByokError.Kind.RATE_LIMIT) {
                return result;
            }
        }
        return result;
    }

    private static CallResult callOnce(
            String key, String url, byte[] body, int timeoutMs, boolean wantsText, long start) {
        try {
            HttpResponse response = transport.send(url, key, body, timeoutMs);
            long elapsed = SystemClock.elapsedRealtime() - start;
            if (response.statusCode < 200 || response.statusCode >= 300) {
                return CallResult.fail(
                        "HTTP " + response.statusCode + ": "
                                + RamblerWritingToolsByokClient.extractErrorMessage(response.body),
                        response.statusCode,
                        elapsed);
            }
            String text = wantsText ? parseTranscript(response.body) : "";
            if (wantsText && wasStopped(response.body)) {
                // Part of the words must not stand in for all of them.
                return CallResult.fail(
                        text.isEmpty() ? REFUSED : INCOMPLETE, response.statusCode, elapsed);
            }
            return wantsText && text.isEmpty()
                    ? CallResult.fail("Empty response", response.statusCode, elapsed)
                    : CallResult.ok(text, response.statusCode, elapsed);
        } catch (Throwable err) {
            // The class name comes first: RamblerByokError tells offline from slow by it.
            return CallResult.fail(
                    err.getClass().getSimpleName() + ": " + err.getMessage(),
                    0,
                    SystemClock.elapsedRealtime() - start);
        }
    }

    static String modelUrl(String model) {
        return RamblerWritingToolsByokClient.DEFAULT_GEMINI_BASE_URL + "/models/"
                + RamblerGeminiTranscriptSettings.normalizeModel(model);
    }

    static int timeoutMs(int audioBytes) {
        return Math.min(60_000, 15_000 + audioBytes / (64 * 1024) * 1_000);
    }

    static String requestJson(
            byte[] oggOpus, List<String> vocabulary, List<String> languageCodes)
            throws JSONException {
        JSONObject audio = new JSONObject()
                .put("mimeType", "audio/ogg")
                .put("data", Base64.encodeToString(oggOpus, Base64.NO_WRAP));
        JSONObject options = new JSONObject().put("mode", "SMART");
        JSONArray words = new JSONArray();
        for (String word : vocabulary == null
                ? Collections.<String>emptyList() : vocabulary) {
            if (words.length() >= RamblerGeminiVocabulary.MAX_TERMS) {
                break;
            }
            if (word != null && !word.trim().isEmpty()) {
                words.put(word.trim());
            }
        }
        if (words.length() > 0) {
            options.put("customVocabulary", words);
        }
        if (!languageCodes.isEmpty()) {
            options.put("languageCodes", new JSONArray(languageCodes));
        }
        return new JSONObject()
                .put("contents", new JSONArray().put(new JSONObject()
                        .put("role", "user")
                        .put("parts", new JSONArray().put(
                                new JSONObject().put("inlineData", audio)))))
                .put("generationConfig", new JSONObject().put("audioTranscriptionConfig", options))
                .toString();
    }

    /** True when Gemini answered but would not write the recording down. */
    static boolean isRefusal(CallResult result) {
        return !result.success && REFUSED.equals(result.errorSummary);
    }

    /** True when Gemini wrote down only a part of the recording. */
    static boolean isIncomplete(CallResult result) {
        return !result.success && INCOMPLETE.equals(result.errorSummary);
    }

    /** True when a response was blocked or ended for another reason than being complete. */
    private static boolean wasStopped(String body) throws JSONException {
        JSONObject response = new JSONObject(body);
        JSONObject feedback = response.optJSONObject("promptFeedback");
        if (feedback != null && !feedback.optString("blockReason", "").isEmpty()) {
            return true;
        }
        JSONArray candidates = response.optJSONArray("candidates");
        JSONObject first = candidates == null ? null : candidates.optJSONObject(0);
        String reason = first == null ? "" : first.optString("finishReason", "");
        return !reason.isEmpty() && !"STOP".equals(reason);
    }

    /** The words in a response. Empty when Gemini heard none or refused. */
    static String parseTranscript(String body) throws JSONException {
        JSONArray candidates = new JSONObject(body).optJSONArray("candidates");
        JSONObject first = candidates == null ? null : candidates.optJSONObject(0);
        JSONObject content = first == null ? null : first.optJSONObject("content");
        JSONArray parts = content == null ? null : content.optJSONArray("parts");
        StringBuilder text = new StringBuilder();
        for (int i = 0; parts != null && i < parts.length(); i++) {
            JSONObject part = parts.optJSONObject(i);
            if (part == null || part.optBoolean("thought", false)) {
                continue;
            }
            JSONObject transcription = part.optJSONObject("audioTranscription");
            String piece = transcription == null
                    ? part.optString("text", "")
                    : transcription.optString("text", "");
            piece = piece.trim();
            if (!piece.isEmpty()) {
                text.append(text.length() == 0 ? "" : " ").append(piece);
            }
        }
        return text.toString();
    }

    private static HttpResponse sendViaHttp(
            String url, String apiKey, byte[] body, int readTimeoutMs) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        try {
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(readTimeoutMs);
            // A redirect would carry the key to another address.
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("x-goog-api-key", apiKey);
            connection.setRequestProperty("Accept", "application/json");
            if (body != null) {
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                connection.setFixedLengthStreamingMode(body.length);
                try (OutputStream out = connection.getOutputStream()) {
                    out.write(body);
                }
            }
            int code = connection.getResponseCode();
            try (InputStream in = code >= 200 && code < 300
                    ? connection.getInputStream()
                    : connection.getErrorStream()) {
                return new HttpResponse(code, readAll(in));
            }
        } finally {
            connection.disconnect();
        }
    }

    private static String readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8_192];
        int read;
        while (in != null && out.size() < MAX_RESPONSE_BYTES && (read = in.read(buffer)) > 0) {
            out.write(buffer, 0, read);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
