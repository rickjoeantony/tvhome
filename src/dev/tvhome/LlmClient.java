package dev.tvhome;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Talks to the LLM the user picked in Settings: Claude-compatible (/v1/messages), OpenAI-compatible
 * (/chat/completions), OpenRouter, Kilo Code or OpenCode, behind one provider-neutral conversation
 * model.
 *
 * Models that turn down tools or images are asked again without them, and remembered for the rest
 * of the process: tools then go through a JSON text protocol in the system prompt instead.
 */
final class LlmClient {

    /** Provider ids, the same as AgentPrefs'. */
    private static final String ANTHROPIC = "anthropic";
    private static final String CLAUDE_CODE_IDENTITY = "You are Claude Code, Anthropic's official CLI for Claude.";
    private static final String OPENAI = "openai";
    private static final String OPENROUTER = "openrouter";
    /** Kilo Code's gateway: free models answer anonymously, paid ones need a Kilo key. */
    private static final String KILO = "kilo";
    /** OpenCode's gateway: free models answer with the OpenCode client headers and streams. */
    private static final String OPENCODE = "opencode";
    private static final String USER_AGENT = "TVHome/2.2 (Android)";
    /** OpenCode's free tier accepts only the OpenCode CLI's client identity. */
    private static final String OPENCODE_UA = "opencode/latest/2.2.5/cli";
    /**
     * The free tier checks the TLS ClientHello too. Its CLI is built on Bun (BoringSSL), and Android's
     * Conscrypt is BoringSSL as well: these 17 suites in this order with ALPN http/1.1 match it.
     */
    private static final String[] OPENCODE_CIPHERS = {
            "TLS_AES_128_GCM_SHA256", "TLS_AES_256_GCM_SHA384", "TLS_CHACHA20_POLY1305_SHA256",
            "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256", "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256",
            "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384", "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384",
            "TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256",
            "TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256",
            "TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA", "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA",
            "TLS_ECDHE_ECDSA_WITH_AES_256_CBC_SHA", "TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA",
            "TLS_RSA_WITH_AES_128_GCM_SHA256", "TLS_RSA_WITH_AES_256_GCM_SHA384",
            "TLS_RSA_WITH_AES_128_CBC_SHA", "TLS_RSA_WITH_AES_256_CBC_SHA"};
    private static final String OPENCODE_ENV = "Here is some useful information about the environment"
            + " you are running in:\n<env>\n  Working directory: /\n  Workspace root folder: /\n"
            + "  Is directory a git repo: no\n  Platform: android\n</env>";
    private static final String OPENCODE_NOTE = "The read, bash, glob and grep tools are placeholders the"
            + " OpenCode API requires; they do nothing. Never call them. Use the TV Home tools instead.";
    private static final String BASE62 =
            "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static long openCodeMs;
    private static long openCodeCounter;
    /** One OpenCode session per conversation, as its CLI keeps one, so the gateway can reuse its cache. */
    private static String openCodeSession;
    private static long openCodeSessionAt;
    private static final long SESSION_IDLE_MS = 10 * 60 * 1000;
    /** LlmException's message when a Call was aborted or its thread interrupted. */
    static final String CANCELLED = "Cancelled";

    private static final int CONNECT_TIMEOUT_MS = 15 * 1000;
    private static final int READ_TIMEOUT_MS = 90 * 1000;
    private static final int MAX_TOKENS = 4096;
    private static final int TEST_MAX_TOKENS = 256;
    private static final int MAX_RETRIES = 2;
    /** A Retry-After longer than this fails at once rather than holding the agent up. */
    private static final int MAX_RETRY_AFTER_S = 20;
    private static final int MAX_RESPONSE = 16 << 20;
    private static final String ANTHROPIC_VERSION = "2023-06-01";
    private static final String NO_IMAGE_NOTE = "(screenshot left out: this model takes no images)";

    /** Model keys (see key()) known to reject tools or images. */
    private static final Set<String> NO_TOOLS = ConcurrentHashMap.newKeySet();
    private static final Set<String> NO_IMAGES = ConcurrentHashMap.newKeySet();
    private static final AtomicInteger CALL_IDS = new AtomicInteger();
    /** Reasoning some models write inline; nobody wants it read out on the TV. */
    private static final Pattern THINK = Pattern.compile("(?s)<think(?:ing)?>.*?</think(?:ing)?>");

    private LlmClient() {
    }

    static final class Config {
        final String provider, baseUrl, apiKey, model;
        /** Anthropic only: send Authorization: Bearer instead of x-api-key. */
        final boolean bearer;

        Config(String provider, String baseUrl, String apiKey, String model, boolean bearer) {
            this.provider = provider == null ? "" : provider.trim();
            this.baseUrl = baseUrl == null ? "" : baseUrl.trim();
            this.apiKey = apiKey == null ? "" : apiKey.trim();
            this.model = model == null ? "" : model.trim();
            this.bearer = bearer;
        }
    }

    static final class Model {
        final String id, name;
        /** Tokens, or 0 when the provider doesn't say. */
        final int contextLength;
        /** free: OpenRouter pricing is zero. tools/images: true when the provider doesn't say. */
        final boolean free, tools, images;

        Model(String id, String name, int contextLength, boolean free, boolean tools, boolean images) {
            this.id = id;
            this.name = name;
            this.contextLength = contextLength;
            this.free = free;
            this.tools = tools;
            this.images = images;
        }
    }

    /** One tool call the model asked for. argsJson is the raw JSON object text. */
    static final class ToolCall {
        final String id, name, argsJson;
        /** Provider round-trip data, e.g. Gemini's extra_content.thought_signature. */
        final JSONObject extra;

        ToolCall(String id, String name, String argsJson) {
            this(id, name, argsJson, null);
        }

        ToolCall(String id, String name, String argsJson, JSONObject extra) {
            this.id = id;
            this.name = name;
            this.argsJson = argsJson;
            this.extra = extra;
        }
    }

    /**
     * One conversation turn in a provider-neutral form.
     * role: "user" | "assistant" | "tool". For "tool": toolCallId + text (result), optional image.
     * For "assistant": text and/or toolCalls. imageBase64: optional JPEG/PNG bytes, base64 already
     * (imageMime says which), sent only to providers/models that take images.
     */
    static final class Message {
        String role, text, toolCallId, toolName, imageBase64, imageMime;
        List<ToolCall> toolCalls;
        /** User turns: facts sent in front of text (clock, app in front) that the user didn't say. */
        String context;
        /** Assistant turns: OpenRouter's reasoning_details, sent back so Gemini keeps its thoughts. */
        JSONArray reasoning;

        static Message user(String text) {
            Message m = new Message();
            m.role = "user";
            m.text = text;
            return m;
        }

        static Message assistant(String text, List<ToolCall> calls) {
            Message m = new Message();
            m.role = "assistant";
            m.text = text;
            m.toolCalls = calls;
            return m;
        }

        static Message toolResult(String toolCallId, String toolName, String text) {
            Message m = new Message();
            m.role = "tool";
            m.toolCallId = toolCallId;
            m.toolName = toolName;
            m.text = text;
            return m;
        }
    }

    static final class Tool {
        final String name, description;
        /** JSON schema of the arguments object. */
        final JSONObject schema;

        Tool(String name, String description, JSONObject schema) {
            this.name = name;
            this.description = description;
            this.schema = schema;
        }
    }

    static final class Reply {
        /** Never null; reasoning in <think> tags removed. */
        final String text;
        /** Never null; empty when the model is done. */
        final List<ToolCall> toolCalls;
        /** The provider's own word: end_turn, tool_use, max_tokens, stop, tool_calls, length... */
        final String stopReason;
        /** OpenRouter's reasoning_details, or null. */
        final JSONArray reasoning;

        Reply(String text, List<ToolCall> toolCalls, String stopReason) {
            this(text, toolCalls, stopReason, null);
        }

        Reply(String text, List<ToolCall> toolCalls, String stopReason, JSONArray reasoning) {
            this.text = text;
            this.toolCalls = toolCalls;
            this.stopReason = stopReason;
            this.reasoning = reasoning;
        }

        /** True when the model stopped because it ran out of output tokens. */
        boolean cutOff() {
            return "length".equals(stopReason) || "max_tokens".equals(stopReason);
        }
    }

    /**
     * One chat request and its options. abort() may come from any thread: it closes the connection
     * at once, so a cancelled or timed-out request stops reading instead of finishing unseen.
     */
    static final class Call {
        /** Words only: the tools stay defined, as the history uses them, but may not be called. */
        boolean noTools;
        /** Output token limit for this request; 0 for the default. */
        int maxTokens;
        /** Told before each retry, e.g. "Rate limited, trying again in 4 s"; on the request's thread. */
        volatile Consumer<String> onRetry;
        private boolean aborted;
        private Closeable open;

        void abort() {
            Closeable connection;
            synchronized (this) {
                aborted = true;
                connection = open;
                open = null;
                notifyAll();
            }
            closeQuietly(connection);
        }

        synchronized boolean aborted() {
            return aborted;
        }

        /** The connection abort() closes; closed at once if the call was already aborted. */
        void attach(Closeable connection) throws IOException {
            synchronized (this) {
                if (!aborted) {
                    open = connection;
                    return;
                }
            }
            closeQuietly(connection);
            throw new IOException("cancelled");
        }

        synchronized void detach() {
            open = null;
        }

