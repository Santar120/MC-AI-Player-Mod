package com.example.aiplayer;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;
import net.minecraft.world.entity.ai.control.JumpControl;
import net.minecraft.world.entity.ai.control.MoveControl;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.level.Level;

/**
 * The "brain" entity in the dual-entity NPC architecture.
 * 
 * This Mob does all the heavy lifting: pathfinding, movement, jumping, swimming,
 * collision detection, and AI navigation. It's invisible to the player — the
 * Mannequin (the "face") follows this entity's position and rotation.
 * 
 * The LLM brain (NpcAgent) makes decisions, and this entity executes them using
 * Minecraft's built-in navigation systems instead of hand-rolled code.
 */
public class NpcMob extends Mob {

    // The UUID of the linked Mannequin (the "face" that the player sees)
    private java.util.UUID linkedMannequinUuid;
    
    // The job manager for autonomous job execution
    private NpcJobManager jobManager;
    
    public NpcMob(final EntityType<? extends Mob> type, final Level level) {
        super(type, level);
        // This entity is invisible — the Mannequin is what the player sees
        this.setInvisible(true);
        // Require persistence so the brain is never despawned/removed by the game's natural entity
        // cleanup. If the brain is lost, the NPC becomes a "face without a body" (no pathfinding,
        // moves fail). Persistence keeps it alive alongside the face.
        this.setPersistenceRequired();
        // Make the NPC willing to swim through water: lower the water pathfinding malus so it will
        // path/swim across water instead of avoiding it (and sinking). Without this, the NPC treats
        // water as a barrier and tries to "walk" under it instead of swimming.
        this.setPathfindingMalus(net.minecraft.world.level.pathfinder.PathType.WATER, 1.0F);
        this.setPathfindingMalus(net.minecraft.world.level.pathfinder.PathType.WATER_BORDER, 1.0F);
        // Register a gentle swim-assist goal so the NPC floats/swims in water instead of sinking.
        // (Uses a custom GentleSwimGoal rather than the vanilla FloatGoal, which floats entities
        // aggressively to the surface and causes a ~2-4 block bobbing while swimming.)
        this.goalSelector.addGoal(0, new GentleSwimGoal(this));
        this.jobManager = new NpcJobManager(this.getUUID());
    }
    
    /**
     * Sets the UUID of the Mannequin that this Mob is linked to.
     * The Mannequin will follow this entity's position and rotation.
     */
    public void setLinkedMannequinUuid(final java.util.UUID uuid) {
        this.linkedMannequinUuid = uuid;
    }
    
    /**
     * Gets the UUID of the linked Mannequin, or null if not linked.
     */
    public java.util.UUID getLinkedMannequinUuid() {
        return this.linkedMannequinUuid;
    }
    
    @Override
    protected void addAdditionalSaveData(final net.minecraft.world.level.storage.ValueOutput output) {
        super.addAdditionalSaveData(output);
        if (this.linkedMannequinUuid != null) {
            output.putString("LinkedMannequin", this.linkedMannequinUuid.toString());
        }
    }
    
    @Override
    protected void readAdditionalSaveData(final net.minecraft.world.level.storage.ValueInput input) {
        super.readAdditionalSaveData(input);
        final java.util.Optional<String> uuidStr = input.getString("LinkedMannequin");
        if (uuidStr.isPresent()) {
            try {
                this.linkedMannequinUuid = java.util.UUID.fromString(uuidStr.get());
            } catch (final IllegalArgumentException e) {
                // Invalid UUID, ignore
            }
        }
    }
    
    @Override
    protected PathNavigation createNavigation(final Level level) {
        // AmphibiousPathNavigation handles BOTH land and water pathfinding, so the NPC can swim out
        // of water on its own instead of getting stuck when GroundPathNavigation (land-only) cannot
        // find a route through/ out of water. It still does A* pathfinding, obstacle avoidance, and
        // jump detection on land.
        return new net.minecraft.world.entity.ai.navigation.AmphibiousPathNavigation(this, level);
    }
    
    @Override
    public boolean isPickable() {
        // The Mannequin is what the player interacts with, not this entity
        return false;
    }
    
    @Override
    public boolean canBeCollidedWith(final net.minecraft.world.entity.Entity entity) {
        // This entity is invisible and shouldn't block the player
        return false;
    }
    
    @Override
    public boolean isPushable() {
        // Don't push other entities — the Mannequin handles that
        return false;
    }
    
    @Override
    public void push(final double x, final double y, final double z) {
        // No-op — the Mannequin handles pushing
    }
    
