package com.example.aiplayer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.MobCategory;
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
    private static final net.minecraft.world.level.storage.LevelResource NPC_DIR =
        new net.minecraft.world.level.storage.LevelResource("AI-player");
    private static final String DEFAULT_SPAWN_MARKER = "default-spawns-created";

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
        /** Dry-ground waypoints used to route around water and solid obstacles on the way to walkTarget. */
        public java.util.Deque<Vec3> walkWaterWaypoints = new java.util.ArrayDeque<>();
        /** Remaining walk steps toward the target. */
        public int walkStepsRemaining = 0;
        /** Ticks remaining before the next short point-to-point stride. */
        public int walkTickCounter = 0;

        // ---- Synchronous movement (wait until arrival before the next action) ----
        /** Completes when the current synchronous walk finishes (arrived, blocked, or timed out). */
        public java.util.concurrent.CompletableFuture<String> walkCompletion;
        /** Ticks the current synchronous walk has been running (for the timeout). */
        public int walkSyncTicks = 0;
        /** Max ticks a synchronous walk waits before giving up (so a stuck path can't hang the turn). */
        public static final int WALK_SYNC_TIMEOUT_TICKS = 200;

        // ---- Plan step verification (the "code the checks" half of plan execution) ----
        /** The plan step index this snapshot was captured for (so we re-capture when the step changes). */
        public int planStepIndex = -1;
        /** NPC state snapshot taken when the current plan step began, used to verify the step's outcome. */
        public NpcReconciler.Snapshot planStepSnapshot;

        // ---- Combat / self-defense ----
        /** Health the NPC had before the most recent hit, used to measure how hard it was hit. */
        public float lastKnownHealth = -1.0F;
        /** Whether the NPC has already de-escalated from the current attacker (said "sorry, accident?"). */
        public boolean deEscalated = false;
        /** Whether the NPC has decided to fight back (re-engaged) against the current attacker. */
        public boolean engagedInCombat = false;
        /** Ticks since the NPC was last hit, used to reset combat state after a lull. */
        public int ticksSinceLastHit = Integer.MAX_VALUE;

        // ---- Relationships / following ----
        /** The player UUID this NPC is following (set by the follow behavior or a friend relationship). */
        public UUID followTarget;

        // ---- Auto bed-seeking ----
        /** The bed position this NPC is walking to in order to sleep; null when not seeking a bed. */
        public net.minecraft.core.BlockPos sleepTarget;

        // ---- Gather queue (queue up blocks, then mine them one at a time with animation) ----
        /** The queue of block positions the NPC is working through when gathering a resource. */
        public java.util.Deque<net.minecraft.core.BlockPos> gatherQueue = new java.util.ArrayDeque<>();
        /** The active timed block-break animation, if any. */
        public MiningJob miningJob;

        // ---- Water safety (auto-swim, mod-side) ----
        /** True while water-safety steering is controlling the NPC's movement. */
        public boolean inWaterRescueActive = false;
        /** Whether the NPC is currently standing in powder snow (notified to the LLM to move). */
        public boolean inPowderSnow = false;
        /** The nearest dry-land block the NPC is swimming toward; recomputed periodically while swimming. */
        public net.minecraft.core.BlockPos swimShoreTarget;
        /** Whether the current explicit move command is allowed to cross water. */
        public boolean walkThroughWater = false;
        /** Stable material glyph assignments for the nearby perception grid. */
        public final Map<net.minecraft.resources.Identifier, Character> gridMaterialSymbols =
            new java.util.LinkedHashMap<>();
        /** Consecutive perception snapshots in which a material has not been in the active palette. */
        public final Map<net.minecraft.resources.Identifier, Integer> gridMaterialMisses =
            new java.util.HashMap<>();
    }

    public static final class MiningJob {
        private final net.minecraft.core.BlockPos target;
        private final net.minecraft.world.level.block.Block block;
        private final CompletableFuture<String> completion;
        private final boolean gathering;
        private final boolean removeFromBlueprint;
        private final String displayName;
        private final int pickupRadius;
        private final int skillXp;
        private final int durationTicks;
        private int elapsedTicks;
        private int lastStage = -1;

        private MiningJob(final net.minecraft.core.BlockPos target,
                          final net.minecraft.world.level.block.Block block,
                          final CompletableFuture<String> completion,
                          final boolean gathering, final boolean removeFromBlueprint,
                          final String displayName,
                          final int pickupRadius, final int skillXp, final int durationTicks) {
            this.target = target.immutable();
            this.block = block;
            this.completion = completion;
            this.gathering = gathering;
            this.removeFromBlueprint = removeFromBlueprint;
            this.displayName = displayName;
            this.pickupRadius = pickupRadius;
            this.skillXp = skillXp;
            this.durationTicks = durationTicks;
        }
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

    /**
     * Multiplier applied to the turn interval when the NPC is in water. Water movement is much slower
     * than land, so rapid turns just make the NPC oscillate back-and-forth without covering ground.
     * Multiplying the interval (waiting longer between turns) lets slow water movement actually make
     * progress toward a destination instead of thrashing. ~5x means water turns happen ~5x slower.
     */
    public static final double WATER_TURN_PACING_MULTIPLIER = 5.0;

    private static final Map<UUID, NpcState> STATES = new ConcurrentHashMap<>();

    /**
     * How many AI Players are currently running an LLM turn. Used to enforce the parallel_llm limit:
     * when this reaches the configured maximum, no new turns start until one finishes.
     */
    private static final Map<MinecraftServer, java.util.concurrent.atomic.AtomicInteger> ACTIVE_LLM_TURNS =
        new ConcurrentHashMap<>();

    /**
     * Rotating pointer used to hand out autonomous turns fairly. Instead of always giving a turn to
     * the first eligible NPC in world order (which starves the later ones — the same few NPCs kept
     * running while others never got a turn), we collect all eligible NPCs and pick starting from
     * this rotating index, so every NPC gets its turn in rotation.
     */
    private static final java.util.concurrent.atomic.AtomicInteger TURN_ROTATION = new java.util.concurrent.atomic.AtomicInteger(0);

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

    /**
     * The registered entity type for the NpcMob "brain" entity. Registered via DeferredRegister so
     * it happens at the RegisterEvent (when the entity_type registry is still writable) instead of
     * during mod construction, when the built-in registries are already frozen.
     */
    private static final net.minecraftforge.registries.DeferredRegister<EntityType<?>> ENTITY_TYPES =
        net.minecraftforge.registries.DeferredRegister.create(
            net.minecraft.core.registries.Registries.ENTITY_TYPE, AIPlayerMod.MODID);

    private static final net.minecraftforge.registries.RegistryObject<EntityType<NpcMob>> NPC_MOB_TYPE =
        ENTITY_TYPES.register("npc_mob", () -> EntityType.Builder.<NpcMob>of(NpcMob::new, MobCategory.MISC)
            .sized(0.6F, 1.8F)
            .build(ENTITY_TYPES.key("npc_mob")));

    public static EntityType<NpcMob> npcMobType() {
        return NPC_MOB_TYPE.get();
    }

    /** Returns the NpcMob entity type if it has been registered, otherwise null. */
    public static EntityType<NpcMob> npcMobTypeOrNull() {
        try {
            return NPC_MOB_TYPE.get();
        } catch (final IllegalStateException e) {
            return null;
        }
    }

    public static void register(final FMLJavaModLoadingContext context) {
        // Defer entity-type registration to the mod event bus (RegisterEvent), when the registry is writable.
        ENTITY_TYPES.register(context.getModBusGroup());

        TickEvent.ServerTickEvent.Pre.BUS.addListener(NpcManager::onServerTick);
        // Provide the NpcMob attribute supplier so the LivingEntity constructor can read max health.
        net.minecraftforge.event.entity.EntityAttributeCreationEvent.BUS.addListener(
            event -> event.put(NPC_MOB_TYPE.get(), NpcMob.createAttributes().build()));
        net.minecraftforge.event.entity.living.LivingDeathEvent.BUS.addListener(NpcManager::onLivingDeath);
        net.minecraftforge.event.entity.living.LivingHurtEvent.BUS.addListener(NpcManager::onLivingHurt);
        net.minecraftforge.event.ServerChatEvent.BUS.addListener(NpcManager::onServerChat);
        net.minecraftforge.event.level.BlockEvent.BreakEvent.BUS.addListener(NpcManager::onBlockBreak);
        net.minecraftforge.event.level.BlockEvent.EntityPlaceEvent.BUS.addListener(NpcManager::onBlockPlace);
        net.minecraftforge.event.server.ServerStartedEvent.BUS.addListener(NpcManager::onServerStarted);
        net.minecraftforge.event.server.ServerStoppingEvent.BUS.addListener(NpcManager::onServerStopping);
        NpcCommand.register(context);
    }

    private static void onServerStopping(final net.minecraftforge.event.server.ServerStoppingEvent event) {
        final MinecraftServer server = event.getServer();
        for (final NpcState state : STATES.values()) {
            if (state.miningJob != null) {
                state.miningJob.completion.complete("Mining canceled because the server is stopping.");
            }
        }
        STATES.clear();
        RECENT_CHAT.clear();
        RECENT_OBSERVATIONS.clear();
        NpcSpatialMemory.clear();
        ACTIVE_LLM_TURNS.remove(server);
        rescanTickCounter = 0;
        configSynced = false;
        if (lastServer == server) {
            lastServer = null;
        }
    }

    /**
     * Spawns the configured default AI Players when a world starts. Only runs when
     * {@code defaultSpawns.spawnCount} is greater than 0 and the world doesn't already contain any
     * AI Players (so rejoining an existing world doesn't duplicate them). This lets players get a
     * starting crew without typing spawn commands.
     */
    private static void onServerStarted(final net.minecraftforge.event.server.ServerStartedEvent event) {
        final MinecraftServer server = event.getServer();
        final int count = AIPlayerConfig.DEFAULT_SPAWN_COUNT.get();
        if (count <= 0) {
            return;
        }

        final Path npcDirectory = server.getWorldPath(NPC_DIR);
        final Path spawnMarker = npcDirectory.resolve(DEFAULT_SPAWN_MARKER);
        if (Files.exists(spawnMarker)) {
            return;
        }

        final ServerLevel overworld = server.overworld();
        if (overworld == null) {
            return;
        }

        // ServerStarted can fire before existing entity chunks have loaded. Check both loaded
        // entities and the per-NPC data files created when an NPC is spawned.
        for (final ServerLevel level : server.getAllLevels()) {
            for (final Entity entity : level.getAllEntities()) {
                if (entity instanceof Mannequin mannequin && NpcData.isNpcEntity(mannequin)) {
                    markDefaultSpawnsHandled(spawnMarker);
                    return;
                }
            }
        }
        if (hasPersistedNpcData(npcDirectory)) {
            markDefaultSpawnsHandled(spawnMarker);
            return;
        }

        final net.minecraft.core.BlockPos spawn = overworld.getRespawnData().globalPos().pos();
        final int safeY = overworld.getHeight(
            net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, spawn.getX(), spawn.getZ());
        final Vec3 base = new Vec3(spawn.getX() + 0.5, safeY, spawn.getZ() + 0.5);

        final java.util.Random random = new java.util.Random();
        int spawned = 0;
        // Pre-computed distinct offsets (a spiral/grid) so no two NPCs land on the same tile. Using
        // fixed integer offsets guarantees separation even after block-position rounding, which the
        // old angle/radius formula could violate (two NPCs spawning on top of each other and fighting).
        final int[][] offsets = {
            {0, 0}, {3, 0}, {-3, 0}, {0, 3}, {0, -3}, {3, 3}, {-3, -3}, {3, -3}
        };
        for (int i = 0; i < count && i < 8; i++) {
            // Place each NPC at a distinct offset from the spawn, on solid ground at that exact spot.
            final int ox = offsets[i][0];
            final int oz = offsets[i][1];
            final int x = spawn.getX() + ox;
            final int z = spawn.getZ() + oz;
            final int y = overworld.getHeight(
                net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
            final Vec3 position = new Vec3(x + 0.5, y, z + 0.5);

            String name = AIPlayerConfig.spawnName(i);
            ResolvableProfile profile = ResolvableProfile.createUnresolved(name);
            if (AIPlayerConfig.spawnRandomName(i)) {
                // Random name: try a real attested username via the Mojang API (online); fall back
                // to the local word pool when offline or when the lookup fails.
                final String realName = randomRealUsername(random);
                if (realName != null) {
                    name = realName;
                    final java.util.Optional<com.mojang.authlib.GameProfile> lookedUp =
                        server.services().profileResolver().fetchByName(realName);
                    if (lookedUp.isPresent()) {
                        profile = ResolvableProfile.createResolved(lookedUp.get());
                    } else {
                        profile = ResolvableProfile.createUnresolved(realName);
                    }
                } else {
                    name = randomName(random);
                }
            }

            // Face toward the world spawn point so the crew is oriented together.
            final float yaw = (float) (Math.toDegrees(Math.atan2(-(spawn.getX() - position.x), -(spawn.getZ() - position.z))));
            final Mannequin npc = spawnNpc(overworld, name, profile, position, yaw);
            if (npc == null) {
                continue;
            }
            NpcData.setPersonality(npc, NpcPersonality.TRUE_NEUTRAL);
            NpcData.setGrow(npc, AIPlayerConfig.spawnGrow(i));
            NpcFileStorage.save(server, npc);
            spawned++;
        }

        if (spawned > 0) {
            markDefaultSpawnsHandled(spawnMarker);
            server.getPlayerList().broadcastSystemMessage(
                net.minecraft.network.chat.Component.literal(
                    "[AI Player] Spawned " + spawned + " default AI Player(s) in this world."), false);
            LOGGER.info("[AI Player] Spawned {} default AI Player(s) at world start.", spawned);
            // Kick off the group huddle: the crew plans together and divides labor before they all
            // start acting, so they don't everyone do the same thing. Runs off the main thread.
            // Can be disabled in the config.
            if (AIPlayerConfig.GROUP_HUDDLE.get()) {
                final java.util.List<Mannequin> crew = new java.util.ArrayList<>();
                for (final Entity entity : overworld.getAllEntities()) {
                    if (entity instanceof Mannequin m && STATES.containsKey(m.getUUID())) {
                        crew.add(m);
                    }
                }

                scheduleGroupHuddle(server, crew);
            }
        }
    }

    private static boolean hasPersistedNpcData(final Path npcDirectory) {
        if (!Files.isDirectory(npcDirectory)) {
            return false;
        }
        try (java.util.stream.Stream<Path> children = Files.list(npcDirectory)) {
            return children.anyMatch(child -> Files.isDirectory(child)
                && Files.isRegularFile(child.resolve("data.json")));
        } catch (final IOException e) {
            LOGGER.error("Failed to check saved AI Player data before default spawning in {}", npcDirectory, e);
            return true;
        }
    }

    private static void markDefaultSpawnsHandled(final Path marker) {
        try {
            Files.createDirectories(marker.getParent());
            Files.writeString(marker, "handled\n", StandardCharsets.UTF_8);
        } catch (final IOException e) {
            LOGGER.error("Failed to save default-spawn marker at {}", marker, e);
        }
    }

    /**
     * Runs the group huddle off the main thread: a coordinator LLM call looks at the whole crew (their
     * names and personalities) and assigns each one a role (builder, farmer, gatherer, fisher, etc.)
     * so they divide labor instead of everyone doing the same thing. Each NPC's role is stored and
     * its autonomous turns lean toward it (a soft suggestion, not a hard lock).
     */
    private static void scheduleGroupHuddle(final MinecraftServer server, final java.util.List<Mannequin> crew) {
        if (crew.isEmpty()) {
            return;
        }
        final NpcConfig config = NpcConfig.load(server);
        if (!config.isConfigured()) {
            return; // No LLM configured; skip the huddle.
        }
        net.minecraft.util.Util.backgroundExecutor().execute(() -> {
            try {
                runGroupHuddle(server, config, crew);
            } catch (final Exception e) {
                LOGGER.error("[AI Player] Group huddle failed", e);
            }
        });
    }

    /** The actual huddle: ask the LLM to assign each crew member a role, then store it. */
    private static void runGroupHuddle(final MinecraftServer server, final NpcConfig config,
                                       final java.util.List<Mannequin> crew) {
        // Build a description of the crew for the coordinator prompt.
        final StringBuilder crewDesc = new StringBuilder();
        for (final Mannequin m : crew) {
            final String name = m.getCustomName() != null ? m.getCustomName().getString() : "NPC";
            final String personality = NpcPersonality.describe(NpcData.getPersonality(m));
            crewDesc.append("- ").append(name).append(": ").append(personality).append("\n");
        }

        final com.google.gson.JsonObject systemMsg = new com.google.gson.JsonObject();
        systemMsg.addProperty("role", "system");
        systemMsg.addProperty("content",
            "You are coordinating a group of Minecraft AI Players who just spawned together. Assign each "
            + "of them a distinct role so they divide labor instead of all doing the same thing. Choose "
            + "from roles like: builder, farmer, gatherer (wood/stone), fisher, miner, scout/explorer, "
            + "defender, crafter. Match roles loosely to their personality. Respond with ONLY lines in "
            + "the exact format 'NAME: role' (one per crew member, using their exact name), nothing else.");

        final com.google.gson.JsonObject userMsg = new com.google.gson.JsonObject();
        userMsg.addProperty("role", "user");
        userMsg.addProperty("content", "Here is the crew:\n" + crewDesc);

        final java.util.List<com.google.gson.JsonObject> messages = new java.util.ArrayList<>();
        messages.add(systemMsg);
        messages.add(userMsg);

        final com.example.aiplayer.llm.LlmClient llm = new com.example.aiplayer.llm.LlmClient();
        final com.example.aiplayer.llm.LlmClient.Completion completion;
        try {
            completion = llm.chatCompletion(
                config.getBaseUrl(), config.getApiKey(), config.getModel(), messages, null,
                config.getMaxTokens(), config.getRequestTimeoutSeconds());
        } catch (final Exception e) {
            LOGGER.error("[AI Player] Group huddle LLM call failed", e);
            return;
        }

        if (completion == null || completion.text() == null) {
            return;
        }

        // Parse the "NAME: role" lines and store each NPC's role.
        for (final String line : completion.text().split("\n")) {
            final String trimmed = line.trim();
            final int colon = trimmed.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            final String name = trimmed.substring(0, colon).trim();
            final String role = trimmed.substring(colon + 1).trim();
            if (name.isEmpty() || role.isEmpty()) {
                continue;
            }
            for (final Mannequin m : crew) {
                final String npcName = m.getCustomName() != null ? m.getCustomName().getString() : "";
                if (npcName.equalsIgnoreCase(name)) {
                    NpcData.setRole(m, role);
                    if (server != null) {
                        NpcFileStorage.save(server, m);
                    }
                    LOGGER.info("[AI Player] Huddle assigned role '{}' to {}.", role, name);
                    break;
                }
            }
        }

        server.getPlayerList().broadcastSystemMessage(
            net.minecraft.network.chat.Component.literal(
                "[AI Player] The crew has planned together and divided roles. They'll now specialize."), false);
    }

    /**
     * A pool of generic, username-style names for the "random name" feature. These are NOT tied to
     * any real person (no impersonation) — they're invented single-word names that look like real
     * Minecraft usernames. When online, the mod still tries to resolve the name through Mojang's
     * profile API; if it doesn't resolve (most won't, since these are invented), the NPC falls back
     * to a name-based skin. You can also type your own names in the config to use real skins.
     */
    private static final String[] USERNAME_POOL = {
        "Aurix", "Bramble", "Cindral", "Duskrow", "Emberly", "Frostwind", "Galeforce", "Hollowmere",
        "Ivorn", "Jadebrook", "Kestrel", "Larkspur", "Mistral", "Nimbus", "Onyxia", "Peregrine",
        "Quillfeather", "Runekeeper", "Skyehollow", "Thistledown", "Umbral", "Vexmoon", "Wispwood",
        "Xenith", "Yarrow", "Zephyrine", "Ashen", "Boulderby", "Cragmore", "Dewfall", "Eldergrove",
        "Fernwhisker", "Glimmer", "Hearthstone", "Ironvale", "Jasper", "Kilnrock", "Lumenfield",
        "Mossbank", "Nightbloom", "Oakenheart", "Pinecrest", "Quartzvale", "Ravenhollow", "Slatewick"
    };

    /**
     * Draws a random username-style name from {@link #USERNAME_POOL}. Returns null only if the pool
     * is empty (never, in practice) so the caller can fall back. The caller attempts a Mojang API
     * lookup so an online NPC can still get a real skin if the name happens to resolve.
     */
    private static String randomRealUsername(final java.util.Random random) {
        if (USERNAME_POOL.length == 0) {
            return null;
        }
        return USERNAME_POOL[random.nextInt(USERNAME_POOL.length)];
    }

    /**
     * Generates a random name that looks like a real Minecraft username: a single word (no spaces),
     * only letters/digits/underscore, and at most 16 characters (Minecraft's username limit). Built
     * from a fantasy-style word pool, optionally with a numeric suffix so names don't collide.
     */
    private static String randomName(final java.util.Random random) {
        final String[] words = {"Aria", "Bram", "Cora", "Dorn", "Elara", "Finn", "Gwen", "Hale",
            "Iris", "Joren", "Kira", "Leif", "Mira", "Nyx", "Orin", "Petra", "Quinn", "Rhea",
            "Soren", "Tara", "Ulric", "Vera", "Wren", "Yara", "Zane", "Stone", "Vale", "Brook",
            "Hollow", "Ridge", "Thorn", "Bloom", "Crag", "Grove", "Ash", "Reed", "Dell", "Fell"};
        final String name = words[random.nextInt(words.length)];
        // Occasionally append a number (like real usernames do) to reduce duplicate names.
        if (random.nextInt(3) == 0) {
            final String numbered = name + random.nextInt(100);
            return numbered.length() > 16 ? numbered.substring(0, 16) : numbered;
        }
        return name.length() > 16 ? name.substring(0, 16) : name;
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

    /**
     * Delivers a message spoken by one NPC to the recent-chat windows of all OTHER nearby NPCs, so
     * they can hear and respond to each other (not just to real players). The speaker is excluded so
     * an NPC doesn't "hear itself talk". Range matches the player-chat hearing range (32 blocks).
     */
    public static void hearNpcSpeech(final Mannequin speaker, final String message) {
        if (message == null || message.isEmpty() || speaker.level().getServer() == null) {
            return;
        }
        final String speakerName = speaker.getCustomName() != null
            ? speaker.getCustomName().getString() : "NPC";
        final String entry = speakerName + ": " + message;

        for (final UUID uuid : STATES.keySet()) {
            if (uuid.equals(speaker.getUUID())) {
                continue; // Don't let an NPC hear itself.
            }
            for (final ServerLevel level : speaker.level().getServer().getAllLevels()) {
                final Entity entity = level.getEntity(uuid);
                if (entity instanceof Mannequin && entity.distanceTo(speaker) < 32) {
                    final java.util.List<String> chat =
                        RECENT_CHAT.computeIfAbsent(uuid, k -> new java.util.concurrent.CopyOnWriteArrayList<>());
                    chat.add(entry);
                    while (chat.size() > RECENT_CHAT_LIMIT) {
                        chat.remove(0);
                    }
                    break;
                }
            }
        }
    }

    /** Returns the recent observations an NPC has made of nearby player actions (most recent last). */
    public static java.util.List<String> getRecentObservations(final UUID uuid) {
        return RECENT_OBSERVATIONS.getOrDefault(uuid, java.util.List.of());
    }

    /**
     * Radius (in blocks) around an NPC's home that other NPCs treat as protected territory. An NPC
     * won't mine or place blocks inside another NPC's home radius, so they stop destroying each
     * other's builds.
     */
    private static final int TERRITORY_RADIUS = 8;

    /**
     * Returns the name of the NPC that owns the given world position, or null if the position is
     * unclaimed. A position is owned if it is (a) a block recorded in that NPC's blueprint (the
     * structure it built), or (b) within {@link #TERRITORY_RADIUS} blocks of that NPC's home. The
     * acting NPC (by UUID) is excluded so an NPC can always modify its own territory.
     *
     * <p>This is the "territory" mechanic that stops AI Players from tearing down each other's
     * builds: mine_block and place_block consult this before acting.</p>
     */
    public static String getTerritoryOwner(final Level level, final net.minecraft.core.BlockPos pos,
                                           final UUID actingUuid) {
        if (level.getServer() == null) {
            return null;
        }
        return getTerritoryOwner(level, pos, actingUuid, Region.load(level.getServer()));
    }

    /**
     * Checks territory using a region snapshot supplied by a caller that checks multiple positions.
     * This avoids re-reading the shared region file for every block in a batch operation.
     */
    public static String getTerritoryOwner(final Level level, final net.minecraft.core.BlockPos pos,
                                           final UUID actingUuid, final Region regions) {
        if (level.getServer() == null) {
            return null;
        }

        // (0) Claimed regions: if this position is inside an ENGAGED region (one whose owner or a
        // member is currently present), it's protected — outsiders can't build/mine here. Regions
        // engage on presence and disengage when everyone leaves.
        final String regionOwner = getEngagedRegionOwner(level.getServer(), pos, actingUuid, regions);
        if (regionOwner != null) {
            return regionOwner;
        }

        for (final UUID uuid : STATES.keySet()) {
            if (uuid.equals(actingUuid)) {
                continue; // An NPC's own territory is always fair game.
            }
            final Entity entity = findNpcEntity(level.getServer(), uuid);
            if (!(entity instanceof Mannequin other)) {
                continue;
            }

            // (a) Cheap check first: is this position within the other NPC's home radius? This reads
            // an in-memory tag (no disk I/O), so it's fast and covers the common case.
            final net.minecraft.core.BlockPos home = NpcData.getHome(other);
            if (home != null && home.distManhattan(pos) <= TERRITORY_RADIUS) {
                return npcDisplayName(other);
            }

            // (b) Otherwise, check the blueprint (this loads from disk, so only do it when the cheap
            // home-radius check didn't already claim the position).
            final NpcBlueprint blueprint = NpcBlueprint.load(level.getServer(), uuid);
            if (blueprint != null && !blueprint.isEmpty() && blueprint.getBlock(pos) != null) {
                return npcDisplayName(other);
            }
        }
        return null;
    }

    /**
     * Returns the owner name of a claimed REGION that contains the given position AND is currently
     * "engaged" — meaning its owner or one of its members (an NPC or player) is physically present
     * inside it. If nobody is present, the region is disengaged and returns null (so the area isn't
     * protected when empty). The acting NPC's own region is never treated as blocking itself.
     */
    private static String getEngagedRegionOwner(final MinecraftServer server, final net.minecraft.core.BlockPos pos,
                                                final UUID actingUuid, final Region region) {
        for (final Region.Claim claim : region.claims) {
            if (claim.members.contains(actingUuid)) {
                continue;
            }
            if (!claim.contains(pos)) {
                continue;
            }
            // Is the region engaged? Check if the owner or any member is present inside it.
            if (isRegionEngaged(server, claim, actingUuid)) {
                return claim.owner.isEmpty() ? "a claimed region" : claim.owner;
            }
            // Region exists but is disengaged (nobody home) — not protected right now.
        }
        return null;
    }

    /**
     * Returns true if a region is "engaged": its owner or a member is physically present within the
     * region's bounds. Checks both NPC members (tracked mannequins) and online players by name/UUID.
     */
    private static boolean isRegionEngaged(final MinecraftServer server, final Region.Claim claim, final UUID actingUuid) {
        // Check NPC members.
        for (final UUID member : claim.members) {
            if (member.equals(actingUuid)) {
                continue; // Don't count the acting NPC as "engaging" its own region against itself.
            }
            final Entity entity = findNpcEntity(server, member);
            if (entity instanceof Mannequin npc && claim.contains(npc.blockPosition())) {
                return true;
            }
        }
        // Check online players (by UUID or by name matching the owner).
        for (final net.minecraft.server.level.ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (claim.contains(player.blockPosition())) {
                // A player present in the region engages it (their property/presence).
                return true;
            }
        }
        return false;
    }

    /** Finds a tracked NPC entity by UUID across all levels, or null if not present. */
    private static Entity findNpcEntity(final MinecraftServer server, final UUID uuid) {
        for (final ServerLevel level : server.getAllLevels()) {
            final Entity entity = level.getEntity(uuid);
            if (entity instanceof Mannequin) {
                return entity;
            }
        }
        return null;
    }

    /** Returns an NPC's display name (its custom name), or "NPC" if unnamed. */
    private static String npcDisplayName(final Mannequin npc) {
        return npc.getCustomName() != null ? npc.getCustomName().getString() : "NPC";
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
     * Spawns a player-skinned NPC using the dual-entity architecture:
     * - NpcMob (the "brain"): invisible entity that does all pathfinding, movement, and AI
     * - Mannequin (the "face"): visible entity that renders as a player and follows the brain
     * 
     * Returns the spawned mannequin (the "face"), or {@code null} if the entity could not be
     * added to the world (e.g. duplicate UUID or already-removed entity).
     */
    public static Mannequin spawnNpc(final Level level, final String name, final ResolvableProfile profile, final Vec3 position, final float yaw) {
        // Create the NpcMob "brain" entity (invisible, does all the navigation work)
        final NpcMob brain = NPC_MOB_TYPE.get().create(level, net.minecraft.world.entity.EntitySpawnReason.COMMAND);
        if (brain == null) {
            return null;
        }
        brain.absSnapTo(position.x, position.y, position.z, yaw, 0.0F);
        
        // Create the Mannequin "face" entity (visible, renders as a player)
        final Mannequin mannequin = new Mannequin(EntityTypes.MANNEQUIN, level);
        mannequin.setComponent(DataComponents.PROFILE, profile);
        mannequin.setCustomName(net.minecraft.network.chat.Component.literal(name));
        mannequin.setCustomNameVisible(true);
        mannequin.absSnapTo(position.x, position.y, position.z, yaw, 0.0F);

        // Link the brain to the face
        brain.setLinkedMannequinUuid(mannequin.getUUID());

        // Clean up any orphaned state for this UUID before registering (defensive).
        STATES.remove(mannequin.getUUID());
        NpcSpatialMemory.clear(mannequin.getUUID());

        // Add both entities to the world
        final boolean brainAdded = level.addFreshEntity(brain);
        final boolean mannequinAdded = level.addFreshEntity(mannequin);
        if (!brainAdded || !mannequinAdded) {
            // Rollback: remove whichever entity was added
            if (brainAdded) {
                brain.discard();
            }
            if (mannequinAdded) {
                mannequin.discard();
            }
            return null;
        }

        final NpcState state = new NpcState();
        state.anchor = position;
        // Autonomy is on by default so a freshly spawned NPC starts acting immediately.
        state.autonomous = true;
        NpcData.setAutonomous(mannequin, true);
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
     * Gives a newly-spawned NPC a basic starter kit so it isn't at ground zero: wooden tools, a
     * fishing rod, and a few apples. Items are added to the NPC's persisted inventory.
     */
    private static void giveStarterKit(final Mannequin mannequin) {
        final net.minecraft.world.item.Item[] starterItems = {
            net.minecraft.world.item.Items.WOODEN_SWORD,
            net.minecraft.world.item.Items.WOODEN_PICKAXE,
            net.minecraft.world.item.Items.WOODEN_AXE,
            net.minecraft.world.item.Items.WOODEN_SHOVEL,
            net.minecraft.world.item.Items.WOODEN_HOE,
            net.minecraft.world.item.Items.FISHING_ROD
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

    static CompletableFuture<String> beginMining(final Mannequin mannequin,
                                                  final net.minecraft.core.BlockPos target,
                                                  final boolean gathering, final boolean demolishBlueprintBlock,
                                                  final String displayName,
                                                  final int pickupRadius, final int skillXp) {
        final NpcState state = STATES.get(mannequin.getUUID());
        if (state == null) {
            return CompletableFuture.completedFuture("I can't mine right now (no movement state).");
        }
        if (state.miningJob != null) {
            return CompletableFuture.completedFuture("I'm already mining a block. Wait for that break to finish first.");
        }

        final net.minecraft.world.level.block.state.BlockState blockState =
            mannequin.level().getBlockState(target);
        final float hardness = blockState.getDestroySpeed(mannequin.level(), target);
        if (blockState.isAir() || hardness < 0.0F) {
            return CompletableFuture.completedFuture("That block can't be mined.");
        }

        boolean removeFromBlueprint = false;
        if (mannequin.level().getServer() != null) {
            final NpcBlueprint blueprint = NpcBlueprint.load(mannequin.level().getServer(), mannequin.getUUID());
            if (blueprint.getBlock(target) != null) {
                if (!demolishBlueprintBlock) {
                    return CompletableFuture.completedFuture(
                        "Blocked: that block belongs to your recorded build. Leave it intact or use repair if it is damaged. "
                            + "Only explicitly demolish it when that is your intent.");
                }
                removeFromBlueprint = true;
            }
        }

        final net.minecraft.world.item.ItemStack tool = mannequin.getMainHandItem();
        final float toolSpeed = Math.max(0.1F, tool.getDestroySpeed(blockState));
        final float hardnessMultiplier = tool.isCorrectToolForDrops(blockState) ? 30.0F : 100.0F;
        final int durationTicks = Math.max(8, Math.min(80,
            (int) Math.ceil(hardness * hardnessMultiplier / toolSpeed)));
        final CompletableFuture<String> completion = new CompletableFuture<>();
        state.miningJob = new MiningJob(target, blockState.getBlock(), completion,
            gathering, removeFromBlueprint, displayName, pickupRadius, skillXp, durationTicks);

        mannequin.lookAt(net.minecraft.commands.arguments.EntityAnchorArgument.Anchor.EYES,
            Vec3.atCenterOf(target));
        mannequin.swing(net.minecraft.world.InteractionHand.MAIN_HAND,
            net.minecraft.world.item.component.SwingAnimation.DEFAULT, true);
        if (mannequin.level() instanceof ServerLevel level) {
            level.destroyBlockProgress(mannequin.getId(), target, 0);
            com.example.aiplayer.network.NpcTracePacket.publish(level.getServer(), mannequin.getUUID(),
                mannequin.getName().getString(), "MINING START",
                "Breaking " + blockState.getBlock().getName().getString() + " at " + target.toShortString()
                    + " (" + durationTicks + " ticks).");
        }
        return completion;
    }

    /**
     * Moves one matching item from the NPC's custom inventory into its main hand. If the hand is
     * occupied, that item is returned to the freed inventory slot (or another empty slot) first.
     */
    /**
     * Auto-equip armor: if the NPC is missing armor in a slot but has armor in its inventory, put a
     * piece on. Runs periodically so the NPC wears protection without the LLM having to remember to
     * equip it. Only equips if the slot is empty (doesn't replace worn armor). Armor is identified by
     * registry-id name (helmet/chestplate/leggings/boots), which is version-agnostic.
     */
    public static void autoEquipArmor(final Mannequin mannequin) {
        boolean changed = false;
        for (int i = 0; i < NpcData.INVENTORY_SIZE; i++) {
            final ItemStack stack = NpcData.getItem(mannequin, i);
            if (stack.isEmpty()) {
                continue;
            }
            final String path = net.minecraft.core.registries.BuiltInRegistries.ITEM
                .getKey(stack.getItem()).getPath();
            final net.minecraft.world.entity.EquipmentSlot slot = armorSlotForPath(path);
            if (slot == null || !mannequin.getItemBySlot(slot).isEmpty()) {
                continue; // not armor, or already wearing something in that slot
            }
            // Equip this armor piece into its slot.
            mannequin.setItemSlot(slot, stack.copyWithCount(1));
            final ItemStack remaining = stack.copy();
            remaining.shrink(1);
            NpcData.setItem(mannequin, i, remaining.isEmpty() ? ItemStack.EMPTY : remaining);
            changed = true;
        }
        if (changed && mannequin.level().getServer() != null) {
            NpcFileStorage.save(mannequin.level().getServer(), mannequin);
        }
    }

    /** Maps an item registry path to its armor slot, or null if it isn't armor. */
    private static net.minecraft.world.entity.EquipmentSlot armorSlotForPath(final String path) {
        if (path.endsWith("_helmet") || path.endsWith("_head")) {
            return net.minecraft.world.entity.EquipmentSlot.HEAD;
        }
        if (path.endsWith("_chestplate") || path.endsWith("_elytra")) {
            return net.minecraft.world.entity.EquipmentSlot.CHEST;
        }
        if (path.endsWith("_leggings")) {
            return net.minecraft.world.entity.EquipmentSlot.LEGS;
        }
        if (path.endsWith("_boots")) {
            return net.minecraft.world.entity.EquipmentSlot.FEET;
        }
        return null;
    }

    public static boolean equipActionItem(final Mannequin mannequin,
                                          final java.util.function.Predicate<ItemStack> matches) {
        final ItemStack held = mannequin.getItemBySlot(net.minecraft.world.entity.EquipmentSlot.MAINHAND);
        if (!held.isEmpty() && matches.test(held)) {
            return true;
        }

        int toolSlot = -1;
        for (int slot = 0; slot < NpcData.INVENTORY_SIZE; slot++) {
            if (matches.test(NpcData.getItem(mannequin, slot))) {
                toolSlot = slot;
                break;
            }
        }
        if (toolSlot < 0) {
            return false;
        }

        final ItemStack inventoryStack = NpcData.getItem(mannequin, toolSlot);
        int returnSlot = -1;
        if (!held.isEmpty()) {
            if (inventoryStack.getCount() == 1) {
                returnSlot = toolSlot;
            } else {
                for (int slot = 0; slot < NpcData.INVENTORY_SIZE; slot++) {
                    if (slot != toolSlot && NpcData.getItem(mannequin, slot).isEmpty()) {
                        returnSlot = slot;
                        break;
                    }
                }
                if (returnSlot < 0) {
                    return false;
                }
            }
        }

        final ItemStack equipped = inventoryStack.copyWithCount(1);
        inventoryStack.shrink(1);
        NpcData.setItem(mannequin, toolSlot,
            inventoryStack.isEmpty() ? ItemStack.EMPTY : inventoryStack);
        if (!held.isEmpty()) {
            NpcData.setItem(mannequin, returnSlot, held.copy());
        }
        mannequin.setItemSlot(net.minecraft.world.entity.EquipmentSlot.MAINHAND, equipped);
        if (mannequin.level().getServer() != null) {
            NpcFileStorage.save(mannequin.level().getServer(), mannequin);
        }
        return true;
    }

    public static boolean itemPathEndsWith(final ItemStack stack, final String suffix) {
        return !stack.isEmpty()
            && net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath().endsWith(suffix);
    }

    public static java.util.Set<UUID> trackedUuids() {
        return java.util.Set.copyOf(STATES.keySet());
    }

    public static void removeNpc(final UUID uuid) {
        final NpcState state = STATES.remove(uuid);
        NpcSpatialMemory.clear(uuid);
        NpcReconciler.clearRecentDeltas(uuid);
        if (state != null && state.miningJob != null) {
            state.miningJob.completion.complete("Mining canceled because the AI Player was removed.");
        }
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
        STATES.entrySet().removeIf(entry -> {
            for (final ServerLevel level : server.getAllLevels()) {
                if (level.getEntity(entry.getKey()) != null) {
                    return false;
                }
            }
            if (entry.getValue().miningJob != null) {
                entry.getValue().miningJob.completion.complete("Mining canceled because the AI Player is no longer present.");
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

                // Ensure this NPC has a brain. A restored-state NPC may still be missing its brain
                // (e.g. the brain entity was lost when its chunk unloaded), which would leave it a
                // "face without a body" — no pathfinding, moves fail. Repair it here too.
                if (findLinkedBrain(level, mannequin.getUUID()) == null) {
                    repairMissingBrain(level, mannequin);
                }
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
        if (lastServer != event.server()) {
            if (lastServer != null) {
                ACTIVE_LLM_TURNS.remove(lastServer);
            }
            STATES.clear();
            RECENT_CHAT.clear();
            RECENT_OBSERVATIONS.clear();
            configSynced = false;
            rescanTickCounter = RESCAN_INTERVAL - 1;
        }
        lastServer = event.server();
        // On the first server tick, sync the in-game GUI config (Forge config) into the runtime
        // NpcConfig JSON, so whatever the user set in the mod settings screen is what the mod uses.
        if (!configSynced) {
            configSynced = true;
            AIPlayerConfig.syncToRuntime(event.server());
            // Once per server session, detect the LLM server's real context window (the slot's
            // active n_ctx) so the debug display and sleep gate measure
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

                // Safety net: if this NPC has no linked brain (e.g. it respawned before the respawn
                // fix, or a brain was lost/despawned), repair it so pathfinding/movement works again.
                // Checked every 20 ticks (1s) so a lost brain is restored quickly.
                if (state.tick % 20 == 0 && findLinkedBrain(level, mannequin.getUUID()) == null) {
                    repairMissingBrain(level, mannequin);
                }

                // Player-like survival: hunger, regeneration, starvation, and respawn.
                tickSurvival(mannequin, state, level, hardcore);

                state.tick++;
                tickMining(mannequin, state, level);
                tickWalking(mannequin, state, level);
                // Powder snow awareness: detect when the NPC is standing in powder snow (which
                // freezes/damages it) and notify the LLM so it can move to safety.
                tickPowderSnowSafety(mannequin, state, level);
                // DISABLED: Old hand-rolled water safety system.
                // The NpcMob has built-in swimming behavior (Swim goal, buoyancy, air management).
                // Kept here for reference; will be removed once the new system is fully validated.
                //
                // tickWaterSafety(mannequin, state, level);
                // Relationships: follow friends, and defend against enemies/attacks. Always runs —
                // defending yourself works in water too.
                tickRelationships(mannequin, state, level);
                // Auto-equip armor periodically (every ~5s) so the NPC wears protection it has.
                if (state.tick % 100 == 0) {
                    autoEquipArmor(mannequin);
                }
                // DISABLED: Old hand-rolled movement system.
                // Movement is now handled by NpcMob's built-in PathNavigation, MoveControl,
                // and JumpControl. The brain entity syncs position to the Mannequin every tick.
                // Kept here for reference; will be removed once the new system is fully validated.
                //
                // if (!state.inWaterRescueActive && state.miningJob == null) {
                //     if (state.walkTarget != null) {
                //         tickPointToPointWalk(mannequin, state);
                //     } else {
                //         tickBedSeeking(mannequin, state, level);
                //         if (!state.autonomous && state.sleepTarget == null && !mannequin.isSleeping()) {
                //             switch (state.behavior) {
                //                 case JUMP_IN_CIRCLES -> tickJumpInCircles(mannequin, state);
                //                 case WANDER -> tickWander(mannequin, state);
                //                 case FOLLOW -> tickFollow(mannequin, state, level);
                //                 default -> {}
                //             }
                //         }
                //     }
                // }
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
            com.example.aiplayer.network.NpcTracePacket.stopSpectatorsOf(level.getServer(), mannequin.getUUID());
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
     * Ticks a synchronous walk: completes the walk's future when the NPC has arrived (path done),
     * gotten stuck (no progress for a while), or hit the timeout. This lets the move tool block the
     * agent thread until the walk actually finishes, so "move then mine" means "walk there, THEN mine"
     * instead of firing the next action mid-walk.
     */
    private static void tickWalking(final Mannequin mannequin, final NpcState state, final ServerLevel level) {
        final java.util.concurrent.CompletableFuture<String> completion = state.walkCompletion;
        if (completion == null) {
            return;
        }
        final NpcMob brain = findLinkedBrain(level, mannequin.getUUID());
        state.walkSyncTicks++;

        // Timeout: don't let a stuck path hang the turn forever. In water, movement is much slower,
        // so allow a longer timeout (scaled by the water multiplier) — otherwise a long water crossing
        // times out partway and the NPC re-decides, causing back-and-forth oscillation.
        final int timeout = mannequin.isInWater()
            ? (int) (NpcState.WALK_SYNC_TIMEOUT_TICKS * WATER_TURN_PACING_MULTIPLIER)
            : NpcState.WALK_SYNC_TIMEOUT_TICKS;
        if (state.walkSyncTicks >= timeout) {
            finishSyncWalk(state, "Walk timed out after " + state.walkSyncTicks
                + " ticks; the NPC may be blocked. Check perceive and choose a reachable waypoint.");
            return;
        }

        // Arrived: the brain's path is done (or there's no active path and it's near the target).
        if (brain != null) {
            final boolean pathDone = brain.getNavigation().getPath() == null || brain.getNavigation().isDone();
            if (pathDone) {
                finishSyncWalk(state, "Arrived at the destination.");
                return;
            }
        } else {
            // No brain: can't track the path; finish so we don't hang.
            finishSyncWalk(state, "Walk ended (no brain to track the path).");
            return;
        }
    }

    /** Completes and clears the synchronous walk future. */
    private static void finishSyncWalk(final NpcState state, final String result) {
        final java.util.concurrent.CompletableFuture<String> completion = state.walkCompletion;
        state.walkCompletion = null;
        state.walkSyncTicks = 0;
        if (completion != null) {
            completion.complete(result);
        }
    }

    /**
     * Starts a synchronous walk: begins the brain's path to the destination and registers a future
     * that the tick loop completes on arrival/timeout. Returns the future (the caller blocks the agent
     * thread on it). Must run on the server thread.
     */
    public static java.util.concurrent.CompletableFuture<String> startSyncWalk(
            final ServerLevel level, final Mannequin mannequin, final NpcMob brain,
            final net.minecraft.core.BlockPos dest) {
        final NpcState state = STATES.get(mannequin.getUUID());
        if (state == null) {
            return java.util.concurrent.CompletableFuture.completedFuture(
                "Error: movement state is unavailable; no walk was started.");
        }
        // Clear any in-progress walk.
        finishSyncWalk(state, "Superseded by a new walk.");
        brain.getNavigation().stop();
        final boolean pathStarted = brain.getNavigation().moveTo(
            dest.getX() + 0.5, dest.getY() + 0.5, dest.getZ() + 0.5, 1.0);
        if (!pathStarted) {
            return java.util.concurrent.CompletableFuture.completedFuture(
                "Could not start a path to (" + dest.getX() + ", " + dest.getY() + ", " + dest.getZ()
                + "). The target may be unreachable.");
        }
        state.walkCompletion = new java.util.concurrent.CompletableFuture<>();
        state.walkSyncTicks = 0;
        return state.walkCompletion;
    }

    private static void tickMining(final Mannequin mannequin, final NpcState state, final ServerLevel level) {
        final MiningJob job = state.miningJob;
        if (job == null) {
            return;
        }
        if (!mannequin.isAlive() || level.getBlockState(job.target).getBlock() != job.block
                || mannequin.getEyePosition().distanceTo(Vec3.atCenterOf(job.target)) > 6.0D) {
            finishMining(mannequin, state, level, job, "Mining canceled: the target block is no longer available.");
            return;
        }

        mannequin.lookAt(net.minecraft.commands.arguments.EntityAnchorArgument.Anchor.EYES,
            Vec3.atCenterOf(job.target));
        // Orient the BRAIN toward the mining target too. The brain's rotation is what gets synced to
        // the face every tick (syncToMannequin sets the face's YRot/YHeadRot from the brain), so if we
        // only lookAt on the face, the sync immediately snaps it back to the brain's movement direction
        // and the NPC never appears to look at the block it's mining. Orienting the brain makes the
        // facing stick.
        final NpcMob brain = findLinkedBrain(level, mannequin.getUUID());
        if (brain != null) {
            final Vec3 eye = brain.getEyePosition();
            final Vec3 targetCenter = Vec3.atCenterOf(job.target);
            final double dx = targetCenter.x - eye.x;
            final double dz = targetCenter.z - eye.z;
            final double dy = targetCenter.y - eye.y;
            final double horizontal = Math.sqrt(dx * dx + dz * dz);
            brain.setYRot((float) Math.toDegrees(Math.atan2(-dx, dz)));
            brain.setYHeadRot(brain.getYRot());
            brain.setXRot((float) Math.toDegrees(-Math.atan2(dy, horizontal)));
            // Diagnostic: confirm the brain is being oriented toward the mining target, and show the
            // face's rotation (set by syncToMannequin) so we can see if the facing propagates.
            if (job.elapsedTicks % 10 == 0) {
                LOGGER.info("[AI mine-face] target={} brainYaw={} brainXRot={} faceYaw={} faceHeadYaw={}",
                    job.target.toShortString(), String.format("%.1f", brain.getYRot()),
                    String.format("%.1f", brain.getXRot()), String.format("%.1f", mannequin.getYRot()),
                    String.format("%.1f", mannequin.getYHeadRot()));
            }
        }
        job.elapsedTicks++;
        if (job.elapsedTicks % 6 == 0) {
            mannequin.swing(net.minecraft.world.InteractionHand.MAIN_HAND,
                net.minecraft.world.item.component.SwingAnimation.DEFAULT, true);
        }
        final int stage = Math.min(9, job.elapsedTicks * 10 / job.durationTicks);
        if (stage != job.lastStage) {
            level.destroyBlockProgress(mannequin.getId(), job.target, stage);
            job.lastStage = stage;
        }
        if (job.elapsedTicks < job.durationTicks) {
            return;
        }

        level.destroyBlockProgress(mannequin.getId(), job.target, -1);
        if (!level.destroyBlock(job.target, true, mannequin, 0)) {
            finishMining(mannequin, state, level, job,
                "Failed to mine the " + job.block.getName().getString() + ".");
            return;
        }

        // Make unsupported blocks above collapse/fall the way they would for a player break:
        // snow layers collapse, sand/gravel fall. destroyBlock alone doesn't always trigger the
        // neighbor update that makes them fall, so we explicitly notify + schedule an update, and
        // as a guaranteed fallback, directly break any collapsible block that can no longer survive.
        collapseUnsupportedAbove(level, job.target);

        // Keep the remembered lattice in sync so the grid does not show stale surface info.
        if (level.getServer() != null) {
            NpcSpatialMemory.recordBlockChange(level.getServer(), mannequin, job.target);
        }

        if (job.removeFromBlueprint && level.getServer() != null) {
            final NpcBlueprint blueprint = NpcBlueprint.load(level.getServer(), mannequin.getUUID());
            blueprint.removeBlock(job.target);
            NpcBlueprint.save(level.getServer(), mannequin.getUUID(), blueprint);
        }

        NpcData.addExhaustion(mannequin, 0.005F);
        final int collected = collectMiningDrops(mannequin, level, job.pickupRadius);
        NpcData.addSkillXp(mannequin, NpcData.SKILL_MINING, job.skillXp);
        if (level.getServer() != null) {
            NpcFileStorage.save(level.getServer(), mannequin);
        }

        final String result;
        if (job.gathering) {
            state.gatherQueue.removeFirstOccurrence(job.target);
            final int remaining = state.gatherQueue.size();
            result = "Mined the " + job.block.getName().getString() + " and collected " + collected
                + " item stack(s)." + (remaining > 0
                    ? " (" + remaining + " more " + job.displayName + " block(s) queued; call gather again to keep mining.)"
                    : " (queue complete.)");
        } else {
            result = "Mined the " + job.block.getName().getString() + " and collected "
                + collected + " item stack(s).";
        }
        finishMining(mannequin, state, level, job, result);
    }

    private static int collectMiningDrops(final Mannequin mannequin, final ServerLevel level,
                                          final int pickupRadius) {
        final net.minecraft.world.phys.AABB area =
            mannequin.getBoundingBox().inflate(pickupRadius, pickupRadius, pickupRadius);
        int collected = 0;
        for (final ItemEntity itemEntity :
                level.getEntitiesOfClass(ItemEntity.class, area, entity -> !entity.isRemoved())) {
            final ItemStack stack = itemEntity.getItem();
            if (stack.isEmpty()) {
                continue;
            }
            final int leftover = NpcData.addItem(mannequin, stack);
            if (leftover <= 0) {
                itemEntity.discard();
                collected++;
            } else if (leftover < stack.getCount()) {
                itemEntity.setItem(stack.copyWithCount(leftover));
                collected++;
            }
        }
        return collected;
    }

    /**
     * Makes blocks above a just-broken position collapse/fall the way they would for a player break:
     * snow layers collapse, sand/gravel fall. First notifies + schedules an update (the vanilla-style
     * path), then as a guaranteed fallback, directly breaks any collapsible block that can no longer
     * survive (so snow/sand never hover). Handles a small stack of blocks (a column can collapse).
     */
    private static void collapseUnsupportedAbove(final net.minecraft.server.level.ServerLevel level,
                                                 final net.minecraft.core.BlockPos broken) {
        net.minecraft.core.BlockPos pos = broken.above();
        // Walk up a few blocks (a column of snow/sand can all lose support and collapse).
        for (int i = 0; i < 4 && !level.getBlockState(pos).isAir(); i++) {
            final net.minecraft.world.level.block.state.BlockState state = level.getBlockState(pos);
            final net.minecraft.world.level.block.Block block = state.getBlock();
            // Notify + schedule the vanilla-style update first.
            level.updateNeighborsAt(pos, block);
            level.getBlockTicks().schedule(new net.minecraft.world.ticks.ScheduledTick<>(
                block, pos, level.getGameTime(), 0L));
            // Guaranteed fallback: if this block can no longer survive (lost its support), break it
            // directly so it drops instead of hovering. Snow layers, sand, gravel, etc.
            if (!state.canSurvive(level, pos)) {
                level.destroyBlock(pos, true, null, 0);
            }
            pos = pos.above();
        }
    }

    private static void finishMining(final Mannequin mannequin, final NpcState state,
                                     final ServerLevel level, final MiningJob job, final String result) {
        level.destroyBlockProgress(mannequin.getId(), job.target, -1);
        if (job.gathering) {
            state.gatherQueue.removeFirstOccurrence(job.target);
        }
        if (state.miningJob == job) {
            state.miningJob = null;
        }
        com.example.aiplayer.network.NpcTracePacket.publish(level.getServer(), mannequin.getUUID(),
            mannequin.getName().getString(), "MINING RESULT", result);
        job.completion.complete(result);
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
     * Respawns a dead NPC at its spawn point (or the world spawn), retaining its UUID and persistent
     * identity so its session, memories, plans, and spatial cache remain associated with it.
     */
    private static void respawnNpc(final Mannequin deadNpc, final NpcState state, final ServerLevel level) {
        final UUID npcUuid = deadNpc.getUUID();
        final net.minecraft.nbt.CompoundTag persistentData = NpcData.getTag(deadNpc);

        // Determine the respawn position: the NPC's saved spawn point, or the world spawn.
        net.minecraft.core.BlockPos spawn = NpcData.getSpawnPoint(deadNpc);
        if (spawn == null) {
            spawn = level.getRespawnData().globalPos().pos();
        }
        final int safeY = level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, spawn.getX(), spawn.getZ());
        final net.minecraft.core.BlockPos respawnPos = new net.minecraft.core.BlockPos(spawn.getX(), safeY, spawn.getZ());

        // Remove the dead entity AND its old brain (the brain is a separate entity linked by UUID;
        // if we don't discard it, a stale brain lingers at the death position and fights the revived
        // face). Then we create a fresh brain for the revived NPC below.
        final NpcMob oldBrain = findLinkedBrain(level, npcUuid);
        if (oldBrain != null) {
            oldBrain.discard();
        }
        deadNpc.discard();
        STATES.remove(deadNpc.getUUID());

        // Spawn a fresh NPC at the respawn point.
        final Mannequin revived = new Mannequin(EntityTypes.MANNEQUIN, level);
        revived.setUUID(npcUuid);
        revived.setComponent(DataComponents.PROFILE, deadNpc.getProfile());
        revived.setCustomName(deadNpc.getCustomName());
        revived.setCustomNameVisible(true);
        revived.absSnapTo(respawnPos.getX() + 0.5, respawnPos.getY(), respawnPos.getZ() + 0.5, deadNpc.getYRot(), 0.0F);
        revived.setHealth(revived.getMaxHealth());

        // Preserve the full NPC profile and needs, not just hunger and inventory. Keeping the
        // UUID also keeps its session, memories, plans, and blueprints associated with the revived entity.
        NpcData.setTag(revived, persistentData);
        NpcData.setSpawnPoint(revived, spawn);

        // Create a FRESH brain for the revived NPC and link it (the old brain was discarded above).
        // Without this, a respawned NPC has no brain: pathfinding can't run, moves fail with
        // "movement state unavailable", and the NPC is effectively a face without a body.
        final NpcMob brain = NPC_MOB_TYPE.get().create(level, net.minecraft.world.entity.EntitySpawnReason.COMMAND);
        if (brain != null) {
            brain.absSnapTo(respawnPos.getX() + 0.5, respawnPos.getY(), respawnPos.getZ() + 0.5,
                deadNpc.getYRot(), 0.0F);
            brain.setLinkedMannequinUuid(revived.getUUID());
            level.addFreshEntity(brain);
        }

        if (level.addFreshEntity(revived)) {
            final NpcState newState = new NpcState();
            newState.behavior = state.behavior;
            newState.radius = state.radius;
            newState.jumping = state.jumping;
            newState.followTarget = state.followTarget;
            // Carry over the autonomy flag so a respawned NPC keeps its enabled/disabled state.
            newState.autonomous = NpcData.getAutonomous(revived);
            STATES.put(revived.getUUID(), newState);
            loadChunksForNpc(level, revived);

            // Mirror the revived NPC's state to its existing UUID folder.
            if (level.getServer() != null) {
                NpcFileStorage.save(level.getServer(), revived);
            }
        }
    }

    /** Public accessor: find the NpcMob brain linked to an NPC (for tools that need to navigate it). */
    public static NpcMob findLinkedBrainPublic(final net.minecraft.server.level.ServerLevel level, final UUID npcUuid) {
        return findLinkedBrain(level, npcUuid);
    }

    /** Finds the NpcMob brain linked to the given NPC UUID, or null if none exists. */
    private static NpcMob findLinkedBrain(final net.minecraft.server.level.ServerLevel level, final UUID npcUuid) {
        for (final net.minecraft.world.entity.Entity entity : level.getAllEntities()) {
            if (entity instanceof NpcMob mob
                    && mob.getLinkedMannequinUuid() != null
                    && mob.getLinkedMannequinUuid().equals(npcUuid)) {
                return mob;
            }
        }
        return null;
    }

    /**
     * Safety net: creates and links a fresh NpcMob brain for an NPC that lost its brain (so it can
     * move/pathfind again). Used when a brainless NPC is detected in the tick loop.
     */
    /**
     * Public entry point for self-healing: ensures an NPC has a linked brain, creating one if it's
     * missing. Used by tools (e.g. move) that need a brain but find it absent, so the NPC can recover
     * on the fly instead of failing. Also ensures the NPC has an NpcState.
     */
    public static void ensureBrainAndState(final net.minecraft.server.level.ServerLevel level,
                                           final Mannequin mannequin) {
        if (findLinkedBrain(level, mannequin.getUUID()) == null) {
            repairMissingBrain(level, mannequin);
        }
        // Ensure state exists too (the move tool's legacy fallback needs it; and autonomy/tick logic
        // expects it). Recreate a fresh state if missing, preserving persisted autonomy.
        if (!STATES.containsKey(mannequin.getUUID())) {
            final NpcState state = new NpcState();
            state.anchor = mannequin.position();
            state.autonomous = NpcData.getAutonomous(mannequin);
            STATES.put(mannequin.getUUID(), state);
            loadChunksForNpc(level, mannequin);
        }
    }

    private static void repairMissingBrain(final net.minecraft.server.level.ServerLevel level,
                                           final Mannequin mannequin) {
        final NpcMob brain = NPC_MOB_TYPE.get().create(level, net.minecraft.world.entity.EntitySpawnReason.COMMAND);
        if (brain == null) {
            return;
        }
        brain.absSnapTo(mannequin.getX(), mannequin.getY(), mannequin.getZ(),
            mannequin.getYRot(), 0.0F);
        brain.setLinkedMannequinUuid(mannequin.getUUID());
        if (level.addFreshEntity(brain)) {
            LOGGER.info("[AI Player] Repaired missing brain for NPC {} at {}",
                mannequin.getUUID(), mannequin.blockPosition().toShortString());
        } else {
            brain.discard();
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
        if (dist > 0.01D && !wouldMoveIntoWater(mannequin, dx, dz)) {
            final double speed = 0.25D;
            mannequin.setDeltaMovement(dx / dist * speed, mannequin.getDeltaMovement().y, dz / dist * speed);
            mannequin.setYRot((float) (Math.toDegrees(Math.atan2(-dx, dz))));
            mannequin.setYBodyRot(mannequin.getYRot());
            mannequin.setXRot(0.0F);
        } else if (dist > 0.01D) {
            mannequin.setDeltaMovement(0.0D, mannequin.getDeltaMovement().y, 0.0D);
        }

        if (state.jumping && mannequin.onGround()) {
            mannequin.jumpFromGround();
        }

        mannequin.move(MoverType.SELF, mannequin.getDeltaMovement());
    }

    private static void tickWander(final Mannequin mannequin, final NpcState state) {
        if (mannequin.onGround() && state.tick % 40 == 0 && mannequin.getRandom().nextInt(3) == 0) {
            final float yaw = mannequin.getRandom().nextFloat() * 360.0F;
            final double dx = -Math.sin(Math.toRadians(yaw)) * 0.2D;
            final double dz = Math.cos(Math.toRadians(yaw)) * 0.2D;
            if (!wouldMoveIntoWater(mannequin, dx, dz)) {
                mannequin.setDeltaMovement(dx, 0.0D, dz);
            }
            mannequin.setYRot(yaw);
            mannequin.setYBodyRot(yaw);
        }
        final Vec3 movement = mannequin.getDeltaMovement();
        if (wouldMoveIntoWater(mannequin, movement.x, movement.z)) {
            mannequin.setDeltaMovement(0.0D, movement.y, 0.0D);
        }
        mannequin.move(MoverType.SELF, mannequin.getDeltaMovement());
        // Walking adds a small amount of exhaustion (vanilla walking on the ground is free, but this
        // keeps wandering NPCs from starving indefinitely; a gentle trickle).
        NpcData.addExhaustion(mannequin, 0.02F);
    }

    /**
     * Progresses an in-progress route in short, collision-checked strides. Horizontal velocity is
     * cleared between strides so the mannequin stops cleanly rather than gliding past the target.
     */
    private static void tickPointToPointWalk(final Mannequin mannequin, final NpcState state) {
        if (state.walkTarget == null) {
            final Vec3 velocity = mannequin.getDeltaMovement();
            mannequin.setDeltaMovement(0.0D, velocity.y, 0.0D);
            return;
        }

        final Vec3 stepTarget = state.walkWaterWaypoints.isEmpty()
            ? state.walkTarget
            : state.walkWaterWaypoints.peekFirst();
        final double dx = stepTarget.x - mannequin.getX();
        final double dz = stepTarget.z - mannequin.getZ();
        final double dist = Math.sqrt(dx * dx + dz * dz);
        if (dist < 0.3) {
            if (!state.walkWaterWaypoints.isEmpty()) {
                state.walkWaterWaypoints.removeFirst();
                mannequin.setPos(stepTarget.x, mannequin.getY(), stepTarget.z);
                mannequin.setDeltaMovement(0.0D, mannequin.getDeltaMovement().y, 0.0D);
                return;
            }
            // Reached the target: stop walking.
            mannequin.setPos(state.walkTarget.x, mannequin.getY(), state.walkTarget.z);
            state.walkTarget = null;
            state.walkStepsRemaining = 0;
            state.walkThroughWater = false;
            mannequin.setDeltaMovement(0.0D, 0.0D, 0.0D);
            recordWalkOutcome(mannequin, "Reached the requested destination.", stepTarget);
            return;
        }

        if (state.walkTickCounter > 0) {
            state.walkTickCounter--;
            return;
        }

        if (!state.walkThroughWater && wouldMoveIntoWater(mannequin, dx, dz)) {
            final java.util.List<Vec3> route = findDryRoute(mannequin, state.walkTarget);
            if (route == null) {
                recordWalkOutcome(mannequin, "Stopped because no dry route was available.", state.walkTarget);
                state.walkTarget = null;
                state.walkWaterWaypoints.clear();
                state.walkStepsRemaining = 0;
                state.walkThroughWater = false;
                mannequin.setDeltaMovement(0.0D, mannequin.getDeltaMovement().y, 0.0D);
                return;
            }
            state.walkWaterWaypoints.clear();
            state.walkWaterWaypoints.addAll(route);
            state.walkStepsRemaining = Math.max(state.walkStepsRemaining, route.size() * 4 + 20);
            mannequin.setDeltaMovement(0.0D, mannequin.getDeltaMovement().y, 0.0D);
            return;
        }

        final double directionX = dx / dist;
        final double directionZ = dz / dist;
        if (canAutoJumpObstacle(mannequin, directionX, directionZ)) {
            mannequin.jumpFromGround();
        }

        final double stepDistance = Math.min(0.25D, dist);
        final double verticalVelocity = mannequin.getDeltaMovement().y;
        mannequin.setDeltaMovement(0.0D, verticalVelocity, 0.0D);
        mannequin.move(MoverType.SELF,
            new Vec3(directionX * stepDistance, 0.0D, directionZ * stepDistance));
        mannequin.setDeltaMovement(0.0D, mannequin.getDeltaMovement().y, 0.0D);
        // Leave one tick between short strides instead of maintaining continuous horizontal velocity.
        state.walkTickCounter = 1;
        final float yaw = (float) (Math.toDegrees(Math.atan2(-dx, dz)));
        mannequin.setYRot(yaw);
        mannequin.setYBodyRot(yaw);
        mannequin.setYHeadRot(yaw);

        // Safety cap is measured in attempted strides, so an obstructed target cannot loop forever.
        state.walkStepsRemaining--;
        NpcData.addExhaustion(mannequin, 0.005F);
        if (state.walkStepsRemaining <= 0) {
            recordWalkOutcome(mannequin, "Stopped because the movement step budget expired before arrival.",
                state.walkTarget);
            state.walkTarget = null;
            state.walkWaterWaypoints.clear();
            state.walkThroughWater = false;
            mannequin.setDeltaMovement(0.0D, mannequin.getDeltaMovement().y, 0.0D);
        }
    }

    private static void recordWalkOutcome(final Mannequin mannequin, final String result, final Vec3 target) {
        final MinecraftServer server = mannequin.level().getServer();
        if (server == null) {
            return;
        }
        final Vec3 position = mannequin.position();
        NpcSession.append(server, mannequin.getUUID(), new NpcSession(NpcSession.ROLE_SYSTEM,
            "[MOVEMENT RESULT] " + result + " Target=(" + target.x + ", " + target.y + ", " + target.z
                + "), actual position=(" + position.x + ", " + position.y + ", " + position.z + ")."));
    }

    private static boolean canAutoJumpObstacle(final Mannequin mannequin, final double directionX, final double directionZ) {
        if (!mannequin.onGround() || mannequin.isInWater()) {
            return false;
        }
        final net.minecraft.world.level.Level level = mannequin.level();
        final net.minecraft.world.phys.AABB bounds = mannequin.getBoundingBox();
        final double probeDistance = Math.max(0.35D, mannequin.getBbWidth() * 0.5D + 0.15D);
        final net.minecraft.world.phys.AABB forwardBounds =
            bounds.move(directionX * probeDistance, 0.0D, directionZ * probeDistance);
        if (level.noBlockCollision(mannequin, forwardBounds)) {
            return false;
        }

        // Only hop when the full body can clear the obstacle by one block; this avoids repeatedly
        // jumping into ceilings or taller walls.
        final net.minecraft.world.phys.AABB raisedBounds =
            bounds.move(directionX * probeDistance, 1.01D, directionZ * probeDistance);
        return level.noBlockCollision(mannequin, raisedBounds);
    }

    static boolean pathCrossesWater(final Mannequin mannequin, final Vec3 target) {
        final double dx = target.x - mannequin.getX();
        final double dz = target.z - mannequin.getZ();
        final int samples = Math.max(1, (int) Math.ceil(Math.max(Math.abs(dx), Math.abs(dz)) * 4.0D));
        for (int i = 1; i <= samples; i++) {
            final double progress = (double) i / samples;
            final net.minecraft.core.BlockPos pos = net.minecraft.core.BlockPos.containing(
                mannequin.getX() + dx * progress,
                mannequin.getY(),
                mannequin.getZ() + dz * progress);
            if (mannequin.level().getFluidState(pos).is(net.minecraft.world.level.material.Fluids.WATER)) {
                return true;
            }
        }
        return false;
    }

    static boolean pathCrossesBlockCollision(final Mannequin mannequin, final Vec3 target) {
        final double dx = target.x - mannequin.getX();
        final double dz = target.z - mannequin.getZ();
        final double distance = Math.sqrt(dx * dx + dz * dz);
        final int samples = Math.max(1, (int) Math.ceil(distance * 4.0D));
        final net.minecraft.world.phys.AABB bounds = mannequin.getBoundingBox();
        final net.minecraft.world.level.Level level = mannequin.level();
        for (int i = 1; i <= samples; i++) {
            final double progress = (double) i / samples;
            if (!level.noBlockCollision(mannequin, bounds.move(dx * progress, 0.0D, dz * progress))) {
                if (!level.noBlockCollision(mannequin, bounds.move(dx * progress, 1.01D, dz * progress))) {
                    return true;
                }
            }
        }
        return false;
    }

    static java.util.List<Vec3> findDryRoute(final Mannequin mannequin, final Vec3 target) {
        final net.minecraft.core.BlockPos start = mannequin.blockPosition();
        final net.minecraft.core.BlockPos goal = net.minecraft.core.BlockPos.containing(target.x, start.getY(), target.z);
        final int margin = 16;
        final int minX = Math.min(start.getX(), goal.getX()) - margin;
        final int minZ = Math.min(start.getZ(), goal.getZ()) - margin;
        final int width = Math.abs(start.getX() - goal.getX()) + margin * 2 + 1;
        final int height = Math.abs(start.getZ() - goal.getZ()) + margin * 2 + 1;
        final int cellCount = width * height;
        final int startIndex = (start.getZ() - minZ) * width + start.getX() - minX;
        final int goalIndex = (goal.getZ() - minZ) * width + goal.getX() - minX;
        final int[] previous = new int[cellCount];
        java.util.Arrays.fill(previous, -2);
        final int[] queue = new int[cellCount];
        int queueEnd = 0;
        queue[queueEnd++] = startIndex;
        previous[startIndex] = -1;

        final int[] offsetX = {1, -1, 0, 0};
        final int[] offsetZ = {0, 0, 1, -1};
        final net.minecraft.world.level.Level level = mannequin.level();
        for (int queueStart = 0; queueStart < queueEnd && previous[goalIndex] == -2; queueStart++) {
            final int current = queue[queueStart];
            final int x = minX + current % width;
            final int z = minZ + current / width;
            for (int i = 0; i < offsetX.length; i++) {
                final int nextX = x + offsetX[i];
                final int nextZ = z + offsetZ[i];
                if (nextX < minX || nextX >= minX + width || nextZ < minZ || nextZ >= minZ + height) {
                    continue;
                }
                final int next = (nextZ - minZ) * width + nextX - minX;
                if (previous[next] != -2 || !isDryWalkableBlock(level,
                        new net.minecraft.core.BlockPos(nextX, start.getY(), nextZ))) {
                    continue;
                }
                previous[next] = current;
                queue[queueEnd++] = next;
            }
        }
        if (previous[goalIndex] == -2) {
            return null;
        }

        final java.util.List<Vec3> reversed = new java.util.ArrayList<>();
        for (int current = goalIndex; current != startIndex; current = previous[current]) {
            final int x = minX + current % width;
            final int z = minZ + current / width;
            reversed.add(Vec3.atCenterOf(new net.minecraft.core.BlockPos(x, start.getY(), z)));
        }
        java.util.Collections.reverse(reversed);
        return reversed;
    }

    private static boolean isDryWalkableBlock(final net.minecraft.world.level.Level level,
            final net.minecraft.core.BlockPos pos) {
        if (level.getFluidState(pos).is(net.minecraft.tags.FluidTags.WATER)
                || level.getFluidState(pos).is(net.minecraft.tags.FluidTags.LAVA)) {
            return false;
        }
        final net.minecraft.world.level.block.state.BlockState feet = level.getBlockState(pos);
        final net.minecraft.world.level.block.state.BlockState head = level.getBlockState(pos.above());
        final net.minecraft.world.level.block.state.BlockState ground = level.getBlockState(pos.below());
        return feet.getCollisionShape(level, pos).isEmpty()
            && head.getCollisionShape(level, pos.above()).isEmpty()
            && !ground.getCollisionShape(level, pos.below()).isEmpty();
    }

    static boolean wouldMoveIntoWater(final Mannequin mannequin, final double dx, final double dz) {
        final double distance = Math.sqrt(dx * dx + dz * dz);
        if (distance < 1.0E-6) {
            return false;
        }
        final double checkDistance = Math.max(0.4D, mannequin.getBbWidth() * 0.5D + 0.1D);
        final net.minecraft.core.BlockPos next = net.minecraft.core.BlockPos.containing(
            mannequin.getX() + dx / distance * checkDistance,
            mannequin.getY(),
            mannequin.getZ() + dz / distance * checkDistance);
        return mannequin.level().getFluidState(next).is(net.minecraft.world.level.material.Fluids.WATER);
    }

    /**
     * Water safety is mod-side and does not rely on the model deciding to swim. It keeps the NPC
     * afloat and steers toward a clear, supported standing position whenever it contacts water,
     * except when the NPC has an explicit through-water destination.
     */
    /**
     * Powder snow awareness: detect when the NPC is standing in powder snow (which freezes and
     * damages it) and notify the LLM so it can move to safety. Powder snow is a hazard the NPC
     * might otherwise not understand — it sees damage but not the cause. This tells it explicitly.
     */
    private static void tickPowderSnowSafety(final Mannequin mannequin, final NpcState state, final ServerLevel level) {
        final net.minecraft.core.BlockPos feet = mannequin.blockPosition();
        final boolean inPowderSnow = level.getBlockState(feet).is(net.minecraft.world.level.block.Blocks.POWDER_SNOW)
            || level.getBlockState(feet.above()).is(net.minecraft.world.level.block.Blocks.POWDER_SNOW);

        if (inPowderSnow && !state.inPowderSnow) {
            // Just entered powder snow — notify the LLM and the player.
            state.inPowderSnow = true;
            final String npcName = mannequin.getCustomName() != null ? mannequin.getCustomName().getString() : "NPC";
            com.example.aiplayer.network.NpcSpeechPacket.sendToTrackers(mannequin,
                "I'm standing in powder snow — it's freezing me! I need to move to solid ground!");
            final MinecraftServer server = level.getServer();
            if (server != null) {
                NpcSession.append(server, mannequin.getUUID(), new NpcSession(NpcSession.ROLE_SYSTEM,
                    "[POWDER SNOW HAZARD] You are standing in POWDER SNOW, which freezes and damages you "
                    + "over time. Move to solid ground (non-powder-snow block) immediately to stop taking "
                    + "freezing damage. This is why you're seeing damage — it's the powder snow, not a mob."));
            }
            LOGGER.info("NPC {} entered powder snow — notified to move to safety", npcName);
        } else if (!inPowderSnow && state.inPowderSnow) {
            // Left powder snow — clear the hazard state.
            state.inPowderSnow = false;
        }
    }

    private static void tickWaterSafety(final Mannequin mannequin, final NpcState state, final ServerLevel level) {
        final boolean wasInWater = state.inWaterRescueActive;
        final net.minecraft.core.BlockPos feet = mannequin.blockPosition();
        final boolean feetInWater = level.getFluidState(feet).is(net.minecraft.tags.FluidTags.WATER);
        final boolean aboveInWater = level.getFluidState(feet.above()).is(net.minecraft.tags.FluidTags.WATER);
        final boolean inWater = mannequin.isInWater() || feetInWater || aboveInWater;
        state.inWaterRescueActive = inWater;
        final boolean explicitCrossing = state.walkThroughWater && state.walkTarget != null;

        if (!inWater) {
            if (wasInWater) {
                if (mannequin.getPose() == net.minecraft.world.entity.Pose.SWIMMING) {
                    mannequin.setPose(net.minecraft.world.entity.Pose.STANDING);
                }
                state.swimShoreTarget = null;
                mannequin.setDeltaMovement(0.0D, mannequin.getDeltaMovement().y, 0.0D);
            }
            return;
        }

        if (!explicitCrossing && !wasInWater) {
            final String npcName = mannequin.getCustomName() != null ? mannequin.getCustomName().getString() : "NPC";
            com.example.aiplayer.network.NpcSpeechPacket.sendToTrackers(mannequin,
                "I'm in the water; I'm steering myself to a clear dry spot now!");
            final MinecraftServer server = level.getServer();
            if (server != null) {
                NpcSession.append(server, mannequin.getUUID(), new NpcSession(NpcSession.ROLE_SYSTEM,
                    "[WATER SAFETY] You are in water. The mod is steering you to a clear, supported dry spot. "
                    + "Do not issue conflicting movement actions; continue your task after you reach dry ground."));
            }
            LOGGER.info("NPC {} entered water — automatic shore steering engaged", npcName);
        }

        final String npcName = mannequin.getCustomName() != null ? mannequin.getCustomName().getString() : "NPC";

        // Swim so it looks right (Mannequin supports the SWIMMING pose).
        if (mannequin.getPose() != net.minecraft.world.entity.Pose.SWIMMING) {
            mannequin.setPose(net.minecraft.world.entity.Pose.SWIMMING);
        }

        // Keep it from drowning while the mod handles the swimming: top the air supply back up.
        if (mannequin.getAirSupply() < mannequin.getMaxAirSupply()) {
            mannequin.setAirSupply(mannequin.getMaxAirSupply());
        }

        // Buoyancy: if the NPC's eyes are under water, push it up so its head stays above the surface;
        // at the surface, hover. This is what keeps it from sinking and drowning.
        // Reapply a jump-sized upward velocity each tick while submerged. A small buoyancy value is
        // cancelled by gravity on a mannequin, so it only bobs in place instead of reaching air.
        final double buoyancy = mannequin.isUnderWater() ? 0.42D : 0.12D;

        // A requested move is an explicit intention to cross water; keep following that destination
        // rather than redirecting to the nearest shore. Buoyancy and air refill still protect it.
        if (explicitCrossing) {
            final double dx = state.walkTarget.x - mannequin.getX();
            final double dz = state.walkTarget.z - mannequin.getZ();
            final double len = Math.sqrt(dx * dx + dz * dz);
            if (len > 0.001D) {
                final float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
                mannequin.setYRot(yaw);
                mannequin.setYBodyRot(yaw);
                mannequin.setYHeadRot(yaw);
                mannequin.setDeltaMovement(dx / len * 0.25D, buoyancy, dz / len * 0.25D);
            } else {
                mannequin.setDeltaMovement(0.0D, buoyancy, 0.0D);
            }
            NpcData.addExhaustion(mannequin, 0.005F);
            return;
        }

        // Steer toward the nearest dry land so it actually gets out of the water. Recompute the target
        // periodically (the scan is a bit expensive) and keep it while swimming.
        if (state.swimShoreTarget == null || state.tick % 20 == 0
                || !isDryWalkableBlock(level, state.swimShoreTarget)) {
            state.swimShoreTarget = findNearestDryLand(mannequin, level, 24);
        }
        final net.minecraft.core.BlockPos shore = state.swimShoreTarget;
        if (shore != null) {
            final double dx = shore.getX() + 0.5 - mannequin.getX();
            final double dz = shore.getZ() + 0.5 - mannequin.getZ();
            final double len = Math.sqrt(dx * dx + dz * dz);
            if (len > 0.001) {
                final float yaw = (float) (Math.toDegrees(Math.atan2(-dx, dz)));
                mannequin.setYRot(yaw);
                mannequin.setYBodyRot(yaw);
                mannequin.setYHeadRot(yaw);

                if (state.tick % 20 == 0) {
                    com.example.aiplayer.network.NpcTracePacket.publish(level.getServer(), mannequin.getUUID(),
                        npcName, "WATER RESCUE", "Steering to walkable dry ground at "
                            + shore.getX() + ", " + shore.getY() + ", " + shore.getZ());
                }

                // Near shore, repeatedly apply a full jump impulse while steering forward so the
                // NPC can climb over the bank rather than pressing against its side.
                if (len <= 2.5) {
                    if (mannequin.onGround()) {
                        mannequin.setDeltaMovement(dx / len * 0.15D, 0.42D, dz / len * 0.15D);
                    } else {
                        mannequin.setDeltaMovement(dx / len * 0.15D, Math.max(buoyancy, 0.42D), dz / len * 0.15D);
                    }
                    NpcData.addExhaustion(mannequin, 0.005F);
                    return;
                }

                // Deep in the middle: swim at a steady pace toward the shore.
                final double speed = 0.10;
                mannequin.setDeltaMovement(dx / len * speed, buoyancy, dz / len * speed);
                NpcData.addExhaustion(mannequin, 0.005F);
                return;
            }
        }

        // No supported landing spot is currently loaded nearby: tread water until the next scan.
        if (state.tick % 200 == 0) {
            LOGGER.warn("NPC {} is in water but no walkable dry ground was found within 24 blocks", npcName);
            com.example.aiplayer.network.NpcTracePacket.publish(level.getServer(), mannequin.getUUID(),
                npcName, "WATER RESCUE", "No walkable dry ground found within 24 blocks; treading water.");
        }
        mannequin.setDeltaMovement(0.0D, buoyancy, 0.0D);
        NpcData.addExhaustion(mannequin, 0.005F);
    }

    /**
     * Finds the nearest block of dry land within the given radius: a block that isn't water/lava and
     * has a non-water block above it (so it's standable, dry ground). Returns null if there's no dry
     * land in range (e.g. mid-ocean), in which case the NPC just treads water until it's near shore.
     */
    private static net.minecraft.core.BlockPos findNearestDryLand(final Mannequin mannequin, final ServerLevel level, final int radius) {
        final net.minecraft.core.BlockPos origin = mannequin.blockPosition();
        net.minecraft.core.BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                for (int dy = -3; dy <= 1; dy++) {
                    final net.minecraft.core.BlockPos pos = origin.offset(dx, dy, dz);
                    if (!level.hasChunkAt(pos) || !isDryWalkableBlock(level, pos)) {
                        continue;
                    }
                    final double cx = pos.getX() + 0.5 - mannequin.getX();
                    final double cz = pos.getZ() + 0.5 - mannequin.getZ();
                    final double horizontalDist = Math.sqrt(cx * cx + cz * cz);
                    final double dist = horizontalDist + Math.abs(dy) * 0.75D;
                    if (dist < bestDist) {
                        bestDist = dist;
                        best = pos;
                    }
                }
            }
        }
        return best;
    }

    /**
     * Relationship-driven behavior: if the NPC is following a friend, keep walking toward them; and
     * if a player the NPC considers an enemy is nearby and attacking, defend itself. This is the
     * "social" half of coming alive — the NPC forms attachments and protects them.
     */
    private static void tickRelationships(final Mannequin mannequin, final NpcState state, final ServerLevel level) {
        // Damage-scaled self-defense: measure how hard the NPC was hit and respond proportionally.
        updateCombatState(mannequin, state);
        // Self-protection: respond to the current attacker based on combat state.
        if (state.tick % 20 == 0) {
            final net.minecraft.world.entity.LivingEntity attacker = findAttacker(mannequin);
            if (attacker != null) {
                respondToAttacker(mannequin, state, level, attacker);
            }
        }

        // Mutual defense (multi-NPC cooperation): if a nearby AI Player friend is being attacked by a
        // monster, help them fight it off. This is the seed of NPCs looking out for each other.
        if (state.tick % 40 == 0) {
            helpNearbyFriendInTrouble(mannequin, level);
        }

        // Proactive defense: detect nearby hostiles and engage them before they become a threat.
        // (Hostiles target Players by default and may ignore the NPC, so the NPC defends itself
        // proactively rather than waiting to be attacked.)
        if (state.tick % 30 == 0) {
            tickProactiveDefense(mannequin, state, level);
        }
    }

    /**
     * Tracks how hard the NPC was hit by comparing health before/after, and resets combat state
     * after a lull (no recent hits). This feeds the damage-scaled response in {@link #respondToAttacker}.
     */
    private static void updateCombatState(final Mannequin mannequin, final NpcState state) {
        final float health = mannequin.getHealth();
        // Detect a new hit: health dropped since we last checked.
        if (state.lastKnownHealth >= 0 && health < state.lastKnownHealth - 0.01F) {
            state.ticksSinceLastHit = 0;
        } else {
            state.ticksSinceLastHit++;
        }
        state.lastKnownHealth = health;
        // After a lull (no hits for a while), reset combat state so a fresh encounter starts clean.
        if (state.ticksSinceLastHit > 200) {
            state.deEscalated = false;
            state.engagedInCombat = false;
        }
    }

    /**
     * Damage-scaled self-defense response:
     * - MOBS: always fight back (no de-escalation vs monsters).
     * - PLAYERS, light hit (a "love tap", ~2 hearts or less): de-escalate — flee + say it was an
     *   accident. If hit again, automatically re-engage (fight back).
     * - PLAYERS, heavy hit (a "sword stab", >2 hearts): fight back immediately.
     * Enemies (relationship-based) always get fought back regardless.
     */
    private static void respondToAttacker(final Mannequin mannequin, final NpcState state,
                                          final ServerLevel level,
                                          final net.minecraft.world.entity.LivingEntity attacker) {
        final boolean isMob = attacker instanceof net.minecraft.world.entity.monster.Monster;
        final String attackerName = attacker.getName().getString();
        final boolean isEnemy = NpcData.getRelationship(mannequin, attackerName)
            .equals(NpcData.RELATION_ENEMY);

        // Mobs and declared enemies: always fight back.
        if (isMob || isEnemy) {
            state.engagedInCombat = true;
            fightBack(mannequin, attacker);
            return;
        }

        // A player attacker: scale the response to how hard it was hit.
        final float damageTaken = state.lastKnownHealth >= 0
            ? Math.max(0, state.lastKnownHealth - mannequin.getHealth())
            : 0;
        // "Heavy" = more than ~2 hearts (4 damage points). Light = a love tap.
        final boolean heavyHit = damageTaken > 4.0F;

        if (heavyHit || state.engagedInCombat || state.deEscalated) {
            // Heavy hit, OR already re-engaged, OR already de-escalated once and hit again → fight back.
            state.engagedInCombat = true;
            fightBack(mannequin, attacker);
        } else if (!state.deEscalated) {
            // Light hit, first time: de-escalate — flee and apologize.
            state.deEscalated = true;
            deEscalateFromPlayer(mannequin, state, level, attacker);
        }
    }

    /** Fight back: equip a weapon, swing, and hit the attacker. */
    private static void fightBack(final Mannequin mannequin, final net.minecraft.world.entity.LivingEntity attacker) {
        equipActionItem(mannequin, stack ->
            itemPathEndsWith(stack, "_sword")
                || itemPathEndsWith(stack, "_axe")
                || itemPathEndsWith(stack, "trident")
                || itemPathEndsWith(stack, "mace"));
        mannequin.swing(net.minecraft.world.InteractionHand.MAIN_HAND,
            net.minecraft.world.item.component.SwingAnimation.DEFAULT, true);
        attacker.hurt(mannequin.damageSources().mobAttack(mannequin), 4.0F);
        attacker.knockback(0.4, mannequin.getX() - attacker.getX(), mannequin.getZ() - attacker.getZ(),
            mannequin.damageSources().mobAttack(mannequin), 4.0F, false);
    }

    /**
     * De-escalate from a player attacker: flee to a safe distance and say it was (maybe) an accident.
     * If the player hits again, the NPC will re-engage and fight back.
     */
    private static void deEscalateFromPlayer(final Mannequin mannequin, final NpcState state,
                                             final ServerLevel level,
                                             final net.minecraft.world.entity.LivingEntity attacker) {
        // Flee: pathfind away from the attacker.
        final NpcMob brain = findLinkedBrain(level, mannequin.getUUID());
        if (brain != null) {
            final double awayX = mannequin.getX() + (mannequin.getX() - attacker.getX()) * 4.0;
            final double awayZ = mannequin.getZ() + (mannequin.getZ() - attacker.getZ()) * 4.0;
            brain.getNavigation().moveTo(awayX, mannequin.getY(), awayZ, 1.2);
        }
        // Say it was an accident (de-escalation).
        final String npcName = mannequin.getCustomName() != null ? mannequin.getCustomName().getString() : "NPC";
        com.example.aiplayer.network.NpcSpeechPacket.sendToTrackers(mannequin,
            "Hey! Was that an accident? I don't want to fight — I'll just go over here.");
        final MinecraftServer server = level.getServer();
        if (server != null) {
            NpcSession.append(server, mannequin.getUUID(), new NpcSession(NpcSession.ROLE_SYSTEM,
                "[COMBAT] " + attacker.getName().getString() + " hit you (lightly). You chose to de-escalate "
                + "and move away. If they hit you again, you may fight back."));
        }
        LOGGER.info("NPC {} de-escalated from a light hit by {}", npcName, attackerName(mannequin, attacker));
    }

    private static String attackerName(final Mannequin mannequin, final net.minecraft.world.entity.LivingEntity attacker) {
        return attacker.getName().getString();
    }

    /**
     * Proactive defense: scan for nearby hostile monsters and engage them before they become a
     * threat. Hostiles target Players by default and may ignore the NPC, so rather than waiting to
     * be attacked, the NPC proactively defends itself against nearby hostiles. Only engages when
     * a hostile is close and the NPC isn't already mid-task (so it doesn't abandon important work).
     */
    private static void tickProactiveDefense(final Mannequin mannequin, final NpcState state, final ServerLevel level) {
        // Don't interrupt mining/building or when very low health (flee instead of fight).
        if (state.miningJob != null || mannequin.getHealth() <= 6.0F) {
            return;
        }
        // Find the nearest hostile monster within engage range.
        final double engageRange = 12.0;
        final double engageRangeSqr = engageRange * engageRange;
        net.minecraft.world.entity.LivingEntity nearestHostile = null;
        double nearestDistSqr = engageRangeSqr;
        for (final net.minecraft.world.entity.LivingEntity entity :
                level.getEntitiesOfClass(net.minecraft.world.entity.LivingEntity.class,
                    mannequin.getBoundingBox().inflate(engageRange, engageRange, engageRange),
                    e -> !e.isDeadOrDying() && e instanceof net.minecraft.world.entity.monster.Monster)) {
            final double distSqr = mannequin.distanceToSqr(entity);
            if (distSqr < nearestDistSqr) {
                nearestHostile = entity;
                nearestDistSqr = distSqr;
            }
        }
        if (nearestHostile == null) {
            return;
        }
        // Engage: equip a weapon and hit the hostile.
        equipActionItem(mannequin, stack ->
            itemPathEndsWith(stack, "_sword")
                || itemPathEndsWith(stack, "_axe")
                || itemPathEndsWith(stack, "trident")
                || itemPathEndsWith(stack, "mace"));
        mannequin.swing(net.minecraft.world.InteractionHand.MAIN_HAND,
            net.minecraft.world.item.component.SwingAnimation.DEFAULT, true);
        nearestHostile.hurt(mannequin.damageSources().mobAttack(mannequin), 4.0F);
        nearestHostile.knockback(0.4, mannequin.getX() - nearestHostile.getX(),
            mannequin.getZ() - nearestHostile.getZ(),
            mannequin.damageSources().mobAttack(mannequin), 4.0F, false);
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
                equipActionItem(mannequin, stack ->
                    itemPathEndsWith(stack, "_sword")
                        || itemPathEndsWith(stack, "_axe")
                        || itemPathEndsWith(stack, "trident")
                        || itemPathEndsWith(stack, "mace"));
                mannequin.swing(net.minecraft.world.InteractionHand.MAIN_HAND,
                    net.minecraft.world.item.component.SwingAnimation.DEFAULT, true);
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
        if (distance > 4.0 && !state.inWaterRescueActive) {
            final double dx = player.getX() - mannequin.getX();
            final double dz = player.getZ() - mannequin.getZ();
            final double len = Math.sqrt(dx * dx + dz * dz);
            if (len > 0.001 && !wouldMoveIntoWater(mannequin, dx, dz)) {
                final double speed = 0.25;
                mannequin.setDeltaMovement((dx / len) * speed, mannequin.getDeltaMovement().y, (dz / len) * speed);
                final float yaw = (float) (Math.toDegrees(Math.atan2(-dx, dz)));
                mannequin.setYRot(yaw);
                mannequin.setYBodyRot(yaw);
                mannequin.move(MoverType.SELF, mannequin.getDeltaMovement());
                NpcData.addExhaustion(mannequin, 0.005F);
            } else if (len > 0.001) {
                mannequin.setDeltaMovement(0.0D, mannequin.getDeltaMovement().y, 0.0D);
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
        final NpcState state = STATES.get(mannequin.getUUID());
        if (state == null || len <= 0.001D || state.walkTarget != null) {
            return;
        }
        state.walkTarget = target;
        state.walkWaterWaypoints.clear();
        state.walkThroughWater = false;
        state.walkStepsRemaining = (int) (len * 4.0D) + 40;
        state.walkTickCounter = 0;
        final float yaw = (float) (Math.toDegrees(Math.atan2(-dx, dz)));
        mannequin.setYRot(yaw);
        mannequin.setYBodyRot(yaw);
        mannequin.setYHeadRot(yaw);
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

        // Parallel-LLM limit: don't start a new turn if we've already hit the configured maximum of
        // simultaneous LLM turns. (When parallel_llm is 1, this serializes turns; when higher, up to
        // that many run at once.) Checked once per tick before we pick anyone.
        final NpcConfig parallelConfig = NpcConfig.load(server);
        if (!parallelConfig.isConfigured()) {
            return;
        }
        final java.util.concurrent.atomic.AtomicInteger activeTurns =
            ACTIVE_LLM_TURNS.computeIfAbsent(server, ignored -> new java.util.concurrent.atomic.AtomicInteger());
        if (activeTurns.get() >= parallelConfig.getParallelLlm()) {
            return;
        }

        // First pass: collect every NPC that is eligible for a turn this tick (autonomous, not busy,
        // and has waited long enough). We do this in a list so we can rotate through them fairly.
        final java.util.List<Mannequin> eligible = new java.util.ArrayList<>();
        for (final Entity entity : level.getAllEntities()) {
            if (!(entity instanceof Mannequin mannequin)) {
                continue;
            }
            final NpcState state = STATES.get(mannequin.getUUID());
            if (state == null || !state.autonomous || state.agentBusy) {
                continue;
            }
            state.ticksSinceLastTurn++;
            // Pace autonomous turns so an NPC doesn't spin in fast, repetitive cycles. The pacing is
            // configurable (turnPacingTicks); fall back to the default constant if unset.
            final Integer pacing = AIPlayerConfig.TURN_PACING_TICKS.get();
            int interval = pacing != null && pacing > 0 ? pacing : AUTONOMY_TURN_INTERVAL;
            // Slow the turn rate when the NPC is in water (movement is much slower there, so rapid
            // turns just make it oscillate back-and-forth without making progress). In water, multiply
            // the interval so it waits longer between turns — giving slow water movement time to
            // actually cover ground instead of thrashing.
            if (mannequin.isInWater()) {
                interval = (int) (interval * WATER_TURN_PACING_MULTIPLIER);
            }
            if (state.ticksSinceLastTurn < interval) {
                continue;
            }
            eligible.add(mannequin);
        }
        if (eligible.isEmpty()) {
            return;
        }

        // Second pass: hand out turns starting from the rotating pointer, so the "active" NPCs take
        // turns in order and the others get their chance too (instead of the same few running forever
        // while later ones starve). We allow up to the parallel limit to start this tick.
        int started = 0;
        final int rotation = TURN_ROTATION.getAndIncrement();
        for (int k = 0; k < eligible.size() && started < parallelConfig.getParallelLlm(); k++) {
            final Mannequin mannequin = eligible.get((rotation + k) % eligible.size());
            final NpcState state = STATES.get(mannequin.getUUID());
            if (state == null || !state.autonomous || state.agentBusy) {
                continue; // Re-check: state may have changed during this tick.
            }

            final String turnPrompt = buildAutonomousPrompt(server, mannequin);
            final UUID npcUuid = mannequin.getUUID();
            final String npcName = mannequin.getCustomName() != null
                ? mannequin.getCustomName().getString()
                : npcUuid.toString();
            state.ticksSinceLastTurn = 0;
            state.agentBusy = true;
            activeTurns.incrementAndGet();
            started++;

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
                    if (!sleepConfig.isConfigured()) {
                        return;
                    }
                    final NpcAgent agent = new NpcAgent(finalServer, npc, sleepConfig, new com.example.aiplayer.llm.LlmClient());
                    final NpcAgent.PreparedTurn preparedTurn = agent.prepareTurn(turnPrompt);

                    // Debug aid: if enabled, announce each autonomous AI tick in chat so the player can
                    // see the cycle actually running (and confirm autonomy is wired up).
                    if (sleepConfig.isConfigured()) {
                        final int[] usage = agent.computeContextUsage(preparedTurn); // [usedTokens, windowTokens, percentage, windowSource]
                        final int usedTokens = usage[0];
                        final int windowTokens = usage[1];
                        final int percentage = usage[2];
                        final int windowSource = usage.length > 3 ? usage[3] : 0;
                        final String windowLabel = windowSource == 2 ? "manual" : (windowSource == 1 ? "detected" : "fallback");

                        // Debug aid: announce each tick with the NPC's context-token usage (used/total
                        // and percentage), so the player can see how much of the (possibly parallel-split)
                        // window each NPC is using and how to size their parallel_llm.
                        if (sleepConfig.isDebugTicks()) {
                            // Troubleshooting aid: show how many session messages the NPC actually has
                            // loaded, so a session that keeps resetting to zero is obvious at a glance.
                            final int sessionMessages = NpcSession.load(finalServer, npcUuid).size();
                            // A/B/C tier status: A is running this turn; B's flag count shows the
                            // reconciler is active; C is "due" when the action book is girthy.
                            final int bFlags = NpcConsolidator.countBFlagsForDebug(finalServer, npcUuid);
                            final boolean cDue = NpcConsolidator.shouldConsolidate(finalServer, npcUuid);
                            final String tierStatus = "A:running B:" + bFlags + " flags C:"
                                + (cDue ? "DUE" : "idle");
                            finalServer.execute(() -> finalServer.getPlayerList().broadcastSystemMessage(
                                net.minecraft.network.chat.Component.literal("[AI cycle] " + npcName
                                    + " — context: " + usedTokens + "/" + windowTokens + " tokens (" + percentage
                                    + "%, window: " + windowLabel + "), session: " + sessionMessages + " msgs | "
                                    + tierStatus), false));
                        }

                        // Sleep gate: if context usage is at/above the threshold, the NPC sleeps. If
                        // there's no bed nearby, it sleeps where it stands (compaction still runs).
                        if (percentage >= sleepConfig.getSleepThreshold()) {
                            LOGGER.info("NPC {} is sleeping: context usage {}% >= threshold {}%",
                                npcUuid, percentage, sleepConfig.getSleepThreshold());
                            final NpcCompaction compaction = new NpcCompaction(finalServer, npc, sleepConfig, new com.example.aiplayer.llm.LlmClient());
                            compaction.sleep();
                            return; // The next tick will run a normal turn with the compacted context.
                        }
                    }
                    agent.runTurn(preparedTurn);
                } finally {
                    activeTurns.decrementAndGet();
                    finalServer.execute(() -> {
                        if (lastServer != finalServer) {
                            return;
                        }
                        final NpcState s = STATES.get(npcUuid);
                        if (s != null) {
                            s.agentBusy = false;
                        }
                    });
                }
            });
        }
    }

    /**
     * Summarizes what other nearby AI Players are currently focused on (their long-term goal or
     * active plan), so this NPC can coordinate — e.g. pick a different niche instead of everyone
     * doing the same thing. Returns an empty string if no other NPCs are nearby.
     */
    public static String describeNearbyNpcActivity(final MinecraftServer server, final Mannequin self) {
        final StringBuilder sb = new StringBuilder();
        for (final UUID uuid : STATES.keySet()) {
            if (uuid.equals(self.getUUID())) {
                continue;
            }
            final Entity entity = findNpcEntity(server, uuid);
            if (!(entity instanceof Mannequin other) || other.distanceTo(self) > 32) {
                continue;
            }
            final String name = npcDisplayName(other);
            final NpcPlan plan = NpcPlan.load(server, uuid);
            if (plan != null && plan.status.equals(NpcPlan.STATUS_ACTIVE)) {
                sb.append("- ").append(name).append(" is working on: \"").append(plan.goal).append("\"\n");
            } else {
                final String goal = NpcData.getGoal(other);
                if (goal != null && !goal.isEmpty()) {
                    sb.append("- ").append(name).append("'s goal: ").append(goal).append("\n");
                } else {
                    sb.append("- ").append(name).append(" is idle / hasn't set a goal\n");
                }
            }
        }
        return sb.toString();
    }

    /**
     * Runs one autonomous agent turn for an NPC (off the main thread). The NPC observes its
     * surroundings and decides what to do; the agent loop executes any tool calls.
     */
    private static String buildAutonomousPrompt(final MinecraftServer server, final Mannequin npc) {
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
            prompt.append("one purposeful action suited to your situation. Choose among exploring, farming, forestry, ");
            prompt.append("building, crafting, fishing, socializing, or gathering a specific needed resource; mining is not the default. ");
            prompt.append("IMPORTANT: do something CONCRETE, not just wander. Moving is not an end in itself — ");
            prompt.append("only move toward a specific purpose (a resource you spotted, a build site, water, home). ");
            prompt.append("If you're not sure what to do, advance your current goal (settle down: water → shelter → farm) ");
            prompt.append("rather than aimlessly roaming. Do NOT repeat something you already did or said recently — check your session history. ");
            // Movement efficiency: commit to long moves toward visible resources instead of short hops.
            prompt.append("When you spot a resource (wood, ore) or a destination in the distance, move a ");
            prompt.append("LONG way toward it in ONE move (up to 128 blocks) — don't hop a few blocks at a ");
            prompt.append("time and re-decide each step. The move waits until you arrive, so a single long ");
            prompt.append("move is efficient. ");
            prompt.append("If you have a multi-step job ahead, ");
            prompt.append("use set_plan to plan it out, then carry out clear, independent actions in ordered batches of up to 8 per response. ");
            prompt.append("Review the batch results before using advance_plan, and continue the plan across turns. ");
            // Strong subtask planning: break big goals into the RIGHT ordered subtasks, gathering
            // prerequisites FIRST. A house, for example, needs wood gathered before anything else.
            prompt.append("When planning a big goal, break it into the RIGHT ordered subtasks and gather ");
            prompt.append("prerequisites FIRST. For example, to BUILD A HOUSE: (1) gather plenty of wood ");
            prompt.append("(use find_resource for 'wood'/logs, then gather/mine trees) BEFORE building; ");
            prompt.append("(2) designate/choose a flat build spot; (3) craft a crafting table (you already ");
            prompt.append("have starter tools — don't waste time making basic tools); (4) build the house ");
            prompt.append("structure (use build_shelter for a quick starter shelter, or place_block for a ");
            prompt.append("custom design); (5) place furniture/crafting table/chest inside. Do NOT start ");
            prompt.append("building before you have the materials gathered. Plan the whole sequence, then ");
            prompt.append("work through it step by step. ");
            // Context awareness: don't demolish structures/villages to get wood. Gather from TREES.
            prompt.append("IMPORTANT — gather wood from TREES, not from buildings. If you're near a village, ");
            prompt.append("town, or any structure (houses, etc.), do NOT mine its wood — that's vandalism of ");
            prompt.append("someone's build, not resource gathering. Find actual TREES (look for tall trunks ");
            prompt.append("with leaves, not rectangular buildings). If there are no trees nearby, explore until ");
            prompt.append("you find one rather than breaking apart a village. Wood from a tree is renewable and ");
            prompt.append("expected; wood from a house is not. ");
            // Being high up (on a tree): the NPC can mine DOWN to get down. Gather/mine_block can mine
            // the wood below it, so it's never truly stuck on a tree — it can descend by mining down.
            prompt.append("If you find yourself HIGH UP (e.g. on top of a tree), you are NOT stuck: you ");
            prompt.append("can mine the wood/block BELOW you to get down — gather and mine_block can mine ");
            prompt.append("downward, so mine down layer by layer until you reach the ground. Don't panic ");
            prompt.append("or flail; just mine downward to descend safely. ");
            final String goal = NpcData.getGoal(npc);
            if (goal == null || goal.isBlank()) {
                // No goal yet: give a SENSIBLE DEFAULT and strong commitment, so the NPC doesn't
                // flail by re-deciding its purpose every turn. A classic first goal: gather wood and
                // build a shelter. Pick ONE, save it, and COMMIT to it.
                prompt.append("You have no long-term goal yet. Rather than wandering aimlessly, pick ONE ");
                prompt.append("concrete goal and COMMIT to it — do NOT re-decide your purpose every turn. ");
                prompt.append("A good first goal is to SETTLE DOWN: (1) find a good spot near WATER (a lake, ");
                prompt.append("river, or pond — water is needed for farming and is a good home base); ");
                prompt.append("(2) gather wood and build a shelter/home there with build_shelter; ");
                prompt.append("(3) set up a farm nearby with the farm 'tend' action (plant, water, harvest). ");
                prompt.append("Follow this settle-down progression: secure water + shelter + food before ");
                prompt.append("exploring far or doing anything else. You may choose a different goal if one ");
                prompt.append("fits your role or surroundings better, but once you choose, STICK WITH IT. ");
                prompt.append("Check nearby NPC goals so you don't duplicate them, then save your choice with ");
                prompt.append("set_goal and work toward it across many turns. Flailing between goals looks ");
                prompt.append("aimless; committing to one and making progress looks intentional. ");
            } else {
                // Has a goal but NO active plan: this is where the NPC drifts. Push it to turn the
                // goal into an active plan and keep working it, rather than re-deciding each turn.
                prompt.append("Your long-term goal is: \"").append(goal).append("\". You have NO active plan ");
                prompt.append("right now — that's why you're drifting. Create an active plan toward this goal ");
                prompt.append("with set_plan (break it into ordered subtasks, gathering prerequisites first), ");
                prompt.append("then work through it step by step across turns. Do NOT abandon or re-decide your ");
                prompt.append("goal just because you don't have a plan yet — the goal is your purpose; the plan ");
                prompt.append("is how you get there. If you're mid-way through something that serves this goal, ");
                prompt.append("make it a plan and continue. Stick with the goal until it's genuinely achieved. ");
            }
        }
        if (hunger <= 6) {
            prompt.append("You are hungry (").append(hunger).append("/20). Eating comes FIRST: if you have an active plan, ");
            prompt.append("pause it (do not abandon it — remember what you were doing), use the eat tool to eat food from your ");
            prompt.append("inventory until you are no longer hungry, then go back to your original plan and continue where you left off. ");
        }

        // The role this NPC agreed to during the group huddle: lean toward it, but it's a suggestion,
        // not a hard lock (it can deviate if the situation calls for it).
        final String role = NpcData.getRole(npc);
        if (role != null && !role.isEmpty()) {
            prompt.append("Your agreed role in the group is: ").append(role)
                .append(". Focus your actions on that role (e.g. if you're a farmer, till/plant/harvest; ")
                .append("if a builder, build; if a gatherer, collect wood/stone). It's a suggestion — you ")
                .append("can deviate if something more urgent comes up, but generally stick to your role. ");
        }

        // The shared group project (if any): if the crew is building something together, work toward
        // it instead of doing your own thing. Use the group_project tool (status / join / build_next).
        final GroupProject groupProject = GroupProject.load(server);
        if (groupProject != null && groupProject.active) {
            prompt.append("The group is working on a shared project: \"").append(groupProject.goal)
                .append("\". If you're a builder, use group_project (status to see progress, build_next to ")
                .append("place the next block of the shared design). Contribute to the group's structure ")
                .append("instead of building something separate. ");
        }

        // Shared spatial knowledge: nearby resources, hazards, landmarks, and waypoints.
        final WorldKnowledge knowledge = WorldKnowledge.load(server);
        final String currentDimension = npc.level().dimension().identifier().toString();
        final java.util.List<WorldKnowledge.LocationRecord> nearbyKnowledge = knowledge.records.stream()
            .filter(record -> record.dimension.isEmpty() || record.dimension.equals(currentDimension))
            .sorted(java.util.Comparator.comparingDouble(record -> record.pos().distSqr(npc.blockPosition())))
            .limit(8)
            .toList();
        if (!nearbyKnowledge.isEmpty()) {
            prompt.append("Known shared locations (nearest first, including legacy records with unknown dimension; ")
                .append("verify stale records on arrival):\n");
            for (final WorldKnowledge.LocationRecord record : nearbyKnowledge) {
                prompt.append("- [").append(record.category).append("] ").append(record.description)
                    .append(" at (").append(record.x).append(", ").append(record.y).append(", ")
                    .append(record.z).append(")");
                if (record.dimension.isEmpty()) {
                    prompt.append(" [dimension unknown]");
                }
                if (record.stale) {
                    prompt.append(" [stale; verify before relying on it]");
                }
                prompt.append('\n');
            }
        }

        // Claimed regions: if you're inside (or near) a region you belong to, you can gather and
        // coordinate there. Regions protect their area when engaged.
        final Region regions = Region.load(server);
        if (!regions.claims.isEmpty()) {
            boolean inOwnRegion = false;
            for (final Region.Claim claim : regions.claims) {
                if (claim.members.contains(npc.getUUID()) && claim.contains(npc.blockPosition())) {
                    prompt.append("You are inside your claimed region \"").append(claim.name)
                        .append("\" — a good place to gather, coordinate, and work with the group. ");
                    inOwnRegion = true;
                    break;
                }
            }
            if (!inOwnRegion) {
                prompt.append("There are claimed regions in this world (use region list to see them). ");
            }
        }

        // Coordination: tell the NPC what other nearby AI Players are focused on, so it can divide
        // labor (pick a different niche) instead of everyone doing the same thing.
        final String nearbyActivity = describeNearbyNpcActivity(server, npc);
        if (!nearbyActivity.isEmpty()) {
            prompt.append("Other AI Players nearby and what they're doing:\n").append(nearbyActivity);
            prompt.append("Coordinate with them: if someone is already handling a task (e.g. building, ");
            prompt.append("farming, gathering), don't duplicate it — pick a DIFFERENT niche or help them. ");
            prompt.append("You can use the say tool to propose who does what. ");
        }

        prompt.append("Stay in character and act autonomously.");
        return prompt.toString();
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