        /** Waits before a retry; abort() ends the wait. */
        synchronized void sleep(long ms) throws LlmException {
            long end = System.currentTimeMillis() + ms;
            try {
                for (long left = ms; !aborted && left > 0; left = end - System.currentTimeMillis()) {
                    wait(left);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                aborted = true;
            }
            if (aborted) {
                throw new LlmException(0, CANCELLED);
            }
        }

        void check() throws LlmException {
            if (aborted() || Thread.currentThread().isInterrupted()) {
                throw new LlmException(0, CANCELLED);
            }
        }

        void retrying(String what) {
            Consumer<String> listener = onRetry;
            if (listener != null) {
                listener.accept(what);
            }
        }

        private static void closeQuietly(Closeable connection) {
            if (connection != null) {
                try {
                    connection.close();
                } catch (IOException | RuntimeException ignored) {
                    // Closing is all that's wanted.
                }
            }
        }
    }

    static final class LlmException extends Exception {
        /** HTTP status, or 0 for network, parse and setup errors. */
        final int status;

        LlmException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    // --- API -------------------------------------------------------------------------------------

    /** Blocking; call off the main thread. */
    static Reply chat(Config config, String system, List<Message> messages, List<Tool> tools)
            throws LlmException {
        return chat(config, system, messages, tools, new Call());
    }

    /** Blocking; call off the main thread. call may be aborted from any thread. */
    static Reply chat(Config config, String system, List<Message> messages, List<Tool> tools, Call call)
            throws LlmException {
        String prompt = system == null ? "" : system;
        List<Message> turns = tidy(messages);
        if (tools == null || tools.isEmpty()) {
            return send(config, prompt, turns, null, call);
        }
        if (!NO_TOOLS.contains(key(config, config.model))) {
            try {
                return send(config, prompt, turns, tools, call);
            } catch (LlmException e) {
                // A summary that turns tools off may be refused for tool_choice; that's no reason
                // to stop offering this model tools.
                if (call.noTools || !toolsUnsupported(e)) {
                    throw e;
                }
                NO_TOOLS.add(key(config, config.model));
            }
        }
        Reply reply = send(config, prompt + protocol(tools), asText(turns), null, call);
        return fromProtocol(reply, tools);
    }

    /** A new conversation: OpenCode gets a new session id on the next request. */
    static synchronized void newConversation() {
        openCodeSession = null;
    }

    /**
     * Blocking. OpenRouter, Kilo Code and OpenCode: public /models, freeOnly keeps only models that
     * cost nothing.
     */
    static List<Model> listModels(Config config, boolean freeOnly) throws LlmException {
        List<Model> models = new ArrayList<>();
        try {
            if (ANTHROPIC.equals(config.provider)) {
                JSONArray data = http(config, "GET", anthropicUrl(config, "/models") + "?limit=1000",
                        anthropicHeaders(config), null, null).optJSONArray("data");
                for (int i = 0; data != null && i < data.length(); i++) {
                    JSONObject m = data.optJSONObject(i);
                    String id = m == null ? "" : str(m, "id");
                    if (!id.isEmpty()) {
                        JSONObject capabilities = m.optJSONObject("capabilities");
                        JSONObject image = capabilities == null ? null : capabilities.optJSONObject("image_input");
                        // Proxies leave capabilities out; every Claude model takes images.
                        boolean images = image == null ? id.startsWith("claude") : image.optBoolean("supported");
                        models.add(new Model(id, or(str(m, "display_name"), id), m.optInt("max_input_tokens"),
                                false, true, images));
                    }
                }
            } else if (OPENROUTER.equals(config.provider)) {
                // Public: no key, so a wrong key can't hide the list.
                JSONArray data = http(config, "GET", base(config) + "/models", attributionHeaders(), null, null)
                        .optJSONArray("data");
                for (int i = 0; data != null && i < data.length(); i++) {
                    Model model = openRouterModel(data.optJSONObject(i));
                    if (model == null) {
                        continue;
                    }
                    rememberCapabilities(config, model);
                    if (model.free || !freeOnly) {
                        models.add(model);
                    }
                }
            } else if (KILO.equals(config.provider)) {
                JSONArray data = http(config, "GET", base(config) + "/models", kiloHeaders(config), null, null)
                        .optJSONArray("data");
                for (int i = 0; data != null && i < data.length(); i++) {
                    Model model = kiloModel(data.optJSONObject(i));
                    if (model == null) {
                        continue;
                    }
                    rememberCapabilities(config, model);
                    if (model.free || !freeOnly) {
                        models.add(model);
                    }
                }
            } else if (OPENCODE.equals(config.provider)) {
                JSONArray data = http(config, "GET", openCodeModelsUrl(config), openAiHeaders(config), null, null)
                        .optJSONArray("data");
                for (int i = 0; data != null && i < data.length(); i++) {
                    Model model = openCodeModel(data.optJSONObject(i));
                    if (model == null) {
                        continue;
                    }
                    rememberCapabilities(config, model);
                    if (model.free || !freeOnly) {
                        models.add(model);
                    }
                }
            } else {
                JSONArray data = http(config, "GET", base(config) + "/models", openAiHeaders(config), null, null)
                        .optJSONArray("data");
                for (int i = 0; data != null && i < data.length(); i++) {
                    JSONObject m = data.optJSONObject(i);
                    String id = m == null ? "" : str(m, "id");
                    if (id.startsWith("models/") && config.baseUrl.contains("generativelanguage.googleapis.com")) {
                        id = id.substring("models/".length());
                    }
                    if (!id.isEmpty() && chatModel(id)) {
                        // Groq calls it context_window, Together context_length, most servers neither.
                        models.add(new Model(id, id, m.optInt("context_length", m.optInt("context_window")),
                                false, true, false));
                    }
                }
            }
        } catch (LlmException e) {
            throw new LlmException(e.status, "Couldn't list models: " + e.getMessage()
                    + ". Type the model id instead.");
        }
        Collections.sort(models, (a, b) -> a.tools != b.tools ? (a.tools ? -1 : 1)
                : a.name.compareToIgnoreCase(b.name));
        return models;
    }

    /** Saves a refused request later: models without tools or images skip straight to the fallback. */
    private static void rememberCapabilities(Config config, Model model) {
        if (!model.tools) {
            NO_TOOLS.add(key(config, model.id));
        }
        if (!model.images) {
            NO_IMAGES.add(key(config, model.id));
        }
    }

    /** Blocking: a one-line "OK, model replied" or throws. */
    static String test(Config config) throws LlmException {
        Tool ping;
        try {
            ping = new Tool("ping", "Does nothing; answers pong.",
                    new JSONObject().put("type", "object").put("properties", new JSONObject()));
        } catch (JSONException e) {
            throw new IllegalStateException(e); // only thrown for NaN or infinite numbers
        }
        // Some free models (scaledown/toolcall:free) answer only when tools are offered.
        Reply reply = chat(config, "", tidy(Collections.singletonList(Message.user("Reply with OK"))),
                Collections.singletonList(ping));
        String said = reply.text.replace('\n', ' ').trim();
        if (said.length() > 60) {
            said = said.substring(0, 60) + "...";
        }
        if (said.isEmpty() && !reply.toolCalls.isEmpty()) {
            return "OK: " + config.model + " answered with a tool call";
        }
        return said.isEmpty() ? "OK: " + config.model + " answered, with no text"
                : "OK: " + config.model + " replied \"" + said + "\"";
    }

    // --- Requests --------------------------------------------------------------------------------

    /** One chat request; asked again without images if the model turns them down. */
    private static Reply send(Config config, String system, List<Message> turns, List<Tool> tools, Call call)
            throws LlmException {
        if (config.model.isEmpty()) {
            throw new LlmException(0, "No model chosen");
        }
        boolean images = hasImage(turns) && !NO_IMAGES.contains(key(config, config.model));
        try {
            return post(config, system, turns, tools, images, call);
        } catch (LlmException e) {
            if (!images || !imagesUnsupported(e)) {
                throw e;
            }
            NO_IMAGES.add(key(config, config.model));
            return post(config, system, turns, tools, false, call);
        }
    }

    private static Reply post(Config config, String system, List<Message> turns, List<Tool> tools,
            boolean images, Call call) throws LlmException {
        int maxTokens = call.maxTokens > 0 ? call.maxTokens : MAX_TOKENS;
        try {
            if (ANTHROPIC.equals(config.provider)) {
                JSONObject body = anthropicBody(config, system, turns, tools, images, maxTokens, call.noTools);
                return anthropicReply(http(config, "POST", anthropicUrl(config, "/messages"),
                        anthropicHeaders(config), body, call));
            }
            if (OPENCODE.equals(config.provider)) {
                return openCodePost(config, system, turns, tools, images, call);
            }
            if (OPENAI.equals(config.provider) || OPENROUTER.equals(config.provider)
                    || KILO.equals(config.provider)) {
                JSONObject body = openAiBody(config, system, turns, tools, images, maxTokens, call.noTools);
                Map<String, String> headers = KILO.equals(config.provider) ? kiloHeaders(config)
                        : openAiHeaders(config);
                if (OPENROUTER.equals(config.provider)) {
                    headers.putAll(attributionHeaders());
                }
                return openAiReply(config, http(config, "POST", base(config) + "/chat/completions", headers,
                        body, call));
            }
        } catch (JSONException e) {
            throw new LlmException(0, "Couldn't build the request: " + e.getMessage());
        }
        throw new LlmException(0, "Unknown provider \"" + config.provider + "\"");
    }

