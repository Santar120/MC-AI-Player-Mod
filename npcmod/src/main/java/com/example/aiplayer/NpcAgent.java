package com.example.aiplayer;

import com.example.aiplayer.llm.LlmClient;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.decoration.Mannequin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The NPC's autonomy engine: builds the conversation wire, calls the LLM, executes any tool calls
 * it requests, and loops until the model stops asking for tools. Ported from the Daily app's
 * AgentEngine (non-streaming variant).
 *
 * <p>Runs off the server tick thread (called from {@code Util.backgroundExecutor()}) so LLM latency
 * never lags the game.</p>
 */
public final class NpcAgent {
    private static final Logger LOGGER = LoggerFactory.getLogger(NpcAgent.class);

    /**
     * The context window detected from the LLM server (tokens), 0 = not yet detected. Learned once
     * per server session via {@link #detectContextWindowAsync}, mirroring the Daily app's
     * fetchServerInfo (the slot's active n_ctx, not the model max).
     */
    private static final java.util.concurrent.atomic.AtomicInteger DETECTED_CONTEXT_WINDOW =
        new java.util.concurrent.atomic.AtomicInteger(0);
    private static final java.util.concurrent.atomic.AtomicBoolean CONTEXT_DETECT_ATTEMPTED =
        new java.util.concurrent.atomic.AtomicBoolean(false);

    /**
     * Returns the context window detected from the LLM server (tokens), or 0 if detection hasn't
     * run yet or failed. Used by the config screen to show the user the real value behind
     * "context window = 0 (auto)".
     */
    public static int getDetectedContextWindow() {
        return DETECTED_CONTEXT_WINDOW.get();
    }

    /**
     * Kicks off a one-shot background detection of the LLM server's real context window, so the
     * debug-tick display and the sleep gate measure against the actual limit instead of the 8192
     * fallback. No-op if detection already ran, the config has a manual override, or no LLM is
     * configured. Detection runs on the background executor (never blocks the server tick).
     */
    public static void detectContextWindowAsync(final MinecraftServer server) {
        if (CONTEXT_DETECT_ATTEMPTED.getAndSet(true)) {
            return; // Already attempted this session.
        }
        final NpcConfig config = NpcConfig.load(server);
        if (!config.isConfigured() || config.getContextWindow() > 0) {
            return; // Nothing to detect against, or a manual override is set.
        }
        net.minecraft.util.Util.backgroundExecutor().execute(() -> {
            try {
                final int detected = new LlmClient().fetchContextWindow(
                    config.getBaseUrl(), config.getApiKey(), config.getModel());
                if (detected > 0) {
                    DETECTED_CONTEXT_WINDOW.set(detected);
                    LOGGER.info("AI Player detected LLM context window: {} tokens", detected);
                } else {
                    LOGGER.info("AI Player could not detect the LLM context window; using the 8192 fallback");
                }
            } catch (final Exception e) {
                LOGGER.warn("AI Player context-window detection failed: {}", e.getMessage());
            }
        });
    }

    /** chars / 4 ~= tokens (Daily's estimateTokens). */
    private static int estimateTokens(final String text) {
        return Math.max(1, text.length() / 4);
    }

    private final MinecraftServer server;
    private final Mannequin npc;
    private final NpcConfig config;
    private final LlmClient llmClient;
    private final NpcToolRegistry tools;

    public NpcAgent(final MinecraftServer server, final Mannequin npc, final NpcConfig config, final LlmClient llmClient) {
        this.server = server;
        this.npc = npc;
        this.config = config;
        this.llmClient = llmClient;
        this.tools = new NpcToolRegistry(server, npc);
    }

