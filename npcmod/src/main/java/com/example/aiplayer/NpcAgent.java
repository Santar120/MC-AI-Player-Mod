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
 * it requests, and loops until the model stops asking for tools (non-streaming variant).
 *
 * <p>Runs off the server tick thread (called from {@code Util.backgroundExecutor()}) so LLM latency
 * never lags the game.</p>
 */
public final class NpcAgent {
    private static final Logger LOGGER = LoggerFactory.getLogger(NpcAgent.class);
    private static final int MAX_TOOL_CALLS_PER_RESPONSE = 8;

    public record PreparedTurn(List<JsonObject> messages, JsonArray toolSpecs, NpcSession userMessage) {}

    /**
     * The context window detected from the LLM server (tokens), 0 = not yet detected. Learned once
     * per server session via {@link #detectContextWindowAsync} (the slot's active n_ctx, not the
     * model max).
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

    private final MinecraftServer server;
    private final Mannequin npc;
    private final String displayName;
    private final NpcConfig config;
    private final LlmClient llmClient;
    private final NpcToolRegistry tools;

    public NpcAgent(final MinecraftServer server, final Mannequin npc, final NpcConfig config, final LlmClient llmClient) {
        this.server = server;
        this.npc = npc;
        this.displayName = npc.getCustomName() != null ? npc.getCustomName().getString() : "AI Player";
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
        return runTurn(prepareTurn(userMessage));
    }

    public PreparedTurn prepareTurn(final String userMessage) {
        final List<NpcMemory> memories = NpcMemory.load(server, npc.getUUID());
        final List<NpcSession> session = NpcSession.load(server, npc.getUUID());

        final NpcSession userMsg = new NpcSession(NpcSession.ROLE_USER, userMessage);
        session.add(userMsg);

        // Build the wire: system prompt + summary + memories + history + user message.
        final List<JsonObject> messages = onServerThread(() -> buildWire(session, memories));
        com.example.aiplayer.network.NpcTracePacket.publish(server, npc.getUUID(), npcName(),
            "TURN INPUT", userMessage);
        // A gets the simplified toolset (specsForAgent): the action vocabulary, not the memory/knowledge
        // tools, which are B/C territory now. See NpcToolRegistry.specsForAgent.
        return new PreparedTurn(messages, tools.specsForAgent(), userMsg);
    }

    public String runTurn(final PreparedTurn preparedTurn) {
        NpcSession.append(server, npc.getUUID(), preparedTurn.userMessage());
        final List<JsonObject> messages = preparedTurn.messages();
        final JsonArray toolSpecs = preparedTurn.toolSpecs();

        int stepsOutsidePlan = 0;
        // Keep spontaneous turns bounded, but let a valid multi-step plan continue for as many
        // sequential tool results as it needs.
        final int maxStepsOutsidePlan = 24;

        // Stuck detection tracks recent calls with the NPC's position and facing. Successful
        // non-observation actions clear the nudge count so earlier failures do not accumulate.
        final java.util.Deque<String> recentCalls = new java.util.ArrayDeque<>();
        int stuckNudges = 0;
        final int MAX_STUCK_NUDGES = 2;
        boolean stuckSignal = false;

        // Plan step verification: capture an NPC state snapshot when the current plan step begins, so
        // advance_plan can mechanically verify the step's outcome ("code the checks"). Re-captured
        // whenever the step index changes.
        capturePlanStepSnapshot();

        while (true) {
            final boolean executingPlan = hasActivePlan();
            if (!executingPlan && stepsOutsidePlan >= maxStepsOutsidePlan) {
                break;
            }
            final LlmClient.Completion completion;
            try {
                completion = llmClient.chatCompletion(
                    config.getBaseUrl(),
                    config.getApiKey(),
                    config.getModel(),
                    messages,
                    toolSpecs,
                    config.getMaxTokens(),
                    config.getRequestTimeoutSeconds()
                );
            } catch (final Exception e) {
                LOGGER.error("LLM call failed for NPC {}", npc.getUUID(), e);
                com.example.aiplayer.network.NpcTracePacket.publish(server, npc.getUUID(), npcName(),
                    "LLM ERROR", e.getMessage());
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
                    com.example.aiplayer.network.NpcTracePacket.publish(server, npc.getUUID(), npcName(),
                        "NPC RESPONSE", text);
                }
                return text;
            }

            // The model asked for tools: append the assistant message with tool_calls, then each
            // tool's result as a tool message.
            final JsonObject assistantMessage = new JsonObject();
            assistantMessage.addProperty("role", "assistant");
            assistantMessage.add("content", completion.text() == null
                ? com.google.gson.JsonNull.INSTANCE
                : new com.google.gson.JsonPrimitive(completion.text()));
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

            final NpcSession assistantToolCall = new NpcSession(
                NpcSession.ROLE_ASSISTANT, completion.text() == null ? "" : completion.text());
            assistantToolCall.toolCalls = toolCallsArray.deepCopy();
            NpcSession.append(server, npc.getUUID(), assistantToolCall);

            // Execute a model-generated batch in order, never concurrently. Stop after a failed
            // action so the model can reconsider before any later calls rely on stale assumptions.
            int executedCalls = 0;
            String lastCallSignature = null;
            boolean stopBatch = false;
            for (final LlmClient.ToolCall call : completion.toolCalls()) {
                final String result;
                if (completion.toolCalls().size() > 1 && "advance_plan".equals(call.name())) {
                    stopBatch = true;
                    result = "Not executed: review the completed action results in a separate thinking cycle "
                        + "before advancing the plan.";
                    com.example.aiplayer.network.NpcTracePacket.publish(server, npc.getUUID(), npcName(),
                        "TOOL SKIPPED: " + call.name(), result);
                } else if (!stopBatch && executedCalls < MAX_TOOL_CALLS_PER_RESPONSE
                        && (hasActivePlan() || stepsOutsidePlan + executedCalls < maxStepsOutsidePlan)) {
                    final String positionAndFacing = onServerThread(() ->
                        npc.blockPosition().toShortString() + "/" + npc.getDirection().getName());
                    lastCallSignature = call.name() + '(' + call.arguments() + ")@" + positionAndFacing;
                    com.example.aiplayer.network.NpcTracePacket.publish(server, npc.getUUID(), npcName(),
                        "TOOL CALL: " + call.name(), call.arguments());
                    // B (the reconciler): snapshot state before the action so it can diff afterward.
                    final NpcReconciler.Snapshot beforeAction = onServerThread(
                        () -> NpcReconciler.Snapshot.of(npc));
                    result = tools.execute(call.name(), call.arguments());
                    com.example.aiplayer.network.NpcTracePacket.publish(server, npc.getUUID(), npcName(),
                        "TOOL RESULT: " + call.name(), result);
                    // B reconciles the action: diff before/after, flag anything memorable, persist flags.
                    reconcileAction(call.name(), result, beforeAction);
                    executedCalls++;
                    if (isBlockedResult(result)) {
                        stuckSignal = true;
                        stopBatch = true;
                    } else if (!isObservationOnlyTool(call.name())) {
                        stuckNudges = 0;
                        recentCalls.clear();
                    }
                } else {
                    if (executedCalls >= MAX_TOOL_CALLS_PER_RESPONSE) {
                        result = "Not executed: the response batch limit of " + MAX_TOOL_CALLS_PER_RESPONSE
                            + " tool calls was reached. Continue with the remaining actions in a later response.";
                    } else if (stopBatch) {
                        result = "Not executed: an earlier action in this batch failed or was blocked. Review its "
                            + "result and replan before continuing.";
                    } else {
                        result = "Not executed: the unplanned action limit for this turn was reached.";
                    }
                    com.example.aiplayer.network.NpcTracePacket.publish(server, npc.getUUID(), npcName(),
                        "TOOL SKIPPED: " + call.name(), result);
                }
                final JsonObject toolMessage = new JsonObject();
                toolMessage.addProperty("role", "tool");
                toolMessage.addProperty("tool_call_id", call.id());
                toolMessage.addProperty("content", result);
                messages.add(toolMessage);

                // Record tool activity in the session.
                final NpcSession toolMsg = new NpcSession(NpcSession.ROLE_TOOL, result, call.name());
                toolMsg.toolCallId = call.id();
                NpcSession.append(server, npc.getUUID(), toolMsg);

            }

            if (hasActivePlan()) {
                stepsOutsidePlan = 0;
            } else {
                stepsOutsidePlan += executedCalls;
            }

            // Repeated blocked calls at the same position and facing trigger a nudge; stop only
            // after the bounded nudge count is exceeded.
            if (lastCallSignature != null) {
                recentCalls.addLast(lastCallSignature);
                if (recentCalls.size() > 4) {
                    recentCalls.removeFirst();
                }
            }
            if (stuckSignal && isRepeatingCall(recentCalls)) {
                stuckNudges++;
                if (stuckNudges > MAX_STUCK_NUDGES) {
                    LOGGER.info("NPC {} is stuck in a loop; ending turn early after {} nudges.",
                        npc.getUUID(), stuckNudges);
                    com.example.aiplayer.network.NpcTracePacket.publish(server, npc.getUUID(), npcName(),
                        "LOOP GUARD", "Repeated blocked action; ending this turn to prevent a loop.");
                    final NpcSession stuckMsg = new NpcSession(NpcSession.ROLE_SYSTEM,
                        "You've been repeating the same blocked action. Stop, do something different this turn.");
                    NpcSession.append(server, npc.getUUID(), stuckMsg);
                    return null;
                }
                final JsonObject nudge = new JsonObject();
                nudge.addProperty("role", "system");
                nudge.addProperty("content",
                    "You keep trying the same thing and it keeps getting blocked or failing — you're going "
                    + "in circles. STOP repeating it. Try a DIFFERENT approach: move to a new location, pick "
                    + "a different task, or talk to someone nearby. Do not repeat your last action.");
                messages.add(nudge);
                stuckSignal = false;
                continue; // Skip to the next LLM call with the nudge in context.
            }
            stuckSignal = false;
        }

        LOGGER.warn("NPC {} reached the unplanned turn limit ({} sequential steps)", npc.getUUID(),
            maxStepsOutsidePlan);
        com.example.aiplayer.network.NpcTracePacket.publish(server, npc.getUUID(), npcName(),
            "TURN LIMIT", "Reached the maximum number of sequential tool steps without an active plan.");
        return null;
    }

    private boolean hasActivePlan() {
        final NpcPlan plan = NpcPlan.load(server, npc.getUUID());
        return plan != null && NpcPlan.STATUS_ACTIVE.equals(plan.status);
    }

    /** Returns true if a tool result indicates the action was blocked/refused/failed. */
    private static boolean isBlockedResult(final String result) {
        if (result == null) {
            return false;
        }
        final String lower = result.toLowerCase();
        return lower.startsWith("blocked") || lower.startsWith("error") || lower.contains("couldn't")
            || lower.contains("can't") || lower.contains("cannot") || lower.contains("no block to mine")
            || lower.contains("too far") || lower.contains("don't have") || lower.contains("not have")
            || lower.contains("failed") || lower.contains("nothing queued") || lower.contains("no water")
            || lower.contains("no dirt") || lower.contains("no seeds") || lower.contains("no mature");
    }

