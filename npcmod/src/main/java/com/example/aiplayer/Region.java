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
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A persistent, player- or group-claimed REGION of the world. Unlike the per-NPC home territory
 * (which is just "near this NPC's house"), a Region is an explicit claimed area with a center, a
 * radius, and an owner. Regions engage (become active/protected) when their owner or members are
 * present, and the crew can coordinate within them.
 *
 * <p>Stored as readable JSON at {@code AI-player/regions.json}. There can be multiple regions per
 * world (e.g. one per player claim, or one per group project site).</p>
 */
public final class Region {
    private static final Logger LOGGER = LoggerFactory.getLogger(Region.class);
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final LevelResource NPC_DIR = new LevelResource("AI-player");
    private static final String REGIONS_FILE = "regions.json";

    /** One claimed region: a center, a radius, an owner name, and who belongs to it. */
    public static final class Claim {
        public String name = "";
        public int centerX;
        public int centerY;
        public int centerZ;
        public int radius = 8;
        /** The owner: a player name or an NPC name. */
        public String owner = "";
        /** UUIDs of members who belong to this region (NPCs or players). */
        public final List<UUID> members = new ArrayList<>();

        public Claim() {}

        public Claim(final String name, final BlockPos center, final int radius, final String owner) {
            this.name = name;
            this.centerX = center.getX();
            this.centerY = center.getY();
            this.centerZ = center.getZ();
            this.radius = radius;
            this.owner = owner;
        }

        public BlockPos center() {
            return new BlockPos(centerX, centerY, centerZ);
        }

        /** Returns true if the given position is inside this region (within its radius). */
        public boolean contains(final BlockPos pos) {
            final double dx = pos.getX() - centerX;
            final double dz = pos.getZ() - centerZ;
            final double dy = pos.getY() - centerY;
            // Horizontal distance matters most; allow a bit of vertical slack.
            return (dx * dx + dz * dz) <= (double) radius * radius && Math.abs(dy) <= radius + 4;
        }
    }

    /** All claimed regions in the world. */
    public final List<Claim> claims = new ArrayList<>();

    /** Adds a claim (replacing any existing claim with the same name). */
    public void addClaim(final Claim claim) {
        claims.removeIf(c -> c.name.equalsIgnoreCase(claim.name));
        claims.add(claim);
    }

    /** Finds a claim by name (case-insensitive), or null. */
    public Claim findByName(final String name) {
        for (final Claim claim : claims) {
            if (claim.name.equalsIgnoreCase(name)) {
                return claim;
            }
        }
        return null;
    }

    /** Converts to JSON for saving. */
    public JsonObject toJson() {
        final JsonObject json = new JsonObject();
        final JsonArray arr = new JsonArray();
        for (final Claim claim : claims) {
            final JsonObject obj = new JsonObject();
            obj.addProperty("name", claim.name);
            obj.addProperty("centerX", claim.centerX);
            obj.addProperty("centerY", claim.centerY);
            obj.addProperty("centerZ", claim.centerZ);
            obj.addProperty("radius", claim.radius);
            obj.addProperty("owner", claim.owner);
            final JsonArray membersArr = new JsonArray();
            for (final UUID member : claim.members) {
                membersArr.add(member.toString());
            }
            obj.add("members", membersArr);
            arr.add(obj);
        }
        json.add("claims", arr);
        return json;
    }

    /** Builds from JSON. */
    public static Region fromJson(final JsonObject json) {
        final Region region = new Region();
        if (json.has("claims") && json.get("claims").isJsonArray()) {
            for (final var element : json.getAsJsonArray("claims")) {
                final JsonObject obj = element.getAsJsonObject();
                final Claim claim = new Claim();
                claim.name = obj.has("name") ? obj.get("name").getAsString() : "";
                claim.centerX = obj.has("centerX") ? obj.get("centerX").getAsInt() : 0;
                claim.centerY = obj.has("centerY") ? obj.get("centerY").getAsInt() : 0;
                claim.centerZ = obj.has("centerZ") ? obj.get("centerZ").getAsInt() : 0;
                claim.radius = obj.has("radius") ? obj.get("radius").getAsInt() : 8;
                claim.owner = obj.has("owner") ? obj.get("owner").getAsString() : "";
                if (obj.has("members") && obj.get("members").isJsonArray()) {
                    for (final var m : obj.getAsJsonArray("members")) {
                        claim.members.add(UUID.fromString(m.getAsString()));
                    }
                }
                region.claims.add(claim);
            }
        }
        return region;
    }

    private static Path getRegionsPath(final MinecraftServer server) {
        return server.getWorldPath(NPC_DIR).resolve(REGIONS_FILE);
    }

    /** Loads all claimed regions, or an empty set if there aren't any. */
    public static Region load(final MinecraftServer server) {
        try {
            final Path path = getRegionsPath(server);
            if (Files.exists(path)) {
                return Region.fromJson(JsonParser.parseString(Files.readString(path, StandardCharsets.UTF_8)).getAsJsonObject());
            }
        } catch (final IOException | RuntimeException e) {
            LOGGER.error("Failed to load regions", e);
        }
        return new Region();
    }

    /** Saves all claimed regions to disk. */
    public static void save(final MinecraftServer server, final Region region) {
        try {
            final Path path = getRegionsPath(server);
            Files.createDirectories(path.getParent());
            Files.writeString(path, GSON.toJson(region.toJson()), StandardCharsets.UTF_8);
        } catch (final IOException | RuntimeException e) {
            LOGGER.error("Failed to save regions", e);
        }
    }
}