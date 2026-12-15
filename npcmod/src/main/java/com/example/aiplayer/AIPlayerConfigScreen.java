package com.example.aiplayer;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Checkbox;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;

/**
 * The in-game settings screen for AI Player (title screen → Mods → AI Player → Config, or the
 * pause menu). Forge 26.4 ships no built-in config screen, so this mod provides its own and
 * registers it via the {@code ConfigScreenHandler.ConfigScreenFactory} extension point — without
 * that registration the mods-screen Config button stays greyed out.
 *
 * <p>The screen has two pages. Page 1 ("Settings") edits the LLM connection, behavior, and debug
 * options. Page 2 ("Default Spawns") configures the AI Players that are spawned automatically when
 * a new world is created, so players don't have to type spawn commands. The "Next Page" / "Back"
 * button swaps between them; "Done" (or Escape) saves everything and closes.</p>
 *
 * <p>Editing a field and clicking Done writes the values into the Forge config
 * ({@code aiplayer-settings.toml}) and immediately syncs them into the runtime
 * {@link NpcConfig} JSON (when a world is loaded), so changes take effect without a restart.</p>
 */
@OnlyIn(Dist.CLIENT)
public final class AIPlayerConfigScreen extends Screen {
    private static final int ROW_HEIGHT = 20; // vertical space per field row
    private static final int LABEL_WIDTH = 150; // left column width
    private static final int FIELD_WIDTH = 170; // right column width
    private static final int FIELD_HEIGHT = 16;
    private static final int COL_GAP = 8; // gap between label column and field column
    private static final int MAX_SPAWN_ROWS = 8; // hard cap on default AI Players

    private static final int LABEL_COLOR = 0xC0C0C0; // light grey
    private static final int SECTION_COLOR = 0x55FF55; // green
    private static final int ANNOTATION_COLOR = 0x55FFFF; // cyan

    private final Screen parent;

    /** Which page is currently shown: 0 = Settings, 1 = Default Spawns. */
    private int page = 0;

    // ---- Page 1 (Settings) widgets ----
    private EditBox baseUrlBox;
    private EditBox apiKeyBox;
    private EditBox modelBox;
    private EditBox sleepThresholdBox;
    private EditBox maxTokensBox;
    private EditBox requestTimeoutBox;
    private EditBox parallelLlmBox;
    private EditBox contextWindowBox;
    private Checkbox speechBubblesBox;
    private Checkbox debugTicksBox;
    private Checkbox groupHuddleBox;
    private EditBox turnPacingBox;

    // ---- Page 2 (Default Spawns) widgets ----
    private EditBox spawnCountBox;
    private final List<EditBox> spawnNameBoxes = new ArrayList<>();
    private final List<Checkbox> spawnRandomBoxes = new ArrayList<>();
    private final List<Checkbox> spawnGrowBoxes = new ArrayList<>();

