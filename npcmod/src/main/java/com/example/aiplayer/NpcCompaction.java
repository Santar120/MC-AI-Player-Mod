package com.example.aiplayer;

import com.example.aiplayer.llm.LlmClient;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.decoration.Mannequin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The NPC's "sleep" (compaction) system, ported from the Daily app's compaction pipeline. When an
 * NPC's context window fills past its sleep threshold, it "sleeps": the live session is compressed
 * into a single continuity summary (so the NPC can keep going with a small context), and a REM-style
 * memory-verification pass runs over its durable memories (merging exact duplicates and archiving
 * stale, low-weight ones). After sleeping, the NPC wakes with the summary injected into its wire.
 *
 * <p>This runs off the server tick thread (called from {@code Util.backgroundExecutor()}) so the LLM
 * latency of the compaction never lags the game.</p>
 */
public final class NpcCompaction {
    private static final Logger LOGGER = LoggerFactory.getLogger(NpcCompaction.class);

    /** Recent session messages kept verbatim after a compaction (Daily's keepRecentTurns). */
    private static final int KEEP_RECENT_MESSAGES = 10;

    /** Stale-memory cutoff: unpinned, weight below this, and older than this many days get archived. */
    private static final double STALE_WEIGHT = 0.3;
    private static final double STALE_DAYS = 30.0;

    private final MinecraftServer server;
    private final Mannequin npc;
    private final NpcConfig config;
    private final LlmClient llmClient;
    private final NpcToolRegistry tools;

    public NpcCompaction(final MinecraftServer server, final Mannequin npc, final NpcConfig config, final LlmClient llmClient) {
        this.server = server;
        this.npc = npc;
        this.config = config;
        this.llmClient = llmClient;
        this.tools = new NpcToolRegistry(server, npc);
    }

    /**
     * Runs one full sleep cycle for the NPC: (1) a compaction pass that writes a continuity summary
     * and archives the old live messages, then (2) a REM memory-verification pass. Returns a short
     * human-readable report of what happened (for logging / the NPC's own awareness).
     */
    public String sleep() {
        final String summaryResult = runCompactionPass();
        final String tidyResult = runMemoryVerificationPass();
        final String dreamResult = runDreamPass();
        // C (the consolidator): compress the girthy action book (B's accumulated flags) into a thin
        // distilled summary. Runs as part of sleep; checks its own threshold internally, so it's a
        // no-op when there isn't enough material yet.
        final String consolidateResult = runConsolidationPass();
        final StringBuilder report = new StringBuilder();
        report.append("Slept. ").append(summaryResult).append(" ").append(tidyResult).append(" ")
            .append(dreamResult).append(" ").append(consolidateResult);
        LOGGER.info("NPC {} completed a sleep cycle: {}", npc.getUUID(), report);
        return report.toString();
    }

    /**
     * C's consolidation pass: if the NPC's action book (B-flagged memories) has gotten girthy, run
     * the consolidator to distill it. Returns a short report, or a no-op message when it didn't run.
     */
    private String runConsolidationPass() {
        try {
            final NpcConsolidator consolidator =
                new NpcConsolidator(server, npc.getUUID(), config, llmClient);
            if (!NpcConsolidator.shouldConsolidate(server, npc.getUUID())) {
                return "Action book not yet girthy; consolidation skipped.";
            }
            final String result = consolidator.consolidate();
            // Publish C's activity to the spectator overlay so you can see the consolidator running.
            final String npcName = npc.getCustomName() != null ? npc.getCustomName().getString() : "NPC";
            com.example.aiplayer.network.NpcTracePacket.publish(server, npc.getUUID(), npcName,
                "C CONSOLIDATE", result);
            return result;
        } catch (final Exception e) {
            LOGGER.error("Consolidation pass failed for NPC {}", npc.getUUID(), e);
            return "Consolidation skipped (error).";
        }
    }

