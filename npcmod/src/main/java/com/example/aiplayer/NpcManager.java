package com.example.aiplayer;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.entity.decoration.Mannequin;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ResolvableProfile;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.listener.SubscribeEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;

/**
 * Manages player-skinned NPCs built on top of the vanilla Mannequin entity.
 * Behavior state is stored per-UUID and driven by a server tick event.
 */
public final class NpcManager {
    public enum Behavior {
        IDLE,
        JUMP_IN_CIRCLES,
        WANDER;

        public static Behavior byName(final String name) {
            for (final Behavior behavior : values()) {
                if (behavior.name().equalsIgnoreCase(name)) {
                    return behavior;
                }
            }
            return IDLE;
        }
    }

    public static final class NpcState {
        public Behavior behavior = Behavior.IDLE;
        public int radius = 5;
        public boolean jumping = false;
        public Vec3 anchor;
        public int tick = 0;
        /** Whether this NPC is LLM-driven (autonomy enabled). */
        public boolean autonomous = false;
        /** Whether an autonomous turn is currently running (so we don't stack turns). */
        public boolean agentBusy = false;
        /** Ticks since the last autonomous turn, used to pace turns. */
        public int ticksSinceLastTurn = 0;
    }

    /** Number of chunks (radius) to force-load around each NPC. */
    public static final int CHUNK_LOADER_RADIUS = 10;

    private static final Map<UUID, NpcState> STATES = new ConcurrentHashMap<>();

    private NpcManager() {}

    public static void register(final FMLJavaModLoadingContext context) {
        TickEvent.ServerTickEvent.Pre.BUS.addListener(NpcManager::onServerTick);
        NpcCommand.register(context);
    }

    /**
     * Spawns a player-skinned NPC. Returns the spawned mannequin, or {@code null} if the
     * entity could not be added to the world (e.g. duplicate UUID or already-removed entity).
     */
    public static Mannequin spawnNpc(final Level level, final String name, final ResolvableProfile profile, final Vec3 position, final float yaw) {
        final Mannequin mannequin = new Mannequin(EntityTypes.MANNEQUIN, level);
        mannequin.setComponent(DataComponents.PROFILE, profile);
        mannequin.setCustomName(net.minecraft.network.chat.Component.literal(name));
        mannequin.setCustomNameVisible(true);
        mannequin.absSnapTo(position.x, position.y, position.z, yaw, 0.0F);

        // Clean up any orphaned state for this UUID before registering (defensive).
        STATES.remove(mannequin.getUUID());

        final boolean added = level.addFreshEntity(mannequin);
        if (!added) {
            return null;
        }

        final NpcState state = new NpcState();
        state.anchor = position;
        STATES.put(mannequin.getUUID(), state);

        // Initialize player-like state: full hunger and a spawn point at the current location.
        NpcData.setHunger(mannequin, 20);
        NpcData.setSpawnPoint(mannequin, mannequin.blockPosition());

        // Mirror the initial state to the readable JSON folder (AI-player/<uuid>/data.json).
        if (level.getServer() != null) {
            NpcFileStorage.save(level.getServer(), mannequin);
        }

        // Force-load a radius of chunks around the NPC so it stays active.
        loadChunksForNpc(level, mannequin);
        return mannequin;
    }

    public static NpcState getState(final UUID uuid) {
        return STATES.get(uuid);
    }

    public static java.util.Set<UUID> trackedUuids() {
        return java.util.Set.copyOf(STATES.keySet());
    }

    public static void removeNpc(final UUID uuid) {
        STATES.remove(uuid);
    }

    /**
     * Force-loads a radius of chunks around the NPC using a FORCED ticket, so the NPC's chunks
     * stay loaded and the NPC keeps ticking even when no player is nearby.
     */
    public static void loadChunksForNpc(final Level level, final Mannequin mannequin) {
        if (!(level instanceof ServerLevel serverLevel)) {
            return;
        }
        final ChunkPos chunkPos = ChunkPos.containing(mannequin.blockPosition());
        serverLevel.getChunkSource().addTicketWithRadius(TicketType.FORCED, chunkPos, CHUNK_LOADER_RADIUS);
    }

