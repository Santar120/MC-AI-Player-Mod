package com.example.aiplayer;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.time.Instant;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.tags.FluidTags;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * WORLD-LEVEL shared spatial knowledge. Unlike {@link NpcMemory} (which is per-NPC and private to
 * one NPC's mind), these dimension-aware location records are shared by the whole crew.
 *
 * <p>Stored as readable JSON at {@code AI-player/world-knowledge.json}. The legacy {@code landmarks}
 * JSON field is still read and migrated to the new record format.</p>
 */
public final class WorldKnowledge {
    private static final Logger LOGGER = LoggerFactory.getLogger(WorldKnowledge.class);
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final LevelResource NPC_DIR = new LevelResource("AI-player");
    private static final String KNOWLEDGE_FILE = "world-knowledge.json";
    private static final int MAX_RECORDS = 1000;
    private static final long REVALIDATION_INTERVAL_MILLIS = 30 * 60 * 1000L;

    public static final String CATEGORY_LANDMARK = "landmark";
    public static final String CATEGORY_RESOURCE = "resource";
    public static final String CATEGORY_HAZARD = "hazard";
    public static final String CATEGORY_WAYPOINT = "waypoint";

    /** A shared, typed location and the last time it was checked in-world. */
    public static final class LocationRecord {
        public String category = CATEGORY_LANDMARK;
        public String description = "";
        public String dimension = "";
        public int x;
        public int y;
        public int z;
        public String discoveredBy = "";
        public String blockId = "";
        public String firstSeenAt = Instant.now().toString();
        public String lastVerifiedAt = "";
        public boolean stale;

        public LocationRecord() {}

        public LocationRecord(final String category, final String description, final String dimension,
                              final BlockPos pos, final String discoveredBy, final String blockId) {
            this.category = category;
            this.description = description;
            this.dimension = dimension;
            this.x = pos.getX();
            this.y = pos.getY();
            this.z = pos.getZ();
            this.discoveredBy = discoveredBy;
            this.blockId = blockId;
            this.lastVerifiedAt = Instant.now().toString();
        }

        public BlockPos pos() {
            return new BlockPos(x, y, z);
        }
    }

    /** All shared spatial records known to the crew. */
    public final List<LocationRecord> records = new ArrayList<>();

    /** Adds a location or refreshes an exact existing record. */
    public boolean addRecord(final LocationRecord record) {
        for (final LocationRecord existing : records) {
            if (existing.category.equals(record.category)
                    && existing.dimension.equals(record.dimension)
                    && existing.description.equalsIgnoreCase(record.description)
                    && existing.x == record.x && existing.y == record.y && existing.z == record.z) {
                final boolean changed = existing.stale
                    || !existing.blockId.equals(record.blockId)
                    || shouldRefresh(existing.lastVerifiedAt, System.currentTimeMillis());
                if (!changed) {
                    return false;
                }
                existing.discoveredBy = record.discoveredBy;
                existing.blockId = record.blockId;
                existing.lastVerifiedAt = Instant.now().toString();
                existing.stale = false;
                return true;
            }
        }
        records.add(record);
        if (records.size() > MAX_RECORDS) {
            records.remove(0);
        }
        return true;
    }

    /**
     * Rechecks known locations close to an NPC. Unloaded chunks are left untouched rather than
     * being treated as evidence that a remembered resource or hazard disappeared.
     */
    public boolean revalidateNearby(final Level level, final BlockPos center, final int radius) {
        final String dimension = level.dimension().identifier().toString();
        final long now = System.currentTimeMillis();
        boolean changed = false;
        for (final LocationRecord record : records) {
            if (record.dimension.isEmpty() || !record.dimension.equals(dimension)
                    || record.pos().distSqr(center) > (double) radius * radius
                    || !level.hasChunkAt(record.pos())) {
                continue;
            }

            final boolean present = isPresent(level, record);
            if (record.stale != !present || shouldRefresh(record.lastVerifiedAt, now)) {
                record.stale = !present;
                record.lastVerifiedAt = Instant.ofEpochMilli(now).toString();
                changed = true;
            }
        }
        return changed;
    }

    private static boolean isPresent(final Level level, final LocationRecord record) {
        if (CATEGORY_RESOURCE.equals(record.category) && !record.blockId.isEmpty()) {
            final String actualId = BuiltInRegistries.BLOCK.getKey(level.getBlockState(record.pos()).getBlock()).toString();
            return actualId.equals(record.blockId);
        }
        if (CATEGORY_HAZARD.equals(record.category)) {
            final String description = record.description.toLowerCase();
            if (description.contains("lava")) {
                return level.getFluidState(record.pos()).is(FluidTags.LAVA);
            }
            if (description.contains("deep water")) {
                int depth = 0;
                for (int dy = 0; dy < 8; dy++) {
                    if (level.getFluidState(record.pos().below(dy)).is(FluidTags.WATER)) {
                        depth++;
                    } else {
                        break;
                    }
                }
                return depth >= 3;
            }
            if (description.contains("drop")) {
                int airDepth = 0;
                for (int dy = 1; dy <= 6; dy++) {
                    if (level.getBlockState(record.pos().below(dy)).isAir()) {
                        airDepth++;
                    } else {
                        break;
                    }
                }
                return airDepth >= 5;
            }
        }
        return true;
    }

    private static boolean shouldRefresh(final String lastVerifiedAt, final long now) {
        if (lastVerifiedAt == null || lastVerifiedAt.isEmpty()) {
            return true;
        }
        try {
            return now - Instant.parse(lastVerifiedAt).toEpochMilli() >= REVALIDATION_INTERVAL_MILLIS;
        } catch (final RuntimeException e) {
            return true;
        }
    }

    /** Converts to JSON for saving. */
    public JsonObject toJson() {
        final JsonObject json = new JsonObject();
        final JsonArray arr = new JsonArray();
        for (final LocationRecord record : records) {
            final JsonObject obj = new JsonObject();
            obj.addProperty("category", record.category);
            obj.addProperty("description", record.description);
            obj.addProperty("dimension", record.dimension);
            obj.addProperty("x", record.x);
            obj.addProperty("y", record.y);
            obj.addProperty("z", record.z);
            obj.addProperty("discoveredBy", record.discoveredBy);
            obj.addProperty("blockId", record.blockId);
            obj.addProperty("firstSeenAt", record.firstSeenAt);
            obj.addProperty("lastVerifiedAt", record.lastVerifiedAt);
            obj.addProperty("stale", record.stale);
            arr.add(obj);
        }
        json.add("records", arr);
        return json;
    }

    /** Builds from JSON. */
    public static WorldKnowledge fromJson(final JsonObject json) {
        final WorldKnowledge knowledge = new WorldKnowledge();
        final String field = json.has("records") ? "records" : "landmarks";
        if (json.has(field) && json.get(field).isJsonArray()) {
            for (final var element : json.getAsJsonArray(field)) {
                final JsonObject obj = element.getAsJsonObject();
                final LocationRecord record = new LocationRecord();
                record.category = obj.has("category") ? obj.get("category").getAsString() : CATEGORY_LANDMARK;
                record.description = obj.has("description") ? obj.get("description").getAsString() : "";
                record.dimension = obj.has("dimension") ? obj.get("dimension").getAsString() : "";
                record.x = obj.has("x") ? obj.get("x").getAsInt() : 0;
                record.y = obj.has("y") ? obj.get("y").getAsInt() : 0;
                record.z = obj.has("z") ? obj.get("z").getAsInt() : 0;
                record.discoveredBy = obj.has("discoveredBy") ? obj.get("discoveredBy").getAsString() : "";
                record.blockId = obj.has("blockId") ? obj.get("blockId").getAsString() : "";
                record.firstSeenAt = obj.has("firstSeenAt")
                    ? obj.get("firstSeenAt").getAsString() : Instant.now().toString();
                record.lastVerifiedAt = obj.has("lastVerifiedAt") ? obj.get("lastVerifiedAt").getAsString() : "";
                record.stale = obj.has("stale") && obj.get("stale").getAsBoolean();
                knowledge.records.add(record);
            }
        }
        return knowledge;
    }

    private static Path getKnowledgePath(final MinecraftServer server) {
        return server.getWorldPath(NPC_DIR).resolve(KNOWLEDGE_FILE);
    }

    /** Loads the shared world knowledge, or an empty one if there isn't any. */
    public static WorldKnowledge load(final MinecraftServer server) {
        try {
            final Path path = getKnowledgePath(server);
            if (Files.exists(path)) {
                return WorldKnowledge.fromJson(JsonParser.parseString(Files.readString(path, StandardCharsets.UTF_8)).getAsJsonObject());
            }
        } catch (final IOException | RuntimeException e) {
            LOGGER.error("Failed to load world knowledge", e);
        }
        return new WorldKnowledge();
    }

    /** Saves the shared world knowledge to disk. */
    public static void save(final MinecraftServer server, final WorldKnowledge knowledge) {
        try {
            final Path path = getKnowledgePath(server);
            Files.createDirectories(path.getParent());
            Files.writeString(path, GSON.toJson(knowledge.toJson()), StandardCharsets.UTF_8);
        } catch (final IOException | RuntimeException e) {
            LOGGER.error("Failed to save world knowledge", e);
        }
    }
}