    public AIPlayerConfigScreen(final Screen parent) {
        super(Component.literal("AI Player Settings"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        // Center the two-column table horizontally.
        final int tableWidth = LABEL_WIDTH + COL_GAP + FIELD_WIDTH;
        final int tableX = this.width / 2 - tableWidth / 2;
        final int labelX = tableX;
        final int fieldX = tableX + LABEL_WIDTH + COL_GAP;

        if (page == 0) {
            buildSettingsPage(tableX, labelX, fieldX);
        } else if (page == 1) {
            buildSpawnCountPage(tableX, labelX, fieldX);
        } else {
            buildSpawnRowsPage(tableX, labelX, fieldX);
        }
    }

    /** Page 1: LLM connection, behavior, and debug options. */
    private void buildSettingsPage(final int tableX, final int labelX, final int fieldX) {
        int y = 24;

        y = this.section("Connection", tableX, y);
        y = this.row("Server URL", labelX, y, AIPlayerConfig.BASE_URL.get(), box -> this.baseUrlBox = box, fieldX);
        y = this.row("API Key", labelX, y, AIPlayerConfig.API_KEY.get(), box -> this.apiKeyBox = box, fieldX);
        y = this.row("Model", labelX, y, AIPlayerConfig.MODEL.get(), box -> this.modelBox = box, fieldX);

        y = this.section("Behavior", tableX, y);
        y = this.row("Sleep threshold (%)", labelX, y, String.valueOf(AIPlayerConfig.SLEEP_THRESHOLD.get()), box -> this.sleepThresholdBox = box, fieldX);
        y = this.row("Max tokens / step", labelX, y, String.valueOf(AIPlayerConfig.MAX_TOKENS.get()), box -> this.maxTokensBox = box, fieldX);
        y = this.row("LLM timeout (sec, 15-600)", labelX, y,
            String.valueOf(AIPlayerConfig.REQUEST_TIMEOUT_SECONDS.get()), box -> this.requestTimeoutBox = box, fieldX);
        y = this.row("Parallel LLM (1-16)", labelX, y, String.valueOf(AIPlayerConfig.PARALLEL_LLM.get()), box -> this.parallelLlmBox = box, fieldX);
        y = this.row("Context window (0=auto)", labelX, y, String.valueOf(AIPlayerConfig.CONTEXT_WINDOW.get()), box -> this.contextWindowBox = box, fieldX);

        y = this.section("Group", tableX, y);
        this.groupHuddleBox = Checkbox.builder(Component.literal("Group huddle at world start (plan & divide roles)"), this.font)
            .pos(labelX, y)
            .selected(AIPlayerConfig.GROUP_HUDDLE.get())
            .build();
        this.addRenderableWidget(this.groupHuddleBox);
        y += ROW_HEIGHT;
        y = this.row("Turn pacing (ticks, lower=busier)", labelX, y,
            String.valueOf(AIPlayerConfig.TURN_PACING_TICKS.get()), box -> this.turnPacingBox = box, fieldX);

        y = this.section("Debug", tableX, y);
        this.speechBubblesBox = Checkbox.builder(Component.literal("Speech bubbles (not chat)"), this.font)
            .pos(labelX, y)
            .selected(AIPlayerConfig.SPEECH_BUBBLES.get())
            .build();
        this.addRenderableWidget(this.speechBubblesBox);
        y += ROW_HEIGHT;

        this.debugTicksBox = Checkbox.builder(Component.literal("Debug ticks in chat"), this.font)
            .pos(labelX, y)
            .selected(AIPlayerConfig.DEBUG_TICKS.get())
            .build();
        this.addRenderableWidget(this.debugTicksBox);
        y += ROW_HEIGHT + 2;

        // Live annotation under the context-window field: show the detected value so "0" reads as
        // "auto" rather than "unset".
        final int detected = NpcAgent.getDetectedContextWindow();
        if (detected > 0 && this.contextWindowBox != null) {
            this.addRenderableWidget(new StringWidget(
                fieldX, this.contextWindowBox.getY() + FIELD_HEIGHT + 1, FIELD_WIDTH + 40, 9,
                Component.literal("detected: " + detected + " tokens")
                    .withStyle(Style.EMPTY.withColor(ANNOTATION_COLOR)),
                this.font));
        }

        this.addFooterButtons(y, true);
    }

    /**
     * Page 2: choose how many default AI Players to spawn (0-8). Kept on its own page so the
     * count selector never overlaps the per-player rows. The next page shows that many rows.
     */
    private void buildSpawnCountPage(final int tableX, final int labelX, final int fieldX) {
        int y = 24;

        y = this.section("How many default AI Players?", tableX, y);
        this.addRenderableWidget(new StringWidget(tableX, y, LABEL_WIDTH + FIELD_WIDTH, 9,
            Component.literal("These are spawned automatically in a new world (0-8).")
                .withStyle(Style.EMPTY.withColor(LABEL_COLOR)), this.font));
        y += 14;

        y = this.row("Number to spawn (0-8)", labelX, y,
            String.valueOf(AIPlayerConfig.DEFAULT_SPAWN_COUNT.get()), box -> this.spawnCountBox = box, fieldX);

        this.addFooterButtons(this.height - 24, true);
    }

    /**
     * Page 3: one row per default AI Player — [randomize-name checkbox | name box | grow checkbox].
     * The number of rows matches the count chosen on the previous page (capped at 8). The
     * Back/Done buttons are pinned near the bottom so they're always reachable.
     */
    private void buildSpawnRowsPage(final int tableX, final int labelX, final int fieldX) {
        int y = 24;

        y = this.section("Default AI Players", tableX, y);
        this.addRenderableWidget(new StringWidget(tableX, y, LABEL_WIDTH + FIELD_WIDTH, 9,
            Component.literal("Set a name (or randomize) and whether each can grow.")
                .withStyle(Style.EMPTY.withColor(LABEL_COLOR)), this.font));
        y += 14;

        // Column headers.
        final int randomColX = labelX;
        final int nameColX = labelX + 50; // extra gap so the Random checkbox doesn't touch the Name box
        final int growColX = nameColX + FIELD_WIDTH + 20;
        this.addRenderableWidget(new StringWidget(randomColX, y, 50, 9,
            Component.literal("Random").withStyle(Style.EMPTY.withColor(LABEL_COLOR)), this.font));
        this.addRenderableWidget(new StringWidget(nameColX, y, FIELD_WIDTH, 9,
            Component.literal("Name").withStyle(Style.EMPTY.withColor(LABEL_COLOR)), this.font));
        this.addRenderableWidget(new StringWidget(growColX, y, 60, 9,
            Component.literal("Grow").withStyle(Style.EMPTY.withColor(LABEL_COLOR)), this.font));
        y += 14;

        // Build one row per player, based on the saved count.
        final int count = clampSpawnCount(parseSpawnCountFromConfig());
        for (int i = 0; i < count && i < MAX_SPAWN_ROWS; i++) {
            final Checkbox randomBox = Checkbox.builder(Component.literal(""), this.font)
                .pos(randomColX, y)
                .selected(AIPlayerConfig.spawnRandomName(i))
                .build();
            this.addRenderableWidget(randomBox);
            this.spawnRandomBoxes.add(randomBox);

            final EditBox nameBox = new EditBox(this.font, nameColX, y - 2, FIELD_WIDTH, FIELD_HEIGHT,
                Component.literal("Name " + (i + 1)));
            nameBox.setMaxLength(64);
            nameBox.setValue(AIPlayerConfig.spawnName(i));
            this.addRenderableWidget(nameBox);
            this.spawnNameBoxes.add(nameBox);

            final Checkbox growBox = Checkbox.builder(Component.literal(""), this.font)
                .pos(growColX, y)
                .selected(AIPlayerConfig.spawnGrow(i))
                .build();
            this.addRenderableWidget(growBox);
            this.spawnGrowBoxes.add(growBox);

            y += ROW_HEIGHT;
        }

        this.addFooterButtons(this.height - 24, false);
    }

    /** Reads the spawn count straight from the config (used when building the rows page). */
    private int parseSpawnCountFromConfig() {
        final Integer value = AIPlayerConfig.DEFAULT_SPAWN_COUNT.get();
        return value == null ? 0 : value;
    }

    /**
     * Adds the two footer buttons (a page-switch button on the left, Done on the right), centered
     * at the bottom. On pages 0 and 1 the left button is "Next Page »"; on the last page (2) it's
     * "« Back". Switching pages saves the current page's values first.
     */
    private void addFooterButtons(final int y, final boolean showNext) {
        final int buttonWidth = 120;
        final int gap = 8;
        final int totalWidth = buttonWidth * 2 + gap;
        final int startX = this.width / 2 - totalWidth / 2;

        if (showNext) {
            // Move to the next page (page + 1).
            this.addRenderableWidget(Button.builder(Component.literal("Next Page »"), button -> {
                    this.saveCurrentPageValues();
                    this.page = Math.min(this.page + 1, 2);
                    this.clearWidgets();
                    this.init();
                })
                .bounds(startX, y, buttonWidth, 18)
                .build());
        } else {
            // Move back one page (page - 1).
            this.addRenderableWidget(Button.builder(Component.literal("« Back"), button -> {
                    this.saveCurrentPageValues();
                    this.page = Math.max(this.page - 1, 0);
                    this.clearWidgets();
                    this.init();
                })
                .bounds(startX, y, buttonWidth, 18)
                .build());
        }

        this.addRenderableWidget(Button.builder(Component.literal("Done"), button -> this.saveAndClose())
            .bounds(startX + buttonWidth + gap, y, buttonWidth, 18)
            .build());
    }

    /** Adds a green section header and returns the y for the next row. */
    private int section(final String title, final int tableX, final int y) {
        this.addRenderableWidget(new StringWidget(tableX, y, LABEL_WIDTH + FIELD_WIDTH, 9,
            Component.literal(title).withStyle(Style.EMPTY.withColor(SECTION_COLOR).withBold(true)), this.font));
        return y + 11;
    }

    /**
     * Adds one field row: a label in the left column and a text box in the right column. Returns
     * the y for the next row.
     */
    private int row(final String label, final int labelX, final int y, final String value,
                    final java.util.function.Consumer<EditBox> capture, final int fieldX) {
        this.addRenderableWidget(new StringWidget(labelX, y + 3, LABEL_WIDTH, 9,
            Component.literal(label).withStyle(Style.EMPTY.withColor(LABEL_COLOR)), this.font));

        final EditBox box = new EditBox(this.font, fieldX, y, FIELD_WIDTH, FIELD_HEIGHT, Component.literal(label));
        // The default max length is 32 chars, which truncates long values like server URLs. Allow
        // plenty of room so nothing gets cut off.
        box.setMaxLength(512);
        box.setValue(value == null ? "" : value);
        this.addRenderableWidget(box);
        capture.accept(box);

        return y + ROW_HEIGHT;
    }

    @Override
    public void extractRenderState(final GuiGraphicsExtractor graphics) {
        super.extractRenderState(graphics);
        final String title = switch (page) {
            case 0 -> "AI Player Settings";
            case 1 -> "AI Player — Spawn Count";
            default -> "AI Player — Default AI Players";
        };
        graphics.centeredText(this.font, Component.literal(title), this.width / 2, 12, 0xFFFFFF);
    }

    /** Clamps a spawn count into the valid 0-8 range. */
    private static int clampSpawnCount(final int value) {
        return Math.max(0, Math.min(MAX_SPAWN_ROWS, value));
    }

    /**
     * Writes the widgets of the CURRENT page into the Forge config (without saving to disk yet).
     * Called when switching pages so values aren't lost, and by {@link #saveAndClose()}.
     */
    private void saveCurrentPageValues() {
        if (page == 0) {
            if (this.baseUrlBox != null) {
                AIPlayerConfig.BASE_URL.set(this.baseUrlBox.getValue());
            }
            if (this.apiKeyBox != null) {
                AIPlayerConfig.API_KEY.set(this.apiKeyBox.getValue());
            }
            if (this.modelBox != null) {
                AIPlayerConfig.MODEL.set(this.modelBox.getValue());
            }
            setInt(AIPlayerConfig.SLEEP_THRESHOLD, this.sleepThresholdBox, 1, 100);
            setInt(AIPlayerConfig.MAX_TOKENS, this.maxTokensBox, 1, 32768);
            setInt(AIPlayerConfig.REQUEST_TIMEOUT_SECONDS, this.requestTimeoutBox, 15, 600);
            setInt(AIPlayerConfig.PARALLEL_LLM, this.parallelLlmBox, 1, 16);
            setInt(AIPlayerConfig.CONTEXT_WINDOW, this.contextWindowBox, 0, 100000000);
            if (this.speechBubblesBox != null) {
                AIPlayerConfig.SPEECH_BUBBLES.set(this.speechBubblesBox.selected());
            }
            if (this.debugTicksBox != null) {
                AIPlayerConfig.DEBUG_TICKS.set(this.debugTicksBox.selected());
            }
            if (this.groupHuddleBox != null) {
                AIPlayerConfig.GROUP_HUDDLE.set(this.groupHuddleBox.selected());
            }
            setInt(AIPlayerConfig.TURN_PACING_TICKS, this.turnPacingBox, 10, 400);
        } else if (page == 1) {
            // Spawn-count page: just persist the count.
            AIPlayerConfig.DEFAULT_SPAWN_COUNT.set(clampSpawnCount(parseSpawnCount()));
        } else {
            // Spawn-rows page: persist the per-player names / random / grow flags.
            final int count = clampSpawnCount(parseSpawnCountFromConfig());
            final List<String> names = new ArrayList<>();
            final List<Boolean> randoms = new ArrayList<>();
            final List<Boolean> grows = new ArrayList<>();
            for (int i = 0; i < count && i < MAX_SPAWN_ROWS; i++) {
                names.add(this.spawnNameBoxes.get(i).getValue());
                randoms.add(this.spawnRandomBoxes.get(i).selected());
                grows.add(this.spawnGrowBoxes.get(i).selected());
            }
            AIPlayerConfig.DEFAULT_SPAWN_NAMES.set(names);
            AIPlayerConfig.DEFAULT_SPAWN_RANDOM_NAMES.set(randoms);
            AIPlayerConfig.DEFAULT_SPAWN_GROW.set(grows);
        }
    }

    /** Parses the spawn-count box, defaulting to 0 when blank/invalid. */
    private int parseSpawnCount() {
        if (this.spawnCountBox == null) {
            return 0;
        }
        try {
            return Integer.parseInt(this.spawnCountBox.getValue().trim());
        } catch (final NumberFormatException e) {
            return 0;
        }
    }

    /** Writes the widget values into the Forge config, saves it, syncs the runtime, and closes. */
    private void saveAndClose() {
        this.saveCurrentPageValues();

        AIPlayerConfig.SPEC.save();
        // Apply immediately when a world is loaded, so the user doesn't have to restart.
        NpcManager.resyncRuntimeConfig();
        this.minecraft.gui.setScreen(this.parent);
    }

    /** Parses the box as an int in [min, max]; keeps the previous value if the input is invalid. */
    private static void setInt(final net.minecraftforge.common.ForgeConfigSpec.ConfigValue<Integer> value,
                               final EditBox box, final int min, final int max) {
        if (box == null) {
            return;
        }
        try {
            final int parsed = Integer.parseInt(box.getValue().trim());
            value.set(Math.max(min, Math.min(max, parsed)));
        } catch (final NumberFormatException ignored) {
            // Leave the previous value if the input isn't a valid number.
        }
    }

    @Override
    public void onClose() {
        this.saveAndClose();
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}