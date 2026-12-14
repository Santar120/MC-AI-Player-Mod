package com.example.aiplayer;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.decoration.Mannequin;
import net.minecraft.world.phys.Vec3;

/**
 * The NPC's tool registry: the capabilities the LLM can call during an autonomous turn. Ported from
 * the Daily app's ToolRegistry + AgentTool. Each tool has a name, description, JSON-schema
 * parameters, and an execute method that returns a compact result string.
 *
 * <p>Tools are added incrementally; this first set covers memory, chat, and perception.</p>
 */
public final class NpcToolRegistry {
    private final MinecraftServer server;
    private final Mannequin npc;
    private final List<Tool> tools = new ArrayList<>();

    /**
     * Command roots that AI Players are NOT allowed to run via run_command. These change the server
     * or other entities (time, weather, giving items, teleporting, summoning, killing, editing blocks)
     * and are exactly the abuse the NPC was doing. Inspect-only commands (data get/query, etc.) remain
     * allowed so the NPC can read its own state.
     */
    private static final java.util.Set<String> BLOCKED_COMMAND_ROOTS = java.util.Set.of(
        "time", "weather", "give", "tp", "teleport", "summon", "kill", "setblock", "fill", "setworldspawn",
        "gamemode", "difficulty", "effect", "enchant", "xp", "experience", "clear", "replaceitem", "item",
        "op", "deop", "ban", "kick", "whitelist", "reload", "stop", "save-off", "save-on", "forceload",
        "spreadplayers", "ride", "schedule", "function", "tag", "scoreboard", "team", "title", "tellraw",
        "w", "msg", "me", "help", "list", "debug", "place", "setidblock", "clone"
    );

    /** One callable capability. */
    public interface Tool {
        String name();

        String description();

        JsonObject parameters();

        String execute(final JsonObject arguments);
    }

    public NpcToolRegistry(final MinecraftServer server, final Mannequin npc) {
        this.server = server;
        this.npc = npc;
        registerBuiltinTools();
    }

    private void registerBuiltinTools() {
        tools.add(new RecallMemoryTool());
        tools.add(new SaveMemoryTool());
        tools.add(new SayTool());
        tools.add(new LookAroundTool());
        tools.add(new PerceiveTool());
        tools.add(new MineBlockTool());
        tools.add(new PlaceBlockTool());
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
        tools.add(new SetGoalTool());
        tools.add(new TradeTool());
        tools.add(new RepairTool());
        tools.add(new FindResourceTool());
        tools.add(new SetPlanTool());
        tools.add(new GetPlanTool());
        tools.add(new AdvancePlanTool());
        tools.add(new CancelPlanTool());
        tools.add(new RunCommandTool());
    }

    /** The tool specs in the OpenAI "tools" request format. */
    public JsonArray specs() {
        final JsonArray array = new JsonArray();
        for (final Tool tool : tools) {
            final JsonObject spec = new JsonObject();
            spec.addProperty("type", "function");
            final JsonObject function = new JsonObject();
            function.addProperty("name", tool.name());
            function.addProperty("description", tool.description());
            function.add("parameters", tool.parameters());
            spec.add("function", function);
            array.add(spec);
        }
        return array;
    }

