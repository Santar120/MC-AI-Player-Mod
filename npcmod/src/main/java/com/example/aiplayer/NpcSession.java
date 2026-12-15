package com.example.aiplayer;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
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
    /** Compact writer for the JSONL store: one message per physical line (pretty-printing would
     *  span multiple lines and break the format, making every line fail to parse on load). */
    private static final Gson JSONL_GSON = new Gson();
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
    /** Tool call ID required to pair a tool result with the assistant's tool_calls message. */
    public String toolCallId = "";
    /** Set on assistant messages that request tools. */
    public JsonArray toolCalls;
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
        if (toolCallId != null && !toolCallId.isEmpty()) {
            json.addProperty("toolCallId", toolCallId);
        }
        if (toolCalls != null) {
            json.add("toolCalls", toolCalls.deepCopy());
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
        if (json.has("toolCallId")) {
            message.toolCallId = json.get("toolCallId").getAsString();
        }
        if (json.has("toolCalls") && json.get("toolCalls").isJsonArray()) {
            message.toolCalls = json.getAsJsonArray("toolCalls").deepCopy();
        }
        if (json.has("archived")) {
            message.archived = json.get("archived").getAsBoolean();
        }
        return message;
    }

    /** Converts this persisted message to valid OpenAI-compatible chat-history JSON. */
    public JsonObject toWireMessage() {
        if (ROLE_TOOL.equals(role) && (toolCallId == null || toolCallId.isEmpty())) {
            return toHistoricalToolResult();
        }

        final JsonObject wire = new JsonObject();
        wire.addProperty("role", role);
        if (ROLE_TOOL.equals(role)) {
            wire.addProperty("tool_call_id", toolCallId);
            wire.addProperty("content", content);
        } else if (ROLE_ASSISTANT.equals(role) && toolCalls != null) {
            wire.add("content", content == null || content.isEmpty()
                ? com.google.gson.JsonNull.INSTANCE
                : new com.google.gson.JsonPrimitive(content));
            wire.add("tool_calls", toolCalls.deepCopy());
        } else {
            wire.addProperty("content", content);
        }
        return wire;
    }

    public static List<JsonObject> toWireMessages(final List<NpcSession> messages) {
        final List<JsonObject> wireMessages = new ArrayList<>();
        final Set<String> toolCallIds = new HashSet<>();
        for (final NpcSession message : messages) {
            if (ROLE_ASSISTANT.equals(message.role) && message.toolCalls != null) {
                for (final JsonElement callElement : message.toolCalls) {
                    if (callElement.isJsonObject()) {
                        final JsonObject call = callElement.getAsJsonObject();
                        if (call.has("id") && !call.get("id").isJsonNull()) {
                            toolCallIds.add(call.get("id").getAsString());
                        }
                    }
                }
                wireMessages.add(message.toWireMessage());
            } else if (ROLE_TOOL.equals(message.role)
                    && (message.toolCallId == null || !toolCallIds.contains(message.toolCallId))) {
                // Compaction or legacy session data may leave a result without its assistant call.
                wireMessages.add(message.toHistoricalToolResult());
            } else {
                wireMessages.add(message.toWireMessage());
            }
        }
        return wireMessages;
    }

    private JsonObject toHistoricalToolResult() {
        final JsonObject wire = new JsonObject();
        wire.addProperty("role", ROLE_ASSISTANT);
        wire.addProperty("content", "Earlier tool result (" + toolName + "): " + content);
        return wire;
    }

    // ---- Store (session.jsonl) ----

    private static Path getSessionPath(final MinecraftServer server, final UUID npcUuid) {
        return server.getWorldPath(NPC_DIR).resolve(npcUuid.toString()).resolve(SESSION_FILE);
    }

    /**
     * Loads all session messages for an NPC from disk. The store is JSONL (one JSON object per
     * line); this streams consecutive JSON values, so it also tolerates the legacy pretty-printed
     * format (objects spanning multiple lines) instead of losing the whole session, and keeps
     * whatever messages parsed before a malformed chunk rather than discarding everything.
     */
    public static List<NpcSession> load(final MinecraftServer server, final UUID npcUuid) {
        final List<NpcSession> messages = new ArrayList<>();
        try {
            final Path path = getSessionPath(server, npcUuid);
            if (Files.exists(path)) {
                final String content = Files.readString(path, StandardCharsets.UTF_8);
                try (final JsonReader reader = new JsonReader(new StringReader(content))) {
                    // JSONL is a STREAM of top-level JSON values. Strict JSON allows only ONE
                    // top-level value, so a second object trips checkLenient() ("malformed JSON").
                    // Lenient mode is exactly what gson provides for reading concatenated values,
                    // and it also accepts the legacy pretty-printed (multi-line) format.
                    reader.setLenient(true);
                    while (reader.peek() != JsonToken.END_DOCUMENT) {
                        messages.add(NpcSession.fromJson(GSON.fromJson(reader, JsonObject.class)));
                    }
                }
            }
        } catch (final IOException | RuntimeException e) {
            LOGGER.error("Failed to load session for NPC {} ({} messages recovered)", npcUuid, messages.size(), e);
        }
        return messages;
    }

    /** Appends one message to the session log. */
    public static void append(final MinecraftServer server, final UUID npcUuid, final NpcSession message) {
        try {
            final Path path = getSessionPath(server, npcUuid);
            Files.createDirectories(path.getParent());
            Files.writeString(path, JSONL_GSON.toJson(message.toJson()) + "\n", StandardCharsets.UTF_8,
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
                sb.append(JSONL_GSON.toJson(message.toJson())).append("\n");
            }
            Files.writeString(path, sb.toString(), StandardCharsets.UTF_8);
        } catch (final IOException e) {
            LOGGER.error("Failed to save session for NPC {}", npcUuid, e);
        }
    }
}