    /**
     * Runs one full agent turn: build the wire from the session + memories, call the LLM, execute
     * tool calls, and repeat until the model produces a final text response (no tool calls) or the
     * step limit is hit. Returns the NPC's final text response (may be null).
     */
    public String runTurn(final String userMessage) {
        final List<NpcMemory> memories = NpcMemory.load(server, npc.getUUID());
        final List<NpcSession> session = NpcSession.load(server, npc.getUUID());

        // Record the user message in the session.
        final NpcSession userMsg = new NpcSession(NpcSession.ROLE_USER, userMessage);
        NpcSession.append(server, npc.getUUID(), userMsg);
        session.add(userMsg);

        // Build the wire: system prompt + summary + memories + history + user message.
        final List<JsonObject> messages = buildWire(session, memories);
        final JsonArray toolSpecs = tools.specs();

        int step = 0;
        // Bounded runaway guard: the NPC can chain up to 24 tool-steps in one turn (enough to carry
        // out a multi-step plan like "mine until stone" or "eat 3 fish"), but never loop forever.
        final int maxSteps = 24;
        while (step < maxSteps) {
            step++;

            final LlmClient.Completion completion;
            try {
                completion = llmClient.chatCompletion(
                    config.getBaseUrl(),
                    config.getApiKey(),
                    config.getModel(),
                    messages,
                    toolSpecs,
                    config.getMaxTokens()
                );
            } catch (final Exception e) {
                LOGGER.error("LLM call failed for NPC {}", npc.getUUID(), e);
                final NpcSession errorMsg = new NpcSession(NpcSession.ROLE_SYSTEM, "LLM error: " + e.getMessage());
                NpcSession.append(server, npc.getUUID(), errorMsg);
                return null;
            }

            // No tool calls -> final response.
            if (!completion.hasToolCalls()) {
                final String text = completion.text() != null ? completion.text().trim() : "";
                if (!text.isEmpty()) {
                    final NpcSession assistantMsg = new NpcSession(NpcSession.ROLE_ASSISTANT, text);
                    NpcSession.append(server, npc.getUUID(), assistantMsg);
                }
                return text;
            }

            // The model asked for tools: append the assistant message with tool_calls, then each
            // tool's result as a tool message.
            final JsonObject assistantMessage = new JsonObject();
            assistantMessage.addProperty("role", "assistant");
            assistantMessage.add("content", completion.text() != null ? com.google.gson.JsonNull.INSTANCE : new com.google.gson.JsonPrimitive(""));
            final JsonArray toolCallsArray = new JsonArray();
            for (final LlmClient.ToolCall call : completion.toolCalls()) {
                final JsonObject tc = new JsonObject();
                tc.addProperty("id", call.id());
                tc.addProperty("type", "function");
                final JsonObject function = new JsonObject();
                function.addProperty("name", call.name());
                function.addProperty("arguments", call.arguments());
                tc.add("function", function);
                toolCallsArray.add(tc);
            }
            assistantMessage.add("tool_calls", toolCallsArray);
            messages.add(assistantMessage);

            for (final LlmClient.ToolCall call : completion.toolCalls()) {
                final String result = tools.execute(call.name(), call.arguments());
                final JsonObject toolMessage = new JsonObject();
                toolMessage.addProperty("role", "tool");
                toolMessage.addProperty("tool_call_id", call.id());
                toolMessage.addProperty("content", result);
                messages.add(toolMessage);

                // Record tool activity in the session.
                final NpcSession toolMsg = new NpcSession(NpcSession.ROLE_TOOL, result, call.name());
                NpcSession.append(server, npc.getUUID(), toolMsg);
            }
        }

        LOGGER.warn("NPC {} hit the step limit ({} steps)", npc.getUUID(), maxSteps);
        return null;
    }

