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

        final String root = baseUrl.trim();
        final String trimmed = root.endsWith("/") ? root.substring(0, root.length() - 1) : root;
        final HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create(trimmed + "/chat/completions"))
            .timeout(Duration.ofSeconds(3600))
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
                final String id = tc.has("id") && !tc.get("id").isJsonNull() ? tc.get("id").getAsString() : "";
                final JsonObject function = tc.has("function") ? tc.getAsJsonObject("function") : null;
                final String name = function != null && function.has("name") ? function.get("name").getAsString() : "";
                final String arguments = function != null && function.has("arguments") ? function.get("arguments").getAsString() : "{}";
                toolCalls.add(new ToolCall(id, name, arguments));
            }
        }

        return new Completion(text, finishReason, toolCalls);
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