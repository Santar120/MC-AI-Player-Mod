package com.example.aiplayer;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.decoration.Mannequin;
import net.minecraft.world.level.Level;

/**
 * Debugging and testing utilities for the NPC system.
 * 
 * Provides tools to:
 * - Inspect NPC state (position, velocity, jobs, etc.)
 * - Test job execution
 * - Monitor pathfinding
 * - Debug entity synchronization
 */
public class NpcDebug {
    
    /**
     * Get a debug summary of an NPC's current state.
     */
    public static String getNpcStateSummary(final Mannequin mannequin, final NpcMob brain) {
        final StringBuilder sb = new StringBuilder();
        sb.append("=== NPC Debug Summary ===\n");
        
        // Mannequin (face) state
        sb.append("\n[Face - Mannequin]\n");
        sb.append("  UUID: ").append(mannequin.getUUID()).append("\n");
        sb.append("  Position: (").append(mannequin.getX()).append(", ")
          .append(mannequin.getY()).append(", ").append(mannequin.getZ()).append(")\n");
        sb.append("  Rotation: yaw=").append(mannequin.getYRot())
          .append(", pitch=").append(mannequin.getXRot()).append("\n");
        sb.append("  Health: ").append(mannequin.getHealth()).append("/").append(mannequin.getMaxHealth()).append("\n");
        sb.append("  Hunger: ").append(NpcData.getHunger(mannequin)).append("/20\n");
        sb.append("  Pose: ").append(mannequin.getPose()).append("\n");
        
        // NpcMob (brain) state
        if (brain != null) {
            sb.append("\n[Brain - NpcMob]\n");
            sb.append("  UUID: ").append(brain.getUUID()).append("\n");
            sb.append("  Position: (").append(brain.getX()).append(", ")
              .append(brain.getY()).append(", ").append(brain.getZ()).append(")\n");
            sb.append("  Rotation: yaw=").append(brain.getYRot())
              .append(", pitch=").append(brain.getXRot()).append("\n");
            sb.append("  Velocity: (").append(brain.getDeltaMovement().x)
              .append(", ").append(brain.getDeltaMovement().y)
              .append(", ").append(brain.getDeltaMovement().z).append(")\n");
            sb.append("  Linked Mannequin: ").append(brain.getLinkedMannequinUuid()).append("\n");
            
            // Job manager state
            final NpcJobManager jobManager = brain.getJobManager();
            if (jobManager != null) {
                sb.append("\n[Job Manager]\n");
                sb.append("  Current Job: ").append(jobManager.getCurrentJob() != null 
                    ? jobManager.getCurrentJob().getDescription() 
                    : "None").append("\n");
                sb.append("  Queue Size: ").append(jobManager.getQueueSize()).append("\n");
                sb.append("  Has Jobs: ").append(jobManager.hasJobs()).append("\n");
                
                if (jobManager.getCurrentJob() != null) {
                    final NpcJob currentJob = jobManager.getCurrentJob();
                    sb.append("\n[Current Job Details]\n");
                    sb.append("  ID: ").append(currentJob.getId()).append("\n");
                    sb.append("  Description: ").append(currentJob.getDescription()).append("\n");
                    sb.append("  Status: ").append(currentJob.getStatus()).append("\n");
                    sb.append("  Ticks Elapsed: ").append(currentJob.getTicksElapsed())
                      .append("/").append(currentJob.getMaxTicks()).append("\n");
                    
                    if (currentJob instanceof MiningJob miningJob) {
                        sb.append("  Mined Count: ").append(miningJob.getMinedCount()).append("\n");
                    }
                }
            }
        } else {
            sb.append("\n[Brain - NpcMob]\n");
            sb.append("  NOT FOUND - This NPC is not using the dual-entity architecture\n");
        }
        
        return sb.toString();
    }
    
