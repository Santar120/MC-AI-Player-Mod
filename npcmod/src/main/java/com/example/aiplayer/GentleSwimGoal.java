package com.example.aiplayer;

import net.minecraft.world.entity.ai.goal.Goal;

/**
 * A gentle swim-assist goal: when the NPC is in water and would otherwise sink (falling),
 * apply a small upward force to keep it afloat and swimming smoothly. Unlike the vanilla
 * FloatGoal (which aggressively floats entities to the surface, causing a ~2-4 block bob),
 * this only nudges upward when sinking, so the NPC swims smoothly through water without
 * bouncing up and down.
 */
public class GentleSwimGoal extends Goal {
    private final NpcMob mob;

    public GentleSwimGoal(final NpcMob mob) {
        this.mob = mob;
    }

    @Override
    public boolean canUse() {
        // Only active when the NPC is in water.
        return mob.isInWater();
    }

    @Override
    public boolean requiresUpdateEveryTick() {
        return true;
    }

    @Override
    public void tick() {
        final net.minecraft.world.phys.Vec3 velocity = mob.getDeltaMovement();
        // Only counteract sinking: if the NPC is falling (negative Y velocity) in water, apply a
        // gentle upward nudge. This keeps it afloat without the aggressive surface-floating bob.
        if (velocity.y < 0.0) {
            // Upward force proportional to how fast it's sinking (capped). Tuned to be strong enough
            // for the NPC to propel itself UP and out of the water onto land (jump the water's edge),
            // but gentler than the vanilla FloatGoal so it doesn't bob 2-4 blocks while swimming.
            final double upward = Math.min(0.16, -velocity.y * 0.9 + 0.06);
            mob.setDeltaMovement(velocity.x, velocity.y + upward, velocity.z);
        }
    }
}