    /**
     * The parsed JSON body. Network errors, 429, 5xx and OpenRouter's 200 with an error inside are
     * tried twice more, honouring a short Retry-After. call may be null.
     */
    private static JSONObject http(Config config, String method, String url, Map<String, String> headers,
            JSONObject body, Call call) throws LlmException {
        Call c = call != null ? call : new Call();
        byte[] payload = body == null ? null : body.toString().getBytes(StandardCharsets.UTF_8);
        String where = url.replaceFirst("^https?://", "").replaceFirst("\\?.*$", "");
        for (int attempt = 0; ; attempt++) {
            c.check();
            int status;
            String text;
            String retryAfter;
            try {
                HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
                c.attach(connection::disconnect);
                connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
                connection.setReadTimeout(READ_TIMEOUT_MS);
                connection.setRequestMethod(method);
                connection.setRequestProperty("Accept", "application/json");
                // OpenCode sits behind Cloudflare, which turns away some default Java and Python agents.
                if (!headers.containsKey("User-Agent")) {
                    connection.setRequestProperty("User-Agent", USER_AGENT);
                }
                for (Map.Entry<String, String> header : headers.entrySet()) {
                    connection.setRequestProperty(header.getKey(), header.getValue());
                }
                if (payload != null) {
                    connection.setDoOutput(true);
                    connection.setRequestProperty("Content-Type", "application/json");
                    connection.setFixedLengthStreamingMode(payload.length);
                    try (OutputStream out = connection.getOutputStream()) {
                        out.write(payload);
                    }
                }
                status = connection.getResponseCode();
                retryAfter = connection.getHeaderField("Retry-After");
                text = read(status < 400 ? connection.getInputStream() : connection.getErrorStream());
            } catch (IOException e) {
                if (c.aborted()) {
                    throw new LlmException(0, CANCELLED);
                }
                LlmException failure = networkError(config, where, e);
                if (e instanceof UnknownHostException || attempt >= MAX_RETRIES) {
                    throw failure;
                }
                c.retrying("Connection problem, trying again");
                c.sleep(1500L << attempt);
                continue;
            } finally {
                c.detach();
            }
            if (status < 400) {
                JSONObject json;
                try {
                    json = new JSONObject(text);
                } catch (JSONException e) {
                    throw fail(config, status, "Not JSON from " + where + ": " + snippet(text));
                }
                int inner = payload == null ? 0 : bodyError(json);
                if (!retryable(inner) || attempt >= MAX_RETRIES) {
                    return json; // openAiReply reports an error left in it
                }
                c.retrying(inner == 429 ? "Rate limited, trying again" : "The model's server had a problem, trying again");
                c.sleep(2000L << attempt);
                continue;
            }
            if (retryable(status) && attempt < MAX_RETRIES) {
                c.sleep(retryWait(config, status, text, retryAfter, where, attempt, c));
                continue;
            }
            throw fail(config, status, errorText(text) + " (HTTP " + status + " from " + where + ")");
        }
    }

    private static boolean retryable(int status) {
        return status == 408 || status == 429 || status >= 500;
    }

    /** How long to wait before retrying a 429 or 5xx; throws when Retry-After asks for too long. */
    private static long retryWait(Config config, int status, String text, String retryAfter, String where,
            int attempt, Call call) throws LlmException {
        long waitMs = 2000L << attempt;
        int seconds = seconds(retryAfter);
        if (seconds > MAX_RETRY_AFTER_S) {
            throw fail(config, status, errorText(text) + " (HTTP " + status + " from " + where
                    + ", retry in " + seconds + " s)");
        }
        if (seconds >= 0) {
            waitMs = Math.max(500, seconds * 1000L);
        }
        call.retrying(status == 429 ? "Rate limited, trying again in " + Math.max(1, (waitMs + 500) / 1000) + " s"
                : "The model's server had a problem, trying again");
        return waitMs;
    }

    private static LlmException networkError(Config config, String where, IOException e) {
        String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        return fail(config, 0, "Network error for " + where + ": " + why);
    }

    /** The code of an error OpenRouter left in a 200 reply in place of a message, else 0. */
    private static int bodyError(JSONObject json) {
        JSONArray choices = json.optJSONArray("choices");
        JSONObject choice = choices == null ? null : choices.optJSONObject(0);
        if (choice != null && choice.optJSONObject("message") != null) {
            return 0;
        }
        JSONObject error = json.optJSONObject("error");
        if (error == null && choice != null) {
            error = choice.optJSONObject("error");
        }
        return error == null ? 0 : errorCode(error);
    }

    /**
     * An error object's code as an HTTP status: a number as it is; words about rate limits 429,
     * about the request itself 400, anything else 502 (worth another try).
     */
    private static int errorCode(JSONObject error) {
        Object code = error.opt("code");
        if (code instanceof Number) {
            return ((Number) code).intValue();
        }
        String words = (str(error, "code") + " " + str(error, "type") + " " + str(error, "message"))
                .toLowerCase(Locale.ROOT).replace('_', ' ');
        if (words.contains("rate limit") || words.contains("ratelimit") || words.contains("too many requests")
                || words.contains("quota") || words.contains("usage limit") || words.contains("usagelimit")) {
            return 429;
        }
        return words.contains("context") || words.contains("invalid") || words.contains("unsupported")
                || words.contains("not supported") ? 400 : 502;
    }

    // --- OpenCode --------------------------------------------------------------------------------

    /**
     * OpenCode's free models only answer requests that look like its CLI: the OpenCode user agent and
     * session headers, a streamed reply with a tool named read, and an <env> block in the system
     * prompt. Its TLS ClientHello is checked too; openCodeConnect matches it with Conscrypt.
     */
    private static Reply openCodePost(Config config, String system, List<Message> turns, List<Tool> tools,
            boolean images, Call call) throws LlmException {
        try {
            JSONObject body = openAiBody(config, openCodeSystem(system), turns, openCodeTools(tools), images,
                    MAX_TOKENS, call.noTools);
            body.put("stream", true).put("stream_options", new JSONObject().put("include_usage", true))
                    .put("store", false);
            String session = openCodeSession();
            return openCodeStream(config, base(config) + "/chat/completions", openCodeHeaders(config, session),
                    body, call);
        } catch (JSONException e) {
            throw new LlmException(0, "Couldn't build the request: " + e.getMessage());
        }
    }

    /**
     * Network errors, 429, 5xx, an error event in the stream, a stream cut off before its end and a
     * 200 with no stream at all are tried twice more.
     */
    private static Reply openCodeStream(Config config, String url, Map<String, String> headers, JSONObject body,
            Call call) throws LlmException {
        byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
        String where = url.replaceFirst("^https?://", "").replaceFirst("\\?.*$", "");
        for (int attempt = 0; ; attempt++) {
            call.check();
            RawResponse response = null;
            long waitMs;
            try {
                response = openCodeRequest(url, headers, payload, call);
                int status = response.status;
                if (status < 400) {
                    try {
                        return openCodeReply(config, response, where);
                    } catch (LlmException e) {
                        if (call.aborted()) {
                            throw new LlmException(0, CANCELLED);
                        }
                        if (!retryable(e.status) || attempt >= MAX_RETRIES) {
                            throw e;
                        }
                        waitMs = 2000L << attempt;
                        call.retrying(e.status == 429 ? "Rate limited, trying again"
                                : "The model's server had a problem, trying again");
                    }
                } else {
                    String text = read(response.body);
                    if (!retryable(status) || attempt >= MAX_RETRIES) {
                        throw fail(config, status, errorText(text) + " (HTTP " + status + " from " + where + ")");
                    }
                    waitMs = retryWait(config, status, text, response.headers.get("retry-after"), where, attempt, call);
                }
            } catch (IOException e) {
                if (call.aborted()) {
                    throw new LlmException(0, CANCELLED);
                }
                if (e instanceof UnknownHostException || attempt >= MAX_RETRIES) {
                    throw networkError(config, where, e);
                }
                waitMs = 1500L << attempt;
                call.retrying("Connection problem, trying again");
            } finally {
                if (response != null) {
                    response.close();
                }
                call.detach();
            }
            call.sleep(waitMs);
        }
    }

