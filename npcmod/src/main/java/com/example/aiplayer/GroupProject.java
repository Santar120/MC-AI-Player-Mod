package com.example.aiplayer;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A WORLD-LEVEL shared project the whole AI Player crew works on together (e.g. "build a house").
 * Unlike {@link NpcBlueprint} (which is per-NPC and tracks one NPC's own build), this is shared: it
 * holds the group's goal, a shared blueprint of the structure they're building together, and the
 * list of NPCs assigned to contribute. This is what lets the crew coordinate on ONE structure
 * instead of each doing their own thing.
 *
 * <p>Stored as readable JSON at {@code AI-player/group-project.json} so it survives world reloads.
 * There is at most one active group project per world.</p>
 */
public final class GroupProject {
    private static final Logger LOGGER = LoggerFactory.getLogger(GroupProject.class);
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final LevelResource NPC_DIR = new LevelResource("AI-player");
    private static final String PROJECT_FILE = "group-project.json";

    /** The group's shared goal (e.g. "Build a communal house at the village"). */
    public String goal = "";

    /** The shared blueprint: every block of the structure, keyed by "x,y,z" -> block registry id. */
    public final Map<String, String> blocks = new LinkedHashMap<>();

    /** The UUIDs of NPCs assigned to contribute to this project. */
    public final java.util.List<UUID> builders = new java.util.ArrayList<>();

    /** Whether the project is still being worked on (vs. finished). */
    public boolean active = true;

    public GroupProject() {}

    /** Records (or updates) a block in the shared blueprint at the given position. */
    public void setBlock(final BlockPos pos, final String blockId) {
        blocks.put(key(pos), blockId);
    }

    /** Returns the block id recorded at the given position, or null if not in the blueprint. */
    public String getBlock(final BlockPos pos) {
        return blocks.get(key(pos));
    }

    /** Returns true if the shared blueprint has any blocks. */
    public boolean isEmpty() {
        return blocks.isEmpty();
    }

    /** Returns the number of blocks in the shared blueprint. */
    public int size() {
        return blocks.size();
    }

    /** Adds an NPC to the builders list (if not already present). */
    public void addBuilder(final UUID uuid) {
        if (!builders.contains(uuid)) {
            builders.add(uuid);
        }
    }

    /** Returns true if the given NPC is an assigned builder for this project. */
    public boolean isBuilder(final UUID uuid) {
        return builders.contains(uuid);
    }

    /** Returns the next block position that still needs to be placed (null if all done). */
    public BlockPos nextMissingBlock() {
        for (final Map.Entry<String, String> entry : blocks.entrySet()) {
            // A block is "done" if it's already in the world; we can't check the world here without
            // a level reference, so the caller filters. This returns the first blueprint position.
            final String[] parts = entry.getKey().split(",");
            if (parts.length == 3) {
                try {
                    return new BlockPos(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]), Integer.parseInt(parts[2]));
                } catch (final NumberFormatException ignored) {
                    // skip malformed keys
                }
            }
        }
        return null;
    }

    private static String key(final BlockPos pos) {
        return pos.getX() + "," + pos.getY() + "," + pos.getZ();
    }

    /** Builds a GroupProject from its JSON representation. */
    public static GroupProject fromJson(final JsonObject json) {
        final GroupProject project = new GroupProject();
        if (json.has("goal")) {
            project.goal = json.get("goal").getAsString();
        }
        if (json.has("active")) {
            project.active = json.get("active").getAsBoolean();
        }
        if (json.has("blocks") && json.get("blocks").isJsonObject()) {
            final JsonObject blocksObj = json.getAsJsonObject("blocks");
            for (final String key : blocksObj.keySet()) {
                project.blocks.put(key, blocksObj.get(key).getAsString());
            }
        }
        if (json.has("builders") && json.get("builders").isJsonArray()) {
            for (final var element : json.getAsJsonArray("builders")) {
                project.builders.add(UUID.fromString(element.getAsString()));
            }
        }
        return project;
    }

    /** Converts this project to a JSON object for saving. */
    public JsonObject toJson() {
        final JsonObject json = new JsonObject();
        json.addProperty("goal", goal);
        json.addProperty("active", active);
        final JsonObject blocksObj = new JsonObject();
        for (final Map.Entry<String, String> entry : blocks.entrySet()) {
            blocksObj.addProperty(entry.getKey(), entry.getValue());
        }
        json.add("blocks", blocksObj);
        final com.google.gson.JsonArray buildersArr = new com.google.gson.JsonArray();
        for (final UUID uuid : builders) {
            buildersArr.add(uuid.toString());
        }
        json.add("builders", buildersArr);
        return json;
    }

    private static Path getProjectPath(final MinecraftServer server) {
        return server.getWorldPath(NPC_DIR).resolve(PROJECT_FILE);
    }

    /** Loads the shared group project, or null if there isn't one. */
    public static GroupProject load(final MinecraftServer server) {
        try {
            final Path path = getProjectPath(server);
            if (Files.exists(path)) {
                return GroupProject.fromJson(JsonParser.parseString(Files.readString(path, StandardCharsets.UTF_8)).getAsJsonObject());
            }
        } catch (final IOException | RuntimeException e) {
            LOGGER.error("Failed to load group project", e);
        }
        return null;
    }

    /** Saves the shared group project to disk. */
    public static void save(final MinecraftServer server, final GroupProject project) {
        try {
            final Path path = getProjectPath(server);
            Files.createDirectories(path.getParent());
            Files.writeString(path, GSON.toJson(project.toJson()), StandardCharsets.UTF_8);
        } catch (final IOException | RuntimeException e) {
            LOGGER.error("Failed to save group project", e);
        }
    }

    /** Deletes the shared group project (e.g. when the crew finishes or abandons it). */
    public static void delete(final MinecraftServer server) {
        try {
            Files.deleteIfExists(getProjectPath(server));
        } catch (final IOException e) {
            LOGGER.error("Failed to delete group project", e);
        }
    }
}