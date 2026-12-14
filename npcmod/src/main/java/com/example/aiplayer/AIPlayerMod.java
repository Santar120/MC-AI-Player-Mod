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

        NpcManager.register(context);
        LOGGER.info("AI Player mod loaded");
    }
}