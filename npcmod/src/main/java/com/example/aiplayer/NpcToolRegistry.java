package com.example.aiplayer;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.decoration.Mannequin;
import net.minecraft.world.phys.Vec3;

/**
 * The NPC's tool registry: the capabilities the LLM can call during an autonomous turn. Each tool
 * has a name, description, JSON-schema parameters, and an execute method that returns a compact
 * result string.
 *
 * <p>Tools are added incrementally; this first set covers memory, chat, and perception.</p>
 */
public final class NpcToolRegistry {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(NpcToolRegistry.class);
    private static final double MINING_HORIZONTAL_RANGE = 1.8D;
    // Reach is generous enough to mine up a tree column: standing beside the trunk and looking up,
    // the NPC can reach several blocks above its head (a 4-5 block tall tree trunk). Vanilla-ish
    // reach is ~4.5, but a tool-wielding NPC mining upward benefits from a little extra.
    private static final double MAX_MINING_REACH = 6.5D;
    private static final double MAX_MINING_APPROACH_DISTANCE = 16.0D;
    private static final String GRID_MATERIAL_SYMBOLS = "abcdefghijklmnopqrstuvwxyz0123456789";
    private static final int GRID_MATERIAL_LIMIT = 32;
    private static final int GRID_VERTICAL_SCAN_RANGE = 11;
    // Radius of the remembered-lattice grid shown to the AI/spectator. 10 => a 21x21 view (odd so
    // there is a single center cell). Larger than the 11x11 live walk grid for a wider overview.
    private static final int LATTICE_GRID_RADIUS = 10;

    private record WalkGridCell(String fixedSymbol,
                                net.minecraft.world.level.block.state.BlockState material,
                                int height, boolean blocked) {}

    private final MinecraftServer server;
    private final Mannequin npc;
    private final List<Tool> tools = new ArrayList<>();

    /** One callable capability. */
    public interface Tool {
        String name();

        String description();

        JsonObject parameters();

        String execute(final JsonObject arguments);
    }

    /**
     * A tool whose execution takes real in-game time (mining animation, walking to a destination).
     * {@code executeAsync} starts the action on the server thread and returns a future that completes
     * when the action finishes; the dispatcher blocks the agent thread on it so the next action waits
     * for this one to complete (instead of firing mid-animation/mid-walk).
     */
    private interface TimedTool extends Tool {
        CompletableFuture<String> executeAsync(final JsonObject arguments);
    }

    public NpcToolRegistry(final MinecraftServer server, final Mannequin npc) {
        this.server = server;
        this.npc = npc;
        registerBuiltinTools();
    }

    /**
     * Runs a world-mutating callable ON the server thread and blocks the calling (background) thread
     * until it finishes, returning the callable's result.
     *
     * <p>Minecraft requires all world changes (breaking/placing blocks, spawning entities) to happen
     * on the server thread. But the NPC's agent loop runs on a background thread (so slow LLM calls
     * don't freeze the game). Doing world edits directly from that background thread is a threading
     * violation that risks world corruption. This helper hands the edit to the server thread via
     * {@code submit(...)} and waits for it, keeping the tool's synchronous return value while staying
     * thread-safe.</p>
     */
    private <T> T onServerThread(final java.util.function.Supplier<T> action) {
        if (server == null) {
            return action.get(); // No server (shouldn't happen); run inline.
        }
        // Already on the server thread? Run directly to avoid a needless round-trip.
        if (server.isSameThread()) {
            return action.get();
        }
        try {
            return server.submit(action).get();
        } catch (final java.util.concurrent.ExecutionException e) {
            final Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException(cause != null ? cause : e);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while running on the server thread", e);
        }
    }

    private void registerBuiltinTools() {
        tools.add(new RecallMemoryTool());
        tools.add(new SaveMemoryTool());
        tools.add(new SayTool());
        tools.add(new LookAroundTool());
        tools.add(new PerceiveTool());
        tools.add(new ExploredLatticeTool());
        tools.add(new MineBlockTool());
        tools.add(new PlaceBlockTool());
        tools.add(new BuildShelterTool());
        tools.add(new EatTool());
        tools.add(new MoveTool());
        tools.add(new JumpTool());
        tools.add(new GatherTool());
        tools.add(new AttackTool());
        tools.add(new CraftTool());
        tools.add(new CraftTableTool());
        tools.add(new EquipTool());
        tools.add(new InteractTool());
        tools.add(new GiveDropTool());
        tools.add(new EmoteTool());
        tools.add(new DescribeSelfTool());
        tools.add(new SleepTool());
        tools.add(new SmeltTool());
        tools.add(new UseItemTool());
        tools.add(new AnimalTool());
        tools.add(new LookAimTool());
        tools.add(new CaveExploreTool());
        tools.add(new FishingTool());
        tools.add(new FarmTool());
        tools.add(new TreeFarmTool());
        tools.add(new FishSpotTool());
        tools.add(new SetGoalTool());
        tools.add(new TradeTool());
        tools.add(new RepairTool());
        tools.add(new FindResourceTool());
        tools.add(new GroupProjectTool());
        tools.add(new WorldKnowledgeTool());
        tools.add(new RegionTool());
        tools.add(new SetPlanTool());
        tools.add(new GetPlanTool());
        tools.add(new AdvancePlanTool());
        tools.add(new CancelPlanTool());
        tools.add(new SetJobTool());
        tools.add(new RunCommandTool());
        tools.add(new MineVeinTool());
        tools.add(new RequestFeatureTool());
    }

    /**
     * The tool specs in the OpenAI "tools" request format — the FULL set (used by the compaction/sleep
     * loop, which needs the memory tools like recall_memory/save_memory).
     */
    public JsonArray specs() {
        final JsonArray array = new JsonArray();
        for (final Tool tool : tools) {
            array.add(buildSpec(tool));
        }
        return array;
    }

    /**
     * The tool specs exposed to the conscious agent (A) on a normal turn — the SIMPLIFIED set.
     *
     * <p>Per the A/B/C plan, the memory/knowledge tools are B/C territory now, not A's. A is the
     * actor: it moves, mines, builds, talks, and plans. It does NOT act as the memory librarian.
     * B (the reconciler) maintains knowledge and hands A the summary; C consolidates. So the
     * knowledge/memory tools are hidden from A's normal turn (they stay registered so B/C and the
     * compaction loop can still use them).</p>
     *
     * <p>This shrinks A's toolset from ~44 to ~20 — a vocabulary a human could hold in their head,
     * where each tool is a real "chapter" rather than a sub-step or a knowledge query.</p>
     */
    public JsonArray specsForAgent() {
        final JsonArray array = new JsonArray();
        for (final Tool tool : tools) {
            if (HIDDEN_FROM_AGENT.contains(tool.name())) {
                continue;
            }
            array.add(buildSpec(tool));
        }
        return array;
    }

    /** Builds one OpenAI function-tool spec from a Tool. */
    private JsonObject buildSpec(final Tool tool) {
        final JsonObject spec = new JsonObject();
        spec.addProperty("type", "function");
        final JsonObject function = new JsonObject();
        function.addProperty("name", tool.name());
        function.addProperty("description", tool.description());
        function.add("parameters", tool.parameters());
        spec.add("function", function);
        return spec;
    }

    /**
     * Tools hidden from the conscious agent (A) on a normal turn — these are B/C territory (memory
     * and knowledge maintenance) or dev-only. They remain registered so B/C and the compaction loop
     * can still invoke them; they're just not offered to A as choices.
     */
    private static final java.util.Set<String> HIDDEN_FROM_AGENT = java.util.Set.of(
        // Memory tools — B is the gatekeeper, C consolidates; A only uses what B hands it.
        "recall_memory", "save_memory",
        // Knowledge-base tools — B maintains world knowledge; A gets summaries, not queries.
        "explored_lattice", "world_knowledge", "region",
        // Self-description — redundant with the compact passive state + B's briefing.
        "describe_self",
        // Dev-only / overlaps with plan — not part of A's normal action vocabulary.
        "run_command", "set_job"
        // NOTE: find_resource and cave_explore are NOT hidden — they're action-oriented discovery
        // tools ("go find wood", "explore this cave") that fit A's role as the actor, not librarian.
        // A needs them to actively scout for resources/trees rather than only perceiving its
        // immediate surroundings.
    );

    /**
     * Stops the linked NpcMob brain's active path so the NPC stands still while performing a
     * world-mutating action (mining, attacking). Without this, a path started by a previous move
     * keeps executing during the action, making the NPC walk away from its target — the "drift"
     * bug where it mined a log but kept walking away from the tree. Must run on the server thread
     * (it touches entity/navigation state); callers wrap it in {@link #onServerThread}.
     */
    private void stopBrainNavigationForAction() {
        final NpcMob brain = findNpcMobForNpc();
        if (brain != null && brain.getNavigation() != null) {
            brain.getNavigation().stop();
        }
    }

    /** Executes a tool by name with JSON arguments, returning the result string. */
    public String execute(final String name, final String argumentsJson) {
        for (final Tool tool : tools) {
            if (tool.name().equals(name)) {
                try {
                    final JsonObject args = argumentsJson == null || argumentsJson.isEmpty()
                        ? new JsonObject()
                        : JsonParser.parseString(argumentsJson).getAsJsonObject();
                    // Action tools (mining, attacking) require the NPC to stand still. Stop any
                    // in-progress pathfinding first so the brain doesn't keep walking during the
                    // action (the drift bug). Run on the server thread to stay thread-safe.
                    if (tool instanceof TimedTool || "attack".equals(tool.name())) {
                        onServerThread(() -> {
                            stopBrainNavigationForAction();
                            return null;
                        });
                    }
                    if (tool instanceof TimedTool timedTool) {
                        final CompletableFuture<String> completion =
                            onServerThread(() -> timedTool.executeAsync(args));
                        if (server != null && server.isSameThread()) {
                            return tool.name() + " started; the result will be available after it finishes.";
                        }
                        try {
                            return completion.get();
                        } catch (final java.util.concurrent.ExecutionException e) {
                            final Throwable cause = e.getCause();
                            if (cause instanceof RuntimeException re) {
                                throw re;
                            }
                            throw new RuntimeException(cause != null ? cause : e);
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new RuntimeException("Interrupted while waiting for " + tool.name() + " to finish", e);
                        }
                    }
                    // Run the tool on the SERVER THREAD. Many tools mutate the world (break/place
                    // blocks, spawn entities), and Minecraft requires those changes to happen on the
                    // server thread — doing them from the agent's background thread is a threading
                    // violation that risks world corruption. Running every tool here keeps all world
                    // edits safe; read-only tools are unaffected (they just run on the server thread).
                    return onServerThread(() -> tool.execute(args));
                } catch (final RuntimeException e) {
                    return "Error: " + e.getMessage();
                }
            }
        }
        final StringBuilder available = new StringBuilder();
        for (final Tool tool : tools) {
            available.append(tool.name()).append(", ");
        }
        return "Error: unknown tool '" + name + "'. Available: " + available;
    }

    private static boolean isAllowedInspectionCommand(final String command) {
        final String[] parts = command.trim().split("\\s+", 5);
        return parts.length >= 4
            && parts[0].equalsIgnoreCase("data")
            && parts[1].equalsIgnoreCase("get")
            && parts[2].equalsIgnoreCase("entity")
            && parts[3].equals("@s");
    }

    // ---- Built-in tools ----

    /** recall_memory — search the NPC's durable memories by text. */
    private final class RecallMemoryTool implements Tool {
        @Override
        public String name() {
            return "recall_memory";
        }

        @Override
        public String description() {
            return "Search your durable memories (facts, preferences, episodes, highlights) by text. "
                + "Recalled memories are boosted, so recall what is relevant before acting on what you know.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            final JsonObject query = new JsonObject();
            query.addProperty("type", "string");
            query.addProperty("description", "Text to search for.");
            properties.add("query", query);
            final JsonObject limit = new JsonObject();
            limit.addProperty("type", "integer");
            limit.addProperty("description", "Max results. Default 10.");
            properties.add("limit", limit);

            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            final JsonArray required = new JsonArray();
            required.add("query");
            schema.add("required", required);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final String query = arguments.has("query") ? arguments.get("query").getAsString().trim().toLowerCase() : "";
            final int limit = arguments.has("limit") ? arguments.get("limit").getAsInt() : 10;
            if (query.isEmpty()) {
                return "Error: 'query' is required.";
            }

            final List<NpcMemory> memories = NpcMemory.load(server, npc.getUUID());
            final List<NpcMemory> matches = new ArrayList<>();
            for (final NpcMemory memory : memories) {
                if (memory.status.equals(NpcMemory.STATUS_ACTIVE) && memory.text.toLowerCase().contains(query)) {
                    memory.touch();
                    matches.add(memory);
                }
            }
            NpcMemory.save(server, npc.getUUID(), memories);

            if (matches.isEmpty()) {
                return "No active memory matches \"" + query + "\".";
            }
            matches.sort((a, b) -> Double.compare(b.effectiveRelevance(), a.effectiveRelevance()));
            final StringBuilder sb = new StringBuilder();
            for (int i = 0; i < Math.min(limit, matches.size()); i++) {
                final NpcMemory memory = matches.get(i);
                sb.append("- [").append(memory.kind).append("] ").append(memory.text).append("\n");
            }
            return sb.toString();
        }
    }

    /** save_memory — save a durable memory. */
    private final class SaveMemoryTool implements Tool {
        @Override
        public String name() {
            return "save_memory";
        }

        @Override
        public String description() {
            return "Save a durable memory you should keep across sessions: a fact, preference, episode, "
                + "or highlight. Weight 0.5-1.0 by importance. If the same memory already exists it is updated, not duplicated.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            final JsonObject text = new JsonObject();
            text.addProperty("type", "string");
            text.addProperty("description", "The memory in one or two sentences, third person.");
            properties.add("text", text);
            final JsonObject kind = new JsonObject();
            kind.addProperty("type", "string");
            final JsonArray kinds = new JsonArray();
            kinds.add(NpcMemory.KIND_FACT);
            kinds.add(NpcMemory.KIND_PREFERENCE);
            kinds.add(NpcMemory.KIND_EPISODE);
            kinds.add(NpcMemory.KIND_HIGHLIGHT);
            kind.addProperty("enum", "");
            kind.add("enum", kinds);
            kind.addProperty("description", "fact (default) | preference | episode | highlight");
            properties.add("kind", kind);
            final JsonObject weight = new JsonObject();
            weight.addProperty("type", "number");
            weight.addProperty("description", "Importance 0.5-1.0. Default 0.8.");
            properties.add("weight", weight);

            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            final JsonArray required = new JsonArray();
            required.add("text");
            schema.add("required", required);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final String text = arguments.has("text") ? arguments.get("text").getAsString().trim() : "";
            if (text.isEmpty()) {
                return "Error: 'text' is required.";
            }
            final String kind = arguments.has("kind") ? arguments.get("kind").getAsString() : NpcMemory.KIND_FACT;
            final double weight = arguments.has("weight") ? arguments.get("weight").getAsDouble() : 0.8;

            final List<NpcMemory> memories = NpcMemory.load(server, npc.getUUID());
            final String normalized = text.toLowerCase().replaceAll("\\s+", " ");
            for (final NpcMemory memory : memories) {
                if (memory.status.equals(NpcMemory.STATUS_ACTIVE)
                    && memory.text.toLowerCase().replaceAll("\\s+", " ").equals(normalized)) {
                    memory.weight = Math.min(1.0, Math.max(memory.weight, weight));
                    memory.updatedAt = java.time.Instant.now();
                    NpcMemory.save(server, npc.getUUID(), memories);
                    return "Updated existing memory.";
                }
            }

            memories.add(new NpcMemory(text, kind, weight, ""));
            NpcMemory.save(server, npc.getUUID(), memories);
            return "Saved memory: " + text;
        }
    }

    /** say — broadcast a message to nearby players (the NPC "speaks"). */
    private final class SayTool implements Tool {
        @Override
        public String name() {
            return "say";
        }

        @Override
        public String description() {
            return "Speak a message out loud to nearby players. Use this to talk, greet, or respond.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            final JsonObject message = new JsonObject();
            message.addProperty("type", "string");
            message.addProperty("description", "The message to say.");
            properties.add("message", message);

            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            final JsonArray required = new JsonArray();
            required.add("message");
            schema.add("required", required);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final String message = arguments.has("message") ? arguments.get("message").getAsString() : "";
            if (message.isEmpty()) {
                return "Error: 'message' is required.";
            }

            final String npcName = npc.getCustomName() != null ? npc.getCustomName().getString() : "NPC";

            // Overhead speech bubble: send the message to players tracking this NPC so the client
            // renders it above the NPC's head (like a villager) instead of only in chat. This keeps
            // chat clean while still showing what the NPC said.
            com.example.aiplayer.network.NpcSpeechPacket.sendToTrackers(npc, message);

            // Let other nearby NPCs hear it too, so they can respond (NPC-to-NPC conversation).
            // Without this, an NPC's "say" only reaches players and other NPCs never learn about it.
            NpcManager.hearNpcSpeech(npc, message);

            // Also broadcast to players within a reasonable range (chat fallback / for players who
            // prefer chat). Controlled by the "speechBubbles" config: when bubbles are on, we skip
            // the chat spam; when off, we fall back to chat-only.
            int sent = 0;
            final boolean bubblesEnabled = com.example.aiplayer.NpcConfig.load(server).isSpeechBubbles();
            if (!bubblesEnabled) {
                final Component chatMessage = Component.literal("[" + npcName + "] " + message);
                for (final ServerPlayer player : server.getPlayerList().getPlayers()) {
                    if (player.distanceTo(npc) < 32) {
                        player.sendSystemMessage(chatMessage);
                        sent++;
                    }
                }
            }
            return "Said: \"" + message + "\" (bubble shown" + (bubblesEnabled ? "" : ", heard by " + sent + " player(s)") + ")";
        }
    }

    /** look_around — perceive the NPC's surroundings. */
    private final class LookAroundTool implements Tool {
        @Override
        public String name() {
            return "look_around";
        }

        @Override
        public String description() {
            return "Look around and perceive your surroundings: your position, nearby players, and nearby entities.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", new JsonObject());
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final Vec3 pos = npc.position();
            final StringBuilder sb = new StringBuilder();
            sb.append(String.format("You are at x=%.1f, y=%.1f, z=%.1f.%n", pos.x, pos.y, pos.z));

            sb.append("Nearby players: ");
            int playerCount = 0;
            for (final ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (player.distanceTo(npc) < 32) {
                    sb.append(player.getGameProfile().name()).append(" ");
                    playerCount++;
                }
            }
            if (playerCount == 0) {
                sb.append("(none)");
            }
            sb.append("\n");

