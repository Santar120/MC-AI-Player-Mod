package com.example.aiplayer;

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
 */
@OnlyIn(Dist.CLIENT)
public final class AIPlayerConfigScreen extends Screen {
    private static final int ROW_HEIGHT = 24;
    private static final int FIELD_WIDTH = 180;
    private static final int LABEL_OFFSET = 190;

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
        final int fieldX = this.width / 2 - 20;
        int y = 40;

        this.baseUrlBox = this.addRow("Server URL", fieldX, y, AIPlayerConfig.BASE_URL.get());
        y += ROW_HEIGHT;
        this.apiKeyBox = this.addRow("API Key", fieldX, y, AIPlayerConfig.API_KEY.get());
        y += ROW_HEIGHT;
        this.modelBox = this.addRow("Model", fieldX, y, AIPlayerConfig.MODEL.get());
        y += ROW_HEIGHT;
        this.sleepThresholdBox = this.addRow("Sleep threshold (%)", fieldX, y, String.valueOf(AIPlayerConfig.SLEEP_THRESHOLD.get()));
        y += ROW_HEIGHT;
        this.maxTokensBox = this.addRow("Max tokens / step", fieldX, y, String.valueOf(AIPlayerConfig.MAX_TOKENS.get()));
        y += ROW_HEIGHT;
        this.parallelLlmBox = this.addRow("Parallel LLM (1-16)", fieldX, y, String.valueOf(AIPlayerConfig.PARALLEL_LLM.get()));
        y += ROW_HEIGHT;
        this.contextWindowBox = this.addRow("Context window (0=auto)", fieldX, y, String.valueOf(AIPlayerConfig.CONTEXT_WINDOW.get()));
        y += ROW_HEIGHT;

        this.speechBubblesBox = Checkbox.builder(Component.literal("Show speech in bubbles above heads (not chat)"), this.font)
            .pos(this.width / 2 - LABEL_OFFSET, y)
            .selected(AIPlayerConfig.SPEECH_BUBBLES.get())
            .build();
        this.addRenderableWidget(this.speechBubblesBox);
        y += ROW_HEIGHT;

        this.debugTicksBox = Checkbox.builder(Component.literal("Announce AI cycles in chat (debug)"), this.font)
            .pos(this.width / 2 - LABEL_OFFSET, y)
            .selected(AIPlayerConfig.DEBUG_TICKS.get())
            .build();
        this.addRenderableWidget(this.debugTicksBox);
        y += ROW_HEIGHT;

        this.addRenderableWidget(Button.builder(Component.literal("Done"), button -> this.saveAndClose())
            .bounds(this.width / 2 - 100, y + 6, 200, 20)
            .build());
    }

    /** Creates a label + text-box row and registers the box as a renderable widget. */
    private EditBox addRow(final String label, final int fieldX, final int y, final String value) {
        final EditBox box = new EditBox(this.font, fieldX, y, FIELD_WIDTH, 20, Component.literal(label));
        box.setValue(value == null ? "" : value);
        this.addRenderableWidget(box);
        return box;
    }

    @Override
    public void extractRenderState(final GuiGraphicsExtractor graphics) {
        super.extractRenderState(graphics);
        graphics.centeredText(this.font, this.title, this.width / 2, 16, 0xFFFFFF);
        final int labelX = this.width / 2 - LABEL_OFFSET;
        int y = 40 + 6;
        graphics.text(this.font, "Server URL", labelX, y, 0xA0A0A0);
        y += ROW_HEIGHT;
        graphics.text(this.font, "API Key", labelX, y, 0xA0A0A0);
        y += ROW_HEIGHT;
        graphics.text(this.font, "Model", labelX, y, 0xA0A0A0);
        y += ROW_HEIGHT;
        graphics.text(this.font, "Sleep threshold (%)", labelX, y, 0xA0A0A0);
        y += ROW_HEIGHT;
        graphics.text(this.font, "Max tokens / step", labelX, y, 0xA0A0A0);
        y += ROW_HEIGHT;
        graphics.text(this.font, "Parallel LLM (1-16)", labelX, y, 0xA0A0A0);
        y += ROW_HEIGHT;
        graphics.text(this.font, "Context window (0=auto)", labelX, y, 0xA0A0A0);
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