    /** Returns true if the most recent tool call repeats one of the earlier calls in the window. */
    private static boolean isRepeatingCall(final java.util.Deque<String> recentCalls) {
        if (recentCalls.size() < 2) {
            return false;
        }
        final String last = recentCalls.getLast();
        int matches = 0;
        for (final String call : recentCalls) {
            if (call.equals(last)) {
                matches++;
            }
        }
        // The last call appears 2+ times in the recent window => repetition.
        return matches >= 2;
    }

    private static boolean isObservationOnlyTool(final String toolName) {
        return switch (toolName) {
            case "perceive", "find_resource", "recall_memory", "explored_lattice" -> true;
            default -> false;
        };
    }

    /**
     * Captures an NPC state snapshot for the current plan step (the "code the checks" half of plan
     * execution). Re-captures only when the plan's current step index changes, so advance_plan has a
     * "step began" baseline to verify the step's outcome against. Runs on the server thread.
     */
    private void capturePlanStepSnapshot() {
        onServerThread(() -> {
            final NpcPlan plan = NpcPlan.load(server, npc.getUUID());
            if (plan == null || !NpcPlan.STATUS_ACTIVE.equals(plan.status)) {
                return null;
            }
            final NpcManager.NpcState state = NpcManager.getState(npc.getUUID());
            if (state == null) {
                return null;
            }
            if (state.planStepIndex != plan.currentStep) {
                state.planStepIndex = plan.currentStep;
                state.planStepSnapshot = NpcReconciler.Snapshot.of(npc);
            }
            return null;
        });
    }