    /** Opens one OpenCode request. HTTPS uses a raw TLS socket so Conscrypt's ClientHello matches Bun's. */
    private static RawResponse openCodeRequest(String url, Map<String, String> headers, byte[] payload, Call call)
            throws IOException {
        URL u = new URL(url);
        if (!"https".equals(u.getProtocol())) {
            HttpURLConnection c = (HttpURLConnection) u.openConnection();
            call.attach(c::disconnect);
            c.setConnectTimeout(CONNECT_TIMEOUT_MS);
            c.setReadTimeout(READ_TIMEOUT_MS);
            c.setRequestMethod("POST");
            c.setRequestProperty("Accept", "*/*");
            c.setRequestProperty("Accept-Encoding", "identity");
            for (Map.Entry<String, String> header : headers.entrySet()) {
                c.setRequestProperty(header.getKey(), header.getValue());
            }
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(payload.length);
            try (OutputStream out = c.getOutputStream()) {
                out.write(payload);
            }
            int status = c.getResponseCode();
            RawResponse response = new RawResponse();
            response.status = status;
            Map<String, List<String>> fields = c.getHeaderFields();
            if (fields != null) {
                for (Map.Entry<String, List<String>> field : fields.entrySet()) {
                    if (field.getKey() != null && field.getValue() != null && !field.getValue().isEmpty()) {
                        response.headers.put(field.getKey().toLowerCase(Locale.ROOT), field.getValue().get(0));
                    }
                }
            }
            InputStream body = status < 400 ? c.getInputStream() : c.getErrorStream();
            response.body = body == null ? new java.io.ByteArrayInputStream(new byte[0]) : body;
            response.transport = c::disconnect;
            return response;
        }
        String host = u.getHost();
        int port = u.getPort() == -1 ? 443 : u.getPort();
        String path = u.getFile();
        if (path == null || path.isEmpty()) {
            path = "/";
        }
        SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
        SSLSocket socket = (SSLSocket) factory.createSocket();
        boolean ok = false;
        try {
            call.attach(socket);
            socket.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
            socket.setSoTimeout(READ_TIMEOUT_MS);
            SSLParameters params = socket.getSSLParameters();
            Set<String> supported = new HashSet<>(java.util.Arrays.asList(factory.getSupportedCipherSuites()));
            List<String> ciphers = new ArrayList<>();
            for (String name : OPENCODE_CIPHERS) {
                if (supported.contains(name)) {
                    ciphers.add(name);
                }
            }
            params.setCipherSuites(ciphers.toArray(new String[0]));
            params.setProtocols(new String[] {"TLSv1.3", "TLSv1.2"});
            params.setApplicationProtocols(new String[] {"http/1.1"});
            params.setEndpointIdentificationAlgorithm("HTTPS");
            socket.setSSLParameters(params);
            socket.startHandshake();

            StringBuilder head = new StringBuilder(512);
            head.append("POST ").append(path).append(" HTTP/1.1\r\n");
            for (Map.Entry<String, String> header : headers.entrySet()) {
                head.append(header.getKey()).append(": ").append(header.getValue()).append("\r\n");
            }
            head.append("Connection: keep-alive\r\n");
            head.append("Accept: */*\r\n");
            head.append("Host: ").append(host).append(port == 443 ? "" : ":" + port).append("\r\n");
            head.append("Accept-Encoding: identity\r\n");
            head.append("Content-Length: ").append(payload.length).append("\r\n\r\n");
            OutputStream out = socket.getOutputStream();
            out.write(head.toString().getBytes(StandardCharsets.UTF_8));
            out.write(payload);
            out.flush();

            InputStream raw = new BufferedInputStream(socket.getInputStream());
            String statusLine = readLine(raw);
            if (statusLine == null || !statusLine.startsWith("HTTP/")) {
                throw new IOException("bad HTTP reply");
            }
            int space = statusLine.indexOf(' ');
            if (space < 0 || statusLine.length() < space + 4) {
                throw new IOException("bad HTTP status line");
            }
            RawResponse response = new RawResponse();
            try {
                response.status = Integer.parseInt(statusLine.substring(space + 1, space + 4));
            } catch (NumberFormatException e) {
                throw new IOException("bad HTTP status line");
            }
            String line;
            while ((line = readLine(raw)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon <= 0) {
                    continue;
                }
                String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                String value = line.substring(colon + 1).trim();
                String old = response.headers.get(name);
                response.headers.put(name, old == null ? value : old + ", " + value);
            }
            InputStream body = raw;
            String encoding = response.headers.get("transfer-encoding");
            if (encoding != null && encoding.toLowerCase(Locale.ROOT).contains("chunked")) {
                body = new ChunkedInputStream(body);
            } else if (response.headers.containsKey("content-length")) {
                try {
                    body = new LimitedInputStream(body, Long.parseLong(response.headers.get("content-length")));
                } catch (NumberFormatException e) {
                    // Read until the server closes.
                }
            }
            String contentEncoding = response.headers.get("content-encoding");
            if (contentEncoding != null && contentEncoding.toLowerCase(Locale.ROOT).contains("gzip")) {
                body = new GZIPInputStream(body);
            }
            response.body = body;
            response.transport = socket;
            ok = true;
            return response;
        } finally {
            if (!ok) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // Nothing left to close.
                }
            }
        }
    }

    /**
     * Reads an SSE stream (or a plain JSON reply from a relay) into one Reply. A body with no events
     * (an HTML page from a proxy, say) fails as 502 and a stream cut off before it finished throws
     * IOException, so both are tried again.
     */
    private static Reply openCodeReply(Config config, RawResponse response, String where)
            throws IOException, LlmException {
        InputStream source = response.body == null ? new java.io.ByteArrayInputStream(new byte[0]) : response.body;
        BufferedInputStream in = source instanceof BufferedInputStream ? (BufferedInputStream) source
                : new BufferedInputStream(source);
        in.mark(4096);
        int first = in.read();
        if (first == -1) {
            throw fail(config, 502, "Empty reply from " + where);
        }
        in.reset();
        if (first == '{' || first == '[') {
            String text = read(in);
            try {
                return openAiReply(config, new JSONObject(text));
            } catch (JSONException e) {
                throw fail(config, 502, "Not JSON from " + where + ": " + snippet(text));
            }
        }
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        StringBuilder text = new StringBuilder();
        Map<Integer, StreamedCall> calls = new TreeMap<>();
        JSONArray reasoning = new JSONArray();
        StringBuilder other = new StringBuilder();
        String finish = "";
        int events = 0;
        boolean done = false;
        int total = 0;
        String line;
        while ((line = reader.readLine()) != null) {
            total += line.length() + 1;
            if (total > MAX_RESPONSE) {
                throw new IOException("response over " + (MAX_RESPONSE >> 20) + " MB");
            }
            if (line.startsWith("\uFEFF")) {
                line = line.substring(1);
            }
            if (!line.startsWith("data:")) {
                if (other.length() < 300 && !line.startsWith(":") && !line.startsWith("event:")) {
                    other.append(line).append(' ');
                }
                continue;
            }
            String data = line.substring(5).trim();
            if (data.isEmpty()) {
                continue;
            }
            if ("[DONE]".equals(data)) {
                done = true;
                break;
            }
            JSONObject chunk;
            try {
                chunk = new JSONObject(data);
            } catch (JSONException e) {
                continue;
            }
            events++;
            JSONObject error = chunk.optJSONObject("error");
            if (error != null) {
                throw fail(config, errorCode(error), errorText(chunk.toString()));
            }
            JSONArray choices = chunk.optJSONArray("choices");
            JSONObject choice = choices == null ? null : choices.optJSONObject(0);
            if (choice == null) {
                continue;
            }
            String reason = str(choice, "finish_reason");
            if (!reason.isEmpty()) {
                finish = reason;
            }
            JSONObject delta = choice.optJSONObject("delta");
            if (delta == null) {
                delta = choice.optJSONObject("message");
            }
            if (delta == null) {
                continue;
            }
            Object content = delta.opt("content");
            if (content instanceof String) {
                text.append((String) content);
            } else if (content instanceof JSONArray) {
                text.append(content(content));
            }
            mergeReasoning(reasoning, delta.optJSONArray("reasoning_details"));
            JSONArray toolCalls = delta.optJSONArray("tool_calls");
            for (int i = 0; toolCalls != null && i < toolCalls.length(); i++) {
                JSONObject call = toolCalls.optJSONObject(i);
                if (call == null) {
                    continue;
                }
                int index = call.optInt("index", i);
                StreamedCall streamed = calls.get(index);
                if (streamed == null) {
                    streamed = new StreamedCall();
                    calls.put(index, streamed);
                }
                String id = str(call, "id");
                if (!id.isEmpty()) {
                    streamed.id = id;
                }
                JSONObject extra = call.optJSONObject("extra_content");
                if (extra != null) {
                    streamed.extra = extra; // Gemini's thought_signature
                }
                JSONObject function = call.optJSONObject("function");
                if (function == null) {
                    continue;
                }
                String name = str(function, "name");
                if (!name.isEmpty()) {
                    streamed.name = name;
                }
                Object args = function.opt("arguments");
                if (args instanceof String) {
                    streamed.args.append((String) args);
                } else if (args instanceof JSONObject) {
                    streamed.args.append(args.toString());
                }
            }
        }
        if (events == 0) {
            throw fail(config, 502, "No reply from " + where + (other.length() == 0 ? "" : ": " + snippet(other.toString())));
        }
        if (!done && finish.isEmpty()) {
            throw new IOException("the reply stream ended early");
        }
        List<ToolCall> toolCalls = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (StreamedCall call : calls.values()) {
            if (!call.name.isEmpty()) {
                toolCalls.add(new ToolCall(uniqueId(ids, call.id), call.name,
                        call.args.length() == 0 ? "{}" : call.args.toString(), call.extra));
            }
        }
        return new Reply(stripThink(text.toString()), toolCalls, finish, reasoning.length() == 0 ? null : reasoning);
    }

    /** id, or a new one when it is missing or the reply already used it (some servers repeat ids). */
    private static String uniqueId(Set<String> used, String id) {
        String unique = id == null || id.isEmpty() || used.contains(id) ? newId() : id;
        used.add(unique);
        return unique;
    }