    /**
     * Builds the conversation wire: system prompt, continuity summary (if any), recalled memories,
     * the non-archived session history, and the new user message.
     */
    private List<JsonObject> buildWire(final List<NpcSession> session, final List<NpcMemory> memories) {
        final List<JsonObject> messages = new ArrayList<>();

        // System prompt.
        final JsonObject system = new JsonObject();
        system.addProperty("role", "system");
        system.addProperty("content", buildSystemPrompt(memories));
        messages.add(system);

        // Recent chat heard from nearby players, so the NPC can see and respond to it.
        final java.util.List<String> recentChat = NpcManager.getRecentChat(npc.getUUID());
        if (!recentChat.isEmpty()) {
            final StringBuilder chatSb = new StringBuilder("Recent chat from nearby players (respond to what they actually said):\n");
            for (final String line : recentChat) {
                chatSb.append("- ").append(line).append("\n");
            }
            final JsonObject chatMsg = new JsonObject();
            chatMsg.addProperty("role", "system");
            chatMsg.addProperty("content", chatSb.toString());
            messages.add(chatMsg);
        }

        // Recent observations of nearby player actions (observational learning), so the NPC can learn
        // patterns from what it watches players do (e.g. how they build).
        final java.util.List<String> observations = NpcManager.getRecentObservations(npc.getUUID());
        if (!observations.isEmpty()) {
            final StringBuilder obsSb = new StringBuilder("You've recently observed nearby players doing these things (learn from their patterns):\n");
            for (final String line : observations) {
                obsSb.append("- ").append(line).append("\n");
            }
            final JsonObject obsMsg = new JsonObject();
            obsMsg.addProperty("role", "system");
            obsMsg.addProperty("content", obsSb.toString());
            messages.add(obsMsg);
        }

        // Continuity summary (the latest non-archived summary message).
        for (final NpcSession msg : session) {
            if (msg.role.equals(NpcSession.ROLE_SUMMARY) && !msg.archived) {
                final JsonObject summary = new JsonObject();
                summary.addProperty("role", "system");
                summary.addProperty("content", "Earlier (continuity summary from the last sleep):\n" + msg.content);
                messages.add(summary);
            }
        }

        // Session history (non-archived user/assistant/tool messages).
        for (final NpcSession msg : session) {
            if (msg.archived || msg.role.equals(NpcSession.ROLE_SUMMARY)) {
                continue;
            }
            final JsonObject wire = new JsonObject();
            wire.addProperty("role", msg.role);
            wire.addProperty("content", msg.content);
            messages.add(wire);
        }

        return messages;
    }

    /** Builds the system prompt, including the NPC's identity, survival state, and recalled memories. */
    private String buildSystemPrompt(final List<NpcMemory> memories) {
        final String name = npc.getCustomName() != null ? npc.getCustomName().getString() : "an AI Player";
        final int hunger = NpcData.getHunger(npc);
        final StringBuilder sb = new StringBuilder();
        sb.append("You are ").append(name).append(", a player-like AI living in a Minecraft world. ");
        sb.append("You can move, look around, mine and gather resources, build, eat, chat with players, and remember things. ");
        sb.append("Act autonomously and stay in character. Use your tools to interact with the world.\n\n");

        // Personality: a soft guide that nudges behavior but doesn't hard-override the LLM's agency.
        final String personality = NpcData.getPersonality(npc);
        sb.append("Your personality: ").append(NpcPersonality.describe(personality)).append(" ");
        if (NpcData.getGrow(npc)) {
            sb.append("This personality is part of who you are, but you can grow and change over time based on your ");
            sb.append("experiences and memories — you might become more good or evil, more chaotic or lawful, etc. ");
            sb.append("Let your personality influence your choices, but it's a guide, not a command: you still decide ");
            sb.append("your actions (even aggressive ones are your choice, not forced by your personality).\n");
        } else {
            sb.append("This personality is fixed and part of who you are — stay consistent with it.\n");
        }
        sb.append("\n");

        // Survival state so the NPC is aware of hunger/health without needing to call perceive.
        sb.append("Your current state: health ").append(String.format("%.1f", npc.getHealth()))
            .append("/").append(String.format("%.1f", npc.getMaxHealth()))
            .append(", hunger ").append(hunger).append("/20.");
        if (hunger <= 6) {
            sb.append(" You are HUNGRY — use the eat tool to eat food from your inventory right away.");
        }
        sb.append("\n");

        // Needs beyond hunger: comfort (restored by sleeping in a bed) and social (restored by being
        // near other players). Low needs nudge the NPC to address them.
        final int comfort = NpcData.getComfort(npc);
        final int social = NpcData.getSocial(npc);
        sb.append("Your needs: comfort ").append(comfort).append("/20, social ").append(social).append("/20.");
        if (comfort <= 6) {
            sb.append(" You're tired — find a bed and use the sleep tool to rest.");
        }
        if (social <= 6) {
            sb.append(" You're feeling lonely — seek out other players or your friends for company.");
        }
        sb.append("\n");

        // Mood: a lightweight emotional state derived from the NPC's needs, which colors how it acts
        // and talks. Let it inform your tone and choices (but it's a feeling, not a command).
        sb.append("Your mood: you are ").append(NpcData.describeMood(npc)).append(". Let this mood inform ");
        sb.append("your tone and choices — a joyful you might be playful, a struggling you might be urgent or weary.\n");

        // Long-term goal: a direction above short-term plans. When set, it gives the NPC purpose —
        // its plans and actions should ladder up toward this goal.
        final String goal = NpcData.getGoal(npc);
        if (goal != null) {
            sb.append("Your long-term goal: ").append(goal)
                .append(". This is your purpose — let your plans and actions work toward it. When you have no ");
            sb.append("immediate plan, ask yourself what step moves you toward this goal. You can change your goal ");
            sb.append("with the set_goal tool if your aspirations evolve.\n");
        }

        // Skills: proficiency that improves with practice. Higher skills mean the NPC gets better at
        // that activity over time.
        sb.append("Your skills: ").append(NpcData.describeSkills(npc))
            .append(". You get better at things you practice — mining, building, combat, fishing, and crafting.\n");

        // Nearby-player awareness, injected directly so the NPC knows when someone is right next to it
        // without having to call look_around/perceive first.
        final java.util.List<String> nearbyPlayers = new java.util.ArrayList<>();
        for (final net.minecraft.server.level.ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player.distanceTo(npc) < 16) {
                nearbyPlayers.add(player.getGameProfile().name());
            }
        }
        if (!nearbyPlayers.isEmpty()) {
            sb.append("Players near you right now: ").append(String.join(", ", nearbyPlayers))
                .append(". They are close enough to talk to — acknowledge them and respond to what they say.\n");
        } else {
            sb.append("No players are near you right now.\n");
        }

