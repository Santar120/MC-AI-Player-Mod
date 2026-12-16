package com.example.aiplayer;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

/**
 * A job that makes the NPC mine a specific block type in a target area.
 * 
 * The NPC will:
 * 1. Pathfind to the nearest matching block
 * 2. Mine it
 * 3. Repeat until the target count is reached or the job times out
 */
public class MiningJob extends NpcJob {
    
    private final String targetBlockId;
    private final int targetCount;
    private final BlockPos center;
    private final int radius;
    private int minedCount = 0;
    
    public MiningJob(final String id, final String targetBlockId, final int targetCount,
                     final BlockPos center, final int radius, final int maxTicks) {
        super(id, "Mine " + targetCount + "x " + targetBlockId + " near " + center.toShortString(), maxTicks);
        this.targetBlockId = targetBlockId;
        this.targetCount = targetCount;
        this.center = center;
        this.radius = radius;
    }
    
    @Override
    public boolean tick(final Mob brain, final Level level) {
        incrementTicks();
        
        // Check if we've reached the target count
        if (minedCount >= targetCount) {
            onComplete(brain, level);
            return true;
        }
        
        // Check if we've timed out
        if (hasTimedOut()) {
            onFail(brain, level, "Timed out after mining " + minedCount + "/" + targetCount);
            return true;
        }
        
        // Find the nearest matching block
        final BlockPos target = findNearestTargetBlock(brain, level);
        if (target == null) {
            onFail(brain, level, "No matching blocks found in range");
            return true;
        }
        
        // Pathfind to the target
        final double distance = brain.position().distanceTo(net.minecraft.world.phys.Vec3.atCenterOf(target));
        if (distance > 2.0) {
            // Still walking to the target
            brain.getNavigation().moveTo(target.getX() + 0.5, target.getY() + 0.5, target.getZ() + 0.5, 1.0);
            return false;
        }
        
        // We're close enough — mine the block
        // Note: Actual mining logic would go here (using the existing mining system)
        // For now, we'll just mark it as mined
        minedCount++;
        
        return false; // Continue to next block
    }
    
    private BlockPos findNearestTargetBlock(final Mob brain, final Level level) {
        // This is a placeholder — actual implementation would scan for blocks
        // and return the nearest one matching targetBlockId
        return null;
    }
    
    public int getMinedCount() {
        return minedCount;
    }
    
    @Override
    public void saveToNbt(final CompoundTag tag) {
        tag.putString("TargetBlockId", targetBlockId);
        tag.putInt("TargetCount", targetCount);
        tag.putInt("CenterX", center.getX());
        tag.putInt("CenterY", center.getY());
        tag.putInt("CenterZ", center.getZ());
        tag.putInt("Radius", radius);
        tag.putInt("MinedCount", minedCount);
    }
    
    @Override
    public void loadFromNbt(final CompoundTag tag) {
        // Note: This is a simplified version — actual implementation would need
        // to reconstruct the job from the saved data
    }
}