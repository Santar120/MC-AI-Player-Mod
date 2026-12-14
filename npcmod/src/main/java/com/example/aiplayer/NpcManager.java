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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Manages player-skinned NPCs built on top of the vanilla Mannequin entity.
 * Behavior state is stored per-UUID and driven by a server tick event.
 */
public final class NpcManager {
    private static final Logger LOGGER = LoggerFactory.getLogger(NpcManager.class);

    public enum Behavior {
        IDLE,
        JUMP_IN_CIRCLES,
        WANDER,
        FOLLOW;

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

        // ---- Smooth walking (set by the move tool, progressed by the tick handler) ----
        /** The block position the NPC is walking toward; null when not walking. */
        public Vec3 walkTarget;
        /** Remaining walk steps toward the target. */
        public int walkStepsRemaining = 0;
        /** Ticks since the last walk step (used to pace walking one step per few ticks). */
        public int walkTickCounter = 0;

        // ---- Relationships / following ----
        /** The player UUID this NPC is following (set by the follow behavior or a friend relationship). */
        public UUID followTarget;

        // ---- Auto bed-seeking ----
        /** The bed position this NPC is walking to in order to sleep; null when not seeking a bed. */
        public net.minecraft.core.BlockPos sleepTarget;

        // ---- Gather queue (queue up blocks, then mine them one at a time with animation) ----
        /** The queue of block positions the NPC is working through when gathering a resource. */
        public java.util.Deque<net.minecraft.core.BlockPos> gatherQueue = new java.util.ArrayDeque<>();
    }

    /** Number of chunks (radius) to force-load around each NPC. */
    public static final int CHUNK_LOADER_RADIUS = 10;

    /** Hunger level (0-20) below which an NPC auto-eats its designated food. */
    public static final int AUTO_EAT_THRESHOLD = 10;

    /**
     * Minimum ticks between autonomous agent turns (40 ticks = 2 seconds). The NPC now runs in a
     * continuous "mental state": as soon as one turn finishes, the next one starts after this short
     * cooldown, rather than waiting on a fixed long timer. The cooldown just prevents hammering the
     * LLM every single tick; the real pacing comes from the LLM's own latency plus this floor.
     */
    public static final int AUTONOMY_TURN_INTERVAL = 40;

    private static final Map<UUID, NpcState> STATES = new ConcurrentHashMap<>();

    /**
     * How many AI Players are currently running an LLM turn. Used to enforce the parallel_llm limit:
     * when this reaches the configured maximum, no new turns start until one finishes.
     */
    private static final java.util.concurrent.atomic.AtomicInteger ACTIVE_LLM_TURNS = new java.util.concurrent.atomic.AtomicInteger(0);

    /**
     * Recent chat messages heard by each NPC (keyed by NPC UUID), so the agent can see what nearby
     * players said and respond to it. Each entry is a list of "player: message" strings, most recent
     * last, capped to a small window.
     */
    private static final Map<UUID, java.util.List<String>> RECENT_CHAT = new ConcurrentHashMap<>();
    private static final int RECENT_CHAT_LIMIT = 10;

    /**
     * Recent observations each NPC has made of nearby player actions (block breaks/places), keyed by
     * NPC UUID. This is the seed of observational learning — the NPC records what it sees players do
     * so the agent can later recall patterns. Each entry is a list of observation strings, most recent
     * last, capped to a small window.
     */
    private static final Map<UUID, java.util.List<String>> RECENT_OBSERVATIONS = new ConcurrentHashMap<>();
    private static final int RECENT_OBSERVATION_LIMIT = 10;

    private NpcManager() {}

    public static void register(final FMLJavaModLoadingContext context) {
        TickEvent.ServerTickEvent.Pre.BUS.addListener(NpcManager::onServerTick);
        net.minecraftforge.event.entity.living.LivingDeathEvent.BUS.addListener(NpcManager::onLivingDeath);
        net.minecraftforge.event.entity.living.LivingHurtEvent.BUS.addListener(NpcManager::onLivingHurt);
        net.minecraftforge.event.ServerChatEvent.BUS.addListener(NpcManager::onServerChat);
        net.minecraftforge.event.level.BlockEvent.BreakEvent.BUS.addListener(NpcManager::onBlockBreak);
        net.minecraftforge.event.level.BlockEvent.EntityPlaceEvent.BUS.addListener(NpcManager::onBlockPlace);
        NpcCommand.register(context);
    }

    /**
     * Observational learning: when a player breaks a block near an AI Player, the NPC notices and can
     * remember the pattern (what was broken, where). This is the seed of "watching the player and
     * learning" — the NPC records observations it can later recall.
     */
    private static void onBlockBreak(final net.minecraftforge.event.level.BlockEvent.BreakEvent event) {
        observePlayerAction(event.getLevel(), event.getPlayer(), event.getPos(), "broke",
            event.getState().getBlock().getName().getString());
    }

    /**
     * Observational learning: when a player places a block near an AI Player, the NPC notices and can
     * remember the pattern (what was placed, where).
     */
    private static void onBlockPlace(final net.minecraftforge.event.level.BlockEvent.EntityPlaceEvent event) {
        observePlayerAction(event.getLevel(), event.getEntity(), event.getPos(), "placed",
            event.getState().getBlock().getName().getString());
    }

