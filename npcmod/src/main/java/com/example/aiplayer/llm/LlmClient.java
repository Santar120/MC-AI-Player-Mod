package com.example.aiplayer.llm;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Minimal OpenAI-compatible Chat Completions client (non-streaming), ported from the Daily
 * app's OpenAICompatClient. Works with any server exposing /chat/completions + /models: Ollama,
 * LM Studio, llama.cpp server, OpenAI, OpenRouter, ...
 *
 * <p>Uses Java's built-in {@link HttpClient} (no extra dependencies) and Gson for JSON.</p>
 */
public final class LlmClient {
    private final HttpClient httpClient;
    private final Gson gson = new Gson();

    public LlmClient() {
        this.httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30))
            .build();
    }

    /** One tool call the model requested. */
    public record ToolCall(String id, String name, String arguments) {}

    /** One model response: optional text plus any tool calls it requested. */
    public record Completion(String text, String finishReason, List<ToolCall> toolCalls) {
        public boolean hasToolCalls() {
            return toolCalls != null && !toolCalls.isEmpty();
        }
    }

    /**
     * Sends a chat completion request (non-streaming) and parses the response.
     *
     * @param baseUrl   server root, e.g. http://localhost:11434/v1
     * @param apiKey    optional Bearer token (may be null/empty)
     * @param model     model id
     * @param messages  the wire messages (system/user/assistant/tool)
     * @param tools     tool specs (may be null/empty)
     * @param maxTokens max completion tokens (may be null)
     */
    public Completion chatCompletion(
        final String baseUrl,
        final String apiKey,
        final String model,
        final List<JsonObject> messages,
        final JsonArray tools,
        final Integer maxTokens
    ) throws Exception {
        return chatCompletion(baseUrl, apiKey, model, messages, tools, maxTokens, 120);
    }

    public Completion chatCompletion(
        final String baseUrl,
        final String apiKey,
        final String model,
        final List<JsonObject> messages,
        final JsonArray tools,
        final Integer maxTokens,
        final int timeoutSeconds
    ) throws Exception {
        final JsonObject body = new JsonObject();
        body.addProperty("model", model);
        body.add("messages", gson.toJsonTree(messages));
        body.addProperty("stream", false);
        if (tools != null && !tools.isEmpty()) {
            body.add("tools", tools);
        }
        if (maxTokens != null) {
            body.addProperty("max_tokens", maxTokens);
        }

        // Disable chain-of-thought for speed. The NPC acts reactively in a fast-moving world, so
        // long reasoning passes are not worth the latency. Servers that use a chat template with a
        // thinking toggle need BOTH flags: enable_thinking=false plus reasoning_effort=none,
        // because a server-default reasoning_effort (e.g. high) conflicts with enable_thinking=false.
        final JsonObject thinkingKwargs = new JsonObject();
        thinkingKwargs.addProperty("enable_thinking", false);
        body.add("chat_template_kwargs", thinkingKwargs);
        body.addProperty("reasoning_effort", "none");

        final String root = baseUrl.trim();
        final String trimmed = root.endsWith("/") ? root.substring(0, root.length() - 1) : root;
        final HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create(trimmed + "/chat/completions"))
            .timeout(Duration.ofSeconds(Math.max(15, Math.min(600, timeoutSeconds))))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(body)));

        if (apiKey != null && !apiKey.isEmpty()) {
            builder.header("Authorization", "Bearer " + apiKey);
        }

        final HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        final int status = response.statusCode();
        final String responseBody = response.body();
        if (status < 200 || status >= 300) {
            throw new RuntimeException("HTTP " + status + ": " + responseBody.substring(0, Math.min(500, responseBody.length())));
        }

        return parseCompletion(responseBody);
    }

    /** Parses a chat completion response into a {@link Completion}. */
    public Completion parseCompletion(final String responseBody) {
        final JsonObject json = JsonParser.parseString(responseBody).getAsJsonObject();
        final JsonArray choices = json.getAsJsonArray("choices");
        if (choices == null || choices.isEmpty()) {
            return new Completion(null, null, List.of());
        }

        final JsonObject choice = choices.get(0).getAsJsonObject();
        final String finishReason = choice.has("finish_reason") && !choice.get("finish_reason").isJsonNull()
            ? choice.get("finish_reason").getAsString()
            : null;

        final JsonObject message = choice.has("message") ? choice.getAsJsonObject("message") : null;
        String text = null;
        if (message != null && message.has("content") && !message.get("content").isJsonNull()) {
            text = message.get("content").getAsString();
        }

        final List<ToolCall> toolCalls = new ArrayList<>();
        if (message != null && message.has("tool_calls") && message.get("tool_calls").isJsonArray()) {
            for (final JsonElement tcElement : message.getAsJsonArray("tool_calls")) {
                final JsonObject tc = tcElement.getAsJsonObject();
                final String parsedId = tc.has("id") && !tc.get("id").isJsonNull()
                    ? tc.get("id").getAsString()
                    : "";
                final String id = parsedId.isBlank()
                    ? "call_" + java.util.UUID.randomUUID()
                    : parsedId;
                final JsonObject function = tc.has("function") ? tc.getAsJsonObject("function") : null;
                final String name = function != null && function.has("name") ? function.get("name").getAsString() : "";
                final JsonElement argumentsElement = function != null ? function.get("arguments") : null;
                final String arguments = argumentsElement == null || argumentsElement.isJsonNull()
                    ? "{}"
                    : argumentsElement.isJsonPrimitive()
                        ? argumentsElement.getAsString()
                        : argumentsElement.toString();
                toolCalls.add(new ToolCall(id, name, arguments));
            }
        }

        return new Completion(text, finishReason, toolCalls);
    }

    /**
     * Queries the server for the model's REAL context window (in tokens), mirroring the Daily app's
     * fetchServerInfo: first the native llama.cpp endpoints at the server root (/slots n_ctx — what
     * the running slot actually allocated, then /props default_generation_settings.n_ctx), then the
     * OpenAI-compatible /models context_length. The compaction gate must key off the ACTIVE window,
     * never the model max (a GPU-bound router can allocate far less than the model supports).
     *
     * @return the detected context window in tokens, or 0 if it couldn't be detected.
     */
    public int fetchContextWindow(final String baseUrl, final String apiKey, final String model) {
        final String root = trimTrailingSlash(baseUrl);
        // llama.cpp's native endpoints (slots, props) live at the server ROOT, not under the
        // OpenAI-compatible /v1 prefix (the router 404s /v1/slots).
        String nativeRoot = root;
        if (nativeRoot.endsWith("/v1")) {
            nativeRoot = nativeRoot.substring(0, nativeRoot.length() - 3);
        }

        // 1) GET /slots?model=... — the n_ctx the running slot actually allocated.
        try {
            final String encoded = model == null ? "" : java.net.URLEncoder.encode(model, java.nio.charset.StandardCharsets.UTF_8);
            final String body = get(nativeRoot + "/slots?model=" + encoded, apiKey);
            if (body != null) {
                final JsonElement parsed = JsonParser.parseString(body);
                if (parsed.isJsonArray()) {
                    for (final JsonElement element : parsed.getAsJsonArray()) {
                        if (element.isJsonObject() && element.getAsJsonObject().has("n_ctx")
                            && !element.getAsJsonObject().get("n_ctx").isJsonNull()) {
                            final int nCtx = element.getAsJsonObject().get("n_ctx").getAsInt();
                            if (nCtx > 0) {
                                return nCtx;
                            }
                        }
                    }
                }
            }
        } catch (final Exception ignored) {
            // Not a llama.cpp server (or slots unavailable); fall through.
        }

        // 2) GET /props — the server-wide default generation settings' n_ctx.
        try {
            final String body = get(nativeRoot + "/props", apiKey);
            if (body != null) {
                final JsonObject props = JsonParser.parseString(body).getAsJsonObject();
                if (props.has("default_generation_settings")) {
                    final JsonObject gen = props.getAsJsonObject("default_generation_settings");
                    if (gen.has("n_ctx") && !gen.get("n_ctx").isJsonNull()) {
                        final int nCtx = gen.get("n_ctx").getAsInt();
                        if (nCtx > 0) {
                            return nCtx;
                        }
                    }
                }
            }
        } catch (final Exception ignored) {
            // Fall through.
        }

        // 3) GET /models — the context_length the server reports for the loaded/configured model.
        try {
            final String body = get(root + "/models", apiKey);
            if (body != null) {
                final JsonObject json = JsonParser.parseString(body).getAsJsonObject();
                if (json.has("data") && json.get("data").isJsonArray()) {
                    for (final JsonElement element : json.getAsJsonArray("data")) {
                        if (!element.isJsonObject()) {
                            continue;
                        }
                        final JsonObject entry = element.getAsJsonObject();
                        final boolean matches = model == null || model.isEmpty()
                            || (entry.has("id") && model.equals(entry.get("id").getAsString()));
                        if (matches && entry.has("context_length") && !entry.get("context_length").isJsonNull()) {
                            final int contextLength = entry.get("context_length").getAsInt();
                            if (contextLength > 0) {
                                return contextLength;
                            }
                        }
                    }
                }
            }
        } catch (final Exception ignored) {
            // Fall through.
        }

        return 0;
    }

    /** Performs a GET request and returns the response body, or null on any failure. */
    private String get(final String url, final String apiKey) {
        try {
            final HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .GET();
            if (apiKey != null && !apiKey.isEmpty()) {
                builder.header("Authorization", "Bearer " + apiKey);
            }
            final HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                return null;
            }
            return response.body();
        } catch (final Exception e) {
            return null;
        }
    }

    /** Strips a single trailing slash from a base URL. */
    private static String trimTrailingSlash(final String url) {
        final String trimmed = url.trim();
        return trimmed.endsWith("/") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
    }

    /**
     * Lists the models available on the server (GET /models).
     */
    public List<String> listModels(final String baseUrl, final String apiKey) throws Exception {
        final String root = baseUrl.trim();
        final String trimmed = root.endsWith("/") ? root.substring(0, root.length() - 1) : root;
        final HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create(trimmed + "/models"))
            .timeout(Duration.ofSeconds(30))
            .GET();

        if (apiKey != null && !apiKey.isEmpty()) {
            builder.header("Authorization", "Bearer " + apiKey);
        }

        final HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new RuntimeException("HTTP " + response.statusCode() + ": " + response.body());
        }

        final JsonObject json = JsonParser.parseString(response.body()).getAsJsonObject();
        final List<String> models = new ArrayList<>();
        if (json.has("data") && json.get("data").isJsonArray()) {
            for (final JsonElement element : json.getAsJsonArray("data")) {
                final JsonObject model = element.getAsJsonObject();
                if (model.has("id")) {
                    models.add(model.get("id").getAsString());
                }
            }
        }
        return models;
    }
}