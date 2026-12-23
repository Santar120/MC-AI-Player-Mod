package com.example.aiplayer;

import com.mojang.logging.LogUtils;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import org.slf4j.Logger;

@Mod(AIPlayerMod.MODID)
public final class AIPlayerMod {
    public static final String MODID = "aiplayer";
    private static final Logger LOGGER = LogUtils.getLogger();

    public AIPlayerMod(final FMLJavaModLoadingContext context) {
        // Register the Forge config so it shows up in the in-game mod settings GUI (title screen →
        // Mods → AI Player → Config) and is editable there. The config is synced into the runtime
        // NpcConfig JSON on the first server tick (see NpcManager.onServerTick).
        AIPlayerConfig.register(context.getContainer());

        // Client-only setup (config screen + renderers). Isolated in ClientModInit so this shared
        // constructor never references client classes (e.g. Screen) that the dedicated-server dist
        // cleaner would reject. The dist check below is the only client reference here.
        if (net.minecraftforge.fml.loading.FMLEnvironment.dist == net.minecraftforge.api.distmarker.Dist.CLIENT) {
            com.example.aiplayer.client.ClientModInit.init(context);
        }

        // Network channel for NPC speech (server -> client bubbles). Registered on both sides.
        com.example.aiplayer.network.NpcSpeechPacket.register();

        NpcManager.register(context);
        LOGGER.info("AI Player mod loaded");
    }
}