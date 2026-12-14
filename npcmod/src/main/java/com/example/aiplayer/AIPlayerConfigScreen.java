package com.example.aiplayer;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Checkbox;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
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
 * <p>Layout: each field's label is drawn directly ABOVE its input box (so nothing is cut off or
 * overlapping), grouped under green section headers. The context-window field shows a live
 * annotation of the value auto-detected from the LLM server, so a "0" clearly reads as "auto".</p>
 */
@OnlyIn(Dist.CLIENT)
public final class AIPlayerConfigScreen extends Screen {
    private static final int FIELD_WIDTH = 260;
    private static final int FIELD_HEIGHT = 20;
    private static final int LABEL_GAP = 11; // vertical space between a label and its field
    private static final int ROW_GAP = 24; // vertical space between one field and the next label
    private static final int SECTION_GAP = 8; // extra space before a section header

    private final Screen parent;

    // Collected during init(), drawn in extractRenderState().
    private final List<String> labels = new ArrayList<>();
    private final List<Integer> labelYs = new ArrayList<>();
    private final List<String> sections = new ArrayList<>();
    private final List<Integer> sectionYs = new ArrayList<>();
    private final List<Integer> sectionXs = new ArrayList<>();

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
        final int fieldX = this.width / 2 - FIELD_WIDTH / 2;
        int y = 34;

        y = this.section("Connection", fieldX, y);
        this.baseUrlBox = this.field("Server URL", fieldX, y, AIPlayerConfig.BASE_URL.get());
        y += ROW_GAP;
        this.apiKeyBox = this.field("API Key", fieldX, y, AIPlayerConfig.API_KEY.get());
        y += ROW_GAP;
        this.modelBox = this.field("Model", fieldX, y, AIPlayerConfig.MODEL.get());
        y += ROW_GAP + SECTION_GAP;

        y = this.section("Behavior", fieldX, y);
        this.sleepThresholdBox = this.field("Sleep threshold (%) — when to compact", fieldX, y, String.valueOf(AIPlayerConfig.SLEEP_THRESHOLD.get()));
        y += ROW_GAP;
        this.maxTokensBox = this.field("Max tokens per step", fieldX, y, String.valueOf(AIPlayerConfig.MAX_TOKENS.get()));
        y += ROW_GAP;
        this.parallelLlmBox = this.field("Parallel LLM (1-16)", fieldX, y, String.valueOf(AIPlayerConfig.PARALLEL_LLM.get()));
        y += ROW_GAP;
        this.contextWindowBox = this.field("Context window (0 = auto-detect)", fieldX, y, String.valueOf(AIPlayerConfig.CONTEXT_WINDOW.get()));
        y += ROW_GAP + SECTION_GAP;

        y = this.section("Debug", fieldX, y);
        this.speechBubblesBox = Checkbox.builder(Component.literal("Show speech in bubbles above heads (not chat)"), this.font)
            .pos(fieldX, y)
            .selected(AIPlayerConfig.SPEECH_BUBBLES.get())
            .build();
        this.addRenderableWidget(this.speechBubblesBox);
        y += 22;

        this.debugTicksBox = Checkbox.builder(Component.literal("Announce AI cycles in chat (debug)"), this.font)
            .pos(fieldX, y)
            .selected(AIPlayerConfig.DEBUG_TICKS.get())
            .build();
        this.addRenderableWidget(this.debugTicksBox);
        y += 26;

        this.addRenderableWidget(Button.builder(Component.literal("Done"), button -> this.saveAndClose())
            .bounds(this.width / 2 - 100, y, 200, 20)
            .build());
    }

    /** Records a section header and returns the y for the first field beneath it. */
    private int section(final String title, final int fieldX, final int y) {
        this.sections.add(title);
        this.sectionYs.add(y);
        this.sectionXs.add(fieldX);
        return y + 13; // header text height + a small gap
    }

    /** Records a label above a text box and registers the box. Returns the box. */
    private EditBox field(final String label, final int fieldX, final int y, final String value) {
        this.labels.add(label);
        this.labelYs.add(y);
        final EditBox box = new EditBox(this.font, fieldX, y + LABEL_GAP, FIELD_WIDTH, FIELD_HEIGHT, Component.literal(label));
        box.setValue(value == null ? "" : value);
        this.addRenderableWidget(box);
        return box;
    }

    @Override
    public void extractRenderState(final GuiGraphicsExtractor graphics) {
        super.extractRenderState(graphics);
        graphics.centeredText(this.font, this.title, this.width / 2, 12, 0xFFFFFF);

        // Section headers (green).
        for (int i = 0; i < this.sections.size(); i++) {
            graphics.text(this.font, this.sections.get(i), this.sectionXs.get(i), this.sectionYs.get(i), 0x55FF55);
        }
        // Field labels (grey), drawn above each box.
        for (int i = 0; i < this.labels.size(); i++) {
            graphics.text(this.font, this.labels.get(i), this.width / 2 - FIELD_WIDTH / 2, this.labelYs.get(i), 0xA0A0A0);
        }

        // Live annotation for the context-window field: show the detected value so "0" reads as
        // "auto" rather than "unset".
        final int detected = NpcAgent.getDetectedContextWindow();
        if (detected > 0 && this.contextWindowBox != null) {
            final int annY = this.contextWindowBox.getY() + FIELD_HEIGHT + 2;
            graphics.text(this.font, "detected from server: " + detected + " tokens",
                this.contextWindowBox.getX(), annY, 0x55FFFF);
        }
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