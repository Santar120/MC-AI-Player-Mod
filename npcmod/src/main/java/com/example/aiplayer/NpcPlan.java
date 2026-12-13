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
 * One plan an NPC is working through: a goal, an ordered list of steps, and the index of the step
 * currently being executed. Plans persist across autonomous turns (stored as readable JSON in the
 * NPC's folder, {@code AI-player/<uuid>/plan.json}), so a long job like "mine a 9x9 patch until I
 * hit stone" can continue over multiple turns instead of restarting each time.
 *
 * <p>The agent creates a plan with the {@code set_plan} tool, works through it with
 * {@code advance_plan}, and the executor keeps running the current step until the plan completes,
 * is cancelled, or the NPC's prediction of the outcome stops matching reality (the caller decides
 * that and cancels/replans).</p>
 */
public final class NpcPlan {
    private static final Logger LOGGER = LoggerFactory.getLogger(NpcPlan.class);
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final LevelResource NPC_DIR = new LevelResource("AI-player");
    private static final String PLAN_FILE = "plan.json";

    public static final String STATUS_ACTIVE = "active";
    public static final String STATUS_COMPLETED = "completed";
    public static final String STATUS_CANCELLED = "cancelled";

    public final UUID id = UUID.randomUUID();
    /** The goal, in one or two sentences (e.g. "Mine a 9x9 dirt patch until I hit stone"). */
    public String goal = "";
    /** The ordered steps to carry out the goal. */
    public final List<String> steps = new ArrayList<>();
    /** Index of the step currently being executed (0-based). */
    public int currentStep = 0;
    /** active | completed | cancelled */
    public String status = STATUS_ACTIVE;
    /**
     * Optional prediction the agent made about what the current step should produce (e.g. "each
     * mine breaks dirt; stop when a block below is stone"). The executor/caller compares this to
     * reality; if it diverges, the plan is cancelled or replanned.
     */
    public String prediction = "";
    public final Instant createdAt = Instant.now();
    public Instant updatedAt = Instant.now();

    public NpcPlan() {}

    public NpcPlan(final String goal, final List<String> steps, final String prediction) {
        this.goal = goal;
        this.steps.addAll(steps);
        this.prediction = prediction == null ? "" : prediction;
    }

    /** True if there are no more steps to execute. */
    public boolean isComplete() {
        return currentStep >= steps.size();
    }

    /** The step currently being executed, or null if the plan is done. */
    public String currentStepDescription() {
        if (isComplete()) {
            return null;
        }
        return steps.get(currentStep);
    }

    /** Marks the current step done and advances to the next. Returns the new current step (or null if done). */
    public String advance() {
        if (isComplete()) {
            return null;
        }
        currentStep++;
        updatedAt = Instant.now();
        if (isComplete()) {
            status = STATUS_COMPLETED;
        }
        return currentStepDescription();
    }

    /** A short human-readable progress line, e.g. "step 2/5: Mine the dirt in front of me". */
    public String progressLine() {
        if (steps.isEmpty()) {
            return "no steps";
        }
        final int shown = Math.min(currentStep + 1, steps.size());
        final String desc = isComplete() ? "(all steps done)" : steps.get(currentStep);
        return "step " + shown + "/" + steps.size() + ": " + desc;
    }

    // ---- Serialization ----

    public JsonObject toJson() {
        final JsonObject json = new JsonObject();
        json.addProperty("id", id.toString());
        json.addProperty("goal", goal);
        final JsonArray stepsArray = new JsonArray();
        for (final String step : steps) {
            stepsArray.add(step);
        }
        json.add("steps", stepsArray);
        json.addProperty("currentStep", currentStep);
        json.addProperty("status", status);
        json.addProperty("prediction", prediction);
        json.addProperty("createdAt", createdAt.toString());
        json.addProperty("updatedAt", updatedAt.toString());
        return json;
    }

    public static NpcPlan fromJson(final JsonObject json) {
        final NpcPlan plan = new NpcPlan();
        if (json.has("goal")) {
            plan.goal = json.get("goal").getAsString();
        }
        if (json.has("steps")) {
            for (final JsonElement element : json.getAsJsonArray("steps")) {
                plan.steps.add(element.getAsString());
            }
        }
        if (json.has("currentStep")) {
            plan.currentStep = json.get("currentStep").getAsInt();
        }
        if (json.has("status")) {
            plan.status = json.get("status").getAsString();
        }
        if (json.has("prediction")) {
            plan.prediction = json.get("prediction").getAsString();
        }
        return plan;
    }

    // ---- Store (plan.json) ----

    private static Path getPlanPath(final MinecraftServer server, final UUID npcUuid) {
        return server.getWorldPath(NPC_DIR).resolve(npcUuid.toString()).resolve(PLAN_FILE);
    }

    /** Loads the NPC's current plan from disk, or null if there is none. */
    public static NpcPlan load(final MinecraftServer server, final UUID npcUuid) {
        try {
            final Path path = getPlanPath(server, npcUuid);
            if (Files.exists(path)) {
                return NpcPlan.fromJson(JsonParser.parseString(Files.readString(path, StandardCharsets.UTF_8)).getAsJsonObject());
            }
        } catch (final IOException | RuntimeException e) {
            LOGGER.error("Failed to load plan for NPC {}", npcUuid, e);
        }
        return null;
    }

    /** Saves the NPC's current plan to disk. */
    public static void save(final MinecraftServer server, final UUID npcUuid, final NpcPlan plan) {
        try {
            final Path path = getPlanPath(server, npcUuid);
            Files.createDirectories(path.getParent());
            Files.writeString(path, GSON.toJson(plan.toJson()), StandardCharsets.UTF_8);
        } catch (final IOException e) {
            LOGGER.error("Failed to save plan for NPC {}", npcUuid, e);
        }
    }

    /** Deletes the NPC's plan file (called when a plan is completed or cancelled). */
    public static void delete(final MinecraftServer server, final UUID npcUuid) {
        try {
            Files.deleteIfExists(getPlanPath(server, npcUuid));
        } catch (final IOException e) {
            LOGGER.error("Failed to delete plan file for NPC {}", npcUuid, e);
        }
    }
}