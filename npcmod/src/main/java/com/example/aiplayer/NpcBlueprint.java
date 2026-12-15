package com.example.aiplayer;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A per-NPC "blueprint" of a structure it built (e.g. its home): a record of every block it placed,
 * keyed by position, storing the block's registry id. This lets the NPC remember what its home is
 * supposed to look like, so it can later detect damage (a creeper blowing a hole in a wall) and
 * repair it — comparing the blueprint to the world, finding missing/wrong blocks, gathering the
 * matching material, and placing it back. The blueprint is modular (a list of small pieces), so it
 * can patch individual holes or rebuild sections.
 *
 * <p>Stored as readable JSON in the NPC's folder ({@code AI-player/<uuid>/blueprint.json}), so it
 * survives world reloads.</p>
 */
public final class NpcBlueprint {
    private static final Logger LOGGER = LoggerFactory.getLogger(NpcBlueprint.class);
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final LevelResource NPC_DIR = new LevelResource("AI-player");
    private static final String BLUEPRINT_FILE = "blueprint.json";

    /** The blocks in the blueprint, keyed by "x,y,z" -> block registry id (e.g. "minecraft:oak_planks"). */
    private final Map<String, String> blocks = new LinkedHashMap<>();

    public NpcBlueprint() {}

    /** Records (or updates) a block in the blueprint at the given position. */
    public void setBlock(final BlockPos pos, final String blockId) {
        blocks.put(key(pos), blockId);
    }

    /** Removes a block from the blueprint at the given position. */
    public void removeBlock(final BlockPos pos) {
        blocks.remove(key(pos));
    }

    /** Returns the block id recorded at the given position, or null if not in the blueprint. */
    public String getBlock(final BlockPos pos) {
        return blocks.get(key(pos));
    }

    /** Returns true if the blueprint has any blocks. */
    public boolean isEmpty() {
        return blocks.isEmpty();
    }

    /** Returns the number of blocks recorded in the blueprint. */
    public int size() {
        return blocks.size();
    }

    /** Returns all recorded blocks as a list of (position, blockId) entries. */
    public List<Map.Entry<BlockPos, String>> entries() {
        final List<Map.Entry<BlockPos, String>> result = new ArrayList<>();
        for (final Map.Entry<String, String> entry : blocks.entrySet()) {
            result.add(Map.entry(parsePos(entry.getKey()), entry.getValue()));
        }
        return result;
    }

    /** A stable "x,y,z" key for a block position. */
    private static String key(final BlockPos pos) {
        return pos.getX() + "," + pos.getY() + "," + pos.getZ();
    }

    /** Parses an "x,y,z" key back into a BlockPos. */
    private static BlockPos parsePos(final String key) {
        final String[] parts = key.split(",");
        return new BlockPos(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]), Integer.parseInt(parts[2]));
    }

    // ---- Serialization ----

    public JsonObject toJson() {
        final JsonObject json = new JsonObject();
        final JsonObject blocksJson = new JsonObject();
        for (final Map.Entry<String, String> entry : blocks.entrySet()) {
            blocksJson.addProperty(entry.getKey(), entry.getValue());
        }
        json.add("blocks", blocksJson);
        return json;
    }

    public static NpcBlueprint fromJson(final JsonObject json) {
        final NpcBlueprint blueprint = new NpcBlueprint();
        if (json.has("blocks") && json.get("blocks").isJsonObject()) {
            final JsonObject blocksJson = json.getAsJsonObject("blocks");
            for (final String key : blocksJson.keySet()) {
                blueprint.blocks.put(key, blocksJson.get(key).getAsString());
            }
        }
        return blueprint;
    }

    // ---- Store (blueprint.json) ----

    private static Path getBlueprintPath(final MinecraftServer server, final UUID npcUuid) {
        return server.getWorldPath(NPC_DIR).resolve(npcUuid.toString()).resolve(BLUEPRINT_FILE);
    }

    /** Loads the NPC's blueprint from disk, or an empty blueprint if there is none. */
    public static NpcBlueprint load(final MinecraftServer server, final UUID npcUuid) {
        try {
            final Path path = getBlueprintPath(server, npcUuid);
            if (Files.exists(path)) {
                return NpcBlueprint.fromJson(JsonParser.parseString(Files.readString(path, StandardCharsets.UTF_8)).getAsJsonObject());
            }
        } catch (final IOException | RuntimeException e) {
            LOGGER.error("Failed to load blueprint for NPC {}", npcUuid, e);
        }
        return new NpcBlueprint();
    }

    /** Saves the NPC's blueprint to disk, returning false if the write fails. */
    public static boolean save(final MinecraftServer server, final UUID npcUuid, final NpcBlueprint blueprint) {
        try {
            final Path path = getBlueprintPath(server, npcUuid);
            Files.createDirectories(path.getParent());
            Files.writeString(path, GSON.toJson(blueprint.toJson()), StandardCharsets.UTF_8);
            return true;
        } catch (final IOException e) {
            LOGGER.error("Failed to save blueprint for NPC {}", npcUuid, e);
            return false;
        }
    }

    /** Deletes the NPC's blueprint file. */
    public static void delete(final MinecraftServer server, final UUID npcUuid) {
        try {
            Files.deleteIfExists(getBlueprintPath(server, npcUuid));
        } catch (final IOException e) {
            LOGGER.error("Failed to delete blueprint file for NPC {}", npcUuid, e);
        }
    }

    /** Resolves a block registry id (e.g. "minecraft:oak_planks") to a Block, or null if unknown. */
    public static Block resolveBlock(final String blockId) {
        if (blockId == null || blockId.isEmpty()) {
            return null;
        }
        final Identifier id = Identifier.tryParse(blockId);
        if (id == null) {
            return null;
        }
        return net.minecraft.core.registries.BuiltInRegistries.BLOCK.getValue(id);
    }
}