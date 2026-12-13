package com.example.aiplayer;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.logging.LogUtils;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.decoration.Mannequin;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;

/**
 * Persists NPC player-like state (hunger, spawn point, inventory) as readable JSON files in a
 * dedicated {@code AI-player/<uuid>.json} folder inside the world save directory.
 *
 * <p>This replaces the previous approach of storing state in the entity's CUSTOM_DATA component,
 * giving users a browsable/editable folder per world.</p>
 */
public final class NpcFileStorage {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final LevelResource NPC_DIR = new LevelResource("AI-player");

    private NpcFileStorage() {}

    /**
     * Returns the per-NPC data folder {@code AI-player/<uuid>/}, creating it if needed.
     */
    private static Path getNpcFolder(final MinecraftServer server, final UUID uuid) throws IOException {
        final Path folder = server.getWorldPath(NPC_DIR).resolve(uuid.toString());
        Files.createDirectories(folder);
        return folder;
    }

    /** Returns the JSON data file path for the given NPC: {@code AI-player/<uuid>/data.json}. */
    private static Path getNpcFile(final MinecraftServer server, final UUID uuid) throws IOException {
        return getNpcFolder(server, uuid).resolve("data.json");
    }

    /**
     * Saves the NPC's hunger, spawn point, and inventory to its JSON file.
     */
    public static void save(final MinecraftServer server, final Mannequin npc) {
        try {
            final Path file = getNpcFile(server, npc.getUUID());
            final JsonObject json = new JsonObject();
            json.addProperty("hunger", NpcData.getHunger(npc));

            final net.minecraft.core.BlockPos spawn = NpcData.getSpawnPoint(npc);
            if (spawn != null) {
                json.addProperty("spawnX", spawn.getX());
                json.addProperty("spawnY", spawn.getY());
                json.addProperty("spawnZ", spawn.getZ());
            }

            final JsonArray inventory = new JsonArray();
            for (int slot = 0; slot < NpcData.INVENTORY_SIZE; slot++) {
                final ItemStack stack = NpcData.getItem(npc, slot);
                if (stack.isEmpty()) {
                    continue;
                }
                final JsonObject itemJson = new JsonObject();
                final Identifier key = BuiltInRegistries.ITEM.getKey(stack.getItem());
                itemJson.addProperty("id", key != null ? key.toString() : "minecraft:air");
                itemJson.addProperty("count", stack.getCount());
                itemJson.addProperty("slot", slot);
                inventory.add(itemJson);
            }
            json.add("inventory", inventory);

            Files.writeString(file, GSON.toJson(json), StandardCharsets.UTF_8);
        } catch (final IOException e) {
            LOGGER.error("Failed to save NPC data for {}", npc.getUUID(), e);
        }
    }

    /**
     * Loads the NPC's hunger, spawn point, and inventory from its JSON file (if present) and
     * applies them to the entity. Returns true if a file was loaded.
     */
    public static boolean load(final MinecraftServer server, final Mannequin npc) {
        try {
            final Path file = getNpcFile(server, npc.getUUID());
            if (!Files.exists(file)) {
                return false;
            }

            final JsonObject json = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();

            if (json.has("hunger")) {
                NpcData.setHunger(npc, json.get("hunger").getAsInt());
            }

            if (json.has("spawnX") && json.has("spawnY") && json.has("spawnZ")) {
                NpcData.setSpawnPoint(
                    npc,
                    new net.minecraft.core.BlockPos(json.get("spawnX").getAsInt(), json.get("spawnY").getAsInt(), json.get("spawnZ").getAsInt())
                );
            }

            if (json.has("inventory")) {
                for (final JsonElement element : json.getAsJsonArray("inventory")) {
                    final JsonObject itemJson = element.getAsJsonObject();
                    final String id = itemJson.get("id").getAsString();
                    final int count = itemJson.get("count").getAsInt();
                    final int slot = itemJson.has("slot") ? itemJson.get("slot").getAsInt() : -1;

                    final Item item = BuiltInRegistries.ITEM.getValue(Identifier.parse(id));
                    if (item != null && slot >= 0 && slot < NpcData.INVENTORY_SIZE) {
                        NpcData.setItem(npc, slot, new ItemStack(item, count));
                    }
                }
            }
            return true;
        } catch (final IOException | RuntimeException e) {
            LOGGER.error("Failed to load NPC data for {}", npc.getUUID(), e);
            return false;
        }
    }

    /**
     * Deletes the NPC's JSON file (called when the NPC is removed).
     */
    public static void delete(final MinecraftServer server, final UUID uuid) {
        try {
            Files.deleteIfExists(getNpcFile(server, uuid));
        } catch (final IOException e) {
            LOGGER.error("Failed to delete NPC data file for {}", uuid, e);
        }
    }
}