    @Override
    public void tick() {
        super.tick();
        
        // Water safety: keep air supply topped up while in water to prevent drowning.
        // The built-in Swim behavior handles movement, but we need to ensure the NPC
        // doesn't drown while pathfinding or executing jobs in water.
        final net.minecraft.core.BlockPos feetPos = blockPosition();
        final boolean inWater = isInWater() 
            || level().getFluidState(feetPos).is(net.minecraft.tags.FluidTags.WATER)
            || level().getFluidState(feetPos.above()).is(net.minecraft.tags.FluidTags.WATER);
        if (inWater) {
            // Top up air so the NPC never drowns while in water. We deliberately do NOT add upward
            // buoyancy here: it fights the pathfinding/swim movement and makes the NPC bob in place
            // instead of swimming out. With air topped up, drowning is not a risk, so buoyancy is
            // unnecessary and only causes conflicting movement.
            if (getAirSupply() < getMaxAirSupply()) {
                setAirSupply(getMaxAirSupply());
            }
        }
        
        // Execute jobs autonomously (fast, reactive layer)
        if (jobManager != null) {
            final boolean hadJob = jobManager.hasJobs();
            jobManager.tick(this, this.level());
            final boolean hasJob = jobManager.hasJobs();
            
            // Publish control mode change if job state changed
            if (hadJob != hasJob) {
                publishControlMode();
            }
        }
        
        // Sync position to the linked Mannequin every tick
        syncToMannequin();

        // Diagnostic: log movement once per second when the brain has an active path or is moving,
        // to reveal whether pathfinding is actually translating into motion.
        if (this.tickCount % 20 == 0) {
            final boolean hasPath = getNavigation().getPath() != null && !getNavigation().getPath().isDone();
            final boolean moving = getDeltaMovement().horizontalDistanceSqr() > 1.0E-4;
            if (hasPath || moving) {
                org.slf4j.LoggerFactory.getLogger(NpcMob.class).info(
                    "[AI move-tick] brain={} pos={} hasPath={} moving={} vel={}",
                    getUUID(), blockPosition().toShortString(), hasPath, moving,
                    String.format("%.2f,%.2f,%.2f", getDeltaMovement().x, getDeltaMovement().y, getDeltaMovement().z));
            }
        }
    }
    
    /**
     * Gets the job manager for this NPC.
     */
    public NpcJobManager getJobManager() {
        return jobManager;
    }
    
    /**
     * Publishes the current control mode to the spectator overlay.
     */
    private void publishControlMode() {
        if (level().getServer() == null || linkedMannequinUuid == null) {
            return;
        }
        
        final String mode;
        if (jobManager != null && jobManager.hasJobs()) {
            final NpcJob currentJob = jobManager.getCurrentJob();
            if (currentJob != null) {
                mode = "AUTO - " + currentJob.getDescription();
            } else {
                mode = "AUTO - Queued (" + jobManager.getQueueSize() + " jobs)";
            }
        } else {
            mode = "MANUAL - LLM control";
        }
        
        com.example.aiplayer.network.NpcTracePacket.publish(
            level().getServer(),
            linkedMannequinUuid,
            getCustomName() != null ? getCustomName().getString() : "NPC",
            "CONTROL MODE",
            mode
        );
    }
    
    /**
     * Syncs this entity's position and rotation to the linked Mannequin.
     * This is what makes the Mannequin "follow" the Mob.
     */
    private void syncToMannequin() {
        final java.util.UUID mannequinUuid = this.getLinkedMannequinUuid();
        if (mannequinUuid == null) {
            return;
        }
        
        // Find the Mannequin in the level
        final net.minecraft.world.entity.Entity entity = this.level().getEntity(mannequinUuid);
        if (!(entity instanceof net.minecraft.world.entity.decoration.Mannequin mannequin)) {
            // Diagnostic: the face is missing, so the brain moves but nothing visible follows.
            if (this.tickCount % 100 == 0) {
                org.slf4j.LoggerFactory.getLogger(NpcMob.class).warn(
                    "[AI sync] Cannot find linked Mannequin {} (brain at {})",
                    mannequinUuid, blockPosition().toShortString());
            }
            return;
        }
        
        // Move the face through the normal movement system instead of teleporting it with setPos.
        // A per-tick teleport is not interpolated smoothly by the client (the face renders frozen),
        // whereas moving it by the delta toward the brain uses the standard movement path the client
        // syncs and interpolates. The brain moves in small steps, so the delta is small and the face
        // tracks it closely; we clamp the step to avoid a large jump on the first sync.
        final net.minecraft.world.phys.Vec3 target = this.position();
        final net.minecraft.world.phys.Vec3 delta = target.subtract(mannequin.position());
        // Safety: if the face is very far from the brain (world load, teleport, or drift), snap it
        // back directly so it never gets stranded.
        if (delta.horizontalDistanceSqr() > 64.0) {
            mannequin.setPos(target.x, target.y, target.z);
        } else {
            final double maxStep = 1.5;
            net.minecraft.world.phys.Vec3 step = delta;
            if (delta.horizontalDistanceSqr() > maxStep * maxStep) {
                final double scale = maxStep / delta.horizontalDistance();
                step = new net.minecraft.world.phys.Vec3(
                    delta.x * scale, Math.min(delta.y, maxStep), delta.z * scale);
            }
            mannequin.move(net.minecraft.world.entity.MoverType.SELF, step);
        }
        mannequin.setYRot(this.getYRot());
        mannequin.setYHeadRot(this.getYHeadRot());
        mannequin.setDeltaMovement(this.getDeltaMovement());

        // Diagnostic: once per second, confirm the face is actually tracking the brain.
        if (this.tickCount % 20 == 0) {
            org.slf4j.LoggerFactory.getLogger(NpcMob.class).info(
                "[AI sync] brain={} face={}",
                blockPosition().toShortString(), mannequin.blockPosition().toShortString());
        }
        
        // Sync pose (standing, swimming, sleeping, etc.)
        mannequin.setPose(this.getPose());
        
        // Sync air supply (for swimming/drowning)
        mannequin.setAirSupply(this.getAirSupply());
        
        // Sync health (so damage is reflected on the visible Mannequin)
        mannequin.setHealth(this.getHealth());
    }
    
    /**
     * Creates the attribute supplier for this entity type.
     * This is called during entity registration.
     */
    public static AttributeSupplier.Builder createAttributes() {
        return Mob.createMobAttributes()
            .add(net.minecraft.world.entity.ai.attributes.Attributes.MAX_HEALTH, 20.0)
            .add(net.minecraft.world.entity.ai.attributes.Attributes.MOVEMENT_SPEED, 0.3);
    }
}