    /**
     * Test the job system by creating a test job.
     */
    public static String testJobSystem(final NpcMob brain, final Level level) {
        final StringBuilder sb = new StringBuilder();
        sb.append("=== Job System Test ===\n");
        
        if (brain == null) {
            return "Error: NpcMob (brain) is null";
        }
        
        final NpcJobManager jobManager = brain.getJobManager();
        if (jobManager == null) {
            return "Error: Job manager is null";
        }
        
        // Create a test mining job
        final String testJobId = "test_mine_" + System.currentTimeMillis();
        final MiningJob testJob = new MiningJob(
            testJobId,
            "minecraft:stone",
            5,  // Mine 5 stone
            brain.blockPosition(),
            8,  // Radius 8
            600 // 30 seconds
        );
        
        sb.append("Created test job: ").append(testJob.getDescription()).append("\n");
        sb.append("Job ID: ").append(testJobId).append("\n");
        
        // Add the job to the queue
        jobManager.addJob(testJob);
        sb.append("Added job to queue. Queue size: ").append(jobManager.getQueueSize()).append("\n");
        
        // Try to execute one tick
        sb.append("\nExecuting one tick...\n");
        final boolean executed = jobManager.tick(brain, level);
        sb.append("Job executed: ").append(executed).append("\n");
        
        if (jobManager.getCurrentJob() != null) {
            final NpcJob currentJob = jobManager.getCurrentJob();
            sb.append("Current job status: ").append(currentJob.getStatus()).append("\n");
            sb.append("Ticks elapsed: ").append(currentJob.getTicksElapsed()).append("\n");
        }
        
        return sb.toString();
    }
    
    /**
     * Check entity synchronization between Mannequin and NpcMob.
     */
    public static String checkEntitySync(final Mannequin mannequin, final NpcMob brain) {
        final StringBuilder sb = new StringBuilder();
        sb.append("=== Entity Sync Check ===\n");
        
        if (brain == null) {
            return "Error: NpcMob (brain) is null";
        }
        
        // Check if the brain knows about the mannequin
        sb.append("Brain's linked Mannequin UUID: ").append(brain.getLinkedMannequinUuid()).append("\n");
        sb.append("Mannequin's UUID: ").append(mannequin.getUUID()).append("\n");
        sb.append("Match: ").append(brain.getLinkedMannequinUuid() != null 
            && brain.getLinkedMannequinUuid().equals(mannequin.getUUID())).append("\n");
        
        // Check position sync
        final double posDiff = Math.sqrt(
            Math.pow(mannequin.getX() - brain.getX(), 2) +
            Math.pow(mannequin.getY() - brain.getY(), 2) +
            Math.pow(mannequin.getZ() - brain.getZ(), 2)
        );
        sb.append("\nPosition difference: ").append(posDiff).append(" blocks\n");
        sb.append("  Mannequin: (").append(mannequin.getX()).append(", ")
          .append(mannequin.getY()).append(", ").append(mannequin.getZ()).append(")\n");
        sb.append("  Brain: (").append(brain.getX()).append(", ")
          .append(brain.getY()).append(", ").append(brain.getZ()).append(")\n");
        
        // Check rotation sync
        sb.append("\nRotation difference:\n");
        sb.append("  Yaw: ").append(Math.abs(mannequin.getYRot() - brain.getYRot())).append(" degrees\n");
        sb.append("  Pitch: ").append(Math.abs(mannequin.getXRot() - brain.getXRot())).append(" degrees\n");
        
        return sb.toString();
    }
    
    /**
     * Monitor pathfinding for the NpcMob.
     */
    public static String monitorPathfinding(final NpcMob brain) {
        final StringBuilder sb = new StringBuilder();
        sb.append("=== Pathfinding Monitor ===\n");
        
        if (brain == null) {
            return "Error: NpcMob (brain) is null";
        }
        
        final net.minecraft.world.entity.ai.navigation.PathNavigation navigation = brain.getNavigation();
        if (navigation == null) {
            return "Error: Navigation is null";
        }
        
        sb.append("Navigation target: ").append(navigation.getTargetPos()).append("\n");
        sb.append("Path in progress: ").append(navigation.isInProgress()).append("\n");
        sb.append("Path done: ").append(navigation.isDone()).append("\n");
        sb.append("Is stuck: ").append(navigation.isStuck()).append("\n");
        
        final net.minecraft.world.level.pathfinder.Path path = navigation.getPath();
        if (path != null) {
            sb.append("\nCurrent path:\n");
            sb.append("  Length: ").append(path.getNodeCount()).append(" nodes\n");
            sb.append("  Target: ").append(path.getTarget()).append("\n");
            
            // Show first few nodes
            sb.append("  First few nodes:\n");
            int shown = 0;
            for (int i = 0; i < Math.min(5, path.getNodeCount()); i++) {
                final net.minecraft.core.BlockPos nodePos = path.getNodePos(i);
                sb.append("    (").append(nodePos.getX()).append(", ").append(nodePos.getY()).append(", ").append(nodePos.getZ()).append(")\n");
                shown++;
            }
        } else {
            sb.append("\nNo active path\n");
        }
        
        return sb.toString();
    }
}