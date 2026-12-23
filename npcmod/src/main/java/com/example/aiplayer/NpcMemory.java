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
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One durable memory an NPC carries across compactions: a fact, preference, episode, or highlight.
 * Ported from the Daily app's Memory model. Memories are stored as JSONL (one memory per line) in
 * the NPC's folder ({@code AI-player/<uuid>/memories.json}) — crash-safe: an interrupted write only
 * loses the incomplete trailing line, not the whole file. Legacy JSON-array files are still read.
 */
public final class NpcMemory {
    private static final Logger LOGGER = LoggerFactory.getLogger(NpcMemory.class);
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final LevelResource NPC_DIR = new LevelResource("AI-player");
    private static final String MEMORIES_FILE = "memories.json";

    public static final String KIND_FACT = "fact";
    public static final String KIND_PREFERENCE = "preference";
    public static final String KIND_EPISODE = "episode";
    public static final String KIND_HIGHLIGHT = "highlight";

    public static final String STATUS_ACTIVE = "active";
    public static final String STATUS_ARCHIVED = "archived";

    public final UUID id = UUID.randomUUID();
    /** The memory, in one or two sentences, in the third person. */
    public String text = "";
    /** fact | preference | episode | highlight */
    public String kind = KIND_FACT;
    /** Importance the agent set, 0..1. Pinned floors the effective weight at 1.0. */
    public double weight = 0.8;
    public boolean pinned = false;
    /** active | archived */
    public String status = STATUS_ACTIVE;
    public final Instant createdAt = Instant.now();
    /** Last time the agent recalled it — drives the recency boost. */
    public Instant lastRecalledAt;
    public Instant updatedAt = Instant.now();
    /** Provenance: a short quote of the turn this came from. */
    public String sourceTurn = "";

    public NpcMemory() {}

    public NpcMemory(final String text, final String kind, final double weight, final String sourceTurn) {
        this.text = text;
        this.kind = kind;
        this.weight = weight;
        this.sourceTurn = sourceTurn;
    }

    /** Pinned memories never score below 1.0. */
    public double effectiveWeight() {
        return pinned ? Math.max(weight, 1.0) : weight;
    }

    /** Weight x recency (half-life ~30 days). The "effective relevance" used for ranking. */
    public double effectiveRelevance() {
        return effectiveWeight() * recencyFactor();
    }

    public double recencyFactor() {
        final Instant reference = lastRecalledAt != null ? lastRecalledAt : createdAt;
        final double days = Math.max(0, (Instant.now().toEpochMilli() - reference.toEpochMilli()) / 86_400_000.0);
        return Math.pow(0.5, days / 30.0);
    }

    /** Marks this memory as recalled now (boosts recency). */
    public void touch() {
        this.lastRecalledAt = Instant.now();
        this.weight = Math.min(1.0, this.weight + 0.05);
    }

    // ---- Serialization ----

    public JsonObject toJson() {
        final JsonObject json = new JsonObject();
        json.addProperty("id", id.toString());
        json.addProperty("text", text);
        json.addProperty("kind", kind);
        json.addProperty("weight", weight);
        json.addProperty("pinned", pinned);
        json.addProperty("status", status);
        json.addProperty("createdAt", createdAt.toString());
        json.addProperty("updatedAt", updatedAt.toString());
        if (lastRecalledAt != null) {
            json.addProperty("lastRecalledAt", lastRecalledAt.toString());
        }
        json.addProperty("sourceTurn", sourceTurn);
        return json;
    }

    public static NpcMemory fromJson(final JsonObject json) {
        final NpcMemory memory = new NpcMemory();
        if (json.has("text")) {
            memory.text = json.get("text").getAsString();
        }
        if (json.has("kind")) {
            memory.kind = json.get("kind").getAsString();
        }
        if (json.has("weight")) {
            memory.weight = json.get("weight").getAsDouble();
        }
        if (json.has("pinned")) {
            memory.pinned = json.get("pinned").getAsBoolean();
        }
        if (json.has("status")) {
            memory.status = json.get("status").getAsString();
        }
        if (json.has("sourceTurn")) {
            memory.sourceTurn = json.get("sourceTurn").getAsString();
        }
        return memory;
    }

    // ---- Store (memories.json) ----

    private static Path getMemoriesPath(final MinecraftServer server, final UUID npcUuid) {
        return server.getWorldPath(NPC_DIR).resolve(npcUuid.toString()).resolve(MEMORIES_FILE);
    }

    /**
     * Loads all memories for an NPC from disk. Supports the JSONL format (one memory per line —
     * crash-safe: a truncated write only loses the incomplete trailing line, not the whole file) and
     * remains backward-compatible with the legacy JSON-array format.
     */
    public static List<NpcMemory> load(final MinecraftServer server, final UUID npcUuid) {
        final List<NpcMemory> memories = new ArrayList<>();
        try {
            final Path path = getMemoriesPath(server, npcUuid);
            if (!Files.exists(path)) {
                return memories;
            }
            final String content = Files.readString(path, StandardCharsets.UTF_8);
            final String trimmed = content.stripLeading();
            if (trimmed.startsWith("[")) {
                // Legacy JSON-array format: parse the whole array.
                final JsonArray array = JsonParser.parseString(trimmed).getAsJsonArray();
                for (final JsonElement element : array) {
                    memories.add(NpcMemory.fromJson(element.getAsJsonObject()));
                }
            } else {
                // JSONL format: one memory per line. Skip any blank or corrupt/incomplete lines
                // (crash-safe: a truncated final line is simply ignored, earlier lines survive).
                for (final String line : content.split("\\R")) {
                    final String stripped = line.strip();
                    if (stripped.isEmpty()) {
                        continue;
                    }
                    try {
                        memories.add(NpcMemory.fromJson(JsonParser.parseString(stripped).getAsJsonObject()));
                    } catch (final RuntimeException ignored) {
                        // Corrupt/incomplete line (e.g. interrupted write); skip it, keep the rest.
                    }
                }
            }
        } catch (final IOException | RuntimeException e) {
            LOGGER.error("Failed to load memories for NPC {}", npcUuid, e);
        }
        return memories;
    }

    /**
     * Saves all memories for an NPC to disk in JSONL format (one memory per line). This is
     * crash-safe: if the game closes mid-write, only the incomplete trailing line is lost on the next
     * load — the rest of the file remains readable (unlike a single JSON array, which would be fully
     * corrupt).
     */
    public static void save(final MinecraftServer server, final UUID npcUuid, final List<NpcMemory> memories) {
        try {
            final Path path = getMemoriesPath(server, npcUuid);
            Files.createDirectories(path.getParent());
            final StringBuilder jsonl = new StringBuilder();
            for (final NpcMemory memory : memories) {
                jsonl.append(GSON.toJson(memory.toJson())).append('\n');
            }
            Files.writeString(path, jsonl.toString(), StandardCharsets.UTF_8);
        } catch (final IOException e) {
            LOGGER.error("Failed to save memories for NPC {}", npcUuid, e);
        }
    }
}