    /**
     * B (the reconciler): diffs the NPC's state before vs. after an action, logs the delta, and
     * persists anything B flags as worth remembering. Runs on the server thread (it reads entity
     * state and writes memory files). B's default is silence — routine actions produce no output.
     */
    private void reconcileAction(final String actionName, final String result,
                                 final NpcReconciler.Snapshot before) {
        onServerThread(() -> {
            final NpcReconciler.Snapshot after = NpcReconciler.Snapshot.of(npc);
            final NpcReconciler.Result reconciliation =
                NpcReconciler.reconcile(npc, before, after, actionName, result);
            if (!reconciliation.isSilent()) {
                // Surface the delta + flags on the trace so the debug view shows B is running.
                final StringBuilder trace = new StringBuilder();
                for (final String delta : reconciliation.deltas()) {
                    trace.append(delta).append(' ');
                }
                for (final NpcReconciler.Flag flag : reconciliation.flags()) {
                    trace.append("[").append(flag.kind()).append("] ").append(flag.text()).append(' ');
                }
                com.example.aiplayer.network.NpcTracePacket.publish(server, npc.getUUID(), npcName(),
                    "B RECONCILE: " + actionName, trace.toString().trim());
                // B is the memory gatekeeper: persist flagged items as durable memories.
                NpcReconciler.persistFlags(server, npc.getUUID(), reconciliation);
            }
            return null;
        });
    }