    /**
     * The dream pass: while the NPC is asleep, it recalls one of its memories and forms a thought about
     * it — a small "dream" that makes sleep feel meaningful rather than just a compaction step. The
     * dream is recorded in the session so the NPC (and nearby players) can see what it dreamed about.
     */
    private String runDreamPass() {
        final List<NpcMemory> memories = NpcMemory.load(server, npc.getUUID());
        final List<NpcMemory> active = memories.stream()
            .filter(m -> m.status.equals(NpcMemory.STATUS_ACTIVE))
            .sorted((a, b) -> Double.compare(b.effectiveRelevance(), a.effectiveRelevance()))
            .toList();
        if (active.isEmpty()) {
            return "It had no memories to dream about.";
        }

        // Pick the most relevant memory to dream about.
        final NpcMemory dreamMemory = active.get(0);

        // Ask the LLM to form a short thought/dream about this memory (best-effort; skip if no LLM).
        String dream = null;
        if (config.isConfigured()) {
            try {
                final List<JsonObject> messages = new ArrayList<>();
                final JsonObject system = new JsonObject();
                system.addProperty("role", "system");
                system.addProperty("content", "You are an AI Player dreaming in your sleep. Reflect on the "
                    + "memory you were given and form ONE short thought or feeling about it (1-2 sentences), "
                    + "in first person, as a dream. Be brief and evocative.");
                messages.add(system);
                final JsonObject user = new JsonObject();
                user.addProperty("role", "user");
                user.addProperty("content", "Your memory: " + dreamMemory.text);
                messages.add(user);

                final LlmClient.Completion completion = llmClient.chatCompletion(
                    config.getBaseUrl(), config.getApiKey(), config.getModel(), messages, new JsonArray(),
                    config.getMaxTokens(), config.getRequestTimeoutSeconds());
                if (completion.text() != null && !completion.text().trim().isEmpty()) {
                    dream = completion.text().trim();
                }
            } catch (final Exception e) {
                LOGGER.debug("Dream pass LLM call failed for NPC {}", npc.getUUID(), e);
            }
        }

        // Record the dream in the session so it's part of the NPC's history.
        final String dreamText = dream != null
            ? "While asleep, I dreamed about: " + dreamMemory.text + ". My thought: " + dream
            : "While asleep, I dreamed about: " + dreamMemory.text + ".";
        NpcSession.append(server, npc.getUUID(), new NpcSession(NpcSession.ROLE_ASSISTANT, dreamText));
        return "It dreamed: \"" + (dream != null ? dream : dreamMemory.text) + "\"";
    }

    /**
     * The compaction pass: builds a wire from the live session plus the compaction instruction, lets
     * the model call the memory tools and {@code write_summary}, then archives the compacted messages
     * and stores the new continuity summary. Mirrors Daily's compactionPrompt.
     */
    private String runCompactionPass() {
        final List<NpcSession> session = NpcSession.load(server, npc.getUUID());
        final List<NpcMemory> memories = NpcMemory.load(server, npc.getUUID());

        // The previous continuity summary (if any), carried forward and merged into the new one.
        String previousSummary = "";
        for (final NpcSession msg : session) {
            if (msg.role.equals(NpcSession.ROLE_SUMMARY) && !msg.archived) {
                previousSummary = msg.content;
            }
        }

        // Build the wire: system prompt + the messages to compress + the compaction instruction.
        final List<JsonObject> messages = new ArrayList<>();
        final JsonObject system = new JsonObject();
        system.addProperty("role", "system");
        system.addProperty("content", buildCompactionSystemPrompt(previousSummary));
        messages.add(system);

        // The live (non-archived, non-summary) messages to compress.
        final List<NpcSession> liveMessages = session.stream()
            .filter(msg -> !msg.archived && !msg.role.equals(NpcSession.ROLE_SUMMARY))
            .toList();
        messages.addAll(NpcSession.toWireMessages(liveMessages));

        // The compaction user instruction.
        final JsonObject instruction = new JsonObject();
        instruction.addProperty("role", "user");
        instruction.addProperty("content", buildCompactionUserPrompt());
        messages.add(instruction);

        // Run the agent loop with the memory tools + write_summary so the model can extract memories
        // and store the continuity summary. We reuse the tool registry's execute for the memory tools
        // and handle write_summary specially (it stores the summary in the session).
        final String finalSummary = runCompactionAgentLoop(messages);

        // Archive the compacted live messages and store the new summary.
        archiveCompactedMessages(session, finalSummary);
        return "Compacted the session into a continuity summary"
            + (finalSummary == null ? "" : " (" + finalSummary.length() + " chars)") + ".";
    }

