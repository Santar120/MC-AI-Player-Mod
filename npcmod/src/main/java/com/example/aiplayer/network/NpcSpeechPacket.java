package com.example.aiplayer.network;

import java.util.UUID;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraftforge.network.ChannelBuilder;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.SimpleChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Network channel for NPC speech. When an AI Player "says" something (the say tool), the server
 * sends this packet to nearby players so the client can render an overhead speech bubble instead
 * of (or in addition to) spamming chat.
 *
 * <p>Registered once during mod construction. The client-side handler lives in
 * {@code NpcClient}, which forwards the message to {@code NpcSpeechBubbles}.</p>
 */
public final class NpcSpeechPacket {
    private static final Logger LOGGER = LoggerFactory.getLogger(NpcSpeechPacket.class);
    public static final String CHANNEL_NAME = "aiplayer";

    /** The payload: which NPC spoke, and what it said. */
    public record Speech(UUID entityId, String message) {}

    private static SimpleChannel channel;

    private NpcSpeechPacket() {}

    /** Registers the channel (server and client). Call once during mod construction. */
    public static void register() {
        if (channel != null) {
            return;
        }
        channel = ChannelBuilder.named(CHANNEL_NAME)
            .networkProtocolVersion(1)
            .simpleChannel();

        // Server -> client: an NPC spoke.
        channel.messageBuilder(Speech.class, 0)
            .direction(PacketFlow.CLIENTBOUND)
            .encoder((speech, buf) -> {
                buf.writeUUID(speech.entityId());
                buf.writeUtf(speech.message(), 32767);
            })
            .decoder(buf -> new Speech(buf.readUUID(), buf.readUtf(32767)))
            // consumerMainThread runs the handler on the client main thread (it enqueues the work
            // and marks the packet handled), so we can touch game state directly.
            .consumerMainThread((speech, context) -> NpcClient.onSpeech(speech.entityId(), speech.message()))
            .add();

        NpcTracePacket.register(channel);
        LOGGER.info("AI Player speech channel registered");
    }

    /** Sends a speech packet to all players tracking the given entity. */
    public static void sendToTrackers(final net.minecraft.world.entity.Entity entity, final String message) {
        if (channel == null) {
            return;
        }
        try {
            channel.send(new Speech(entity.getUUID(), message), PacketDistributor.TRACKING_ENTITY_AND_SELF.with(entity));
        } catch (final RuntimeException e) {
            LOGGER.warn("Failed to send speech packet: {}", e.getMessage());
        }
    }
}