        // Nearby AI Players (other NPCs), so they can notice and interact with each other — converse,
        // trade, or build together. This is the seed of multi-NPC social behavior.
        final java.util.List<String> nearbyNpcs = new java.util.ArrayList<>();
        for (final UUID otherUuid : NpcManager.trackedUuids()) {
            if (otherUuid.equals(npc.getUUID())) {
                continue; // skip self
            }
            for (final net.minecraft.server.level.ServerLevel otherLevel : server.getAllLevels()) {
                final net.minecraft.world.entity.Entity other = otherLevel.getEntity(otherUuid);
                if (other instanceof Mannequin && other.distanceTo(npc) < 16) {
                    final String otherName = other.getCustomName() != null ? other.getCustomName().getString() : "an AI Player";
                    nearbyNpcs.add(otherName);
                    break;
                }
            }
        }
        if (!nearbyNpcs.isEmpty()) {
            sb.append("Other AI Players near you right now: ").append(String.join(", ", nearbyNpcs))
                .append(". You can converse with them, trade items, or build together — they are like-minded beings like you.\n");
        }

        // Home & bed memory, so the NPC knows where it lives and can always find its way home.
        final net.minecraft.core.BlockPos home = NpcData.getHome(npc);
        final net.minecraft.core.BlockPos bed = NpcData.getBed(npc);
        if (home != null || bed != null) {
            sb.append("Your home: ");
            if (home != null) {
                sb.append("around (" + home.getX() + ", " + home.getY() + ", " + home.getZ() + ")");
            } else {
                sb.append("(not yet recorded)");
            }
            if (bed != null) {
                sb.append(", your bed at (" + bed.getX() + ", " + bed.getY() + ", " + bed.getZ() + ")");
            }
            sb.append(". You can return home to rest and be safe.\n");
        }

        // Blueprint damage awareness: if the NPC has a blueprint of what it built, tell it how many
        // blocks are currently missing or wrong (e.g. a hole a creeper blew in a wall), so it can
        // autonomously decide to repair with the repair tool.
        final int damagedBlocks = countBlueprintDamage();
        if (damagedBlocks > 0) {
            sb.append("WARNING: ").append(damagedBlocks).append(" block(s) of your structure are missing or damaged ")
                .append("(your blueprint doesn't match the world — maybe a creeper blew a hole). Use the repair tool ")
                .append("to fix them, gathering any material you're missing.\n");
        }

        // Time-of-day awareness, so the NPC knows whether it is day or night (e.g. to shelter at night).
        sb.append(describeTimeOfDay()).append("\n");

        // Weather awareness, so the NPC knows if it's raining/storming (e.g. to shelter or avoid
        // being caught outside in a thunderstorm).
        sb.append(describeWeather()).append("\n");
        sb.append("\n");

