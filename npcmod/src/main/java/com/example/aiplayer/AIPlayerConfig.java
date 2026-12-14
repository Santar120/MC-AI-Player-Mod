package com.example.aiplayer;

import net.minecraftforge.common.ForgeConfigSpec;
import net.minecraftforge.fml.ModContainer;
import net.minecraftforge.fml.config.ModConfig;

/**
 * The mod's Forge config, registered with the mod container so it shows up in the in-game mod
 * settings screen (title screen → Mods → AI Player → Config) and is editable through the GUI.
 *
 * <p>This mirrors the settings in {@link NpcConfig} (the JSON config the mod actually uses at
 * runtime). The GUI config is the user-facing surface; on load/reload we sync these values into
 * the runtime {@code NpcConfig} so the two stay consistent. The config is stored as a TOML file in
 * the standard Forge config folder ({@code <minecraft>/config/aiplayer.toml}).</p>
 */
public final class AIPlayerConfig {
    private AIPlayerConfig() {}

    // ---- The spec (defines the editable fields + their defaults) ----

    public static final ForgeConfigSpec SPEC;

    public static final ForgeConfigSpec.ConfigValue<String> BASE_URL;
    public static final ForgeConfigSpec.ConfigValue<String> API_KEY;
    public static final ForgeConfigSpec.ConfigValue<String> MODEL;
    public static final ForgeConfigSpec.ConfigValue<Integer> SLEEP_THRESHOLD;
    public static final ForgeConfigSpec.ConfigValue<Integer> MAX_TOKENS;
    public static final ForgeConfigSpec.ConfigValue<Integer> PARALLEL_LLM;
    public static final ForgeConfigSpec.ConfigValue<Integer> CONTEXT_WINDOW;
    public static final ForgeConfigSpec.ConfigValue<Boolean> SPEECH_BUBBLES;
    public static final ForgeConfigSpec.ConfigValue<Boolean> DEBUG_TICKS;

    static {
        final ForgeConfigSpec.Builder builder = new ForgeConfigSpec.Builder();
        builder.comment("AI Player LLM configuration").push("llm");

        BASE_URL = builder
            .comment("The OpenAI-compatible LLM server base URL (e.g. https://your-server/v1/).")
            .define("baseUrl", "");
        API_KEY = builder
            .comment("The API key for the LLM server.")
            .define("apiKey", "");
        MODEL = builder
            .comment("The model to use (e.g. Qwen4-35B-A3B-4-SF). Use /ai-player config models to list available models.")
            .define("model", "");

        builder.pop();
        builder.comment("Autonomy / behavior settings").push("behavior");

        SLEEP_THRESHOLD = builder
            .comment("Context-usage percentage (1-100) at which an AI Player 'sleeps' (compacts its session). Default 80.")
            .defineInRange("sleepThreshold", 80, 1, 100);
        MAX_TOKENS = builder
            .comment("Maximum completion tokens per model step. Default 1024.")
            .defineInRange("maxTokens", 1024, 1, 32768);
        PARALLEL_LLM = builder
            .comment("How many AI Players can run LLM turns simultaneously (1-16). When >1, the context window is divided among them. Default 1.")
            .defineInRange("parallelLlm", 1, 1, 16);
        CONTEXT_WINDOW = builder
            .comment("The context window (tokens) that context usage is measured against. 0 = auto-detect from the LLM server (recommended; uses the slot's real active window). Set a positive value to override detection. Default 0.")
            .defineInRange("contextWindow", 0, 0, 100000000);
        SPEECH_BUBBLES = builder
            .comment("When true, what an AI Player says is shown in an overhead speech bubble above its head (like a villager) instead of spamming chat. Default true.")
            .define("speechBubbles", true);
        DEBUG_TICKS = builder
            .comment("When true, each autonomous AI tick is announced in chat (debug aid). Default false.")
            .define("debugTicks", false);

        builder.pop();
        SPEC = builder.build();
    }

    /**
     * Registers this config with the mod container so it appears in the in-game mod settings GUI.
     * Called once during mod construction.
     */
    public static void register(final ModContainer container) {
        // Use a distinct config file name ("aiplayer-settings.toml") so it doesn't collide with the
        // "aiplayer/" folder that holds the per-NPC JSON data. IMPORTANT: the fileName must include the
        // ".toml" extension — Forge uses a custom fileName as-is (it does NOT append the extension), so
        // omitting it makes the config loader fail with "No suitable format" (it can't infer a format
        // from a name with no extension).
        container.addConfig(new ModConfig(ModConfig.Type.COMMON, SPEC, container, "aiplayer-settings.toml"));
    }

    /**
     * Syncs the GUI config values into the runtime {@link NpcConfig} JSON (so the mod actually uses
     * what the user set in the GUI). Called on config load/reload.
     */
    public static void syncToRuntime(final net.minecraft.server.MinecraftServer server) {
        if (server == null) {
            return;
        }
        try {
            final NpcConfig config = NpcConfig.load(server);
            // Only apply GUI values that are actually SET (non-empty). The GUI config starts with empty
            // defaults, and blindly copying those would wipe out a working runtime config (e.g. a
            // baseUrl/model set via /ai-player config set), making the AI stop running. So we only
            // overwrite a field when the GUI has a non-empty value for it.
            if (isSet(BASE_URL.get())) {
                config.setBaseUrl(BASE_URL.get());
            }
            if (isSet(API_KEY.get())) {
                config.setApiKey(API_KEY.get());
            }
            if (isSet(MODEL.get())) {
                config.setModel(MODEL.get());
            }
            if (SLEEP_THRESHOLD.get() != null) {
                config.setSleepThreshold(SLEEP_THRESHOLD.get());
            }
            if (MAX_TOKENS.get() != null) {
                config.setMaxTokens(MAX_TOKENS.get());
            }
            if (PARALLEL_LLM.get() != null) {
                config.setParallelLlm(PARALLEL_LLM.get());
            }
            // Only apply a positive GUI value: 0 means "auto-detect", and the GUI default of 0
            // must not wipe a manual runtime override.
            if (CONTEXT_WINDOW.get() != null && CONTEXT_WINDOW.get() > 0) {
                config.setContextWindow(CONTEXT_WINDOW.get());
            }
            if (SPEECH_BUBBLES.get() != null) {
                config.setSpeechBubbles(SPEECH_BUBBLES.get());
            }
            if (DEBUG_TICKS.get() != null) {
                config.setDebugTicks(DEBUG_TICKS.get());
            }
            config.save(server);
        } catch (final RuntimeException ignored) {
            // Sync is best-effort; the runtime config remains whatever it was.
        }
    }

    /** Returns true if a string config value is set (non-null and non-blank). */
    private static boolean isSet(final String value) {
        return value != null && !value.trim().isEmpty();
    }
}