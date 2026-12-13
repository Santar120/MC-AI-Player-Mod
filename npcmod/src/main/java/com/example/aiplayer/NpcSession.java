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
 * One persisted session message: a user turn (a player spoke to the NPC), an assistant turn (the
 * NPC spoke), a tool activity row, or a system/summary row. Ported from the Daily app's
 * ChatMessage model. Stored as JSONL (one JSON object per line) in the NPC's folder
 * ({@code AI-player/<uuid>/session.jsonl}).
 */
public final class NpcSession {
    private static final Logger LOGGER = LoggerFactory.getLogger(NpcSession.class);
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final LevelResource NPC_DIR = new LevelResource("AI-player");
    private static final String SESSION_FILE = "session.jsonl";

    public static final String ROLE_USER = "user";
    public static final String ROLE_ASSISTANT = "assistant";
    public static final String ROLE_TOOL = "tool";
    public static final String ROLE_SYSTEM = "system";
    /** A compaction's continuity summary — hidden from the thread, injected into later context. */
    public static final String ROLE_SUMMARY = "summary";

    public final UUID id = UUID.randomUUID();
    /** user | assistant | tool | system | summary */
    public String role = ROLE_USER;
    public String content = "";
    /** Set when role == tool: which tool ran. */
    public String toolName = "";
    public final Instant timestamp = Instant.now();
    /** True once a compaction moved this message out of the live context. */
    public boolean archived = false;

    public NpcSession() {}

    public NpcSession(final String role, final String content) {
        this.role = role;
        this.content = content;
    }

    public NpcSession(final String role, final String content, final String toolName) {
        this.role = role;
        this.content = content;
        this.toolName = toolName;
    }

    public JsonObject toJson() {
        final JsonObject json = new JsonObject();
        json.addProperty("id", id.toString());
        json.addProperty("role", role);
        json.addProperty("content", content);
        if (toolName != null && !toolName.isEmpty()) {
            json.addProperty("toolName", toolName);
        }
        json.addProperty("timestamp", timestamp.toString());
        json.addProperty("archived", archived);
        return json;
    }

    public static NpcSession fromJson(final JsonObject json) {
        final NpcSession message = new NpcSession();
        if (json.has("role")) {
            message.role = json.get("role").getAsString();
        }
        if (json.has("content")) {
            message.content = json.get("content").getAsString();
        }
        if (json.has("toolName")) {
            message.toolName = json.get("toolName").getAsString();
        }
        if (json.has("archived")) {
            message.archived = json.get("archived").getAsBoolean();
        }
        return message;
    }

    // ---- Store (session.jsonl) ----

    private static Path getSessionPath(final MinecraftServer server, final UUID npcUuid) {
        return server.getWorldPath(NPC_DIR).resolve(npcUuid.toString()).resolve(SESSION_FILE);
    }

    /** Loads all session messages for an NPC from disk. */
    public static List<NpcSession> load(final MinecraftServer server, final UUID npcUuid) {
        final List<NpcSession> messages = new ArrayList<>();
        try {
            final Path path = getSessionPath(server, npcUuid);
            if (Files.exists(path)) {
                for (final String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                    final String trimmed = line.trim();
                    if (trimmed.isEmpty()) {
                        continue;
                    }
                    messages.add(NpcSession.fromJson(JsonParser.parseString(trimmed).getAsJsonObject()));
                }
            }
        } catch (final IOException | RuntimeException e) {
            LOGGER.error("Failed to load session for NPC {}", npcUuid, e);
        }
        return messages;
    }

    /** Appends one message to the session log. */
    public static void append(final MinecraftServer server, final UUID npcUuid, final NpcSession message) {
        try {
            final Path path = getSessionPath(server, npcUuid);
            Files.createDirectories(path.getParent());
            Files.writeString(path, GSON.toJson(message.toJson()) + "\n", StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (final IOException e) {
            LOGGER.error("Failed to append session message for NPC {}", npcUuid, e);
        }
    }

    /** Rewrites the entire session log (used after compaction archives messages). */
    public static void saveAll(final MinecraftServer server, final UUID npcUuid, final List<NpcSession> messages) {
        try {
            final Path path = getSessionPath(server, npcUuid);
            Files.createDirectories(path.getParent());
            final StringBuilder sb = new StringBuilder();
            for (final NpcSession message : messages) {
                sb.append(GSON.toJson(message.toJson())).append("\n");
            }
            Files.writeString(path, sb.toString(), StandardCharsets.UTF_8);
        } catch (final IOException e) {
            LOGGER.error("Failed to save session for NPC {}", npcUuid, e);
        }
    }
}