    /**
     * Removes the force-load ticket for the NPC's chunk. Should be called when an NPC is removed.
     */
    public static void unloadChunksForNpc(final Level level, final Mannequin mannequin) {
        if (!(level instanceof ServerLevel serverLevel)) {
            return;
        }
        final ChunkPos chunkPos = ChunkPos.containing(mannequin.blockPosition());
        serverLevel.getChunkSource().removeTicketWithRadius(TicketType.FORCED, chunkPos, CHUNK_LOADER_RADIUS);
    }

    /**
     * Forces the level to save and FLUSH to disk, which persists entity changes (such as a removed
     * NPC). Vanilla removes a discarded entity from memory but does not always re-write the entity
     * region file immediately, so a removed NPC can reappear on reload. Using flush=true ensures
     * {@code entityManager.saveAll()} runs and the entity region files are written to disk.
     */
    public static void forceSave(final ServerLevel level) {
        level.save(null, true, false);
    }

    /** Removes all tracked NPC state whose entity is no longer present in any loaded level. */
    public static void pruneOrphanedState(final net.minecraft.server.MinecraftServer server) {
        STATES.keySet().removeIf(uuid -> {
            for (final ServerLevel level : server.getAllLevels()) {
                if (level.getEntity(uuid) != null) {
                    return false;
                }
            }
            return true;
        });
    }

    @SubscribeEvent
    static void onServerTick(final TickEvent.ServerTickEvent.Pre event) {
        if (STATES.isEmpty()) {
            return;
        }

        final boolean hardcore = event.server().getWorldData().isHardcore();

        for (final ServerLevel level : event.server().getAllLevels()) {
            for (final Entity entity : level.getAllEntities()) {
                if (!(entity instanceof Mannequin mannequin)) {
                    continue;
                }
                final NpcState state = STATES.get(mannequin.getUUID());
                if (state == null) {
                    continue;
                }

                // Player-like survival: hunger, regeneration, starvation, and respawn.
                tickSurvival(mannequin, state, level, hardcore);

                state.tick++;
                switch (state.behavior) {
                    case JUMP_IN_CIRCLES -> tickJumpInCircles(mannequin, state);
                    case WANDER -> tickWander(mannequin, state);
                    default -> {}
                }
            }

            // Kick off LLM-driven autonomous turns for autonomous NPCs (runs off-thread).
            tickAutonomy(level);
        }
    }

    /**
     * Drives the player-like survival mechanics for an NPC: hunger drain, natural regeneration
     * when well-fed, starvation damage when empty, and respawn on death (unless hardcore).
     */
    private static void tickSurvival(final Mannequin mannequin, final NpcState state, final ServerLevel level, final boolean hardcore) {
        // Handle death -> respawn (non-hardcore only).
        if (mannequin.isDeadOrDying()) {
            if (!hardcore) {
                respawnNpc(mannequin, state, level);
            }
            return;
        }

        // Hunger drains slowly over time.
        if (state.tick % 80 == 0) {
            final int hunger = NpcData.getHunger(mannequin);
            if (hunger > 0) {
                NpcData.setHunger(mannequin, hunger - 1);
            }
        }

        final int hunger = NpcData.getHunger(mannequin);
        final float maxHealth = mannequin.getMaxHealth();

        // Regeneration when well-fed (hunger >= 18).
        if (hunger >= 18 && mannequin.getHealth() < maxHealth && state.tick % 40 == 0) {
            mannequin.heal(1.0F);
        }

        // Starvation damage when food is empty.
        if (hunger <= 0 && state.tick % 80 == 0) {
            mannequin.hurt(mannequin.damageSources().starve(), 1.0F);
        }

        // Pick up nearby items into the NPC's inventory.
        if (state.tick % 10 == 0) {
            pickUpNearbyItems(mannequin, level);
        }

        // Periodically mirror state to the readable JSON folder (AI-player/<uuid>/data.json).
        if (state.tick % 100 == 0 && level.getServer() != null) {
            NpcFileStorage.save(level.getServer(), mannequin);
        }
    }

