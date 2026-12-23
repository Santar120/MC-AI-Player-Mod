package com.example.aiplayer;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.decoration.Mannequin;
import net.minecraft.world.level.Level;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Mechanical step verification for plan execution — the "code the checks" half of the
 * "script the what, model the how, code the checks" execution model (see
 * docs/ABC-ARCHITECTURE-PLAN.md).
 *
 * <p>Before {@code advance_plan} marks a step done, this verifier checks whether the step's expected
 * outcome is actually observable in the world. It is deliberately mechanical (pure Java, no LLM):
 * it inspects the NPC's position, inventory, and nearby blocks to decide if the step plausibly
 * happened. If the check fails, the step is NOT advanced and the agent is told why — so a plan can't
 * silently march forward on false assumptions.</p>
 *
 * <p>This is a pragmatic v1: it verifies the *observable consequences* of common step types (moved,
 * gathered, mined, built, ate) rather than parsing arbitrary natural-language steps. Steps it can't
 * mechanically verify are treated as "assume done" (the agent's judgment is trusted) so the verifier
 * never blocks work it doesn't understand.</p>
 */
public final class NpcPlanVerifier {
    private static final Logger LOGGER = LoggerFactory.getLogger(NpcPlanVerifier.class);

    private NpcPlanVerifier() {}

    /** The result of verifying a plan step. */
    public record Verdict(boolean verified, String reason) {
        static Verdict ok() {
            return new Verdict(true, "");
        }
        static Verdict fail(final String reason) {
            return new Verdict(false, reason);
        }
    }

    /**
     * Verifies whether the given plan step's outcome is observable. Returns a Verdict: verified=true
     * means the step may advance; verified=false means it should not (with a reason the agent can act
     * on). Steps that can't be mechanically verified default to verified=true (trust the agent).
     *
     * @param npc         the NPC
     * @param step        the step text being completed
     * @param startState  the NPC state snapshot captured when the step began (for delta checks)
     */
    public static Verdict verify(final Mannequin npc, final String step,
                                 final NpcReconciler.Snapshot startState) {
        if (step == null || step.isBlank()) {
            return Verdict.ok();
        }
        final String s = step.toLowerCase();
        final Level level = npc.level();

        // --- Movement steps: did the NPC actually change position? ---
        if (containsAny(s, "walk", "move", "travel", "go to", "head to", "reach", "navigate")) {
            if (startState != null && startState.position().equals(npc.blockPosition())) {
                return Verdict.fail("The step says to move/reach somewhere, but the NPC hasn't changed "
                    + "position (still at " + npc.blockPosition().toShortString() + "). Verify the move "
                    + "actually happened before advancing.");
            }
            return Verdict.ok();
        }

        // --- Gathering/mining steps: did inventory grow? ---
        if (containsAny(s, "mine", "gather", "collect", "chop", "harvest", "obtain", "acquire", "find wood", "get wood")) {
            if (startState != null && startState.inventoryCount() >= NpcData.countItems(npc)) {
                return Verdict.fail("The step involves gathering/mining, but the inventory hasn't grown "
                    + "(no new items). Verify the resource was actually collected before advancing.");
            }
            return Verdict.ok();
        }

        // --- Eating steps: did hunger rise (or at least not drop)? ---
        if (containsAny(s, "eat", "consume", "food")) {
            if (startState != null && startState.hunger() > NpcData.getHunger(npc)) {
                return Verdict.fail("The step involves eating, but hunger dropped instead of rising. "
                    + "Verify food was actually consumed before advancing.");
            }
            return Verdict.ok();
        }

        // --- Building/placing steps: is there a solid block in front / nearby that wasn't there? ---
        if (containsAny(s, "build", "place", "construct", "wall", "floor", "roof", "shelter", "house")) {
            // Mechanical check: is there at least one solid, non-air block within 2 blocks that the NPC
            // could have placed? (Coarse — a real check would diff pre/post block states.)
            if (hasSolidBlockNearby(level, npc.blockPosition(), 2)) {
                return Verdict.ok();
            }
            return Verdict.fail("The step involves building/placing, but no solid block was found within "
                + "2 blocks. Verify the structure was actually placed before advancing.");
        }

        // --- Anything else: trust the agent's judgment (can't mechanically verify). ---
        return Verdict.ok();
    }

    private static boolean containsAny(final String text, final String... needles) {
        for (final String needle : needles) {
            if (text.contains(needle)) {
                return true;
            }
        }
        return false;
    }

    /** True if any solid, collision-bearing block exists within {@code radius} of {@code center}. */
    private static boolean hasSolidBlockNearby(final Level level, final BlockPos center, final int radius) {
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -radius; dy <= radius; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    final BlockPos pos = center.offset(dx, dy, dz);
                    final net.minecraft.world.level.block.state.BlockState state = level.getBlockState(pos);
                    if (!state.isAir() && !state.getCollisionShape(level, pos).isEmpty()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }
}