        // Behavioral guidance to prevent the runaway-loop / command-abuse issues.
        sb.append("Important rules:\n");
        sb.append("- Do NOT repeat the same action or message you already did recently. If you already said hello, do not say it again. Vary your behavior.\n");
        sb.append("- You get a turn every few seconds. You can chain several tool-steps within a turn, and your plan persists across turns — so work through your plan step by step rather than restarting it.\n");
        sb.append("- run_command is BLOCKED for server-changing commands (time, weather, give, tp, summon, kill, setblock, fill). It only works for inspecting your own state, e.g. 'data get entity @s Inventory'. Use mine_block/place_block/eat/say for actions.\n");
        sb.append("- To build, you must first GATHER materials (mine wood, collect blocks). Do not expect items to appear out of nowhere.\n");
        sb.append("- When hungry, EAT food you already have (use the eat tool) instead of asking others for it.\n");
        sb.append("- Prefer concrete actions (mine, gather, build, eat, talk) over idle 'hello' messages.\n");
        sb.append("- When a player talks to you, respond meaningfully to what they actually said.\n");
        sb.append("- If you get STUCK on an objective (e.g. you can't build a bed because you lack materials, or a step is blocked), ");
        sb.append("DON'T just stall or repeat the same failed action. Break the goal into SUB-GOALS and make progress on something ");
        sb.append("you CAN do meanwhile: gather the missing materials, explore, build something smaller, or set a new plan. A blocked ");
        sb.append("step is a reason to adapt, not to freeze. Use cancel_plan + set_plan to restructure when your current plan is stuck.\n\n");

        // Active plan (if any), so the NPC keeps working through it across turns.
        final NpcPlan plan = NpcPlan.load(server, npc.getUUID());
        if (plan != null && plan.status.equals(NpcPlan.STATUS_ACTIVE)) {
            sb.append("You have an ACTIVE PLAN you are working through:\n");
            sb.append("Goal: ").append(plan.goal).append("\n");
            if (!plan.prediction.isEmpty()) {
                sb.append("Your prediction: ").append(plan.prediction).append("\n");
            }
            sb.append("Progress: ").append(plan.progressLine()).append("\n");
            sb.append("Current step: ").append(plan.currentStepDescription()).append("\n");
            sb.append("Keep working through this plan step by step. After carrying out the current step, ");
            sb.append("check it against your prediction: if reality matches, use advance_plan to move on; ");
            sb.append("if reality diverged (e.g. you expected dirt but hit stone, or you predicted more food than you have), ");
            sb.append("use cancel_plan and set_plan to replan. Do NOT restart the plan from the beginning each turn.\n");
            sb.append("You can INTERRUPT your plan for something urgent (e.g. you get hungry, it starts getting dark, a player ");
            sb.append("needs you): handle the urgent thing first, then go BACK to this plan and continue where you left off — ");
            sb.append("don't abandon it unless it's genuinely no longer worth doing.\n\n");
        }

        if (!memories.isEmpty()) {
            sb.append("Your memories (durable facts you carry across sessions):\n");
            final List<NpcMemory> active = memories.stream()
                .filter(m -> m.status.equals(NpcMemory.STATUS_ACTIVE))
                .sorted((a, b) -> Double.compare(b.effectiveRelevance(), a.effectiveRelevance()))
                .limit(20)
                .toList();
            for (final NpcMemory memory : active) {
                sb.append("- [").append(memory.kind).append("] ").append(memory.text).append("\n");
            }
            sb.append("\n");
        }

