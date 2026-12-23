package com.example.aiplayer.client;

import com.example.aiplayer.AIPlayerConfigScreen;
import net.minecraftforge.client.ConfigScreenHandler;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;

/**
 * Client-only initialization, isolated in its own class so the shared {@code AIPlayerMod}
 * constructor never references client classes (like {@code Screen}) in a way the dedicated-server
 * dist cleaner would reject. This class is ONLY loaded/invoked on the client side.
 */
public final class ClientModInit {
    private ClientModInit() {}

    /**
     * Registers the mod's config screen (the mods-screen Config button) and the client-side
     * renderers (speech bubbles, spectator overlay, NPC entity renderer). Must only be called on
     * the client.
     */
    public static void init(final FMLJavaModLoadingContext context) {
        // Forge 26.4 ships no built-in config screen: the mods-screen Config button only becomes
        // clickable when the mod registers a ConfigScreenFactory extension point (otherwise it
        // stays greyed out). Register our own settings screen.
        context.getContainer().registerExtensionPoint(
            ConfigScreenHandler.ConfigScreenFactory.class,
            () -> new ConfigScreenHandler.ConfigScreenFactory(modsScreen -> new AIPlayerConfigScreen(modsScreen))
        );

        // Overhead speech-bubble renderer for NPC speech.
        NpcSpeechBubbles.init();
        // Spectator/debug overlay.
        NpcSpectatorOverlay.init();
        // Entity renderer for the NPC (visible player-model body).
        NpcMobRenderer.init();
    }
}