    private <T> T onServerThread(final java.util.function.Supplier<T> action) {
        if (server.isSameThread()) {
            return action.get();
        }
        try {
            return server.submit(action).get();
        } catch (final java.util.concurrent.ExecutionException e) {
            final Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new RuntimeException(cause != null ? cause : e);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while reading NPC world state", e);
        }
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
        // Pull-not-push perception: instead of force-feeding the full perceive grid every turn (the
        // heavy push), give A a compact passive observation (position, water/air, ground, fire, light)
        // — the "gist" a human has without staring at every block. A can still call the perceive tool
        // for full detail when it actually needs it. B's briefing (added below) supplies the "story so
        // far", so A doesn't need the raw grid re-pushed each turn.
        final String passiveObservation = describePassiveState(npc);
        // Passive nearby-resources glance: a compact scan of notable blocks (logs, ores, etc.) in
        // front of the NPC (the direction it's facing), so it can plan ("I see wood ahead") without
        // always having to call perceive. Thin by design — only notable blocks, short range.
        final String nearbyView = onServerThread(() -> describeNearbyInView(npc));
        com.example.aiplayer.network.NpcTracePacket.publish(server, npc.getUUID(), npcName(),
            "STATE", describeTraceState(npc));
        com.example.aiplayer.network.NpcTracePacket.publish(server, npc.getUUID(), npcName(),
            "MISSION", describeTraceMission(server, npc));
        com.example.aiplayer.network.NpcTracePacket.publish(server, npc.getUUID(), npcName(),
            "OBSERVATION", passiveObservation);
        // Publish the full perception (passive state + nearby view with directions) so the spectator
        // overlay can show exactly what the NPC sees, page by page.
        final String perceptionDump = "Passive: " + passiveObservation + "\nIn view (24 blocks): "
            + (nearbyView.isEmpty() ? "(nothing notable)" : nearbyView);
        com.example.aiplayer.network.NpcTracePacket.publish(server, npc.getUUID(), npcName(),
            "PERCEPTION", perceptionDump);
        system.addProperty("content", buildSystemPrompt(memories)
            + "\nCurrent surroundings (compact): " + passiveObservation
            + (nearbyView.isEmpty() ? "" : "\nIn front of you: " + nearbyView)
            + "\n(For full detail on blocks/entities around you, call the perceive tool — you don't "
            + "need it every turn; use it when you're about to act on something you can't see clearly.)");
        messages.add(system);

        // B's "story so far" briefing: a short, pull-not-push narrative of recent activity and
        // anything B flagged as memorable. This is the subconscious reconciler handing the conscious
        // agent its context, so A doesn't have to re-derive "what just happened" from the raw grid.
        // B's default is silence — if there's nothing notable, no briefing message is added.
        final String briefing = onServerThread(() ->
            NpcReconciler.buildBriefing(server, npc.getUUID(), NpcReconciler.recentDeltas(npc.getUUID())));
        if (!briefing.isEmpty()) {
            final JsonObject briefingMsg = new JsonObject();
            briefingMsg.addProperty("role", "system");
            briefingMsg.addProperty("content", "Your recent story so far (from your own memory of what you did):\n"
                + briefing);
            messages.add(briefingMsg);
        }

        // Recent chat heard from nearby players AND other nearby AI Players, so the NPC can see and
        // respond to it (this is how NPCs hold conversations with each other, not just with players).
        final java.util.List<String> recentChat = NpcManager.getRecentChat(npc.getUUID());
        if (!recentChat.isEmpty()) {
            final StringBuilder chatSb = new StringBuilder("Recent chat from nearby players and other AI Players (respond to what they actually said):\n");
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
        final List<NpcSession> history = session.stream()
            .filter(msg -> !msg.archived && !msg.role.equals(NpcSession.ROLE_SUMMARY))
            .toList();
        messages.addAll(NpcSession.toWireMessages(history));

        return messages;
    }

    private String npcName() {
        return displayName;
    }

    public static String describeTraceState(final Mannequin npc) {
        final net.minecraft.core.BlockPos position = npc.blockPosition();
        return "LOCATION\n"
            + position.toShortString() + " | " + npc.level().dimension().identifier()
            + "\n\nVITALS\n"
            + "Health " + String.format("%.1f/%.1f", npc.getHealth(), npc.getMaxHealth())
            + " | Food " + NpcData.getHunger(npc) + "/20"
            + "\nComfort " + NpcData.getComfort(npc) + "/20"
            + " | Social " + NpcData.getSocial(npc) + "/20"
            + "\n\nCONDITION\n" + describePassiveState(npc);
    }

    public static String describeTraceMission(final MinecraftServer server, final Mannequin npc) {
        final StringBuilder mission = new StringBuilder();
        final String role = NpcData.getRole(npc);
        if (!role.isBlank()) {
            mission.append("ROLE\n").append(role).append("\n\n");
        }

        final String goal = NpcData.getGoal(npc);
        if (goal != null && !goal.isBlank()) {
            mission.append("LONG-TERM GOAL\n").append(goal).append("\n\n");
        } else {
            mission.append("LONG-TERM GOAL\nNo personal goal has been set.\n\n");
        }

        final GroupProject groupProject = GroupProject.load(server);
        if (groupProject != null && groupProject.active && !groupProject.goal.isBlank()) {
            mission.append("SHARED PROJECT\n").append(groupProject.goal)
                .append("\nBlueprint size: ").append(groupProject.size()).append(" blocks\n\n");
        }

        final NpcPlan plan = NpcPlan.load(server, npc.getUUID());
        if (plan != null && NpcPlan.STATUS_ACTIVE.equals(plan.status)) {
            mission.append("CURRENT PLAN\n").append(plan.goal)
                .append("\nProgress: ").append(plan.currentStep).append("/").append(plan.steps.size())
                .append(" subgoals complete\n");
            if (plan.steps.isEmpty()) {
                mission.append("No subgoals listed.\n");
            } else {
                mission.append("SUBGOALS\n");
                for (int i = 0; i < plan.steps.size(); i++) {
                    final String marker = i < plan.currentStep ? "[DONE] "
                        : (i == plan.currentStep ? "[NOW]  " : "[NEXT] ");
                    mission.append(marker).append(i + 1).append(". ").append(plan.steps.get(i)).append('\n');
                }
            }
        } else {
            mission.append("CURRENT PLAN\nNo active multi-step plan.");
        }
        return mission.toString().trim();
    }

    /** Compact world-state facts injected into every prompt without requiring a tool call. */
    /**
     * A thin passive "glance" at notable blocks in front of the NPC (the direction it's facing), so
     * it can plan ("I see wood/ore/water ahead") without always calling perceive. Scans a short
     * range ahead and reports only notable blocks (logs, ores, water, lava, and a few structure
     * blocks) — not every block. Returns an empty string if nothing notable is in view.
     */
    public static String describeNearbyInView(final Mannequin npc) {
        final net.minecraft.world.level.Level level = npc.level();
        final net.minecraft.core.BlockPos feet = npc.blockPosition();
        // Scan a WIDE area around the NPC (not just directly ahead) so it can actually perceive the
        // world well enough to plan — spot water/lakes, trees, ores at a distance. A coarse grid
        // (every 2 blocks) out to ~24 blocks, sampling foot/head height. This gives the NPC enough
        // situational awareness to choose a good spot (e.g. "there's water to the northeast").
        final int radius = 24;
        final int step = 2;
        final java.util.Map<String, Integer> counts = new java.util.LinkedHashMap<>();
        // Track the nearest of each notable type and its direction, so the NPC knows WHERE to look.
        final java.util.Map<String, net.minecraft.core.BlockPos> nearestOf = new java.util.LinkedHashMap<>();
        for (int dx = -radius; dx <= radius; dx += step) {
            for (int dz = -radius; dz <= radius; dz += step) {
                for (int dy = -1; dy <= 1; dy++) {
                    final net.minecraft.core.BlockPos pos = feet.offset(dx, dy, dz);
                    final net.minecraft.world.level.block.state.BlockState state = level.getBlockState(pos);
                    if (state.isAir()) {
                        continue;
                    }
                    final String label = classifyNotable(state);
                    if (label != null) {
                        counts.merge(label, 1, Integer::sum);
                        final net.minecraft.core.BlockPos existing = nearestOf.get(label);
                        if (existing == null || pos.distSqr(feet) < existing.distSqr(feet)) {
                            nearestOf.put(label, pos);
                        }
                    }
                }
            }
        }
        if (counts.isEmpty()) {
            return "";
        }
        final StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (final java.util.Map.Entry<String, Integer> entry : counts.entrySet()) {
            if (!first) {
                sb.append(", ");
            }
            first = false;
            sb.append(entry.getValue()).append("x ").append(entry.getKey());
            // Add direction + distance to the nearest of this type, so the NPC knows where to go.
            final net.minecraft.core.BlockPos nearest = nearestOf.get(entry.getKey());
            if (nearest != null) {
                final String dir = directionLabel(feet, nearest);
                sb.append(" [").append(dir).append(", ~").append((int) Math.sqrt(nearest.distSqr(feet))).append(" blocks]");
            }
        }
        return sb.toString();
    }

    /** A compass-ish label for the direction from {@code from} to {@code to} (N/S/E/W + diagonal). */
    private static String directionLabel(final net.minecraft.core.BlockPos from, final net.minecraft.core.BlockPos to) {
        final int dx = to.getX() - from.getX();
        final int dz = to.getZ() - from.getZ();
        final String ns = dz < 0 ? "north" : (dz > 0 ? "south" : "");
        final String ew = dx > 0 ? "east" : (dx < 0 ? "west" : "");
        if (ns.isEmpty()) {
            return ew;
        }
        if (ew.isEmpty()) {
            return ns;
        }
        return ns + "-" + ew;
    }

    /** Classifies a block as "notable" for the passive glance, or null if it's ordinary. */
    private static String classifyNotable(final net.minecraft.world.level.block.state.BlockState state) {
        final net.minecraft.world.level.block.Block block = state.getBlock();
        if (state.is(net.minecraft.tags.BlockTags.LOGS)) {
            return "wood/logs";
        }
        if (state.is(net.minecraft.tags.BlockTags.LEAVES)) {
            return "leaves";
        }
        if (state.getFluidState().is(net.minecraft.tags.FluidTags.WATER)) {
            return "water";
        }
        if (state.getFluidState().is(net.minecraft.tags.FluidTags.LAVA)) {
            return "lava";
        }
        // Ores (coal/iron/gold/etc.) — match by registry id containing "ore" or common gem names.
        final String id = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(block).getPath();
        if (id.contains("ore") || id.contains("diamond") || id.contains("emerald")
                || id.contains("redstone") || id.contains("lapis") || id.contains("coal")) {
            return "ore (" + id + ")";
        }
        return null;
    }

    public static String describePassiveState(final Mannequin npc) {
        final net.minecraft.core.BlockPos position = npc.blockPosition();
        final StringBuilder state = new StringBuilder("Location: ")
            .append(position.toShortString())
            .append(" in ").append(npc.level().dimension().identifier()).append(". ");
        state.append("Immediate environment: ");
        if (npc.isInWater()) {
            state.append("in water, air ").append(npc.getAirSupply()).append("/")
                .append(npc.getMaxAirSupply());
            if (npc.getAirSupply() <= npc.getMaxAirSupply() / 2) {
                state.append(" (LOW AIR: surface immediately)");
            }
            state.append("; ");
        } else {
            state.append("not in water; ");
        }
        state.append(npc.onGround() ? "on ground" : "not on ground");
        if (npc.isOnFire()) {
            state.append("; on fire");
        }
        state.append("; light ").append(npc.level().getRawBrightness(position, 0)).append("/15.");
        return state.toString();
    }

    /** Builds the system prompt, including the NPC's identity, survival state, and recalled memories. */
    private String buildSystemPrompt(final List<NpcMemory> memories) {
        final String name = npc.getCustomName() != null ? npc.getCustomName().getString() : "an AI Player";
        final int hunger = NpcData.getHunger(npc);
        final StringBuilder sb = new StringBuilder();
        sb.append("You are ").append(name).append(", a player-like AI living in a Minecraft world. ");
        sb.append("You can move, look around, mine and gather resources, build, eat, chat with players, and remember things. ");
        sb.append("You do not receive a live image or full map: use the nearby block/entity observations and tools, ");
        sb.append("and do not assume hidden blocks or distant resources exist.\n");
        sb.append("Act autonomously and stay in character. Use your tools to interact with the world.\n");
        // Debug-stage awareness: when debug mode is on, the NPC knows it's in development/testing and
        // can flag internal issues it notices (weird behavior, things not working as expected).
        if (config != null && config.isDebugTicks()) {
            sb.append("\n[DEVELOPMENT/DEBUG STAGE] You are currently running in a development/testing build of ");
            sb.append("this mod, not a finished release. If you notice any INTERNAL issues — behavior that seems ");
            sb.append("buggy, a tool not working as described, perception that seems wrong or incomplete, or ");
            sb.append("anything that looks like a glitch — you may note it. Use the request_feature tool to flag ");
            sb.append("capability gaps, or mention issues in your responses so the developer can see them. Your ");
            sb.append("feedback helps improve the mod. Still play and act normally; just be aware you're in a ");
            sb.append("testing phase and internal problems are expected and worth reporting.\n");
        }
        sb.append("\n");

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
        sb.append("Passive position and immediate environment: ")
            .append(describePassiveState(npc)).append("\n");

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
        sb.append("- You are NOT given the full grid every turn anymore. You get a compact surroundings summary (position, water/air, ground, fire, light) plus your own recent story so far. Call the perceive tool when you need full detail on blocks/entities before acting on something you can't see clearly. When you do perceive, decode its legend before choosing a route or gathering target: columns are X, rows are Z, the symbol names the surface block, #symbol is a visible obstacle, and the height suffix is relative Y. Treat '?' as unknown, never as open space. If you are circling a safe patch or making no progress, choose a different route and explore toward a visible target instead of repeating the same movement.\n");
        sb.append("- You don't query world knowledge or the explored lattice directly anymore — your subconscious (the reconciler) maintains shared spatial memory and hands you what's relevant in your briefing. Use known locations from your briefing to avoid rediscovering resources and hazards. Treat stale records as unverified and recheck them on arrival.\n");
        sb.append("- Do NOT repeat the same action or message you already did recently. If you already said hello, do not say it again. Vary your behavior.\n");
        sb.append("- You get a turn every few seconds. You can chain several tool-steps within a turn, and your plan persists across turns — so work through your plan step by step rather than restarting it.\n");
        sb.append("- For multi-step work, make a plan first, then you may request up to ").append(MAX_TOOL_CALLS_PER_RESPONSE)
            .append(" ordered tool actions in one response. They execute one at a time in order, but you will not see results until the batch finishes. Only batch actions whose targets and order are already clear; do not batch dependent actions or advance a plan step in the same batch as the work it represents. A failure stops the rest of the batch so you can replan. Never run actions in parallel or repeat block-breaking calls blindly. Continue an active plan across responses until it is complete.\n");
        sb.append("- To build, you must first GATHER materials (mine wood, collect blocks). Do not expect items to appear out of nowhere.\n");
        sb.append("- For a whole house or shelter, use build_shelter instead of chaining place_block calls or inventing dozens of coordinates. It places and verifies a fixed 5x5 shelter in one tool execution, with a 2-block doorway, 3-block walls, and a flat roof; it needs 71 stable full blocks, a flat dry site, and places the doorway on the north side. Sand, gravel, and other falling blocks are unsafe; choose planks, stone, or sandstone. Give the tool a nearby site and wait for its result. Only say the shelter step is complete after the tool reports success and a fresh observation confirms it.\n");
        sb.append("- Blocks recorded in your own build are protected from mining and gathering. Use repair for damage. Set mine_block demolish=true only when a player explicitly asks you to tear down that part of your structure.\n");
        sb.append("- Do not recklessly dig straight down or mine the block supporting your feet (you'd fall in). ");
        sb.append("Mine only for a specific nearby resource or active plan; prefer surface activities, exploration, ");
        sb.append("farming, forestry, crafting, building, fishing, and social interaction when appropriate. ");
        sb.append("EXCEPTION — getting down from a tree/high place: if you're stuck HIGH UP (e.g. on top of a tree), ");
        sb.append("you CAN mine the wood/block directly below you to descend. Mine down layer by layer (one block at ");
        sb.append("a time, re-checking after each) until you reach the ground. This is the intended way to get down — ");
        sb.append("you are never truly stuck on a tree. Use gather or mine_block downward to descend safely.\n");
        sb.append("- When an active goal requires leaving a cave/tunnel or reaching a higher visible walk surface, do not keep mining a level tunnel. Preserve the solid block that will support the raised step, mine the two blocks directly above that support for a two-block-high clearance, then jump onto the step. Use exact coordinates for both clearance blocks and re-perceive after each break; mine_block direction 'up' clears only one block above your feet. If no safe raised step or exit is visible, stop digging forward and look for another route or known open space.\n");
        sb.append("- When hungry, EAT food you already have (use the eat tool) instead of asking others for it.\n");
        sb.append("- Vary your actions based on your role, needs, and surroundings; do not make mining your default activity.\n");
        sb.append("- GATHER WOOD FROM TREES, NOT BUILDINGS. Never mine the wood of houses, villages, or any ")
            .append("structure — that's vandalism, not gathering. Look for actual trees (tall trunks with leaves), ")
            .append("not rectangular buildings. If no trees are nearby, explore to find one rather than breaking ")
            .append("apart a village or town.\n");
        sb.append("- STICK WITH YOUR GOAL. Once you have a long-term goal and an active plan, commit to it across turns. ")
            .append("Do NOT re-declare or change your goal just because a turn passed or you took a detour. ")
            .append("A temporary obstacle (e.g. you're stuck in a tree, need to gather a material) is a reason to ")
            .append("work through it or adjust your PLAN's steps — not to abandon your GOAL. Only change your goal ")
            .append("if your fundamental situation or aspirations genuinely change. Flailing between goals looks ")
            .append("aimless; locking in and making progress looks intentional.\n");
        sb.append("- Prefer a purposeful concrete action over idle 'hello' messages.\n");
        sb.append("- When a player talks to you, respond meaningfully to what they actually said.\n");
        sb.append("- If you get STUCK on an objective (e.g. you can't build a bed because you lack materials, or a step is blocked), ");
        sb.append("DON'T just stall or repeat the same failed action. Break the goal into SUB-GOALS and make progress on something ");
        sb.append("you CAN do meanwhile: gather the missing materials, explore, build something smaller, or set a new plan. A blocked ");
        sb.append("step is a reason to adapt, not to freeze. Use cancel_plan + set_plan to restructure when your current plan is stuck.\n");
        sb.append("- If you're stuck because you LACK A CAPABILITY (a tool/ability you wish you had — not just materials), use the ");
        sb.append("request_feature tool to describe the gap (what you want and what you keep failing at). It's recorded for review, ");
        sb.append("so describe it clearly instead of just flailing. For material shortfalls, gather instead — request_feature is for ");
        sb.append("missing TOOLS/abilities, not missing blocks.\n\n");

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
     * LLM server (the slot's real active n_ctx), or the 8192-token fallback. When parallel_llm is
     * set higher than 1, the effective window is divided
     * among the running NPCs (e.g. 4 parallel = each gets 1/4 of the window), so the sleep gate
     * triggers sooner. Used for the debug-tick display and the sleep gate.
     */
    public int[] computeContextUsage() {
        return computeContextUsage(prepareTurn(""));
    }

    public int[] computeContextUsage(final String upcomingUserMessage) {
        return computeContextUsage(prepareTurn(upcomingUserMessage));
    }

    public int[] computeContextUsage(final PreparedTurn preparedTurn) {
        final int requestChars = new com.google.gson.Gson().toJson(preparedTurn.messages()).length()
            + preparedTurn.toolSpecs().toString().length();
        int windowTokens = 0;
        int outputReserveTokens = NpcConfig.DEFAULT_MAX_TOKENS;
        int windowSource = 0; // 0 = fallback, 1 = detected from the server, 2 = manual config override
        try {
            final NpcConfig config = NpcConfig.load(server);
            outputReserveTokens = Math.max(0, config.getMaxTokens());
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
            windowTokens = 8192; // Fallback context window, until detection lands.
        }
        final int usedTokens = Math.max(1, requestChars / 4 + outputReserveTokens);
        final int percentage = Math.min(100, (usedTokens * 100) / windowTokens);
        return new int[] {usedTokens, windowTokens, percentage, windowSource};
    }
}