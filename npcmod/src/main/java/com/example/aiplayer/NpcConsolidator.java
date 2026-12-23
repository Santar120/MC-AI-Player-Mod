package com.example.aiplayer;

import com.example.aiplayer.llm.LlmClient;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * C — the dreamer / consolidator (tier C of the A/B/C architecture, see
 * docs/ABC-ARCHITECTURE-PLAN.md).
 *
 * <p>C runs periodically (when the NPC's accumulated material gets girthy) and does the long-term
 * compression the other tiers don't: it takes B's accumulating activity (deltas + flagged memories)
 * and distills it into a <b>thin action book</b> — a short narrative of landmarks and outcomes that
 * replaces hundreds of raw steps. C always works from a fresh, bounded context and never grows.</p>
 *
 * <p>This complements (does not duplicate) {@link NpcCompaction}, which handles the <i>session</i>
 * (conversation) and memory tidying on "sleep". C's unique job is compressing the <i>action book</i>
 * — the record of what the NPC has <i>done</i> — into reusable wisdom.</p>
 *
 * <p>Like B, C is designed to be mostly mechanical: the deterministic compression (grouping, pruning,
 * archiving) runs in pure Java with zero API cost. The optional LLM distillation (turning raw steps
 * into a flowing narrative) is a best-effort upgrade that's skipped when no LLM is configured.</p>
 */
public final class NpcConsolidator {
    private static final Logger LOGGER = LoggerFactory.getLogger(NpcConsolidator.class);

    /** How many B-flagged memories trigger a consolidation pass (the "book got girthy" threshold). */
    public static final int CONSOLIDATE_THRESHOLD = 25;

    /** How many recent B-flagged memories to keep verbatim (the rest get compressed/archived). */
    private static final int KEEP_RECENT_FLAGS = 8;

    private final MinecraftServer server;
    private final UUID npcUuid;
    private final NpcConfig config;
    private final LlmClient llmClient;

    public NpcConsolidator(final MinecraftServer server, final UUID npcUuid, final NpcConfig config,
                           final LlmClient llmClient) {
        this.server = server;
        this.npcUuid = npcUuid;
        this.config = config;
        this.llmClient = llmClient;
    }

    /**
     * True if the NPC's B-flagged memory count has crossed the consolidation threshold — i.e. the
     * action book has gotten girthy enough that C should run.
     */
    public static boolean shouldConsolidate(final MinecraftServer server, final UUID npcUuid) {
        return countBFlags(server, npcUuid) >= CONSOLIDATE_THRESHOLD;
    }

    private static int countBFlags(final MinecraftServer server, final UUID npcUuid) {
        return (int) NpcMemory.load(server, npcUuid).stream()
            .filter(m -> "B-reconciler".equals(m.sourceTurn) && NpcMemory.STATUS_ACTIVE.equals(m.status))
            .count();
    }

    /** Public accessor for the debug announcement: how many B-flagged memories the NPC has. */
    public static int countBFlagsForDebug(final MinecraftServer server, final UUID npcUuid) {
        return countBFlags(server, npcUuid);
    }

    /**
     * Runs one consolidation cycle for the NPC:
     * <ol>
     *   <li>Gather the B-flagged memories (the raw action-book material).</li>
     *   <li>Keep the most recent {@link #KEEP_RECENT_FLAGS} verbatim.</li>
     *   <li>Compress the older ones: optionally distill them into a short narrative via the LLM, or
     *       fall back to a mechanical grouped summary.</li>
     *   <li>Archive the compressed raw memories and store the distilled summary as one memory.</li>
     * </ol>
     * Returns a short human-readable report (for logging / debug).
     */
    public String consolidate() {
        final List<NpcMemory> memories = NpcMemory.load(server, npcUuid);
        final List<NpcMemory> bFlags = memories.stream()
            .filter(m -> "B-reconciler".equals(m.sourceTurn) && NpcMemory.STATUS_ACTIVE.equals(m.status))
            .sorted((a, b) -> a.createdAt.compareTo(b.createdAt))
            .toList();

        if (bFlags.size() < CONSOLIDATE_THRESHOLD) {
            return "Not enough material to consolidate yet (" + bFlags.size() + " flags).";
        }

        // Split: keep the most recent verbatim, compress the older ones.
        final int keepFrom = Math.max(0, bFlags.size() - KEEP_RECENT_FLAGS);
        final List<NpcMemory> toCompress = bFlags.subList(0, keepFrom);
        if (toCompress.isEmpty()) {
            return "Nothing old enough to consolidate.";
        }

        // Build the distilled summary of the older material.
        final String distilled = distill(toCompress);

        // Archive the raw memories that were just compressed.
        for (final NpcMemory memory : toCompress) {
            memory.status = NpcMemory.STATUS_ARCHIVED;
            memory.updatedAt = java.time.Instant.now();
        }

        // Store the distilled summary as a single durable memory (pinned so it survives pruning).
        if (distilled != null && !distilled.isEmpty()) {
            final NpcMemory summary = new NpcMemory(distilled, NpcMemory.KIND_FACT, 0.9, "C-consolidator");
            summary.pinned = true;
            memories.add(summary);
        }

        NpcMemory.save(server, npcUuid, memories);
        LOGGER.info("NPC {} consolidated {} action-book memories into a distilled summary.",
            npcUuid, toCompress.size());
        return "Consolidated " + toCompress.size() + " action-book memories into a distilled summary.";
    }

    /**
     * Distills a list of raw B-flagged memories into a short narrative. Tries the LLM (best-effort);
     * falls back to a mechanical grouped summary if no LLM is configured or the call fails. This is
     * the "500 steps become 10 lines" compression — keep landmarks, throw away steps.
     */
    private String distill(final List<NpcMemory> toCompress) {
        if (config.isConfigured() && llmClient != null) {
            try {
                final String llmSummary = distillWithLlm(toCompress);
                if (llmSummary != null && !llmSummary.isEmpty()) {
                    return llmSummary;
                }
            } catch (final Exception e) {
                LOGGER.debug("C distillation LLM call failed for NPC {}; falling back to mechanical summary.",
                    npcUuid, e);
            }
        }
        return mechanicalSummary(toCompress);
    }

    /** LLM distillation: ask the model to compress the raw steps into a thin narrative. */
    private String distillWithLlm(final List<NpcMemory> toCompress) {
        final StringBuilder material = new StringBuilder();
        for (final NpcMemory memory : toCompress) {
            material.append("- [").append(memory.kind).append("] ").append(memory.text).append('\n');
        }

        final List<JsonObject> messages = new ArrayList<>();
        final JsonObject system = new JsonObject();
        system.addProperty("role", "system");
        system.addProperty("content",
            "You are compressing a record of what an AI player has done in a Minecraft world into a "
            + "SHORT distilled summary (a 'thin novel'). Keep the landmarks, outcomes, and lessons; "
            + "throw away the routine steps. Write 3-6 sentences in third person, past tense. "
            + "Do not invent anything not in the material.");
        messages.add(system);
        final JsonObject user = new JsonObject();
        user.addProperty("role", "user");
        user.addProperty("content", "Compress this into a short distilled summary:\n" + material);
        messages.add(user);

        try {
            final LlmClient.Completion completion = llmClient.chatCompletion(
                config.getBaseUrl(), config.getApiKey(), config.getModel(), messages, new JsonArray(),
                config.getMaxTokens(), config.getRequestTimeoutSeconds());
            return completion.text() == null ? null : completion.text().trim();
        } catch (final Exception e) {
            // Caller (distill) handles the fallback to the mechanical summary.
            throw new RuntimeException(e);
        }
    }

    /** Mechanical fallback: group the raw memories by kind into a compact summary (no LLM). */
    private String mechanicalSummary(final List<NpcMemory> toCompress) {
        final java.util.Map<String, List<String>> byKind = new java.util.LinkedHashMap<>();
        for (final NpcMemory memory : toCompress) {
            byKind.computeIfAbsent(memory.kind, k -> new ArrayList<>()).add(memory.text);
        }
        final StringBuilder sb = new StringBuilder("Distilled action summary: ");
        boolean first = true;
        for (final java.util.Map.Entry<String, List<String>> entry : byKind.entrySet()) {
            if (!first) {
                sb.append(" ");
            }
            first = false;
            sb.append(entry.getKey()).append(": ").append(String.join("; ", entry.getValue())).append(".");
        }
        return sb.toString();
    }
}