    /**
     * Picks up nearby dropped items into the NPC's inventory, mimicking player item pickup.
     * Items within a small reach of the NPC are added to its persisted inventory; items that
     * don't fit are left on the ground.
     */
    private static void pickUpNearbyItems(final Mannequin mannequin, final ServerLevel level) {
        final net.minecraft.world.phys.AABB pickupArea = mannequin.getBoundingBox().inflate(1.0, 0.5, 1.0);
        boolean pickedUpAny = false;
        for (final ItemEntity itemEntity : level.getEntitiesOfClass(ItemEntity.class, pickupArea, e -> !e.isRemoved() && !e.hasPickUpDelay())) {
            final net.minecraft.world.item.ItemStack stack = itemEntity.getItem();
            if (stack.isEmpty()) {
                continue;
            }
            final int originalCount = stack.getCount();
            final int leftover = NpcData.addItem(mannequin, stack);
            if (leftover <= 0) {
                itemEntity.discard();
                pickedUpAny = true;
            } else if (leftover < originalCount) {
                // Partially picked up: shrink the dropped stack to what remains.
                itemEntity.setItem(stack.copyWithCount(leftover));
                pickedUpAny = true;
            }
        }
        // Mirror the updated inventory to the readable JSON folder.
        if (pickedUpAny && level.getServer() != null) {
            NpcFileStorage.save(level.getServer(), mannequin);
        }
    }

    /**
     * Respawns a dead NPC at its spawn point (or the world spawn), carrying over its inventory
     * and hunger. The old (dead) entity is removed and a fresh one is spawned.
     */
    private static void respawnNpc(final Mannequin deadNpc, final NpcState state, final ServerLevel level) {
        final int hunger = NpcData.getHunger(deadNpc);

        // Determine the respawn position: the NPC's saved spawn point, or the world spawn.
        net.minecraft.core.BlockPos spawn = NpcData.getSpawnPoint(deadNpc);
        if (spawn == null) {
            spawn = level.getRespawnData().globalPos().pos();
        }
        final int safeY = level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, spawn.getX(), spawn.getZ());
        final net.minecraft.core.BlockPos respawnPos = new net.minecraft.core.BlockPos(spawn.getX(), safeY, spawn.getZ());

        // Remove the dead entity.
        deadNpc.discard();
        STATES.remove(deadNpc.getUUID());

        // Spawn a fresh NPC at the respawn point.
        final Mannequin revived = new Mannequin(EntityTypes.MANNEQUIN, level);
        revived.setComponent(DataComponents.PROFILE, deadNpc.getProfile());
        revived.setCustomName(deadNpc.getCustomName());
        revived.setCustomNameVisible(true);
        revived.absSnapTo(respawnPos.getX() + 0.5, respawnPos.getY(), respawnPos.getZ() + 0.5, deadNpc.getYRot(), 0.0F);
        revived.setHealth(revived.getMaxHealth());

        // Carry over hunger and inventory.
        NpcData.setHunger(revived, hunger);
        NpcData.setSpawnPoint(revived, spawn);
        for (int slot = 0; slot < NpcData.INVENTORY_SIZE; slot++) {
            final ItemStack item = NpcData.getItem(deadNpc, slot);
            if (!item.isEmpty()) {
                NpcData.setItem(revived, slot, item.copy());
            }
        }