    /**
     * Runs the agent loop for the compaction pass: call the LLM, execute any tool calls (memory tools
     * via the registry; {@code write_summary} is intercepted to capture the summary), and repeat until
     * the model stops. Returns the summary written via write_summary (or null).
     */
    private String runCompactionAgentLoop(final List<JsonObject> messages) {
        final JsonArray toolSpecs = buildCompactionToolSpecs();
        String writtenSummary = null;

        int step = 0;
        final int maxSteps = 8;
        while (step < maxSteps) {
            step++;
            final LlmClient.Completion completion;
            try {
                completion = llmClient.chatCompletion(
                    config.getBaseUrl(), config.getApiKey(), config.getModel(), messages, toolSpecs,
                    config.getMaxTokens(), config.getRequestTimeoutSeconds()
                );
            } catch (final Exception e) {
                LOGGER.error("Compaction LLM call failed for NPC {}", npc.getUUID(), e);
                return writtenSummary;
            }

            if (!completion.hasToolCalls()) {
                // The model finished (possibly after writing the summary). Done.
                return writtenSummary;
            }

            // Append the assistant message with tool_calls.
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

            for (final LlmClient.ToolCall call : completion.toolCalls()) {
                String result;
                if ("write_summary".equals(call.name())) {
                    // Intercept write_summary: capture the summary instead of running a tool.
                    writtenSummary = extractSummaryArgument(call.arguments());
                    result = writtenSummary != null
                        ? "Summary stored (" + writtenSummary.length() + " characters)."
                        : "Error: 'summary' is required.";
                } else {
                    result = tools.execute(call.name(), call.arguments());
                }
                final JsonObject toolMessage = new JsonObject();
                toolMessage.addProperty("role", "tool");
                toolMessage.addProperty("tool_call_id", call.id());
                toolMessage.addProperty("content", result);
                messages.add(toolMessage);
            }
        }
        return writtenSummary;
    }

    /** Extracts the "summary" string from a write_summary tool-call arguments JSON. */
    private String extractSummaryArgument(final String argumentsJson) {
        try {
            final JsonObject args = com.google.gson.JsonParser.parseString(argumentsJson).getAsJsonObject();
            if (args.has("summary")) {
                final String summary = args.get("summary").getAsString().trim();
                return summary.isEmpty() ? null : summary;
            }
        } catch (final RuntimeException ignored) {
            // Malformed arguments; treat as no summary.
        }
        return null;
    }

    /**
     * Archives the live (non-archived, non-summary) session messages that were just compacted, and
     * appends the new continuity summary. Keeps the most recent {@link #KEEP_RECENT_MESSAGES} live
     * messages verbatim so the NPC doesn't lose the last few exchanges.
     */
    private void archiveCompactedMessages(final List<NpcSession> session, final String newSummary) {
        final List<NpcSession> rewritten = new ArrayList<>();
        // Identify the live messages to potentially archive.
        final List<NpcSession> liveMessages = new ArrayList<>();
        for (final NpcSession msg : session) {
            if (!msg.archived && !msg.role.equals(NpcSession.ROLE_SUMMARY)) {
                liveMessages.add(msg);
            }
        }
        // Archive all but the most recent KEEP_RECENT_MESSAGES live messages.
        final int keepFrom = Math.max(0, liveMessages.size() - KEEP_RECENT_MESSAGES);
        for (int i = 0; i < liveMessages.size(); i++) {
            final NpcSession msg = liveMessages.get(i);
            if (i < keepFrom) {
                msg.archived = true;
            }
            rewritten.add(msg);
        }

        // Remove old (archived) summaries and add the new one.
        rewritten.removeIf(msg -> msg.role.equals(NpcSession.ROLE_SUMMARY));
        if (newSummary != null && !newSummary.isEmpty()) {
            rewritten.add(new NpcSession(NpcSession.ROLE_SUMMARY, newSummary));
        }

        NpcSession.saveAll(server, npc.getUUID(), rewritten);
    }

