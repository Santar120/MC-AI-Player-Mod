package com.example.aiplayer.network;

import com.example.aiplayer.client.NpcSpeechBubbles;
import com.example.aiplayer.client.NpcSpectatorOverlay;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Client-side entry point for NPC speech packets. Forwards each received message to the overhead
 * speech-bubble renderer. Kept separate from {@link NpcSpeechPacket} so the packet class stays
 * side-neutral (it's registered on both server and client) while the rendering hand-off is
 * clearly client-only.
 */
@OnlyIn(Dist.CLIENT)
public final class NpcClient {
    private static final Logger LOGGER = LoggerFactory.getLogger(NpcClient.class);

    private NpcClient() {}

    /** Called on the client main thread when an NPC speech packet arrives. */
    public static void onSpeech(final java.util.UUID entityId, final String message) {
        NpcSpeechBubbles.onSpeech(entityId, message);
    }

    /** Called on the client main thread when a spectator trace packet arrives. */
    public static void onTrace(final java.util.UUID entityId, final String name, final String type,
                               final String details, final boolean active) {
        NpcSpectatorOverlay.onTrace(entityId, name, type, details, active);
    }
}