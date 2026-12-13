package com.example.aiplayer;

import com.mojang.logging.LogUtils;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import org.slf4j.Logger;

@Mod(AIPlayerMod.MODID)
public final class AIPlayerMod {
    public static final String MODID = "aiplayer";
    private static final Logger LOGGER = LogUtils.getLogger();

    public AIPlayerMod(FMLJavaModLoadingContext context) {
        NpcManager.register(context);
        LOGGER.info("AI Player mod loaded");
    }
}