    /**
     * Records a player's block action (break/place) as an observation for any AI Player nearby. The
     * observation is stored in the NPC's recent-observations window so the agent can recall patterns
     * (e.g. "the player keeps placing oak_planks near the base").
     */
    private static void observePlayerAction(final net.minecraft.world.level.LevelAccessor level, final net.minecraft.world.entity.Entity actor,
                                            final net.minecraft.core.BlockPos pos, final String verb, final String blockName) {
        if (actor == null || STATES.isEmpty() || !(level instanceof ServerLevel serverLevel)) {
            return;
        }
        final String actorName = actor.getName() != null ? actor.getName().getString() : "someone";
        final String observation = actorName + " " + verb + " a " + blockName + " at ("
            + pos.getX() + ", " + pos.getY() + ", " + pos.getZ() + ").";
        for (final UUID uuid : STATES.keySet()) {
            final Entity entity = serverLevel.getEntity(uuid);
            if (entity instanceof Mannequin && actor.distanceTo(entity) < 24) {
                RECENT_OBSERVATIONS.computeIfAbsent(uuid, k -> new java.util.concurrent.CopyOnWriteArrayList<>());
                final java.util.List<String> observations = RECENT_OBSERVATIONS.get(uuid);
                observations.add(observation);
                while (observations.size() > RECENT_OBSERVATION_LIMIT) {
                    observations.remove(0);
                }
                break;
            }
        }
    }

    /**
     * Reactive emote: when an AI Player takes damage, it flinches (a quick swing + crouch) so nearby
     * players can see it react to being hurt. This adds non-verbal "aliveness" on top of speech.
     */
    private static void onLivingHurt(final net.minecraftforge.event.entity.living.LivingHurtEvent event) {
        final net.minecraft.world.entity.LivingEntity entity = event.getEntity();
        if (!(entity instanceof Mannequin mannequin)) {
            return;
        }
        // Only react for tracked AI Players.
        if (STATES.get(mannequin.getUUID()) == null) {
            return;
        }
        // Flinch: swing the arm and briefly crouch as a reaction to the hit.
        mannequin.swing(net.minecraft.world.InteractionHand.MAIN_HAND,
            net.minecraft.world.item.component.SwingAnimation.DEFAULT, true);
        mannequin.setPose(net.minecraft.world.entity.Pose.CROUCHING);
    }

    /**
     * Captures chat messages from players who are near an AI Player, so the agent can see and
     * respond to what they said. Only messages from players within range of a tracked NPC are
     * recorded for that NPC.
     */
    private static void onServerChat(final net.minecraftforge.event.ServerChatEvent event) {
        final net.minecraft.server.level.ServerPlayer player = event.getPlayer();
        final String message = event.getMessage().getString();
        if (message == null || message.isEmpty()) {
            return;
        }

        final MinecraftServer server = player.level().getServer();
        if (server == null) {
            return;
        }
        for (final UUID uuid : STATES.keySet()) {
            // Find the NPC entity for this UUID across all levels.
            for (final ServerLevel level : server.getAllLevels()) {
                final Entity entity = level.getEntity(uuid);
                if (entity instanceof Mannequin && player.distanceTo(entity) < 32) {
                    final String entry = player.getGameProfile().name() + ": " + message;
                    final java.util.List<String> chat =
                        RECENT_CHAT.computeIfAbsent(uuid, k -> new java.util.concurrent.CopyOnWriteArrayList<>());
                    chat.add(entry);
                    // Cap the window: keep only the most recent RECENT_CHAT_LIMIT entries.
                    while (chat.size() > RECENT_CHAT_LIMIT) {
                        chat.remove(0);
                    }
                    break;
                }
            }
        }
    }

    /** Returns the recent chat messages heard by an NPC (most recent last), or an empty list. */
    public static java.util.List<String> getRecentChat(final UUID uuid) {
        return RECENT_CHAT.getOrDefault(uuid, java.util.List.of());
    }

    /** Returns the recent observations an NPC has made of nearby player actions (most recent last). */
    public static java.util.List<String> getRecentObservations(final UUID uuid) {
        return RECENT_OBSERVATIONS.getOrDefault(uuid, java.util.List.of());
    }

    /** Clears the recent chat for an NPC (e.g. on removal). */
    public static void clearRecentChat(final UUID uuid) {
        RECENT_CHAT.remove(uuid);
    }

    /**
     * Announces the death of an AI Player in chat, including the cause of death, so players know
     * what happened (like the death message shown for real players). The message is prefixed with
     * "AI " so it reads e.g. "AI Steve was slain by Santar120".
     */
    private static void onLivingDeath(final net.minecraftforge.event.entity.living.LivingDeathEvent event) {
        final net.minecraft.world.entity.LivingEntity entity = event.getEntity();
        if (!(entity instanceof Mannequin)) {
            return;
        }
        // Only announce for tracked AI Players.
        if (STATES.get(entity.getUUID()) == null) {
            return;
        }

        final net.minecraft.world.damagesource.DamageSource source = event.getSource();
        // The localized death message already includes the victim's name (e.g. "Steve was slain by X").
        final String deathMessage = source != null ? source.getLocalizedDeathMessage(entity).getString() : "died";
        final net.minecraft.network.chat.Component message = net.minecraft.network.chat.Component.literal(
            "AI " + deathMessage
        );
        final MinecraftServer server = entity.level().getServer();
        if (server != null) {
            server.getPlayerList().broadcastSystemMessage(message, false);
        }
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

        // Give the NPC a basic starter kit so it isn't at ground zero (wooden tools + a few apples).
        giveStarterKit(mannequin);

        // Mirror the initial state to the readable JSON folder (AI-player/<uuid>/data.json).
        if (level.getServer() != null) {
            NpcFileStorage.save(level.getServer(), mannequin);
        }

        // Force-load a radius of chunks around the NPC so it stays active.
        loadChunksForNpc(level, mannequin);
        return mannequin;
    }

