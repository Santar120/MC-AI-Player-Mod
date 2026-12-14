package com.example.aiplayer;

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
 * <p>Editing a field and clicking Done writes the values into the Forge config
 * ({@code aiplayer-settings.toml}) and immediately syncs them into the runtime
 * {@link NpcConfig} JSON (when a world is loaded), so changes take effect without a restart.</p>
 *
 * <p>Layout: a two-column table — each field's label is a {@link StringWidget} in the LEFT column,
 * its input box in the RIGHT column, one row per field. This is compact (fits on screen without
 * scrolling) and keeps labels clearly next to what they describe. Labels are real widgets so they
 * render reliably.</p>
 */
@OnlyIn(Dist.CLIENT)
public final class AIPlayerConfigScreen extends Screen {
    private static final int ROW_HEIGHT = 20; // vertical space per field row
    private static final int LABEL_WIDTH = 150; // left column width
    private static final int FIELD_WIDTH = 170; // right column width
    private static final int FIELD_HEIGHT = 16;
    private static final int COL_GAP = 8; // gap between label column and field column

    private static final int LABEL_COLOR = 0xC0C0C0; // light grey
    private static final int SECTION_COLOR = 0x55FF55; // green
    private static final int ANNOTATION_COLOR = 0x55FFFF; // cyan

    private final Screen parent;

    private EditBox baseUrlBox;
    private EditBox apiKeyBox;
    private EditBox modelBox;
    private EditBox sleepThresholdBox;
    private EditBox maxTokensBox;
    private EditBox parallelLlmBox;
    private EditBox contextWindowBox;
    private Checkbox speechBubblesBox;
    private Checkbox debugTicksBox;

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

        int y = 24;

        y = this.section("Connection", tableX, y);
        y = this.row("Server URL", labelX, y, AIPlayerConfig.BASE_URL.get(), box -> this.baseUrlBox = box, fieldX);
        y = this.row("API Key", labelX, y, AIPlayerConfig.API_KEY.get(), box -> this.apiKeyBox = box, fieldX);
        y = this.row("Model", labelX, y, AIPlayerConfig.MODEL.get(), box -> this.modelBox = box, fieldX);

        y = this.section("Behavior", tableX, y);
        y = this.row("Sleep threshold (%)", labelX, y, String.valueOf(AIPlayerConfig.SLEEP_THRESHOLD.get()), box -> this.sleepThresholdBox = box, fieldX);
        y = this.row("Max tokens / step", labelX, y, String.valueOf(AIPlayerConfig.MAX_TOKENS.get()), box -> this.maxTokensBox = box, fieldX);
        y = this.row("Parallel LLM (1-16)", labelX, y, String.valueOf(AIPlayerConfig.PARALLEL_LLM.get()), box -> this.parallelLlmBox = box, fieldX);
        y = this.row("Context window (0=auto)", labelX, y, String.valueOf(AIPlayerConfig.CONTEXT_WINDOW.get()), box -> this.contextWindowBox = box, fieldX);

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

        this.addRenderableWidget(Button.builder(Component.literal("Done"), button -> this.saveAndClose())
            .bounds(this.width / 2 - 90, y, 180, 18)
            .build());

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
        graphics.centeredText(this.font, this.title, this.width / 2, 12, 0xFFFFFF);
    }

    /** Writes the widget values into the Forge config, saves it, syncs the runtime, and closes. */
    private void saveAndClose() {
        AIPlayerConfig.BASE_URL.set(this.baseUrlBox.getValue());
        AIPlayerConfig.API_KEY.set(this.apiKeyBox.getValue());
        AIPlayerConfig.MODEL.set(this.modelBox.getValue());
        setInt(AIPlayerConfig.SLEEP_THRESHOLD, this.sleepThresholdBox, 1, 100);
        setInt(AIPlayerConfig.MAX_TOKENS, this.maxTokensBox, 1, 32768);
        setInt(AIPlayerConfig.PARALLEL_LLM, this.parallelLlmBox, 1, 16);
        setInt(AIPlayerConfig.CONTEXT_WINDOW, this.contextWindowBox, 0, 100000000);
        AIPlayerConfig.SPEECH_BUBBLES.set(this.speechBubblesBox.selected());
        AIPlayerConfig.DEBUG_TICKS.set(this.debugTicksBox.selected());

        AIPlayerConfig.SPEC.save();
        // Apply immediately when a world is loaded, so the user doesn't have to restart.
        NpcManager.resyncRuntimeConfig();
        this.minecraft.gui.setScreen(this.parent);
    }

    /** Parses the box as an int in [min, max]; keeps the previous value if the input is invalid. */
    private static void setInt(final net.minecraftforge.common.ForgeConfigSpec.ConfigValue<Integer> value,
                               final EditBox box, final int min, final int max) {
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