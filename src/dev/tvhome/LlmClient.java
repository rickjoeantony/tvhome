package dev.tvhome;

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
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * Talks to the LLM the user picked in Settings: Claude-compatible (/v1/messages), OpenAI-compatible
 * (/chat/completions) or OpenRouter, behind one provider-neutral conversation model.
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

        ToolCall(String id, String name, String argsJson) {
            this.id = id;
            this.name = name;
            this.argsJson = argsJson;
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

        Reply(String text, List<ToolCall> toolCalls, String stopReason) {
            this.text = text;
            this.toolCalls = toolCalls;
            this.stopReason = stopReason;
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
        String prompt = system == null ? "" : system;
        List<Message> turns = tidy(messages);
        if (tools == null || tools.isEmpty()) {
            return send(config, prompt, turns, null, MAX_TOKENS);
        }
        if (!NO_TOOLS.contains(key(config, config.model))) {
            try {
                return send(config, prompt, turns, tools, MAX_TOKENS);
            } catch (LlmException e) {
                if (!toolsUnsupported(e)) {
                    throw e;
                }
                NO_TOOLS.add(key(config, config.model));
            }
        }
        Reply reply = send(config, prompt + protocol(tools), asText(turns), null, MAX_TOKENS);
        return fromProtocol(reply, tools);
    }

    /** Blocking. OpenRouter: public /models, freeOnly keeps pricing prompt=0 and completion=0. */
    static List<Model> listModels(Config config, boolean freeOnly) throws LlmException {
        List<Model> models = new ArrayList<>();
        try {
            if (ANTHROPIC.equals(config.provider)) {
                JSONArray data = http(config, "GET", anthropicUrl(config, "/models") + "?limit=1000",
                        anthropicHeaders(config), null).optJSONArray("data");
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
                JSONArray data = http(config, "GET", base(config) + "/models", openRouterHeaders(), null)
                        .optJSONArray("data");
                for (int i = 0; data != null && i < data.length(); i++) {
                    Model model = openRouterModel(data.optJSONObject(i));
                    if (model == null) {
                        continue;
                    }
                    // Saves a refused request later: these go straight to the text protocol.
                    if (!model.tools) {
                        NO_TOOLS.add(key(config, model.id));
                    }
                    if (!model.images) {
                        NO_IMAGES.add(key(config, model.id));
                    }
                    if (model.free || !freeOnly) {
                        models.add(model);
                    }
                }
            } else {
                JSONArray data = http(config, "GET", base(config) + "/models", openAiHeaders(config), null)
                        .optJSONArray("data");
                for (int i = 0; data != null && i < data.length(); i++) {
                    JSONObject m = data.optJSONObject(i);
                    String id = m == null ? "" : str(m, "id");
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

    /** Blocking: a one-line "OK, model replied" or throws. */
    static String test(Config config) throws LlmException {
        Reply reply = send(config, "", tidy(Collections.singletonList(Message.user("Reply with OK"))), null,
                TEST_MAX_TOKENS);
        String said = reply.text.replace('\n', ' ').trim();
        if (said.length() > 60) {
            said = said.substring(0, 60) + "...";
        }
        return said.isEmpty() ? "OK: " + config.model + " answered, with no text"
                : "OK: " + config.model + " replied \"" + said + "\"";
    }

    // --- Requests --------------------------------------------------------------------------------

    /** One chat request; asked again without images if the model turns them down. */
    private static Reply send(Config config, String system, List<Message> turns, List<Tool> tools, int maxTokens)
            throws LlmException {
        if (config.model.isEmpty()) {
            throw new LlmException(0, "No model chosen");
        }
        boolean images = hasImage(turns) && !NO_IMAGES.contains(key(config, config.model));
        try {
            return post(config, system, turns, tools, images, maxTokens);
        } catch (LlmException e) {
            if (!images || !imagesUnsupported(e)) {
                throw e;
            }
            NO_IMAGES.add(key(config, config.model));
            return post(config, system, turns, tools, false, maxTokens);
        }
    }

    private static Reply post(Config config, String system, List<Message> turns, List<Tool> tools,
            boolean images, int maxTokens) throws LlmException {
        try {
            if (ANTHROPIC.equals(config.provider)) {
                JSONObject body = anthropicBody(config, system, turns, tools, images, maxTokens);
                return anthropicReply(http(config, "POST", anthropicUrl(config, "/messages"),
                        anthropicHeaders(config), body));
            }
            if (OPENAI.equals(config.provider) || OPENROUTER.equals(config.provider)) {
                JSONObject body = openAiBody(config, system, turns, tools, images, maxTokens);
                Map<String, String> headers = openAiHeaders(config);
                if (OPENROUTER.equals(config.provider)) {
                    headers.putAll(openRouterHeaders());
                }
                return openAiReply(config, http(config, "POST", base(config) + "/chat/completions", headers, body));
            }
        } catch (JSONException e) {
            throw new LlmException(0, "Couldn't build the request: " + e.getMessage());
        }
        throw new LlmException(0, "Unknown provider \"" + config.provider + "\"");
    }

    /** The parsed JSON body. 429 and 5xx are tried twice more, honouring a short Retry-After. */
    private static JSONObject http(Config config, String method, String url, Map<String, String> headers,
            JSONObject body) throws LlmException {
        byte[] payload = body == null ? null : body.toString().getBytes(StandardCharsets.UTF_8);
        String where = url.replaceFirst("^https?://", "").replaceFirst("\\?.*$", "");
        for (int attempt = 0; ; attempt++) {
            int status;
            String text;
            String retryAfter;
            try {
                HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
                connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
                connection.setReadTimeout(READ_TIMEOUT_MS);
                connection.setRequestMethod(method);
                connection.setRequestProperty("Accept", "application/json");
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
                String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                throw fail(config, 0, "Network error for " + where + ": " + why);
            }
            if (status < 400) {
                try {
                    return new JSONObject(text);
                } catch (JSONException e) {
                    throw fail(config, status, "Not JSON from " + where + ": " + snippet(text));
                }
            }
            if ((status == 429 || status >= 500) && attempt < MAX_RETRIES) {
                long waitMs = 2000L << attempt;
                int seconds = seconds(retryAfter);
                if (seconds > MAX_RETRY_AFTER_S) {
                    throw fail(config, status, errorText(text) + " (HTTP " + status + " from " + where
                            + ", retry in " + seconds + " s)");
                }
                if (seconds >= 0) {
                    waitMs = Math.max(500, seconds * 1000L);
                }
                try {
                    Thread.sleep(waitMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new LlmException(0, "Cancelled");
                }
                continue;
            }
            throw fail(config, status, errorText(text) + " (HTTP " + status + " from " + where + ")");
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
            boolean images, int maxTokens) throws JSONException {
        JSONArray messages = new JSONArray();
        String lastRole = null;
        JSONArray content = null;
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
        }
        JSONObject body = new JSONObject().put("model", config.model).put("max_tokens", maxTokens);
        // Claude Code relays answer 429 "rate_limit_error" unless the first system block is Claude
        // Code's identity line; Anthropic's own API and other proxies take it as plain text.
        JSONArray systemBlocks = new JSONArray().put(textBlock(CLAUDE_CODE_IDENTITY));
        if (!system.isEmpty()) {
            systemBlocks.put(textBlock(system));
        }
        // Prompt caching: every step re-sends the system prompt, the tools and the conversation so
        // far (about 9k tokens), so their ends are marked and later steps read them from cache.
        // Servers without caching ignore the marks.
        cacheMark(systemBlocks);
        body.put("system", systemBlocks);
        if (messages.length() > 0) {
            cacheMark(messages.getJSONObject(messages.length() - 1).getJSONArray("content"));
        }
        body.put("messages", messages);
        if (tools != null) {
            JSONArray list = new JSONArray();
            for (Tool tool : tools) {
                list.put(new JSONObject().put("name", tool.name).put("description", or(tool.description, tool.name))
                        .put("input_schema", schema(tool)));
            }
            cacheMark(list);
            body.put("tools", list);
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
            boolean images, int maxTokens) throws JSONException {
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
                        calls.put(new JSONObject().put("id", call.id).put("type", "function")
                                .put("function", new JSONObject().put("name", call.name)
                                        .put("arguments", object(call.argsJson).toString())));
                    }
                    message.put("content", text(m).isEmpty() ? JSONObject.NULL : text(m)).put("tool_calls", calls);
                } else {
                    message.put("content", text(m));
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
            body.put("tools", list).put("tool_choice", "auto");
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
            int status = error == null ? 0 : error.optInt("code", 502);
            throw fail(config, status, error == null ? "Reply had no message: " + snippet(json.toString())
                    : errorText(json.toString()));
        }
        List<ToolCall> calls = new ArrayList<>();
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
            calls.add(new ToolCall(or(str(call, "id"), newId()), str(function, "name"), argsJson));
        }
        return new Reply(stripThink(content(message.opt("content"))), calls, str(choice, "finish_reason"));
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

    private static Map<String, String> openRouterHeaders() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("HTTP-Referer", "https://github.com/rickjoeantony/tvhome");
        headers.put("X-Title", "TV Home");
        return headers;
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
        for (String other : new String[] {"embed", "whisper", "tts", "dall-e", "gpt-image", "moderation",
                "transcribe", "rerank"}) {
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
                    : OPENROUTER.equals(config.provider) ? "https://openrouter.ai/api/v1" : "https://api.openai.com/v1";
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