    /**
     * The REM memory-verification pass: a mechanical defrag over the NPC's durable memories. Merges
     * exact duplicates (keeping the strongest copy) and archives stale, low-weight memories. Mirrors
     * Daily's tidy_memories. The judgment calls (near-duplicates, contradictions) are left to the
     * agent during normal operation; this is the deterministic cleanup that runs on sleep.
     */
    private String runMemoryVerificationPass() {
        final List<NpcMemory> memories = NpcMemory.load(server, npc.getUUID());
        final List<NpcMemory> active = memories.stream().filter(m -> m.status.equals(NpcMemory.STATUS_ACTIVE)).toList();

        // 1. Exact duplicates (case/whitespace-insensitive): keep the strongest, archive the rest.
        final Map<String, List<NpcMemory>> byText = new HashMap<>();
        for (final NpcMemory memory : active) {
            byText.computeIfAbsent(normalize(memory.text), k -> new ArrayList<>()).add(memory);
        }
        int merged = 0;
        for (final List<NpcMemory> group : byText.values()) {
            if (group.size() <= 1) {
                continue;
            }
            NpcMemory keep = group.get(0);
            for (final NpcMemory candidate : group) {
                if (candidate.effectiveRelevance() > keep.effectiveRelevance()) {
                    keep = candidate;
                }
            }
            for (final NpcMemory memory : group) {
                if (memory.id.equals(keep.id)) {
                    continue;
                }
                if (keep.sourceTurn.isEmpty()) {
                    keep.sourceTurn = memory.sourceTurn;
                }
                keep.weight = Math.min(1.0, Math.max(keep.weight, memory.weight));
                keep.updatedAt = java.time.Instant.now();
                memory.status = NpcMemory.STATUS_ARCHIVED;
                merged++;
            }
        }

        // 2. Stale low-weight: unpinned, weight below STALE_WEIGHT, older than STALE_DAYS days.
        final java.time.Instant staleCutoff = java.time.Instant.now().minusSeconds((long) (STALE_DAYS * 86_400));
        int stale = 0;
        for (final NpcMemory memory : memories) {
            if (memory.status.equals(NpcMemory.STATUS_ACTIVE)
                && !memory.pinned
                && memory.weight < STALE_WEIGHT
                && memory.createdAt.isBefore(staleCutoff)) {
                memory.status = NpcMemory.STATUS_ARCHIVED;
                memory.updatedAt = java.time.Instant.now();
                stale++;
            }
        }

        NpcMemory.save(server, npc.getUUID(), memories);
        final long remaining = memories.stream().filter(m -> m.status.equals(NpcMemory.STATUS_ACTIVE)).count();
        return "Memory verification: merged " + merged + " duplicate(s), archived " + stale + " stale. "
            + remaining + " memories active.";
    }

    /** Case/whitespace-insensitive text key for duplicate detection (Daily's normalizeMemoryText). */
    private static String normalize(final String text) {
        return text.toLowerCase().replaceAll("\\s+", " ").trim();
    }

    /** Builds the system prompt for the compaction pass. */
    private String buildCompactionSystemPrompt(final String previousSummary) {
        final StringBuilder sb = new StringBuilder();
        sb.append("You are performing a context compaction (a \"sleep\") of your own conversation history. ");
        sb.append("You are not answering questions; you are compressing the record so you can continue with a smaller context.\n\n");
        if (previousSummary != null && !previousSummary.isEmpty()) {
            sb.append("Your previous continuity summary (carry it forward, merged — not replaced, not duplicated):\n");
            sb.append(previousSummary).append("\n\n");
        }
        sb.append("Do exactly this, in order:\n");
        sb.append("1. Extract durable knowledge — facts, preferences, decisions, episodes, highlights that should survive. ");
        sb.append("Call recall_memory first so you do not duplicate what is already stored, then save each new item with save_memory.\n");
        sb.append("2. Call write_summary exactly once, with the UPDATED cumulative continuity summary: everything the previous ");
        sb.append("summary covers PLUS this portion of the conversation, merged into ONE summary (under 600 words). Third person, no small talk.\n");
        sb.append("3. Reply with a short report (2-4 lines): what the summary keeps, what got squashed, how many memories were saved.\n\n");
        sb.append("Rules: do not call any other tools. Do not invent facts that are not in the conversation.");
        return sb.toString();
    }

    /** Builds the user instruction for the compaction pass. */
    private String buildCompactionUserPrompt() {
        return "Compress the conversation above into a continuity summary and extract any durable memories. "
            + "Follow the steps in your instructions. Call write_summary exactly once.";
    }

    /** Builds the tool specs for the compaction pass: the memory tools plus write_summary. */
    private JsonArray buildCompactionToolSpecs() {
        final JsonArray specs = tools.specs();
        // Add write_summary (the compaction-only tool).
        final JsonObject writeSummary = new JsonObject();
        writeSummary.addProperty("type", "function");
        final JsonObject function = new JsonObject();
        function.addProperty("name", "write_summary");
        function.addProperty("description", "Store the compaction continuity summary. Call this exactly once, with the full summary, before your final report.");
        final JsonObject parameters = new JsonObject();
        parameters.addProperty("type", "object");
        final JsonObject properties = new JsonObject();
        final JsonObject summaryProp = new JsonObject();
        summaryProp.addProperty("type", "string");
        summaryProp.addProperty("description", "The full continuity summary (under 600 words).");
        properties.add("summary", summaryProp);
        parameters.add("properties", properties);
        final JsonArray required = new JsonArray();
        required.add("summary");
        parameters.add("required", required);
        function.add("parameters", parameters);
        writeSummary.add("function", function);
        specs.add(writeSummary);
        return specs;
    }
}