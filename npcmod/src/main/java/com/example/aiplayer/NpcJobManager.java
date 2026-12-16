package com.example.aiplayer;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.Level;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;

/**
 * Manages a queue of jobs that an NPC can execute autonomously.
 * 
 * This is the "executor" layer in the dual-layer control system:
 * - The LLM (slow, thoughtful) sets jobs and checks results
 * - The job manager (fast, reactive) executes jobs on the tick thread
 * 
 * Jobs are executed one at a time, in order. When a job completes or fails,
 * the next job in the queue is started.
 */
public class NpcJobManager {
    
    private final UUID npcUuid;
    private final List<NpcJob> jobQueue = new ArrayList<>();
    private NpcJob currentJob = null;
    
    public NpcJobManager(final UUID npcUuid) {
        this.npcUuid = npcUuid;
    }
    
    /**
     * Add a job to the queue.
     */
    public void addJob(final NpcJob job) {
        jobQueue.add(job);
    }
    
    /**
     * Add a job to the front of the queue (high priority).
     */
    public void addJobToFront(final NpcJob job) {
        jobQueue.add(0, job);
    }
    
    /**
     * Cancel the current job.
     */
    public void cancelCurrentJob(final Mob brain, final Level level) {
        if (currentJob != null) {
            currentJob.onCancel(brain, level);
            currentJob = null;
        }
    }
    
    /**
     * Cancel all jobs.
     */
    public void cancelAllJobs(final Mob brain, final Level level) {
        cancelCurrentJob(brain, level);
        jobQueue.clear();
    }
    
    /**
     * Called every tick to execute the current job.
     * Returns true if a job was executed, false if no job was running.
     */
    public boolean tick(final Mob brain, final Level level) {
        // If no current job, try to start the next one
        if (currentJob == null) {
            if (jobQueue.isEmpty()) {
                return false; // No jobs to execute
            }
            currentJob = jobQueue.remove(0);
            currentJob.onStart(brain, level);
        }
        
        // Execute the current job
        final boolean completed = currentJob.tick(brain, level);
        if (completed) {
            currentJob = null; // Job is done, move to the next one
        }
        
        return true;
    }
    
    /**
     * Get the current job, or null if no job is running.
     */
    public NpcJob getCurrentJob() {
        return currentJob;
    }
    
    /**
     * Get the number of jobs in the queue (excluding the current job).
     */
    public int getQueueSize() {
        return jobQueue.size();
    }
    
    /**
     * Check if there are any jobs (current or queued).
     */
    public boolean hasJobs() {
        return currentJob != null || !jobQueue.isEmpty();
    }
    
    /**
     * Save the job manager state to NBT.
     */
    public CompoundTag saveToNbt() {
        final CompoundTag tag = new CompoundTag();
        
        // Save current job
        if (currentJob != null) {
            final CompoundTag currentJobTag = new CompoundTag();
            currentJob.saveToNbt(currentJobTag);
            currentJobTag.putString("Type", currentJob.getClass().getSimpleName());
            tag.put("CurrentJob", currentJobTag);
        }
        
        // Save queued jobs
        final ListTag queuedJobsTag = new ListTag();
        for (final NpcJob job : jobQueue) {
            final CompoundTag jobTag = new CompoundTag();
            job.saveToNbt(jobTag);
            jobTag.putString("Type", job.getClass().getSimpleName());
            queuedJobsTag.add(jobTag);
        }
        tag.put("QueuedJobs", queuedJobsTag);
        
        return tag;
    }
    
    /**
     * Load the job manager state from NBT.
     */
    public void loadFromNbt(final CompoundTag tag) {
        // Note: This is a simplified version — actual implementation would need
        // to reconstruct jobs from the saved data
    }
}