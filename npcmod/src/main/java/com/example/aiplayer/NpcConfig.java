package com.example.aiplayer;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.fml.loading.FMLPaths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Global LLM configuration, stored as readable JSON at {@code <minecraft>/config/aiplayer/config.json}
 * (the standard Forge config folder), so it persists across ALL worlds rather than being tied to a
 * single world save. Holds the OpenAI-compatible server connection (base URL, model, API key) and the
 * autonomy settings (context-window sleep threshold, max tokens, request timeout, parallel LLM,
 * debug ticks).
 */
public final class NpcConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger(NpcConfig.class);
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String CONFIG_DIR = "aiplayer";
    private static final String CONFIG_FILE = "config.json";

    /** Default context-usage percentage (0-100) at which an NPC "sleeps" (compacts). */
    public static final int DEFAULT_SLEEP_THRESHOLD = 80;
    /** Default max completion tokens per model step. */
    public static final int DEFAULT_MAX_TOKENS = 1024;
    /** Maximum time to wait for one LLM response. */
    public static final int DEFAULT_REQUEST_TIMEOUT_SECONDS = 120;

    private String baseUrl = "";
    private String apiKey = "";
    private String model = "";
    private int sleepThreshold = DEFAULT_SLEEP_THRESHOLD;
    private int maxTokens = DEFAULT_MAX_TOKENS;
    private int requestTimeoutSeconds = DEFAULT_REQUEST_TIMEOUT_SECONDS;
    /** When true, each autonomous AI tick is announced in chat (debug aid to see the cycle running). */
    private boolean debugTicks = false;
    /**
     * How many AI Players can run LLM turns simultaneously. When >1, the context window is divided
     * among them (e.g. 4 parallel = each NPC effectively gets 1/4 of the window). When 1 (default),
     * turns run one at a time using the full window.
     */
    private int parallelLlm = 1;
    /**
     * The context window (tokens) that context usage is measured against. 0 (default) = auto-detect
     * from the LLM server at startup (the real active window, e.g. the slot's n_ctx), falling back
     * to 8192 if detection fails. Set a positive value to override detection manually.
     */
    private int contextWindow = 0;
    /**
     * When true (default), what an AI Player says is shown in an overhead speech bubble above its
     * head (like a villager) instead of spamming chat. When false, speech falls back to chat-only.
     */
    private boolean speechBubbles = true;

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(final String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(final String apiKey) {
        this.apiKey = apiKey;
    }

    public String getModel() {
        return model;
    }

    public void setModel(final String model) {
        this.model = model;
    }

    public int getSleepThreshold() {
        return sleepThreshold;
    }

    public void setSleepThreshold(final int sleepThreshold) {
        this.sleepThreshold = Math.max(1, Math.min(100, sleepThreshold));
    }

    public int getMaxTokens() {
        return maxTokens;
    }

    public void setMaxTokens(final int maxTokens) {
        this.maxTokens = maxTokens;
    }

    public int getRequestTimeoutSeconds() {
        return requestTimeoutSeconds;
    }

    public void setRequestTimeoutSeconds(final int requestTimeoutSeconds) {
        this.requestTimeoutSeconds = Math.max(15, Math.min(600, requestTimeoutSeconds));
    }

    /** Returns whether autonomous AI ticks are announced in chat (debug aid). */
    public boolean isDebugTicks() {
        return debugTicks;
    }

    public void setDebugTicks(final boolean debugTicks) {
        this.debugTicks = debugTicks;
    }

    /** Returns how many AI Players can run LLM turns simultaneously (1 = one at a time). */
    public int getParallelLlm() {
        return parallelLlm;
    }

    /** Sets how many AI Players can run LLM turns simultaneously (min 1, max 16). */
    public void setParallelLlm(final int parallelLlm) {
        this.parallelLlm = Math.max(1, Math.min(16, parallelLlm));
    }

    /** Returns the context window (tokens) to measure usage against; 0 = auto-detect from the server. */
    public int getContextWindow() {
        return contextWindow;
    }

    /** Sets the context window (tokens) to measure usage against; 0 = auto-detect from the server. */
    public void setContextWindow(final int contextWindow) {
        this.contextWindow = Math.max(0, contextWindow);
    }

    /** Returns whether NPC speech is shown in overhead bubbles instead of chat. */
    public boolean isSpeechBubbles() {
        return speechBubbles;
    }

    /** Sets whether NPC speech is shown in overhead bubbles instead of chat. */
    public void setSpeechBubbles(final boolean speechBubbles) {
        this.speechBubbles = speechBubbles;
    }

    /** Returns whether an LLM connection is configured (base URL + model set). */
    public boolean isConfigured() {
        return baseUrl != null && !baseUrl.isEmpty() && model != null && !model.isEmpty();
    }

    /**
     * Returns the global config file path: {@code <minecraft>/config/aiplayer/config.json}. This is
     * the standard Forge config folder, so the config persists across all worlds (it's not tied to a
     * single world save). The server argument is kept for signature compatibility but isn't used.
     */
    private static Path getConfigPath(final MinecraftServer server) {
        return FMLPaths.CONFIGDIR.get().resolve(CONFIG_DIR).resolve(CONFIG_FILE);
    }

    /** Loads the config from disk, or returns defaults if none exists. */
    public static NpcConfig load(final MinecraftServer server) {
        final NpcConfig config = new NpcConfig();
        try {
            final Path path = getConfigPath(server);
            if (Files.exists(path)) {
                final JsonObject json = JsonParser.parseString(Files.readString(path, StandardCharsets.UTF_8)).getAsJsonObject();
                if (json.has("baseUrl")) {
                    config.baseUrl = json.get("baseUrl").getAsString();
                }
                if (json.has("apiKey")) {
                    config.apiKey = json.get("apiKey").getAsString();
                }
                if (json.has("model")) {
                    config.model = json.get("model").getAsString();
                }
                if (json.has("sleepThreshold")) {
                    config.sleepThreshold = json.get("sleepThreshold").getAsInt();
                }
                if (json.has("maxTokens")) {
                    config.maxTokens = json.get("maxTokens").getAsInt();
                }
                if (json.has("requestTimeoutSeconds")) {
                    config.setRequestTimeoutSeconds(json.get("requestTimeoutSeconds").getAsInt());
                }
                if (json.has("debugTicks")) {
                    config.debugTicks = json.get("debugTicks").getAsBoolean();
                }
                if (json.has("parallelLlm")) {
                    config.parallelLlm = json.get("parallelLlm").getAsInt();
                }
                if (json.has("contextWindow")) {
                    config.contextWindow = json.get("contextWindow").getAsInt();
                }
                if (json.has("speechBubbles")) {
                    config.speechBubbles = json.get("speechBubbles").getAsBoolean();
                }
            }
        } catch (final IOException | RuntimeException e) {
            LOGGER.error("Failed to load AI Player config", e);
        }
        return config;
    }

    /** Saves the config to disk as readable JSON. */
    public void save(final MinecraftServer server) {
        try {
            final Path path = getConfigPath(server);
            Files.createDirectories(path.getParent());

            final JsonObject json = new JsonObject();
            json.addProperty("baseUrl", baseUrl);
            json.addProperty("apiKey", apiKey);
            json.addProperty("model", model);
            json.addProperty("sleepThreshold", sleepThreshold);
            json.addProperty("maxTokens", maxTokens);
            json.addProperty("requestTimeoutSeconds", requestTimeoutSeconds);
            json.addProperty("debugTicks", debugTicks);
            json.addProperty("parallelLlm", parallelLlm);
            json.addProperty("contextWindow", contextWindow);
            json.addProperty("speechBubbles", speechBubbles);

            Files.writeString(path, GSON.toJson(json), StandardCharsets.UTF_8);
        } catch (final IOException e) {
            LOGGER.error("Failed to save AI Player config", e);
        }
    }
}