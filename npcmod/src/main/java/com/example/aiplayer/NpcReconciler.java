package com.example.aiplayer;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.decoration.Mannequin;
import net.minecraft.world.level.Level;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * B — the subconscious reconciler (tier B of the A/B/C architecture, see
 * docs/ABC-ARCHITECTURE-PLAN.md).
 *
 * <p>B runs AFTER the conscious agent (A) acts. It is deliberately <b>mechanical, not cognitive</b>:
 * pure Java, no LLM call, zero API cost. Its whole job is to diff the world before vs. after an
 * action and decide what (if anything) is worth telling A or remembering.</p>
 *
 * <p><b>B's default output is silence.</b> "Walked forward, inventory same, nothing changed" is
 * discarded, not written. Only <i>deltas</i> and <i>anomalies</i> produce output. This is what cuts
 * the noise: only changed information crosses back to A.</p>
 *
 * <p>The strict "worth remembering" rule (v1): B flags only persistent changes to the world or the
 * NPC's situation —</p>
 * <ul>
 *   <li><b>Landmark</b> — a structure/landmark was built or a notable location reached</li>
 *   <li><b>Resource</b> — a gatherable resource location was found</li>
 *   <li><b>Hazard</b> — damage taken, near-death, or a blocked path</li>
 *   <li><b>Lesson</b> — an expectation was contradicted (e.g. an action failed unexpectedly)</li>
 * </ul>
 * Routine movement/mining is NOT flagged. Strict first; loosen later once logs show what's useful.
 */
public final class NpcReconciler {
    private static final Logger LOGGER = LoggerFactory.getLogger(NpcReconciler.class);

    /** A snapshot of the NPC's observable state, taken before/after an action. */
    public record Snapshot(
        BlockPos position,
        float health,
        int hunger,
        int inventoryCount,
        boolean onGround
    ) {
        public static Snapshot of(final Mannequin npc) {
            return new Snapshot(
                npc.blockPosition(),
                npc.getHealth(),
                NpcData.getHunger(npc),
                countInventoryItems(npc),
                npc.onGround()
            );
        }

        private static int countInventoryItems(final Mannequin npc) {
            int count = 0;
            for (int slot = 0; slot < NpcData.INVENTORY_SIZE; slot++) {
                if (!NpcData.getItem(npc, slot).isEmpty()) {
                    count++;
                }
            }
            return count;
        }
    }

    /** The kinds of things B flags as worth remembering (the strict v1 rule). */
    public enum FlagKind {
        LANDMARK,
        RESOURCE,
        HAZARD,
        LESSON
    }

    /** One thing B decided is worth remembering. */
    public record Flag(FlagKind kind, String text) {}

    /** The result of reconciling one action: what changed (delta) and what's worth remembering. */
    public record Result(
        /** Human-readable delta lines (empty if nothing notable changed). */
        List<String> deltas,
        /** Things worth remembering (persisted as memories). Empty most of the time. */
        List<Flag> flags
    ) {
        public boolean isSilent() {
            return deltas.isEmpty() && flags.isEmpty();
        }
    }

    private NpcReconciler() {}

    /**
     * Per-NPC rolling buffer of recent delta lines (newest last), so B's briefing can show "what
     * just happened" without re-deriving it. Runtime-only (like NpcSpatialMemory); capped so it
     * never grows unbounded.
     */
    private static final java.util.Map<UUID, java.util.Deque<String>> RECENT_DELTAS =
        new java.util.concurrent.ConcurrentHashMap<>();
    private static final int MAX_RECENT_DELTAS = 12;

    /** Records a delta line for an NPC (called by reconcile). */
    private static void recordDelta(final UUID npcUuid, final String delta) {
        final java.util.Deque<String> deltas = RECENT_DELTAS.computeIfAbsent(npcUuid, k -> new java.util.ArrayDeque<>());
        deltas.addLast(delta);
        while (deltas.size() > MAX_RECENT_DELTAS) {
            deltas.removeFirst();
        }
    }