        if (level.addFreshEntity(revived)) {
            final NpcState newState = new NpcState();
            newState.behavior = state.behavior;
            newState.radius = state.radius;
            newState.jumping = state.jumping;
            newState.anchor = Vec3.atBottomCenterOf(respawnPos);
            STATES.put(revived.getUUID(), newState);
            loadChunksForNpc(level, revived);

            // Mirror the revived NPC's state to its readable JSON folder, and remove the old
            // (dead) NPC's folder since it has a different UUID.
            if (level.getServer() != null) {
                NpcFileStorage.save(level.getServer(), revived);
                NpcFileStorage.delete(level.getServer(), deadNpc.getUUID());
            }
        }
    }

    private static void tickJumpInCircles(final Mannequin mannequin, final NpcState state) {
        if (state.anchor == null) {
            state.anchor = mannequin.position();
        }

        final double angle = state.tick * 0.15D;
        final double targetX = state.anchor.x + Math.cos(angle) * state.radius;
        final double targetZ = state.anchor.z + Math.sin(angle) * state.radius;

        final double dx = targetX - mannequin.getX();
        final double dz = targetZ - mannequin.getZ();
        final double dist = Math.sqrt(dx * dx + dz * dz);
        if (dist > 0.01D) {
            final double speed = 0.25D;
            mannequin.setDeltaMovement(dx / dist * speed, mannequin.getDeltaMovement().y, dz / dist * speed);
            mannequin.setYRot((float) (Math.toDegrees(Math.atan2(-dx, dz))));
            mannequin.setYBodyRot(mannequin.getYRot());
            mannequin.setXRot(0.0F);
        }

        if (state.jumping && mannequin.onGround()) {
            mannequin.jumpFromGround();
        }

        mannequin.move(MoverType.SELF, mannequin.getDeltaMovement());
    }

    private static void tickWander(final Mannequin mannequin, final NpcState state) {
        if (mannequin.onGround() && state.tick % 40 == 0 && mannequin.getRandom().nextInt(3) == 0) {
            final float yaw = mannequin.getRandom().nextFloat() * 360.0F;
            mannequin.setDeltaMovement(-Math.sin(Math.toRadians(yaw)) * 0.2D, 0.0D, Math.cos(Math.toRadians(yaw)) * 0.2D);
            mannequin.setYRot(yaw);
            mannequin.setYBodyRot(yaw);
        }
        mannequin.move(MoverType.SELF, mannequin.getDeltaMovement());
    }

    // ---- Autonomy (LLM-driven) ----

    /**
     * Enables or disables LLM-driven autonomy for an NPC.
     */
    public static void setAutonomy(final Mannequin mannequin, final boolean enabled) {
        final NpcState state = STATES.get(mannequin.getUUID());
        if (state != null) {
            state.autonomous = enabled;
        }
    }

    public static boolean isAutonomous(final UUID uuid) {
        final NpcState state = STATES.get(uuid);
        return state != null && state.autonomous;
    }

    /**
     * Called each server tick: if an NPC is autonomous and not busy, kick off an autonomous turn
     * on a background thread (so LLM latency never lags the game). Turns are paced so they don't
     * run back-to-back.
     */
    public static void tickAutonomy(final ServerLevel level) {
        if (STATES.isEmpty()) {
            return;
        }
        final MinecraftServer server = level.getServer();
        if (server == null) {
            return;
        }

        for (final Entity entity : level.getAllEntities()) {
            if (!(entity instanceof Mannequin mannequin)) {
                continue;
            }
            final NpcState state = STATES.get(mannequin.getUUID());
            if (state == null || !state.autonomous || state.agentBusy) {
                continue;
            }

            state.ticksSinceLastTurn++;
            // Pace autonomous turns: run one every ~100 ticks (5 seconds).
            if (state.ticksSinceLastTurn < 100) {
                continue;
            }
            state.ticksSinceLastTurn = 0;
            state.agentBusy = true;

            // Capture what we need for the background task.
            final Mannequin npc = mannequin;
            final MinecraftServer finalServer = server;
            net.minecraft.util.Util.backgroundExecutor().execute(() -> {
                try {
                    runAutonomousTurn(finalServer, npc);
                } finally {
                    final NpcState s = STATES.get(npc.getUUID());
                    if (s != null) {
                        s.agentBusy = false;
                    }
                }
            });
        }
    }

    /**
     * Runs one autonomous agent turn for an NPC (off the main thread). The NPC observes its
     * surroundings and decides what to do; the agent loop executes any tool calls.
     */
    private static void runAutonomousTurn(final MinecraftServer server, final Mannequin npc) {
        final NpcConfig config = NpcConfig.load(server);
        if (!config.isConfigured()) {
            return; // No LLM configured; skip silently.
        }

        final NpcAgent agent = new NpcAgent(server, npc, config, new com.example.aiplayer.llm.LlmClient());
        // The NPC "thinks" about its current situation. A passive prompt keeps it acting on the
        // world without requiring a player to speak.
        final String prompt = "You are alone in the world right now. Observe your surroundings and decide "
            + "what to do next. You may move, look around, build, gather, eat, or simply reflect. "
            + "Act autonomously and stay in character.";
        agent.runTurn(prompt);
    }
}