    /**
     * Gives a newly-spawned NPC a basic starter kit so it isn't at ground zero: a set of wooden
     * tools and a few apples. Items are added to the NPC's persisted inventory.
     */
    private static void giveStarterKit(final Mannequin mannequin) {
        final net.minecraft.world.item.Item[] starterItems = {
            net.minecraft.world.item.Items.WOODEN_SWORD,
            net.minecraft.world.item.Items.WOODEN_PICKAXE,
            net.minecraft.world.item.Items.WOODEN_AXE,
            net.minecraft.world.item.Items.WOODEN_SHOVEL,
            net.minecraft.world.item.Items.WOODEN_HOE
        };
        for (final net.minecraft.world.item.Item item : starterItems) {
            NpcData.addItem(mannequin, new ItemStack(item));
        }
        // A few apples for food.
        NpcData.addItem(mannequin, new ItemStack(net.minecraft.world.item.Items.APPLE, 5));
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

    /**
     * Re-registers any AI Player entity that exists in a loaded level but is missing from the
     * in-memory {@code STATES} map. This is needed after a world reload: the Mannequins are loaded
     * back from disk (with their CUSTOM_DATA intact), but {@code STATES} is not persisted, so
     * without this scan the NPCs would be invisible to {@code /ai-player list} and could not have
     * autonomy enabled. Runs at most once every {@code RESCAN_INTERVAL} ticks to stay cheap.
     */
    private static int rescanTickCounter = 0;
    private static final int RESCAN_INTERVAL = 100;

    private static void rescanForUntrackedNpcs(final net.minecraft.server.MinecraftServer server) {
        if (++rescanTickCounter < RESCAN_INTERVAL) {
            return;
        }
        rescanTickCounter = 0;

        for (final ServerLevel level : server.getAllLevels()) {
            for (final Entity entity : level.getAllEntities()) {
                if (!(entity instanceof Mannequin mannequin)) {
                    continue;
                }
                if (STATES.containsKey(mannequin.getUUID())) {
                    continue; // Already tracked.
                }
                if (!NpcData.isNpcEntity(mannequin)) {
                    continue; // Not one of our NPCs (e.g. a vanilla mannequin).
                }

                // Rebuild a fresh state for this NPC, restoring its persisted autonomy flag so the
                // player doesn't have to re-enable autonomy after every world reload.
                final NpcState state = new NpcState();
                state.anchor = mannequin.position();
                state.autonomous = NpcData.getAutonomous(mannequin);
                STATES.put(mannequin.getUUID(), state);

                // Re-apply the chunk force-load ticket so the NPC's chunks stay loaded.
                loadChunksForNpc(level, mannequin);
            }
        }
    }

    /** Whether the GUI config has been synced into the runtime config on this server session. */
    private static boolean configSynced = false;

    /** The most recent server instance, so client-side code (the config screen) can re-sync. */
    private static volatile MinecraftServer lastServer;

    /**
     * Re-syncs the GUI config into the runtime config. Called from the config screen after the user
     * saves, so changes apply immediately when a world is loaded (no restart needed). No-op when no
     * server is running (e.g. editing settings from the title screen — the sync happens on world load).
     */
    public static void resyncRuntimeConfig() {
        final MinecraftServer server = lastServer;
        if (server != null) {
            AIPlayerConfig.syncToRuntime(server);
        }
    }

    @SubscribeEvent
    static void onServerTick(final TickEvent.ServerTickEvent.Pre event) {
        lastServer = event.server();
        // On the first server tick, sync the in-game GUI config (Forge config) into the runtime
        // NpcConfig JSON, so whatever the user set in the mod settings screen is what the mod uses.
        if (!configSynced) {
            configSynced = true;
            AIPlayerConfig.syncToRuntime(event.server());
            // Once per server session, detect the LLM server's real context window (the slot's
            // active n_ctx, like the Daily app does) so the debug display and sleep gate measure
            // against the actual limit instead of the 8192 fallback. No-op if already attempted.
            NpcAgent.detectContextWindowAsync(event.server());
        }

        // Periodically re-scan for AI Player entities that exist in the world but aren't in our
        // in-memory state map. This happens after a world reload: the Mannequins are loaded back
        // from disk, but STATES (which is not persisted) is empty, so without this scan the NPCs
        // would be invisible to /ai-player list and couldn't have autonomy enabled.
        rescanForUntrackedNpcs(event.server());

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
                // Progress any in-progress smooth walk (set by the move tool) one step per few ticks,
                // so the NPC visibly strides instead of snapping in a single tick.
                tickSmoothWalk(mannequin, state);
                // Relationships: follow friends, and defend against enemies/attacks.
                tickRelationships(mannequin, state, level);
                // Auto bed-seeking: at night (or when tired), walk to a nearby bed and sleep.
                tickBedSeeking(mannequin, state, level);
                switch (state.behavior) {
                    case JUMP_IN_CIRCLES -> tickJumpInCircles(mannequin, state);
                    case WANDER -> tickWander(mannequin, state);
                    case FOLLOW -> tickFollow(mannequin, state, level);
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

        // Hunger drains ONLY via the vanilla exhaustion model: an NPC that is idle (not sprinting,
        // swimming, jumping, mining, or attacking) gains no exhaustion and loses no hunger. Activity
        // adds exhaustion (see addExhaustion); every 4.0 exhaustion costs 1 hunger (handled in NpcData).
        // A small idle trickle is intentionally omitted to match vanilla, where standing still is free.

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

        // Auto-eat the designated food when hunger gets low.
        if (hunger < AUTO_EAT_THRESHOLD && state.tick % 40 == 0) {
            autoEat(mannequin);
        }

        // Reactive emote: slump (crouch) when very hungry, so nearby players can see it's struggling.
        if (hunger <= 4 && state.tick % 60 == 0 && mannequin.getPose() != net.minecraft.world.entity.Pose.CROUCHING) {
            mannequin.setPose(net.minecraft.world.entity.Pose.CROUCHING);
        }

        // Needs beyond hunger: comfort and social decay slowly over time. Comfort is restored by
        // sleeping in a bed; social is restored by being near other players (friends especially).
        if (state.tick % 200 == 0) {
            int comfort = NpcData.getComfort(mannequin);
            if (comfort > 0) {
                NpcData.setComfort(mannequin, comfort - 1);
            }
            int social = NpcData.getSocial(mannequin);
            if (social > 0) {
                // Being near a player restores social need; otherwise it decays.
                boolean nearPlayer = false;
                if (level.getServer() != null) {
                    for (final net.minecraft.server.level.ServerPlayer player : level.getServer().getPlayerList().getPlayers()) {
                        if (player.distanceTo(mannequin) < 16) {
                            nearPlayer = true;
                            break;
                        }
                    }
                }
                if (nearPlayer) {
                    NpcData.setSocial(mannequin, Math.min(20, social + 1));
                } else {
                    NpcData.setSocial(mannequin, social - 1);
                }
            }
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
                // Send the "take item" packet to tracking players so the client plays the familiar
                // item-pickup sound (vanilla plays it from this packet; our custom pickup path would
                // otherwise be silent).
                sendTakeItemPacket(level, itemEntity, mannequin, originalCount);
                itemEntity.discard();
                pickedUpAny = true;
            } else if (leftover < originalCount) {
                // Partially picked up: shrink the dropped stack to what remains.
                final int taken = originalCount - leftover;
                sendTakeItemPacket(level, itemEntity, mannequin, taken);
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
     * Sends the ClientboundTakeItemEntityPacket to players tracking the NPC, which makes the client
     * play the item-pickup sound and animate the item flying into the NPC's inventory — the same
     * feedback a player gets when picking something up.
     */
    private static void sendTakeItemPacket(final ServerLevel level, final ItemEntity itemEntity, final Mannequin mannequin, final int amount) {
        try {
            final net.minecraft.network.protocol.game.ClientboundTakeItemEntityPacket packet =
                new net.minecraft.network.protocol.game.ClientboundTakeItemEntityPacket(itemEntity.getId(), mannequin.getId(), amount);
            level.getChunkSource().sendToTrackingPlayers(mannequin, packet);
        } catch (final RuntimeException ignored) {
            // If the packet can't be sent (e.g. entity not tracked), just skip the sound.
        }
    }

    /**
     * Auto-eats the NPC's designated food when hunger is low. The food is taken from the NPC's
     * inventory (or given to its hand), its nutrition restores hunger, and one item is consumed.
     * Does nothing if no food item is designated or the NPC has no food available.
     */
    private static void autoEat(final Mannequin mannequin) {
        final String foodId = NpcData.getFoodItem(mannequin);
        if (foodId == null) {
            return;
        }

        final net.minecraft.resources.Identifier itemId = net.minecraft.resources.Identifier.parse(foodId);
        final net.minecraft.world.item.Item foodItem = net.minecraft.core.registries.BuiltInRegistries.ITEM.getValue(itemId);
        if (foodItem == null) {
            return; // Designated food no longer exists.
        }

        // Find the food in the NPC's inventory.
        int foodSlot = -1;
        for (int slot = 0; slot < NpcData.INVENTORY_SIZE; slot++) {
            final net.minecraft.world.item.ItemStack stack = NpcData.getItem(mannequin, slot);
            if (!stack.isEmpty() && stack.getItem() == foodItem) {
                foodSlot = slot;
                break;
            }
        }
        if (foodSlot < 0) {
            return; // No food available to eat.
        }

        // Determine the nutrition this food restores.
        final net.minecraft.world.item.ItemStack foodStack = NpcData.getItem(mannequin, foodSlot);
        final net.minecraft.world.food.FoodProperties foodProperties = foodStack.get(net.minecraft.core.component.DataComponents.FOOD);
        final int nutrition = foodProperties != null ? foodProperties.nutrition() : 4;

        // Restore hunger (capped at 20) and consume one item.
        final int currentHunger = NpcData.getHunger(mannequin);
        NpcData.setHunger(mannequin, Math.min(20, currentHunger + nutrition));
        foodStack.shrink(1);
        NpcData.setItem(mannequin, foodSlot, foodStack);

        // Mirror to the readable JSON folder.
        if (mannequin.level().getServer() != null) {
            NpcFileStorage.save(mannequin.level().getServer(), mannequin);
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
        // Walking adds a small amount of exhaustion (vanilla walking on the ground is free, but this
        // keeps wandering NPCs from starving indefinitely; a gentle trickle).
        NpcData.addExhaustion(mannequin, 0.02F);
    }

    /**
     * Progresses an in-progress smooth walk (set by the move tool) one step every few ticks, so the
     * NPC visibly strides toward its target instead of snapping there in a single tick. Each step
     * nudges the NPC toward the target using physics movement (so it collides with terrain and falls
     * if there's no ground), and the walk ends when the steps run out or the NPC reaches the target.
     */
    private static void tickSmoothWalk(final Mannequin mannequin, final NpcState state) {
        if (state.walkTarget == null) {
            return;
        }

        // Aim toward the target.
        final double dx = state.walkTarget.x - mannequin.getX();
        final double dz = state.walkTarget.z - mannequin.getZ();
        final double dist = Math.sqrt(dx * dx + dz * dz);
        if (dist < 0.3) {
            // Reached the target: stop walking.
            state.walkTarget = null;
            state.walkStepsRemaining = 0;
            mannequin.setDeltaMovement(0.0D, mannequin.getDeltaMovement().y, 0.0D);
            return;
        }

        // Set a STEADY walking velocity toward the target (not an impulse added on top of existing
        // movement). The NPC's normal physics then carries it smoothly each tick — this is what makes
        // the walk look like walking instead of a series of shoves. We re-aim every tick so it tracks
        // the target, and face the direction of travel.
        final double speed = 0.25; // blocks per tick (a natural walking pace)
        mannequin.setDeltaMovement((dx / dist) * speed, mannequin.getDeltaMovement().y, (dz / dist) * speed);
        final float yaw = (float) (Math.toDegrees(Math.atan2(-dx, dz)));
        mannequin.setYRot(yaw);
        mannequin.setYBodyRot(yaw);
        mannequin.setYHeadRot(yaw);

        // Safety cap: stop after the walk budget is exhausted (in case the NPC gets stuck and can't
        // reach the target). Apply a little exhaustion for the effort.
        state.walkStepsRemaining--;
        NpcData.addExhaustion(mannequin, 0.005F);
        if (state.walkStepsRemaining <= 0) {
            state.walkTarget = null;
            mannequin.setDeltaMovement(0.0D, mannequin.getDeltaMovement().y, 0.0D);
        }
    }

    /**
     * Relationship-driven behavior: if the NPC is following a friend, keep walking toward them; and
     * if a player the NPC considers an enemy is nearby and attacking, defend itself. This is the
     * "social" half of coming alive — the NPC forms attachments and protects them.
     */
    private static void tickRelationships(final Mannequin mannequin, final NpcState state, final ServerLevel level) {
        // Self-protection: if the NPC is being attacked by a player it considers an enemy, hit back.
        if (state.tick % 20 == 0) {
            final net.minecraft.world.entity.LivingEntity attacker = findAttacker(mannequin);
            if (attacker != null) {
                final String attackerName = attacker.getName().getString();
                if (NpcData.getRelationship(mannequin, attackerName).equals(NpcData.RELATION_ENEMY)) {
                    // Defend: attack the enemy.
                    attacker.hurt(mannequin.damageSources().mobAttack(mannequin), 4.0F);
                    attacker.knockback(0.4, mannequin.getX() - attacker.getX(), mannequin.getZ() - attacker.getZ(),
                        mannequin.damageSources().mobAttack(mannequin), 4.0F, false);
                }
            }
        }

        // Mutual defense (multi-NPC cooperation): if a nearby AI Player friend is being attacked by a
        // monster, help them fight it off. This is the seed of NPCs looking out for each other.
        if (state.tick % 40 == 0) {
            helpNearbyFriendInTrouble(mannequin, level);
        }
    }

    /**
     * Multi-NPC cooperation: if a nearby AI Player (a friend) is being attacked by a monster, this NPC
     * rushes to help and hits the monster. Makes AI Players look out for each other.
     */
    private static void helpNearbyFriendInTrouble(final Mannequin mannequin, final ServerLevel level) {
        for (final UUID otherUuid : STATES.keySet()) {
            if (otherUuid.equals(mannequin.getUUID())) {
                continue; // skip self
            }
            final Entity otherEntity = level.getEntity(otherUuid);
            if (!(otherEntity instanceof Mannequin otherNpc) || otherNpc.isDeadOrDying()) {
                continue;
            }
            // Only help friends (or neutral NPCs we're cooperating with), within a reasonable range.
            if (mannequin.distanceTo(otherNpc) > 16) {
                continue;
            }
            // Is the friend being attacked by a monster?
            final net.minecraft.world.entity.LivingEntity friendAttacker = findAttacker(otherNpc);
            if (friendAttacker instanceof net.minecraft.world.entity.monster.Monster monster) {
                // Help: hit the monster attacking the friend.
                monster.hurt(mannequin.damageSources().mobAttack(mannequin), 4.0F);
                monster.knockback(0.4, mannequin.getX() - monster.getX(), mannequin.getZ() - monster.getZ(),
                    mannequin.damageSources().mobAttack(mannequin), 4.0F, false);
            }
        }
    }

    /**
     * FOLLOW behavior: walk toward the follow target (a player) if they're nearby, keeping a small
     * distance. Used when the NPC is told to follow a friend.
     */
    private static void tickFollow(final Mannequin mannequin, final NpcState state, final ServerLevel level) {
        if (state.followTarget == null) {
            return;
        }
        final net.minecraft.world.entity.Entity target = level.getEntity(state.followTarget);
        if (!(target instanceof net.minecraft.world.entity.player.Player player)) {
            // Target gone (logged out / dead): stop following.
            state.followTarget = null;
            return;
        }
        final double distance = mannequin.distanceTo(player);
        // Keep a few blocks' distance; walk toward the player if too far.
        if (distance > 4.0) {
            final double dx = player.getX() - mannequin.getX();
            final double dz = player.getZ() - mannequin.getZ();
            final double len = Math.sqrt(dx * dx + dz * dz);
            if (len > 0.001) {
                final double speed = 0.25;
                mannequin.setDeltaMovement((dx / len) * speed, mannequin.getDeltaMovement().y, (dz / len) * speed);
                final float yaw = (float) (Math.toDegrees(Math.atan2(-dx, dz)));
                mannequin.setYRot(yaw);
                mannequin.setYBodyRot(yaw);
                mannequin.move(MoverType.SELF, mannequin.getDeltaMovement());
                NpcData.addExhaustion(mannequin, 0.005F);
            }
        }
    }

    /**
     * Auto bed-seeking: when it's night (or the NPC is tired / low on comfort), the NPC walks to a
     * nearby bed and sleeps in it — so it doesn't just wander around in the dark. Once it reaches the
     * bed it lies down and runs its sleep cycle (compaction + dream). If there's no bed nearby, it
     * gives up seeking and wanders instead.
     */
    private static void tickBedSeeking(final Mannequin mannequin, final NpcState state, final ServerLevel level) {
        // Only autonomous NPCs auto-seek beds (so manual/behavior-driven NPCs aren't hijacked).
        if (!state.autonomous) {
            return;
        }
        // Already sleeping in a bed: nothing to do.
        if (mannequin.isSleeping()) {
            return;
        }

        // Decide whether the NPC wants to sleep: it's night, OR its comfort need is low.
        final long dayTime = level.getOverworldClockTime() % 24000L;
        final boolean isNight = dayTime >= 12000L;
        final int comfort = NpcData.getComfort(mannequin);
        final boolean wantsToSleep = isNight || comfort <= 6;
        if (!wantsToSleep) {
            state.sleepTarget = null;
            return;
        }

        // If we already have a bed target, walk toward it; when close, lie down and sleep.
        if (state.sleepTarget != null) {
            final net.minecraft.world.phys.Vec3 bedCenter = net.minecraft.world.phys.Vec3.atCenterOf(state.sleepTarget);
            final double distance = mannequin.position().distanceTo(bedCenter);
            if (distance < 2.0) {
                // Reached the bed: lie down and run the sleep cycle.
                if (mannequin.startSleeping(state.sleepTarget)) {
                    state.sleepTarget = null;
                    // Run the sleep cycle (compaction + dream) off-thread.
                    final MinecraftServer server = level.getServer();
                    if (server != null) {
                        final NpcConfig config = NpcConfig.load(server);
                        if (config.isConfigured()) {
                            final Mannequin npcRef = mannequin;
                            net.minecraft.util.Util.backgroundExecutor().execute(() -> {
                                try {
                                    new NpcCompaction(server, npcRef, config, new com.example.aiplayer.llm.LlmClient()).sleep();
                                } catch (final Exception e) {
                                    LOGGER.error("NPC {} failed to sleep in bed", npcRef.getUUID(), e);
                                }
                            });
                        }
                    }
                } else {
                    // Bed became unavailable; clear the target and try again later.
                    state.sleepTarget = null;
                }
                return;
            }
            // Walk toward the bed.
            walkToward(mannequin, net.minecraft.world.phys.Vec3.atCenterOf(state.sleepTarget));
            return;
        }

        // No target yet: prefer the NPC's remembered bed (so it always finds its way home), then its
        // remembered home, then any nearby bed. This is the persistent "where I live" memory.
        net.minecraft.core.BlockPos bed = NpcData.getBed(mannequin);
        if (bed == null || level.getBlockState(bed).getBlock() != net.minecraft.world.level.block.Blocks.AIR
                || !(level.getBlockState(bed).getBlock() instanceof net.minecraft.world.level.block.BedBlock)) {
            // Remembered bed is gone or invalid; fall back to home, then a nearby scan.
            bed = null;
        }
        if (bed == null) {
            final net.minecraft.core.BlockPos home = NpcData.getHome(mannequin);
            if (home != null) {
                // Look for a bed near the remembered home.
                bed = findNearbyBed(mannequin, level, home, 8);
            }
        }
        if (bed == null) {
            bed = findNearbyBed(mannequin, level, 16);
        }
        if (bed != null) {
            state.sleepTarget = bed;
            // Remember this bed as "my bed" so the NPC can find it again later.
            NpcData.setBed(mannequin, bed);
        }
    }

    /**
     * Walks the NPC toward a target position (used for bed-seeking). Adds a little exhaustion for the
     * effort, like other movement.
     */
    private static void walkToward(final Mannequin mannequin, final net.minecraft.world.phys.Vec3 target) {
        final double dx = target.x - mannequin.getX();
        final double dz = target.z - mannequin.getZ();
        final double len = Math.sqrt(dx * dx + dz * dz);
        if (len > 0.001) {
            final double speed = 0.25;
            mannequin.setDeltaMovement((dx / len) * speed, mannequin.getDeltaMovement().y, (dz / len) * speed);
            final float yaw = (float) (Math.toDegrees(Math.atan2(-dx, dz)));
            mannequin.setYRot(yaw);
            mannequin.setYBodyRot(yaw);
            mannequin.move(MoverType.SELF, mannequin.getDeltaMovement());
            NpcData.addExhaustion(mannequin, 0.005F);
        }
    }

    /**
     * Finds a nearby unoccupied bed within the given radius, or null if there is none.
     */
    private static net.minecraft.core.BlockPos findNearbyBed(final Mannequin mannequin, final ServerLevel level, final int radius) {
        final net.minecraft.core.BlockPos origin = mannequin.blockPosition();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -radius; dy <= radius; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    final net.minecraft.core.BlockPos pos = origin.offset(dx, dy, dz);
                    final net.minecraft.world.level.block.state.BlockState state = level.getBlockState(pos);
                    if (state.getBlock() instanceof net.minecraft.world.level.block.BedBlock
                        && !state.getValue(net.minecraft.world.level.block.BedBlock.OCCUPIED)) {
                        return pos;
                    }
                }
            }
        }
        return null;
    }

    /**
     * Finds an unoccupied bed within the given radius of a specific center position (used to look for
     * a bed near the NPC's remembered home). Returns null if there is none.
     */
    private static net.minecraft.core.BlockPos findNearbyBed(final Mannequin mannequin, final ServerLevel level,
                                                             final net.minecraft.core.BlockPos center, final int radius) {
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -radius; dy <= radius; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    final net.minecraft.core.BlockPos pos = center.offset(dx, dy, dz);
                    final net.minecraft.world.level.block.state.BlockState state = level.getBlockState(pos);
                    if (state.getBlock() instanceof net.minecraft.world.level.block.BedBlock
                        && !state.getValue(net.minecraft.world.level.block.BedBlock.OCCUPIED)) {
                        return pos;
                    }
                }
            }
        }
        return null;
    }

    /**
     * Finds the entity that most recently hurt this NPC (its current attacker), if any. Used for
     * self-protection against enemies. Prefers a player attacker, then a mob attacker.
     */
    private static net.minecraft.world.entity.LivingEntity findAttacker(final Mannequin mannequin) {
        final net.minecraft.world.entity.player.Player lastPlayer = mannequin.getLastHurtByPlayer();
        if (lastPlayer != null && mannequin.getLastHurtByPlayerMemoryTime() > 0) {
            return lastPlayer;
        }
        final net.minecraft.world.entity.LivingEntity lastMob = mannequin.getLastHurtByMob();
        if (lastMob != null && mannequin.getLastHurtByMobTimestamp() > 0) {
            return lastMob;
        }
        return null;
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
        // Persist the autonomy flag on the NPC so it survives a world reload (instead of having to
        // re-enable it every time).
        NpcData.setAutonomous(mannequin, enabled);
        if (mannequin.level().getServer() != null) {
            NpcFileStorage.save(mannequin.level().getServer(), mannequin);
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
            // Pace autonomous turns: run one every ~200 ticks (10 seconds) so the NPC doesn't
            // spin in fast, repetitive cycles.
            if (state.ticksSinceLastTurn < AUTONOMY_TURN_INTERVAL) {
                continue;
            }

            // Parallel-LLM limit: don't start a new turn if we've already hit the configured maximum
            // of simultaneous LLM turns. (When parallel_llm is 1, this serializes turns; when higher,
            // up to that many run at once.)
            final NpcConfig parallelConfig = NpcConfig.load(server);
            if (ACTIVE_LLM_TURNS.get() >= parallelConfig.getParallelLlm()) {
                continue;
            }

            state.ticksSinceLastTurn = 0;
            state.agentBusy = true;
            ACTIVE_LLM_TURNS.incrementAndGet();

            // Capture what we need for the background task.
            final Mannequin npc = mannequin;
            final MinecraftServer finalServer = server;
            net.minecraft.util.Util.backgroundExecutor().execute(() -> {
                try {
                    // Sleep gate: if the NPC's context window has filled past its sleep threshold,
                    // it "sleeps" first (compacts the session into a continuity summary and runs the
                    // REM memory-verification pass) instead of taking a normal turn. After sleeping it
                    // wakes with a small context and can keep going.
                    final NpcConfig sleepConfig = NpcConfig.load(finalServer);

                    // Debug aid: if enabled, announce each autonomous AI tick in chat so the player can
                    // see the cycle actually running (and confirm autonomy is wired up).
                    if (sleepConfig.isConfigured()) {
                        final NpcAgent probe = new NpcAgent(finalServer, npc, sleepConfig, new com.example.aiplayer.llm.LlmClient());
                        final int[] usage = probe.computeContextUsage(); // [usedTokens, windowTokens, percentage, windowSource]
                        final int usedTokens = usage[0];
                        final int windowTokens = usage[1];
                        final int percentage = usage[2];
                        final int windowSource = usage.length > 3 ? usage[3] : 0;
                        final String windowLabel = windowSource == 2 ? "manual" : (windowSource == 1 ? "detected" : "fallback");

                        // Debug aid: announce each tick with the NPC's context-token usage (used/total
                        // and percentage), so the player can see how much of the (possibly parallel-split)
                        // window each NPC is using and how to size their parallel_llm.
                        if (sleepConfig.isDebugTicks()) {
                            final String npcName = npc.getCustomName() != null ? npc.getCustomName().getString() : npc.getUUID().toString();
                            // Troubleshooting aid: show how many session messages the NPC actually has
                            // loaded, so a session that keeps resetting to zero is obvious at a glance.
                            final int sessionMessages = NpcSession.load(finalServer, npc.getUUID()).size();
                            finalServer.getPlayerList().broadcastSystemMessage(
                                net.minecraft.network.chat.Component.literal("[AI cycle] " + npcName
                                    + " — context: " + usedTokens + "/" + windowTokens + " tokens (" + percentage
                                    + "%, window: " + windowLabel + "), session: " + sessionMessages + " msgs"), false);
                        }

                        // Sleep gate: if context usage is at/above the threshold, the NPC sleeps. If
                        // there's no bed nearby, it sleeps where it stands (compaction still runs).
                        if (percentage >= sleepConfig.getSleepThreshold()) {
                            LOGGER.info("NPC {} is sleeping: context usage {}% >= threshold {}%",
                                npc.getUUID(), percentage, sleepConfig.getSleepThreshold());
                            final NpcCompaction compaction = new NpcCompaction(finalServer, npc, sleepConfig, new com.example.aiplayer.llm.LlmClient());
                            compaction.sleep();
                            return; // The next tick will run a normal turn with the compacted context.
                        }
                    }
                    runAutonomousTurn(finalServer, npc);
                } finally {
                    ACTIVE_LLM_TURNS.decrementAndGet();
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
        // The NPC "thinks" about its current situation. The prompt references its actual survival
        // state and recent chat so it acts on real circumstances instead of repeating itself.
        final int hunger = NpcData.getHunger(npc);
        final StringBuilder prompt = new StringBuilder();

        // If the NPC has an active plan, steer it to keep working through that plan (continuing from
        // where it left off) rather than starting something new each turn.
        final NpcPlan plan = NpcPlan.load(server, npc.getUUID());
        if (plan != null && plan.status.equals(NpcPlan.STATUS_ACTIVE)) {
            prompt.append("Continue your active plan: \"").append(plan.goal).append("\". ");
            prompt.append("You are on ").append(plan.progressLine()).append(". ");
            prompt.append("Carry out the current step now, then check it against your prediction: ");
            prompt.append("if reality matches, use advance_plan; if it diverged, use cancel_plan and set_plan to replan. ");
            prompt.append("Do NOT restart the plan from the beginning. ");
        } else {
            prompt.append("Time passes in the world. Consider your current state and recent events, then take ");
            prompt.append("one concrete action (move, mine/gather, build, eat, or talk). ");
            prompt.append("Do NOT repeat something you already did or said recently — check your session history. ");
            prompt.append("If you have a multi-step job ahead (e.g. mine a patch, gather materials, eat up to full), ");
            prompt.append("use set_plan to plan it out, then work through it with advance_plan across turns. ");
        }
        if (hunger <= 6) {
            prompt.append("You are hungry (").append(hunger).append("/20). Eating comes FIRST: if you have an active plan, ");
            prompt.append("pause it (do not abandon it — remember what you were doing), use the eat tool to eat food from your ");
            prompt.append("inventory until you are no longer hungry, then go back to your original plan and continue where you left off. ");
        }
        prompt.append("Stay in character and act autonomously.");
        agent.runTurn(prompt.toString());
    }

    /**
     * Puts ALL AI Players to sleep for the end of the day: each one runs its sleep cycle (compaction +
     * memory verification + a dream) off the main thread, and once they've all finished, the world
     * clock advances to the next day (the vanilla WAKE_UP_FROM_SLEEP marker, the same one players use).
     * Returns the number of AI Players that were put to sleep.
     */
    public static int sleepAllAndAdvanceDay(final MinecraftServer server) {
        // Collect all live AI Player mannequins across all levels.
        final java.util.List<Mannequin> npcs = new java.util.ArrayList<>();
        for (final ServerLevel level : server.getAllLevels()) {
            for (final Entity entity : level.getAllEntities()) {
                if (entity instanceof Mannequin mannequin && STATES.containsKey(mannequin.getUUID())) {
                    npcs.add(mannequin);
                }
            }
        }
        if (npcs.isEmpty()) {
            return 0;
        }

        final NpcConfig config = NpcConfig.load(server);
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(npcs.size());

        // Run each NPC's sleep cycle off-thread; count down when done.
        for (final Mannequin npc : npcs) {
            net.minecraft.util.Util.backgroundExecutor().execute(() -> {
                try {
                    if (config.isConfigured()) {
                        final NpcCompaction compaction = new NpcCompaction(server, npc, config, new com.example.aiplayer.llm.LlmClient());
                        compaction.sleep();
                    }
                } catch (final Exception e) {
                    LOGGER.error("NPC {} failed to sleep", npc.getUUID(), e);
                } finally {
                    latch.countDown();
                }
            });
        }

        // Wait for all NPCs to finish sleeping (with a timeout so we don't hang the caller forever),
        // then advance the world clock to the next day.
        try {
            latch.await(60, java.util.concurrent.TimeUnit.SECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        // Advance the overworld clock to the next day (vanilla wake-up-from-sleep marker).
        final ServerLevel overworld = server.overworld();
        final java.util.Optional<net.minecraft.core.Holder<net.minecraft.world.clock.WorldClock>> defaultClock =
            overworld.dimensionType().defaultClock();
        if (defaultClock.isPresent()) {
            server.clockManager().moveToTimeMarker(defaultClock.get(), net.minecraft.world.clock.ClockTimeMarkers.WAKE_UP_FROM_SLEEP);
            server.getPlayerList().broadcastAll(server.clockManager().createFullSyncPacket());
        }
        return npcs.size();
    }
}