    /** Returns the recent delta lines for an NPC (newest last), or empty if none. */
    public static List<String> recentDeltas(final UUID npcUuid) {
        final java.util.Deque<String> deltas = RECENT_DELTAS.get(npcUuid);
        return deltas == null ? List.of() : List.copyOf(deltas);
    }

    /** Clears an NPC's recent-delta buffer (e.g. on despawn). */
    public static void clearRecentDeltas(final UUID npcUuid) {
        RECENT_DELTAS.remove(npcUuid);
    }

    /**
     * Reconciles one action: diffs {@code before} vs {@code after} and produces the delta + flags.
     * This is the mechanical core of B — no LLM, no world access, just a comparison.
     *
     * @param npc    the NPC (used for context in flag text)
     * @param before snapshot taken before the action
     * @param after  snapshot taken after the action
     * @param actionName the tool/action that ran (for context in flags)
     * @param actionResult the tool's result string (to detect failures/lessons)
     */
    public static Result reconcile(final Mannequin npc, final Snapshot before, final Snapshot after,
                                   final String actionName, final String actionResult) {
        final List<String> deltas = new ArrayList<>();
        final List<Flag> flags = new ArrayList<>();

        // --- Delta: position changed? ---
        final BlockPos from = before.position();
        final BlockPos to = after.position();
        if (!from.equals(to)) {
            deltas.add("Moved from " + from.toShortString() + " to " + to.toShortString() + ".");
        }

        // --- Delta: inventory changed? ---
        final int invDelta = after.inventoryCount() - before.inventoryCount();
        if (invDelta != 0) {
            deltas.add(invDelta > 0
                ? "Gained " + invDelta + " inventory slot(s)."
                : "Lost " + (-invDelta) + " inventory slot(s).");
        }

        // --- Delta: health changed? ---
        final float healthDelta = after.health() - before.health();
        if (Math.abs(healthDelta) > 0.01F) {
            deltas.add(healthDelta < 0
                ? "Took " + String.format("%.1f", -healthDelta) + " damage."
                : "Healed " + String.format("%.1f", healthDelta) + ".");
        }

        // --- Delta: hunger changed? ---
        final int hungerDelta = after.hunger() - before.hunger();
        if (hungerDelta != 0) {
            deltas.add(hungerDelta < 0
                ? "Hunger dropped to " + after.hunger() + "/20."
                : "Hunger restored to " + after.hunger() + "/20.");
        }

        // --- Flag: HAZARD — took significant damage ---
        if (healthDelta < -2.0F) {
            flags.add(new Flag(FlagKind.HAZARD,
                "Took " + String.format("%.1f", -healthDelta) + " damage during '" + actionName
                    + "' at " + to.toShortString() + "."));
        }
        // --- Flag: HAZARD — near death ---
        if (after.health() <= 4.0F && before.health() > 4.0F) {
            flags.add(new Flag(FlagKind.HAZARD,
                "Near death (" + String.format("%.1f", after.health()) + " HP) after '" + actionName + "'."));
        }

        // --- Flag: LESSON — the action failed unexpectedly ---
        if (actionResult != null && isUnexpectedFailure(actionResult)) {
            flags.add(new Flag(FlagKind.LESSON,
                "Action '" + actionName + "' did not go as expected: " + summarizeFailure(actionResult)));
        }

        // --- Flag: RESOURCE — inventory grew from a gather/mine action ---
        if (invDelta > 0 && isGatheringAction(actionName)) {
            flags.add(new Flag(FlagKind.RESOURCE,
                "Gathered resources (" + invDelta + " slot(s) gained) via '" + actionName
                    + "' near " + to.toShortString() + "."));
        }

        // NOTE: LANDMARK flagging (structure built / notable location reached) needs world-context
        // that a pure position/health/inventory diff can't see. It's left for a later pass that can
        // inspect placed blocks or cross-check WorldKnowledge. v1 stays strictly mechanical.

        // Record deltas into the per-NPC rolling buffer so B's briefing can show recent activity.
        for (final String delta : deltas) {
            recordDelta(npc.getUUID(), delta);
        }

        final Result result = new Result(deltas, flags);
        if (!result.isSilent() && LOGGER.isDebugEnabled()) {
            LOGGER.debug("[B reconcile] npc={} action={} deltas={} flags={}",
                npc.getUUID(), actionName, deltas, flags);
        }
        return result;
    }