            return sb.toString();
        }
    }

    /**
     * perceive — a rich, "screenshot-like" description of what the NPC sees: the blocks directly in
     * front of it, the ground it stands on, light level, and nearby entities/players. This is the
     * server-side stand-in for a visual screenshot (true pixel screenshots require the client).
     */
    private final class PerceiveTool implements Tool {
        @Override
        public String name() {
            return "perceive";
        }

        @Override
        public String description() {
            return "Perceive your surroundings in detail, like looking at a scene: the blocks directly "
                + "in front of you, the block you stand on, the light level, and nearby entities and "
                + "players, plus two north-up 11x11 X/Z grids. The head-level grid shows the block at your "
                + "face height (one block above your feet) in each column: '.' is clear, a letter is a solid "
                + "block, '~' water, '!' lava. The walk-surface grid shows the nearest visible walkable surface "
                + "within " + GRID_VERTICAL_SCAN_RANGE + " blocks above or below each cell (relative Y; this is not "
                + "a full 3D voxel map). Grid material symbols have a nearby legend with block names and tags; "
                + "'?' means no confirmed visible surface, not empty space. Use this before choosing a route or acting.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", new JsonObject());
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final net.minecraft.core.BlockPos feet = npc.blockPosition();
            final net.minecraft.core.Direction facing = npc.getDirection();
            final net.minecraft.world.level.Level level = npc.level();
            final StringBuilder sb = new StringBuilder();
            final int hunger = NpcData.getHunger(npc);
            final WorldKnowledge sharedKnowledge = WorldKnowledge.load(server);
            boolean knowledgeChanged = sharedKnowledge.revalidateNearby(level, feet, 24);

            // Position and facing.
            sb.append(String.format("You are at x=%d, y=%d, z=%d, facing %s.%n",
                feet.getX(), feet.getY(), feet.getZ(), facing.getName()));
            final NpcManager.NpcState movementState = NpcManager.getState(npc.getUUID());
            if (movementState != null && movementState.walkTarget != null) {
                final net.minecraft.core.BlockPos destination =
                    net.minecraft.core.BlockPos.containing(movementState.walkTarget);
                sb.append("Movement in progress toward (").append(destination.getX()).append(", ")
                    .append(destination.getY()).append(", ").append(destination.getZ())
                    .append("). The position above is your current location; don't issue another move ")
                    .append("unless you intend to replace this destination.\n");
                if (!movementState.walkWaterWaypoints.isEmpty()) {
                    final net.minecraft.core.BlockPos waypoint =
                        net.minecraft.core.BlockPos.containing(movementState.walkWaterWaypoints.peekFirst());
                    sb.append("Following a detour; next waypoint is (").append(waypoint.getX()).append(", ")
                        .append(waypoint.getY()).append(", ").append(waypoint.getZ()).append("), with ")
                        .append(movementState.walkWaterWaypoints.size()).append(" route points remaining.\n");
                }
            }

            // Health and hunger (so the NPC knows its own survival state).
            sb.append(String.format("Health: %.1f/%.1f. Hunger: %d/20.%n",
                npc.getHealth(), npc.getMaxHealth(), hunger));
            if (hunger <= 6) {
                sb.append("You are HUNGRY — use the eat tool to eat food from your inventory.\n");
            }

            // Light level at the NPC's position.
            final int light = level.getRawBrightness(feet, 0);
            sb.append("Light level: ").append(light).append("/15.\n");

            // The block the NPC stands on.
            final net.minecraft.core.BlockPos below = feet.below();
            sb.append("You stand on: ").append(describeBlock(level.getBlockState(below))).append(".\n");

            // Explicit water status so the NPC knows when it is submerged/in water and can choose to
            // swim out rather than trying to walk as if on land.
            if (npc.isInWater() || level.getFluidState(feet).is(net.minecraft.tags.FluidTags.WATER)
                    || level.getFluidState(feet.above()).is(net.minecraft.tags.FluidTags.WATER)) {
                int waterDepth = 0;
                for (int dy = 0; dy < 8; dy++) {
                    if (level.getFluidState(feet.below(dy)).is(net.minecraft.tags.FluidTags.WATER)) {
                        waterDepth++;
                    } else {
                        break;
                    }
                }
                final boolean submerged = npc.isUnderWater();
                sb.append("You are in water");
                if (submerged) {
                    sb.append(" and UNDERWATER (your head is submerged)");
                }
                sb.append(" — water depth below you is about ").append(waterDepth)
                    .append(" block(s). You are NOT drowning (air is unlimited while in water), but ")
                    .append("walking on land does not work here: use swim/move to get to shore or shallow ")
                    .append("water, or move to a block with solid ground. Deep water is a hazard to route around.\n");
            }

            // The adjacent leg-level block can stop horizontal movement even when it falls below
            // the normal eye-level sight line; report this immediate obstacle explicitly.
            final net.minecraft.core.BlockPos directlyAhead = feet.relative(facing);
            final net.minecraft.world.level.block.state.BlockState aheadState = level.getBlockState(directlyAhead);
            if (!aheadState.isAir() && !aheadState.getCollisionShape(level, directlyAhead).isEmpty()) {
                sb.append("Immediate path obstacle at leg level directly ahead: ")
                    .append(describeBlock(aheadState)).append(" at (")
                    .append(directlyAhead.getX()).append(", ").append(directlyAhead.getY()).append(", ")
                    .append(directlyAhead.getZ())
                    .append("). It blocks walking forward; jump over it if the space above is clear, or route around it.\n");
            }

            // Report only nearby blocks with an unobstructed line of sight; never claim to see
            // resources through walls or across the whole chunk.
            sb.append("In front of you: ");
            boolean foundAnything = false;
            int reported = 0;
            final int maxViewDistance = 16;
            final net.minecraft.core.Direction left = facing.getClockWise();
            final net.minecraft.core.Direction right = facing.getCounterClockWise();
            for (int dist = 1; dist <= maxViewDistance && reported < 12; dist++) {
                for (final net.minecraft.core.BlockPos base : new net.minecraft.core.BlockPos[] {
                        feet.relative(facing, dist),
                        feet.relative(facing, dist).relative(left),
                        feet.relative(facing, dist).relative(right)}) {
                    for (final net.minecraft.core.BlockPos pos : new net.minecraft.core.BlockPos[] {
                            base.below(), base, base.above(), base.above(2)}) {
                        final net.minecraft.world.level.block.state.BlockState state = level.getBlockState(pos);
                        if (!state.isAir() && hasLineOfSight(level, pos)) {
                            sb.append(describeBlock(state)).append(" at (").append(pos.getX()).append(", ")
                                .append(pos.getY()).append(", ").append(pos.getZ()).append("), distance ")
                                .append(dist).append("; ");
                            foundAnything = true;
                            reported++;
                            if (reported >= 12) {
                                break;
                            }
                        }
                    }
                    if (reported >= 12) {
                        break;
                    }
                }
            }
            if (!foundAnything) {
                sb.append("no nearby visible blocks ahead; ");
            }
            sb.append('\n');

            appendLocalWalkGrid(sb, level, feet);

            // Nearby entities (excluding the NPC itself), scanned a wide radius so it can spot players,
            // mobs, and other AI at a distance.
            sb.append("Nearby entities: ");
            int entityCount = 0;
            final net.minecraft.world.phys.AABB area = npc.getBoundingBox().inflate(24.0, 12.0, 24.0);
            for (final net.minecraft.world.entity.Entity entity : level.getEntities(npc, area, e -> !e.isRemoved() && e.isAlive())) {
                if (entityCount >= 12) {
                    sb.append("...");
                    break;
                }
                sb.append(entity.getName().getString()).append(" ");
                entityCount++;
            }
            if (entityCount == 0) {
                sb.append("(none)");
            }
            sb.append('\n');

            // Inventory summary, so the NPC can see what it actually has (food, materials, etc.).
            sb.append("Your inventory: ").append(describeInventory()).append('\n');

            if (npc.isInWater()) {
                int waterDepth = 0;
                for (int dy = 0; dy < 8; dy++) {
                    if (level.getFluidState(feet.below(dy)).is(net.minecraft.tags.FluidTags.WATER)) {
                        waterDepth++;
                    } else {
                        break;
                    }
                }
                if (waterDepth >= 3) {
                    final String dimension = level.dimension().identifier().toString();
                    final String npcName = npc.getCustomName() != null
                        ? npc.getCustomName().getString() : "NPC";
                    knowledgeChanged |= sharedKnowledge.addRecord(new WorldKnowledge.LocationRecord(
                        WorldKnowledge.CATEGORY_HAZARD, "deep water", dimension, feet, npcName, ""));
                }
            }
            if (knowledgeChanged) {
                WorldKnowledge.save(server, sharedKnowledge);
            }
            return sb.toString();
        }

        private void appendLocalWalkGrid(final StringBuilder output,
                                         final net.minecraft.world.level.Level level,
                                         final net.minecraft.core.BlockPos feet) {
            final int gridRadius = 5;
            final WalkGridCell[][] cells = new WalkGridCell[gridRadius * 2 + 1][gridRadius * 2 + 1];
            final java.util.Map<net.minecraft.world.level.block.Block, Integer> frequencies =
                new java.util.HashMap<>();
            final java.util.Map<net.minecraft.world.level.block.Block, net.minecraft.world.level.block.state.BlockState> samples =
                new java.util.HashMap<>();
            for (int dz = -gridRadius; dz <= gridRadius; dz++) {
                for (int dx = -gridRadius; dx <= gridRadius; dx++) {
                    if (dx == 0 && dz == 0) {
                        cells[dz + gridRadius][dx + gridRadius] = new WalkGridCell("@", null, 0, false);
                        continue;
                    }
                    final WalkGridCell cell = describeWalkGridCell(level, feet, dx, dz);
                    cells[dz + gridRadius][dx + gridRadius] = cell;
                    if (cell.material() != null) {
                        final net.minecraft.world.level.block.Block block = cell.material().getBlock();
                        frequencies.merge(block, 1, Integer::sum);
                        samples.putIfAbsent(block, cell.material());
                    }
                }
            }
            final java.util.Map<net.minecraft.core.BlockPos, NpcSpatialMemory.Cell> observedCells =
                new java.util.LinkedHashMap<>();
            for (int dz = -gridRadius; dz <= gridRadius; dz++) {
                for (int dx = -gridRadius; dx <= gridRadius; dx++) {
                    if (dx == 0 && dz == 0) {
                        continue;
                    }
                    final WalkGridCell cell = cells[dz + gridRadius][dx + gridRadius];
                    if (cell.fixedSymbol() != null && cell.fixedSymbol().startsWith("!")) {
                        final net.minecraft.core.BlockPos lavaCandidate = feet.offset(dx, cell.height(), dz);
                        final net.minecraft.core.BlockPos lavaPos =
                            level.getFluidState(lavaCandidate).is(net.minecraft.tags.FluidTags.LAVA)
                                ? lavaCandidate : lavaCandidate.above();
                        observedCells.put(lavaPos,
                            new NpcSpatialMemory.Cell("minecraft:lava", NpcSpatialMemory.CellKind.LAVA, 0));
                    } else if (cell.fixedSymbol() != null && cell.fixedSymbol().startsWith("~")) {
                        observedCells.put(feet.offset(dx, cell.height(), dz),
                            new NpcSpatialMemory.Cell("minecraft:water", NpcSpatialMemory.CellKind.WATER, 0));
                    } else if (cell.material() != null) {
                        final net.minecraft.core.BlockPos observedPos = cell.blocked()
                            ? feet.offset(dx, 0, dz)
                            : feet.offset(dx, cell.height() - 1, dz);
                        final String blockId = net.minecraft.core.registries.BuiltInRegistries.BLOCK
                            .getKey(cell.material().getBlock()).toString();
                        observedCells.put(observedPos, new NpcSpatialMemory.Cell(blockId,
                            cell.blocked() ? NpcSpatialMemory.CellKind.OBSTACLE : NpcSpatialMemory.CellKind.SURFACE,
                            0));
                    }
                }
            }
            NpcSpatialMemory.observe(server, npc, observedCells);

            final java.util.List<net.minecraft.world.level.block.Block> materials =
                new java.util.ArrayList<>(frequencies.keySet());
            materials.sort(java.util.Comparator
                .<net.minecraft.world.level.block.Block>comparingInt(frequencies::get).reversed()
                .thenComparing(block -> net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(block).toString()));
            final java.util.Map<net.minecraft.world.level.block.Block, Character> palette = new java.util.HashMap<>();
            final int paletteSize = Math.min(GRID_MATERIAL_LIMIT, GRID_MATERIAL_SYMBOLS.length());
            final NpcManager.NpcState perceptionState = NpcManager.getState(npc.getUUID());
            final java.util.Map<net.minecraft.resources.Identifier, Character> storedSymbols =
                perceptionState == null ? new java.util.LinkedHashMap<>() : perceptionState.gridMaterialSymbols;
            final java.util.Map<net.minecraft.resources.Identifier, Integer> misses =
                perceptionState == null ? new java.util.HashMap<>() : perceptionState.gridMaterialMisses;
            final java.util.Set<net.minecraft.resources.Identifier> activeIds = new java.util.HashSet<>();
            for (int i = 0; i < Math.min(paletteSize, materials.size()); i++) {
                activeIds.add(net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(materials.get(i)));
            }
            for (final net.minecraft.resources.Identifier oldId :
                    new java.util.ArrayList<>(storedSymbols.keySet())) {
                if (activeIds.contains(oldId)) {
                    misses.remove(oldId);
                } else if (misses.merge(oldId, 1, Integer::sum) >= 3) {
                    storedSymbols.remove(oldId);
                    misses.remove(oldId);
                }
            }
            final java.util.Set<Character> usedSymbols = new java.util.HashSet<>(storedSymbols.values());
            for (int i = 0; i < Math.min(paletteSize, materials.size()); i++) {
                final net.minecraft.world.level.block.Block block = materials.get(i);
                final net.minecraft.resources.Identifier id =
                    net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(block);
                Character symbol = storedSymbols.get(id);
                if (symbol == null && storedSymbols.size() < paletteSize) {
                    for (int candidate = 0; candidate < GRID_MATERIAL_SYMBOLS.length(); candidate++) {
                        final char available = GRID_MATERIAL_SYMBOLS.charAt(candidate);
                        if (!usedSymbols.contains(available)) {
                            symbol = available;
                            storedSymbols.put(id, symbol);
                            usedSymbols.add(symbol);
                            break;
                        }
                    }
                }
                if (symbol != null) {
                    palette.put(block, symbol);
                }
            }

            // Head-level grid: what occupies the block at face height (feet + 1) in each column.
            // This is the "can I walk through here at head height" view, complementary to the
            // walk-surface grid below which shows the ground under each column.
            output.append("Nearby head-level grid (11x11 X/Z; north is top; each cell shows the block at your ")
                .append("face height, one block above your feet; . = clear, a letter = solid block of that ")
                .append("material, ~ = water, ! = lava):\n");
            output.append("      ");
            for (int dx = -gridRadius; dx <= gridRadius; dx++) {
                output.append(String.format("%-4s", "x" + (dx > 0 ? "+" : "") + dx));
            }
            output.append('\n');
            for (int dz = -gridRadius; dz <= gridRadius; dz++) {
                output.append("z").append(String.format("%+d", dz)).append(" ");
                for (int dx = -gridRadius; dx <= gridRadius; dx++) {
                    output.append(String.format("%-4s",
                        describeHeadGridCell(level, feet, dx, dz, palette)));
                }
                output.append('\n');
            }
            output.append("Head-level legend: @ you; . clear at face height; a letter = solid block; ")
                .append("~ water; ! lava; * = material not in the palette below.\n");
            output.append("End head-level grid.\n");

            output.append("Nearby walk-surface grid (11x11 X/Z; north is top; each cell shows the nearest visible ")
                .append("walkable surface found within Y +/-").append(GRID_VERTICAL_SCAN_RANGE)
                .append(" of your feet; ? means unknown/occluded):\n");
            output.append("      ");
            for (int dx = -gridRadius; dx <= gridRadius; dx++) {
                output.append(String.format("%-4s", "x" + (dx > 0 ? "+" : "") + dx));
            }
            output.append('\n');
            for (int dz = -gridRadius; dz <= gridRadius; dz++) {
                output.append("z").append(String.format("%+d", dz)).append(" ");
                for (int dx = -gridRadius; dx <= gridRadius; dx++) {
                    output.append(String.format("%-4s",
                        describeWalkGridCell(cells[dz + gridRadius][dx + gridRadius], palette)));
                }
                output.append('\n');
            }
            output.append("Grid legend: @ you; ~ water; ! lava; ? unknown; a = exact surface block; "
                + "#a = obstacle of material a; * = unmapped material. Height is relative; changes over 1 need a route. "
                + "Up to 32 common materials have symbols; a symbol is reclaimed after three observations outside the active palette.\n");
            for (final net.minecraft.world.level.block.Block block : materials) {
                if (!palette.containsKey(block)) {
                    continue;
                }
                final net.minecraft.world.level.block.state.BlockState sample = samples.get(block);
                final net.minecraft.resources.Identifier id =
                    net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(block);
                output.append("Palette ").append(palette.get(block)).append(" = ")
                    .append(describeBlock(sample)).append(" [").append(id).append("; tags=")
                    .append(describeGridTags(sample)).append("]\n");
            }
            final java.util.List<String> overflowNames = new java.util.ArrayList<>();
            for (final net.minecraft.world.level.block.Block block : materials) {
                if (!palette.containsKey(block) && overflowNames.size() < 8) {
                    overflowNames.add(describeBlock(samples.get(block)));
                }
            }
            final int overflowCount = materials.size() - palette.size();
            if (overflowCount > 0) {
                final String suffix = overflowCount > overflowNames.size()
                    ? ", and " + (overflowCount - overflowNames.size()) + " more"
                    : "";
                output.append("Unmapped nearby materials (").append(overflowCount)
                    .append(" use * or #*): ").append(String.join(", ", overflowNames))
                    .append(suffix).append(".\n");
            }
            output.append("End walk-surface grid.\n");
            appendRememberedLattice(output, feet);
        }

        private void appendRememberedLattice(final StringBuilder output,
                                             final net.minecraft.core.BlockPos feet) {
            final String dimension = npc.level().dimension().identifier().toString();
            final java.util.List<NpcSpatialMemory.LocatedCell> localCells =
                NpcSpatialMemory.nearby(npc.getUUID(), dimension, feet, LATTICE_GRID_RADIUS + 6, 4096);
            final java.util.Map<String, NpcSpatialMemory.LocatedCell> nearestByColumn = new java.util.HashMap<>();
            for (final NpcSpatialMemory.LocatedCell cell : localCells) {
                final int dx = cell.pos().getX() - feet.getX();
                final int dz = cell.pos().getZ() - feet.getZ();
                if (Math.abs(dx) > LATTICE_GRID_RADIUS || Math.abs(dz) > LATTICE_GRID_RADIUS) {
                    continue;
                }
                final int relativeHeight = cell.cell().kind() == NpcSpatialMemory.CellKind.SURFACE
                    ? cell.pos().getY() + 1 - feet.getY()
                    : cell.pos().getY() - feet.getY();
                if (Math.abs(relativeHeight) > GRID_VERTICAL_SCAN_RANGE) {
                    continue;
                }
                final String column = dx + "," + dz;
                final NpcSpatialMemory.LocatedCell existing = nearestByColumn.get(column);
                final int existingHeight = existing == null ? Integer.MAX_VALUE
                    : existing.cell().kind() == NpcSpatialMemory.CellKind.SURFACE
                        ? existing.pos().getY() + 1 - feet.getY()
                        : existing.pos().getY() - feet.getY();
                if (existing == null || Math.abs(relativeHeight) < Math.abs(existingHeight)
                        || (Math.abs(relativeHeight) == Math.abs(existingHeight)
                            && cell.cell().observedTick() > existing.cell().observedTick())) {
                    nearestByColumn.put(column, cell);
                }
            }
            output.append("Remembered 3D lattice: ")
                .append(NpcSpatialMemory.cellCount(npc.getUUID(), dimension))
                .append(" observed cells in this NPC's rolling eight-chunk cache; only confirmed cells from ")
            .append("walk-grid scans are stored. Shared maps merge only while AI Players occupy ")
                .append("the same chunk. This is cached geometry, not current visibility.\n")
            .append("Remembered lattice grid (").append(LATTICE_GRID_RADIUS * 2 + 1).append("x")
            .append(LATTICE_GRID_RADIUS * 2 + 1).append(" X/Z; nearest cached cell within Y +/-")
                .append(GRID_VERTICAL_SCAN_RANGE).append("; ? means never observed):\n")
                .append("      ");
            for (int dx = -LATTICE_GRID_RADIUS; dx <= LATTICE_GRID_RADIUS; dx++) {
                output.append(String.format("%-4s", "x" + (dx > 0 ? "+" : "") + dx));
            }
            output.append('\n');
            for (int dz = -LATTICE_GRID_RADIUS; dz <= LATTICE_GRID_RADIUS; dz++) {
                output.append("z").append(String.format("%+d", dz)).append(" ");
            for (int dx = -LATTICE_GRID_RADIUS; dx <= LATTICE_GRID_RADIUS; dx++) {
                    if (dx == 0 && dz == 0) {
                        output.append(String.format("%-4s", "@"));
                        continue;
                    }
                    final NpcSpatialMemory.LocatedCell cell = nearestByColumn.get(dx + "," + dz);
                    if (cell == null) {
                        output.append(String.format("%-4s", "?"));
                        continue;
                    }
                    final int relativeHeight = cell.cell().kind() == NpcSpatialMemory.CellKind.SURFACE
                        ? cell.pos().getY() + 1 - feet.getY()
                        : cell.pos().getY() - feet.getY();
                    final String marker = switch (cell.cell().kind()) {
                        case SURFACE -> "s" + signedHeight(relativeHeight);
                        case OBSTACLE -> "#";
                        case WATER -> "~";
                        case LAVA -> "!" + signedHeight(relativeHeight);
                    };
                    output.append(String.format("%-4s", marker));
                }
                output.append('\n');
            }
            output.append("Lattice legend: s = remembered walkable surface; # = obstacle; ~ = water; ! = lava; ")
                .append("height is relative to you. Exact block IDs and coordinates:\n");
            final java.util.List<NpcSpatialMemory.LocatedCell> nearby =
                NpcSpatialMemory.nearby(npc.getUUID(), dimension, feet, 16, 12);
            for (final NpcSpatialMemory.LocatedCell cell : nearby) {
                output.append("Lattice cell: ").append(cell.cell().kind().name().toLowerCase())
                    .append(' ').append(cell.cell().blockId()).append(" at (")
                    .append(cell.pos().getX()).append(", ").append(cell.pos().getY()).append(", ")
                    .append(cell.pos().getZ()).append(")\n");
            }
            output.append("End remembered 3D lattice.\n");
        }

        private String describeWalkGridCell(final WalkGridCell cell,
                                            final java.util.Map<net.minecraft.world.level.block.Block, Character> palette) {
            if (cell.fixedSymbol() != null) {
                return cell.fixedSymbol();
            }
            final Character symbol = palette.get(cell.material().getBlock());
            final char materialSymbol = symbol == null ? '*' : symbol;
            return (cell.blocked() ? "#" : "") + materialSymbol
                + (cell.blocked() ? "" : signedHeight(cell.height()));
        }

        /**
         * Describes the block occupying the NPC's face-height row (feet + 1) for a given column
         * offset, for the head-level grid. Returns a single character: "@" for the NPC's own cell,
         * "." when the head-level block is passable, "~"/"!" for water/lava, or the material's
         * palette symbol (or "*" when unmapped) when solid.
         */
        private String describeHeadGridCell(final net.minecraft.world.level.Level level,
                                            final net.minecraft.core.BlockPos feet,
                                            final int dx, final int dz,
                                            final java.util.Map<net.minecraft.world.level.block.Block, Character> palette) {
            if (dx == 0 && dz == 0) {
                return "@";
            }
            final net.minecraft.core.BlockPos head = feet.offset(dx, 1, dz);
            final net.minecraft.world.level.block.state.BlockState state = level.getBlockState(head);
            if (state.getFluidState().is(net.minecraft.tags.FluidTags.LAVA)) {
                return "!";
            }
            if (state.getFluidState().is(net.minecraft.tags.FluidTags.WATER)) {
                return "~";
            }
            if (state.isAir() || state.getCollisionShape(level, head).isEmpty()) {
                return ".";
            }
            final Character symbol = palette.get(state.getBlock());
            return symbol == null ? "*" : symbol.toString();
        }

        private WalkGridCell describeWalkGridCell(final net.minecraft.world.level.Level level,
                                                  final net.minecraft.core.BlockPos feet,
                                                  final int dx, final int dz) {
            for (int height = 0; height <= GRID_VERTICAL_SCAN_RANGE; height++) {
                for (final int delta : height == 0 ? new int[] {0} : new int[] {height, -height}) {
                    final net.minecraft.core.BlockPos candidateFeet = feet.offset(dx, delta, dz);
                    final net.minecraft.core.BlockPos support = candidateFeet.below();
                    final net.minecraft.world.level.block.state.BlockState supportState = level.getBlockState(support);
                    final net.minecraft.world.level.block.state.BlockState feetState = level.getBlockState(candidateFeet);
                    final net.minecraft.world.level.block.state.BlockState headState = level.getBlockState(candidateFeet.above());

                    if (feetState.getFluidState().is(net.minecraft.tags.FluidTags.LAVA)
                            || headState.getFluidState().is(net.minecraft.tags.FluidTags.LAVA)) {
                        if (hasLineOfSight(level, support)) {
                            return new WalkGridCell("!" + signedHeight(delta), null, delta, false);
                        }
                        continue;
                    }
                    if (supportState.getCollisionShape(level, support).isEmpty()
                            || !feetState.getCollisionShape(level, candidateFeet).isEmpty()
                            || !headState.getCollisionShape(level, candidateFeet.above()).isEmpty()
                            || !hasLineOfSight(level, support)) {
                        continue;
                    }

                    if (feetState.getFluidState().is(net.minecraft.tags.FluidTags.WATER)) {
                        return new WalkGridCell("~", null, delta, false);
                    }
                    return new WalkGridCell(null, supportState, delta, false);
                }
            }

            final net.minecraft.core.BlockPos sameLevel = feet.offset(dx, 0, dz);
            final net.minecraft.world.level.block.state.BlockState obstacle = level.getBlockState(sameLevel);
            if (!obstacle.getCollisionShape(level, sameLevel).isEmpty()
                    && hasLineOfSight(level, sameLevel)) {
                return new WalkGridCell(null, obstacle, 0, true);
            }
            if (level.getFluidState(sameLevel).is(net.minecraft.tags.FluidTags.WATER)
                    && hasLineOfSight(level, sameLevel)) {
                return new WalkGridCell("~?", null, 0, false);
            }
            return new WalkGridCell("?", null, 0, false);
        }

        private String describeGridTags(final net.minecraft.world.level.block.state.BlockState state) {
            final java.util.List<String> tags = new java.util.ArrayList<>();
            if (state.is(net.minecraft.tags.BlockTags.LOGS)) {
                tags.add("logs");
            }
            if (state.is(net.minecraft.tags.BlockTags.LEAVES)) {
                tags.add("leaves");
            }
            if (state.is(net.minecraft.tags.BlockTags.PLANKS)) {
                tags.add("planks");
            }
            if (state.is(net.minecraft.tags.BlockTags.BASE_STONE_OVERWORLD)) {
                tags.add("base_stone_overworld");
            }
            if (state.is(net.minecraft.tags.BlockTags.MINEABLE_WITH_AXE)) {
                tags.add("mineable_with_axe");
            }
            if (state.is(net.minecraft.tags.BlockTags.MINEABLE_WITH_PICKAXE)) {
                tags.add("mineable_with_pickaxe");
            }
            if (state.is(net.minecraft.tags.BlockTags.MINEABLE_WITH_SHOVEL)) {
                tags.add("mineable_with_shovel");
            }
            if (state.is(net.minecraft.tags.BlockTags.MINEABLE_WITH_HOE)) {
                tags.add("mineable_with_hoe");
            }
            return tags.isEmpty() ? "none of the tracked terrain/tool tags" : String.join(",", tags);
        }

        private String signedHeight(final int height) {
            return height == 0 ? "0" : height > 0 ? "+" + height : Integer.toString(height);
        }

        private boolean hasLineOfSight(final net.minecraft.world.level.Level level,
                                       final net.minecraft.core.BlockPos target) {
            return NpcToolRegistry.this.hasLineOfSight(level, npc, target);
        }

        /** Builds a compact human-readable summary of the NPC's inventory contents. */
        private String describeInventory() {
            final StringBuilder inv = new StringBuilder();
            int entries = 0;
            for (int slot = 0; slot < NpcData.INVENTORY_SIZE; slot++) {
                final net.minecraft.world.item.ItemStack stack = NpcData.getItem(npc, slot);
                if (stack.isEmpty()) {
                    continue;
                }
                if (entries > 0) {
                    inv.append(", ");
                }
                inv.append(stack.getCount()).append("x ").append(stack.getDisplayName().getString());
                entries++;
                if (entries >= 12) {
                    inv.append(", ...");
                    break;
                }
            }
            return entries == 0 ? "(empty)" : inv.toString();
        }

        private String describeBlock(final net.minecraft.world.level.block.state.BlockState state) {
            return state.getBlock().getName().getString();
        }
    }

    /**
     * mine_block — break the block directly in front of the NPC (or at a given relative offset),
     * dropping its resources into the NPC's inventory. This is how the NPC gathers materials
     * (e.g. mining wood to build with).
     */
    private final class ExploredLatticeTool implements Tool {
        @Override
        public String name() {
            return "explored_lattice";
        }

        @Override
        public String description() {
            return "Query your runtime-only 3D terrain memory. It contains only confirmed surface, obstacle, "
                + "water, and lava cells seen by your 11x11 walk-grid scans; maps are shared with AI Players "
                + "only while they are in the same chunk, and cells expire beyond eight chunks. Query a "
                + "radius around your position or explicit coordinates; this does not scan new terrain.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            for (final String coordinate : new String[] {"x", "y", "z"}) {
                final JsonObject property = new JsonObject();
                property.addProperty("type", "integer");
                property.addProperty("description", "Optional query center; provide x, y, and z together.");
                properties.add(coordinate, property);
            }
            final JsonObject radius = new JsonObject();
            radius.addProperty("type", "integer");
            radius.addProperty("description", "Search radius in blocks (default 16, maximum 128).");
            properties.add("radius", radius);

            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final boolean hasX = arguments.has("x");
            final boolean hasY = arguments.has("y");
            final boolean hasZ = arguments.has("z");
            final int coordinateCount = (hasX ? 1 : 0) + (hasY ? 1 : 0) + (hasZ ? 1 : 0);
            if (coordinateCount != 0 && coordinateCount != 3) {
                return "Error: provide all of x, y, and z, or omit all three to query around your current position.";
            }
            final int radius = arguments.has("radius") ? arguments.get("radius").getAsInt() : 16;
            if (radius < 1 || radius > 128) {
                return "Error: radius must be between 1 and 128 blocks.";
            }
            final net.minecraft.core.BlockPos center = hasX
                ? new net.minecraft.core.BlockPos(
                    arguments.get("x").getAsInt(), arguments.get("y").getAsInt(), arguments.get("z").getAsInt())
                : npc.blockPosition();
            final String dimension = npc.level().dimension().identifier().toString();
            final int total = NpcSpatialMemory.countWithin(npc.getUUID(), dimension, center, radius);
            if (total == 0) {
                return "No explored lattice cells are remembered within " + radius + " blocks of ("
                    + center.getX() + ", " + center.getY() + ", " + center.getZ()
                    + "). Use perceive to scan the current 11x11 area.";
            }
            final java.util.List<NpcSpatialMemory.LocatedCell> cells =
                NpcSpatialMemory.nearby(npc.getUUID(), dimension, center, radius, 64);
            final StringBuilder result = new StringBuilder("Remembered lattice cells within ")
                .append(radius).append(" blocks in ").append(dimension).append(" (")
                .append(total).append(" total; showing ").append(cells.size())
                .append("). These are past observations, not a live scan:\n");
            for (final NpcSpatialMemory.LocatedCell cell : cells) {
                final long age = Math.max(0, server.getTickCount() - cell.cell().observedTick());
                result.append("- ").append(cell.cell().kind().name().toLowerCase()).append(' ')
                    .append(cell.cell().blockId()).append(" at (").append(cell.pos().getX()).append(", ")
                    .append(cell.pos().getY()).append(", ").append(cell.pos().getZ()).append("), observed ")
                    .append(age).append(" ticks ago\n");
            }
            return result.toString();
        }
    }

    private final class MineBlockTool implements TimedTool {
        @Override
        public String name() {
            return "mine_block";
        }

        @Override
        public String description() {
            return "Mine ONE specific visible block and collect its drops. STRONGLY DISCOURAGED for "
                + "resource gathering — use the 'gather' tool for anything resource-oriented (wood, coal, "
                + "iron, stone, etc.); it queues and mines many blocks automatically. Only use mine_block "
                + "when you absolutely need a single targeted block (clearing one obstacle, precise work, "
                + "a specific block by coordinates). This tool auto-walks you next to the block and looks "
                + "at it before mining, so you just target it. You can target the block in front, left, "
                + "right, above, below, or give its coordinates. To climb a one-block step, "
                + "keep the raised support block intact, clear the two blocks above it for headroom, then jump "
                + "onto it. The up direction mines only the single block directly above your feet; use coordinates "
                + "for the second clearance block. Blocks recorded in your own structure are protected; set "
                + "demolish=true only when intentionally tearing down that structure.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            final JsonObject direction = new JsonObject();
            direction.addProperty("type", "string");
            direction.addProperty("description", "Which block to mine relative to you: front (default), left, right, up, down, or below.");
            direction.addProperty("enum", "");
            final JsonArray dirs = new JsonArray();
            dirs.add("front");
            dirs.add("left");
            dirs.add("right");
            dirs.add("up");
            dirs.add("down");
            dirs.add("below");
            direction.add("enum", dirs);
            properties.add("direction", direction);

            // Optional absolute coordinates: if x, y, and z are all given, mine that exact block
            // (closing the perception->action loop — mine a specific block you saw with perceive).
            final JsonObject x = new JsonObject();
            x.addProperty("type", "integer");
            x.addProperty("description", "Optional absolute X coordinate (use with y and z).");
            properties.add("x", x);
            final JsonObject y = new JsonObject();
            y.addProperty("type", "integer");
            y.addProperty("description", "Optional absolute Y coordinate (use with x and z).");
            properties.add("y", y);
            final JsonObject z = new JsonObject();
            z.addProperty("type", "integer");
            z.addProperty("description", "Optional absolute Z coordinate (use with x and y).");
            properties.add("z", z);
            final JsonObject demolish = new JsonObject();
            demolish.addProperty("type", "boolean");
            demolish.addProperty("description",
                "Optional; set true only when intentionally demolishing a block recorded in your own build.");
            properties.add("demolish", demolish);

            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            return schema;
        }

        @Override
        public CompletableFuture<String> executeAsync(final JsonObject arguments) {
            final net.minecraft.world.level.Level level = npc.level();
            final net.minecraft.core.BlockPos feet = npc.blockPosition();
            final net.minecraft.core.Direction facing = npc.getDirection();

            net.minecraft.core.BlockPos target;
            if (arguments.has("x") && arguments.has("y") && arguments.has("z")) {
                target = new net.minecraft.core.BlockPos(
                    arguments.get("x").getAsInt(), arguments.get("y").getAsInt(), arguments.get("z").getAsInt());
            } else {
                final String dirArg = arguments.has("direction") ? arguments.get("direction").getAsString().toLowerCase() : "front";
                switch (dirArg) {
                    case "left" -> target = findVisibleAdjacentBlock(level, feet, facing.getClockWise());
                    case "right" -> target = findVisibleAdjacentBlock(level, feet, facing.getCounterClockWise());
                    case "up" -> target = feet.relative(net.minecraft.core.Direction.UP);
                    case "down" -> target = feet.relative(net.minecraft.core.Direction.DOWN);
                    case "below" -> target = feet.below();
                    default -> target = findVisibleAdjacentBlock(level, feet, facing);
                }
            }

            final net.minecraft.world.level.block.state.BlockState state = level.getBlockState(target);
            if (state.isAir()) {
                return CompletableFuture.completedFuture("There is no block to mine at that position (" + target.getX() + ", " + target.getY() + ", " + target.getZ() + ").");
            }
            if (target.equals(feet.below())) {
                return CompletableFuture.completedFuture("Blocked: that block supports your feet. Do not dig straight down; move beside the block and mine horizontally instead.");
            }
            final boolean demolishBlueprintBlock =
                arguments.has("demolish") && arguments.get("demolish").getAsBoolean();
            if (!demolishBlueprintBlock && server != null
                    && NpcBlueprint.load(server, npc.getUUID()).getBlock(target) != null) {
                return CompletableFuture.completedFuture(
                    "Blocked: that block belongs to your recorded build. Leave it intact or use repair if it is damaged. "
                        + "Only set demolish=true when intentionally tearing it down.");
            }

            final String owner = NpcManager.getTerritoryOwner(level, target, npc.getUUID());
            if (owner != null) {
                return CompletableFuture.completedFuture("Blocked: (" + target.getX() + ", " + target.getY() + ", " + target.getZ()
                    + ") is part of " + owner + "'s territory (their home or build). Pick a different spot.");
            }
            if (!NpcToolRegistry.this.hasLineOfSight(level, npc, target)) {
                return CompletableFuture.completedFuture("You cannot see that block clearly; a solid block is in the way. Move around it and try again.");
            }
            final String approachResult = approachBlockForMining(target);
            if (approachResult != null) {
                return CompletableFuture.completedFuture(approachResult);
            }

            equipMiningTool(state);
            return NpcManager.beginMining(npc, target, false, demolishBlueprintBlock, null, 2, 5);
        }

        @Override
        public String execute(final JsonObject arguments) {
            return "Mining must be started through the timed mining dispatcher.";
        }

        private net.minecraft.core.BlockPos findVisibleAdjacentBlock(final net.minecraft.world.level.Level level,
                                                                       final net.minecraft.core.BlockPos feet,
                                                                       final net.minecraft.core.Direction direction) {
            final int[] verticalOffsets = {1, 0, 2, -1};
            for (final int verticalOffset : verticalOffsets) {
                final net.minecraft.core.BlockPos candidate =
                    feet.relative(direction).offset(0, verticalOffset, 0);
                if (!level.getBlockState(candidate).isAir()
                        && NpcToolRegistry.this.hasLineOfSight(level, npc, candidate)) {
                    return candidate;
                }
            }
            return feet.relative(direction);
        }
    }

    /**
     * place_block — place a block from the NPC's inventory in front of it (or at a relative offset).
     * This is how the NPC builds structures.
     */
    private final class PlaceBlockTool implements Tool {
        @Override
        public String name() {
            return "place_block";
        }

        @Override
        public String description() {
            return "Place a block from your inventory to build. Specify the block by its registry id "
                + "(e.g. minecraft:oak_planks). You must have that block in your inventory. You can place "
                + "either RELATIVE to you (front/left/right/up/down/below) or at ABSOLUTE coordinates "
                + "(give x, y, z) for a single block or small modification. For a whole house or shelter, "
                + "use build_shelter instead of improvising many placements.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            final JsonObject block = new JsonObject();
            block.addProperty("type", "string");
            block.addProperty("description", "The block registry id to place (e.g. minecraft:oak_planks).");
            properties.add("block", block);
            final JsonObject direction = new JsonObject();
            direction.addProperty("type", "string");
            direction.addProperty("description", "Where to place relative to you: front (default), left, right, up, down, or below.");
            direction.addProperty("enum", "");
            final JsonArray dirs = new JsonArray();
            dirs.add("front");
            dirs.add("left");
            dirs.add("right");
            dirs.add("up");
            dirs.add("down");
            dirs.add("below");
            direction.add("enum", dirs);
            properties.add("direction", direction);

            // Optional absolute coordinates: if x, y, and z are all given, the block is placed at that
            // exact world position instead of relative to the NPC.
            final JsonObject x = new JsonObject();
            x.addProperty("type", "integer");
            x.addProperty("description", "Optional absolute X coordinate (use with y and z for absolute placement).");
            properties.add("x", x);
            final JsonObject y = new JsonObject();
            y.addProperty("type", "integer");
            y.addProperty("description", "Optional absolute Y coordinate (use with x and z for absolute placement).");
            properties.add("y", y);
            final JsonObject z = new JsonObject();
            z.addProperty("type", "integer");
            z.addProperty("description", "Optional absolute Z coordinate (use with x and y for absolute placement).");
            properties.add("z", z);

            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            final JsonArray required = new JsonArray();
            required.add("block");
            schema.add("required", required);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final String blockArg = arguments.has("block") ? arguments.get("block").getAsString() : "";
            if (blockArg.isEmpty()) {
                return "Error: 'block' is required.";
            }

            final net.minecraft.resources.Identifier blockId = net.minecraft.resources.Identifier.parse(blockArg);
            final net.minecraft.world.level.block.Block block = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getValue(blockId);
            if (block == null) {
                return "Unknown block: " + blockArg;
            }

            // Find the block in the NPC's inventory and consume one.
            int foundSlot = -1;
            for (int slot = 0; slot < NpcData.INVENTORY_SIZE; slot++) {
                final net.minecraft.world.item.ItemStack stack = NpcData.getItem(npc, slot);
                if (stack.isEmpty()) {
                    continue;
                }
                final net.minecraft.world.item.Item item = stack.getItem();
                if (item instanceof net.minecraft.world.item.BlockItem blockItem && blockItem.getBlock() == block) {
                    foundSlot = slot;
                    break;
                }
            }
            if (foundSlot < 0) {
                return "You do not have " + blockArg + " in your inventory. Gather it first (e.g. by mining).";
            }

            // Determine the placement position: absolute coordinates if x/y/z are all given, otherwise
            // relative to the NPC (front/left/right/up/down/below).
            final net.minecraft.world.level.Level level = npc.level();
            net.minecraft.core.BlockPos target;
            if (arguments.has("x") && arguments.has("y") && arguments.has("z")) {
                target = new net.minecraft.core.BlockPos(
                    arguments.get("x").getAsInt(),
                    arguments.get("y").getAsInt(),
                    arguments.get("z").getAsInt()
                );
            } else {
                final net.minecraft.core.BlockPos feet = npc.blockPosition();
                final net.minecraft.core.Direction facing = npc.getDirection();
                final String dirArg = arguments.has("direction") ? arguments.get("direction").getAsString().toLowerCase() : "front";
                switch (dirArg) {
                    case "left" -> target = feet.relative(facing.getClockWise());
                    case "right" -> target = feet.relative(facing.getCounterClockWise());
                    case "up" -> target = feet.relative(net.minecraft.core.Direction.UP);
                    case "down" -> target = feet.relative(net.minecraft.core.Direction.DOWN);
                    case "below" -> target = feet.below();
                    default -> target = feet.relative(facing); // front
                }
            }

            // Reach check: the NPC can place a block if it is within reach of its position (it doesn't
            // have to stand exactly on the spot, just be close enough). If it's out of reach, tell it
            // to move closer rather than failing silently.
            final double reach = 5.0; // blocks
            final double distSq = target.distToCenterSqr(npc.position());
            if (distSq > reach * reach) {
                final double dist = Math.sqrt(distSq);
                return "That spot (" + target.getX() + ", " + target.getY() + ", " + target.getZ()
                    + ") is too far away (" + String.format("%.1f", dist) + " blocks). Move closer (within "
                    + (int) reach + " blocks) and try again — use the move tool to walk toward it.";
            }

            // Territory protection: don't build inside another AI Player's home or structure, so NPCs
            // stop overwriting / crowding out each other's builds.
            final String owner = NpcManager.getTerritoryOwner(level, target, npc.getUUID());
            if (owner != null) {
                return "Blocked: (" + target.getX() + ", " + target.getY() + ", " + target.getZ()
                    + ") is inside " + owner + "'s territory (their home or build). Build somewhere else.";
            }

            final net.minecraft.world.level.block.state.BlockState placementState = block.defaultBlockState();
            final String obstruction = placementObstruction(level, target, placementState);
            if (obstruction != null) {
                return obstruction;
            }

            faceBlock(target);
            final boolean placed = level.setBlock(target, placementState, 3, 512);
            if (!placed) {
                return "Failed to place the block at (" + target.getX() + ", " + target.getY() + ", " + target.getZ() + ").";
            }

            // Keep the remembered lattice in sync so the grid does not show stale surface info.
            final net.minecraft.server.MinecraftServer latticeServer = npc.level().getServer();
            if (latticeServer != null) {
                NpcSpatialMemory.recordBlockChange(latticeServer, npc, target);
            }

            final net.minecraft.world.item.ItemStack stack = NpcData.getItem(npc, foundSlot);
            stack.shrink(1);
            NpcData.setItem(npc, foundSlot, stack);

            // Remember where the NPC is building: if it hasn't recorded a home yet, this placement
            // becomes its home (so it can always find its way back to what it's building).
            if (NpcData.getHome(npc) == null) {
                NpcData.setHome(npc, target);
            }

            // Record this block in the NPC's blueprint, so it remembers what its structure is supposed
            // to look like and can repair it later (e.g. after a creeper blows a hole in a wall).
            final net.minecraft.server.MinecraftServer blueprintServer = npc.level().getServer();
            if (blueprintServer != null) {
                final NpcBlueprint blueprint = NpcBlueprint.load(blueprintServer, npc.getUUID());
                final net.minecraft.resources.Identifier placedId = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(block);
                blueprint.setBlock(target, placedId != null ? placedId.toString() : blockArg);
                NpcBlueprint.save(blueprintServer, npc.getUUID(), blueprint);
            }

            if (npc.level().getServer() != null) {
                NpcFileStorage.save(npc.level().getServer(), npc);
            }
            // Practice makes perfect: building improves the NPC's building skill.
            NpcData.addSkillXp(npc, NpcData.SKILL_BUILDING, 5);
            return "Placed " + blockArg + " at (" + target.getX() + ", " + target.getY() + ", " + target.getZ() + ").";
        }
    }

    private final class BuildShelterTool implements Tool {
        private static final int WIDTH = 5;
        private static final int WALL_HEIGHT = 3;
        private static final int ROOF_Y = WALL_HEIGHT;
        private static final int REQUIRED_BLOCKS = 71;
        private static final double MAX_SITE_DISTANCE = 12.0D;

        // ---- Tiered shelter templates ----
        // Tier 1 (starter): 5x5, rough materials (dirt/cobble/whatever's available).
        // Tier 2 (house):   5x5, wood or stone.
        // Tier 3 (fancy):   7x7, bricks / chiseled stone brick.
        // Each tier lists preferred materials in priority order; the tool uses the first one the NPC
        // actually has (auto-fallback), so a "wood" house still gets built if the NPC only has stone.
        private static final int TIER1_WIDTH = 5;
        private static final int TIER2_WIDTH = 5;
        private static final int TIER3_WIDTH = 7;
        private static final String[] TIER1_MATERIALS = {"dirt", "cobblestone", "oak_planks", "stone"};
        private static final String[] TIER2_MATERIALS = {"oak_planks", "stone", "cobblestone", "spruce_planks"};
        private static final String[] TIER3_MATERIALS = {"bricks", "chiseled_stone_bricks", "stone_bricks", "oak_planks"};

        @Override
        public String name() {
            return "build_shelter";
        }

        @Override
        public String description() {
            return "Build a shelter in ONE automated call — it prepares the site (flattens/clears the "
                + "footprint: removes plants, snow, water, loose blocks; fills foundation holes) AND builds "
                + "it, so you don't clear the ground manually first. Choose a TIER for the house style: "
                + "tier 1 = starter hut (5x5, dirt/cobble — whatever you have), tier 2 = proper house "
                + "(5x5, wood or stone), tier 3 = fancy house (7x7, bricks/chiseled stone brick). The tier "
                + "auto-picks the best material you actually have (falls back if you lack the preferred one). "
                + "Provide tier (1-3) and x,y,z for the minimum-X/minimum-Z corner at standing floor height. "
                + "Alternatively, provide an explicit `block` id instead of a tier for full control. Must be "
                + "within 12 blocks of the site, on stable non-falling material, with enough blocks in your "
                + "inventory. Records the structure for repair/protection. Use this instead of placing a house "
                + "block by block.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            final JsonObject tier = new JsonObject();
            tier.addProperty("type", "integer");
            tier.addProperty("description",
                "Shelter tier: 1 = starter hut (5x5, dirt/cobble), 2 = house (5x5, wood/stone), "
                + "3 = fancy house (7x7, bricks/chiseled stone brick). Auto-picks the best material you have. "
                + "Omit if providing an explicit block instead.");
            properties.add("tier", tier);
            final JsonObject block = new JsonObject();
            block.addProperty("type", "string");
            block.addProperty("description",
                "Optional explicit block id (e.g. minecraft:oak_planks) instead of a tier, for full control.");
            properties.add("block", block);
            for (final String coordinate : new String[] {"x", "y", "z"}) {
                final JsonObject property = new JsonObject();
                property.addProperty("type", "integer");
                property.addProperty("description", coordinate.equals("y")
                    ? "Standing-floor height; the foundation surface must be at y-1."
                    : "The minimum-" + coordinate.toUpperCase() + " coordinate of the shelter footprint.");
                properties.add(coordinate, property);
            }
            final JsonObject abandon = new JsonObject();
            abandon.addProperty("type", "boolean");
            abandon.addProperty("description",
                "Set true to abandon your current building site and start a new shelter elsewhere. "
                + "Required if you're already building one.");
            properties.add("abandon", abandon);
            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            // Only x/y/z are strictly required; the material comes from either `tier` or `block`.
            final JsonArray required = new JsonArray();
            required.add("x");
            required.add("y");
            required.add("z");
            schema.add("required", required);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            // Tiered building: a `tier` parameter (1=starter dirt/cobble, 2=wood/stone house,
            // 3=fancy brick/chiseled 7x7) picks the material AND footprint size automatically, using
            // the best material the NPC actually has (auto-fallback). An explicit `block` can override
            // the tier's material. Width comes from the tier (5x5 for tiers 1-2, 7x7 for tier 3).
            int tier = arguments.has("tier") ? arguments.get("tier").getAsInt() : 0;
            net.minecraft.world.level.block.Block block = null;
            int width = WIDTH;
            String blockArg;
            if (tier >= 1 && tier <= 3) {
                final TierResolution resolution = resolveTier(tier);
                if (resolution == null) {
                    return "Error: you don't have enough building materials for a tier-" + tier
                        + " shelter. Gather some first (tier 1 needs dirt/cobble, tier 2 wood/stone, "
                        + "tier 3 bricks/chiseled stone brick).";
                }
                block = resolution.block();
                width = resolution.width();
                blockArg = resolution.name();
            } else {
                // No tier: require an explicit block (legacy behavior).
                blockArg = arguments.has("block") ? arguments.get("block").getAsString() : "";
                final net.minecraft.resources.Identifier blockId = net.minecraft.resources.Identifier.tryParse(blockArg);
                if (blockId == null || !net.minecraft.core.registries.BuiltInRegistries.BLOCK.containsKey(blockId)) {
                    return "Error: provide a `tier` (1-3) OR a valid `block` registry id such as minecraft:oak_planks.";
                }
                block = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getValue(blockId);
            }
            if (!arguments.has("x") || !arguments.has("y") || !arguments.has("z")) {
                return "Error: provide all of x, y, and z for the shelter's minimum-X/minimum-Z corner and floor height.";
            }
            if (block instanceof net.minecraft.world.level.block.FallingBlock) {
                return "Unsafe shelter material: sand, gravel, concrete powder, and other falling blocks can collapse. "
                    + "Use a stable full block such as sandstone or planks.";
            }

            final net.minecraft.world.level.Level level = npc.level();
            net.minecraft.core.BlockPos origin = new net.minecraft.core.BlockPos(
                arguments.get("x").getAsInt(), arguments.get("y").getAsInt(), arguments.get("z").getAsInt());
            final net.minecraft.core.BlockPos center = origin.offset(2, 0, 2);
            if (npc.position().distanceTo(net.minecraft.world.phys.Vec3.atCenterOf(center)) > MAX_SITE_DISTANCE) {
                return "The shelter site is too far away. Move within 12 blocks of its center before building.";
            }

            // BUILDING-SITE LOCK: once the NPC starts building a shelter, that site is its
            // destination. It can't start a NEW shelter unless it abandons the current one (pass
            // abandon=true), preventing "build here, actually build there" confusion and stray
            // structures.
            final boolean abandon = arguments.has("abandon") && arguments.get("abandon").getAsBoolean();
            final net.minecraft.core.BlockPos existingSite = NpcData.getBuildingSite(npc);
            if (existingSite != null && !abandon) {
                return "You're already building a shelter at (" + existingSite.getX() + ", " + existingSite.getY()
                    + ", " + existingSite.getZ() + "). Finish it, or pass abandon=true to abandon that site and "
                    + "start a new one elsewhere.";
            }

            // GROUND-SNAP: the NPC may specify a Y that's above the actual ground (causing the shelter
            // to float "above air"). Snap the shelter's floor down to sit on solid ground: find the
            // highest solid block in the footprint and place the foundation directly on top of it.
            origin = snapShelterToGround(level, origin, width);

            // AUTOMATED SITE PREP: flatten/clear the 5x5 footprint BEFORE validation, so the NPC can
            // build a shelter in one call without manually clearing the ground first. Removes plants,
            // snow, water, and loose blocks; fills holes in the foundation; clears the interior/doorway.
            final String prepResult = prepareShelterSite(level, origin, block, width);
            if (prepResult != null) {
                return prepResult;
            }
            // Mark this as the active building site (the NPC's destination while building). Cleared
            // when the build completes (becomes home) or abandoned.
            NpcData.setBuildingSite(npc, origin);
            final int minBuildY = level.dimensionType().minY();
            final int maxBuildY = minBuildY + level.dimensionType().height();
            if (origin.getY() <= minBuildY || origin.getY() + ROOF_Y >= maxBuildY) {
                return "The shelter would extend outside this world's build height.";
            }

            final net.minecraft.world.level.block.state.BlockState desiredState = block.defaultBlockState();
            if (!hasFullCollision(level, origin, desiredState)) {
                return "Unsafe shelter material: choose a full-collision solid block, not slabs, stairs, plants, or decorative blocks.";
            }

            final java.util.List<net.minecraft.core.BlockPos> targets = shelterPositions(origin, width);
            // 3D-PRINTER ORDER: sort blocks into layers by Y so the shelter builds bottom-up —
            // floor/foundation first, then each wall layer, then the roof last. Like a 3D printer
            // laying down one layer at a time. (The NPC doesn't need to physically move; it can be
            // in the dead center while blocks are placed layer by layer.)
            targets.sort(java.util.Comparator
                .comparingInt((net.minecraft.core.BlockPos p) -> p.getY())
                .thenComparingInt(net.minecraft.core.BlockPos::getZ)
                .thenComparingInt(net.minecraft.core.BlockPos::getX));
            if (targets.isEmpty()) {
                return "Internal shelter template error: no positions generated. No blocks were placed.";
            }
            final com.example.aiplayer.Region protectedRegions =
                server == null ? null : com.example.aiplayer.Region.load(server);
            int alreadyPresent = 0;
            int needed = 0;
            for (int dx = 0; dx < width; dx++) {
                for (int dz = 0; dz < width; dz++) {
                    final net.minecraft.core.BlockPos support = origin.offset(dx, -1, dz);
                    if (!level.hasChunkAt(support)) {
                        return "The shelter site is not fully loaded. Choose a nearby loaded flat area.";
                    }
                    final net.minecraft.world.level.block.state.BlockState supportState = level.getBlockState(support);
                    if (!supportState.getFluidState().isEmpty()
                            || !hasFullCollision(level, support, supportState)) {
                        return "The shelter site must have dry, full-block ground across the entire footprint. "
                            + "Choose a flatter, supported area.";
                    }
                }
            }
            for (int dx = 1; dx < width - 1; dx++) {
                for (int dz = 1; dz < width - 1; dz++) {
                    for (int dy = 0; dy < WALL_HEIGHT; dy++) {
                        final net.minecraft.core.BlockPos interior = origin.offset(dx, dy, dz);
                        if (!level.hasChunkAt(interior)) {
                            return "The shelter site is not fully loaded. Choose a nearby loaded flat area.";
                        }
                        if (!level.getBlockState(interior).isAir()
                                || !level.getFluidState(interior).isEmpty()) {
                            return "The shelter interior is obstructed at (" + interior.getX() + ", "
                                + interior.getY() + ", " + interior.getZ()
                                + "). Clear it before building; no blocks were placed.";
                        }
                    }
                }
            }
            for (int dy = 0; dy < 2; dy++) {
                final net.minecraft.core.BlockPos doorway = origin.offset(width / 2, dy, 0);
                if (!level.hasChunkAt(doorway)) {
                    return "The shelter site is not fully loaded. Choose a nearby loaded flat area.";
                }
                if (!level.getBlockState(doorway).isAir()
                        || !level.getFluidState(doorway).isEmpty()) {
                    return "The shelter doorway is obstructed at (" + doorway.getX() + ", "
                        + doorway.getY() + ", " + doorway.getZ()
                        + "). Clear it before building; no blocks were placed.";
                }
            }

            for (final net.minecraft.core.BlockPos target : targets) {
                if (!level.hasChunkAt(target)) {
                    return "The shelter site is not fully loaded. Choose a nearby loaded flat area.";
                }
                final String owner = protectedRegions == null
                    ? NpcManager.getTerritoryOwner(level, target, npc.getUUID())
                    : NpcManager.getTerritoryOwner(level, target, npc.getUUID(), protectedRegions);
                if (owner != null) {
                    return "Blocked: (" + target.getX() + ", " + target.getY() + ", " + target.getZ()
                        + ") is inside " + owner + "'s territory. Choose another site.";
                }
                if (!level.getFluidState(target).isEmpty()) {
                    return "The shelter has a fluid obstruction at (" + target.getX() + ", "
                        + target.getY() + ", " + target.getZ() + "). Choose a dry site; no blocks were placed.";
                }
                final net.minecraft.world.level.block.state.BlockState current = level.getBlockState(target);
                if (current.is(block)) {
                    alreadyPresent++;
                    continue;
                }
                if (!current.isAir()) {
                    return "The shelter site is obstructed at (" + target.getX() + ", "
                        + target.getY() + ", " + target.getZ()
                        + "). Clear the conflicting block first; no shelter blocks were placed.";
                }
                final String obstruction = placementObstruction(level, target, desiredState);
                if (obstruction != null) {
                    return obstruction + " No shelter blocks were placed.";
                }
                needed++;
            }

            final int available = countBlockItems(block);
            if (available < needed) {
                return "Not enough " + blockArg + ": this shelter needs " + needed + " more block(s), "
                    + "but you have " + available + ". Gather or craft a stable building material first.";
            }

            final MinecraftServer activeServer = level.getServer();
            if (activeServer == null) {
                return "Cannot build a shelter without an active server.";
            }
            final NpcBlueprint blueprint = NpcBlueprint.load(activeServer, npc.getUUID());
            int placed = 0;
            for (final net.minecraft.core.BlockPos target : targets) {
                if (level.getBlockState(target).is(block)) {
                    continue;
                }
                if (!level.setBlock(target, desiredState, 3, 512)) {
                    for (final net.minecraft.core.BlockPos recorded : targets) {
                        if (level.getBlockState(recorded).is(block)) {
                            blueprint.setBlock(recorded, net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(block).toString());
                        }
                    }
                    final boolean saved = NpcBlueprint.save(activeServer, npc.getUUID(), blueprint);
                    NpcFileStorage.save(activeServer, npc);
                    return "Shelter build stopped after placing " + placed + " of " + needed
                        + " required block(s). " + (saved
                            ? "The placed blocks are recorded. "
                            : "The repair blueprint could not be saved; do not rely on repair protection. ")
                        + "Resolve the obstruction and call build_shelter again to finish.";
                }
                if (!consumeBlockItem(block)) {
                    for (final net.minecraft.core.BlockPos recorded : targets) {
                        if (level.getBlockState(recorded).is(block)) {
                            blueprint.setBlock(recorded, net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(block).toString());
                        }
                    }
                    final boolean saved = NpcBlueprint.save(activeServer, npc.getUUID(), blueprint);
                    NpcFileStorage.save(activeServer, npc);
                    return "Shelter placement succeeded but inventory accounting failed. "
                        + (saved ? "The placed blocks were recorded. " : "The repair blueprint could not be saved. ")
                        + "Stop and inspect the world and inventory before retrying.";
                }
                placed++;
            }

            // Keep the remembered lattice in sync so the grid does not show stale surface info.
            for (final net.minecraft.core.BlockPos target : targets) {
                NpcSpatialMemory.recordBlockChange(activeServer, npc, target);
            }

            for (final net.minecraft.core.BlockPos target : targets) {
                if (!level.getBlockState(target).is(block)) {
                    for (final net.minecraft.core.BlockPos recorded : targets) {
                        if (level.getBlockState(recorded).is(block)) {
                            blueprint.setBlock(recorded, net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(block).toString());
                        }
                    }
                    final boolean saved = NpcBlueprint.save(activeServer, npc.getUUID(), blueprint);
                    NpcFileStorage.save(activeServer, npc);
                    return "Shelter verification failed: some expected blocks are missing. Existing placed blocks "
                        + (saved ? "were recorded; " : "could not be recorded; ")
                        + "inspect the site and retry build_shelter.";
                }
                blueprint.setBlock(target, net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(block).toString());
            }

            if (!NpcBlueprint.save(activeServer, npc.getUUID(), blueprint)) {
                return "Shelter blocks were placed and verified, but the repair blueprint could not be saved. "
                    + "Do not mark the build step complete; check the server log and retry build_shelter.";
            }

            // Place a door in the doorway (so the shelter is enclosed/protective, not an open gap).
            // The doorway is a 2-block-high gap on the north (min-Z) side at dx = width/2. A door
            // needs a wooden door item; if the NPC has one, place it. Otherwise note that a door is
            // missing so the NPC knows to craft one.
            final String doorNote = placeDoorInDoorway(level, origin, width, blueprint, activeServer);

            NpcData.setHome(npc, center);
            if (placed > 0) {
                NpcData.addSkillXp(npc, NpcData.SKILL_BUILDING, placed * 5);
            }
            // Build complete: clear the building-site lock (the shelter is now its home/destination).
            NpcData.setBuildingSite(npc, null);
            NpcFileStorage.save(activeServer, npc);
            return "Shelter complete and verified at (" + origin.getX() + ", " + origin.getY() + ", "
                + origin.getZ() + "): " + targets.size() + "-block " + width + "x" + width
                + " template (" + blockArg + "), placed " + placed
                + " and reused " + alreadyPresent + " matching block(s). The build is saved for repair and protected from accidental mining."
                + doorNote;
        }

        /**
         * Places a wooden door in the shelter's doorway (the 2-block-high gap on the north side).
         * Returns a note about the door status (placed, or missing and needs crafting).
         */
        private String placeDoorInDoorway(final net.minecraft.world.level.Level level,
                                          final net.minecraft.core.BlockPos origin, final int width,
                                          final NpcBlueprint blueprint, final MinecraftServer server) {
            // The doorway occupies dx=width/2, dz=0, dy=0 and dy=1 (2 blocks high).
            final net.minecraft.core.BlockPos doorBottom = origin.offset(width / 2, 0, 0);
            final net.minecraft.core.BlockPos doorTop = origin.offset(width / 2, 1, 0);
            // Find a wooden door in the inventory.
            int doorSlot = -1;
            for (int i = 0; i < NpcData.INVENTORY_SIZE; i++) {
                final net.minecraft.world.item.ItemStack stack = NpcData.getItem(npc, i);
                if (!stack.isEmpty() && net.minecraft.core.registries.BuiltInRegistries.ITEM
                        .getKey(stack.getItem()).getPath().equals("oak_door")) {
                    doorSlot = i;
                    break;
                }
            }
            if (doorSlot < 0) {
                return " NOTE: no door placed — the doorway is open. Craft an oak door (from wood) "
                    + "and place it in the doorway to fully enclose the shelter.";
            }
            // Place the bottom door block (facing north/south so it fits the wall).
            final net.minecraft.world.item.ItemStack doorItem = NpcData.getItem(npc, doorSlot);
            final net.minecraft.world.level.block.Block oakDoorBlock =
                net.minecraft.core.registries.BuiltInRegistries.BLOCK.getValue(
                    net.minecraft.resources.Identifier.tryParse("minecraft:oak_door"));
            if (oakDoorBlock == null) {
                return " NOTE: couldn't resolve the oak door block.";
            }
            final net.minecraft.world.level.block.state.BlockState doorState = oakDoorBlock.defaultBlockState();
            if (level.setBlock(doorBottom, doorState, 3, 512)) {
                // Consume one door from the stack.
                final net.minecraft.world.item.ItemStack remaining = doorItem.copy();
                remaining.shrink(1);
                NpcData.setItem(npc, doorSlot, remaining.isEmpty()
                    ? net.minecraft.world.item.ItemStack.EMPTY : remaining);
                blueprint.setBlock(doorBottom, "minecraft:oak_door");
                NpcBlueprint.save(server, npc.getUUID(), blueprint);
                return " A wooden door was placed in the doorway.";
            }
            return " NOTE: couldn't place the door in the doorway (obstructed?).";
        }

        /**
         * AUTOMATED SITE PREP: flatten and clear the 5x5 shelter footprint so the build can proceed in
         * one call (no manual ground-clearing needed). For each column in the footprint:
         * - Remove non-solid/loose blocks above the foundation level (plants, snow, torches, etc.)
         * - Remove water/lava in the build space
         * - Fill holes in the foundation with the shelter's building block (so the ground is solid)
         * - Clear the interior and doorway space
         * Returns null on success, or an error string if the site can't be prepared (e.g. not enough
         * blocks to fill, protected territory).
         */
        /**
         * Ground-snap: adjust the shelter's origin Y so its floor sits directly on solid ground,
         * rather than floating "above air" when the NPC specifies a Y that's too high. Finds the
         * highest solid (non-air, non-fluid) block in the footprint and returns an origin whose
         * floor (origin.y) is one block above the highest ground block.
         */
        private net.minecraft.core.BlockPos snapShelterToGround(final net.minecraft.world.level.Level level,
                                                                final net.minecraft.core.BlockPos origin,
                                                                final int footprintWidth) {
            int highestGroundY = origin.getY() - 1; // default: assume current floor is on ground
            boolean foundGround = false;
            for (int dx = 0; dx < footprintWidth; dx++) {
                for (int dz = 0; dz < footprintWidth; dz++) {
                    // Scan down from a reasonable height to find the highest solid block in this column.
                    for (int dy = 4; dy >= -8; dy--) {
                        final net.minecraft.core.BlockPos probe = origin.offset(dx, dy, dz);
                        if (!level.hasChunkAt(probe)) {
                            continue;
                        }
                        final net.minecraft.world.level.block.state.BlockState state = level.getBlockState(probe);
                        if (!state.isAir() && state.getFluidState().isEmpty()
                                && !state.getCollisionShape(level, probe).isEmpty()) {
                            if (probe.getY() > highestGroundY) {
                                highestGroundY = probe.getY();
                                foundGround = true;
                            }
                            break; // highest solid block in this column found
                        }
                    }
                }
            }
            if (!foundGround) {
                return origin; // no ground found; leave as-is
            }
            // Place the shelter floor one block above the highest ground block.
            return new net.minecraft.core.BlockPos(origin.getX(), highestGroundY + 1, origin.getZ());
        }

        private String prepareShelterSite(final net.minecraft.world.level.Level level,
                                          final net.minecraft.core.BlockPos origin,
                                          final net.minecraft.world.level.block.Block shelterBlock,
                                          final int footprintWidth) {
            final com.example.aiplayer.Region protectedRegions =
                server == null ? null : com.example.aiplayer.Region.load(server);
            // 1. Clear obstacles above the foundation across the footprint (plants, snow, fluids, etc.)
            //    and fill foundation holes. The foundation is at origin.y - 1; build space is origin.y
            //    up to origin.y + WALL_HEIGHT + ROOF_Y.
            for (int dx = 0; dx < footprintWidth; dx++) {
                for (int dz = 0; dz < footprintWidth; dz++) {
                    final net.minecraft.core.BlockPos support = origin.offset(dx, -1, dz);
                    if (!level.hasChunkAt(support)) {
                        return "The shelter site is not fully loaded. Choose a nearby loaded area.";
                    }
                    final String owner = protectedRegions == null
                        ? NpcManager.getTerritoryOwner(level, support, npc.getUUID())
                        : NpcManager.getTerritoryOwner(level, support, npc.getUUID(), protectedRegions);
                    if (owner != null) {
                        return "Blocked: the shelter site overlaps " + owner + "'s territory. Choose another site.";
                    }
                    // Fill foundation holes with the shelter block (so the ground is solid & dry).
                    final net.minecraft.world.level.block.state.BlockState supportState = level.getBlockState(support);
                    if (!supportState.getFluidState().isEmpty()
                            || !hasFullCollision(level, support, supportState)) {
                        // Remove any fluid, then place the shelter block as foundation fill.
                        level.removeBlock(support, false);
                        level.setBlock(support, shelterBlock.defaultBlockState(), 3);
                    }
                    // Clear loose/obstructing blocks in the build space above this column (interior +
                    // wall/roof area). Keep the foundation (support) intact.
                    for (int dy = 0; dy <= WALL_HEIGHT + ROOF_Y; dy++) {
                        final net.minecraft.core.BlockPos above = origin.offset(dx, dy, dz);
                        if (!level.hasChunkAt(above)) {
                            continue;
                        }
                        final net.minecraft.world.level.block.state.BlockState aboveState = level.getBlockState(above);
                        if (aboveState.isAir()) {
                            continue;
                        }
                        // Don't remove the shelter's own blocks (already built) or bedrock-level solids
                        // that are part of the natural ground we want to keep as foundation.
                        // Remove fluids, plants, snow, and other non-structural blocks.
                        if (!aboveState.getFluidState().isEmpty()
                                || aboveState.is(net.minecraft.tags.BlockTags.LEAVES)
                                || aboveState.is(net.minecraft.tags.BlockTags.SNOW)
                                || !aboveState.getCollisionShape(level, above).isEmpty()
                                   && isRemovableObstruction(aboveState)) {
                            level.removeBlock(above, false);
                        }
                    }
                }
            }
            return null;
        }

        /** True if a block in the build space is a loose/obstructing block we can safely remove to prep the site. */
        private boolean isRemovableObstruction(final net.minecraft.world.level.block.state.BlockState state) {
            // Remove plants, flowers, crops, snow layers, torches, signs, etc. — anything that isn't a
            // solid structural block we'd want to keep. Keep it conservative: only remove clearly
            // non-structural blocks.
            final net.minecraft.world.level.block.Block block = state.getBlock();
            return block instanceof net.minecraft.world.level.block.FlowerBlock
                || block instanceof net.minecraft.world.level.block.TallFlowerBlock
                || block instanceof net.minecraft.world.level.block.SeaPickleBlock
                || block instanceof net.minecraft.world.level.block.CropBlock
                || block instanceof net.minecraft.world.level.block.SnowLayerBlock
                || block instanceof net.minecraft.world.level.block.TorchBlock
                || block instanceof net.minecraft.world.level.block.StandingSignBlock
                || block instanceof net.minecraft.world.level.block.WallSignBlock
                || block instanceof net.minecraft.world.level.block.FenceGateBlock
                || block instanceof net.minecraft.world.level.block.LadderBlock
                || block instanceof net.minecraft.world.level.block.VineBlock
                || block instanceof net.minecraft.world.level.block.GlowLichenBlock
                || block == net.minecraft.world.level.block.Blocks.DEAD_BUSH
                || block == net.minecraft.world.level.block.Blocks.LILY_PAD
                || block == net.minecraft.world.level.block.Blocks.LILY_OF_THE_VALLEY;
        }

        private java.util.List<net.minecraft.core.BlockPos> shelterPositions(
                final net.minecraft.core.BlockPos origin) {
            final java.util.List<net.minecraft.core.BlockPos> positions = new java.util.ArrayList<>(REQUIRED_BLOCKS);
            return shelterPositions(origin, WIDTH);
        }

        /**
         * Generates the shelter block positions for a given footprint width (5 = starter, 7 = fancy).
         * Perimeter walls (WALL_HEIGHT tall) with a 2-block-high doorway centered on the north side,
         * plus a flat roof. Generalized from the original fixed 5x5 so tiers can use bigger footprints.
         */
        private java.util.List<net.minecraft.core.BlockPos> shelterPositions(
                final net.minecraft.core.BlockPos origin, final int width) {
            final java.util.List<net.minecraft.core.BlockPos> positions = new java.util.ArrayList<>();
            for (int dx = 0; dx < width; dx++) {
                for (int dz = 0; dz < width; dz++) {
                    // Only the perimeter (walls), not the interior.
                    if (dx != 0 && dx != width - 1 && dz != 0 && dz != width - 1) {
                        continue;
                    }
                    for (int dy = 0; dy < WALL_HEIGHT; dy++) {
                        // Doorway: 2 blocks high, centered on the north (min-Z) side.
                        if (dz == 0 && dx == width / 2 && dy < 2) {
                            continue;
                        }
                        positions.add(origin.offset(dx, dy, dz));
                    }
                }
            }
            // Flat roof across the whole footprint.
            for (int dx = 0; dx < width; dx++) {
                for (int dz = 0; dz < width; dz++) {
                    positions.add(origin.offset(dx, ROOF_Y, dz));
                }
            }
            return positions;
        }

        private boolean hasFullCollision(final net.minecraft.world.level.Level level,
                                         final net.minecraft.core.BlockPos pos,
                                         final net.minecraft.world.level.block.state.BlockState state) {
            final java.util.List<net.minecraft.world.phys.AABB> boxes =
                state.getCollisionShape(level, pos).toAabbs();
            if (boxes.size() != 1) {
                return false;
            }
            final net.minecraft.world.phys.AABB box = boxes.get(0);
            return box.minX == 0.0D && box.minY == 0.0D && box.minZ == 0.0D
                && box.maxX == 1.0D && box.maxY == 1.0D && box.maxZ == 1.0D;
        }

        private int countBlockItems(final net.minecraft.world.level.block.Block block) {
            int count = 0;
            for (int slot = 0; slot < NpcData.INVENTORY_SIZE; slot++) {
                final net.minecraft.world.item.ItemStack stack = NpcData.getItem(npc, slot);
                if (!stack.isEmpty() && stack.getItem() instanceof net.minecraft.world.item.BlockItem blockItem
                        && blockItem.getBlock() == block) {
                    count += stack.getCount();
                }
            }
            return count;
        }

        /**
         * Resolves a tier to its footprint width and the best available material (auto-fallback: the
         * first preferred material the NPC actually has in useful quantity). Returns null if the NPC
         * has none of the tier's materials. Width: tier 1/2 = 5x5, tier 3 = 7x7.
         */
        private TierResolution resolveTier(final int tier) {
            final String[] materials;
            final int width;
            switch (tier) {
                case 1 -> { materials = TIER1_MATERIALS; width = TIER1_WIDTH; }
                case 2 -> { materials = TIER2_MATERIALS; width = TIER2_WIDTH; }
                case 3 -> { materials = TIER3_MATERIALS; width = TIER3_WIDTH; }
                default -> { return null; }
            }
            // Auto-fallback: pick the first material the NPC has at least ~20 of (enough to build with).
            for (final String matName : materials) {
                final net.minecraft.resources.Identifier id =
                    net.minecraft.resources.Identifier.tryParse("minecraft:" + matName);
                if (id == null) {
                    continue;
                }
                final net.minecraft.world.level.block.Block block =
                    net.minecraft.core.registries.BuiltInRegistries.BLOCK.getValue(id);
                if (block == null || block instanceof net.minecraft.world.level.block.FallingBlock) {
                    continue;
                }
                if (countBlockItems(block) >= 20) {
                    return new TierResolution(block, width, matName);
                }
            }
            return null;
        }

        /** A resolved tier: the chosen material block, footprint width, and material name. */
        private record TierResolution(net.minecraft.world.level.block.Block block, int width, String name) {}

        private boolean consumeBlockItem(final net.minecraft.world.level.block.Block block) {
            for (int slot = 0; slot < NpcData.INVENTORY_SIZE; slot++) {
                final net.minecraft.world.item.ItemStack stack = NpcData.getItem(npc, slot);
                if (!stack.isEmpty() && stack.getItem() instanceof net.minecraft.world.item.BlockItem blockItem
                        && blockItem.getBlock() == block) {
                    stack.shrink(1);
                    NpcData.setItem(npc, slot,
                        stack.isEmpty() ? net.minecraft.world.item.ItemStack.EMPTY : stack);
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * eat — consume a food item from the NPC's inventory to restore hunger. This is how the NPC
     * feeds itself when hungry (instead of relying on a designated food item).
     */
    private final class EatTool implements Tool {
        @Override
        public String name() {
            return "eat";
        }

        @Override
        public String description() {
            return "Eat a food item from your inventory to restore hunger. Specify the item by name "
                + "(e.g. 'bread', 'apple', 'cooked_beef'), or omit it to eat the first edible food you "
                + "have. Only works on items that are actually food.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            final JsonObject item = new JsonObject();
            item.addProperty("type", "string");
            item.addProperty("description", "Optional: the item to eat (e.g. 'bread'). Omit to eat the first food available.");
            properties.add("item", item);

            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final String wanted = arguments.has("item") ? arguments.get("item").getAsString().trim().toLowerCase() : "";

            // Find a food slot: prefer the requested item, else the first edible stack.
            int foodSlot = -1;
            for (int slot = 0; slot < NpcData.INVENTORY_SIZE; slot++) {
                final net.minecraft.world.item.ItemStack stack = NpcData.getItem(npc, slot);
                if (stack.isEmpty() || !isFood(stack)) {
                    continue;
                }
                if (wanted.isEmpty()) {
                    foodSlot = slot;
                    break;
                }
                final String itemName = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath();
                if (itemName.equals(wanted) || stack.getDisplayName().getString().toLowerCase().contains(wanted)) {
                    foodSlot = slot;
                    break;
                }
            }

            if (foodSlot < 0) {
                return wanted.isEmpty()
                    ? "You have no edible food in your inventory."
                    : "You have no '" + wanted + "' (or other food) to eat.";
            }

            final net.minecraft.world.item.ItemStack foodStack = NpcData.getItem(npc, foodSlot);
            final net.minecraft.world.food.FoodProperties foodProperties = foodStack.get(net.minecraft.core.component.DataComponents.FOOD);
            final int nutrition = foodProperties != null ? foodProperties.nutrition() : 4;

            // Restore hunger (capped at 20) and consume one item.
            final int before = NpcData.getHunger(npc);
            NpcData.setHunger(npc, Math.min(20, before + nutrition));
            foodStack.shrink(1);
            NpcData.setItem(npc, foodSlot, foodStack);

            if (npc.level().getServer() != null) {
                NpcFileStorage.save(npc.level().getServer(), npc);
            }
            final String eatenName = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(foodStack.getItem()).getPath();
            return "Ate " + eatenName + ". Hunger " + before + "/20 -> " + NpcData.getHunger(npc) + "/20.";
        }

        /** Returns true if the stack is an edible food item. */
        private boolean isFood(final net.minecraft.world.item.ItemStack stack) {
            return stack.get(net.minecraft.core.component.DataComponents.FOOD) != null;
        }
    }

    /**
     * move — walk the NPC in a direction (forward/backward/left/right) or turn it. This is how the
     * NPC relocates itself — e.g. to step back from a ledge, walk to a tree to gather wood, or reach
     * a build site. Without this the NPC could mine/place/eat but could not walk anywhere.
     */
    private final class MoveTool implements TimedTool {
        @Override
        public String name() {
            return "move";
        }

        @Override
        public String description() {
            return "Walk or turn. Walking is SYNCHRONOUS: this call blocks until you arrive at the "
                + "destination (or it times out), so the next action runs only after you've gotten there. "
                + "You can move up to 128 blocks (8 chunks) in one call — if you see a resource (wood, "
                + "ore) in the distance, move a LONG way toward it in one move rather than hopping a few "
                + "blocks at a time. Use replace_target=true only when you intend to change an active route.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            final JsonObject walk = new JsonObject();
            walk.addProperty("type", "string");
            final JsonArray walkDirs = new JsonArray();
            walkDirs.add("forward");
            walkDirs.add("backward");
            walkDirs.add("left");
            walkDirs.add("right");
            walk.add("enum", walkDirs);
            walk.addProperty("description", "Optional: which way to walk relative to where you face.");
            properties.add("walk", walk);
            final JsonObject turn = new JsonObject();
            turn.addProperty("type", "string");
            final JsonArray turnDirs = new JsonArray();
            turnDirs.add("north");
            turnDirs.add("south");
            turnDirs.add("east");
            turnDirs.add("west");
            turn.add("enum", turnDirs);
            turn.addProperty("description", "Optional: turn to face this compass direction.");
            properties.add("turn", turn);
            final JsonObject steps = new JsonObject();
            steps.addProperty("type", "integer");
            steps.addProperty("description", "Optional: how many steps to walk (default 1, max 8). Used for short relative moves.");
            properties.add("steps", steps);
            final JsonObject throughWater = new JsonObject();
            throughWater.addProperty("type", "boolean");
            throughWater.addProperty("description", "Optional: set true only when you intentionally want to cross or enter water. Defaults to false.");
            properties.add("through_water", throughWater);
            final JsonObject replaceTarget = new JsonObject();
            replaceTarget.addProperty("type", "boolean");
            replaceTarget.addProperty("description", "Optional: replace an active movement destination. Defaults to false.");
            properties.add("replace_target", replaceTarget);

            // Optional absolute destination for long-distance point-to-point travel: walk to (to_x,
            // to_y, to_z) anywhere within ~8 chunks. The NPC walks there smoothly across turns.
            final JsonObject toX = new JsonObject();
            toX.addProperty("type", "integer");
            toX.addProperty("description", "Optional: absolute X of the destination to walk to (use with to_y and to_z).");
            properties.add("to_x", toX);
            final JsonObject toY = new JsonObject();
            toY.addProperty("type", "integer");
            toY.addProperty("description", "Optional: absolute Y of the destination to walk to (use with to_x and to_z).");
            properties.add("to_y", toY);
            final JsonObject toZ = new JsonObject();
            toZ.addProperty("type", "integer");
            toZ.addProperty("description", "Optional: absolute Z of the destination to walk to (use with to_x and to_y).");
            properties.add("to_z", toZ);

            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            // Synchronous fallback (e.g. if called directly on the server thread): run the async
            // version and block until it completes.
            try {
                return executeAsync(arguments).get();
            } catch (final java.util.concurrent.ExecutionException e) {
                final Throwable cause = e.getCause();
                if (cause instanceof RuntimeException re) {
                    throw re;
                }
                throw new RuntimeException(cause != null ? cause : e);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Interrupted while waiting for move to finish", e);
            }
        }

        @Override
        public CompletableFuture<String> executeAsync(final JsonObject arguments) {
            final String walk = arguments.has("walk") ? arguments.get("walk").getAsString().toLowerCase() : "";
            final String turn = arguments.has("turn") ? arguments.get("turn").getAsString().toLowerCase() : "";
            final int steps = arguments.has("steps") ? Math.max(1, Math.min(8, arguments.get("steps").getAsInt())) : 1;
            // to_y is optional: if the NPC gives only to_x/to_z, walk at its current Y. This keeps
            // coordinate moves working when the model omits the vertical coordinate.
            final boolean hasDestination = arguments.has("to_x") && arguments.has("to_z");
            final boolean throughWater = arguments.has("through_water") && arguments.get("through_water").getAsBoolean();
            final boolean replaceTarget = arguments.has("replace_target") && arguments.get("replace_target").getAsBoolean();

            if (walk.isEmpty() && turn.isEmpty() && !hasDestination) {
                return CompletableFuture.completedFuture(
                    "Error: provide at least one of 'walk' (forward/backward/left/right), 'turn' "
                    + "(north/south/east/west), or a destination (to_x, to_y, to_z).");
            }

            // Turn to face a compass direction first (if requested).
            if (!turn.isEmpty()) {
                final float yaw = switch (turn) {
                    case "north" -> 180.0F;
                    case "south" -> 0.0F;
                    case "east" -> 270.0F;
                    case "west" -> 90.0F;
                    default -> npc.getYRot();
                };
                npc.setYRot(yaw);
                npc.setYBodyRot(yaw);
                npc.setYHeadRot(yaw);
            }

            final NpcManager.NpcState state = NpcManager.getState(npc.getUUID());
            // The brain (NpcMob) pathfinding does NOT need NpcState — only the legacy hand-rolled
            // fallback does. So we must NOT error out here when state is null but a brain exists;
            // doing so broke LLM-directed moves ("movement state is unavailable") while autonomous
            // movement kept working. The state-null error is deferred to the legacy fallback below.
            if (walk.isEmpty() && !hasDestination) {
                return CompletableFuture.completedFuture("Turned to face " + npc.getDirection().getName()
                    + " at " + npc.blockPosition().toShortString() + ".");
            }

            // Point-to-point travel: walk to an absolute destination (anywhere within ~8 chunks).
            // Uses NpcMob's built-in pathfinding when available; falls back to the legacy
            // hand-rolled route system if the brain entity is not present.
            if (hasDestination) {
                final int destY = arguments.has("to_y") ? arguments.get("to_y").getAsInt() : npc.blockPosition().getY();
                final net.minecraft.core.BlockPos dest = new net.minecraft.core.BlockPos(
                    arguments.get("to_x").getAsInt(), destY, arguments.get("to_z").getAsInt());
                if (state != null && state.walkTarget != null && !replaceTarget) {
                    return movementInProgress(state);
                }
                final double distance = npc.position().distanceTo(net.minecraft.world.phys.Vec3.atCenterOf(dest));
                if (distance > 128) {
                    return CompletableFuture.completedFuture(
                        "That destination (" + dest.getX() + ", " + dest.getY() + ", " + dest.getZ()
                        + ") is too far away (over 8 chunks). Pick something closer.");
                }

                // Synchronous walk via the brain's built-in pathfinding: start the path and return a
                // future that completes on arrival (or timeout), so the next action waits for the walk.
                NpcMob brain = findNpcMobForNpc();
                // SELF-HEAL: if the brain (or state) is missing, try to restore it on the fly rather
                // than failing. This recovers the NPC from intermittent brain/state loss instead of
                // getting stuck with "movement state is unavailable".
                if (brain == null && npc.level() instanceof net.minecraft.server.level.ServerLevel sl) {
                    NpcManager.ensureBrainAndState(sl, npc);
                    brain = findNpcMobForNpc();
                    if (brain != null) {
                        LOGGER.info("[AI move] Self-healed missing brain for NPC {} — resuming move.",
                            npc.getUUID());
                    }
                }
                if (brain != null) {
                    // Face the destination.
                    final float yaw = (float) (Math.toDegrees(
                        Math.atan2(-(dest.getX() - npc.getX()), -(dest.getZ() - npc.getZ()))));
                    npc.setYRot(yaw);
                    npc.setYBodyRot(yaw);
                    npc.setYHeadRot(yaw);
                    final CompletableFuture<String> destWalk = NpcManager.startSyncWalk(
                        (net.minecraft.server.level.ServerLevel) npc.level(), npc, brain, dest);
                    return destWalk.thenApply(result -> "Walked toward (" + dest.getX() + ", " + dest.getY()
                        + ", " + dest.getZ() + ") from " + npc.blockPosition().toShortString()
                        + ". " + result);
                }
                // DIAGNOSTIC: log exactly what's missing when the move can't proceed, so we can pinpoint
                // intermittent brain/state loss instead of guessing.
                LOGGER.warn("[AI move] No brain for NPC {} after self-heal attempt. state={} brainFound={} pos={}",
                    npc.getUUID(), NpcManager.getState(npc.getUUID()) != null,
                    findNpcMobForNpc() != null, npc.blockPosition().toShortString());

                // Legacy fallback: hand-rolled route system. This path NEEDS NpcState; if it's null
                // (and no brain was available to handle the move), report the real error here.
                if (state == null) {
                    return CompletableFuture.completedFuture(
                        "Error: movement state is unavailable; no walk was started.");
                }
                final net.minecraft.world.phys.Vec3 target = net.minecraft.world.phys.Vec3.atCenterOf(dest);
                final boolean crossesWater = !throughWater && NpcManager.pathCrossesWater(npc, target);
                final boolean blockedByTerrain = NpcManager.pathCrossesBlockCollision(npc, target);
                final boolean needsRoute = crossesWater || blockedByTerrain;
                final java.util.List<net.minecraft.world.phys.Vec3> route =
                    needsRoute ? NpcManager.findDryRoute(npc, target) : null;
                if (needsRoute && route == null) {
                    return CompletableFuture.completedFuture(
                        "No safe supported route to that destination: the direct path crosses water or a solid obstacle. "
                        + "Do not repeat this destination; inspect perceive and choose a reachable waypoint.");
                }
                state.walkTarget = target;
                state.walkWaterWaypoints.clear();
                if (route != null) {
                    state.walkWaterWaypoints.addAll(route);
                }
                state.walkThroughWater = throughWater;
                // Budget: ~4 ticks per block of distance, plus slack for terrain.
                state.walkStepsRemaining = Math.max((int) (distance * 4) + 40,
                    route == null ? 0 : route.size() * 4 + 20);
                state.walkTickCounter = 0;
                // Face the destination.
                final float yaw = (float) (Math.toDegrees(Math.atan2(-(dest.getX() - npc.getX()), -(dest.getZ() - npc.getZ()))));
                npc.setYRot(yaw);
                npc.setYBodyRot(yaw);
                npc.setYHeadRot(yaw);
                return CompletableFuture.completedFuture(
                    "Started walking toward (" + dest.getX() + ", " + dest.getY() + ", " + dest.getZ()
                    + ") from " + npc.blockPosition().toShortString() + ". This is not arrival; check perceive "
                    + "before giving another move.");
            }

            // Walk in the requested direction relative to where the NPC now faces. The target is
            // `steps` blocks away in that direction, so "walk forward 3" actually walks 3 blocks.
            // This now routes through the NpcMob's built-in pathfinding (the same system the
            // coordinate destination uses). It previously set the legacy state.walkTarget, but that
            // hand-rolled tick handler was disabled, so direction moves did nothing.
            if (!walk.isEmpty()) {
                final net.minecraft.core.Direction facing = npc.getDirection();
                final net.minecraft.core.Direction walkDir = switch (walk) {
                    case "backward" -> facing.getOpposite();
                    case "left" -> facing.getClockWise();
                    case "right" -> facing.getCounterClockWise();
                    default -> facing; // forward
                };
                final net.minecraft.core.BlockPos target = npc.blockPosition().relative(walkDir, steps);
                if (state != null && state.walkTarget != null && !replaceTarget) {
                    return movementInProgress(state);
                }

                NpcMob brain = findNpcMobForNpc();
                // SELF-HEAL: restore a missing brain/state on the fly rather than failing.
                if (brain == null && npc.level() instanceof net.minecraft.server.level.ServerLevel sl) {
                    NpcManager.ensureBrainAndState(sl, npc);
                    brain = findNpcMobForNpc();
                }
                if (brain != null) {
                    final float yaw = (float) (Math.toDegrees(
                        Math.atan2(-(target.getX() - npc.getX()), -(target.getZ() - npc.getZ()))));
                    npc.setYRot(yaw);
                    npc.setYBodyRot(yaw);
                    npc.setYHeadRot(yaw);
                    // Synchronous walk: return a future that completes on arrival (or timeout).
                    final CompletableFuture<String> walkFuture = NpcManager.startSyncWalk(
                        (net.minecraft.server.level.ServerLevel) npc.level(), npc, brain, target);
                    return walkFuture.thenApply(result -> "Walked " + walk + " " + steps + " toward ("
                        + target.getX() + ", " + target.getY() + ", " + target.getZ()
                        + ") from " + npc.blockPosition().toShortString() + ". " + result);
                }

                // No brain entity: fall back to the legacy route system. This path NEEDS NpcState;
                // if it's null (and no brain was available), report the real error here.
                if (state == null) {
                    return CompletableFuture.completedFuture(
                        "Error: movement state is unavailable; no walk was started.");
                }
                final net.minecraft.world.phys.Vec3 targetCenter = net.minecraft.world.phys.Vec3.atCenterOf(target);
                final boolean crossesWater = !throughWater && NpcManager.pathCrossesWater(npc, targetCenter);
                final boolean blockedByTerrain = NpcManager.pathCrossesBlockCollision(npc, targetCenter);
                final boolean needsRoute = crossesWater || blockedByTerrain;
                final java.util.List<net.minecraft.world.phys.Vec3> route =
                    needsRoute ? NpcManager.findDryRoute(npc, targetCenter) : null;
                if (needsRoute && route == null) {
                    return CompletableFuture.completedFuture(
                        "No safe supported route for that move: the direct path crosses water or a solid obstacle. "
                        + "Do not repeat the same move; inspect perceive and choose a reachable waypoint.");
                }
                state.walkTarget = targetCenter;
                state.walkWaterWaypoints.clear();
                if (route != null) {
                    state.walkWaterWaypoints.addAll(route);
                }
                state.walkThroughWater = throughWater;
                state.walkStepsRemaining = Math.max((steps * 4) + 20,
                    route == null ? 0 : route.size() * 4 + 20);
                state.walkTickCounter = 0;
                return CompletableFuture.completedFuture(
                    "Started walking toward (" + target.getX() + ", " + target.getY() + ", " + target.getZ()
                    + ") from " + npc.blockPosition().toShortString() + ". This is not arrival; check perceive "
                    + "before giving another move.");
            }

            return CompletableFuture.completedFuture("Error: no movement was started.");
        }

        private CompletableFuture<String> movementInProgress(final NpcManager.NpcState state) {
            final net.minecraft.core.BlockPos destination =
                net.minecraft.core.BlockPos.containing(state.walkTarget);
            return CompletableFuture.completedFuture(
                "Already walking toward (" + destination.getX() + ", " + destination.getY() + ", "
                + destination.getZ() + "); you are currently at " + npc.blockPosition().toShortString()
                + ". Wait and use perceive to check progress. Set replace_target=true only to change course.");
        }
    }

    /**
     * jump — make the NPC hop, so it can clear 1-block ledges, get onto slabs/stairs, and climb out
     * of small holes. Without this the NPC could walk but got stuck at the base of any step up.
     */
    private final class JumpTool implements Tool {
        @Override
        public String name() {
            return "jump";
        }

        @Override
        public String description() {
            return "Jump (hop) in place or forward, to clear a 1-block ledge, get onto a slab or stairs, "
                + "or climb out of a small hole. Use this when there's a step up you can't walk onto.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", new JsonObject());
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            if (!npc.onGround()) {
                return "You are already in the air — you can't jump again until you land.";
            }
            // Give an upward impulse (vanilla jump power) plus a little forward momentum so it hops
            // over the ledge rather than straight up.
            final float jumpPower = 0.42F; // a bit above vanilla's ~0.42 for a reliable 1-block hop
            final net.minecraft.world.phys.Vec3 movement = npc.getDeltaMovement();
            final net.minecraft.core.Direction facing = npc.getDirection();
            npc.setDeltaMovement(
                movement.x + facing.getStepX() * 0.2,
                Math.max(jumpPower, movement.y),
                movement.z + facing.getStepZ() * 0.2
            );
            NpcData.addExhaustion(npc, 0.05F); // jumping costs exhaustion (vanilla: 0.05)
            return "Jumped. You should clear a 1-block step in the direction you're facing (" + facing.getName() + ").";
        }
    }

    /**
     * attack — let the NPC fight back (self-defense). It finds the nearest hostile mob within reach
     * (or a named target) and hits it with its equipped weapon (or bare hands). Without this the NPC
     * had no way to defend itself against zombies, skeletons, creepers, etc.
     */
    private final class AttackTool implements Tool {
        /** How far (in blocks) the NPC can reach to attack. */
        private static final double REACH = 4.0;
        /** Base damage when attacking bare-handed. */
        private static final float BARE_HAND_DAMAGE = 2.0F;

        @Override
        public String name() {
            return "attack";
        }

        @Override
        public String description() {
            return "Attack a target to defend yourself. By default it hits the nearest hostile mob "
                + "within reach using your equipped weapon (or bare hands). You can also name a specific "
                + "entity to attack. Use this when a zombie, skeleton, creeper, etc. is threatening you.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            final JsonObject target = new JsonObject();
            target.addProperty("type", "string");
            target.addProperty("description", "Optional: the name of a specific entity to attack. Omit to attack the nearest hostile mob.");
            properties.add("target", target);

            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final String targetName = arguments.has("target") ? arguments.get("target").getAsString().trim() : "";
            final net.minecraft.world.entity.Entity target = findAttackTarget(targetName);
            if (target == null) {
                return targetName.isEmpty()
                    ? "There are no hostile mobs within reach to attack."
                    : "I couldn't find a target named '" + targetName + "' within reach.";
            }

            // Determine damage from the equipped weapon (or bare hands).
            NpcManager.equipActionItem(npc, stack ->
                NpcManager.itemPathEndsWith(stack, "_sword")
                    || NpcManager.itemPathEndsWith(stack, "_axe")
                    || NpcManager.itemPathEndsWith(stack, "trident")
                    || NpcManager.itemPathEndsWith(stack, "mace"));
            final net.minecraft.world.item.ItemStack weapon = npc.getItemBySlot(net.minecraft.world.entity.EquipmentSlot.MAINHAND);
            float damage = BARE_HAND_DAMAGE;
            final String weaponName;
            if (!weapon.isEmpty()) {
                // Sum the weapon's attack-damage attribute modifiers on top of the base.
                final net.minecraft.world.item.component.ItemAttributeModifiers modifiers =
                    weapon.getOrDefault(net.minecraft.core.component.DataComponents.ATTRIBUTE_MODIFIERS,
                        net.minecraft.world.item.component.ItemAttributeModifiers.EMPTY);
                damage = (float) modifiers.compute(
                    net.minecraft.world.entity.ai.attributes.Attributes.ATTACK_DAMAGE, 1.0, net.minecraft.world.entity.EquipmentSlot.MAINHAND);
                weaponName = weapon.getDisplayName().getString();
            } else {
                weaponName = "bare hands";
            }

            // Face the target, then hit it.
            npc.lookAt(net.minecraft.commands.arguments.EntityAnchorArgument.Anchor.EYES,
                target.position().add(0, target.getBbHeight() / 2.0, 0));
            npc.swing(net.minecraft.world.InteractionHand.MAIN_HAND,
                net.minecraft.world.item.component.SwingAnimation.DEFAULT, true);
            final net.minecraft.world.damagesource.DamageSource damageSource = npc.damageSources().mobAttack(npc);
            final boolean hit = target.hurtOrSimulate(damageSource, damage);
            if (!hit) {
                return "I attacked the " + target.getName().getString() + " but it didn't take damage (maybe it's invulnerable or out of range).";
            }

            // Knockback away from the NPC.
            if (target instanceof net.minecraft.world.entity.LivingEntity livingTarget) {
                livingTarget.knockback(0.4, npc.getX() - target.getX(), npc.getZ() - target.getZ(), damageSource, damage, false);
            }
            NpcData.addExhaustion(npc, 0.1F); // attacking costs exhaustion (vanilla: 0.1)
            // Practice makes perfect: fighting improves the NPC's combat skill.
            NpcData.addSkillXp(npc, NpcData.SKILL_COMBAT, 8);

            final String targetName2 = target.getName().getString();
            if (target instanceof net.minecraft.world.entity.LivingEntity livingTarget2 && livingTarget2.isDeadOrDying()) {
                return "Attacked the " + targetName2 + " with " + weaponName + " for " + damage + " damage — it looks like that finished it off!";
            }
            final float remainingHealth = target instanceof net.minecraft.world.entity.LivingEntity livingTarget3 ? livingTarget3.getHealth() : 0.0F;
            return "Attacked the " + targetName2 + " with " + weaponName + " for " + damage + " damage. It has "
                + String.format("%.1f", remainingHealth) + " health left.";
        }

        /** Finds the attack target: a named entity within reach, else the nearest hostile mob within reach. */
        private net.minecraft.world.entity.Entity findAttackTarget(final String targetName) {
            final net.minecraft.world.entity.Entity self = npc;
            final net.minecraft.world.phys.AABB area = self.getBoundingBox().inflate(REACH, REACH, REACH);
            net.minecraft.world.entity.Entity best = null;
            double bestDistSq = Double.MAX_VALUE;
            for (final net.minecraft.world.entity.Entity entity : self.level().getEntities(self, area, e -> !e.isRemoved() && e.isAlive() && e instanceof net.minecraft.world.entity.LivingEntity)) {
                if (entity == self) {
                    continue;
                }
                if (!targetName.isEmpty()) {
                    // Match by name (case-insensitive).
                    if (entity.getName().getString().toLowerCase().contains(targetName.toLowerCase())) {
                        return entity;
                    }
                } else {
                    // Nearest hostile mob (Monster).
                    if (entity instanceof net.minecraft.world.entity.monster.Monster) {
                        final double distSq = entity.distanceToSqr(self);
                        if (distSq < bestDistSq) {
                            bestDistSq = distSq;
                            best = entity;
                        }
                    }
                }
            }
            return best;
        }
    }

    /**
     * craft — turn gathered resources into items using the vanilla crafting recipes (e.g. logs into
     * planks, planks into sticks, stone into tools). The NPC describes what it wants to make, and the
     * tool finds a matching recipe, consumes the ingredients from its inventory, and adds the result.
     *
     * <p>Implementation: for each crafting recipe, we build candidate grids from the items the NPC
     * actually has (single-item grids and simple two-item arrangements), test them with the recipe's
     * own {@code matches()}, and if one produces the desired result we consume the ingredients and add
     * the result. This avoids needing to know each recipe's exact ingredient layout.</p>
     */
    private final class CraftTool implements Tool {
        @Override
        public String name() {
            return "craft";
        }

        @Override
        public String description() {
            return "Craft an item from resources you have, using your OWN inventory's 2x2 crafting grid "
                + "(no crafting table needed). Describe what you want to make (e.g. 'oak_planks' from "
                + "logs, 'stick' from planks). The tool finds a matching recipe, consumes the ingredients "
                + "from your inventory, and gives you the result. For bigger 3x3 recipes (like tools), "
                + "use craft_table while standing near a crafting table.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            final JsonObject item = new JsonObject();
            item.addProperty("type", "string");
            item.addProperty("description", "What you want to craft (e.g. 'oak_planks', 'stick', 'wooden_pickaxe').");
            properties.add("item", item);

            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            final JsonArray required = new JsonArray();
            required.add("item");
            schema.add("required", required);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final String wanted = arguments.has("item") ? arguments.get("item").getAsString().trim().toLowerCase() : "";
            if (wanted.isEmpty()) {
                return "Error: 'item' is required (what do you want to craft?).";
            }

            // Resolve the desired result item.
            final net.minecraft.resources.Identifier resultId = net.minecraft.resources.Identifier.tryParse("minecraft:" + wanted);
            if (resultId == null) {
                return "Error: I don't recognize the item '" + wanted + "'.";
            }
            final net.minecraft.world.item.Item resultItem = net.minecraft.core.registries.BuiltInRegistries.ITEM.getValue(resultId);
            if (resultItem == null) {
                return "Error: couldn't find an item named '" + wanted + "'.";
            }

            final net.minecraft.server.MinecraftServer server = npc.level().getServer();
            if (server == null) {
                return "Error: crafting is only available on a server.";
            }
            final net.minecraft.world.item.crafting.RecipeManager recipes = server.getRecipeManager();

            // The distinct items the NPC has (one representative stack each).
            final java.util.List<net.minecraft.world.item.Item> inventoryItems = new java.util.ArrayList<>();
            final java.util.Set<net.minecraft.world.item.Item> seen = new java.util.HashSet<>();
            for (int slot = 0; slot < NpcData.INVENTORY_SIZE; slot++) {
                final net.minecraft.world.item.ItemStack stack = NpcData.getItem(npc, slot);
                if (!stack.isEmpty() && seen.add(stack.getItem())) {
                    inventoryItems.add(stack.getItem());
                }
            }

            // Inventory crafting uses the 2x2 grid only (like a player's own inventory). Bigger 3x3
            // recipes require a crafting table — use the craft_table tool for those.
            final int gridSize = 2;
            for (final net.minecraft.world.item.crafting.RecipeHolder<?> holder : recipes.getRecipes()) {
                if (!(holder.value() instanceof net.minecraft.world.item.crafting.CraftingRecipe recipe)) {
                    continue;
                }
                final java.util.List<net.minecraft.world.item.ItemStack> grid =
                    findMatchingGrid(recipe, inventoryItems, gridSize, resultItem);
                if (grid != null) {
                    consumeGridItems(recipe, grid, inventoryItems);
                    final net.minecraft.world.item.ItemStack result = recipe.assemble(
                        net.minecraft.world.item.crafting.CraftingInput.of(gridSize, gridSize, grid));
                    NpcData.addItem(npc, result);
                    if (npc.level().getServer() != null) {
                        NpcFileStorage.save(npc.level().getServer(), npc);
                    }
                    // Practice makes perfect: crafting improves the NPC's crafting skill.
                    NpcData.addSkillXp(npc, NpcData.SKILL_CRAFTING, 8);
                    return "Crafted " + result.getCount() + "x " + result.getDisplayName().getString() + " (2x2 inventory crafting).";
                }
            }

            // Build a helpful hint: list what the NPC actually has, and suggest the closest valid
            // recipe, so the LLM stops guessing at item names that don't exist.
            final StringBuilder hint = new StringBuilder();
            hint.append("I couldn't craft '").append(wanted).append("' with my 2x2 inventory grid. ");
            hint.append("Things I have: ").append(describeInventory(inventoryItems)).append(". ");
            hint.append("Common 2x2 recipes: 1 log -> 4 planks, 2 planks -> 4 sticks, 4 planks -> crafting_table. ");
            hint.append("If it's a bigger 3x3 recipe (like a tool), stand near a crafting table and use craft_table.");
            return hint.toString();
        }

        /**
         * Builds candidate grids from the NPC's items and returns the first grid for which the recipe
         * matches and produces the desired result. Candidates: single-item grids (each item filling the
         * grid, for recipes like logs->planks) and two-item arrangements (for sticks, tools, etc.).
         * Returns null if no arrangement works.
         */
        private java.util.List<net.minecraft.world.item.ItemStack> findMatchingGrid(
            final net.minecraft.world.item.crafting.CraftingRecipe recipe,
            final java.util.List<net.minecraft.world.item.Item> inventoryItems,
            final int gridSize,
            final net.minecraft.world.item.Item resultItem) {
            final int cellCount = gridSize * gridSize;
            final java.util.List<java.util.List<net.minecraft.world.item.ItemStack>> candidates = new java.util.ArrayList<>();

            // Single-cell grids: one item in a single cell, rest empty. This is what simple
            // 1-ingredient recipes need (e.g. 1 log -> 4 planks, 1 log -> wood). Without these, the
            // NPC could never craft planks from a single log.
            for (final net.minecraft.world.item.Item item : inventoryItems) {
                for (int cell = 0; cell < cellCount; cell++) {
                    final java.util.List<net.minecraft.world.item.ItemStack> grid = emptyGrid(cellCount);
                    grid.set(cell, new net.minecraft.world.item.ItemStack(item));
                    candidates.add(grid);
                }
            }

            // Full-grid single-item: fill the whole grid with one item type (for recipes like
            // 4x planks -> crafting table, or 9x blocks).
            for (final net.minecraft.world.item.Item item : inventoryItems) {
                final java.util.List<net.minecraft.world.item.ItemStack> grid = new java.util.ArrayList<>();
                for (int i = 0; i < cellCount; i++) {
                    grid.add(new net.minecraft.world.item.ItemStack(item));
                }
                candidates.add(grid);
            }

            // Two-item arrangements: A above B (vertical) and A then B (horizontal), rest empty.
            for (int a = 0; a < inventoryItems.size(); a++) {
                for (int b = a + 1; b < inventoryItems.size(); b++) {
                    final net.minecraft.world.item.Item itemA = inventoryItems.get(a);
                    final net.minecraft.world.item.Item itemB = inventoryItems.get(b);

                    final java.util.List<net.minecraft.world.item.ItemStack> gridV = emptyGrid(cellCount);
                    if (cellCount >= 2) {
                        gridV.set(0, new net.minecraft.world.item.ItemStack(itemA));
                        gridV.set(gridSize, new net.minecraft.world.item.ItemStack(itemB));
                    }
                    candidates.add(gridV);

                    final java.util.List<net.minecraft.world.item.ItemStack> gridH = emptyGrid(cellCount);
                    if (cellCount >= 2) {
                        gridH.set(0, new net.minecraft.world.item.ItemStack(itemA));
                        gridH.set(1, new net.minecraft.world.item.ItemStack(itemB));
                    }
                    candidates.add(gridH);
                }
            }

            for (final java.util.List<net.minecraft.world.item.ItemStack> grid : candidates) {
                try {
                    final net.minecraft.world.item.crafting.CraftingInput input =
                        net.minecraft.world.item.crafting.CraftingInput.of(gridSize, gridSize, grid);
                    if (recipe.matches(input, npc.level())) {
                        final net.minecraft.world.item.ItemStack result = recipe.assemble(input);
                        if (!result.isEmpty() && result.is(resultItem)) {
                            return grid;
                        }
                    }
                } catch (final RuntimeException ignored) {
                    // Some recipes throw on odd inputs; treat as no match.
                }
            }
            return null;
        }

        /** Creates an empty grid (all air) of the given cell count. */
        private java.util.List<net.minecraft.world.item.ItemStack> emptyGrid(final int cellCount) {
            final java.util.List<net.minecraft.world.item.ItemStack> grid = new java.util.ArrayList<>();
            for (int i = 0; i < cellCount; i++) {
                grid.add(net.minecraft.world.item.ItemStack.EMPTY);
            }
            return grid;
        }

        /**
         * Consumes the ingredients used by a successful craft: for each non-empty cell in the matched
         * grid, remove one of that item from the NPC's inventory.
         */
        private void consumeGridItems(
            final net.minecraft.world.item.crafting.CraftingRecipe recipe,
            final java.util.List<net.minecraft.world.item.ItemStack> grid,
            final java.util.List<net.minecraft.world.item.Item> inventoryItems) {
            for (final net.minecraft.world.item.ItemStack cell : grid) {
                if (!cell.isEmpty()) {
                    consumeOne(cell.getItem());
                }
            }
        }

        /** Removes one item of the given type from the NPC's inventory, if present. */
        private void consumeOne(final net.minecraft.world.item.Item item) {
            for (int slot = 0; slot < NpcData.INVENTORY_SIZE; slot++) {
                final net.minecraft.world.item.ItemStack stack = NpcData.getItem(npc, slot);
                if (!stack.isEmpty() && stack.getItem() == item) {
                    stack.shrink(1);
                    NpcData.setItem(npc, slot, stack.isEmpty() ? net.minecraft.world.item.ItemStack.EMPTY : stack);
                    return;
                }
            }
        }

        /**
         * Describes the NPC's inventory as a short comma-separated list of item names, used in the
         * craft-failure hint so the LLM knows what it actually has and stops guessing invalid names.
         */
        private String describeInventory(final java.util.List<net.minecraft.world.item.Item> items) {
            if (items.isEmpty()) {
                return "nothing (empty inventory)";
            }
            final StringBuilder sb = new StringBuilder();
            int shown = 0;
            for (final net.minecraft.world.item.Item item : items) {
                if (shown >= 12) {
                    sb.append("...");
                    break;
                }
                if (shown > 0) {
                    sb.append(", ");
                }
                final net.minecraft.resources.Identifier id =
                    net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(item);
                sb.append(id != null ? id.getPath() : item.toString());
                shown++;
            }
            return sb.toString();
        }
    }

    /**
     * craft_table — craft using a crafting table's 3x3 grid. Unlike the inventory's 2x2 craft tool,
     * this requires the NPC to be standing near a crafting table (like a player must be at a table
     * for 3x3 recipes such as tools). It searches 3x3 recipes against the NPC's inventory and consumes
     * the ingredients on success.
     */
    private final class CraftTableTool implements Tool {
        /** How far (in blocks) the NPC must be from a crafting table to use it. */
        private static final double TABLE_REACH = 5.0;

        @Override
        public String name() {
            return "craft_table";
        }

        @Override
        public String description() {
            return "Craft using a crafting table's 3x3 grid — for bigger recipes like tools (e.g. "
                + "'wooden_pickaxe', 'stone_sword'). You MUST be standing near a crafting table (within "
                + "a few blocks), just like a player must be at a table. Describe what you want to make.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            final JsonObject item = new JsonObject();
            item.addProperty("type", "string");
            item.addProperty("description", "What you want to craft (e.g. 'wooden_pickaxe', 'stone_sword').");
            properties.add("item", item);

            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            final JsonArray required = new JsonArray();
            required.add("item");
            schema.add("required", required);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final String wanted = arguments.has("item") ? arguments.get("item").getAsString().trim().toLowerCase() : "";
            if (wanted.isEmpty()) {
                return "Error: 'item' is required (what do you want to craft?).";
            }

            // Require a crafting table nearby (like a player must be at a table for 3x3 recipes).
            if (!isNearCraftingTable()) {
                return "There's no crafting table nearby. Walk up to a crafting table (within a few "
                    + "blocks) and try again — 3x3 recipes need a table, unlike the 2x2 inventory craft.";
            }

            // Resolve the desired result item.
            final net.minecraft.resources.Identifier resultId = net.minecraft.resources.Identifier.tryParse("minecraft:" + wanted);
            if (resultId == null) {
                return "Error: I don't recognize the item '" + wanted + "'.";
            }
            final net.minecraft.world.item.Item resultItem = net.minecraft.core.registries.BuiltInRegistries.ITEM.getValue(resultId);
            if (resultItem == null) {
                return "Error: couldn't find an item named '" + wanted + "'.";
            }

            final net.minecraft.server.MinecraftServer server = npc.level().getServer();
            if (server == null) {
                return "Error: crafting is only available on a server.";
            }
            final net.minecraft.world.item.crafting.RecipeManager recipes = server.getRecipeManager();

            // The distinct items the NPC has (one representative stack each).
            final java.util.List<net.minecraft.world.item.Item> inventoryItems = new java.util.ArrayList<>();
            final java.util.Set<net.minecraft.world.item.Item> seen = new java.util.HashSet<>();
            for (int slot = 0; slot < NpcData.INVENTORY_SIZE; slot++) {
                final net.minecraft.world.item.ItemStack stack = NpcData.getItem(npc, slot);
                if (!stack.isEmpty() && seen.add(stack.getItem())) {
                    inventoryItems.add(stack.getItem());
                }
            }

            // Crafting tables use the 3x3 grid.
            final int gridSize = 3;
            for (final net.minecraft.world.item.crafting.RecipeHolder<?> holder : recipes.getRecipes()) {
                if (!(holder.value() instanceof net.minecraft.world.item.crafting.CraftingRecipe recipe)) {
                    continue;
                }
                final java.util.List<net.minecraft.world.item.ItemStack> grid =
                    findMatchingGridForTable(recipe, inventoryItems, gridSize, resultItem);
                if (grid != null) {
                    consumeGridItemsForTable(recipe, grid, inventoryItems);
                    final net.minecraft.world.item.ItemStack result = recipe.assemble(
                        net.minecraft.world.item.crafting.CraftingInput.of(gridSize, gridSize, grid));
                    NpcData.addItem(npc, result);
                    if (npc.level().getServer() != null) {
                        NpcFileStorage.save(npc.level().getServer(), npc);
                    }
                    // Practice makes perfect: crafting improves the NPC's crafting skill.
                    NpcData.addSkillXp(npc, NpcData.SKILL_CRAFTING, 8);
                    return "Crafted " + result.getCount() + "x " + result.getDisplayName().getString() + " (3x3 crafting table).";
                }
            }

            return "I couldn't craft '" + wanted + "' at the crafting table — either there's no 3x3 recipe "
                + "for it, or I don't have the ingredients. Check what you have with perceive.";
        }

        /** Returns true if there's a crafting table within reach of the NPC. */
        private boolean isNearCraftingTable() {
            final net.minecraft.core.BlockPos origin = npc.blockPosition();
            final int radius = (int) Math.ceil(TABLE_REACH);
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dy = -radius; dy <= radius; dy++) {
                    for (int dz = -radius; dz <= radius; dz++) {
                        final net.minecraft.core.BlockPos pos = origin.offset(dx, dy, dz);
                        if (npc.level().getBlockState(pos).is(net.minecraft.world.level.block.Blocks.CRAFTING_TABLE)) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }

        /**
         * Builds candidate 3x3 grids from the NPC's items and returns the first grid for which the
         * recipe matches and produces the desired result. Covers single-item grids, two-item
         * arrangements, and three-in-a-row/column arrangements (for tools and other 3x3 recipes).
         */
        private java.util.List<net.minecraft.world.item.ItemStack> findMatchingGridForTable(
            final net.minecraft.world.item.crafting.CraftingRecipe recipe,
            final java.util.List<net.minecraft.world.item.Item> inventoryItems,
            final int gridSize,
            final net.minecraft.world.item.Item resultItem) {
            final int cellCount = gridSize * gridSize;
            final java.util.List<java.util.List<net.minecraft.world.item.ItemStack>> candidates = new java.util.ArrayList<>();

            // Single-cell grids: one item in a single cell, rest empty (for 1-ingredient recipes
            // like 1 log -> 4 planks that also work at a table).
            for (final net.minecraft.world.item.Item item : inventoryItems) {
                for (int cell = 0; cell < cellCount; cell++) {
                    final java.util.List<net.minecraft.world.item.ItemStack> grid = emptyGridForTable(cellCount);
                    grid.set(cell, new net.minecraft.world.item.ItemStack(item));
                    candidates.add(grid);
                }
            }

            // Full-grid single-item: fill the whole grid with one item type.
            for (final net.minecraft.world.item.Item item : inventoryItems) {
                final java.util.List<net.minecraft.world.item.ItemStack> grid = new java.util.ArrayList<>();
                for (int i = 0; i < cellCount; i++) {
                    grid.add(new net.minecraft.world.item.ItemStack(item));
                }
                candidates.add(grid);
            }

            // Two-item arrangements: vertical (A above B) and horizontal (A then B).
            for (int a = 0; a < inventoryItems.size(); a++) {
                for (int b = a + 1; b < inventoryItems.size(); b++) {
                    final net.minecraft.world.item.Item itemA = inventoryItems.get(a);
                    final net.minecraft.world.item.Item itemB = inventoryItems.get(b);

                    final java.util.List<net.minecraft.world.item.ItemStack> gridV = emptyGridForTable(cellCount);
                    gridV.set(0, new net.minecraft.world.item.ItemStack(itemA));
                    gridV.set(gridSize, new net.minecraft.world.item.ItemStack(itemB));
                    candidates.add(gridV);

                    final java.util.List<net.minecraft.world.item.ItemStack> gridH = emptyGridForTable(cellCount);
                    gridH.set(0, new net.minecraft.world.item.ItemStack(itemA));
                    gridH.set(1, new net.minecraft.world.item.ItemStack(itemB));
                    candidates.add(gridH);
                }
            }

            // Three-in-a-row arrangements (for tools like pickaxes: material across the top, sticks down).
            // Try all ordered triples of distinct items in the top row + middle/bottom stick column.
            for (int a = 0; a < inventoryItems.size(); a++) {
                for (int b = 0; b < inventoryItems.size(); b++) {
                    for (int c = 0; c < inventoryItems.size(); c++) {
                        if (a == b || b == c || a == c) {
                            continue;
                        }
                        final net.minecraft.world.item.Item mat = inventoryItems.get(a);
                        final net.minecraft.world.item.Item mid = inventoryItems.get(b);
                        final net.minecraft.world.item.Item bot = inventoryItems.get(c);
                        final java.util.List<net.minecraft.world.item.ItemStack> grid = emptyGridForTable(cellCount);
                        // Top row: material across.
                        grid.set(0, new net.minecraft.world.item.ItemStack(mat));
                        grid.set(1, new net.minecraft.world.item.ItemStack(mat));
                        grid.set(2, new net.minecraft.world.item.ItemStack(mat));
                        // Middle + bottom center: handle.
                        grid.set(4, new net.minecraft.world.item.ItemStack(mid));
                        grid.set(7, new net.minecraft.world.item.ItemStack(bot));
                        candidates.add(grid);
                    }
                }
            }

            for (final java.util.List<net.minecraft.world.item.ItemStack> grid : candidates) {
                try {
                    final net.minecraft.world.item.crafting.CraftingInput input =
                        net.minecraft.world.item.crafting.CraftingInput.of(gridSize, gridSize, grid);
                    if (recipe.matches(input, npc.level())) {
                        final net.minecraft.world.item.ItemStack result = recipe.assemble(input);
                        if (!result.isEmpty() && result.is(resultItem)) {
                            return grid;
                        }
                    }
                } catch (final RuntimeException ignored) {
                    // Some recipes throw on odd inputs; treat as no match.
                }
            }
            return null;
        }

        /** Creates an empty 3x3 grid (all air). */
        private java.util.List<net.minecraft.world.item.ItemStack> emptyGridForTable(final int cellCount) {
            final java.util.List<net.minecraft.world.item.ItemStack> grid = new java.util.ArrayList<>();
            for (int i = 0; i < cellCount; i++) {
                grid.add(net.minecraft.world.item.ItemStack.EMPTY);
            }
            return grid;
        }

        /**
         * Consumes the ingredients used by a successful table craft: for each non-empty cell in the
         * matched grid, remove one of that item from the NPC's inventory.
         */
        private void consumeGridItemsForTable(
            final net.minecraft.world.item.crafting.CraftingRecipe recipe,
            final java.util.List<net.minecraft.world.item.ItemStack> grid,
            final java.util.List<net.minecraft.world.item.Item> inventoryItems) {
            for (final net.minecraft.world.item.ItemStack cell : grid) {
                if (!cell.isEmpty()) {
                    consumeOneForTable(cell.getItem());
                }
            }
        }

        /** Removes one item of the given type from the NPC's inventory, if present. */
        private void consumeOneForTable(final net.minecraft.world.item.Item item) {
            for (int slot = 0; slot < NpcData.INVENTORY_SIZE; slot++) {
                final net.minecraft.world.item.ItemStack stack = NpcData.getItem(npc, slot);
                if (!stack.isEmpty() && stack.getItem() == item) {
                    stack.shrink(1);
                    NpcData.setItem(npc, slot, stack.isEmpty() ? net.minecraft.world.item.ItemStack.EMPTY : stack);
                    return;
                }
            }
        }
    }

    /**
     * equip — let the NPC hold or wear an item from its inventory (in its main hand, off hand, or an
     * armor slot). This gives visual feedback (the item is actually visible in the NPC's hand/on its
     * body) and makes mining/fighting/holding food feel real, like a player equipping gear.
     */
    private final class EquipTool implements Tool {
        @Override
        public String name() {
            return "equip";
        }

        @Override
        public String description() {
            return "Equip an item from your inventory so you are actually holding/wearing it. Specify the "
                + "item (e.g. 'wooden_pickaxe', 'sword', 'bread') and optionally the slot: mainhand "
                + "(default), offhand, head, chest, legs, or feet. The item becomes visible in your hand "
                + "or on your body. Use 'unequip' as the item to put the current main-hand item away.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            final JsonObject item = new JsonObject();
            item.addProperty("type", "string");
            item.addProperty("description", "The item to equip (e.g. 'wooden_pickaxe', 'bread'), or 'unequip' to put the main-hand item away.");
            properties.add("item", item);
            final JsonObject slot = new JsonObject();
            slot.addProperty("type", "string");
            final JsonArray slots = new JsonArray();
            slots.add("mainhand");
            slots.add("offhand");
            slots.add("head");
            slots.add("chest");
            slots.add("legs");
            slots.add("feet");
            slot.add("enum", slots);
            slot.addProperty("description", "Which slot to equip into (default mainhand).");
            properties.add("slot", slot);

            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            final JsonArray required = new JsonArray();
            required.add("item");
            schema.add("required", required);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final String itemArg = arguments.has("item") ? arguments.get("item").getAsString().trim().toLowerCase() : "";
            final String slotArg = arguments.has("slot") ? arguments.get("slot").getAsString().trim().toLowerCase() : "mainhand";
            if (itemArg.isEmpty()) {
                return "Error: 'item' is required.";
            }

            final net.minecraft.world.entity.EquipmentSlot slot = switch (slotArg) {
                case "offhand" -> net.minecraft.world.entity.EquipmentSlot.OFFHAND;
                case "head" -> net.minecraft.world.entity.EquipmentSlot.HEAD;
                case "chest" -> net.minecraft.world.entity.EquipmentSlot.CHEST;
                case "legs" -> net.minecraft.world.entity.EquipmentSlot.LEGS;
                case "feet" -> net.minecraft.world.entity.EquipmentSlot.FEET;
                default -> net.minecraft.world.entity.EquipmentSlot.MAINHAND;
            };

            // Unequip: clear the requested slot.
            if (itemArg.equals("unequip") || itemArg.equals("empty") || itemArg.equals("none")) {
                npc.setItemSlot(slot, net.minecraft.world.item.ItemStack.EMPTY);
                return "Unequipped the " + slotArg + " slot.";
            }

            // Find the item in the NPC's inventory (match by registry name or display name).
            int foundSlot = -1;
            for (int i = 0; i < NpcData.INVENTORY_SIZE; i++) {
                final net.minecraft.world.item.ItemStack stack = NpcData.getItem(npc, i);
                if (stack.isEmpty()) {
                    continue;
                }
                final String regName = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath();
                final String displayName = stack.getDisplayName().getString().toLowerCase();
                if (regName.equals(itemArg) || displayName.contains(itemArg)) {
                    foundSlot = i;
                    break;
                }
            }
            if (foundSlot < 0) {
                return "You don't have a '" + itemArg + "' in your inventory to equip.";
            }

            // Take one of the item and put it in the equipment slot.
            final net.minecraft.world.item.ItemStack stack = NpcData.getItem(npc, foundSlot);
            final net.minecraft.world.item.ItemStack toEquip = stack.copyWithCount(1);
            stack.shrink(1);
            NpcData.setItem(npc, foundSlot, stack.isEmpty() ? net.minecraft.world.item.ItemStack.EMPTY : stack);
            npc.setItemSlot(slot, toEquip);

            if (npc.level().getServer() != null) {
                NpcFileStorage.save(npc.level().getServer(), npc);
            }
            return "Equipped " + toEquip.getDisplayName().getString() + " in your " + slotArg + ". It's now visible in your hand/on your body.";
        }
    }

    /**
     * interact — let the NPC interact with blocks (open/close doors, flip levers, press buttons, lie
     * in beds). Vanilla block interaction is player-gated (it requires a Player instance, which the
     * Mannequin isn't), so this uses the public block APIs directly: DoorBlock.setOpen for doors, and
     * toggling the POWERED/OPEN state properties for levers/buttons/beds. The NPC targets the block it
     * is facing (or a relative offset), within reach.
     */
    private final class InteractTool implements Tool {
        /** How far (in blocks) the NPC can reach to interact. */
        private static final double REACH = 5.0;

        @Override
        public String name() {
            return "interact";
        }

        @Override
        public String description() {
            return "Interact with a block in front of you (or to your left/right/above/below): open or "
                + "close a door, flip a lever, press a button, or lie in a bed. Targets the block you "
                + "face by default. Use this to get through doors, activate mechanisms, or sleep.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            final JsonObject direction = new JsonObject();
            direction.addProperty("type", "string");
            final JsonArray dirs = new JsonArray();
            dirs.add("front");
            dirs.add("left");
            dirs.add("right");
            dirs.add("up");
            dirs.add("down");
            direction.add("enum", dirs);
            direction.addProperty("description", "Which block to interact with relative to you: front (default), left, right, up, or down.");
            properties.add("direction", direction);

            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final net.minecraft.world.level.Level level = npc.level();
            final net.minecraft.core.BlockPos feet = npc.blockPosition();
            final net.minecraft.core.Direction facing = npc.getDirection();

            final String dirArg = arguments.has("direction") ? arguments.get("direction").getAsString().toLowerCase() : "front";
            final net.minecraft.core.BlockPos target = switch (dirArg) {
                case "left" -> feet.relative(facing.getClockWise());
                case "right" -> feet.relative(facing.getCounterClockWise());
                case "up" -> feet.relative(net.minecraft.core.Direction.UP);
                case "down" -> feet.relative(net.minecraft.core.Direction.DOWN);
                default -> feet.relative(facing); // front
            };

            // Reach check.
            if (target.distToCenterSqr(npc.position()) > REACH * REACH) {
                return "That block (" + target.getX() + ", " + target.getY() + ", " + target.getZ() + ") is too far away. Move closer and try again.";
            }

            final net.minecraft.world.level.block.state.BlockState state = level.getBlockState(target);
            if (state.isAir()) {
                return "There's no block to interact with at (" + target.getX() + ", " + target.getY() + ", " + target.getZ() + ").";
            }
            final String protectedMessage = territoryBlockMessage(level, target, Region.load(server));
            if (protectedMessage != null) {
                return protectedMessage;
            }
            final net.minecraft.world.level.block.Block block = state.getBlock();
            final String blockName = block.getName().getString();

            // Doors: toggle open/close via the public DoorBlock.setOpen API.
            if (block instanceof net.minecraft.world.level.block.DoorBlock doorBlock) {
                doorBlock.setOpen(npc, level, state, target, !doorBlock.isOpen(state));
                return "Opened/closed the " + blockName + " at (" + target.getX() + ", " + target.getY() + ", " + target.getZ() + ").";
            }

            // Trapdoors: toggle open/close via the OPEN state property.
            if (block instanceof net.minecraft.world.level.block.TrapDoorBlock) {
                final net.minecraft.world.level.block.state.BlockState newState = state.cycle(net.minecraft.world.level.block.state.properties.BlockStateProperties.OPEN);
                level.setBlock(target, newState, 3);
                level.gameEvent(npc, net.minecraft.world.level.gameevent.GameEvent.BLOCK_CHANGE, target);
                return "Opened/closed the " + blockName + " at (" + target.getX() + ", " + target.getY() + ", " + target.getZ() + ").";
            }

            // Levers / buttons: toggle the POWERED state property.
            if (block instanceof net.minecraft.world.level.block.LeverBlock) {
                final net.minecraft.world.level.block.state.BlockState newState = state.cycle(net.minecraft.world.level.block.state.properties.BlockStateProperties.POWERED);
                level.setBlock(target, newState, 3);
                level.gameEvent(npc, newState.getValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.POWERED)
                    ? net.minecraft.world.level.gameevent.GameEvent.BLOCK_ACTIVATE : net.minecraft.world.level.gameevent.GameEvent.BLOCK_DEACTIVATE, target);
                return "Flipped the " + blockName + " at (" + target.getX() + ", " + target.getY() + ", " + target.getZ() + ").";
            }
            if (block instanceof net.minecraft.world.level.block.ButtonBlock) {
                // Buttons are momentary; just emit the activate event (they reset on their own).
                level.gameEvent(npc, net.minecraft.world.level.gameevent.GameEvent.BLOCK_ACTIVATE, target);
                return "Pressed the " + blockName + " at (" + target.getX() + ", " + target.getY() + ", " + target.getZ() + ").";
            }

            // Beds: lying in a bed is handled by the physical-sleep system; for now, report it.
            if (block instanceof net.minecraft.world.level.block.BedBlock) {
                return "You're next to a " + blockName + ". (Lying in it to sleep is a separate action.)";
            }

            // Chests / other containers: report (opening a chest UI is player-only; contents can be
            // accessed via the inventory tools if needed).
            if (state.hasBlockEntity() && (blockName.toLowerCase().contains("chest") || blockName.toLowerCase().contains("barrel"))) {
                return "You're next to a " + blockName + ". (Opening its container UI is player-only, but you can take items from it if needed.)";
            }

            return "The " + blockName + " at (" + target.getX() + ", " + target.getY() + ", " + target.getZ() + ") isn't something I can interact with (yet).";
        }
    }

    /**
     * give_drop — let the NPC give an item to a nearby player (gift/trade) or drop it on the ground.
     * This is how the NPC interacts with players and clears its inventory legitimately, instead of
     * abusing /give. Specify the item, an optional count, and whether to give it to a player (by name)
     * or just drop it.
     */
    private final class GiveDropTool implements Tool {
        /** How far (in blocks) a player must be to receive a gifted item. */
        private static final double GIVE_REACH = 8.0;

        @Override
        public String name() {
            return "give_drop";
        }

        @Override
        public String description() {
            return "Give an item from your inventory to a nearby player (to gift or trade), or drop it on "
                + "the ground. Specify the item (e.g. 'bread', 'oak_planks'), an optional count, and "
                + "optionally a player name to give it to. If no player is named (or none is nearby), it "
                + "drops the item at your feet.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            final JsonObject item = new JsonObject();
            item.addProperty("type", "string");
            item.addProperty("description", "The item to give or drop (e.g. 'bread', 'oak_planks').");
            properties.add("item", item);
            final JsonObject count = new JsonObject();
            count.addProperty("type", "integer");
            count.addProperty("description", "Optional: how many to give/drop (default 1).");
            properties.add("count", count);
            final JsonObject toPlayer = new JsonObject();
            toPlayer.addProperty("type", "string");
            toPlayer.addProperty("description", "Optional: the name of a player to give the item to. If omitted or not nearby, the item is dropped.");
            properties.add("to_player", toPlayer);

            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            final JsonArray required = new JsonArray();
            required.add("item");
            schema.add("required", required);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final String itemArg = arguments.has("item") ? arguments.get("item").getAsString().trim().toLowerCase() : "";
            final int count = arguments.has("count") ? Math.max(1, arguments.get("count").getAsInt()) : 1;
            final String toPlayer = arguments.has("to_player") ? arguments.get("to_player").getAsString().trim() : "";
            if (itemArg.isEmpty()) {
                return "Error: 'item' is required.";
            }

            // Find the item in the NPC's inventory (match by registry name or display name).
            int foundSlot = -1;
            for (int i = 0; i < NpcData.INVENTORY_SIZE; i++) {
                final net.minecraft.world.item.ItemStack stack = NpcData.getItem(npc, i);
                if (stack.isEmpty()) {
                    continue;
                }
                final String regName = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath();
                final String displayName = stack.getDisplayName().getString().toLowerCase();
                if (regName.equals(itemArg) || displayName.contains(itemArg)) {
                    foundSlot = i;
                    break;
                }
            }
            if (foundSlot < 0) {
                return "You don't have a '" + itemArg + "' in your inventory to give or drop.";
            }

            // Take up to `count` of the item (capped by what's available).
            final net.minecraft.world.item.ItemStack available = NpcData.getItem(npc, foundSlot);
            final int take = Math.min(count, available.getCount());
            final net.minecraft.world.item.ItemStack toMove = available.copyWithCount(take);
            available.shrink(take);
            NpcData.setItem(npc, foundSlot, available.isEmpty() ? net.minecraft.world.item.ItemStack.EMPTY : available);

            // Try to give it to a nearby named player; otherwise drop it.
            if (!toPlayer.isEmpty()) {
                for (final net.minecraft.server.level.ServerPlayer player : server.getPlayerList().getPlayers()) {
                    if (player.distanceTo(npc) > GIVE_REACH) {
                        continue;
                    }
                    if (player.getGameProfile().name().equalsIgnoreCase(toPlayer)) {
                        if (!player.getInventory().add(toMove)) {
                            // Inventory full: drop it at the player's feet instead of losing it.
                            player.drop(toMove, false, net.minecraft.util.Prediction.PREDICTED);
                            return "Tried to give " + take + "x " + toMove.getDisplayName().getString() + " to "
                                + player.getGameProfile().name() + ", but their inventory was full — dropped it for them.";
                        }
                        if (npc.level().getServer() != null) {
                            NpcFileStorage.save(npc.level().getServer(), npc);
                        }
                        return "Gave " + take + "x " + toMove.getDisplayName().getString() + " to " + player.getGameProfile().name() + ".";
                    }
                }
                // Named player not found/nearby: drop the item so it isn't lost.
                npc.drop(toMove, false, net.minecraft.util.Prediction.PREDICTED);
                if (npc.level().getServer() != null) {
                    NpcFileStorage.save(npc.level().getServer(), npc);
                }
                return "Couldn't find a player named '" + toPlayer + "' nearby, so I dropped " + take + "x "
                    + toMove.getDisplayName().getString() + " instead.";
            }

            // No player named: drop the item at the NPC's feet.
            npc.drop(toMove, false, net.minecraft.util.Prediction.PREDICTED);
            if (npc.level().getServer() != null) {
                NpcFileStorage.save(npc.level().getServer(), npc);
            }
            return "Dropped " + take + "x " + toMove.getDisplayName().getString() + ".";
        }
    }

    /**
     * emote — let the NPC express itself with body language: wave, nod, shake its head, crouch, or
     * point. This adds personality and non-verbal communication on top of the say tool, making the
     * NPC feel more alive. Uses the entity's swing animation and pose.
     */
    private final class EmoteTool implements Tool {
        @Override
        public String name() {
            return "emote";
        }

        @Override
        public String description() {
            return "Express yourself with body language: wave, nod, shake_head, crouch, stand, point, or "
                + "shrug. Use these alongside speech to add personality and non-verbal communication.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            final JsonObject emote = new JsonObject();
            emote.addProperty("type", "string");
            final JsonArray emotes = new JsonArray();
            emotes.add("wave");
            emotes.add("nod");
            emotes.add("shake_head");
            emotes.add("crouch");
            emotes.add("stand");
            emotes.add("point");
            emotes.add("shrug");
            emote.add("enum", emotes);
            emote.addProperty("description", "The emote to perform.");
            properties.add("emote", emote);

            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            final JsonArray required = new JsonArray();
            required.add("emote");
            schema.add("required", required);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final String emote = arguments.has("emote") ? arguments.get("emote").getAsString().trim().toLowerCase() : "";
            if (emote.isEmpty()) {
                return "Error: 'emote' is required (wave, nod, shake_head, crouch, stand, point, shrug).";
            }

            switch (emote) {
                case "wave" -> {
                    // Swing the arm a few times (a wave).
                    npc.swing(net.minecraft.world.InteractionHand.MAIN_HAND,
                        net.minecraft.world.item.component.SwingAnimation.DEFAULT, true);
                    return "You wave your arm in greeting.";
                }
                case "nod" -> {
                    // Nod: tilt the head down and back up (adjust pitch).
                    final float originalPitch = npc.getXRot();
                    npc.setXRot(originalPitch + 20.0F);
                    return "You nod your head.";
                }
                case "shake_head" -> {
                    // Shake: turn the head left and right (adjust yaw).
                    final float originalYaw = npc.getYRot();
                    npc.setYRot(originalYaw + 25.0F);
                    return "You shake your head side to side.";
                }
                case "crouch" -> {
                    npc.setPose(net.minecraft.world.entity.Pose.CROUCHING);
                    return "You crouch down.";
                }
                case "stand" -> {
                    npc.setPose(net.minecraft.world.entity.Pose.STANDING);
                    return "You stand up straight.";
                }
                case "point" -> {
                    // Point forward: swing the arm and face straight ahead.
                    npc.swing(net.minecraft.world.InteractionHand.MAIN_HAND,
                        net.minecraft.world.item.component.SwingAnimation.DEFAULT, true);
                    return "You point forward.";
                }
                case "shrug" -> {
                    // Shrug: a little hop + arm swing (best-effort non-verbal "I don't know").
                    npc.swing(net.minecraft.world.InteractionHand.MAIN_HAND,
                        net.minecraft.world.item.component.SwingAnimation.DEFAULT, true);
                    return "You shrug.";
                }
                default -> {
                    return "Error: unknown emote '" + emote + "'. Use wave, nod, shake_head, crouch, stand, point, or shrug.";
                }
            }
        }
    }

    /**
     * describe_self — let the NPC look at itself: its name, what it's holding/wearing, its health and
     * hunger, and a summary of its inventory. This deepens the NPC's sense of identity and self-awareness.
     */
    private final class DescribeSelfTool implements Tool {
        @Override
        public String name() {
            return "describe_self";
        }

        @Override
        public String description() {
            return "Describe yourself: your name, what you're holding and wearing, your health and hunger, "
                + "and a summary of what's in your inventory. Use this to be aware of your own state and appearance.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", new JsonObject());
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final StringBuilder sb = new StringBuilder();

            // Name and identity.
            final String name = npc.getCustomName() != null ? npc.getCustomName().getString() : "(unnamed)";
            sb.append("You are ").append(name).append(", an AI Player.\n");

            // Health and hunger.
            sb.append("Health: ").append(String.format("%.1f", npc.getHealth())).append("/").append(String.format("%.1f", npc.getMaxHealth()))
                .append(". Hunger: ").append(NpcData.getHunger(npc)).append("/20.\n");

            // What you're holding / wearing.
            sb.append("You are holding: ");
            final net.minecraft.world.item.ItemStack mainHand = npc.getItemBySlot(net.minecraft.world.entity.EquipmentSlot.MAINHAND);
            final net.minecraft.world.item.ItemStack offHand = npc.getItemBySlot(net.minecraft.world.entity.EquipmentSlot.OFFHAND);
            sb.append(mainHand.isEmpty() ? "nothing" : mainHand.getDisplayName().getString());
            if (!offHand.isEmpty()) {
                sb.append(" (and ").append(offHand.getDisplayName().getString()).append(" in your off hand)");
            }
            sb.append(".\n");

            sb.append("You are wearing: ");
            boolean wearingAnything = false;
            final StringBuilder armor = new StringBuilder();
            for (final net.minecraft.world.entity.EquipmentSlot slot : new net.minecraft.world.entity.EquipmentSlot[] {
                net.minecraft.world.entity.EquipmentSlot.HEAD, net.minecraft.world.entity.EquipmentSlot.CHEST,
                net.minecraft.world.entity.EquipmentSlot.LEGS, net.minecraft.world.entity.EquipmentSlot.FEET}) {
                final net.minecraft.world.item.ItemStack piece = npc.getItemBySlot(slot);
                if (!piece.isEmpty()) {
                    if (!armor.isEmpty()) {
                        armor.append(", ");
                    }
                    armor.append(piece.getDisplayName().getString());
                    wearingAnything = true;
                }
            }
            sb.append(wearingAnything ? armor : "nothing").append(".\n");

            // Inventory summary.
            sb.append("Your inventory: ");
            int entries = 0;
            for (int slot = 0; slot < NpcData.INVENTORY_SIZE; slot++) {
                final net.minecraft.world.item.ItemStack stack = NpcData.getItem(npc, slot);
                if (stack.isEmpty()) {
                    continue;
                }
                if (entries > 0) {
                    sb.append(", ");
                }
                sb.append(stack.getCount()).append("x ").append(stack.getDisplayName().getString());
                entries++;
                if (entries >= 12) {
                    sb.append(", ...");
                    break;
                }
            }
            if (entries == 0) {
                sb.append("(empty)");
            }

            return sb.toString();
        }
    }

    /**
     * sleep — let the NPC physically sleep in a nearby bed. Sleeping in a bed is the in-game trigger
     * for the NPC's "sleep" (compaction) system: it lies down, and when it wakes, its session has been
     * compacted into a continuity summary and its memories verified. This ties the physical act of
     * sleeping to the mental sleep/compaction system.
     */
    private final class SleepTool implements Tool {
        /** How far (in blocks) the NPC must be from a bed to sleep in it. */
        private static final double BED_REACH = 5.0;

        @Override
        public String name() {
            return "sleep";
        }

        @Override
        public String description() {
            return "Sleep in a nearby bed. Lying down in a bed triggers your 'sleep' (compaction): when "
                + "you wake, your session is summarized and your memories are verified. You must be near "
                + "a bed. Use this at night or when you want to rest and tidy your mind.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", new JsonObject());
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            // Find a nearby bed.
            final net.minecraft.core.BlockPos bedPos = findNearbyBed();
            if (bedPos == null) {
                return "There's no bed nearby to sleep in. Place or find a bed, then try again.";
            }

            // Lie down in the bed (public LivingEntity.startSleeping works for any entity).
            final boolean started = npc.startSleeping(bedPos);
            if (!started) {
                return "I couldn't sleep in that bed (maybe it's occupied or blocked).";
            }

            // Trigger the mental sleep (compaction + memory verification) — this is the "REM" that
            // happens while the NPC is asleep. Run it off-thread so it doesn't lag the game.
            final net.minecraft.server.MinecraftServer server = npc.level().getServer();
            if (server != null) {
                final net.minecraft.world.entity.decoration.Mannequin npcRef = npc;
                net.minecraft.util.Util.backgroundExecutor().execute(() -> {
                    try {
                        final NpcConfig config = NpcConfig.load(server);
                        if (config.isConfigured()) {
                            final NpcCompaction compaction = new NpcCompaction(server, npcRef, config, new com.example.aiplayer.llm.LlmClient());
                            compaction.sleep();
                        }
                    } catch (final Exception e) {
                        // Compaction failure shouldn't break the sleep; log and continue.
                    }
                });
            }

            return "You lie down in the bed and fall asleep. While you sleep, your mind compacts your "
                + "recent experiences into a summary and verifies your memories. You'll wake rested.";
        }

        /** Finds a nearby unoccupied bed within reach, or null if there is none. */
        private net.minecraft.core.BlockPos findNearbyBed() {
            final net.minecraft.core.BlockPos origin = npc.blockPosition();
            final int radius = (int) Math.ceil(BED_REACH);
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dy = -radius; dy <= radius; dy++) {
                    for (int dz = -radius; dz <= radius; dz++) {
                        final net.minecraft.core.BlockPos pos = origin.offset(dx, dy, dz);
                        final net.minecraft.world.level.block.state.BlockState state = npc.level().getBlockState(pos);
                        if (state.getBlock() instanceof net.minecraft.world.level.block.BedBlock
                            && !state.getValue(net.minecraft.world.level.block.BedBlock.OCCUPIED)) {
                            return pos;
                        }
                    }
                }
            }
            return null;
        }
    }

    /**
     * smelt — let the NPC smelt an item using a furnace (e.g. raw iron into iron ingots, sand into
     * glass, raw food into cooked food). Like the crafting table, this requires the NPC to be near a
     * furnace. It finds a smelting recipe matching an item in the NPC's inventory, consumes the input,
     * and adds the result.
     */
    private final class SmeltTool implements Tool {
        /** How far (in blocks) the NPC must be from a furnace to use it. */
        private static final double FURNACE_REACH = 5.0;

        @Override
        public String name() {
            return "smelt";
        }

        @Override
        public String description() {
            return "Smelt an item using a furnace — e.g. raw_iron into iron_ingot, sand into glass, or "
                + "raw beef into cooked_beef. You MUST be standing near a furnace (within a few blocks), "
                + "just like a player must be at a furnace. Describe what you want to smelt (e.g. "
                + "'iron_ingot', 'glass', 'cooked_beef').";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            final JsonObject item = new JsonObject();
            item.addProperty("type", "string");
            item.addProperty("description", "What you want to smelt (e.g. 'iron_ingot', 'glass', 'cooked_beef').");
            properties.add("item", item);

            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            final JsonArray required = new JsonArray();
            required.add("item");
            schema.add("required", required);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final String wanted = arguments.has("item") ? arguments.get("item").getAsString().trim().toLowerCase() : "";
            if (wanted.isEmpty()) {
                return "Error: 'item' is required (what do you want to smelt?).";
            }

            // Require a furnace nearby (like a player must be at a furnace).
            if (!isNearFurnace()) {
                return "There's no furnace nearby. Walk up to a furnace (within a few blocks) and try "
                    + "again — smelting needs a furnace, like the crafting table needs a table.";
            }

            // Resolve the desired result item.
            final net.minecraft.resources.Identifier resultId = net.minecraft.resources.Identifier.tryParse("minecraft:" + wanted);
            if (resultId == null) {
                return "Error: I don't recognize the item '" + wanted + "'.";
            }
            final net.minecraft.world.item.Item resultItem = net.minecraft.core.registries.BuiltInRegistries.ITEM.getValue(resultId);
            if (resultItem == null) {
                return "Error: couldn't find an item named '" + wanted + "'.";
            }

            final net.minecraft.server.MinecraftServer server = npc.level().getServer();
            if (server == null) {
                return "Error: smelting is only available on a server.";
            }
            final net.minecraft.world.item.crafting.RecipeManager recipes = server.getRecipeManager();

            // Search smelting recipes for one that produces the desired item from something in the
            // NPC's inventory. Smelting takes a single input item.
            for (final net.minecraft.world.item.crafting.RecipeHolder<?> holder : recipes.getRecipes()) {
                if (!(holder.value() instanceof net.minecraft.world.item.crafting.AbstractCookingRecipe recipe)) {
                    continue;
                }
                // Check the result matches what we want.
                final net.minecraft.world.item.ItemStack result = recipe.assemble(
                    new net.minecraft.world.item.crafting.SingleRecipeInput(net.minecraft.world.item.ItemStack.EMPTY));
                if (result.isEmpty() || !result.is(resultItem)) {
                    continue;
                }
                // Check the NPC has the required input item.
                final net.minecraft.world.item.crafting.Ingredient input = recipe.input();
                for (int slot = 0; slot < NpcData.INVENTORY_SIZE; slot++) {
                    final net.minecraft.world.item.ItemStack stack = NpcData.getItem(npc, slot);
                    if (stack.isEmpty() || !input.test(stack)) {
                        continue;
                    }
                    // Consume one input and add the result.
                    stack.shrink(1);
                    NpcData.setItem(npc, slot, stack.isEmpty() ? net.minecraft.world.item.ItemStack.EMPTY : stack);
                    NpcData.addItem(npc, result.copy());
                    if (npc.level().getServer() != null) {
                        NpcFileStorage.save(npc.level().getServer(), npc);
                    }
                    return "Smelted " + result.getCount() + "x " + result.getDisplayName().getString() + " (at the furnace).";
                }
            }

            return "I couldn't smelt '" + wanted + "' — either there's no smelting recipe for it, or I "
                + "don't have the right input in my inventory. Check what you have with perceive.";
        }

        /** Returns true if there's a furnace within reach of the NPC. */
        private boolean isNearFurnace() {
            final net.minecraft.core.BlockPos origin = npc.blockPosition();
            final int radius = (int) Math.ceil(FURNACE_REACH);
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dy = -radius; dy <= radius; dy++) {
                    for (int dz = -radius; dz <= radius; dz++) {
                        final net.minecraft.core.BlockPos pos = origin.offset(dx, dy, dz);
                        final net.minecraft.world.level.block.state.BlockState state = npc.level().getBlockState(pos);
                        if (state.is(net.minecraft.world.level.block.Blocks.FURNACE)
                            || state.is(net.minecraft.world.level.block.Blocks.BLAST_FURNACE)
                            || state.is(net.minecraft.world.level.block.Blocks.SMOKER)) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }
    }

    /**
     * use_item — let the NPC use the item it's holding on a target block, like a player right-clicks:
     * fill/empty a bucket (water/lava), light a block with flint & steel, use a potion on something,
     * etc. Uses the non-player UseOnContext path so it works for the Mannequin (which isn't a Player).
     * The NPC must be holding the item (equip it first) and target a block in front of it.
     */
    private final class UseItemTool implements Tool {
        /** How far (in blocks) the NPC can reach to use an item on a block. */
        private static final double REACH = 5.0;

        @Override
        public String name() {
            return "use_item";
        }

        @Override
        public String description() {
            return "Use the item you're holding on a block, like a player right-clicks: fill or empty a "
                + "bucket (water/lava), light a block with flint & steel, use a potion, etc. Equip the item "
                + "first (use the equip tool), then target a block in front of you (or left/right/up/down).";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            final JsonObject direction = new JsonObject();
            direction.addProperty("type", "string");
            final JsonArray dirs = new JsonArray();
            dirs.add("front");
            dirs.add("left");
            dirs.add("right");
            dirs.add("up");
            dirs.add("down");
            direction.add("enum", dirs);
            direction.addProperty("description", "Which block to use the item on relative to you: front (default), left, right, up, or down.");
            properties.add("direction", direction);

            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final net.minecraft.world.item.ItemStack held = npc.getItemBySlot(net.minecraft.world.entity.EquipmentSlot.MAINHAND);
            if (held.isEmpty()) {
                return "You're not holding anything. Equip an item first (use the equip tool), then use it.";
            }

            // Determine the target block (relative to where the NPC faces).
            final net.minecraft.core.BlockPos feet = npc.blockPosition();
            final net.minecraft.core.Direction facing = npc.getDirection();
            final String dirArg = arguments.has("direction") ? arguments.get("direction").getAsString().toLowerCase() : "front";
            final net.minecraft.core.BlockPos target = switch (dirArg) {
                case "left" -> feet.relative(facing.getClockWise());
                case "right" -> feet.relative(facing.getCounterClockWise());
                case "up" -> feet.relative(net.minecraft.core.Direction.UP);
                case "down" -> feet.relative(net.minecraft.core.Direction.DOWN);
                default -> feet.relative(facing); // front
            };

            // Reach check.
            if (target.distToCenterSqr(npc.position()) > REACH * REACH) {
                return "That block (" + target.getX() + ", " + target.getY() + ", " + target.getZ() + ") is too far away. Move closer and try again.";
            }

            // Build a non-player UseOnContext (the Mannequin isn't a Player) and let the held item use
            // itself on the target block.
            final net.minecraft.world.phys.BlockHitResult hitResult = new net.minecraft.world.phys.BlockHitResult(
                net.minecraft.world.phys.Vec3.atCenterOf(target), facing, target, false);
            final net.minecraft.world.item.context.UseOnContext context =
                net.minecraft.world.item.context.UseOnContext.nonPlayer(npc.level(), held, hitResult);

            final net.minecraft.world.InteractionResult result = held.getItem().useOn(context);
            if (result instanceof net.minecraft.world.InteractionResult.Success) {
                // Mirror inventory changes (e.g. bucket filled/emptied) to the NPC's persisted inventory.
                if (npc.level().getServer() != null) {
                    NpcFileStorage.save(npc.level().getServer(), npc);
                }
                return "Used " + held.getDisplayName().getString() + " on the block at ("
                    + target.getX() + ", " + target.getY() + ", " + target.getZ() + ").";
            }
            return "Using " + held.getDisplayName().getString() + " on that block didn't do anything (maybe it's not the right item for that block).";
        }
    }

    /**
     * animal — let the NPC interact with animals the way a rancher would: shear a sheep, milk a cow,
     * tame a wolf, or breed two animals. The NPC targets the nearest (or named) animal within reach and
     * performs the requested action. This adds an "animal husbandry" slice to the NPC's life.
     */
    private final class AnimalTool implements Tool {
        /** How far (in blocks) the NPC can reach to interact with an animal. */
        private static final double REACH = 5.0;

        @Override
        public String name() {
            return "animal";
        }

        @Override
        public String description() {
            return "Interact with an animal: shear a sheep (get wool), milk a cow, tame a wolf, or breed "
                + "two animals. Specify the action (shear/milk/tame/breed) and optionally the animal by "
                + "name; by default it uses the nearest animal within reach.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            final JsonObject action = new JsonObject();
            action.addProperty("type", "string");
            final JsonArray actions = new JsonArray();
            actions.add("shear");
            actions.add("milk");
            actions.add("tame");
            actions.add("breed");
            action.add("enum", actions);
            action.addProperty("description", "What to do: shear (wool), milk (cow), tame (wolf), or breed.");
            properties.add("action", action);
            final JsonObject animal = new JsonObject();
            animal.addProperty("type", "string");
            animal.addProperty("description", "Optional: the name of the animal to interact with. Omit to use the nearest animal within reach.");
            properties.add("animal", animal);

            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            final JsonArray required = new JsonArray();
            required.add("action");
            schema.add("required", required);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final String action = arguments.has("action") ? arguments.get("action").getAsString().trim().toLowerCase() : "";
            final String animalName = arguments.has("animal") ? arguments.get("animal").getAsString().trim() : "";
            if (action.isEmpty()) {
                return "Error: 'action' is required (shear, milk, tame, or breed).";
            }

            final net.minecraft.world.entity.Entity target = findAnimal(animalName);
            if (target == null) {
                return animalName.isEmpty()
                    ? "There are no animals within reach to interact with."
                    : "I couldn't find an animal named '" + animalName + "' within reach.";
            }

            final String targetName = target.getName().getString();
            switch (action) {
                case "shear" -> {
                    if (target instanceof net.minecraft.world.entity.Shearable shearable) {
                        shearable.shear((net.minecraft.server.level.ServerLevel) target.level(),
                            net.minecraft.sounds.SoundSource.PLAYERS, net.minecraft.world.item.ItemStack.EMPTY);
                        return "Sheared the " + targetName + " — it dropped some wool.";
                    }
                    return "The " + targetName + " can't be sheared.";
                }
                case "milk" -> {
                    if (target instanceof net.minecraft.world.entity.animal.cow.AbstractCow) {
                        // Milking: give the NPC a milk bucket (simplified — the NPC doesn't hold a bucket
                        // requirement here; it just receives the milk).
                        final net.minecraft.world.item.ItemStack milkBucket =
                            new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.MILK_BUCKET);
                        NpcData.addItem(npc, milkBucket);
                        if (npc.level().getServer() != null) {
                            NpcFileStorage.save(npc.level().getServer(), npc);
                        }
                        return "Milked the " + targetName + " — you now have a milk bucket.";
                    }
                    return "The " + targetName + " can't be milked (only cows and similar can).";
                }
                case "tame" -> {
                    if (target instanceof net.minecraft.world.entity.TamableAnimal tamable) {
                        if (tamable.isTame()) {
                            return "The " + targetName + " is already tamed.";
                        }
                        tamable.setTame(true, true);
                        tamable.setOwner(npc);
                        return "Tamed the " + targetName + "! It's now your companion.";
                    }
                    return "The " + targetName + " can't be tamed (only wolves, cats, and similar can).";
                }
                case "breed" -> {
                    if (target instanceof net.minecraft.world.entity.animal.Animal animal) {
                        if (animal.isBaby()) {
                            return "The " + targetName + " is too young to breed.";
                        }
                        animal.setInLove(null);
                        return "The " + targetName + " is now in love — if there's another of its kind nearby, they'll breed.";
                    }
                    return "The " + targetName + " can't be bred (it's not an animal that breeds).";
                }
                default -> {
                    return "Error: unknown action '" + action + "'. Use shear, milk, tame, or breed.";
                }
            }
        }

        /** Finds the target animal: a named animal within reach, else the nearest animal within reach. */
        private net.minecraft.world.entity.Entity findAnimal(final String animalName) {
            final net.minecraft.world.phys.AABB area = npc.getBoundingBox().inflate(REACH, REACH, REACH);
            net.minecraft.world.entity.Entity best = null;
            double bestDistSq = Double.MAX_VALUE;
            for (final net.minecraft.world.entity.Entity entity : npc.level().getEntities(npc, area,
                    e -> !e.isRemoved() && e.isAlive() && e instanceof net.minecraft.world.entity.animal.Animal)) {
                if (!animalName.isEmpty()) {
                    if (entity.getName().getString().toLowerCase().contains(animalName.toLowerCase())) {
                        return entity;
                    }
                } else {
                    final double distSq = entity.distanceToSqr(npc);
                    if (distSq < bestDistSq) {
                        bestDistSq = distSq;
                        best = entity;
                    }
                }
            }
            return best;
        }
    }

    /**
     * look_aim — let the NPC turn to look at (or point at) a specific target: an entity by name, or a
     * block coordinate. This closes the "look at that thing" loop — the NPC can face what it's
     * describing, aim at a build spot, or stare at a player, instead of only moving/blind-mining.
     */
    private final class LookAimTool implements Tool {
        @Override
        public String name() {
            return "look_aim";
        }

        @Override
        public String description() {
            return "Turn to look at (or point at) something: an entity by name (e.g. a player or mob), or "
                + "a block coordinate (x, y, z). Use this to face what you're describing, aim at a build "
                + "spot, or look at a nearby creature. Provide either 'target' (entity name) or x/y/z.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            final JsonObject target = new JsonObject();
            target.addProperty("type", "string");
            target.addProperty("description", "Optional: the name of an entity to look at (e.g. a player or mob).");
            properties.add("target", target);
            final JsonObject x = new JsonObject();
            x.addProperty("type", "integer");
            x.addProperty("description", "Optional: X coordinate of a block to look at (use with y and z).");
            properties.add("x", x);
            final JsonObject y = new JsonObject();
            y.addProperty("type", "integer");
            y.addProperty("description", "Optional: Y coordinate of a block to look at (use with x and z).");
            properties.add("y", y);
            final JsonObject z = new JsonObject();
            z.addProperty("type", "integer");
            z.addProperty("description", "Optional: Z coordinate of a block to look at (use with x and y).");
            properties.add("z", z);

            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final net.minecraft.world.phys.Vec3 lookTarget;
            final String what;

            if (arguments.has("target") && !arguments.get("target").getAsString().trim().isEmpty()) {
                // Look at a named entity within a reasonable range.
                final String targetName = arguments.get("target").getAsString().trim();
                final net.minecraft.world.entity.Entity found = findEntityByName(targetName);
                if (found == null) {
                    return "I couldn't find anything named '" + targetName + "' nearby to look at.";
                }
                lookTarget = found.position().add(0, found.getBbHeight() / 2.0, 0);
                what = found.getName().getString();
            } else if (arguments.has("x") && arguments.has("y") && arguments.has("z")) {
                // Look at a block coordinate.
                final net.minecraft.core.BlockPos pos = new net.minecraft.core.BlockPos(
                    arguments.get("x").getAsInt(), arguments.get("y").getAsInt(), arguments.get("z").getAsInt());
                lookTarget = net.minecraft.world.phys.Vec3.atCenterOf(pos);
                what = "the block at (" + pos.getX() + ", " + pos.getY() + ", " + pos.getZ() + ")";
            } else {
                return "Error: provide either 'target' (an entity name) or x, y, z (a block coordinate) to look at.";
            }

            // Turn the NPC's head/body to face the target.
            npc.lookAt(net.minecraft.commands.arguments.EntityAnchorArgument.Anchor.EYES, lookTarget);
            return "You are now looking at " + what + ".";
        }

        /** Finds an entity by name (case-insensitive) within a reasonable range of the NPC. */
        private net.minecraft.world.entity.Entity findEntityByName(final String name) {
            final net.minecraft.world.phys.AABB area = npc.getBoundingBox().inflate(16.0, 16.0, 16.0);
            net.minecraft.world.entity.Entity best = null;
            double bestDistSq = Double.MAX_VALUE;
            for (final net.minecraft.world.entity.Entity entity : npc.level().getEntities(npc, area,
                    e -> !e.isRemoved() && e.isAlive())) {
                if (entity.getName().getString().toLowerCase().contains(name.toLowerCase())) {
                    final double distSq = entity.distanceToSqr(npc);
                    if (distSq < bestDistSq) {
                        bestDistSq = distSq;
                        best = entity;
                    }
                }
            }
            return best;
        }
    }

    /**
     * cave_explore — let the NPC explore caves safely: it scans ahead/down for hazards (lava, drops),
     * places torches for light, and reports what it finds. This gives the NPC a "go explore that cave"
     * capability instead of blindly wandering into danger. It places torches from its inventory as it
     * goes and warns about lava/drops it detects.
     */
    private final class CaveExploreTool implements Tool {
        /** How far (in blocks) ahead/down the NPC scans for hazards and dark spots. */
        private static final int SCAN_DEPTH = 8;

        @Override
        public String name() {
            return "cave_explore";
        }

        @Override
        public String description() {
            return "Explore a cave or the ground below you safely: scans ahead and down for hazards "
                + "(lava, big drops) and dark spots, places torches for light (if you have them), and "
                + "reports what it finds. This is only a hazard and light scan; it does not check whether "
                + "blocks are passable or find a route or exit. Use perceive to assess a route before moving. "
                + "Call this before descending into a cave or mining down.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", new JsonObject());
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final net.minecraft.world.level.Level level = npc.level();
            final net.minecraft.core.BlockPos feet = npc.blockPosition();
            final net.minecraft.core.Direction facing = npc.getDirection();
            final StringBuilder report = new StringBuilder();
            int torchesPlaced = 0;
            boolean foundLava = false;
            boolean foundBigDrop = false;
            boolean knowledgeChanged = false;
            final WorldKnowledge knowledge = WorldKnowledge.load(server);
            final String dimension = level.dimension().identifier().toString();
            final String npcName = npc.getCustomName() != null ? npc.getCustomName().getString() : "NPC";

            // Scan ahead (in the facing direction) and downward for hazards and dark spots.
            for (int dist = 1; dist <= SCAN_DEPTH; dist++) {
                final net.minecraft.core.BlockPos ahead = feet.relative(facing, dist);
                // Check for lava in front.
                if (isLava(level, ahead)) {
                    foundLava = true;
                    knowledgeChanged |= knowledge.addRecord(new WorldKnowledge.LocationRecord(
                        WorldKnowledge.CATEGORY_HAZARD, "lava", dimension, ahead, npcName, "minecraft:lava"));
                }
                // Check for a big drop below (air for several blocks).
                if (dist == 1 && hasBigDropBelow(level, ahead)) {
                    foundBigDrop = true;
                    knowledgeChanged |= knowledge.addRecord(new WorldKnowledge.LocationRecord(
                        WorldKnowledge.CATEGORY_HAZARD, "drop", dimension, ahead, npcName, ""));
                }
                // Place a torch in dark spots ahead (if the NPC has torches).
                final int light = level.getRawBrightness(ahead, 0);
                if (light < 8 && !isLava(level, ahead) && level.getBlockState(ahead).isAir()) {
                    if (placeTorch(level, ahead)) {
                        torchesPlaced++;
                    }
                }
            }

            // Also light up the area around the NPC if it's dark.
            final int selfLight = level.getRawBrightness(feet, 0);
            if (selfLight < 8) {
                final net.minecraft.core.BlockPos above = feet.above();
                if (level.getBlockState(above).isAir() && !isLava(level, above)) {
                    if (placeTorch(level, above)) {
                        torchesPlaced++;
                    }
                }
            }

            report.append("Explored the area ahead and below (up to ").append(SCAN_DEPTH).append(" blocks).");
            if (torchesPlaced > 0) {
                report.append(" Placed ").append(torchesPlaced).append(" torch(es) for light.");
            } else {
                report.append(" No torches placed (either it's already lit, or you have no torches).");
            }
            if (foundLava) {
                report.append(" WARNING: there is lava ahead — be careful, don't walk into it!");
            }
            if (foundBigDrop) {
                report.append(" WARNING: there's a big drop ahead — you might fall.");
            }
            if (!foundLava && !foundBigDrop) {
                report.append(" No lava or large drop was detected in this scan.");
            }
            report.append(" This scan does not check block passability or locate an exit.");
            if (knowledgeChanged) {
                WorldKnowledge.save(server, knowledge);
            }
            return report.toString();
        }

        /** Returns true if the given position contains lava. */
        private boolean isLava(final net.minecraft.world.level.Level level, final net.minecraft.core.BlockPos pos) {
            final net.minecraft.world.level.material.FluidState fluid = level.getFluidState(pos);
            return !fluid.isEmpty() && fluid.isSourceOfType(net.minecraft.world.level.material.Fluids.LAVA);
        }

        /** Returns true if there's a big drop (5+ blocks of air) below the given position. */
        private boolean hasBigDropBelow(final net.minecraft.world.level.Level level, final net.minecraft.core.BlockPos pos) {
            int airCount = 0;
            for (int dy = 1; dy <= 6; dy++) {
                if (level.getBlockState(pos.below(dy)).isAir()) {
                    airCount++;
                } else {
                    break;
                }
            }
            return airCount >= 5;
        }

        /** Places a torch at the given position if the NPC has one in its inventory. Returns true if placed. */
        private boolean placeTorch(final net.minecraft.world.level.Level level, final net.minecraft.core.BlockPos pos) {
            if (territoryBlockMessage(level, pos, Region.load(server)) != null) {
                return false;
            }

            // Find a torch in the NPC's inventory.
            int torchSlot = -1;
            for (int slot = 0; slot < NpcData.INVENTORY_SIZE; slot++) {
                final net.minecraft.world.item.ItemStack stack = NpcData.getItem(npc, slot);
                if (!stack.isEmpty() && stack.getItem() == net.minecraft.world.item.Items.TORCH) {
                    torchSlot = slot;
                    break;
                }
            }
            if (torchSlot < 0) {
                return false; // No torches available.
            }
            // Place first so a failed placement doesn't consume the torch.
            faceBlock(pos);
            if (!level.setBlock(pos, net.minecraft.world.level.block.Blocks.TORCH.defaultBlockState(), 3)) {
                return false;
            }
            final net.minecraft.world.item.ItemStack stack = NpcData.getItem(npc, torchSlot);
            stack.shrink(1);
            NpcData.setItem(npc, torchSlot, stack.isEmpty() ? net.minecraft.world.item.ItemStack.EMPTY : stack);
            if (npc.level().getServer() != null) {
                NpcFileStorage.save(npc.level().getServer(), npc);
            }
            return true;
        }
    }

    /**
     * Starts the NPC walking toward a destination (reusing the smooth walk-target mechanism the
     * move tool uses). Returns a short status message, or an error string if the destination is too
     * far or the NPC can't walk.
     */
    private String walkToDestination(final net.minecraft.core.BlockPos dest) {
        final NpcManager.NpcState state = NpcManager.getState(npc.getUUID());
        if (state == null) {
            return "I can't walk right now (no movement state).";
        }
        final double distance = npc.position().distanceTo(net.minecraft.world.phys.Vec3.atCenterOf(dest));
        if (distance > 128) {
            return "That spot (" + dest.getX() + ", " + dest.getY() + ", " + dest.getZ()
                + ") is too far away (over 8 chunks). Pick something closer.";
        }
        state.walkTarget = net.minecraft.world.phys.Vec3.atCenterOf(dest);
        state.walkWaterWaypoints.clear();
        state.walkThroughWater = false;
        state.walkStepsRemaining = (int) (distance * 4) + 40;
        state.walkTickCounter = 0;
        final float yaw = (float) (Math.toDegrees(Math.atan2(-(dest.getX() - npc.getX()), -(dest.getZ() - npc.getZ()))));
        npc.setYRot(yaw);
        npc.setYBodyRot(yaw);
        npc.setYHeadRot(yaw);
        return "Walking to (" + dest.getX() + ", " + dest.getY() + ", " + dest.getZ() + ") — about "
            + String.format("%.0f", distance) + " blocks away.";
    }

    private String approachBlockForMining(final net.minecraft.core.BlockPos target) {
        final net.minecraft.world.phys.Vec3 targetCenter = net.minecraft.world.phys.Vec3.atCenterOf(target);
        final double horizontalDistance = Math.hypot(targetCenter.x - npc.getX(), targetCenter.z - npc.getZ());
        final double reachDistance = npc.getEyePosition().distanceTo(targetCenter);
        if (horizontalDistance <= MINING_HORIZONTAL_RANGE && reachDistance <= MAX_MINING_REACH) {
            final NpcManager.NpcState currentState = NpcManager.getState(npc.getUUID());
            if (currentState != null && currentState.walkTarget != null) {
                final double remaining = Math.hypot(currentState.walkTarget.x - npc.getX(),
                    currentState.walkTarget.z - npc.getZ());
                // Only treat as "still walking" if the NPC is ACTUALLY moving (has velocity) toward
                // the target. A stale walkTarget (left over from the legacy movement system, while the
                // synchronous brain-navigation walk is what's really in control) should NOT block mining.
                final boolean actuallyMoving = npc.getDeltaMovement()
                    .horizontalDistanceSqr() > 1.0E-4D;
                if (remaining >= 0.3D && actuallyMoving) {
                    return "I'm still walking. Wait until I finish moving, then mine the block.";
                }
                // Clear the (possibly stale) legacy walk target so it doesn't linger.
                npc.setPos(currentState.walkTarget.x, npc.getY(), currentState.walkTarget.z);
                currentState.walkTarget = null;
                currentState.walkWaterWaypoints.clear();
                currentState.walkStepsRemaining = 0;
                currentState.walkThroughWater = false;
                currentState.walkTickCounter = 0;
                npc.setDeltaMovement(0.0D, npc.getDeltaMovement().y, 0.0D);
            }
            return null;
        }

        final double distance = npc.position().distanceTo(targetCenter);
        if (distance > MAX_MINING_APPROACH_DISTANCE) {
            return "That block is too far away to approach safely. Move closer, then try mining it again.";
        }

        final net.minecraft.core.BlockPos standingPosition = findMiningStandPosition(target);
        if (standingPosition == null) {
            return "I can't find a safe, dry position beside that block. Move to a clear approach and try again.";
        }

        final NpcManager.NpcState state = NpcManager.getState(npc.getUUID());
        if (state == null) {
            return "I can't approach that block right now (no movement state).";
        }
        final net.minecraft.world.phys.Vec3 destination =
            net.minecraft.world.phys.Vec3.atCenterOf(standingPosition);
        if (state.walkTarget != null) {
            if (state.walkTarget.distanceTo(destination) < 0.75D) {
                return "I'm already walking beside the block at (" + target.getX() + ", " + target.getY() + ", "
                    + target.getZ() + "). Wait until I arrive, then try mining it again.";
            }
            return "I'm already walking to another destination. Let me finish that move before mining.";
        }

        final boolean crossesWater = NpcManager.pathCrossesWater(npc, destination);
        final java.util.List<net.minecraft.world.phys.Vec3> route =
            crossesWater ? NpcManager.findDryRoute(npc, destination) : null;
        if (crossesWater && route == null) {
            return "I can't find a dry route to a safe position beside that block.";
        }

        state.walkTarget = destination;
        state.walkWaterWaypoints.clear();
        if (route != null) {
            state.walkWaterWaypoints.addAll(route);
        }
        state.walkThroughWater = false;
        state.walkStepsRemaining = Math.max((int) (distance * 4) + 40,
            route == null ? 0 : route.size() * 4 + 20);
        state.walkTickCounter = 0;
        faceBlock(target);
        return "Walking up to (" + target.getX() + ", " + target.getY() + ", " + target.getZ()
            + ") before mining. Call the mining action again when I arrive.";
    }

    private net.minecraft.core.BlockPos findMiningStandPosition(final net.minecraft.core.BlockPos target) {
        final java.util.List<net.minecraft.core.BlockPos> candidates = new java.util.ArrayList<>();
        final int[][] horizontalOffsets = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        final net.minecraft.core.BlockPos feet = npc.blockPosition();
        for (int dy = -2; dy <= 2; dy++) {
            for (final int[] offset : horizontalOffsets) {
                final net.minecraft.core.BlockPos candidate =
                    new net.minecraft.core.BlockPos(target.getX() + offset[0], feet.getY() + dy,
                        target.getZ() + offset[1]);
                if (!isDryStandingPosition(candidate)) {
                    continue;
                }
                final net.minecraft.world.phys.Vec3 candidateCenter =
                    net.minecraft.world.phys.Vec3.atCenterOf(candidate);
                final double horizontalDistance =
                    Math.hypot(target.getX() + 0.5D - candidateCenter.x, target.getZ() + 0.5D - candidateCenter.z);
                final net.minecraft.world.phys.Vec3 candidateEye =
                    new net.minecraft.world.phys.Vec3(candidateCenter.x,
                        candidate.getY() + npc.getEyeHeight(), candidateCenter.z);
                if (horizontalDistance <= MINING_HORIZONTAL_RANGE
                        && candidateEye.distanceTo(net.minecraft.world.phys.Vec3.atCenterOf(target)) <= MAX_MINING_REACH) {
                    candidates.add(candidate);
                }
            }
        }
        candidates.sort(java.util.Comparator.comparingDouble(
            candidate -> npc.position().distanceTo(net.minecraft.world.phys.Vec3.atCenterOf(candidate))));
        for (final net.minecraft.core.BlockPos candidate : candidates) {
            if (!NpcManager.pathCrossesWater(npc, net.minecraft.world.phys.Vec3.atCenterOf(candidate))
                    || NpcManager.findDryRoute(npc, net.minecraft.world.phys.Vec3.atCenterOf(candidate)) != null) {
                return candidate;
            }
        }
        return null;
    }

    private boolean isDryStandingPosition(final net.minecraft.core.BlockPos feet) {
        final net.minecraft.world.level.Level level = npc.level();
        final net.minecraft.core.BlockPos head = feet.above();
        final net.minecraft.core.BlockPos ground = feet.below();
        return !level.getFluidState(feet).is(net.minecraft.tags.FluidTags.WATER)
            && !level.getFluidState(feet).is(net.minecraft.tags.FluidTags.LAVA)
            && !level.getFluidState(head).is(net.minecraft.tags.FluidTags.WATER)
            && !level.getFluidState(head).is(net.minecraft.tags.FluidTags.LAVA)
            && level.getBlockState(feet).getCollisionShape(level, feet).isEmpty()
            && level.getBlockState(head).getCollisionShape(level, head).isEmpty()
            && !level.getBlockState(ground).getCollisionShape(level, ground).isEmpty();
    }

    private void faceBlock(final net.minecraft.core.BlockPos target) {
        final net.minecraft.world.phys.Vec3 center = net.minecraft.world.phys.Vec3.atCenterOf(target);
        final double dx = center.x - npc.getX();
        final double dz = center.z - npc.getZ();
        if (Math.abs(dx) + Math.abs(dz) > 1.0E-4D) {
            final float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
            npc.setYRot(yaw);
            npc.setYBodyRot(yaw);
            npc.setYHeadRot(yaw);
        }
        npc.lookAt(net.minecraft.commands.arguments.EntityAnchorArgument.Anchor.EYES, center);
    }

    /**
     * farm — till soil, plant seeds/crops, and harvest mature crops at the NPC's designated farm
     * plot (or a given spot). The NPC walks to the plot to work it. This gives the NPC a renewable
     * food source and a reason to tend a specific place.
     */
    private final class FarmTool implements Tool {
        @Override
        public String name() {
            return "farm";
        }

        @Override
        public String description() {
            return "Work your farm plot. AUTONOMOUS 'tend' is the smart default: it walks to your "
                + "designated farm (or sets one up — a waterside plot with a water source), re-hoes "
                + "soil if needed, ensures it's watered, harvests mature crops, and replants — all in "
                + "one call, and is idempotent (running it again tends the SAME farm, never starts a "
                + "new one). Other actions: till | plant | harvest | set_spot for manual control. "
                + "Only work nearby flat soil with water at the same height, within four horizontal blocks.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            final JsonObject action = new JsonObject();
            action.addProperty("type", "string");
            final JsonArray actions = new JsonArray();
            actions.add("tend");
            actions.add("till");
            actions.add("plant");
            actions.add("harvest");
            actions.add("set_spot");
            action.addProperty("enum", "");
            action.add("enum", actions);
            action.addProperty("description", "What to do: tend (autonomous full farm-tending — the smart default), till, plant, harvest, or set_spot.");
            properties.add("action", action);
            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            final JsonArray required = new JsonArray();
            required.add("action");
            schema.add("required", required);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final String action = arguments.has("action") ? arguments.get("action").getAsString().toLowerCase() : "";
            final net.minecraft.server.level.ServerLevel level = (net.minecraft.server.level.ServerLevel) npc.level();

            if (action.equals("set_spot")) {
                final net.minecraft.core.BlockPos spot = findSuitablePlot(level, npc.blockPosition(), 8);
                if (spot == null) {
                    return noSuitablePlotMessage();
                }
                NpcData.setSpotFarm(npc, spot);
                if (server != null) {
                    NpcFileStorage.save(server, npc);
                }
                return "Designated (" + spot.getX() + ", " + spot.getY() + ", " + spot.getZ()
                    + ") as my farm plot. It has flat soil and same-level water nearby.";
            }

            net.minecraft.core.BlockPos plot = NpcData.getSpotFarm(npc);
            if (plot != null && !isFarmSoil(level.getBlockState(plot))
                    && isFarmSoil(level.getBlockState(plot.below()))) {
                plot = plot.below();
            }
            if (!isSuitablePlot(level, plot)) {
                plot = findSuitablePlot(level, npc.blockPosition(), 8);
                if (plot == null) {
                    return noSuitablePlotMessage();
                }
                NpcData.setSpotFarm(npc, plot);
                if (server != null) {
                    NpcFileStorage.save(server, npc);
                }
            }

            // Walk to the plot if we're not already near it.
            final net.minecraft.core.BlockPos standingPosition = plot.above();
            final double dist = npc.position().distanceTo(net.minecraft.world.phys.Vec3.atCenterOf(standingPosition));
            if (dist > 4.0) {
                return walkToDestination(standingPosition) + " (I'll work the nearby waterside plot once I arrive — call farm again.)";
            }

            return switch (action) {
                case "tend" -> tendFarm(level, plot);
                case "till" -> tillNearby(level, plot);
                case "plant" -> plantNearby(level, plot);
                case "harvest" -> harvestNearby(level, plot);
                default -> "Error: 'action' must be tend, till, plant, harvest, or set_spot.";
            };
        }

        /**
         * AUTONOMOUS farm-tending: the smart default. Works the designated plot end-to-end in one
         * call — harvest mature crops, replant, till any untilled soil, and ensure water — so the
         * farm is tended without the LLM orchestrating each step. Idempotent: it tends the SAME
         * designated plot, never starts a new one.
         */
        private String tendFarm(final net.minecraft.server.level.ServerLevel level,
                                final net.minecraft.core.BlockPos plot) {
            final StringBuilder report = new StringBuilder("Tended the farm: ");
            boolean didSomething = false;

            // 1. Harvest mature crops (and replant) across the plot.
            final String harvestResult = harvestNearby(level, plot);
            if (harvestResult != null && !harvestResult.startsWith("Error") && !harvestResult.contains("no mature")) {
                report.append(harvestResult).append(" ");
                didSomething = true;
            }

            // 2. Till any untilled soil in the plot.
            final String tillResult = tillNearby(level, plot);
            if (tillResult != null && !tillResult.startsWith("Error") && !tillResult.contains("no ") && !tillResult.contains("Nothing")) {
                report.append(tillResult).append(" ");
                didSomething = true;
            }

            // 3. Plant seeds in any tilled-but-empty soil.
            final String plantResult = plantNearby(level, plot);
            if (plantResult != null && !plantResult.startsWith("Error") && !plantResult.contains("no ") && !plantResult.contains("Nothing")) {
                report.append(plantResult).append(" ");
                didSomething = true;
            }

            if (!didSomething) {
                return "The farm plot is already tended — crops are growing, soil is tilled and watered. "
                    + "Nothing to do right now; check back when crops are mature.";
            }
            return report.toString().trim();
        }

        /** Tills dirt/grass blocks near the plot into farmland. */
        private String tillNearby(final net.minecraft.server.level.ServerLevel level, final net.minecraft.core.BlockPos plot) {
            final Region protectedRegions = Region.load(server);
            // Till the nearest eligible block only. Keep the plot compact and require water at
            // exactly the farmland's Y-level so hills and dry ground are never selected.
            for (final net.minecraft.core.BlockPos pos : farmWorkArea(plot, 2)) {
                final net.minecraft.world.level.block.state.BlockState state = level.getBlockState(pos);
                final net.minecraft.world.level.block.Block block = state.getBlock();
                if ((block == net.minecraft.world.level.block.Blocks.DIRT
                        || block == net.minecraft.world.level.block.Blocks.GRASS_BLOCK)
                        && level.getBlockState(pos.above()).getCollisionShape(level, pos.above()).isEmpty()
                        && hasSameLevelWaterWithin(level, pos, 4)) {
                    final String protectedMessage = territoryBlockMessage(level, pos, protectedRegions);
                    if (protectedMessage != null) {
                        return protectedMessage;
                    }
                    NpcManager.equipActionItem(npc,
                        stack -> NpcManager.itemPathEndsWith(stack, "_hoe"));
                    faceBlock(pos);
                    npc.swing(net.minecraft.world.InteractionHand.MAIN_HAND,
                        net.minecraft.world.item.component.SwingAnimation.DEFAULT, true);
                    if (level.setBlock(pos, net.minecraft.world.level.block.Blocks.FARMLAND.defaultBlockState(), 3)) {
                        if (npc.level().getServer() != null) {
                            NpcFileStorage.save(npc.level().getServer(), npc);
                        }
                        NpcData.addSkillXp(npc, NpcData.SKILL_FARMING, 2);
                        return "Tilled a block into farmland at (" + pos.getX() + ", " + pos.getY() + ", " + pos.getZ()
                            + "). Call farm till again to till more.";
                    }
                }
            }
            return "No flat dirt/grass within 2 blocks of the plot has water at the same level within 4 blocks. "
                + "Choose a flatter spot beside water, then use farm set_spot.";
        }

        private String noSuitablePlotMessage() {
            return "No suitable farm plot found within 8 blocks: choose flat dirt or grass with water at the same "
                + "height within 4 horizontal blocks, then use farm set_spot.";
        }

        private net.minecraft.core.BlockPos findSuitablePlot(final net.minecraft.world.level.Level level,
                                                               final net.minecraft.core.BlockPos origin,
                                                               final int radius) {
            net.minecraft.core.BlockPos best = null;
            double bestDistance = Double.MAX_VALUE;
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (dx * dx + dz * dz > radius * radius) {
                        continue;
                    }
                    for (int dy = -2; dy <= 1; dy++) {
                        final net.minecraft.core.BlockPos candidate = origin.offset(dx, dy, dz);
                        if (!isSuitablePlot(level, candidate)) {
                            continue;
                        }
                        final double distance = Math.sqrt(dx * dx + dz * dz) + Math.abs(dy) * 0.75D;
                        if (distance < bestDistance) {
                            best = candidate;
                            bestDistance = distance;
                        }
                    }
                }
            }
            return best;
        }

        private boolean isSuitablePlot(final net.minecraft.world.level.Level level,
                                       final net.minecraft.core.BlockPos pos) {
            return pos != null && isFarmSoil(level.getBlockState(pos))
                && hasSameLevelWaterWithin(level, pos, 4);
        }

        private boolean isFarmSoil(final net.minecraft.world.level.block.state.BlockState state) {
            return state.is(net.minecraft.world.level.block.Blocks.DIRT)
                || state.is(net.minecraft.world.level.block.Blocks.GRASS_BLOCK)
                || state.is(net.minecraft.world.level.block.Blocks.FARMLAND);
        }

        private boolean hasSameLevelWaterWithin(final net.minecraft.world.level.Level level,
                                                final net.minecraft.core.BlockPos center, final int radius) {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (level.getFluidState(center.offset(dx, 0, dz)).is(net.minecraft.tags.FluidTags.WATER)) {
                        return true;
                    }
                }
            }
            return false;
        }

        private java.util.List<net.minecraft.core.BlockPos> farmWorkArea(final net.minecraft.core.BlockPos center,
                                                                         final int radius) {
            final java.util.List<net.minecraft.core.BlockPos> positions = new java.util.ArrayList<>();
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    positions.add(center.offset(dx, 0, dz));
                }
            }
            positions.sort(java.util.Comparator.comparingInt(pos -> {
                final int dx = pos.getX() - center.getX();
                final int dz = pos.getZ() - center.getZ();
                return dx * dx + dz * dz;
            }));
            return positions;
        }

        /** Plants any seeds/crops the NPC has on tilled farmland near the plot. */
        private String plantNearby(final net.minecraft.server.level.ServerLevel level, final net.minecraft.core.BlockPos plot) {
            final Region protectedRegions = Region.load(server);
            int planted = 0;
            for (int slot = 0; slot < NpcData.INVENTORY_SIZE; slot++) {
                final net.minecraft.world.item.ItemStack stack = NpcData.getItem(npc, slot);
                if (stack.isEmpty()) {
                    continue;
                }
                final net.minecraft.world.level.block.Block crop = cropBlockForSeed(stack.getItem());
                if (crop == null) {
                    continue; // Not a plantable seed.
                }
                boolean plantedOne = false;
                for (final net.minecraft.core.BlockPos pos : farmWorkArea(plot, 2)) {
                    final net.minecraft.world.level.block.state.BlockState state = level.getBlockState(pos);
                    final net.minecraft.core.BlockPos cropPos = pos.above();
                    if (state.getBlock() == net.minecraft.world.level.block.Blocks.FARMLAND
                            && level.getBlockState(cropPos).isAir()
                            && hasSameLevelWaterWithin(level, pos, 4)) {
                        final String protectedMessage = territoryBlockMessage(level, cropPos, protectedRegions);
                        if (protectedMessage != null) {
                            return protectedMessage;
                        }
                        faceBlock(cropPos);
                        if (level.setBlock(cropPos, crop.defaultBlockState(), 3)) {
                            stack.shrink(1);
                            NpcData.setItem(npc, slot, stack.isEmpty() ? net.minecraft.world.item.ItemStack.EMPTY : stack);
                            planted++;
                            plantedOne = true;
                            break;
                        }
                    }
                }
                if (plantedOne) {
                    break; // Plant one seed per call to keep it simple and reliable.
                }
            }
            if (npc.level().getServer() != null) {
                NpcFileStorage.save(npc.level().getServer(), npc);
            }
            NpcData.addSkillXp(npc, NpcData.SKILL_FARMING, planted * 3);
            return planted > 0 ? "Planted " + planted + " seed(s) on farmland." : "No seeds or tilled farmland available to plant.";
        }

        /** Harvests mature crops near the plot, replants them, and collects the produce. */
        private String harvestNearby(final net.minecraft.server.level.ServerLevel level, final net.minecraft.core.BlockPos plot) {
            final Region protectedRegions = Region.load(server);
            // Harvest ONE mature crop per call (not the whole plot at once).
            for (final net.minecraft.core.BlockPos soilPos : farmWorkArea(plot, 2)) {
                final net.minecraft.core.BlockPos pos = soilPos.above();
                final net.minecraft.world.level.block.state.BlockState state = level.getBlockState(pos);
                final net.minecraft.world.level.block.Block block = state.getBlock();
                if (block instanceof net.minecraft.world.level.block.CropBlock crop && crop.isMaxAge(state)
                        && level.getBlockState(soilPos).getBlock() == net.minecraft.world.level.block.Blocks.FARMLAND
                        && hasSameLevelWaterWithin(level, soilPos, 4)) {
                    final String protectedMessage = territoryBlockMessage(level, pos, protectedRegions);
                    if (protectedMessage != null) {
                        return protectedMessage;
                    }
                    // Collect the produce and replant by resetting the crop to an early age.
                    final net.minecraft.world.item.ItemStack produce = new net.minecraft.world.item.ItemStack(crop.asItem());
                    NpcData.addItem(npc, produce);
                    level.setBlock(pos, crop.getStateForAge(0), 3);
                    if (npc.level().getServer() != null) {
                        NpcFileStorage.save(npc.level().getServer(), npc);
                    }
                    NpcData.addSkillXp(npc, NpcData.SKILL_FARMING, 3);
                    return "Harvested a mature crop and replanted it. Call farm harvest again for more.";
                }
            }
            return "No mature crops nearby to harvest.";
        }

        /** Maps a seed/produce item to the crop block it grows into, or null if not plantable. */
        private net.minecraft.world.level.block.Block cropBlockForSeed(final net.minecraft.world.item.Item item) {
            if (item == net.minecraft.world.item.Items.WHEAT_SEEDS) {
                return net.minecraft.world.level.block.Blocks.WHEAT;
            }
            if (item == net.minecraft.world.item.Items.CARROT) {
                return net.minecraft.world.level.block.Blocks.CARROTS;
            }
            if (item == net.minecraft.world.item.Items.POTATO) {
                return net.minecraft.world.level.block.Blocks.POTATOES;
            }
            if (item == net.minecraft.world.item.Items.BEETROOT_SEEDS) {
                return net.minecraft.world.level.block.Blocks.BEETROOTS;
            }
            return null;
        }
    }

    /**
     * tree_farm — plant saplings at the NPC's designated tree grove and harvest grown trees. The NPC
     * walks to the grove to work it, giving it a renewable wood source.
     */
    private final class TreeFarmTool implements Tool {
        @Override
        public String name() {
            return "tree_farm";
        }

        @Override
        public String description() {
            return "Work your tree grove: plant saplings and harvest wood from grown trees, then replant. "
                + "Provide 'action' = plant | harvest | set_spot. The NPC walks to the grove to do it.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            final JsonObject action = new JsonObject();
            action.addProperty("type", "string");
            final JsonArray actions = new JsonArray();
            actions.add("plant");
            actions.add("harvest");
            actions.add("set_spot");
            action.addProperty("enum", "");
            action.add("enum", actions);
            action.addProperty("description", "What to do: plant (sow saplings), harvest (chop grown trees + replant), or set_spot (designate the grove).");
            properties.add("action", action);
            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            final JsonArray required = new JsonArray();
            required.add("action");
            schema.add("required", required);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final String action = arguments.has("action") ? arguments.get("action").getAsString().toLowerCase() : "";
            final net.minecraft.server.level.ServerLevel level = (net.minecraft.server.level.ServerLevel) npc.level();

            if (action.equals("set_spot")) {
                final net.minecraft.core.BlockPos spot = npc.blockPosition();
                NpcData.setSpotTree(npc, spot);
                if (server != null) {
                    NpcFileStorage.save(server, npc);
                }
                return "Designated (" + spot.getX() + ", " + spot.getY() + ", " + spot.getZ()
                    + ") as my tree grove. I'll travel here to plant and harvest trees.";
            }

            net.minecraft.core.BlockPos grove = NpcData.getSpotTree(npc);
            if (grove == null) {
                grove = npc.blockPosition();
            }

            final double dist = npc.position().distanceTo(net.minecraft.world.phys.Vec3.atCenterOf(grove));
            if (dist > 4.0) {
                return walkToDestination(grove) + " (I'll work the grove once I arrive — call tree_farm again.)";
            }

            return switch (action) {
                case "plant" -> plantSaplings(level, grove);
                case "harvest" -> harvestTrees(level, grove);
                default -> "Error: 'action' must be plant, harvest, or set_spot.";
            };
        }

        /** Plants one sapling the NPC has on grass/dirt near the grove. */
        private String plantSaplings(final net.minecraft.server.level.ServerLevel level, final net.minecraft.core.BlockPos grove) {
            final Region protectedRegions = Region.load(server);
            for (int slot = 0; slot < NpcData.INVENTORY_SIZE; slot++) {
                final net.minecraft.world.item.ItemStack stack = NpcData.getItem(npc, slot);
                if (stack.isEmpty() || !(stack.getItem() instanceof net.minecraft.world.item.BlockItem blockItem)
                        || !(blockItem.getBlock() instanceof net.minecraft.world.level.block.SaplingBlock)) {
                    continue; // Not a sapling.
                }
                for (final net.minecraft.core.BlockPos pos : scanArea(level, grove, 4)) {
                    final net.minecraft.world.level.block.state.BlockState below = level.getBlockState(pos.below());
                    final net.minecraft.world.level.block.Block belowBlock = below.getBlock();
                    if (belowBlock == net.minecraft.world.level.block.Blocks.GRASS_BLOCK
                            || belowBlock == net.minecraft.world.level.block.Blocks.DIRT) {
                        final String protectedMessage = territoryBlockMessage(level, pos, protectedRegions);
                        if (protectedMessage != null) {
                            return protectedMessage;
                        }
                        faceBlock(pos);
                        if (level.setBlock(pos, blockItem.getBlock().defaultBlockState(), 3)) {
                            stack.shrink(1);
                            NpcData.setItem(npc, slot, stack.isEmpty() ? net.minecraft.world.item.ItemStack.EMPTY : stack);
                            if (npc.level().getServer() != null) {
                                NpcFileStorage.save(npc.level().getServer(), npc);
                            }
                            NpcData.addSkillXp(npc, NpcData.SKILL_BUILDING, 2);
                            return "Planted a sapling in the grove.";
                        }
                    }
                }
            }
            return "No saplings or suitable ground (grass/dirt) to plant.";
        }

        /** Harvests grown tree trunks near the grove and collects wood. */
        private String harvestTrees(final net.minecraft.server.level.ServerLevel level, final net.minecraft.core.BlockPos grove) {
            final Region protectedRegions = Region.load(server);
            for (final net.minecraft.core.BlockPos pos : scanArea(level, grove, 5)) {
                final net.minecraft.world.level.block.state.BlockState state = level.getBlockState(pos);
                if (state.is(net.minecraft.tags.BlockTags.LOGS)) {
                    if (territoryBlockMessage(level, pos, protectedRegions) != null) {
                        continue;
                    }
                    equipMiningTool(state);
                    npc.swing(net.minecraft.world.InteractionHand.MAIN_HAND,
                        net.minecraft.world.item.component.SwingAnimation.DEFAULT, true);
                    if (!level.destroyBlock(pos, true, npc, 0)) {
                        continue;
                    }

                    // Collect the actual dropped log rather than adding a second copy ourselves.
                    final net.minecraft.world.item.Item logItem = state.getBlock().asItem();
                    final net.minecraft.world.phys.AABB dropArea = new net.minecraft.world.phys.AABB(pos).inflate(1.0D);
                    for (final net.minecraft.world.entity.item.ItemEntity itemEntity :
                            level.getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class, dropArea,
                                entity -> !entity.isRemoved() && entity.getItem().getItem() == logItem)) {
                        final net.minecraft.world.item.ItemStack stack = itemEntity.getItem();
                        final int leftover = NpcData.addItem(npc, stack);
                        if (leftover <= 0) {
                            itemEntity.discard();
                        } else if (leftover < stack.getCount()) {
                            itemEntity.setItem(stack.copyWithCount(leftover));
                        }
                    }
                    if (npc.level().getServer() != null) {
                        NpcFileStorage.save(npc.level().getServer(), npc);
                    }
                    NpcData.addSkillXp(npc, NpcData.SKILL_MINING, 2);
                    return "Harvested one wood block from the grove. Call tree_farm harvest again for more.";
                }
            }
            return "No unprotected grown tree trunks nearby to harvest.";
        }
    }

    /**
     * fish_spot — designate a fishing spot and travel to it to fish. Unlike the plain 'fish' tool
     * (which fishes wherever the NPC happens to be near water), this lets the NPC set a specific
     * water location and walk back to it whenever it wants to fish.
     */
    private final class FishSpotTool implements Tool {
        @Override
        public String name() {
            return "fish_spot";
        }

        @Override
        public String description() {
            return "Manage your fishing spot: set_spot (designate a water location as your fishing "
                + "spot) or go_fish (walk to your spot and fish there). The NPC travels to the spot.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            final JsonObject action = new JsonObject();
            action.addProperty("type", "string");
            final JsonArray actions = new JsonArray();
            actions.add("set_spot");
            actions.add("go_fish");
            action.addProperty("enum", "");
            action.add("enum", actions);
            action.addProperty("description", "set_spot to designate your fishing spot, or go_fish to walk there and fish.");
            properties.add("action", action);
            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            final JsonArray required = new JsonArray();
            required.add("action");
            schema.add("required", required);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final String action = arguments.has("action") ? arguments.get("action").getAsString().toLowerCase() : "";

            if (action.equals("set_spot")) {
                final net.minecraft.core.BlockPos spot = npc.blockPosition();
                NpcData.setSpotFish(npc, spot);
                if (server != null) {
                    NpcFileStorage.save(server, npc);
                }
                return "Designated (" + spot.getX() + ", " + spot.getY() + ", " + spot.getZ()
                    + ") as my fishing spot. I'll travel here to fish.";
            }

            if (action.equals("go_fish")) {
                final net.minecraft.core.BlockPos spot = NpcData.getSpotFish(npc);
                if (spot == null) {
                    return "I haven't set a fishing spot yet. Use fish_spot with action=set_spot near some water first.";
                }
                final double dist = npc.position().distanceTo(net.minecraft.world.phys.Vec3.atCenterOf(spot));
                if (dist > 4.0) {
                    return walkToDestination(spot) + " (I'll fish once I arrive — call fish_spot go_fish again.)";
                }
                // At the spot: fish (reuse the fishing logic by granting a fish if water is nearby).
                if (isWaterNearbyStatic()) {
                    final net.minecraft.world.item.ItemStack fish = new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.COD);
                    NpcData.addItem(npc, fish);
                    if (npc.level().getServer() != null) {
                        NpcFileStorage.save(npc.level().getServer(), npc);
                    }
                    NpcData.addSkillXp(npc, NpcData.SKILL_FISHING, 10);
                    return "Fished at my spot and reeled in a cod!";
                }
                return "I'm at my fishing spot but there's no water right here. Move to the water's edge and try again.";
            }

            return "Error: 'action' must be set_spot or go_fish.";
        }

        /** Checks for water near the NPC (static helper mirroring FishingTool's check). */
        private boolean isWaterNearbyStatic() {
            final net.minecraft.core.BlockPos origin = npc.blockPosition();
            for (int dx = -3; dx <= 3; dx++) {
                for (int dy = -2; dy <= 1; dy++) {
                    for (int dz = -3; dz <= 3; dz++) {
                        final net.minecraft.world.level.block.state.BlockState state =
                            npc.level().getBlockState(origin.offset(dx, dy, dz));
                        if (state.is(net.minecraft.world.level.block.Blocks.WATER)) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }
    }

    /**
     * Scans a square area around a center position and yields each BlockPos. Used by the farming and
     * tree-farming tools to find tillable/plantable/harvestable blocks near a plot.
     */
    private java.util.List<net.minecraft.core.BlockPos> scanArea(final net.minecraft.world.level.Level level,
                                                                 final net.minecraft.core.BlockPos center, final int radius) {
        final java.util.List<net.minecraft.core.BlockPos> result = new java.util.ArrayList<>();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                result.add(center.offset(dx, 0, dz));
            }
        }
        return result;
    }

    /**
     * Finds the NpcMob "brain" entity linked to this NPC's Mannequin, or null if not found.
     * Used by tools that need to access the dual-entity navigation system.
     */
    private NpcMob findNpcMobForNpc() {
        if (server == null) {
            return null;
        }
        final net.minecraft.world.entity.EntityType<NpcMob> npcMobType =
            (net.minecraft.world.entity.EntityType<NpcMob>) net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE
                .getValue(net.minecraft.resources.Identifier.tryParse("aiplayer:npc_mob"));
        if (npcMobType == null) {
            return null;
        }
        for (final net.minecraft.server.level.ServerLevel level : server.getAllLevels()) {
            for (final net.minecraft.world.entity.Entity entity : level.getAllEntities()) {
                if (entity instanceof NpcMob mob
                        && mob.getLinkedMannequinUuid() != null
                        && mob.getLinkedMannequinUuid().equals(npc.getUUID())) {
                    return mob;
                }
            }
        }
        return null;
    }

    private String territoryBlockMessage(final net.minecraft.world.level.Level level,
                                         final net.minecraft.core.BlockPos pos, final Region regions) {
        final String owner = NpcManager.getTerritoryOwner(level, pos, npc.getUUID(), regions);
        if (owner == null) {
            return null;
        }
        return "Blocked: (" + pos.getX() + ", " + pos.getY() + ", " + pos.getZ()
            + ") is part of " + owner + "'s territory. Choose a different spot.";
    }

    private String placementObstruction(final net.minecraft.world.level.Level level,
                                        final net.minecraft.core.BlockPos pos,
                                        final net.minecraft.world.level.block.state.BlockState state) {
        final net.minecraft.world.phys.shapes.VoxelShape collision = state.getCollisionShape(level, pos);
        if (collision.isEmpty()) {
            return null;
        }
        for (final net.minecraft.world.phys.AABB localBox : collision.toAabbs()) {
            final net.minecraft.world.phys.AABB worldBox = localBox.move(pos.getX(), pos.getY(), pos.getZ());
            if (worldBox.intersects(npc.getBoundingBox())) {
                return "Blocked: placing that block would intersect you. Move clear of the target space and try another spot.";
            }
            for (final net.minecraft.world.entity.Entity entity :
                    level.getEntities(npc, worldBox, candidate -> !candidate.isRemoved() && candidate.isAlive())) {
                if (worldBox.intersects(entity.getBoundingBox())) {
                    final String name = entity.getName().getString();
                    return "Blocked: placing that block would intersect " + name
                        + ". Wait until the space is clear or choose another spot.";
                }
            }
        }
        return null;
    }

    private boolean hasLineOfSight(final net.minecraft.world.level.Level level,
                                   final net.minecraft.world.entity.Entity observer,
                                   final net.minecraft.core.BlockPos target) {
        return hasLineOfSightInternal(level, observer, target, false);
    }

    /**
     * Line of sight that IGNORES leaves (and other soft/foliage blocks) — used when gathering wood,
     * so leaves in front of a tree trunk don't prevent the NPC from seeing/reaching the wood. Solid
     * blockers (stone, dirt, etc.) still block. This lets the NPC gather wood through/behind leaves
     * without needing to mine every leaf first.
     */
    private boolean hasLineOfSightIgnoringLeaves(final net.minecraft.world.level.Level level,
                                                 final net.minecraft.world.entity.Entity observer,
                                                 final net.minecraft.core.BlockPos target) {
        return hasLineOfSightInternal(level, observer, target, true);
    }

    private boolean hasLineOfSightInternal(final net.minecraft.world.level.Level level,
                                           final net.minecraft.world.entity.Entity observer,
                                           final net.minecraft.core.BlockPos target,
                                           final boolean ignoreLeaves) {
        final net.minecraft.world.phys.Vec3 from = observer.getEyePosition();
        final net.minecraft.world.phys.Vec3 to = net.minecraft.world.phys.Vec3.atCenterOf(target);
        final double dx = to.x - from.x;
        final double dy = to.y - from.y;
        final double dz = to.z - from.z;
        final int steps = (int) Math.ceil(from.distanceTo(to) * 2.0D);
        for (int i = 1; i < steps; i++) {
            final double t = (double) i / steps;
            final net.minecraft.core.BlockPos check = new net.minecraft.core.BlockPos(
                (int) Math.floor(from.x + dx * t),
                (int) Math.floor(from.y + dy * t),
                (int) Math.floor(from.z + dz * t));
            if (check.equals(target) || check.equals(observer.blockPosition())
                    || check.equals(observer.blockPosition().above())) {
                continue;
            }
            final net.minecraft.world.level.block.state.BlockState blocker = level.getBlockState(check);
            // When gathering wood, leaves, foliage, other log/trunk blocks, snow layers, and fire
            // don't block sight — the NPC mines up/along the trunk, and thin coatings (snow on a log)
            // or fire shouldn't hide the wood. Solid non-wood blocks (stone, dirt) still block.
            if (ignoreLeaves && (blocker.is(net.minecraft.tags.BlockTags.LEAVES)
                    || blocker.is(net.minecraft.tags.BlockTags.CLIMBABLE)
                    || blocker.is(net.minecraft.tags.BlockTags.LOGS)
                    || blocker.is(net.minecraft.tags.BlockTags.SNOW)
                    || blocker.is(net.minecraft.tags.BlockTags.FIRE)
                    || blocker.isAir()
                    || blocker.getCollisionShape(level, check).isEmpty())) {
                continue;
            }
            if (!blocker.getCollisionShape(level, check).isEmpty()) {
                return false;
            }
        }
        return true;
    }

    private void equipMiningTool(final net.minecraft.world.level.block.state.BlockState state) {
    if (state.is(net.minecraft.tags.BlockTags.MINEABLE_WITH_AXE)) {
        NpcManager.equipActionItem(npc,
            stack -> NpcManager.itemPathEndsWith(stack, "_axe"));
    } else if (state.is(net.minecraft.tags.BlockTags.MINEABLE_WITH_PICKAXE)) {
        NpcManager.equipActionItem(npc,
            stack -> NpcManager.itemPathEndsWith(stack, "_pickaxe"));
    } else if (state.is(net.minecraft.tags.BlockTags.MINEABLE_WITH_SHOVEL)) {
        NpcManager.equipActionItem(npc,
            stack -> NpcManager.itemPathEndsWith(stack, "_shovel"));
    } else if (state.is(net.minecraft.tags.BlockTags.MINEABLE_WITH_HOE)) {
        NpcManager.equipActionItem(npc,
            stack -> NpcManager.itemPathEndsWith(stack, "_hoe"));
    }
    }

    /**
     * group_project — let the crew coordinate on ONE shared structure. Actions:
     *   set_goal   — establish/announce the group's shared project goal.
     *   join       — sign up as a builder for the current project.
     *   design     — add a block to the shared blueprint (the agreed design).
     *   build_next — place the next block of the shared design (if you have the material).
     *   status     — see the current project goal, progress, and who's building.
     * This is what lets the crew build a house TOGETHER instead of each doing their own thing.
     */
    private final class GroupProjectTool implements Tool {
        @Override
        public String name() {
            return "group_project";
        }

        @Override
        public String description() {
            return "Coordinate with the other AI Players on ONE shared structure. Actions: set_goal "
                + "(announce the group project), join (sign up as a builder), design (add a block to the "
                + "shared blueprint), build_next (place the next block of the shared design), status "
                + "(see the project and progress).";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            final JsonObject action = new JsonObject();
            action.addProperty("type", "string");
            final JsonArray actions = new JsonArray();
            actions.add("set_goal");
            actions.add("join");
            actions.add("design");
            actions.add("build_next");
            actions.add("status");
            action.addProperty("enum", "");
            action.add("enum", actions);
            action.addProperty("description", "What to do with the group project.");
            properties.add("action", action);

            // Optional fields for set_goal (goal text) and design (block + x/y/z).
            final JsonObject goal = new JsonObject();
            goal.addProperty("type", "string");
            goal.addProperty("description", "For set_goal: the shared project goal text.");
            properties.add("goal", goal);
            final JsonObject block = new JsonObject();
            block.addProperty("type", "string");
            block.addProperty("description", "For design: the block registry id to add to the blueprint.");
            properties.add("block", block);
            final JsonObject x = new JsonObject();
            x.addProperty("type", "integer");
            x.addProperty("description", "For design: X coordinate of the block in the shared design.");
            properties.add("x", x);
            final JsonObject y = new JsonObject();
            y.addProperty("type", "integer");
            y.addProperty("description", "For design: Y coordinate.");
            properties.add("y", y);
            final JsonObject z = new JsonObject();
            z.addProperty("type", "integer");
            z.addProperty("description", "For design: Z coordinate.");
            properties.add("z", z);

            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            final JsonArray required = new JsonArray();
            required.add("action");
            schema.add("required", required);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final String action = arguments.has("action") ? arguments.get("action").getAsString().toLowerCase() : "";
            final GroupProject project = GroupProject.load(server);

            switch (action) {
                case "set_goal": {
                    final String goalText = arguments.has("goal") ? arguments.get("goal").getAsString() : "";
                    if (goalText.isEmpty()) {
                        return "Error: 'goal' is required for set_goal (what are we building together?).";
                    }
                    final GroupProject newProject = project != null ? project : new GroupProject();
                    newProject.goal = goalText;
                    newProject.active = true;
                    newProject.addBuilder(npc.getUUID());
                    GroupProject.save(server, newProject);
                    return "Announced the group project: \"" + goalText + "\". I joined as a builder. "
                        + "Other AI Players can join and we'll build it together.";
                }
                case "join": {
                    if (project == null) {
                        return "There's no group project yet. Use group_project set_goal to start one.";
                    }
                    project.addBuilder(npc.getUUID());
                    GroupProject.save(server, project);
                    return "Joined the group project \"" + project.goal + "\" as a builder.";
                }
                case "design": {
                    if (project == null) {
                        return "There's no group project yet. Use group_project set_goal to start one.";
                    }
                    final String blockArg = arguments.has("block") ? arguments.get("block").getAsString() : "";
                    if (blockArg.isEmpty() || !arguments.has("x") || !arguments.has("y") || !arguments.has("z")) {
                        return "Error: design needs 'block' and x, y, z coordinates.";
                    }
                    final net.minecraft.core.BlockPos pos = new net.minecraft.core.BlockPos(
                        arguments.get("x").getAsInt(), arguments.get("y").getAsInt(), arguments.get("z").getAsInt());
                    project.setBlock(pos, blockArg);
                    GroupProject.save(server, project);
                    return "Added " + blockArg + " at (" + pos.getX() + ", " + pos.getY() + ", " + pos.getZ()
                        + ") to the shared design. The design now has " + project.size() + " block(s).";
                }
                case "build_next": {
                    if (project == null || project.isEmpty()) {
                        return "There's no shared design to build yet. Use group_project design to add blocks.";
                    }
                    if (!project.isBuilder(npc.getUUID())) {
                        return "You're not a builder for this project. Use group_project join to sign up.";
                    }
                    return buildNextFromDesign(project);
                }
                case "status": {
                    if (project == null) {
                        return "There's no active group project right now.";
                    }
                    final StringBuilder sb = new StringBuilder("Group project: \"" + project.goal + "\". ");
                    sb.append("Shared design has ").append(project.size()).append(" block(s). ");
                    sb.append("Builders: ").append(project.builders.size()).append(". ");
                    // Count how many design blocks are already placed in the world.
                    int placed = 0;
                    for (final Map.Entry<String, String> entry : project.blocks.entrySet()) {
                        final String[] parts = entry.getKey().split(",");
                        if (parts.length == 3) {
                            try {
                                final net.minecraft.core.BlockPos pos = new net.minecraft.core.BlockPos(
                                    Integer.parseInt(parts[0]), Integer.parseInt(parts[1]), Integer.parseInt(parts[2]));
                                if (!npc.level().getBlockState(pos).isAir()) {
                                    placed++;
                                }
                            } catch (final NumberFormatException ignored) {
                                // skip malformed
                            }
                        }
                    }
                    sb.append("Placed so far: ").append(placed).append("/").append(project.size()).append(".");
                    return sb.toString();
                }
                default:
                    return "Error: 'action' must be set_goal, join, design, build_next, or status.";
            }
        }

        /**
         * Places the next block of the shared design that isn't yet in the world, if the NPC has the
         * material and can reach the spot. Returns a status message.
         */
        private String buildNextFromDesign(final GroupProject project) {
            final net.minecraft.world.level.Level level = npc.level();
            final Region protectedRegions = Region.load(server);
            for (final Map.Entry<String, String> entry : project.blocks.entrySet()) {
                final String[] parts = entry.getKey().split(",");
                if (parts.length != 3) {
                    continue;
                }
                int x, y, z;
                try {
                    x = Integer.parseInt(parts[0]);
                    y = Integer.parseInt(parts[1]);
                    z = Integer.parseInt(parts[2]);
                } catch (final NumberFormatException e) {
                    continue;
                }
                final net.minecraft.core.BlockPos pos = new net.minecraft.core.BlockPos(x, y, z);

                // Skip if already placed.
                if (!level.getBlockState(pos).isAir()) {
                    continue;
                }

                // Resolve the block to place.
                final net.minecraft.resources.Identifier blockId = net.minecraft.resources.Identifier.parse(entry.getValue());
                final net.minecraft.world.level.block.Block block = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getValue(blockId);
                if (block == null) {
                    continue; // Unknown block in the design; skip.
                }

                // Reach check.
                final double reach = 5.0;
                if (pos.distToCenterSqr(npc.position()) > reach * reach) {
                    return "The next spot (" + x + ", " + y + ", " + z + ") is too far. Move closer (within "
                        + (int) reach + " blocks) and call build_next again.";
                }
                final String protectedMessage = territoryBlockMessage(level, pos, protectedRegions);
                if (protectedMessage != null) {
                    return protectedMessage;
                }
                final String obstruction = placementObstruction(level, pos, block.defaultBlockState());
                if (obstruction != null) {
                    return obstruction;
                }

                // Find the block item in the NPC's inventory.
                int foundSlot = -1;
                for (int slot = 0; slot < NpcData.INVENTORY_SIZE; slot++) {
                    final net.minecraft.world.item.ItemStack stack = NpcData.getItem(npc, slot);
                    if (!stack.isEmpty() && stack.getItem() instanceof net.minecraft.world.item.BlockItem blockItem
                            && blockItem.getBlock() == block) {
                        foundSlot = slot;
                        break;
                    }
                }
                if (foundSlot < 0) {
                    return "I don't have " + entry.getValue() + " to place the next block. Gather it first.";
                }

                // Place it.
                faceBlock(pos);
                if (level.setBlock(pos, block.defaultBlockState(), 3, 512)) {
                    final net.minecraft.world.item.ItemStack stack = NpcData.getItem(npc, foundSlot);
                    stack.shrink(1);
                    NpcData.setItem(npc, foundSlot, stack);
                    if (npc.level().getServer() != null) {
                        NpcFileStorage.save(npc.level().getServer(), npc);
                    }
                    NpcData.addSkillXp(npc, NpcData.SKILL_BUILDING, 5);
                    return "Placed " + entry.getValue() + " at (" + x + ", " + y + ", " + z
                        + ") — contributing to the group project. Call build_next to place more.";
                }
            }
            return "The shared design looks complete (or I can't reach any missing blocks right now).";
        }
    }

    /** Record and read shared, dimension-aware spatial knowledge for the crew. */
    private final class WorldKnowledgeTool implements Tool {
        @Override
        public String name() {
            return "world_knowledge";
        }

        @Override
        public String description() {
            return "Record or list SHARED world locations known by the whole AI Player crew: landmarks, "
                + "resources, hazards, and waypoints. Records include dimension and coordinates; nearby "
                + "resources and hazards are also saved automatically when discovered.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            final JsonObject action = new JsonObject();
            action.addProperty("type", "string");
            final JsonArray actions = new JsonArray();
            actions.add("record");
            actions.add("list");
            action.addProperty("enum", "");
            action.add("enum", actions);
            action.addProperty("description", "record a shared location or list known locations.");
            properties.add("action", action);

            final JsonObject category = new JsonObject();
            category.addProperty("type", "string");
            final JsonArray categories = new JsonArray();
            categories.add(WorldKnowledge.CATEGORY_LANDMARK);
            categories.add(WorldKnowledge.CATEGORY_RESOURCE);
            categories.add(WorldKnowledge.CATEGORY_HAZARD);
            categories.add(WorldKnowledge.CATEGORY_WAYPOINT);
            category.add("enum", categories);
            category.addProperty("description", "For record: landmark, resource, hazard, or waypoint (default landmark).");
            properties.add("category", category);

            final JsonObject description = new JsonObject();
            description.addProperty("type", "string");
            description.addProperty("description", "For record: what is at this location (e.g. 'village', 'coal vein', 'lava pool', 'our base').");
            properties.add("description", description);

            for (final String coordinate : new String[] {"x", "y", "z"}) {
                final JsonObject property = new JsonObject();
                property.addProperty("type", "integer");
                property.addProperty("description", "Optional location coordinate; provide x, y, and z together. Defaults to your current position.");
                properties.add(coordinate, property);
            }

            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            final JsonArray required = new JsonArray();
            required.add("action");
            schema.add("required", required);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final String action = arguments.has("action") ? arguments.get("action").getAsString().toLowerCase() : "";
            final WorldKnowledge knowledge = WorldKnowledge.load(server);

            switch (action) {
                case "record": {
                    final String desc = arguments.has("description") ? arguments.get("description").getAsString() : "";
                    if (desc.isEmpty()) {
                        return "Error: 'description' is required for record (what is this place?).";
                    }
                    final boolean hasX = arguments.has("x");
                    final boolean hasY = arguments.has("y");
                    final boolean hasZ = arguments.has("z");
                    final int coordinateCount = (hasX ? 1 : 0) + (hasY ? 1 : 0) + (hasZ ? 1 : 0);
                    if (coordinateCount != 0 && coordinateCount != 3) {
                        return "Error: provide all of x, y, and z, or omit all three to use your current position.";
                    }
                    final net.minecraft.core.BlockPos pos = hasX
                        ? new net.minecraft.core.BlockPos(
                            arguments.get("x").getAsInt(), arguments.get("y").getAsInt(), arguments.get("z").getAsInt())
                        : npc.blockPosition();
                    final String category = arguments.has("category")
                        ? arguments.get("category").getAsString().toLowerCase() : WorldKnowledge.CATEGORY_LANDMARK;
                    if (!java.util.Set.of(WorldKnowledge.CATEGORY_LANDMARK, WorldKnowledge.CATEGORY_RESOURCE,
                            WorldKnowledge.CATEGORY_HAZARD, WorldKnowledge.CATEGORY_WAYPOINT).contains(category)) {
                        return "Error: category must be landmark, resource, hazard, or waypoint.";
                    }
                    final String npcName = npc.getCustomName() != null ? npc.getCustomName().getString() : "NPC";
                    final String dimension = npc.level().dimension().identifier().toString();
                    final net.minecraft.world.level.block.state.BlockState recordedState =
                        npc.level().getBlockState(pos);
                    if (WorldKnowledge.CATEGORY_RESOURCE.equals(category) && recordedState.isAir()) {
                        return "Error: a resource record must point to a non-air block; provide the resource block coordinates.";
                    }
                    final String blockId = WorldKnowledge.CATEGORY_RESOURCE.equals(category)
                        ? net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(recordedState.getBlock()).toString()
                        : "";
                    final boolean changed = knowledge.addRecord(new WorldKnowledge.LocationRecord(
                        category, desc, dimension, pos, npcName, blockId));
                    if (changed) {
                        WorldKnowledge.save(server, knowledge);
                    }
                    return "Recorded shared " + category + " \"" + desc + "\" at " + dimension + " ("
                        + pos.getX() + ", " + pos.getY() + ", " + pos.getZ() + ").";
                }
                case "list": {
                    if (knowledge.records.isEmpty()) {
                        return "No shared locations recorded yet. Use world_knowledge record or discover resources and hazards.";
                    }
                    final String currentDimension = npc.level().dimension().identifier().toString();
                    final java.util.List<WorldKnowledge.LocationRecord> shownRecords = knowledge.records.stream()
                        .sorted(java.util.Comparator
                            .comparingInt((WorldKnowledge.LocationRecord record) ->
                                record.dimension.equals(currentDimension) ? 0 : 1)
                            .thenComparingDouble(record -> record.pos().distSqr(npc.blockPosition())))
                        .limit(64)
                        .toList();
                    final StringBuilder sb = new StringBuilder("Known shared locations (" + knowledge.records.size()
                        + "; showing up to " + shownRecords.size() + ", nearest/current dimension first):\n");
                    for (final WorldKnowledge.LocationRecord record : shownRecords) {
                        sb.append("- [").append(record.category).append("] ").append(record.description)
                            .append(" at ").append(record.dimension.isEmpty() ? "unknown dimension" : record.dimension)
                            .append(" (").append(record.x).append(", ").append(record.y).append(", ")
                            .append(record.z).append(")");
                        if (record.stale) {
                            sb.append(" [stale; needs rechecking]");
                        }
                        if (!record.discoveredBy.isEmpty()) {
                            sb.append(" [found by ").append(record.discoveredBy).append("]");
                        }
                        sb.append('\n');
                    }
                    return sb.toString();
                }
                default:
                    return "Error: 'action' must be record or list.";
            }
        }
    }

    /**
     * region — claim and manage a protected REGION of the world. A region engages (becomes protected
     * and a coordination spot) when its owner/members are present, and disengages when they leave.
     * Actions:
     *   claim — claim the area around you as a region (with a name and radius).
     *   list  — see all claimed regions.
     *   join  — add yourself as a member of a named region.
     * Regions protect the area from outsiders and give the crew a place to gather/coordinate.
     */
    private final class RegionTool implements Tool {
        @Override
        public String name() {
            return "region";
        }

        @Override
        public String description() {
            return "Claim and manage a protected REGION. Actions: claim (claim the area around you as "
                + "a named region), list (see all regions), join (add yourself to a named region). A "
                + "region engages when its owner/members are present and protects the area.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            final JsonObject action = new JsonObject();
            action.addProperty("type", "string");
            final JsonArray actions = new JsonArray();
            actions.add("claim");
            actions.add("list");
            actions.add("join");
            action.addProperty("enum", "");
            action.add("enum", actions);
            action.addProperty("description", "claim, list, or join a region.");
            properties.add("action", action);

            final JsonObject name = new JsonObject();
            name.addProperty("type", "string");
            name.addProperty("description", "For claim/join: the region name.");
            properties.add("name", name);

            final JsonObject radius = new JsonObject();
            radius.addProperty("type", "integer");
            radius.addProperty("description", "For claim: the region radius in blocks (default 8, max 32).");
            properties.add("radius", radius);

            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            final JsonArray required = new JsonArray();
            required.add("action");
            schema.add("required", required);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final String action = arguments.has("action") ? arguments.get("action").getAsString().toLowerCase() : "";
            final Region region = Region.load(server);
            final String npcName = npc.getCustomName() != null ? npc.getCustomName().getString() : "NPC";

            switch (action) {
                case "claim": {
                    final String name = arguments.has("name") && !arguments.get("name").getAsString().isEmpty()
                        ? arguments.get("name").getAsString() : npcName + "'s region";
                    int radius = arguments.has("radius") ? arguments.get("radius").getAsInt() : 8;
                    radius = Math.max(2, Math.min(32, radius));
                    final Region.Claim claim = new Region.Claim(name, npc.blockPosition(), radius, npcName);
                    claim.members.add(npc.getUUID());
                    region.addClaim(claim);
                    Region.save(server, region);
                    return "Claimed region \"" + name + "\" (radius " + radius + ") centered at ("
                        + npc.blockPosition().getX() + ", " + npc.blockPosition().getY() + ", "
                        + npc.blockPosition().getZ() + "). It engages when you or members are present.";
                }
                case "join": {
                    final String name = arguments.has("name") ? arguments.get("name").getAsString() : "";
                    final Region.Claim claim = region.findByName(name);
                    if (claim == null) {
                        return "No region named \"" + name + "\" exists. Use region list to see the regions.";
                    }
                    claim.members.add(npc.getUUID());
                    Region.save(server, region);
                    return "Joined region \"" + claim.name + "\" as a member.";
                }
                case "list": {
                    if (region.claims.isEmpty()) {
                        return "No regions claimed yet. Use region claim to claim an area.";
                    }
                    final StringBuilder sb = new StringBuilder("Claimed regions (" + region.claims.size() + "):\n");
                    for (final Region.Claim claim : region.claims) {
                        sb.append("- ").append(claim.name).append(" (owner: ").append(claim.owner)
                            .append(", radius ").append(claim.radius).append(", members: ").append(claim.members.size())
                            .append(") at (").append(claim.centerX).append(", ").append(claim.centerY)
                            .append(", ").append(claim.centerZ).append(")\n");
                    }
                    return sb.toString();
                }
                default:
                    return "Error: 'action' must be claim, list, or join.";
            }
        }
    }

    /**
     * fish — let the NPC fish in nearby water to gather food (fish). The NPC needs a fishing rod and
     * water nearby; it casts a line and reels in a fish. This gives
     * the NPC a renewable food source beyond farming/gathering.
     */
    private final class FishingTool implements Tool {
        /** How far (in blocks) the NPC must be from water to fish. */
        private static final double WATER_REACH = 6.0;
        /** Chance per cast that the NPC fails (misses / catches nothing), for realism. ~2%. */
        private static final double FAILURE_RATE = 0.02;
        /** Default number of casts to attempt in one autonomous fishing session. */
        private static final int DEFAULT_CASTS = 8;
        /** Max casts in one call (safety cap). */
        private static final int MAX_CASTS = 32;

        @Override
        public String name() {
            return "fish";
        }

        @Override
        public String description() {
            return "Fish in nearby water to gather food (fish). You need a fishing rod in your inventory "
                + "and water nearby. AUTONOMOUS: the NPC casts repeatedly (default 8 casts, or set "
                + "'casts') and stops as soon as it catches something — so one call can land a meal. "
                + "Each cast has a small chance (~2%) of failing (catching nothing), for realism. "
                + "Re-run to keep fishing. A renewable food source beyond farming.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            final JsonObject properties = new JsonObject();
            final JsonObject casts = new JsonObject();
            casts.addProperty("type", "integer");
            casts.addProperty("description",
                "Optional: how many casts to attempt (default 8, max 32). Stops early on a catch.");
            properties.add("casts", casts);
            schema.add("properties", properties);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            // Require water nearby.
            if (!isWaterNearby()) {
                return "There's no water nearby to fish in. Find some water and try again.";
            }

            if (!NpcManager.equipActionItem(npc,
                    stack -> NpcManager.itemPathEndsWith(stack, "fishing_rod"))) {
                return "You need a fishing rod in your inventory before you can fish.";
            }

            // Autonomous multi-cast loop: cast repeatedly, stop on a catch (or after N casts).
            final int requestedCasts = arguments.has("casts")
                ? Math.max(1, Math.min(MAX_CASTS, arguments.get("casts").getAsInt()))
                : DEFAULT_CASTS;
            final java.util.Random random = new java.util.Random();
            int caught = 0;
            int failed = 0;
            int casts = 0;
            String lastResult = null;

            for (int i = 0; i < requestedCasts; i++) {
                casts++;
                // ~2% chance this cast fails (catches nothing), for realism/surprise.
                if (random.nextDouble() < FAILURE_RATE) {
                    failed++;
                    lastResult = "cast #" + casts + ": nothing bit";
                    continue;
                }
                // A successful cast: reel in a fish.
                final net.minecraft.world.item.ItemStack fish =
                    new net.minecraft.world.item.ItemStack(pickFish(random));
                NpcData.addItem(npc, fish);
                caught++;
                lastResult = "cast #" + casts + ": caught " + fish.getDisplayName().getString();
                // Stop as soon as we've caught something (one meal is enough for a session).
                break;
            }

            if (npc.level().getServer() != null) {
                NpcFileStorage.save(npc.level().getServer(), npc);
            }
            // Practice makes perfect: fishing improves the NPC's fishing skill.
            NpcData.addSkillXp(npc, NpcData.SKILL_FISHING, 5 * casts);

            if (caught > 0) {
                return "Fished for " + casts + " cast(s) and caught something! " + lastResult
                    + (failed > 0 ? " (" + failed + " cast(s) caught nothing.)" : "")
                    + " Total fish this session: " + caught + ".";
            }
            return "Fished for " + casts + " cast(s) but caught nothing this time"
                + (failed > 0 ? " (" + failed + " failed cast(s).)" : "")
                + ". Re-run to keep trying.";
        }

        /** Pick a fish type to catch (mostly cod/salmon, occasionally something nicer). */
        private net.minecraft.world.item.Item pickFish(final java.util.Random random) {
            final int roll = random.nextInt(10);
            if (roll == 0) {
                return net.minecraft.world.item.Items.PUFFERFISH;
            }
            if (roll <= 2) {
                return net.minecraft.world.item.Items.SALMON;
            }
            if (roll <= 4) {
                return net.minecraft.world.item.Items.TROPICAL_FISH;
            }
            return net.minecraft.world.item.Items.COD;
        }

        /** Returns true if there's water within reach of the NPC. */
        private boolean isWaterNearby() {
            return findNearbyWater() != null;
        }

        /** Finds a nearby water block within reach, or null if there is none. */
        private net.minecraft.core.BlockPos findNearbyWater() {
            final net.minecraft.core.BlockPos origin = npc.blockPosition();
            final int radius = (int) Math.ceil(WATER_REACH);
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dy = -radius; dy <= radius; dy++) {
                    for (int dz = -radius; dz <= radius; dz++) {
                        final net.minecraft.core.BlockPos pos = origin.offset(dx, dy, dz);
                        final net.minecraft.world.level.block.state.BlockState state = npc.level().getBlockState(pos);
                        if (state.is(net.minecraft.world.level.block.Blocks.WATER)) {
                            return pos;
                        }
                    }
                }
            }
            return null;
        }
    }

    /**
     * set_goal — let the NPC set (or change/clear) its long-term goal: a direction above short-term
     * plans (e.g. "build a castle", "become the best blacksmith", "gather enough resources to survive").
     * The goal gives the NPC purpose; its plans and actions ladder up toward it.
     */
    private final class SetGoalTool implements Tool {
        @Override
        public String name() {
            return "set_goal";
        }

        @Override
        public String description() {
            return "Set your long-term goal — a direction above your short-term plans (e.g. 'build a castle', "
                + "'become the best blacksmith', 'gather enough resources to survive'). Your plans and actions "
                + "should work toward this. Pass an empty string to clear your goal.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            final JsonObject goal = new JsonObject();
            goal.addProperty("type", "string");
            goal.addProperty("description", "The long-term goal (e.g. 'build a castle'). Empty string clears it.");
            properties.add("goal", goal);

            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            final JsonArray required = new JsonArray();
            required.add("goal");
            schema.add("required", required);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final String goal = arguments.has("goal") ? arguments.get("goal").getAsString().trim() : "";
            if (goal.isEmpty()) {
                NpcData.setGoal(npc, null);
                if (npc.level().getServer() != null) {
                    NpcFileStorage.save(npc.level().getServer(), npc);
                }
                return "Your long-term goal has been cleared.";
            }
            // Goal stability: if the new goal is essentially the same as the current one (case- and
            // whitespace-insensitive), don't churn it — just confirm. This prevents the NPC from
            // flailing by re-declaring the same goal every turn.
            final String current = NpcData.getGoal(npc);
            if (current != null && normalizeGoal(current).equals(normalizeGoal(goal))) {
                return "Your long-term goal is already \"" + current + "\" — no change needed. Keep "
                    + "working toward it; don't re-declare it.";
            }
            NpcData.setGoal(npc, goal);
            if (npc.level().getServer() != null) {
                NpcFileStorage.save(npc.level().getServer(), npc);
            }
            return "Your long-term goal is now: \"" + goal + "\". Let your plans work toward it. "
                + "Stick with this goal across turns — only change it if your situation genuinely "
                + "requires a different direction, not just because a turn passed.";
        }

        /** Normalizes a goal for comparison (lowercase, collapse whitespace) so trivial rephrasings match. */
        private static String normalizeGoal(final String goal) {
            return goal.toLowerCase(java.util.Locale.ROOT).replaceAll("\\s+", " ").trim();
        }
    }

    /**
     * trade — let the NPC trade with a nearby villager: it finds a villager, looks at its offers, and
     * completes a trade (giving the villager its cost and receiving the result). This gives the NPC an
     * economy — a way to exchange resources for goods it can't easily gather itself.
     */
    private final class TradeTool implements Tool {
        /** How far (in blocks) the NPC must be from a villager to trade. */
        private static final double TRADE_REACH = 6.0;

        @Override
        public String name() {
            return "trade";
        }

        @Override
        public String description() {
            return "Trade with a nearby villager: give them what they want and receive goods in return. "
                + "Specify what you want to buy (e.g. 'emerald', 'bread'), or omit it to make the first "
                + "trade the villager offers that you can afford. You must be near a villager.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            final JsonObject want = new JsonObject();
            want.addProperty("type", "string");
            want.addProperty("description", "Optional: what you want to buy from the villager (e.g. 'emerald'). Omit to trade for the first affordable offer.");
            properties.add("want", want);

            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final String want = arguments.has("want") ? arguments.get("want").getAsString().trim().toLowerCase() : "";

            // Find a nearby villager.
            final net.minecraft.world.entity.npc.villager.Villager villager = findNearbyVillager();
            if (villager == null) {
                return "There's no villager nearby to trade with. Find a villager and try again.";
            }

            final net.minecraft.world.item.trading.MerchantOffers offers = villager.getOffers();
            if (offers == null || offers.isEmpty()) {
                return "The villager has no trades to offer right now.";
            }

            // Find an offer: prefer one matching what we want, else the first affordable one.
            net.minecraft.world.item.trading.MerchantOffer chosen = null;
            for (final net.minecraft.world.item.trading.MerchantOffer offer : offers) {
                if (offer.isOutOfStock()) {
                    continue;
                }
                final String resultName = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(offer.getResult().getItem()).getPath();
                if (!want.isEmpty() && !resultName.contains(want)) {
                    continue;
                }
                // Check the NPC can afford the cost (cost A).
                if (canAfford(offer.getCostA())) {
                    chosen = offer;
                    break;
                }
            }
            if (chosen == null) {
                return want.isEmpty()
                    ? "The villager's trades are all either out of stock or too expensive for what I have."
                    : "The villager has no affordable '" + want + "' trade right now.";
            }

            // Complete the trade: consume the cost and give the result.
            consumeCost(chosen.getCostA());
            final net.minecraft.world.item.ItemStack result = chosen.getResult().copy();
            NpcData.addItem(npc, result);
            chosen.increaseUses();
            if (npc.level().getServer() != null) {
                NpcFileStorage.save(npc.level().getServer(), npc);
            }
            return "Traded with the villager: gave " + chosen.getCostA().getCount() + "x "
                + chosen.getCostA().getDisplayName().getString() + " and received " + result.getCount() + "x "
                + result.getDisplayName().getString() + ".";
        }

        /** Finds a nearby villager within trade reach, or null if there is none. */
        private net.minecraft.world.entity.npc.villager.Villager findNearbyVillager() {
            final net.minecraft.world.phys.AABB area = npc.getBoundingBox().inflate(TRADE_REACH, TRADE_REACH, TRADE_REACH);
            for (final net.minecraft.world.entity.Entity entity : npc.level().getEntities(npc, area,
                    e -> !e.isRemoved() && e.isAlive())) {
                if (entity instanceof net.minecraft.world.entity.npc.villager.Villager villager) {
                    return villager;
                }
            }
            return null;
        }

        /** Returns true if the NPC's inventory has at least the given cost stack. */
        private boolean canAfford(final net.minecraft.world.item.ItemStack cost) {
            int have = 0;
            for (int slot = 0; slot < NpcData.INVENTORY_SIZE; slot++) {
                final net.minecraft.world.item.ItemStack stack = NpcData.getItem(npc, slot);
                if (!stack.isEmpty() && net.minecraft.world.item.ItemStack.isSameItem(stack, cost)) {
                    have += stack.getCount();
                }
            }
            return have >= cost.getCount();
        }

        /** Consumes the given cost stack from the NPC's inventory. */
        private void consumeCost(final net.minecraft.world.item.ItemStack cost) {
            int remaining = cost.getCount();
            for (int slot = 0; slot < NpcData.INVENTORY_SIZE && remaining > 0; slot++) {
                final net.minecraft.world.item.ItemStack stack = NpcData.getItem(npc, slot);
                if (stack.isEmpty() || !net.minecraft.world.item.ItemStack.isSameItem(stack, cost)) {
                    continue;
                }
                final int take = Math.min(remaining, stack.getCount());
                stack.shrink(take);
                remaining -= take;
                NpcData.setItem(npc, slot, stack.isEmpty() ? net.minecraft.world.item.ItemStack.EMPTY : stack);
            }
        }
    }

    /**
     * repair — let the NPC repair its home (or any structure it built) using its blueprint. It
     * compares the blueprint to the world, finds blocks that are missing or wrong (e.g. a hole a
     * creeper blew in a wall), and places the correct block back — gathering the material from its
     * inventory if it has it, or reporting what it needs if it doesn't. This is how the NPC keeps
     * its home intact.
     */
    private final class RepairTool implements Tool {
        /** How far (in blocks) from the NPC to scan for blueprint blocks to repair. */
        private static final int REPAIR_RADIUS = 32;
        /** Safety cap on how many blocks one repair call will fix. */
        private static final int MAX_REPAIR = 64;

        @Override
        public String name() {
            return "repair";
        }

        @Override
        public String description() {
            return "Repair your home (or any structure you built) using your blueprint — like a 3D printer "
                + "filling in the gaps. Compares the blueprint to the world, finds blocks that are missing "
                + "or wrong (like a hole a creeper blew in a wall), and places the correct block back. It "
                + "repairs the STRUCTURE (walls/floor/roof) only — it will NOT clear or remove items, "
                + "containers, or anything inside the house; occupied spaces are skipped. Uses material "
                + "from your inventory if you have it, or tells you what you need to gather.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", new JsonObject());
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final net.minecraft.server.MinecraftServer server = npc.level().getServer();
            if (server == null) {
                return "Error: repair is only available on a server.";
            }
            final NpcBlueprint blueprint = NpcBlueprint.load(server, npc.getUUID());
            if (blueprint.isEmpty()) {
                return "You don't have a blueprint yet — build something first (use place_block) and it "
                    + "will be recorded so you can repair it later.";
            }

            final net.minecraft.world.level.Level level = npc.level();
            final net.minecraft.core.BlockPos origin = npc.blockPosition();
            final Region protectedRegions = Region.load(server);
            int repaired = 0;
            int missingMaterial = 0;
            int skippedUnsafeBlocks = 0;
            int failedPlacements = 0;
            final java.util.Set<String> neededMaterials = new java.util.LinkedHashSet<>();

            // Compare the blueprint to the world: find blocks that are missing or wrong.
            for (final java.util.Map.Entry<net.minecraft.core.BlockPos, String> entry : blueprint.entries()) {
                if (repaired >= MAX_REPAIR) {
                    break;
                }
                final net.minecraft.core.BlockPos pos = entry.getKey();
                // Only repair blocks near the NPC (so it doesn't teleport-fix a distant structure).
                if (pos.distManhattan(origin) > REPAIR_RADIUS) {
                    continue;
                }
                final String expectedId = entry.getValue();
                final net.minecraft.world.level.block.Block expectedBlock = NpcBlueprint.resolveBlock(expectedId);
                if (expectedBlock == null) {
                    continue; // Unknown block; skip.
                }
                final net.minecraft.world.level.block.state.BlockState currentState = level.getBlockState(pos);
                // If the block is already correct, nothing to do.
                if (currentState.is(expectedBlock)) {
                    continue;
                }
                if (territoryBlockMessage(level, pos, protectedRegions) != null) {
                    skippedUnsafeBlocks++;
                    continue;
                }
                // The block is missing or wrong: try to repair it.
                if (hasMaterial(expectedBlock)) {
                    final net.minecraft.world.level.block.state.BlockState expectedState = expectedBlock.defaultBlockState();
                    if (placementObstruction(level, pos, expectedState) != null) {
                        skippedUnsafeBlocks++;
                        continue;
                    }
                    faceBlock(pos);
                    if (level.setBlock(pos, expectedState, 3)) {
                        consumeMaterial(expectedBlock);
                        repaired++;
                    } else {
                        failedPlacements++;
                    }
                } else {
                    missingMaterial++;
                    neededMaterials.add(expectedId);
                }
            }

            if (npc.level().getServer() != null) {
                NpcFileStorage.save(npc.level().getServer(), npc);
            }

            final StringBuilder report = new StringBuilder();
            if (repaired > 0) {
                report.append("Repaired ").append(repaired).append(" block(s) of your structure.");
            }
            if (missingMaterial > 0) {
                if (repaired > 0) {
                    report.append(" ");
                }
                report.append("But ").append(missingMaterial).append(" more block(s) need material you don't have: ")
                    .append(String.join(", ", neededMaterials)).append(". Gather those and repair again.");
            }
            if (skippedUnsafeBlocks > 0) {
                if (report.length() > 0) {
                    report.append(" ");
                }
                report.append("Skipped ").append(skippedUnsafeBlocks)
                    .append(" block(s) in protected or occupied spaces.");
            }
            if (failedPlacements > 0) {
                if (report.length() > 0) {
                    report.append(" ");
                }
                report.append("Could not place ").append(failedPlacements).append(" block(s).");
            }
            if (repaired == 0 && missingMaterial == 0 && skippedUnsafeBlocks == 0 && failedPlacements == 0) {
                report.append("Your structure matches the blueprint — nothing to repair.");
            }
            return report.toString();
        }

        /** Returns true if the NPC's inventory has at least one of the given block (as an item). */
        private boolean hasMaterial(final net.minecraft.world.level.block.Block block) {
            final net.minecraft.world.item.Item item = block.asItem();
            if (item == null) {
                return false;
            }
            for (int slot = 0; slot < NpcData.INVENTORY_SIZE; slot++) {
                final net.minecraft.world.item.ItemStack stack = NpcData.getItem(npc, slot);
                if (!stack.isEmpty() && stack.getItem() == item) {
                    return true;
                }
            }
            return false;
        }

        /** Consumes one of the given block (as an item) from the NPC's inventory. */
        private void consumeMaterial(final net.minecraft.world.level.block.Block block) {
            final net.minecraft.world.item.Item item = block.asItem();
            if (item == null) {
                return;
            }
            for (int slot = 0; slot < NpcData.INVENTORY_SIZE; slot++) {
                final net.minecraft.world.item.ItemStack stack = NpcData.getItem(npc, slot);
                if (!stack.isEmpty() && stack.getItem() == item) {
                    stack.shrink(1);
                    NpcData.setItem(npc, slot, stack.isEmpty() ? net.minecraft.world.item.ItemStack.EMPTY : stack);
                    return;
                }
            }
        }
    }

    /**
     * find_resource — scan a wide radius (up to 8 chunks) for a specific material (e.g. trees/logs,
     * stone, sand) and report the NEAREST few matches with their coordinates and distance. This is
     * how the NPC locates resources to walk to and gather, without dumping every block into a giant
     * list — just the closest handful, sorted by distance.
     */
    private final class FindResourceTool implements Tool {
        /** How far (in blocks) to scan for the resource (8 chunks = 128 blocks). */
        private static final int SCAN_RADIUS = 128;
        /** How many nearest matches to report. */
        private static final int MAX_RESULTS = 8;

        @Override
        public String name() {
            return "find_resource";
        }

        @Override
        public String description() {
            return "Find the nearest source of a material within 8 chunks (e.g. 'wood'/'logs' for trees, "
                + "'stone', 'sand', 'coal'). Reports the closest few matches with their coordinates and "
                + "distance, so you know where to walk to gather it. Use this before walking to a resource.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            final JsonObject resource = new JsonObject();
            resource.addProperty("type", "string");
            resource.addProperty("description", "The material to find: 'wood'/'logs' (trees), 'stone', 'sand', 'coal', or any block name.");
            properties.add("resource", resource);

            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            final JsonArray required = new JsonArray();
            required.add("resource");
            schema.add("required", required);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final String resource = arguments.has("resource") ? arguments.get("resource").getAsString().trim().toLowerCase() : "";
            if (resource.isEmpty()) {
                return "Error: 'resource' is required (e.g. 'wood', 'stone', 'sand').";
            }

            // Resolve what to look for: "wood"/"logs" -> the LOGS tag (all tree trunks); else a block.
            final java.util.function.Predicate<net.minecraft.world.level.block.Block> matcher;
            final String displayName;
            if (resource.equals("wood") || resource.equals("logs") || resource.equals("log") || resource.equals("tree")
                    || resource.equals("trees")) {
                // Generic wood search: match ALL tree logs (any wood type), so the NPC sees every
                // available tree rather than being locked to one specific type.
                matcher = block -> block.defaultBlockState().is(net.minecraft.tags.BlockTags.LOGS);
                displayName = "wood (logs)";
            } else if (resource.endsWith(" planks") || resource.equals("planks")) {
                // Planks are CRAFTED, not found in the world. Point the NPC at the source (logs)
                // instead of searching for planks that don't exist naturally.
                final String woodType = resource.equals("planks") ? "" : resource.substring(0, resource.length() - " planks".length());
                return "Planks are crafted from logs, not found in the world. Search for '"
                    + (woodType.isEmpty() ? "wood" : woodType + " logs")
                    + "' instead, then craft planks from the logs you gather.";
            } else {
                // Specific resource: try to resolve the name. Handle "X wood"/"X log" by mapping to
                // the X logs block (e.g. "oak wood" -> oak_log), and "X" -> X block.
                net.minecraft.world.level.block.Block targetBlock = resolveResourceBlock(resource);
                if (targetBlock == null) {
                    return "Error: I don't recognize the resource '" + resource + "'. Try 'wood', 'stone', 'sand', or an exact block name.";
                }
                matcher = block -> block == targetBlock;
                displayName = resource;
            }

            // Scan a radius around the NPC for matching blocks, keeping the nearest few. Only blocks
            // the NPC could actually SEE (line of sight, not hidden behind solid walls) are reported —
            // no "cheating" by knowing what's behind stone/cobblestone.
            final net.minecraft.world.level.Level level = npc.level();
            final net.minecraft.core.BlockPos origin = npc.blockPosition();
            final java.util.List<net.minecraft.core.BlockPos> matches = new java.util.ArrayList<>();
            // Scan in a coarse grid for efficiency (every 2 blocks) rather than every single block.
            final int step = 2;
            for (int dx = -SCAN_RADIUS; dx <= SCAN_RADIUS; dx += step) {
                for (int dy = -32; dy <= 32; dy += step) {
                    for (int dz = -SCAN_RADIUS; dz <= SCAN_RADIUS; dz += step) {
                        final net.minecraft.core.BlockPos pos = origin.offset(dx, dy, dz);
                        final net.minecraft.world.level.block.state.BlockState state = level.getBlockState(pos);
                        if (!state.isAir() && matcher.test(state.getBlock())
                                && NpcToolRegistry.this.hasLineOfSight(level, npc, pos)) {
                            matches.add(pos);
                        }
                    }
                }
            }

            if (matches.isEmpty()) {
                return "I couldn't find any " + displayName + " within 8 chunks of me.";
            }

            // Sort by distance to the NPC and report the nearest few.
            matches.sort((a, b) -> Double.compare(a.distSqr(origin), b.distSqr(origin)));
            final StringBuilder sb = new StringBuilder();
            sb.append("Found ").append(matches.size()).append(" ").append(displayName).append(" block(s) within 8 chunks. Nearest:");
            final WorldKnowledge knowledge = WorldKnowledge.load(server);
            final String dimension = level.dimension().identifier().toString();
            final String npcName = npc.getCustomName() != null ? npc.getCustomName().getString() : "NPC";
            boolean knowledgeChanged = false;
            int reported = 0;
            for (final net.minecraft.core.BlockPos pos : matches) {
                if (reported >= MAX_RESULTS) {
                    break;
                }
                final double dist = Math.sqrt(pos.distSqr(origin));
                sb.append("\n - (" + pos.getX() + ", " + pos.getY() + ", " + pos.getZ() + ") ~" + String.format("%.0f", dist) + " blocks away");
                final String blockId = net.minecraft.core.registries.BuiltInRegistries.BLOCK
                    .getKey(level.getBlockState(pos).getBlock()).toString();
                knowledgeChanged |= knowledge.addRecord(new WorldKnowledge.LocationRecord(
                    WorldKnowledge.CATEGORY_RESOURCE, displayName, dimension, pos, npcName, blockId));
                reported++;
            }
            if (knowledgeChanged) {
                WorldKnowledge.save(server, knowledge);
            }
            sb.append("\nWalk to the nearest one (use move with to_x/to_y/to_z) and gather it.");
            return sb.toString();
        }

    }

    /**
     * gather — mine a whole resource (e.g. an entire tree, or a vein of a block) in ONE action,
     * instead of breaking it block-by-block. The NPC scans a radius around itself for the target
     * block type, breaks them all (collecting the drops), and reports what it gathered. This is how
     * the NPC efficiently gathers wood/stone/dirt for building.
     */
    private final class GatherTool implements TimedTool {
        /**
         * How far (in blocks) from the NPC to scan for the target resource. Generous enough that the
         * NPC can spot a nearby tree/vein and auto-walk to it, rather than requiring it to be right
         * at the NPC's feet. The gather loop then walks to each block and mines it.
         */
        private static final int SCAN_RADIUS = 32;
        /** Safety cap: how many blocks one autonomous gather call will mine before stopping. */
        private static final int MAX_BLOCKS_PER_CALL = 24;
        /** Safety cap: how many total approach/mine attempts before giving up (prevents infinite loops). */
        private static final int MAX_ATTEMPTS_PER_CALL = 48;
        /** Safety cap on how many blocks one gather call will break. */
        private static final int MAX_BLOCKS = 64;

        @Override
        public String name() {
            return "gather";
        }

        @Override
        public String description() {
            return "THE efficient way to gather a resource: queue nearby blocks of one type and I mine them "
                + "all automatically — walking to each, mining it, and collecting the drops, one after another, "
                + "until done. PREFER this over mining blocks one at a time with mine_block when you want a "
                + "resource (wood, stone, etc.). Be reasonably close to the resource (a few blocks) so I can "
                + "reach it; I handle the walking to each block myself. Leaves don't block wood (I mine trunks "
                + "through leaves); solid blocks (stone, dirt) do block. Use 'wood'/'logs' (finds ALL tree "
                + "types), 'stone'/'cobblestone', 'dirt', or an exact block name.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            final JsonObject resource = new JsonObject();
            resource.addProperty("type", "string");
            resource.addProperty("description", "What to gather: 'wood'/'logs' (trees), 'stone', 'dirt', or any block name.");
            properties.add("resource", resource);

            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            final JsonArray required = new JsonArray();
            required.add("resource");
            schema.add("required", required);
            return schema;
        }

        @Override
        public CompletableFuture<String> executeAsync(final JsonObject arguments) {
            final String resource = arguments.has("resource") ? arguments.get("resource").getAsString().trim().toLowerCase() : "";
            if (resource.isEmpty()) {
                return CompletableFuture.completedFuture("Error: 'resource' is required (e.g. 'wood', 'stone', 'dirt').");
            }

            final net.minecraft.world.level.Level level = npc.level();
            final net.minecraft.core.BlockPos origin = npc.blockPosition();

            // Resolve the target block(s) to gather. "wood"/"logs" maps to the LOGS tag (all tree trunks);
            // otherwise try to resolve the given name to a block.
            final java.util.function.Predicate<net.minecraft.world.level.block.Block> matcher;
            final String displayName;
            final boolean gatheringWood =
                resource.equals("wood") || resource.equals("logs") || resource.equals("log");
            if (gatheringWood) {
                matcher = block -> block.defaultBlockState().is(net.minecraft.tags.BlockTags.LOGS);
                displayName = "wood (logs)";
            } else {
                final net.minecraft.resources.Identifier blockId = resolveBlockId(resource);
                if (blockId == null) {
                    return CompletableFuture.completedFuture("Error: I don't recognize the resource '" + resource + "'. Try 'wood', 'stone', 'dirt', or an exact block name.");
                }
                final net.minecraft.world.level.block.Block targetBlock = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getValue(blockId);
                if (targetBlock == null) {
                    return CompletableFuture.completedFuture("Error: couldn't find a block named '" + resource + "'.");
                }
                matcher = block -> block == targetBlock;
                displayName = resource;
            }

            // Queue-based gathering: it's fine to queue up to MAX_BLOCKS matching blocks, but the NPC
            // works through them ONE AT A TIME (each gather call mines the next queued block with the
            // proper break animation/particles/sound), rather than shattering them all instantly. The
            // queue persists across calls, so repeated gather calls keep mining until the queue is empty.
            final int radius = SCAN_RADIUS;
            final NpcManager.NpcState state = NpcManager.getState(npc.getUUID());

            // If there's no queue yet (or it's empty), scan and build one (sorted nearest-first).
            if (state != null && state.gatherQueue.isEmpty()) {
                final java.util.List<net.minecraft.core.BlockPos> found = new java.util.ArrayList<>();
                final int minDy = gatheringWood ? -8 : -1;
                final int maxDy = gatheringWood ? 24 : 3;
                for (int dx = -radius; dx <= radius; dx++) {
                    for (int dy = minDy; dy <= maxDy; dy++) {
                        for (int dz = -radius; dz <= radius; dz++) {
                            final net.minecraft.core.BlockPos pos = origin.offset(dx, dy, dz);
                            if (pos.equals(origin.below())) {
                                continue;
                            }
                            final net.minecraft.world.level.block.state.BlockState st = level.getBlockState(pos);
                            // For wood, use leaf-permeable line of sight so leaves in front of the trunk
                            // don't hide the wood from the scan (the NPC can mine through leaves).
                            final boolean los = gatheringWood
                                ? hasLineOfSightIgnoringLeaves(level, npc, pos)
                                : hasLineOfSight(level, npc, pos);
                            if (!st.isAir() && matcher.test(st.getBlock()) && los) {
                                found.add(pos);
                            }
                        }
                    }
                }
                if (found.isEmpty()) {
                    return CompletableFuture.completedFuture("I couldn't find any " + displayName + " within " + SCAN_RADIUS + " blocks of me. Try moving closer to one.");
                }
                // TARGET LOCKING: group the found blocks into connected structures (one tree / one
                // vein) and gather the NEAREST complete structure, rather than scattered blocks from
                // multiple trees. This makes "gather wood" chop one coherent tree at a time.
                final java.util.List<net.minecraft.core.BlockPos> target =
                    lockOntoNearestStructure(found, origin);
                // Sort the locked structure nearest-first and cap the queue at MAX_BLOCKS.
                target.sort((a, b) -> Double.compare(a.distSqr(origin), b.distSqr(origin)));
                for (int i = 0; i < Math.min(MAX_BLOCKS, target.size()); i++) {
                    state.gatherQueue.add(target.get(i));
                }
            }

            // AUTONOMOUS gather loop: work through the WHOLE queue in one call — approach each block,
            // mine it, collect the drops, then automatically move to the next — until the queue is
            // empty, a safety limit is hit, or a block becomes unreachable. This avoids the old
            // "mine one block per call, then the LLM interleaves moves" ping-pong.
            if (state == null || state.gatherQueue.isEmpty()) {
                return CompletableFuture.completedFuture("I have nothing queued to gather. Call gather again with a resource to queue up blocks.");
            }
            final NpcBlueprint ownBlueprint = server == null
                ? new NpcBlueprint()
                : NpcBlueprint.load(server, npc.getUUID());
            // Counters for the safety limits (how many mined, how many attempts made).
            final int[] mined = {0};
            final int[] attempts = {0};
            return gatherNextBlock(state, ownBlueprint, level, displayName, radius, mined, attempts, gatheringWood);
        }

        /**
         * Recursively mines the next queued block, then chains to the next one, until the queue is
         * empty, a safety limit is reached, or a block is unreachable. Each block is approached,
         * mined (with animation), and its drops collected before moving on. Runs on the agent thread
         * via the returned future chain (each beginMining completes on the server tick thread).
         */
        /**
         * Target locking: group the found blocks into connected structures (blocks touching each
         * other, including diagonally) and return the blocks of the NEAREST structure to the origin.
         * This makes "gather wood" chop one coherent tree (or one vein) at a time, instead of grabbing
         * scattered blocks from multiple trees. Falls back to all blocks if grouping finds nothing.
         */
        private java.util.List<net.minecraft.core.BlockPos> lockOntoNearestStructure(
                final java.util.List<net.minecraft.core.BlockPos> found,
                final net.minecraft.core.BlockPos origin) {
            if (found.size() <= 1) {
                return new java.util.ArrayList<>(found);
            }
            // Build a set for O(1) membership checks.
            final java.util.Set<net.minecraft.core.BlockPos> remaining =
                new java.util.HashSet<>(found);
            final java.util.List<java.util.List<net.minecraft.core.BlockPos>> structures =
                new java.util.ArrayList<>();
            // Flood-fill connected components (6-neighborhood: up/down/north/south/east/west).
            while (!remaining.isEmpty()) {
                final net.minecraft.core.BlockPos seed = remaining.iterator().next();
                final java.util.List<net.minecraft.core.BlockPos> component = new java.util.ArrayList<>();
                final java.util.Deque<net.minecraft.core.BlockPos> stack = new java.util.ArrayDeque<>();
                stack.push(seed);
                while (!stack.isEmpty()) {
                    final net.minecraft.core.BlockPos cur = stack.pop();
                    if (!remaining.remove(cur)) {
                        continue;
                    }
                    component.add(cur);
                    for (final net.minecraft.core.Direction dir : net.minecraft.core.Direction.values()) {
                        final net.minecraft.core.BlockPos neighbor = cur.relative(dir);
                        if (remaining.contains(neighbor)) {
                            stack.push(neighbor);
                        }
                    }
                }
                structures.add(component);
            }
            if (structures.isEmpty()) {
                return new java.util.ArrayList<>(found);
            }
            // Pick the structure whose nearest block is closest to the origin (the tree/vein we're closest to).
            java.util.List<net.minecraft.core.BlockPos> best = structures.get(0);
            double bestDist = Double.MAX_VALUE;
            for (final java.util.List<net.minecraft.core.BlockPos> structure : structures) {
                for (final net.minecraft.core.BlockPos pos : structure) {
                    final double d = pos.distSqr(origin);
                    if (d < bestDist) {
                        bestDist = d;
                        best = structure;
                    }
                }
            }
            return new java.util.ArrayList<>(best);
        }

        private CompletableFuture<String> gatherNextBlock(
                final NpcManager.NpcState state, final NpcBlueprint ownBlueprint,
                final net.minecraft.world.level.Level level, final String displayName, final int radius,
                final int[] mined, final int[] attempts, final boolean gatheringWood) {
            // Safety: stop if we've mined enough or made too many attempts (prevents infinite loops).
            if (mined[0] >= MAX_BLOCKS_PER_CALL || attempts[0] >= MAX_ATTEMPTS_PER_CALL) {
                return CompletableFuture.completedFuture(
                    "Gathered " + mined[0] + " " + displayName + " block(s) (safety limit reached). "
                    + "Call gather again to continue if more are needed.");
            }
            // Skip queued blocks that are gone, in another's territory, or part of this NPC's build.
            net.minecraft.core.BlockPos next = state.gatherQueue.peekFirst();
            while (next != null
                    && (level.getBlockState(next).isAir()
                        || NpcManager.getTerritoryOwner(level, next, npc.getUUID()) != null
                        || ownBlueprint.getBlock(next) != null)) {
                state.gatherQueue.pollFirst();
                next = state.gatherQueue.peekFirst();
            }
            if (next == null) {
                return CompletableFuture.completedFuture(
                    "Finished gathering the queued " + displayName + " blocks (" + mined[0] + " mined).");
            }

            attempts[0]++;
            final net.minecraft.core.BlockPos target = next;
            // Approach the block (walk to a safe adjacent position). If we can't get there, skip it
            // and try the next queued block rather than giving up the whole gather.
            final String approachResult = approachBlockForMining(target);
            if (approachResult != null) {
                state.gatherQueue.pollFirst();
                // Keep going through the queue (don't abort the whole gather on one unreachable block).
                return gatherNextBlock(state, ownBlueprint, level, displayName, radius, mined, attempts, gatheringWood)
                    .thenApply(rest -> "Skipped an unreachable " + displayName + " block. " + rest);
            }
            // For wood, use leaf-permeable line of sight (matching the scan) so blocks behind leaves
            // aren't wrongly skipped as "occluded" — the NPC can mine trunks through leaves.
            final boolean canSee = gatheringWood
                ? hasLineOfSightIgnoringLeaves(level, npc, target)
                : hasLineOfSight(level, npc, target);
            if (!canSee) {
                state.gatherQueue.pollFirst();
                return gatherNextBlock(state, ownBlueprint, level, displayName, radius, mined, attempts, gatheringWood)
                    .thenApply(rest -> "Skipped an occluded " + displayName + " block. " + rest);
            }

            final net.minecraft.world.level.block.state.BlockState nextState = level.getBlockState(target);
            equipMiningTool(nextState);
            // Mine this block; when done, count it and recursively gather the next one.
            return NpcManager.beginMining(npc, target, true, false, displayName, radius + 2, 5)
                .thenCompose(miningResult -> {
                    mined[0]++;
                    return gatherNextBlock(state, ownBlueprint, level, displayName, radius, mined, attempts, gatheringWood)
                        .thenApply(rest -> rest);
                });
        }

        @Override
        public String execute(final JsonObject arguments) {
            return "Mining must be started through the timed mining dispatcher.";
        }

        /** Resolves a resource name to a block registry id, trying common suffixes. Returns null if not found. */
        private net.minecraft.resources.Identifier resolveBlockId(final String name) {
            final net.minecraft.resources.Identifier direct = net.minecraft.resources.Identifier.tryParse("minecraft:" + name);
            if (direct != null && net.minecraft.core.registries.BuiltInRegistries.BLOCK.containsKey(direct)) {
                return direct;
            }
            // Try a few common variations (e.g. "stone" -> "cobblestone" is NOT auto-mapped; only exact).
            return null;
        }

    }

    /**
     * Resolves a resource name to a block, handling flexible naming:
     * - "oak wood" / "oak log" / "oak logs" -> oak_log
     * - "oak" -> oak_log (a bare wood type implies its logs)
     * - exact block names ("stone", "sand", "oak_log") -> that block
     * Returns null if nothing matches. Shared by find_resource and gather.
     */
    private net.minecraft.world.level.block.Block resolveResourceBlock(final String name) {
        // Direct exact match first (e.g. "oak_log", "stone").
        final net.minecraft.resources.Identifier direct = net.minecraft.resources.Identifier.tryParse("minecraft:" + name);
        if (direct != null) {
            final net.minecraft.world.level.block.Block exact =
                net.minecraft.core.registries.BuiltInRegistries.BLOCK.getValue(direct);
            if (exact != null) {
                return exact;
            }
        }
        // "X wood" / "X log" / "X logs" -> "X_log".
        String base = name;
        if (base.endsWith(" wood")) {
            base = base.substring(0, base.length() - " wood".length());
        } else if (base.endsWith(" logs")) {
            base = base.substring(0, base.length() - " logs".length());
        } else if (base.endsWith(" log")) {
            base = base.substring(0, base.length() - " log".length());
        }
        if (!base.equals(name)) {
            final net.minecraft.resources.Identifier logId =
                net.minecraft.resources.Identifier.tryParse("minecraft:" + base + "_log");
            if (logId != null) {
                final net.minecraft.world.level.block.Block logBlock =
                    net.minecraft.core.registries.BuiltInRegistries.BLOCK.getValue(logId);
                if (logBlock != null) {
                    return logBlock;
                }
            }
        }
        // Bare wood type (e.g. "oak", "spruce") -> its logs.
        final net.minecraft.resources.Identifier bareLogId =
            net.minecraft.resources.Identifier.tryParse("minecraft:" + base + "_log");
        if (bareLogId != null) {
            final net.minecraft.world.level.block.Block bareLog =
                net.minecraft.core.registries.BuiltInRegistries.BLOCK.getValue(bareLogId);
            if (bareLog != null) {
                return bareLog;
            }
        }
        return null;
    }

    /**
     * set_plan — create (or replace) the NPC's current plan: a goal, an ordered list of steps, and
     * an optional prediction of what the steps should produce. Plans persist across autonomous
     * turns, so a long job can continue over multiple turns.
     */
    private final class SetPlanTool implements Tool {
        @Override
        public String name() {
            return "set_plan";
        }

        @Override
        public String description() {
            return "Create a plan to work through over one or more turns. Give a short goal, an ordered "
                + "list of concrete steps, and (optionally) a prediction of what the steps should produce "
                + "(e.g. 'each mine breaks dirt; stop when a block below is stone'). This REPLACES any "
                + "existing plan. Use advance_plan to step through it. "
                + "Order subtasks so PREREQUISITES come first — e.g. to build a house: gather wood FIRST, "
                + "then choose a flat spot, then craft a crafting table, then build the structure, then "
                + "place furniture. Don't start building before you have the materials.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            final JsonObject goal = new JsonObject();
            goal.addProperty("type", "string");
            goal.addProperty("description", "The goal in one or two sentences.");
            properties.add("goal", goal);
            final JsonObject steps = new JsonObject();
            steps.addProperty("type", "array");
            final JsonObject stepItems = new JsonObject();
            stepItems.addProperty("type", "string");
            steps.add("items", stepItems);
            steps.addProperty("description", "Ordered list of concrete steps to carry out the goal.");
            properties.add("steps", steps);
            final JsonObject prediction = new JsonObject();
            prediction.addProperty("type", "string");
            prediction.addProperty("description", "Optional: what you predict the steps will produce, so progress can be checked against reality.");
            properties.add("prediction", prediction);

            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            final JsonArray required = new JsonArray();
            required.add("goal");
            required.add("steps");
            schema.add("required", required);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final String goal = arguments.has("goal") ? arguments.get("goal").getAsString().trim() : "";
            if (goal.isEmpty()) {
                return "Error: 'goal' is required.";
            }
            final List<String> steps = new ArrayList<>();
            if (arguments.has("steps") && arguments.get("steps").isJsonArray()) {
                for (final JsonElement element : arguments.getAsJsonArray("steps")) {
                    final String step = element.getAsString().trim();
                    if (!step.isEmpty()) {
                        steps.add(step);
                    }
                }
            }
            if (steps.isEmpty()) {
                return "Error: 'steps' must be a non-empty array of steps.";
            }
            final String prediction = arguments.has("prediction") ? arguments.get("prediction").getAsString().trim() : "";

            final NpcPlan plan = new NpcPlan(goal, steps, prediction);
            NpcPlan.save(server, npc.getUUID(), plan);
            return "Plan set: \"" + goal + "\" (" + steps.size() + " steps). Prediction: "
                + (prediction.isEmpty() ? "(none)" : prediction) + ". Use advance_plan to work through it.";
        }
    }

    /** get_plan — show the NPC's current plan and progress. */
    private final class GetPlanTool implements Tool {
        @Override
        public String name() {
            return "get_plan";
        }

        @Override
        public String description() {
            return "Show your current plan: the goal, all steps, which step you are on, and your prediction.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", new JsonObject());
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final NpcPlan plan = NpcPlan.load(server, npc.getUUID());
            if (plan == null) {
                return "You have no active plan. Use set_plan to create one.";
            }
            final StringBuilder sb = new StringBuilder();
            sb.append("Plan (").append(plan.status).append("): ").append(plan.goal).append("\n");
            sb.append("Prediction: ").append(plan.prediction.isEmpty() ? "(none)" : plan.prediction).append("\n");
            sb.append("Progress: ").append(plan.progressLine()).append("\n");
            sb.append("Steps:\n");
            for (int i = 0; i < plan.steps.size(); i++) {
                final String marker = i < plan.currentStep ? "[done] " : (i == plan.currentStep ? "[now]  " : "[     ] ");
                sb.append("  ").append(marker).append(plan.steps.get(i)).append("\n");
            }
            return sb.toString();
        }
    }

    /**
     * advance_plan — mark the current step done and move to the next. The agent calls this after it
     * has carried out the current step (and checked it against its prediction). When the last step
     * is done the plan is marked completed.
     */
    private final class AdvancePlanTool implements Tool {
        @Override
        public String name() {
            return "advance_plan";
        }

        @Override
        public String description() {
            return "Mark your current plan step as done and move to the next one. Call this AFTER you "
                + "have carried out the current step and checked it against your prediction. Returns the "
                + "next step, or tells you the plan is complete. House/shelter construction steps are "
                + "blocked until the complete recorded shelter template is verified at your saved home.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", new JsonObject());
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final NpcPlan plan = NpcPlan.load(server, npc.getUUID());
            if (plan == null) {
                return "You have no active plan. Use set_plan to create one.";
            }
            if (!plan.status.equals(NpcPlan.STATUS_ACTIVE)) {
                return "Your plan is " + plan.status + ", not active. Use set_plan to start a new one.";
            }
            final String completedStep = plan.currentStepDescription();
            if (completedStep == null) {
                return "Your active plan has no remaining step to advance.";
            }
            if (requiresVerifiedShelter(plan, completedStep) && !homeShelterIsVerified()) {
                return "Cannot advance this house/shelter construction step: the complete recorded shelter template "
                    + "is not present at your saved home. Use build_shelter, then verify the result before advancing.";
            }
            // "Code the checks": mechanically verify the step's outcome before advancing, so a plan
            // can't march forward on false assumptions. The verifier inspects position/inventory/blocks
            // against a snapshot taken when the step began. Steps it can't verify default to "ok".
            final NpcManager.NpcState state = NpcManager.getState(npc.getUUID());
            final NpcReconciler.Snapshot stepStart = state != null ? state.planStepSnapshot : null;
            final NpcPlanVerifier.Verdict verdict = NpcPlanVerifier.verify(npc, completedStep, stepStart);
            if (!verdict.verified()) {
                return "Cannot advance step \"" + completedStep + "\": " + verdict.reason()
                    + " Either actually complete the step, or use cancel_plan + set_plan to replan.";
            }
            final String next = plan.advance();
            NpcPlan.save(server, npc.getUUID(), plan);
            if (next == null) {
                return "Completed the final step (\"" + completedStep + "\"). Plan \"" + plan.goal + "\" is complete.";
            }
            return "Completed step \"" + completedStep + "\". Next step: " + next + " (" + plan.progressLine() + ").";
        }

        private boolean requiresVerifiedShelter(final NpcPlan plan, final String step) {
            final String normalizedStep = step.toLowerCase(java.util.Locale.ROOT);
            final String normalizedGoal = plan.goal.toLowerCase(java.util.Locale.ROOT);
            final boolean houseGoal = normalizedGoal.contains("shelter") || normalizedGoal.contains("house")
                || normalizedGoal.contains("build a home") || normalizedGoal.contains("construct a home");
            final boolean houseStep = normalizedStep.contains("shelter") || normalizedStep.contains("house")
                || normalizedStep.contains("build a home") || normalizedStep.contains("construct a home");
            if (!houseGoal && !houseStep) {
                return false;
            }
            if (normalizedStep.startsWith("gather ") || normalizedStep.startsWith("mine ")
                    || normalizedStep.startsWith("collect ") || normalizedStep.startsWith("craft ")
                    || normalizedStep.startsWith("find ") || normalizedStep.startsWith("choose ")
                    || normalizedStep.startsWith("select ") || normalizedStep.startsWith("scout ")
                    || normalizedStep.startsWith("explore ") || normalizedStep.startsWith("clear ")
                    || normalizedStep.startsWith("prepare ")) {
                return false;
            }
            return normalizedStep.contains("build") || normalizedStep.contains("construct")
                || normalizedStep.contains("place") || normalizedStep.contains("lay ")
                || normalizedStep.contains("raise ") || normalizedStep.contains("wall")
                || normalizedStep.contains("roof") || normalizedStep.contains("seal")
                || normalizedStep.contains("finish") || normalizedStep.contains("complete")
                || normalizedStep.contains("repair");
        }

        private boolean homeShelterIsVerified() {
            final net.minecraft.core.BlockPos home = NpcData.getHome(npc);
            if (home == null) {
                return false;
            }
            final net.minecraft.core.BlockPos origin = home.offset(-2, 0, -2);
            final java.util.List<net.minecraft.core.BlockPos> targets =
                new BuildShelterTool().shelterPositions(origin);
            if (targets.size() != BuildShelterTool.REQUIRED_BLOCKS) {
                return false;
            }
            final NpcBlueprint blueprint = NpcBlueprint.load(server, npc.getUUID());
            String materialId = null;
            for (final net.minecraft.core.BlockPos target : targets) {
                final String expectedId = blueprint.getBlock(target);
                if (expectedId == null || !npc.level().hasChunkAt(target)) {
                    return false;
                }
                if (materialId == null) {
                    materialId = expectedId;
                } else if (!materialId.equals(expectedId)) {
                    return false;
                }
                final net.minecraft.world.level.block.Block expectedBlock =
                    NpcBlueprint.resolveBlock(expectedId);
                if (expectedBlock == null || !npc.level().getBlockState(target).is(expectedBlock)) {
                    return false;
                }
            }
            return true;
        }
    }

    /** cancel_plan — abandon the current plan (e.g. when reality stopped matching the prediction). */
    private final class CancelPlanTool implements Tool {
        @Override
        public String name() {
            return "cancel_plan";
        }

        @Override
        public String description() {
            return "Cancel your current plan (e.g. because reality stopped matching your prediction, or "
                + "the goal is no longer worth pursuing). Use set_plan to start a new one afterwards.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", new JsonObject());
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final NpcPlan plan = NpcPlan.load(server, npc.getUUID());
            if (plan == null) {
                return "You have no active plan to cancel.";
            }
            final String goal = plan.goal;
            NpcPlan.delete(server, npc.getUUID());
            return "Cancelled plan \"" + goal + "\". Use set_plan to start a new one.";
        }
    }

    /**
     * set_job — schedule an autonomous job for the NPC to execute.
     * 
     * Jobs are the "executor" layer in the dual-layer control system:
     * - The LLM (slow, thoughtful) sets jobs and checks results
     * - Jobs (fast, reactive) execute the actual work on the tick thread
     * 
     * This allows NPCs to have goals ("mine 10 iron ore") and execute them
     * without waiting for the LLM to micromanage each step.
     */
    private final class SetJobTool implements Tool {
        @Override
        public String name() {
            return "set_job";
        }

        @Override
        public String description() {
            return "Schedule an autonomous job for the NPC to execute. The job will run on the tick thread "
                + "without needing LLM micromanagement. Available job types: 'mine' (mine blocks of a type), "
                + "'gather' (gather resources), 'build' (build a structure). The job will execute until complete, "
                + "timed out, or cancelled.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            
            final JsonObject jobType = new JsonObject();
            jobType.addProperty("type", "string");
            jobType.addProperty("description", "The type of job: 'mine', 'gather', or 'build'.");
            final JsonArray jobTypes = new JsonArray();
            jobTypes.add("mine");
            jobTypes.add("gather");
            jobTypes.add("build");
            jobType.add("enum", jobTypes);
            properties.add("job_type", jobType);
            
            final JsonObject targetBlock = new JsonObject();
            targetBlock.addProperty("type", "string");
            targetBlock.addProperty("description", "For 'mine' jobs: the block type to mine (e.g. 'minecraft:iron_ore').");
            properties.add("target_block", targetBlock);
            
            final JsonObject count = new JsonObject();
            count.addProperty("type", "integer");
            count.addProperty("description", "For 'mine' jobs: how many blocks to mine (default 10).");
            count.addProperty("default", 10);
            properties.add("count", count);
            
            final JsonObject x = new JsonObject();
            x.addProperty("type", "integer");
            x.addProperty("description", "For 'mine' jobs: the X coordinate of the mining center (optional, defaults to current position).");
            properties.add("x", x);
            
            final JsonObject y = new JsonObject();
            y.addProperty("type", "integer");
            y.addProperty("description", "For 'mine' jobs: the Y coordinate of the mining center (optional, defaults to current position).");
            properties.add("y", y);
            
            final JsonObject z = new JsonObject();
            z.addProperty("type", "integer");
            z.addProperty("description", "For 'mine' jobs: the Z coordinate of the mining center (optional, defaults to current position).");
            properties.add("z", z);
            
            final JsonObject radius = new JsonObject();
            radius.addProperty("type", "integer");
            radius.addProperty("description", "For 'mine' jobs: the radius to search for blocks (default 16).");
            radius.addProperty("default", 16);
            properties.add("radius", radius);
            
            final JsonObject maxTicks = new JsonObject();
            maxTicks.addProperty("type", "integer");
            maxTicks.addProperty("description", "Maximum ticks the job can run before timing out (default 1200 = 1 minute).");
            maxTicks.addProperty("default", 1200);
            properties.add("max_ticks", maxTicks);
            
            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            final JsonArray required = new JsonArray();
            required.add("job_type");
            schema.add("required", required);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final String jobType = arguments.has("job_type") ? arguments.get("job_type").getAsString() : "";
            
            // Find the NpcMob (brain) for this NPC
            final NpcMob brain = findNpcMob();
            if (brain == null) {
                return "Error: Could not find the NPC's brain entity (NpcMob).";
            }
            
            final NpcJobManager jobManager = brain.getJobManager();
            if (jobManager == null) {
                return "Error: NPC's job manager is not initialized.";
            }
            
            switch (jobType) {
                case "mine": {
                    final String targetBlockId = arguments.has("target_block") 
                        ? arguments.get("target_block").getAsString() 
                        : "minecraft:stone";
                    final int count = arguments.has("count") 
                        ? arguments.get("count").getAsInt() 
                        : 10;
                    final int radius = arguments.has("radius") 
                        ? arguments.get("radius").getAsInt() 
                        : 16;
                    final int maxTicks = arguments.has("max_ticks") 
                        ? arguments.get("max_ticks").getAsInt() 
                        : 1200;
                    
                    final net.minecraft.core.BlockPos center;
                    if (arguments.has("x") && arguments.has("y") && arguments.has("z")) {
                        center = new net.minecraft.core.BlockPos(
                            arguments.get("x").getAsInt(),
                            arguments.get("y").getAsInt(),
                            arguments.get("z").getAsInt()
                        );
                    } else {
                        center = npc.blockPosition();
                    }
                    
                    final String jobId = "mine_" + System.currentTimeMillis();
                    final MiningJob job = new MiningJob(jobId, targetBlockId, count, center, radius, maxTicks);
                    jobManager.addJob(job);
                    
                    return "Scheduled mining job: mine " + count + "x " + targetBlockId + " near " 
                        + center.toShortString() + " (radius " + radius + ", max " + maxTicks + " ticks). "
                        + "Job ID: " + jobId;
                }
                
                case "gather": {
                    // Placeholder for gather job
                    return "Gather jobs are not yet implemented. Use 'mine' jobs for now.";
                }
                
                case "build": {
                    // Placeholder for build job
                    return "Build jobs are not yet implemented. Use 'mine' jobs for now.";
                }
                
                default:
                    return "Unknown job type: " + jobType + ". Valid types are: mine, gather, build.";
            }
        }
        
        private NpcMob findNpcMob() {
            return findNpcMobForNpc();
        }
    }

    /**
     * run_command — execute a Minecraft command as the NPC. This lets the LLM use any built-in
     * command (e.g. /time, /give, /tp, /summon) rather than hard-coding each as a tool.
     */
    private final class RunCommandTool implements Tool {
        @Override
        public String name() {
            return "run_command";
        }

        @Override
        public String description() {
            return "Inspect your own entity data with a read-only command such as "
                + "'data get entity @s Inventory'. Only the 'data get entity @s' command form is allowed.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject properties = new JsonObject();
            final JsonObject command = new JsonObject();
            command.addProperty("type", "string");
            command.addProperty("description", "The command to run, without the leading slash.");
            properties.add("command", command);

            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            final JsonArray required = new JsonArray();
            required.add("command");
            schema.add("required", required);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final String command = arguments.has("command") ? arguments.get("command").getAsString().trim() : "";
            if (command.isEmpty()) {
                return "Error: 'command' is required.";
            }

            if (!isAllowedInspectionCommand(command)) {
                return "Error: only read-only 'data get entity @s' inspections are allowed.";
            }

            try {
                // Build a command source for the NPC's level, positioned at the NPC, so the command
                // runs in the right context and '@s' refers to the NPC.
                final net.minecraft.server.level.ServerLevel level =
                    (net.minecraft.server.level.ServerLevel) npc.level();
                final net.minecraft.commands.CommandSourceStack baseSource = server.createCommandSourceStack(level);
                final net.minecraft.commands.CommandSourceStack source = baseSource
                    .withEntity(npc)
                    .withPosition(npc.position())
                    .withRotation(npc.getRotationVector());

                // Capture whatever the command sends back (e.g. '/data get entity @s Inventory' output)
                // by installing a CommandSource that collects system messages.
                final StringBuilder output = new StringBuilder();
                final net.minecraft.commands.CommandSourceStack capturingSource = source.withSource(new net.minecraft.commands.CommandSource() {
                    @Override
                    public void sendSystemMessage(final Component message) {
                        if (output.length() > 0) {
                            output.append("\n");
                        }
                        output.append(message.getString());
                    }

                    @Override
                    public boolean acceptsSuccess() {
                        return true;
                    }

                    @Override
                    public boolean acceptsFailure() {
                        return true;
                    }

                    @Override
                    public boolean shouldInformAdmins() {
                        return false;
                    }
                });

                // Execute the command (performPrefixedCommand handles parsing + the leading slash).
                server.getCommands().performPrefixedCommand(capturingSource, command);

                if (output.length() == 0) {
                    return "Command '/" + command + "' executed (no output).";
                }
                return "Command '/" + command + "' output:\n" + output;
            } catch (final Exception e) {
                return "Error running command: " + e.getMessage();
            }
        }
    }

    /**
     * Autonomous strip-mining: dig a staircase tunnel down from a designated spot, mining the walls
     * for ore as it descends. Stops when the NPC is hungry, tired, or its inventory is full — and if
     * the inventory is full, heads home to dump into a chest. Auto-detects valuable ore at each depth.
     */
    private final class MineVeinTool implements TimedTool {
        /** How many blocks to mine per call (safety cap so one call doesn't run forever). */
        private static final int MAX_BLOCKS_PER_CALL = 24;
        /** Inventory-full threshold: stop and dump when free slots drop to this or below. */
        private static final int FULL_INVENTORY_THRESHOLD = 3;
        /** Hunger threshold: stop mining when hunger drops to this or below. */
        private static final int HUNGRY_THRESHOLD = 6;

        @Override
        public String name() {
            return "mine_vein";
        }

        @Override
        public String description() {
            return "AUTONOMOUS strip-mining: dig a staircase tunnel down from where you stand, mining "
                + "the walls for ore (auto-detects valuable ore at each depth — coal, iron, gold, "
                + "diamond, etc.) as you descend. Stops automatically when you're hungry, tired, or "
                + "your inventory is full; if full, heads home to dump into a chest first. Provide "
                + "'target' (optional ore name like 'iron'/'diamond'/'coal', or omit to auto-detect "
                + "whatever's valuable) and optionally 'depth' (how many blocks down, default to "
                + "mining until stopped). One call mines up to ~24 blocks.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            final JsonObject properties = new JsonObject();
            final JsonObject target = new JsonObject();
            target.addProperty("type", "string");
            target.addProperty("description",
                "Optional: the ore to target (e.g. 'iron', 'diamond', 'coal', 'gold', 'copper'). "
                + "Omit to auto-detect the most valuable ore at each depth.");
            properties.add("target", target);
            final JsonObject depth = new JsonObject();
            depth.addProperty("type", "integer");
            depth.addProperty("description", "Optional: how many blocks down to mine (default: mine until stopped).");
            properties.add("depth", depth);
            schema.add("properties", properties);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            // Synchronous fallback: run the async version and block until it completes.
            try {
                return executeAsync(arguments).get();
            } catch (final java.util.concurrent.ExecutionException e) {
                final Throwable cause = e.getCause();
                if (cause instanceof RuntimeException re) {
                    throw re;
                }
                throw new RuntimeException(cause != null ? cause : e);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Interrupted while mining", e);
            }
        }

        @Override
        public CompletableFuture<String> executeAsync(final JsonObject arguments) {
            final String targetOre = arguments.has("target") ? arguments.get("target").getAsString().trim().toLowerCase() : "";
            final int maxDepth = arguments.has("depth") ? Math.max(1, arguments.get("depth").getAsInt()) : Integer.MAX_VALUE;
            final net.minecraft.server.level.ServerLevel level = (net.minecraft.server.level.ServerLevel) npc.level();
            final net.minecraft.core.BlockPos start = npc.blockPosition();

            int mined = 0;
            final java.util.List<String> gathered = new java.util.ArrayList<>();
            net.minecraft.core.BlockPos current = start;

            for (int step = 0; step < MAX_BLOCKS_PER_CALL; step++) {
                // Stop conditions: hungry, tired, inventory full, or reached target depth.
                final int hunger = NpcData.getHunger(npc);
                final int comfort = NpcData.getComfort(npc);
                final int freeSlots = countFreeInventorySlots();
                if (hunger <= HUNGRY_THRESHOLD) {
                    return finishMining(mined, gathered, "hungry (hunger " + hunger + "/20) — stop and eat");
                }
                if (comfort <= HUNGRY_THRESHOLD) {
                    return finishMining(mined, gathered, "tired (comfort " + comfort + "/20) — stop and rest");
                }
                if (freeSlots <= FULL_INVENTORY_THRESHOLD) {
                    return dumpAndReport(mined, gathered, level, "inventory nearly full");
                }
                if (step >= maxDepth) {
                    return finishMining(mined, gathered, "reached the target depth");
                }

                // Dig the staircase: break the block ahead-and-down, then step into it.
                final net.minecraft.core.BlockPos ahead = current.relative(npc.getDirection());
                final net.minecraft.core.BlockPos down = ahead.below();
                boolean brokeSomething = false;

                // Mine the wall blocks beside the tunnel for ore (auto-detect or targeted).
                brokeSomething |= mineWallForOre(level, current, targetOre, gathered);

                // Break the block ahead (and below) to extend the tunnel downward.
                for (final net.minecraft.core.BlockPos toBreak : new net.minecraft.core.BlockPos[]{ahead, down}) {
                    if (canBreakBlock(level, toBreak)) {
                        final net.minecraft.world.level.block.state.BlockState state = level.getBlockState(toBreak);
                        // Auto-detect: if not targeting a specific ore, mine any ore we find.
                        if (isValuableOre(state) && (targetOre.isEmpty() || matchesOre(state, targetOre))) {
                            gathered.add(state.getBlock().getName().getString());
                        }
                        level.destroyBlock(toBreak, true, npc, 0);
                        brokeSomething = true;
                    }
                }

                if (!brokeSomething) {
                    // Couldn't break anything (maybe bedrock or unbreakable) — stop.
                    return finishMining(mined, gathered, "hit an unbreakable block (bedrock?)");
                }
                mined++;
                // Step down into the tunnel (move the NPC down-forward).
                current = down;
                npc.teleportTo(down.getX() + 0.5, down.getY(), down.getZ() + 0.5);
            }
            return finishMining(mined, gathered, "mined the per-call limit");
        }

        /** Mine the wall blocks beside the current tunnel position for ore. */
        private boolean mineWallForOre(final net.minecraft.server.level.ServerLevel level,
                                       final net.minecraft.core.BlockPos center,
                                       final String targetOre, final java.util.List<String> gathered) {
            boolean mined = false;
            for (final net.minecraft.core.Direction dir : net.minecraft.core.Direction.values()) {
                final net.minecraft.core.BlockPos side = center.relative(dir);
                final net.minecraft.world.level.block.state.BlockState state = level.getBlockState(side);
                if (state.isAir() || !canBreakBlock(level, side)) {
                    continue;
                }
                if (isValuableOre(state) && (targetOre.isEmpty() || matchesOre(state, targetOre))) {
                    gathered.add(state.getBlock().getName().getString());
                    level.destroyBlock(side, true, npc, 0);
                    mined = true;
                }
            }
            return mined;
        }

        /** True if the block is a valuable ore (auto-detect target). The ORES tag covers most ores. */
        private boolean isValuableOre(final net.minecraft.world.level.block.state.BlockState state) {
            return state.is(net.minecraft.tags.BlockTags.ORES)
                || state.is(net.minecraft.tags.BlockTags.IRON_ORES)
                || state.is(net.minecraft.tags.BlockTags.GOLD_ORES)
                || state.is(net.minecraft.tags.BlockTags.COPPER_ORES);
        }

        /** True if the block matches the targeted ore name. */
        private boolean matchesOre(final net.minecraft.world.level.block.state.BlockState state, final String targetOre) {
            final String path = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
            return path.contains(targetOre);
        }

        /** True if the block can be broken (not bedrock/air). */
        private boolean canBreakBlock(final net.minecraft.server.level.ServerLevel level, final net.minecraft.core.BlockPos pos) {
            final net.minecraft.world.level.block.state.BlockState state = level.getBlockState(pos);
            return !state.isAir() && state.getDestroySpeed(level, pos) >= 0;
        }

        /** Count free inventory slots. */
        private int countFreeInventorySlots() {
            int free = 0;
            for (int i = 0; i < NpcData.INVENTORY_SIZE; i++) {
                if (NpcData.getItem(npc, i).isEmpty()) {
                    free++;
                }
            }
            return free;
        }

        /** Head home to dump the inventory into a chest, then report. */
        private CompletableFuture<String> dumpAndReport(final int mined, final java.util.List<String> gathered,
                                                       final net.minecraft.server.level.ServerLevel level,
                                                       final String reason) {
            final net.minecraft.core.BlockPos home = NpcData.getHome(npc);
            if (home != null) {
                // Walk home (synchronous) to dump.
                final NpcMob brain = NpcManager.findLinkedBrainPublic(level, npc.getUUID());
                if (brain != null) {
                    brain.getNavigation().moveTo(home.getX() + 0.5, home.getY(), home.getZ() + 0.5, 1.0);
                }
                return CompletableFuture.completedFuture(
                    "Stopped mining (" + reason + ") after mining " + mined + " block(s). Heading home to "
                    + "dump " + gathered.size() + " ore item(s) into a chest. Gathered: "
                    + String.join(", ", gathered) + ".");
            }
            return CompletableFuture.completedFuture(
                "Stopped mining (" + reason + ") after mining " + mined + " block(s). No home recorded to "
                + "dump into — set a home/chest first. Gathered: " + String.join(", ", gathered) + ".");
        }

        /** Finish mining and report what was gathered. */
        private CompletableFuture<String> finishMining(final int mined, final java.util.List<String> gathered,
                                                       final String reason) {
            if (npc.level().getServer() != null) {
                NpcFileStorage.save(npc.level().getServer(), npc);
            }
            NpcData.addSkillXp(npc, NpcData.SKILL_MINING, mined * 3);
            return CompletableFuture.completedFuture(
                "Mined " + mined + " block(s) (" + reason + "). Gathered: "
                + (gathered.isEmpty() ? "no ore yet" : String.join(", ", gathered)) + ".");
        }
    }

    /**
     * Lets the NPC request a new feature/tool for itself when it identifies a capability gap —
     * e.g. "I keep failing to do X; I wish I had a tool that does X." The request is written to a
     * `requests` folder (as a timestamped text file) inside the NPC's data directory, so a developer
     * can review what the AI thinks it's missing and decide what to build next. This is the AI
     * reflecting on its own limitations and asking for help, rather than just flailing.
     */
    private final class RequestFeatureTool implements Tool {
        @Override
        public String name() {
            return "request_feature";
        }

        @Override
        public String description() {
            return "Request a NEW feature or tool for yourself when you identify a capability gap — "
                + "something you keep struggling with or wish you could do. Provide 'feature' (what "
                + "you want, e.g. 'a tool that auto-collects dropped items') and 'reason' (why you "
                + "need it / what you keep failing at). The request is saved to a requests folder for "
                + "review. Use this instead of just failing repeatedly — describe the gap so it can be "
                + "addressed. This does NOT give you the tool immediately; it records your request.";
        }

        @Override
        public JsonObject parameters() {
            final JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            final JsonObject properties = new JsonObject();
            final JsonObject feature = new JsonObject();
            feature.addProperty("type", "string");
            feature.addProperty("description",
                "The feature/tool you're requesting (e.g. 'a tool that auto-collects dropped items').");
            properties.add("feature", feature);
            final JsonObject reason = new JsonObject();
            reason.addProperty("type", "string");
            reason.addProperty("description",
                "Why you need it — what you keep failing at or struggling with without it.");
            properties.add("reason", reason);
            schema.add("properties", properties);
            final JsonArray required = new JsonArray();
            required.add("feature");
            schema.add("required", required);
            return schema;
        }

        @Override
        public String execute(final JsonObject arguments) {
            final String feature = arguments.has("feature") ? arguments.get("feature").getAsString().trim() : "";
            if (feature.isEmpty()) {
                return "Error: provide a 'feature' describing the tool/ability you're requesting.";
            }
            final String reason = arguments.has("reason") ? arguments.get("reason").getAsString().trim() : "";
            final MinecraftServer activeServer = npc.level().getServer();
            if (activeServer == null) {
                return "Error: cannot save a feature request without an active server.";
            }

            // Write the request to <world>/AI-player/<uuid>/requests/<timestamp>.txt
            try {
                final java.nio.file.Path npcFolder = activeServer.getWorldPath(
                        new net.minecraft.world.level.storage.LevelResource("AI-player"))
                    .resolve(npc.getUUID().toString())
                    .resolve("requests");
                java.nio.file.Files.createDirectories(npcFolder);
                final String timestamp = java.time.LocalDateTime.now()
                    .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
                final String npcName = npc.getCustomName() != null ? npc.getCustomName().getString() : "NPC";
                final StringBuilder content = new StringBuilder();
                content.append("Feature Request\n");
                content.append("================\n");
                content.append("From: ").append(npcName).append(" (").append(npc.getUUID()).append(")\n");
                content.append("Time: ").append(java.time.LocalDateTime.now()).append("\n\n");
                content.append("Requested feature:\n").append(feature).append("\n\n");
                if (!reason.isEmpty()) {
                    content.append("Reason / what I keep failing at:\n").append(reason).append("\n");
                }
                final java.nio.file.Path file = npcFolder.resolve(timestamp + ".txt");
                java.nio.file.Files.writeString(file, content.toString(), java.nio.charset.StandardCharsets.UTF_8);

                LOGGER.info("NPC {} requested a feature: {} (saved to {})", npcName, feature, file.getFileName());
                return "Recorded your feature request: \"" + feature + "\". It's saved to the requests "
                    + "folder for review — a developer can look at what you're missing and consider "
                    + "building it. Keep working with what you have for now.";
            } catch (final java.io.IOException e) {
                LOGGER.error("Failed to save feature request for NPC {}", npc.getUUID(), e);
                return "Error: couldn't save the feature request (" + e.getMessage() + ").";
            }
        }
    }
}