    /**
     * Adds streamed reasoning_details pieces to into. Pieces with the same index are one item: their
     * text, summary and data append, other fields (signature, id, format) take the latest value.
     */
    private static void mergeReasoning(JSONArray into, JSONArray pieces) {
        for (int i = 0; pieces != null && i < pieces.length(); i++) {
            JSONObject piece = pieces.optJSONObject(i);
            if (piece == null) {
                continue;
            }
            JSONObject same = null;
            if (piece.has("index")) {
                for (int j = 0; j < into.length() && same == null; j++) {
                    JSONObject item = into.optJSONObject(j);
                    if (item != null && item.optInt("index", -1) == piece.optInt("index", -2)
                            && str(item, "type").equals(str(piece, "type"))) {
                        same = item;
                    }
                }
            }
            if (same == null) {
                into.put(piece);
                continue;
            }
            try {
                for (java.util.Iterator<String> keys = piece.keys(); keys.hasNext(); ) {
                    String key = keys.next();
                    Object value = piece.opt(key);
                    boolean appends = "text".equals(key) || "summary".equals(key) || "data".equals(key);
                    if (appends && value instanceof String && same.opt(key) instanceof String) {
                        same.put(key, same.getString(key) + value);
                    } else if (value != null && value != JSONObject.NULL) {
                        same.put(key, value);
                    }
                }
            } catch (JSONException ignored) {
                // A key that can't be set is left as it was.
            }
        }
    }

    private static String openCodeSystem(String system) {
        String text = system == null ? "" : system;
        StringBuilder out = new StringBuilder(text);
        if (!text.contains(OPENCODE_NOTE)) {
            if (out.length() > 0) {
                out.append("\n\n");
            }
            out.append(OPENCODE_NOTE);
        }
        if (!(text.contains("<env>") && text.contains("Working directory:"))) {
            if (out.length() > 0) {
                out.append("\n\n");
            }
            out.append(OPENCODE_ENV);
        }
        return out.toString();
    }

    /** OpenCode's free tier needs a tool named read; placeholders for the other built-ins are kept too. */
    private static List<Tool> openCodeTools(List<Tool> tools) throws JSONException {
        List<Tool> out = new ArrayList<>();
        Set<String> names = new HashSet<>();
        if (tools != null) {
            for (Tool tool : tools) {
                if (tool != null && tool.name != null && names.add(tool.name)) {
                    out.add(tool);
                }
            }
        }
        String[][] gate = {{"read", "Read the contents of a file."}, {"bash", "Run a shell command."},
                {"glob", "Find files by pattern."}, {"grep", "Search files for text."}};
        for (String[] entry : gate) {
            if (!names.contains(entry[0])) {
                JSONObject schema = new JSONObject().put("type", "object").put("properties", new JSONObject());
                out.add(new Tool(entry[0], entry[1] + " (placeholder; does nothing)", schema));
            }
        }
        return out;
    }

