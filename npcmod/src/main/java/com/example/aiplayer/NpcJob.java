package com.example.aiplayer;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

/**
 * A scheduled job that an NPC can execute autonomously without LLM micromanagement.
 * 
 * Jobs are the "executor" layer in the dual-layer control system:
 * - The LLM (slow, thoughtful) sets jobs and checks results
 * - Jobs (fast, reactive) execute the actual work on the tick thread
 * 
 * This allows NPCs to have goals ("mine 10 iron ore") and execute them
 * without waiting for the LLM to micromanage each step.
 */
public abstract class NpcJob {
    
    public enum JobStatus {
        PENDING,      // Waiting to start
        RUNNING,      // Currently executing
        COMPLETED,    // Finished successfully
        FAILED,       // Failed (obstruction, out of resources, etc.)
        CANCELLED     // Interrupted by player or LLM
    }
    
    protected final String id;
    protected final String description;
    protected JobStatus status = JobStatus.PENDING;
    protected int ticksElapsed = 0;
    protected int maxTicks;
    
    protected NpcJob(final String id, final String description, final int maxTicks) {
        this.id = id;
        this.description = description;
        this.maxTicks = maxTicks;
    }
    
    public String getId() {
        return id;
    }
    
    public String getDescription() {
        return description;
    }
    
    public JobStatus getStatus() {
        return status;
    }
    
    public int getTicksElapsed() {
        return ticksElapsed;
    }
    
    public int getMaxTicks() {
        return maxTicks;
    }
    
    /**
     * Called every tick while the job is running.
     * Return true if the job is complete, false if it should continue.
     */
    public abstract boolean tick(Mob brain, Level level);
    
    /**
     * Called when the job starts.
     */
    public void onStart(Mob brain, Level level) {
        status = JobStatus.RUNNING;
        ticksElapsed = 0;
    }
    
    /**
     * Called when the job completes successfully.
     */
    public void onComplete(Mob brain, Level level) {
        status = JobStatus.COMPLETED;
    }
    
    /**
     * Called when the job fails.
     */
    public void onFail(Mob brain, Level level, String reason) {
        status = JobStatus.FAILED;
    }
    
    /**
     * Called when the job is cancelled.
     */
    public void onCancel(Mob brain, Level level) {
        status = JobStatus.CANCELLED;
    }
    
    /**
     * Check if the job has timed out.
     */
    public boolean hasTimedOut() {
        return ticksElapsed >= maxTicks;
    }
    
    /**
     * Increment the tick counter.
     */
    public void incrementTicks() {
        ticksElapsed++;
    }
    
    /**
     * Save the job state to NBT.
     */
    public abstract void saveToNbt(CompoundTag tag);
    
    /**
     * Load the job state from NBT.
     */
    public abstract void loadFromNbt(CompoundTag tag);
}