        return sb.toString();
    }

    /**
     * Describes the current time of day for the NPC (day/night and an approximate clock), so it has
     * time awareness — e.g. to know it should shelter or gather before nightfall. The vanilla day
     * cycle is 24000 ticks: 0-12000 is day, 12000-24000 is night.
     */
    private String describeTimeOfDay() {
        final long dayTime = npc.level().getOverworldClockTime() % 24000L;
        final boolean isDay = dayTime < 12000L;
        // Map the 24000-tick cycle onto a 24-hour clock for a human-readable time.
        final int hour = (int) ((dayTime * 24L) / 24000L);
        final int minute = (int) (((dayTime * 24L * 60L) / 24000L) % 60L);
        final String phase = isDay ? "daytime" : "nighttime";
        return String.format("It is currently %s (about %02d:%02d in the day/night cycle).%s",
            phase, hour, minute, isDay ? "" : " Mobs spawn at night — consider sheltering or being careful.");
    }

    /**
     * Counts how many blocks in the NPC's blueprint are currently missing or wrong in the world
     * (e.g. a hole a creeper blew in a wall). Used to surface home damage in the prompt so the NPC
     * can autonomously decide to repair. Returns 0 if there's no blueprint.
     */
    private int countBlueprintDamage() {
        final net.minecraft.server.MinecraftServer srv = npc.level().getServer();
        if (srv == null) {
            return 0;
        }
        final NpcBlueprint blueprint = NpcBlueprint.load(srv, npc.getUUID());
        if (blueprint.isEmpty()) {
            return 0;
        }
        int damaged = 0;
        for (final java.util.Map.Entry<net.minecraft.core.BlockPos, String> entry : blueprint.entries()) {
            final net.minecraft.world.level.block.Block expectedBlock = NpcBlueprint.resolveBlock(entry.getValue());
            if (expectedBlock == null) {
                continue;
            }
            if (!npc.level().getBlockState(entry.getKey()).is(expectedBlock)) {
                damaged++;
            }
        }
        return damaged;
    }

    /**
     * Describes the current weather for the NPC (clear / raining / thundering), so it has weather
     * awareness — e.g. to know it should shelter from a storm or that rain is coming.
     */
    private String describeWeather() {
        if (npc.level().isThundering()) {
            return "The weather is a thunderstorm — lightning and heavy rain. Consider sheltering indoors.";
        }
        if (npc.level().isRaining()) {
            return "It's raining outside. You might want to shelter or bring an umbrella-equivalent (you don't have one, so just stay dry if you can).";
        }
        return "The weather is clear.";
    }

    /**
     * Estimates the context-window usage (0-100) of the current session, for the sleep gate.
     */
    public int estimateContextUsage() {
        final int[] usage = computeContextUsage();
        return usage[2]; // percentage
    }

    /**
     * Computes the NPC's context usage in detail: [usedTokens, windowTokens, percentage]. The window
     * is, in priority order: the manual contextWindow config override, the window detected from the
     * LLM server (the slot's real active n_ctx), or the 8192-token fallback (Daily's
     * fallbackContextWindow). When parallel_llm is set higher than 1, the effective window is divided
     * among the running NPCs (e.g. 4 parallel = each gets 1/4 of the window), so the sleep gate
     * triggers sooner. Used for the debug-tick display and the sleep gate.
     */
    public int[] computeContextUsage() {
        final List<NpcSession> session = NpcSession.load(server, npc.getUUID());
        int chars = 0;
        for (final NpcSession msg : session) {
            if (!msg.archived) {
                chars += msg.content.length();
            }
        }
        int windowTokens = 0;
        int windowSource = 0; // 0 = fallback, 1 = detected from the server, 2 = manual config override
        try {
            final NpcConfig config = NpcConfig.load(server);
            if (config.getContextWindow() > 0) {
                windowTokens = config.getContextWindow();
                windowSource = 2;
            } else if (DETECTED_CONTEXT_WINDOW.get() > 0) {
                windowTokens = DETECTED_CONTEXT_WINDOW.get();
                windowSource = 1;
            }
            final int parallel = Math.max(1, config.getParallelLlm());
            windowTokens = Math.max(1, windowTokens / parallel);
        } catch (final RuntimeException ignored) {
            // Fall back to the full window if the config can't be read.
        }
        if (windowTokens == 0) {
            windowTokens = 8192; // Daily's fallbackContextWindow, until detection lands.
        }
        // chars/4 ~= tokens (Daily's estimateTokens), applied to the character COUNT directly.
        // (Never estimateTokens(String.valueOf(chars)) — that measures the length of the number's
        // text, which is always a few characters, so usage would be pinned to ~1 token forever.)
        final int usedTokens = Math.max(1, chars / 4);
        final int percentage = Math.min(100, (usedTokens * 100) / windowTokens);
        return new int[] {usedTokens, windowTokens, percentage, windowSource};
    }
}