    /** Executes a tool by name with JSON arguments, returning the result string. */
    public String execute(final String name, final String argumentsJson) {
        for (final Tool tool : tools) {
            if (tool.name().equals(name)) {
                try {
                    final JsonObject args = argumentsJson == null || argumentsJson.isEmpty()
                        ? new JsonObject()
                        : JsonParser.parseString(argumentsJson).getAsJsonObject();
                    return tool.execute(args);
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
                + "players. Use this to understand what you are looking at before acting.";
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

            // Position and facing.
            sb.append(String.format("You are at x=%d, y=%d, z=%d, facing %s.%n",
                feet.getX(), feet.getY(), feet.getZ(), facing.getName()));

            // Health and hunger (so the NPC knows its own survival state).
            sb.append(String.format("Health: %.1f/%.1f. Hunger: %d/20.%n",
                npc.getHealth(), npc.getMaxHealth(), hunger));
            if (hunger <= 6) {
                sb.append("You are HUNGRY — use the eat tool to eat food from your inventory.%n");
            }

            // Light level at the NPC's position.
            final int light = level.getRawBrightness(feet, 0);
            sb.append("Light level: ").append(light).append("/15.%n");

            // The block the NPC stands on.
            final net.minecraft.core.BlockPos below = feet.below();
            sb.append("You stand on: ").append(describeBlock(level.getBlockState(below))).append(".%n");

            // Scan a wide cone in front of the NPC (multiple columns + foot and eye heights) out to
            // 8 chunks, so it reliably spots trees/structures even when they're slightly off-center or
            // only visible at eye level. Reports the notable blocks it sees, nearest first.
            sb.append("In front of you: ");
            boolean foundAnything = false;
            int reported = 0;
            final int maxViewDistance = 128; // 8 chunks
            // Scan a few columns across (left/center/right) and two heights (feet, eyes) so a tree
            // trunk or wall isn't missed by a single-pixel ray.
            final net.minecraft.core.Direction left = facing.getClockWise();
            final net.minecraft.core.Direction right = facing.getCounterClockWise();
            for (int dist = 1; dist <= maxViewDistance && reported < 8; dist++) {
                // Three columns: center, left, right (offset by the side directions).
                for (final net.minecraft.core.BlockPos base : new net.minecraft.core.BlockPos[] {
                        feet.relative(facing, dist),
                        feet.relative(facing, dist).relative(left),
                        feet.relative(facing, dist).relative(right)}) {
                    // Two heights: at the NPC's feet and at eye level (above).
                    for (final net.minecraft.core.BlockPos pos : new net.minecraft.core.BlockPos[] {
                            base, base.above()}) {
                        final net.minecraft.world.level.block.state.BlockState state = level.getBlockState(pos);
                        if (!state.isAir()) {
                            if (reported < 8) {
                                sb.append(describeBlock(state)).append(" at distance ").append(dist).append("; ");
                                foundAnything = true;
                                reported++;
                            }
                        }
                    }
                }
            }
            if (!foundAnything) {
                sb.append("nothing solid in view ahead (open space up to 8 chunks); ");
            }
            sb.append("%n");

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
            sb.append("%n");

            // Inventory summary, so the NPC can see what it actually has (food, materials, etc.).
            sb.append("Your inventory: ").append(describeInventory()).append("%n");

            return sb.toString();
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
    private final class MineBlockTool implements Tool {
        @Override
        public String name() {
            return "mine_block";
        }

        @Override
        public String description() {
            return "Mine (break) the block directly in front of you and collect its drops into your "
                + "inventory. Use this to gather materials like wood, stone, or dirt. You can mine the "
                + "block you face, or one to your left/right/above/below.";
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

            net.minecraft.core.BlockPos target;
            if (arguments.has("x") && arguments.has("y") && arguments.has("z")) {
                target = new net.minecraft.core.BlockPos(
                    arguments.get("x").getAsInt(), arguments.get("y").getAsInt(), arguments.get("z").getAsInt());
            } else {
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

            final net.minecraft.world.level.block.state.BlockState state = level.getBlockState(target);
            if (state.isAir()) {
                return "There is no block to mine at that position (" + target.getX() + ", " + target.getY() + ", " + target.getZ() + ").";
            }

            final String blockName = state.getBlock().getName().getString();
            // Break the block and drop its resources; collect the drops into the NPC's inventory.
            final boolean broke = level.destroyBlock(target, true, npc, 0);
            if (!broke) {
                return "Failed to mine the " + blockName + ".";
            }

            // Mining costs exhaustion (vanilla: 0.005 per block), which drains hunger over time.
            NpcData.addExhaustion(npc, 0.005F);

            // Gather the dropped items into the NPC's inventory.
            final net.minecraft.world.phys.AABB area = npc.getBoundingBox().inflate(2.0, 2.0, 2.0);
            int collected = 0;
            for (final net.minecraft.world.entity.item.ItemEntity itemEntity :
                    level.getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class, area, e -> !e.isRemoved())) {
                final net.minecraft.world.item.ItemStack stack = itemEntity.getItem();
                if (stack.isEmpty()) {
                    continue;
                }
                final int leftover = NpcData.addItem(npc, stack);
                if (leftover <= 0) {
                    itemEntity.discard();
                    collected++;
                } else if (leftover < stack.getCount()) {
                    itemEntity.setItem(stack.copyWithCount(leftover));
                    collected++;
                }
            }

            if (npc.level().getServer() != null) {
                NpcFileStorage.save(npc.level().getServer(), npc);
            }
            // Practice makes perfect: mining improves the NPC's mining skill.
            NpcData.addSkillXp(npc, NpcData.SKILL_MINING, 5);
            return "Mined the " + blockName + " and collected " + collected + " item stack(s).";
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
                + "(give x, y, z) — use absolute coordinates to build structured things like a house "
                + "methodically, laying out a floor plan without having to stand at every spot.";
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

            final net.minecraft.world.item.ItemStack stack = NpcData.getItem(npc, foundSlot);
            stack.shrink(1);
            NpcData.setItem(npc, foundSlot, stack);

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

            final boolean placed = level.setBlock(target, block.defaultBlockState(), 3, 512);
            if (!placed) {
                return "Failed to place the block at (" + target.getX() + ", " + target.getY() + ", " + target.getZ() + ").";
            }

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
    private final class MoveTool implements Tool {
        @Override
        public String name() {
            return "move";
        }

        @Override
        public String description() {
            return "Move yourself: walk forward, backward, left, or right, and/or turn to face a "
                + "direction. Use this to reposition — e.g. step back from a ledge, walk toward a "
                + "tree to gather wood, or reach a build site. You can combine a walk direction with "
                + "a turn in one call.";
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
            final String walk = arguments.has("walk") ? arguments.get("walk").getAsString().toLowerCase() : "";
            final String turn = arguments.has("turn") ? arguments.get("turn").getAsString().toLowerCase() : "";
            final int steps = arguments.has("steps") ? Math.max(1, Math.min(8, arguments.get("steps").getAsInt())) : 1;
            final boolean hasDestination = arguments.has("to_x") && arguments.has("to_y") && arguments.has("to_z");

            if (walk.isEmpty() && turn.isEmpty() && !hasDestination) {
                return "Error: provide at least one of 'walk' (forward/backward/left/right), 'turn' "
                    + "(north/south/east/west), or a destination (to_x, to_y, to_z).";
            }

            // Turn to face a compass direction first (if requested).
            if (!turn.isEmpty()) {
                final float yaw = switch (turn) {
                    case "north" -> 180.0F;
                    case "south" -> 0.0F;
                    case "east" -> 90.0F;
                    case "west" -> 270.0F;
                    default -> npc.getYRot();
                };
                npc.setYRot(yaw);
                npc.setYBodyRot(yaw);
                npc.setYHeadRot(yaw);
            }

            final NpcManager.NpcState state = NpcManager.getState(npc.getUUID());

            // Point-to-point travel: walk to an absolute destination (anywhere within ~8 chunks). The
            // NPC walks there smoothly across turns; the tick budget scales with the distance.
            if (hasDestination && state != null) {
                final net.minecraft.core.BlockPos dest = new net.minecraft.core.BlockPos(
                    arguments.get("to_x").getAsInt(), arguments.get("to_y").getAsInt(), arguments.get("to_z").getAsInt());
                final double distance = npc.position().distanceTo(net.minecraft.world.phys.Vec3.atCenterOf(dest));
                if (distance > 128) {
                    return "That destination (" + dest.getX() + ", " + dest.getY() + ", " + dest.getZ()
                        + ") is too far away (over 8 chunks). Pick something closer.";
                }
                state.walkTarget = net.minecraft.world.phys.Vec3.atCenterOf(dest);
                // Budget: ~4 ticks per block of distance, plus slack for terrain.
                state.walkStepsRemaining = (int) (distance * 4) + 40;
                state.walkTickCounter = 0;
                // Face the destination.
                final float yaw = (float) (Math.toDegrees(Math.atan2(-(dest.getX() - npc.getX()), -(dest.getZ() - npc.getZ()))));
                npc.setYRot(yaw);
                npc.setYBodyRot(yaw);
                npc.setYHeadRot(yaw);
                return "Walking to (" + dest.getX() + ", " + dest.getY() + ", " + dest.getZ() + ") — about "
                    + String.format("%.0f", distance) + " blocks away. I'll keep walking there across turns.";
            }

            // Walk in the requested direction relative to where the NPC now faces. The target is
            // `steps` blocks away in that direction, so "walk forward 3" actually walks 3 blocks
            // (not 1 block with 3 countdown ticks).
            if (!walk.isEmpty()) {
                final net.minecraft.core.Direction facing = npc.getDirection();
                final net.minecraft.core.Direction walkDir = switch (walk) {
                    case "backward" -> facing.getOpposite();
                    case "left" -> facing.getClockWise();
                    case "right" -> facing.getCounterClockWise();
                    default -> facing; // forward
                };
                // Target = the NPC's position offset `steps` blocks in the walk direction.
                final net.minecraft.core.BlockPos target = npc.blockPosition().relative(walkDir, steps);

                // Set a smooth-walk target that the NPC's tick handler progresses over time, so the
                // NPC visibly strides to the target instead of snapping. walkStepsRemaining is a
                // tick-budget safety cap: enough ticks to cover `steps` blocks at the walking pace
                // (0.25 blocks/tick), plus some slack in case the NPC bumps into terrain.
                if (state != null) {
                    state.walkTarget = net.minecraft.world.phys.Vec3.atCenterOf(target);
                    state.walkStepsRemaining = (steps * 4) + 20; // ticks of budget (4 ticks/block + slack)
                    state.walkTickCounter = 0;
                }
            }

            // Report where the NPC ended up and whether it has solid ground beneath it.
            final net.minecraft.core.BlockPos feet = npc.blockPosition();
            final net.minecraft.world.level.block.state.BlockState below = npc.level().getBlockState(feet.below());
            final boolean hasGround = !below.isAir() && below.isSolid();
            final StringBuilder sb = new StringBuilder();
            sb.append("Moved. Now at x=").append(feet.getX()).append(", y=").append(feet.getY())
                .append(", z=").append(feet.getZ()).append(", facing ").append(npc.getDirection().getName()).append(".");
            sb.append(hasGround
                ? " There is solid ground beneath you (" + below.getBlock().getName().getString() + ")."
                : " WARNING: there is no solid ground beneath you — you may be on a ledge or falling.");
            return sb.toString();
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

            return "I couldn't craft '" + wanted + "' with my 2x2 inventory grid — either there's no 2x2 "
                + "recipe for it, or I don't have the ingredients. If it's a bigger 3x3 recipe (like a "
                + "tool), stand near a crafting table and use craft_table instead.";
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

            // Single-item grids: fill the whole grid with one item type.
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

            // Single-item grids: fill the whole grid with one item type.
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
                + "reports what it finds. Use this before descending into a cave or mining down.";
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

            // Scan ahead (in the facing direction) and downward for hazards and dark spots.
            for (int dist = 1; dist <= SCAN_DEPTH; dist++) {
                final net.minecraft.core.BlockPos ahead = feet.relative(facing, dist);
                // Check for lava in front.
                if (isLava(level, ahead)) {
                    foundLava = true;
                }
                // Check for a big drop below (air for several blocks).
                if (dist == 1 && hasBigDropBelow(level, ahead)) {
                    foundBigDrop = true;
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
                report.append(" The path ahead looks safe to explore.");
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
            // Consume one torch and place it.
            final net.minecraft.world.item.ItemStack stack = NpcData.getItem(npc, torchSlot);
            stack.shrink(1);
            NpcData.setItem(npc, torchSlot, stack.isEmpty() ? net.minecraft.world.item.ItemStack.EMPTY : stack);
            level.setBlock(pos, net.minecraft.world.level.block.Blocks.TORCH.defaultBlockState(), 3);
            if (npc.level().getServer() != null) {
                NpcFileStorage.save(npc.level().getServer(), npc);
            }
            return true;
        }
    }

    /**
     * fish — let the NPC fish in nearby water to gather food (fish). The NPC needs a fishing rod (or
     * any rod) and water nearby; it casts a line and, after a short wait, reels in a fish. This gives
     * the NPC a renewable food source beyond farming/gathering.
     */
    private final class FishingTool implements Tool {
        /** How far (in blocks) the NPC must be from water to fish. */
        private static final double WATER_REACH = 6.0;

        @Override
        public String name() {
            return "fish";
        }

        @Override
        public String description() {
            return "Fish in nearby water to gather food (fish). You need to be near water. The NPC casts "
                + "a line and reels in a fish after a moment. A renewable food source beyond farming.";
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
            // Require water nearby.
            if (!isWaterNearby()) {
                return "There's no water nearby to fish in. Find some water and try again.";
            }

            // Find a fishing rod in the NPC's inventory (or allow bare-handed "fishing" as a fallback
            // so the tool is usable even without a rod, for simplicity).
            // Cast the line: spawn a FishingHook owned by the NPC, aimed at the water.
            final net.minecraft.server.level.ServerLevel level = (net.minecraft.server.level.ServerLevel) npc.level();
            final net.minecraft.world.entity.projectile.FishingHook hook =
                new net.minecraft.world.entity.projectile.FishingHook(net.minecraft.world.entity.EntityTypes.FISHING_BOBBER, level);
            hook.setOwner(npc);

            // Aim the hook toward the nearest water (or straight ahead if no water found).
            final net.minecraft.core.BlockPos water = findNearbyWater();
            if (water != null) {
                final net.minecraft.world.phys.Vec3 target = net.minecraft.world.phys.Vec3.atCenterOf(water).add(0, 0.5, 0);
                final double dx = target.x - hook.getX();
                final double dy = target.y - hook.getY();
                final double dz = target.z - hook.getZ();
                hook.shoot(dx, dy, dz, 1.5F, 0.0F);
            } else {
                hook.shootFromRotation(npc, npc.getXRot(), npc.getYRot(), 0.0F, 1.5F, 0.0F);
            }
            level.addFreshEntity(hook);

            // Reel in a fish after a short delay (simplified: we just grant a fish directly, since
            // simulating the full bobber-and-bite loop is complex). This keeps the tool simple and
            // reliable: being near water and fishing yields a fish.
            final net.minecraft.world.item.ItemStack fish = new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.COD);
            NpcData.addItem(npc, fish);
            if (npc.level().getServer() != null) {
                NpcFileStorage.save(npc.level().getServer(), npc);
            }
            // Practice makes perfect: fishing improves the NPC's fishing skill.
            NpcData.addSkillXp(npc, NpcData.SKILL_FISHING, 10);
            return "You cast your line into the water and reeled in a fish! (Added 1 cod to your inventory.)";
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
            NpcData.setGoal(npc, goal);
            if (npc.level().getServer() != null) {
                NpcFileStorage.save(npc.level().getServer(), npc);
            }
            return "Your long-term goal is now: \"" + goal + "\". Let your plans work toward it.";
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
            return "Repair your home (or any structure you built) using your blueprint. Compares the "
                + "blueprint to the world, finds blocks that are missing or wrong (like a hole a creeper "
                + "blew in a wall), and places the correct block back. Uses material from your inventory "
                + "if you have it, or tells you what you need to gather.";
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
            int repaired = 0;
            int missingMaterial = 0;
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
                // The block is missing or wrong: try to repair it.
                if (hasMaterial(expectedBlock)) {
                    consumeMaterial(expectedBlock);
                    level.setBlock(pos, expectedBlock.defaultBlockState(), 3);
                    repaired++;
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
            if (repaired == 0 && missingMaterial == 0) {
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
            if (resource.equals("wood") || resource.equals("logs") || resource.equals("log") || resource.equals("tree")) {
                matcher = block -> block.defaultBlockState().is(net.minecraft.tags.BlockTags.LOGS);
                displayName = "wood (logs)";
            } else {
                final net.minecraft.resources.Identifier blockId = net.minecraft.resources.Identifier.tryParse("minecraft:" + resource);
                final net.minecraft.world.level.block.Block targetBlock = blockId != null
                    ? net.minecraft.core.registries.BuiltInRegistries.BLOCK.getValue(blockId) : null;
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
                        if (!state.isAir() && matcher.test(state.getBlock()) && hasLineOfSight(level, origin, pos)) {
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
            int reported = 0;
            for (final net.minecraft.core.BlockPos pos : matches) {
                if (reported >= MAX_RESULTS) {
                    break;
                }
                final double dist = Math.sqrt(pos.distSqr(origin));
                sb.append("\n - (" + pos.getX() + ", " + pos.getY() + ", " + pos.getZ() + ") ~" + String.format("%.0f", dist) + " blocks away");
                reported++;
            }
            sb.append("\nWalk to the nearest one (use move with to_x/to_y/to_z) and gather it.");
            return sb.toString();
        }

        /**
         * Returns true if there's a clear line of sight from the NPC's eyes to the target block — i.e.
         * no solid, opaque block blocks the view. This prevents the NPC from "cheating" by knowing
         * about resources hidden behind stone/cobblestone/walls. Uses a simple raycast stepping from
         * the NPC toward the target; if any solid block is hit before reaching it, there's no LOS.
         */
        private boolean hasLineOfSight(final net.minecraft.world.level.Level level, final net.minecraft.core.BlockPos from,
                                       final net.minecraft.core.BlockPos to) {
            final net.minecraft.world.phys.Vec3 fromVec = net.minecraft.world.phys.Vec3.atCenterOf(from.above()); // eye level
            final net.minecraft.world.phys.Vec3 toVec = net.minecraft.world.phys.Vec3.atCenterOf(to);
            final double dx = toVec.x - fromVec.x;
            final double dy = toVec.y - fromVec.y;
            final double dz = toVec.z - fromVec.z;
            final double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (distance < 0.001) {
                return true;
            }
            // Step along the ray in small increments; if we hit a solid opaque block before the target,
            // there's no line of sight.
            final double stepSize = 0.5;
            final int steps = (int) Math.ceil(distance / stepSize);
            for (int i = 1; i < steps; i++) {
                final double t = (double) i / steps;
                final net.minecraft.core.BlockPos check = new net.minecraft.core.BlockPos(
                    (int) Math.floor(fromVec.x + dx * t),
                    (int) Math.floor(fromVec.y + dy * t),
                    (int) Math.floor(fromVec.z + dz * t)
                );
                // Skip the target block itself and its immediate vicinity.
                if (check.equals(to)) {
                    continue;
                }
                final net.minecraft.world.level.block.state.BlockState state = level.getBlockState(check);
                if (!state.isAir() && state.isSolid()) {
                    // A solid block blocks the view (transparent blocks like glass/leaves/water are not
                    // solid, so they don't block sight — good enough for fairness).
                    return false;
                }
            }
            return true;
        }
    }

    /**
     * gather — mine a whole resource (e.g. an entire tree, or a vein of a block) in ONE action,
     * instead of breaking it block-by-block. The NPC scans a radius around itself for the target
     * block type, breaks them all (collecting the drops), and reports what it gathered. This is how
     * the NPC efficiently gathers wood/stone/dirt for building.
     */
    private final class GatherTool implements Tool {
        /** How far (in blocks) from the NPC to scan for the target resource. */
        private static final int SCAN_RADIUS = 8;
        /** Safety cap on how many blocks one gather call will break. */
        private static final int MAX_BLOCKS = 64;

        @Override
        public String name() {
            return "gather";
        }

        @Override
        public String description() {
            return "Gather a whole resource in one action — e.g. chop down an entire tree, or mine a "
                + "vein of stone — instead of breaking it block by block. Scans a radius around you for "
                + "the target block and breaks them all, collecting the drops. Use 'wood' or 'logs' to "
                + "chop trees, 'stone'/'cobblestone' for stone, 'dirt' for dirt, or any block name.";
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
        public String execute(final JsonObject arguments) {
            final String resource = arguments.has("resource") ? arguments.get("resource").getAsString().trim().toLowerCase() : "";
            if (resource.isEmpty()) {
                return "Error: 'resource' is required (e.g. 'wood', 'stone', 'dirt').";
            }

            final net.minecraft.world.level.Level level = npc.level();
            final net.minecraft.core.BlockPos origin = npc.blockPosition();

            // Resolve the target block(s) to gather. "wood"/"logs" maps to the LOGS tag (all tree trunks);
            // otherwise try to resolve the given name to a block.
            final java.util.function.Predicate<net.minecraft.world.level.block.Block> matcher;
            final String displayName;
            if (resource.equals("wood") || resource.equals("logs") || resource.equals("log")) {
                matcher = block -> block.defaultBlockState().is(net.minecraft.tags.BlockTags.LOGS);
                displayName = "wood (logs)";
            } else {
                final net.minecraft.resources.Identifier blockId = resolveBlockId(resource);
                if (blockId == null) {
                    return "Error: I don't recognize the resource '" + resource + "'. Try 'wood', 'stone', 'dirt', or an exact block name.";
                }
                final net.minecraft.world.level.block.Block targetBlock = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getValue(blockId);
                if (targetBlock == null) {
                    return "Error: couldn't find a block named '" + resource + "'.";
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
                for (int dx = -radius; dx <= radius; dx++) {
                    for (int dy = -radius; dy <= radius; dy++) {
                        for (int dz = -radius; dz <= radius; dz++) {
                            final net.minecraft.core.BlockPos pos = origin.offset(dx, dy, dz);
                            final net.minecraft.world.level.block.state.BlockState st = level.getBlockState(pos);
                            if (!st.isAir() && matcher.test(st.getBlock())) {
                                found.add(pos);
                            }
                        }
                    }
                }
                if (found.isEmpty()) {
                    return "I couldn't find any " + displayName + " within " + SCAN_RADIUS + " blocks of me. Try moving closer to one.";
                }
                // Sort nearest-first and cap the queue at MAX_BLOCKS.
                found.sort((a, b) -> Double.compare(a.distSqr(origin), b.distSqr(origin)));
                for (int i = 0; i < Math.min(MAX_BLOCKS, found.size()); i++) {
                    state.gatherQueue.add(found.get(i));
                }
            }

            // Mine the next block in the queue (one per call), with the break animation/particles/sound.
            if (state == null || state.gatherQueue.isEmpty()) {
                return "I have nothing queued to gather. Call gather again with a resource to queue up blocks.";
            }
            net.minecraft.core.BlockPos next = state.gatherQueue.poll();
            // Skip any queued blocks that are no longer there (e.g. already gone).
            while (next != null && level.getBlockState(next).isAir()) {
                next = state.gatherQueue.poll();
            }
            if (next == null) {
                return "I've finished gathering the queued " + displayName + " blocks.";
            }

            final String brokenName = level.getBlockState(next).getBlock().getName().getString();
            if (!level.destroyBlock(next, true, npc, 0)) {
                return "Failed to mine the " + brokenName + ".";
            }
            NpcData.addExhaustion(npc, 0.005F);

            // Gather the dropped items into the NPC's inventory.
            final net.minecraft.world.phys.AABB area = npc.getBoundingBox().inflate(radius + 2.0, radius + 2.0, radius + 2.0);
            int collected = 0;
            for (final net.minecraft.world.entity.item.ItemEntity itemEntity :
                    level.getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class, area, e -> !e.isRemoved())) {
                final net.minecraft.world.item.ItemStack stack = itemEntity.getItem();
                if (stack.isEmpty()) {
                    continue;
                }
                final int leftover = NpcData.addItem(npc, stack);
                if (leftover <= 0) {
                    itemEntity.discard();
                    collected++;
                } else if (leftover < stack.getCount()) {
                    itemEntity.setItem(stack.copyWithCount(leftover));
                    collected++;
                }
            }

            if (npc.level().getServer() != null) {
                NpcFileStorage.save(npc.level().getServer(), npc);
            }
            // Practice makes perfect: mining improves the NPC's mining skill.
            NpcData.addSkillXp(npc, NpcData.SKILL_MINING, 5);

            final int remaining = state.gatherQueue.size();
            return "Mined the " + brokenName + " and collected " + collected + " item stack(s)."
                + (remaining > 0 ? " (" + remaining + " more " + displayName + " block(s) queued — call gather again to keep mining.)"
                                 : " (queue complete.)");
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
                + "existing plan. Use advance_plan to step through it.";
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
                + "next step, or tells you the plan is complete.";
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
            final String next = plan.advance();
            NpcPlan.save(server, npc.getUUID(), plan);
            if (next == null) {
                return "Completed the final step (\"" + completedStep + "\"). Plan \"" + plan.goal + "\" is complete.";
            }
            return "Completed step \"" + completedStep + "\". Next step: " + next + " (" + plan.progressLine() + ").";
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
            return "Run a harmless, local Minecraft command (without the leading slash) and get its "
                + "output back. Good for inspecting your own state, e.g. 'data get entity @s Inventory'. "
                + "Server-changing commands (time, weather, give, tp, summon, kill, setblock, fill, etc.) "
                + "are blocked — use the dedicated tools (mine_block, place_block, eat, say) instead.";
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

            // Block server-changing / admin commands. The NPC should only inspect its own local state.
            final String root = command.split("\\s+", 2)[0].toLowerCase();
            if (BLOCKED_COMMAND_ROOTS.contains(root)) {
                return "Error: the command '/" + root + "' is blocked for AI Players (server-changing commands "
                    + "are not allowed). Use the dedicated tools (mine_block, place_block, eat, say) instead.";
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
}