    /**
     * Persists B's flags as durable memories (via the existing NpcMemory store). B is the gatekeeper:
     * it decides <i>what</i> is worth remembering; C (later) will compress/archive these.
     */
    public static void persistFlags(final MinecraftServer server, final UUID npcUuid, final Result result) {
        if (result.flags().isEmpty()) {
            return; // B's default is silence — nothing to persist.
        }
        final List<NpcMemory> memories = NpcMemory.load(server, npcUuid);
        for (final Flag flag : result.flags()) {
            final NpcMemory memory = new NpcMemory(flag.text(), memoryKindFor(flag.kind()), 0.7, "B-reconciler");
            memories.add(memory);
        }
        NpcMemory.save(server, npcUuid, memories);
    }

    /**
     * Builds B's short "story so far" briefing for A — the pull-not-push perception win from the
     * A/B/C plan. Instead of A decoding a giant grid every turn, B hands it a concise narrative:
     * where it is, what it recently did (the deltas), and anything B flagged as memorable. This is
     * the "remember the last chapter" layer — cheap, focused, and it replaces the heavy push.
     *
     * <p>Pure Java, no LLM. Returns an empty string if there's nothing to say (B's default is
     * silence), so the wire stays clean when the NPC has done nothing notable.</p>
     *
     * @param server         the server (to load memories)
     * @param npcUuid        the NPC
     * @param recentDeltas   the delta lines from the most recent reconciled action(s), newest last
     */
    public static String buildBriefing(final MinecraftServer server, final UUID npcUuid,
                                       final List<String> recentDeltas) {
        final StringBuilder briefing = new StringBuilder();

        // Recent activity (the deltas B recorded). Keep it short — last few lines only.
        if (recentDeltas != null && !recentDeltas.isEmpty()) {
            briefing.append("Recent activity:\n");
            final int start = Math.max(0, recentDeltas.size() - 5);
            for (int i = start; i < recentDeltas.size(); i++) {
                briefing.append("- ").append(recentDeltas.get(i)).append('\n');
            }
        }

        // Anything B flagged as memorable (the gatekeeper's output). Show the most recent few.
        final List<NpcMemory> memories = NpcMemory.load(server, npcUuid);
        final List<NpcMemory> recentFlags = memories.stream()
            .filter(m -> "B-reconciler".equals(m.sourceTurn))
            .sorted((a, b) -> b.createdAt.compareTo(a.createdAt))
            .limit(5)
            .toList();
        if (!recentFlags.isEmpty()) {
            briefing.append("Worth remembering:\n");
            for (final NpcMemory memory : recentFlags) {
                briefing.append("- [").append(memory.kind).append("] ").append(memory.text).append('\n');
            }
        }

        return briefing.toString();
    }

    private static String memoryKindFor(final FlagKind kind) {
        return switch (kind) {
            case LANDMARK, RESOURCE -> NpcMemory.KIND_FACT;
            case HAZARD, LESSON -> NpcMemory.KIND_EPISODE;
        };
    }

    /** True if the action result indicates an unexpected failure worth learning from. */
    private static boolean isUnexpectedFailure(final String actionResult) {
        final String lower = actionResult.toLowerCase();
        // Blocked/refused results are expected control flow, not lessons. Only true errors count.
        return lower.startsWith("error") || lower.contains("failed") || lower.contains("couldn't")
            || lower.contains("unable to");
    }

    private static String summarizeFailure(final String actionResult) {
        final String trimmed = actionResult.trim();
        return trimmed.length() > 120 ? trimmed.substring(0, 120) + "..." : trimmed;
    }

    /** True if the action is a gathering action (mining/gathering), whose inventory gain is a resource flag. */
    private static boolean isGatheringAction(final String actionName) {
        return "mine_block".equals(actionName) || "gather".equals(actionName)
            || "harvest".equals(actionName) || "tree_farm".equals(actionName)
            || "fishing".equals(actionName) || "fish".equals(actionName);
    }
}