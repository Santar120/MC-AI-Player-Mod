package com.example.aiplayer;

import com.google.gson.JsonArray;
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
            final Component chatMessage = Component.literal("[" + npcName + "] " + message);

            // Broadcast to players within a reasonable range.
            int sent = 0;
            for (final ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (player.distanceTo(npc) < 32) {
                    player.sendSystemMessage(chatMessage);
                    sent++;
                }
            }
            return "Said: \"" + message + "\" (heard by " + sent + " player(s))";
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
                if (player.distanceTo(npc) < 16) {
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

            // Position and facing.
            sb.append(String.format("You are at x=%d, y=%d, z=%d, facing %s.%n",
                feet.getX(), feet.getY(), feet.getZ(), facing.getName()));

            // Light level at the NPC's position.
            final int light = level.getRawBrightness(feet, 0);
            sb.append("Light level: ").append(light).append("/15.%n");

            // The block the NPC stands on.
            final net.minecraft.core.BlockPos below = feet.below();
            sb.append("You stand on: ").append(describeBlock(level.getBlockState(below))).append(".%n");

            // The blocks directly in front of the NPC (at foot and eye level), a few steps ahead.
            sb.append("In front of you: ");
            boolean foundAnything = false;
            for (int dist = 1; dist <= 4; dist++) {
                final net.minecraft.core.BlockPos front = feet.relative(facing, dist);
                final net.minecraft.world.level.block.state.BlockState state = level.getBlockState(front);
                if (!state.isAir()) {
                    sb.append(describeBlock(state)).append(" at distance ").append(dist).append("; ");
                    foundAnything = true;
                }
            }
            if (!foundAnything) {
                sb.append("nothing solid nearby; ");
            }
            sb.append("%n");

            // Nearby entities (excluding the NPC itself).
            sb.append("Nearby entities: ");
            int entityCount = 0;
            final net.minecraft.world.phys.AABB area = npc.getBoundingBox().inflate(8.0, 4.0, 8.0);
            for (final net.minecraft.world.entity.Entity entity : level.getEntities(npc, area, e -> !e.isRemoved() && e.isAlive())) {
                if (entityCount >= 8) {
                    sb.append("...");
                    break;
                }
                sb.append(entity.getName().getString()).append(" ");
                entityCount++;
            }
            if (entityCount == 0) {
                sb.append("(none)");
            }
            sb.append("\n");

            return sb.toString();
        }

        private String describeBlock(final net.minecraft.world.level.block.state.BlockState state) {
            return state.getBlock().getName().getString();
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
            return "Run a Minecraft command (without the leading slash). Use this for any built-in "
                + "command such as time, weather, give, tp, summon, say, etc. Example: 'time set day'.";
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

            try {
                // Build a command source for the NPC's level so the command runs in the right context.
                final net.minecraft.server.level.ServerLevel level =
                    (net.minecraft.server.level.ServerLevel) npc.level();
                final net.minecraft.commands.CommandSourceStack source = server.createCommandSourceStack(level);

                // Execute the command (performPrefixedCommand handles parsing + the leading slash).
                server.getCommands().performPrefixedCommand(source, command);
                return "Command executed: /" + command;
            } catch (final Exception e) {
                return "Error running command: " + e.getMessage();
            }
        }
    }
}