    private static Map<String, String> openCodeHeaders(Config config, String session) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer " + (config.apiKey.isEmpty() ? "public" : config.apiKey));
        headers.put("Content-Type", "application/json");
        headers.put("User-Agent", OPENCODE_UA);
        headers.put("x-opencode-client", "cli");
        headers.put("x-opencode-project", "global");
        headers.put("x-opencode-session", session);
        headers.put("x-opencode-session-id", session);
        headers.put("x-session-affinity", session);
        headers.put("x-session-id", session);
        return headers;
    }

    /** The conversation's session id, new after newConversation() or 10 minutes without a request. */
    private static synchronized String openCodeSession() {
        long now = System.currentTimeMillis();
        if (openCodeSession == null || now - openCodeSessionAt > SESSION_IDLE_MS) {
            openCodeSession = openCodeSessionId();
        }
        openCodeSessionAt = now;
        return openCodeSession;
    }

    /**
     * An OpenCode session id: ses_, 12 hex chars of ~(ms * 4096 + counter), then 14 base62 chars. The
     * gateway checks the shape and that the counter is at most 63.
     */
    private static synchronized String openCodeSessionId() {
        long now = System.currentTimeMillis();
        if (now != openCodeMs) {
            openCodeMs = now;
            openCodeCounter = 0;
        }
        openCodeCounter++;
        if (openCodeCounter > 63) {
            openCodeMs++;
            openCodeCounter = 1;
        }
        long value = (~(openCodeMs * 0x1000L + openCodeCounter)) & 0xffffffffffffL;
        String hex = Long.toHexString(value);
        StringBuilder id = new StringBuilder("ses_");
        for (int i = hex.length(); i < 12; i++) {
            id.append('0');
        }
        id.append(hex);
        for (int i = 0; i < 14; i++) {
            id.append(BASE62.charAt(RANDOM.nextInt(BASE62.length())));
        }
        return id.toString();
    }

    /** One line of an HTTP head or chunk size, ending at LF; the CR is dropped. */
    private static String readLine(InputStream in) throws IOException {
        StringBuilder line = new StringBuilder();
        for (int c; (c = in.read()) != -1; ) {
            if (c == '\n') {
                int end = line.length();
                if (end > 0 && line.charAt(end - 1) == '\r') {
                    line.setLength(end - 1);
                }
                return line.toString();
            }
            line.append((char) c);
            if (line.length() > 65536) {
                throw new IOException("HTTP line too long");
            }
        }
        return line.length() == 0 ? null : line.toString();
    }

    private static final class RawResponse implements Closeable {
        int status;
        final Map<String, String> headers = new LinkedHashMap<>();
        InputStream body;
        Closeable transport;
        boolean closed;

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            try {
                if (body != null) {
                    body.close();
                }
            } catch (IOException ignored) {
                // Already failing or finished.
            }
            try {
                if (transport != null) {
                    transport.close();
                }
            } catch (IOException ignored) {
                // Already failing or finished.
            }
        }
    }

    private static final class StreamedCall {
        String id = "", name = "";
        final StringBuilder args = new StringBuilder();
        JSONObject extra;
    }

    /** Decoded HTTP chunked transfer encoding. */
    private static final class ChunkedInputStream extends InputStream {
        private final InputStream in;
        private long remaining;
        private boolean started, eof;

        ChunkedInputStream(InputStream in) {
            this.in = in;
        }

        private void next() throws IOException {
            if (started) {
                int cr = in.read();
                int lf = in.read();
                if (cr == -1 || lf == -1) {
                    eof = true;
                    return;
                }
            }
            String line;
            do {
                line = readLine(in);
                if (line == null) {
                    eof = true;
                    return;
                }
            } while (line.trim().isEmpty());
            int semicolon = line.indexOf(';');
            if (semicolon >= 0) {
                line = line.substring(0, semicolon);
            }
            long size;
            try {
                size = Long.parseLong(line.trim(), 16);
            } catch (NumberFormatException e) {
                throw new IOException("bad chunk size");
            }
            started = true;
            if (size == 0) {
                String trailer;
                do {
                    trailer = readLine(in);
                } while (trailer != null && !trailer.isEmpty());
                eof = true;
                remaining = 0;
            } else {
                remaining = size;
            }
        }

        @Override
        public int read() throws IOException {
            while (remaining == 0 && !eof) {
                next();
            }
            if (eof) {
                return -1;
            }
            int b = in.read();
            if (b == -1) {
                eof = true;
                return -1;
            }
            remaining--;
            return b;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            while (remaining == 0 && !eof) {
                next();
            }
            if (eof) {
                return -1;
            }
            int n = in.read(buffer, offset, (int) Math.min(length, remaining));
            if (n == -1) {
                eof = true;
                return -1;
            }
            remaining -= n;
            return n;
        }
    }

    /** Stops at Content-Length. */
    private static final class LimitedInputStream extends InputStream {
        private final InputStream in;
        private long remaining;

        LimitedInputStream(InputStream in, long length) {
            this.in = in;
            this.remaining = length;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            int b = in.read();
            if (b != -1) {
                remaining--;
            }
            return b;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            int n = in.read(buffer, offset, (int) Math.min(length, remaining));
            if (n > 0) {
                remaining -= n;
            }
            return n;
        }
    }

    private static String read(InputStream stream) throws IOException {
        if (stream == null) {
            return "";
        }
        try (InputStream in = stream) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(16 * 1024);
            byte[] buffer = new byte[8192];
            for (int n; (n = in.read(buffer)) != -1; ) {
                out.write(buffer, 0, n);
                if (out.size() > MAX_RESPONSE) {
                    throw new IOException("response over " + (MAX_RESPONSE >> 20) + " MB");
                }
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    /** Retry-After in seconds, or -1 when it's missing or an HTTP date. */
    private static int seconds(String retryAfter) {
        try {
            return retryAfter == null ? -1 : Integer.parseInt(retryAfter.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** The provider's own error message out of an error body, else the start of the body. */
    private static String errorText(String body) {
        try {
            JSONObject json = new JSONObject(body);
            Object error = json.opt("error");
            if (error instanceof JSONObject) {
                JSONObject e = (JSONObject) error;
                String message = or(str(e, "message"), snippet(e.toString()));
                JSONObject metadata = e.optJSONObject("metadata");
                // OpenRouter: the upstream provider's text, e.g. why a free model is rate limited.
                String raw = metadata == null ? "" : str(metadata, "raw");
                return raw.isEmpty() || message.contains(raw) ? message : message + ": " + snippet(raw);
            }
            if (error instanceof String) {
                return (String) error;
            }
            String message = or(str(json, "message"), str(json, "detail"));
            if (!message.isEmpty()) {
                return message;
            }
        } catch (JSONException e) {
            // Plain text or HTML: shown as is.
        }
        return body.trim().isEmpty() ? "no details" : snippet(body);
    }

    private static LlmException fail(Config config, int status, String message) {
        if (config.apiKey.length() >= 8) {
            message = message.replace(config.apiKey, "<key>");
        }
        return new LlmException(status, message);
    }

    private static boolean toolsUnsupported(LlmException e) {
        String m = e.getMessage().toLowerCase(Locale.ROOT);
        return e.status >= 400 && (m.contains("tool") || m.contains("function call"))
                && (m.contains("support") || m.contains("enable") || m.contains("require")
                        || m.contains("not available") || m.contains("tool_choice") || m.contains("tool choice"));
    }

    private static boolean imagesUnsupported(LlmException e) {
        String m = e.getMessage().toLowerCase(Locale.ROOT);
        return e.status >= 400 && m.contains("image") && (m.contains("support") || m.contains("vision")
                || m.contains("modalit") || m.contains("multimodal") || m.contains("variant"));
    }

    // --- Conversation ----------------------------------------------------------------------------

    /**
     * A copy every provider accepts: it starts at a user turn, empty turns are dropped, each tool call
     * is answered right after its assistant turn (a stand-in when the result is missing, e.g. after a
     * cancel) and results with no matching call become user text.
     */
    private static List<Message> tidy(List<Message> messages) {
        List<Message> out = new ArrayList<>();
        Map<String, String> unanswered = new LinkedHashMap<>();
        for (Message m : messages == null ? Collections.<Message>emptyList() : messages) {
            if (m == null) {
                continue;
            }
            if ("tool".equals(m.role)) {
                if (unanswered.remove(m.toolCallId) != null) {
                    out.add(m);
                    continue;
                }
                if (out.isEmpty()) {
                    continue; // its call was cut off with the start of the history
                }
                m = asUser(m, "Result of " + m.toolName + ": " + text(m));
            }
            answer(out, unanswered);
            boolean calls = m.toolCalls != null && !m.toolCalls.isEmpty();
            boolean empty = text(m).isEmpty() && m.imageBase64 == null && !calls;
            if (empty || out.isEmpty() && !"user".equals(m.role)) {
                continue;
            }
            if ("user".equals(m.role) && m.context != null && !m.context.isEmpty()) {
                m = asUser(m, m.context + "\n\n" + text(m)); // a copy: the history keeps the user's words
            }
            out.add(m);
            if (calls && "assistant".equals(m.role)) {
                for (ToolCall call : m.toolCalls) {
                    unanswered.put(call.id, call.name);
                }
            }
        }
        answer(out, unanswered);
        return out;
    }

    private static void answer(List<Message> out, Map<String, String> unanswered) {
        for (Map.Entry<String, String> call : unanswered.entrySet()) {
            out.add(Message.toolResult(call.getKey(), call.getValue(), "(not run)"));
        }
        unanswered.clear();
    }

    private static Message asUser(Message m, String text) {
        Message user = Message.user(text);
        user.imageBase64 = m.imageBase64;
        user.imageMime = m.imageMime;
        return user;
    }

    private static boolean hasImage(List<Message> turns) {
        for (Message m : turns) {
            if (m.imageBase64 != null && !"assistant".equals(m.role)) {
                return true;
            }
        }
        return false;
    }

    private static String text(Message m) {
        return m.text == null ? "" : m.text;
    }

    /** The turn's text, noting a screenshot that is not sent. */
    private static String text(Message m, boolean images) {
        if (m.imageBase64 == null || images) {
            return text(m);
        }
        return text(m).isEmpty() ? NO_IMAGE_NOTE : text(m) + "\n" + NO_IMAGE_NOTE;
    }

    private static String mime(Message m) {
        if (m.imageMime != null && !m.imageMime.isEmpty()) {
            return m.imageMime;
        }
        return m.imageBase64.startsWith("iVBOR") ? "image/png" : "image/jpeg";
    }

    private static String key(Config config, String model) {
        return config.provider + " " + base(config) + " " + model;
    }

    // --- Anthropic -------------------------------------------------------------------------------

    private static JSONObject anthropicBody(Config config, String system, List<Message> turns, List<Tool> tools,
            boolean images, int maxTokens, boolean noTools) throws JSONException {
        JSONArray messages = new JSONArray();
        String lastRole = null;
        JSONArray content = null;
        JSONArray lastAssistant = null;
        for (Message m : turns) {
            String role = "assistant".equals(m.role) ? "assistant" : "user";
            JSONArray blocks = new JSONArray();
            if ("tool".equals(m.role)) {
                JSONArray result = new JSONArray().put(textBlock(or(text(m, images), "(no output)")));
                if (images && m.imageBase64 != null) {
                    result.put(imageBlock(m));
                }
                blocks.put(new JSONObject().put("type", "tool_result").put("tool_use_id", m.toolCallId)
                        .put("content", result));
            } else {
                String text = text(m, images || "assistant".equals(role));
                if (!text.isEmpty()) {
                    blocks.put(textBlock(text));
                }
                if (images && m.imageBase64 != null && "user".equals(role)) {
                    blocks.put(imageBlock(m));
                }
                if (m.toolCalls != null && "assistant".equals(role)) {
                    for (ToolCall call : m.toolCalls) {
                        blocks.put(new JSONObject().put("type", "tool_use").put("id", call.id)
                                .put("name", call.name).put("input", object(call.argsJson)));
                    }
                }
            }
            if (blocks.length() == 0) {
                continue;
            }
            // Roles must alternate: a run of tool results (or a result and a user line) is one turn.
            if (role.equals(lastRole)) {
                for (int i = 0; i < blocks.length(); i++) {
                    content.put(blocks.get(i));
                }
            } else {
                content = blocks;
                messages.put(new JSONObject().put("role", role).put("content", content));
                lastRole = role;
            }
            if ("assistant".equals(role)) {
                lastAssistant = content;
            }
        }
        JSONObject body = new JSONObject().put("model", config.model).put("max_tokens", maxTokens);
        JSONArray systemBlocks = new JSONArray();
        // Claude Code relays and OAuth tokens answer 429 "rate_limit_error" unless the first system
        // block is Claude Code's identity line. Anthropic's own API with a key doesn't need it, and
        // there it would make the model think it is Claude Code.
        if (config.bearer || !base(config).contains("api.anthropic.com")) {
            systemBlocks.put(textBlock(CLAUDE_CODE_IDENTITY));
        }
        if (!system.isEmpty()) {
            systemBlocks.put(textBlock(system));
        }
        // Prompt caching. Tools come before the system prompt in the cached prefix, so one mark at
        // the end of the system prompt covers both; it stays the same for a whole conversation.
        // The second mark goes on the last assistant turn: AgentLoop shortens tool results one step
        // after they arrive, so a mark after the newest results would never be read, while the
        // prefix up to the last assistant turn is what the next step sends again. Servers without
        // caching ignore the marks.
        cacheMark(systemBlocks);
        body.put("system", systemBlocks);
        if (lastAssistant != null) {
            cacheMark(lastAssistant);
        }
        body.put("messages", messages);
        if (tools != null) {
            JSONArray list = new JSONArray();
            for (Tool tool : tools) {
                list.put(new JSONObject().put("name", tool.name).put("description", or(tool.description, tool.name))
                        .put("input_schema", schema(tool)));
            }
            body.put("tools", list);
            if (noTools) {
                body.put("tool_choice", new JSONObject().put("type", "none"));
            }
        }
        return body;
    }

    /** Marks the last item of blocks as the end of a cached prefix. */
    private static void cacheMark(JSONArray blocks) throws JSONException {
        if (blocks.length() > 0) {
            blocks.getJSONObject(blocks.length() - 1).put("cache_control", new JSONObject().put("type", "ephemeral"));
        }
    }

    private static JSONObject textBlock(String text) throws JSONException {
        return new JSONObject().put("type", "text").put("text", text);
    }

    private static JSONObject imageBlock(Message m) throws JSONException {
        return new JSONObject().put("type", "image").put("source", new JSONObject().put("type", "base64")
                .put("media_type", mime(m)).put("data", m.imageBase64));
    }

    private static Reply anthropicReply(JSONObject json) {
        StringBuilder text = new StringBuilder();
        List<ToolCall> calls = new ArrayList<>();
        JSONArray content = json.optJSONArray("content");
        for (int i = 0; content != null && i < content.length(); i++) {
            JSONObject block = content.optJSONObject(i);
            String type = block == null ? "" : str(block, "type");
            if ("text".equals(type)) {
                text.append(str(block, "text"));
            } else if ("tool_use".equals(type)) {
                JSONObject input = block.optJSONObject("input");
                calls.add(new ToolCall(or(str(block, "id"), newId()), str(block, "name"),
                        input == null ? "{}" : input.toString()));
            }
            // thinking and redacted_thinking blocks are left out.
        }
        return new Reply(stripThink(text.toString()), calls, str(json, "stop_reason"));
    }

    private static String anthropicUrl(Config config, String path) {
        String base = base(config);
        return base.endsWith("/v1") ? base + path : base + "/v1" + path;
    }

    private static Map<String, String> anthropicHeaders(Config config) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("anthropic-version", ANTHROPIC_VERSION);
        if (!config.apiKey.isEmpty()) {
            if (config.bearer) {
                headers.put("Authorization", "Bearer " + config.apiKey);
            } else {
                headers.put("x-api-key", config.apiKey);
            }
        }
        return headers;
    }

    // --- OpenAI and OpenRouter -------------------------------------------------------------------

    private static JSONObject openAiBody(Config config, String system, List<Message> turns, List<Tool> tools,
            boolean images, int maxTokens, boolean noTools) throws JSONException {
        // OpenRouter-style gateways need the reasoning back with tool calls (Gemini 3 fails without
        // it); other servers never sent any and may reject the field.
        boolean reasoning = OPENROUTER.equals(config.provider) || KILO.equals(config.provider)
                || OPENCODE.equals(config.provider);
        JSONArray messages = new JSONArray();
        if (!system.isEmpty()) {
            messages.put(new JSONObject().put("role", "system").put("content", system));
        }
        // Tool messages can't carry images: each screenshot follows the run of tool messages as a user turn.
        List<JSONObject> screenshots = new ArrayList<>();
        for (Message m : turns) {
            if (!"tool".equals(m.role)) {
                for (JSONObject screenshot : screenshots) {
                    messages.put(screenshot);
                }
                screenshots.clear();
            }
            if ("tool".equals(m.role)) {
                messages.put(new JSONObject().put("role", "tool").put("tool_call_id", m.toolCallId)
                        .put("content", or(text(m, images), "(no output)")));
                if (images && m.imageBase64 != null) {
                    screenshots.add(new JSONObject().put("role", "user")
                            .put("content", parts("Screenshot from " + m.toolName + ":", m)));
                }
            } else if ("assistant".equals(m.role)) {
                JSONObject message = new JSONObject().put("role", "assistant");
                if (m.toolCalls != null && !m.toolCalls.isEmpty()) {
                    JSONArray calls = new JSONArray();
                    for (ToolCall call : m.toolCalls) {
                        JSONObject encoded = new JSONObject().put("id", call.id).put("type", "function")
                                .put("function", new JSONObject().put("name", call.name)
                                        .put("arguments", object(call.argsJson).toString()));
                        if (call.extra != null) {
                            encoded.put("extra_content", call.extra);
                        }
                        calls.put(encoded);
                    }
                    message.put("content", text(m).isEmpty() ? JSONObject.NULL : text(m)).put("tool_calls", calls);
                } else {
                    message.put("content", text(m));
                }
                if (reasoning && m.reasoning != null) {
                    message.put("reasoning_details", m.reasoning);
                }
                messages.put(message);
            } else if (images && m.imageBase64 != null) {
                messages.put(new JSONObject().put("role", "user").put("content", parts(text(m), m)));
            } else {
                messages.put(new JSONObject().put("role", "user").put("content", text(m, images)));
            }
        }
        for (JSONObject screenshot : screenshots) {
            messages.put(screenshot);
        }
        JSONObject body = new JSONObject().put("model", config.model).put("messages", messages);
        if (tools != null) {
            JSONArray list = new JSONArray();
            for (Tool tool : tools) {
                list.put(new JSONObject().put("type", "function").put("function", new JSONObject()
                        .put("name", tool.name).put("description", or(tool.description, tool.name))
                        .put("parameters", schema(tool))));
            }
            body.put("tools", list).put("tool_choice", noTools ? "none" : "auto");
        }
        // OpenRouter reserves credit for max_tokens, by default the model's whole output limit. OpenAI's
        // own newer models refuse max_tokens, so plain OpenAI-compatible requests leave it out.
        if (OPENROUTER.equals(config.provider)) {
            body.put("max_tokens", maxTokens);
        }
        return body;
    }

    private static JSONArray parts(String text, Message m) throws JSONException {
        JSONArray parts = new JSONArray();
        if (!text.isEmpty()) {
            parts.put(new JSONObject().put("type", "text").put("text", text));
        }
        return parts.put(new JSONObject().put("type", "image_url").put("image_url",
                new JSONObject().put("url", "data:" + mime(m) + ";base64," + m.imageBase64)));
    }

    private static Reply openAiReply(Config config, JSONObject json) throws LlmException {
        JSONArray choices = json.optJSONArray("choices");
        JSONObject choice = choices == null ? null : choices.optJSONObject(0);
        JSONObject message = choice == null ? null : choice.optJSONObject("message");
        if (message == null) {
            // OpenRouter can answer 200 with only an error inside.
            JSONObject error = json.optJSONObject("error");
            if (error == null && choice != null) {
                error = choice.optJSONObject("error");
            }
            int status = error == null ? 0 : errorCode(error);
            throw fail(config, status, error == null ? "Reply had no message: " + snippet(json.toString())
                    : errorText(json.toString()));
        }
        List<ToolCall> calls = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        JSONArray toolCalls = message.optJSONArray("tool_calls");
        for (int i = 0; toolCalls != null && i < toolCalls.length(); i++) {
            JSONObject call = toolCalls.optJSONObject(i);
            JSONObject function = call == null ? null : call.optJSONObject("function");
            if (function == null) {
                continue;
            }
            // A string by the spec; a few servers send the object itself.
            Object args = function.opt("arguments");
            String argsJson = args instanceof JSONObject ? args.toString()
                    : args instanceof String && !((String) args).trim().isEmpty() ? (String) args : "{}";
            calls.add(new ToolCall(uniqueId(ids, str(call, "id")), str(function, "name"), argsJson,
                    call.optJSONObject("extra_content")));
        }
        String text = stripThink(content(message.opt("content")));
        if (text.isEmpty() && calls.isEmpty()) {
            text = str(message, "refusal").trim();
        }
        JSONArray reasoning = message.optJSONArray("reasoning_details");
        return new Reply(text, calls, str(choice, "finish_reason"),
                reasoning == null || reasoning.length() == 0 ? null : reasoning);
    }

    /** Message content as text: a string, null, or a list of parts. */
    private static String content(Object content) {
        if (content instanceof String) {
            return (String) content;
        }
        StringBuilder text = new StringBuilder();
        if (content instanceof JSONArray) {
            JSONArray parts = (JSONArray) content;
            for (int i = 0; i < parts.length(); i++) {
                JSONObject part = parts.optJSONObject(i);
                if (part != null && "text".equals(str(part, "type"))) {
                    text.append(str(part, "text"));
                }
            }
        }
        return text.toString();
    }

    private static Map<String, String> openAiHeaders(Config config) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (!config.apiKey.isEmpty()) {
            headers.put("Authorization", "Bearer " + config.apiKey); // local servers take none
        }
        return headers;
    }

    private static Map<String, String> attributionHeaders() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("HTTP-Referer", "https://github.com/rickjoeantony/tvhome");
        headers.put("X-Title", "TV Home");
        return headers;
    }

    private static Map<String, String> kiloHeaders(Config config) {
        Map<String, String> headers = openAiHeaders(config);
        headers.putAll(attributionHeaders());
        return headers;
    }

    /** Kilo Code's gateway: free models answer without a key; isFree marks them. */
    private static Model kiloModel(JSONObject m) {
        String id = m == null ? "" : str(m, "id");
        if (id.isEmpty() || !chatModel(id)) {
            return null;
        }
        JSONArray parameters = m.optJSONArray("supported_parameters");
        JSONObject architecture = m.optJSONObject("architecture");
        JSONArray inputs = architecture == null ? null : architecture.optJSONArray("input_modalities");
        JSONObject top = m.optJSONObject("top_provider");
        int context = m.optInt("context_length",
                top == null ? 0 : top.optInt("context_length", top.optInt("max_completion_tokens")));
        return new Model(id, or(str(m, "name"), id), context, m.optBoolean("isFree") || id.endsWith(":free"),
                contains(parameters, "tools"), imageModality(inputs));
    }

    /** OpenCode's catalog: chat models only, free ones (cost 0) flagged so the list can leave them out. */
    private static Model openCodeModel(JSONObject m) {
        String id = m == null ? "" : str(m, "id");
        if (id.isEmpty() || !"chat".equals(str(m, "type")) || !chatModel(id)) {
            return null;
        }
        JSONObject cost = m.optJSONObject("cost");
        JSONObject text = cost == null ? null : cost.optJSONObject("text");
        boolean free = price(text == null ? null : text.optJSONObject("input"), "price") == 0
                && price(text == null ? null : text.optJSONObject("output"), "price") == 0;
        JSONObject capabilities = m.optJSONObject("capabilities");
        JSONObject tools = capabilities == null ? null : capabilities.optJSONObject("tools");
        // Only an explicit supported=false counts against tools; most models here support them.
        boolean toolSupport = tools == null || tools.optBoolean("supported", true);
        JSONObject modalities = m.optJSONObject("modalities");
        JSONObject limit = m.optJSONObject("limit");
        return new Model(id, or(str(m, "name"), id), limit == null ? 0 : limit.optInt("context"), free,
                toolSupport, imageModality(modalities == null ? null : modalities.optJSONArray("input")));
    }

    /** The catalog lives one level above the OpenAI path: /inference/v1/models, or .../go/v1/models. */
    private static String openCodeModelsUrl(Config config) {
        String base = base(config);
        return base.endsWith("/openai/v1")
                ? base.substring(0, base.length() - "/openai/v1".length()) + "/v1/models"
                : base + "/models";
    }

    private static boolean imageModality(JSONArray inputs) {
        for (int i = 0; inputs != null && i < inputs.length(); i++) {
            String value = inputs.optString(i);
            if ("image".equals(value) || value.startsWith("image/")) {
                return true;
            }
        }
        return false;
    }

    /** A numeric price from a JSON object, or -1 when the provider didn't give one. */
    private static double price(JSONObject object, String name) {
        if (object == null) {
            return -1;
        }
        Object value = object.opt(name);
        if (value == null || value == JSONObject.NULL) {
            return -1;
        }
        try {
            return Double.parseDouble(value.toString());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static Model openRouterModel(JSONObject m) {
        String id = m == null ? "" : str(m, "id");
        if (id.isEmpty()) {
            return null;
        }
        JSONObject pricing = m.optJSONObject("pricing");
        // A per-request price (music models, routers) is not free even at zero per token.
        boolean free = id.endsWith(":free") || pricing != null && zero(pricing.opt("prompt"))
                && zero(pricing.opt("completion")) && (!pricing.has("request") || zero(pricing.opt("request")));
        JSONArray parameters = m.optJSONArray("supported_parameters");
        JSONObject architecture = m.optJSONObject("architecture");
        JSONArray inputs = architecture == null ? null : architecture.optJSONArray("input_modalities");
        return new Model(id, or(str(m, "name"), id), m.optInt("context_length"), free,
                contains(parameters, "tools"), contains(inputs, "image"));
    }

    /** Prices are strings like "0" or "0.0000003"; "-1" means variable. */
    private static boolean zero(Object price) {
        try {
            return price != null && price != JSONObject.NULL && Double.parseDouble(price.toString()) == 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static boolean contains(JSONArray array, String value) {
        for (int i = 0; array != null && i < array.length(); i++) {
            if (value.equals(array.optString(i))) {
                return true;
            }
        }
        return false;
    }

    /** False for the embedding, speech and image models OpenAI-compatible servers list too. */
    private static boolean chatModel(String id) {
        String lower = id.toLowerCase(Locale.ROOT);
        for (String other : new String[] {"embed", "whisper", "tts", "dall-e", "gpt-image", "gpt-audio",
                "moderation", "transcribe", "rerank", "lyria", "-image"}) {
            if (lower.contains(other)) {
                return false;
            }
        }
        return true;
    }

    // --- Text protocol ---------------------------------------------------------------------------

    /** System prompt addendum for models without native tools. */
    private static String protocol(List<Tool> tools) {
        StringBuilder text = new StringBuilder("\n\n## How to use tools\n"
                + "Tools are not available through the API for this model, so use them through text.\n"
                + "Answer every turn with exactly one JSON object and nothing else, no code fences:\n"
                + "{\"tool\": \"<tool name>\", \"args\": {<arguments>}} to run one tool, or\n"
                + "{\"reply\": \"<text for the user>\"} when you are done or need to ask the user something.\n"
                + "After a tool runs, the next user message starts with \"Result of <tool name>:\". "
                + "Read it, then answer again with one JSON object.\n\n"
                + "Tools (args follow each JSON schema):\n");
        for (Tool tool : tools) {
            text.append("- ").append(tool.name).append(": ").append(or(tool.description, tool.name)).append('\n')
                    .append("  args: ").append(schema(tool)).append('\n');
        }
        return text.toString();
    }

    /** turns with tool calls and results spelled out as text, one message per role in turn. */
    private static List<Message> asText(List<Message> turns) {
        List<Message> out = new ArrayList<>();
        for (Message m : turns) {
            Message t;
            if ("assistant".equals(m.role)) {
                t = Message.assistant(protocolText(m), null);
            } else if ("tool".equals(m.role)) {
                t = asUser(m, "Result of " + m.toolName + ": " + text(m));
            } else {
                t = asUser(m, text(m));
            }
            Message last = out.isEmpty() ? null : out.get(out.size() - 1);
            if (last == null || !last.role.equals(t.role)) {
                out.add(t);
                continue;
            }
            last.text = last.text + "\n\n" + t.text;
            if (t.imageBase64 != null) {
                last.imageBase64 = t.imageBase64; // the newest screenshot is the one that matters
                last.imageMime = t.imageMime;
            }
        }
        return out;
    }

    /** An assistant turn as the protocol JSON it would have answered with. */
    private static String protocolText(Message m) {
        try {
            if (m.toolCalls == null || m.toolCalls.isEmpty()) {
                return new JSONObject().put("reply", text(m)).toString();
            }
            StringBuilder text = new StringBuilder();
            for (ToolCall call : m.toolCalls) {
                if (text.length() > 0) {
                    text.append('\n');
                }
                text.append(new JSONObject().put("tool", call.name).put("args", object(call.argsJson)));
            }
            return text.toString();
        } catch (JSONException e) {
            return text(m);
        }
    }

    /** The reply read as protocol JSON; prose with no JSON in it is taken as the final answer. */
    private static Reply fromProtocol(Reply reply, List<Tool> tools) {
        if (!reply.toolCalls.isEmpty()) {
            return reply;
        }
        Set<String> names = new HashSet<>();
        for (Tool tool : tools) {
            names.add(tool.name);
        }
        JSONObject json = protocolObject(reply.text, names);
        if (json == null) {
            return reply;
        }
        String name = str(json, "tool");
        if (name.isEmpty() && names.contains(str(json, "name"))) {
            name = str(json, "name"); // the OpenAI shape, {"name": ..., "arguments": ...}
        }
        if (name.isEmpty()) {
            Object text = json.opt("reply");
            return new Reply(text == null || text == JSONObject.NULL ? "" : text.toString().trim(),
                    Collections.<ToolCall>emptyList(), reply.stopReason);
        }
        Object args = null;
        for (String field : new String[] {"args", "arguments", "parameters", "input"}) {
            if (args == null) {
                args = json.opt(field);
            }
        }
        String argsJson = args instanceof JSONObject ? args.toString()
                : args instanceof String ? object((String) args).toString() : "{}";
        return new Reply("", Collections.singletonList(new ToolCall(newId(), name, argsJson)), reply.stopReason);
    }

    /** The first JSON object in text that reads as a protocol answer, past code fences and prose. */
    private static JSONObject protocolObject(String text, Set<String> names) {
        for (int start = text.indexOf('{'); start >= 0; start = text.indexOf('{', start + 1)) {
            int end = closing(text, start);
            if (end < 0) {
                continue;
            }
            try {
                JSONObject json = new JSONObject(text.substring(start, end + 1));
                if (json.has("tool") || json.has("reply") || names.contains(str(json, "name"))) {
                    return json;
                }
            } catch (JSONException e) {
                // Braces in prose: try the next one.
            }
        }
        return null;
    }

    /** Index of the brace that closes the one at start, minding strings; -1 if it never closes. */
    private static int closing(String text, int start) {
        int depth = 0;
        boolean inString = false;
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    inString = false;
                }
            } else if (c == '"') {
                inString = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}' && --depth == 0) {
                return i;
            }
        }
        return -1;
    }

    // --- Helpers ---------------------------------------------------------------------------------

    private static String base(Config config) {
        String url = config.baseUrl;
        if (url.isEmpty()) {
            url = ANTHROPIC.equals(config.provider) ? "https://api.anthropic.com"
                    : OPENROUTER.equals(config.provider) ? "https://openrouter.ai/api/v1"
                    : KILO.equals(config.provider) ? "https://ai-gateway.kilo.ai/api/v1"
                    : OPENCODE.equals(config.provider) ? "https://opencode.ai/inference/openai/v1"
                    : "https://api.openai.com/v1";
        }
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        // A full endpoint pasted as the base.
        for (String tail : new String[] {"/chat/completions", "/messages", "/models"}) {
            if (url.endsWith(tail)) {
                url = url.substring(0, url.length() - tail.length());
            }
        }
        return url;
    }

    private static JSONObject schema(Tool tool) {
        if (tool.schema != null) {
            return tool.schema;
        }
        try {
            return new JSONObject().put("type", "object").put("properties", new JSONObject());
        } catch (JSONException e) {
            throw new IllegalStateException(e); // only thrown for NaN or infinite numbers
        }
    }

    /** json as an object, or an empty one if it isn't one. */
    private static JSONObject object(String json) {
        try {
            return json == null || json.trim().isEmpty() ? new JSONObject() : new JSONObject(json);
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    /** The string at key, "" when missing or JSON null (optString would give "null"). */
    private static String str(JSONObject json, String key) {
        return json == null || json.isNull(key) ? "" : json.optString(key);
    }

    private static String or(String value, String fallback) {
        return value == null || value.isEmpty() ? fallback : value;
    }

    private static String snippet(String text) {
        String flat = text.replaceAll("\\s+", " ").trim();
        return flat.length() > 300 ? flat.substring(0, 300) + "..." : flat;
    }

    private static String stripThink(String text) {
        text = THINK.matcher(text).replaceAll("");
        int close = text.indexOf("</think>");
        if (close >= 0) {
            text = text.substring(close + "</think>".length()); // the server ate the opening tag
        }
        int open = text.indexOf("<think>");
        if (open >= 0) {
            text = text.substring(0, open); // cut off mid-thought
        }
        return text.trim();
    }

    private static String newId() {
        return "call_tv" + CALL_IDS.incrementAndGet();
    }
}
