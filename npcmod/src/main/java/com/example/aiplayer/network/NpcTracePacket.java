package com.example.aiplayer.network;

import com.example.aiplayer.NpcAgent;
import com.example.aiplayer.NpcToolRegistry;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.decoration.Mannequin;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.SimpleChannel;

/** Streams a selected NPC's passive context and action trace to its spectating player. */
public final class NpcTracePacket {
    private static final int MAX_DETAIL_LENGTH = 6000;
    private static final Map<UUID, Spectating> SPECTATORS = new ConcurrentHashMap<>();
    private static SimpleChannel channel;

    public record Trace(UUID npcId, String name, String type, String details, boolean active) {}

    private record Origin(ServerLevel level, double x, double y, double z, float yaw, float pitch) {}

    private record Spectating(UUID npcId, Origin origin, String state, String mission, String observation) {
        private Spectating withSnapshot(final String type, final String details) {
            return new Spectating(npcId, origin,
                "STATE".equals(type) ? details : state,
                "MISSION".equals(type) ? details : mission,
                "OBSERVATION".equals(type) ? details : observation);
        }
    }

    private NpcTracePacket() {}

    static void register(final SimpleChannel networkChannel) {
        channel = networkChannel;
        channel.messageBuilder(Trace.class, 1)
            .direction(PacketFlow.CLIENTBOUND)
            .encoder((trace, buf) -> {
                buf.writeUUID(trace.npcId());
                buf.writeUtf(trace.name(), 256);
                buf.writeUtf(trace.type(), 64);
                buf.writeUtf(trace.details(), MAX_DETAIL_LENGTH);
                buf.writeBoolean(trace.active());
            })
            .decoder(buf -> new Trace(buf.readUUID(), buf.readUtf(256), buf.readUtf(64),
                buf.readUtf(MAX_DETAIL_LENGTH), buf.readBoolean()))
            .consumerMainThread((trace, context) ->
                NpcClient.onTrace(trace.npcId(), trace.name(), trace.type(), trace.details(), trace.active()))
            .add();

        net.minecraftforge.event.entity.player.PlayerEvent.PlayerLoggedOutEvent.BUS.addListener(event -> {
            if (event.getEntity() instanceof ServerPlayer player) {
                stopSpectating(player);
            }
        });
        net.minecraftforge.event.server.ServerStoppingEvent.BUS.addListener(event -> {
            for (final ServerPlayer player : event.getServer().getPlayerList().getPlayers()) {
                stopSpectating(player);
            }
        });
        TickEvent.ServerTickEvent.Post.BUS.addListener(event -> {
            if (event.server().getTickCount() % 100 == 0) {
                refreshSpectators(event.server());
            }
        });
    }

    public static void startSpectating(final ServerPlayer player, final Mannequin npc) {
        final Spectating existing = SPECTATORS.get(player.getUUID());
        final Origin origin = existing != null ? existing.origin()
            : new Origin((ServerLevel) player.level(), player.getX(), player.getY(), player.getZ(),
                player.getYRot(), player.getXRot());
        final String state = NpcAgent.describeTraceState(npc);
        final String mission = buildMission(npc);
        final String observation = observe(npc);
        SPECTATORS.put(player.getUUID(), new Spectating(npc.getUUID(), origin, state, mission, observation));

        player.setCamera(npc);
        send(player, npc, "START", "", true);
        send(player, npc, "STATE", state, true);
        send(player, npc, "MISSION", mission, true);
        send(player, npc, "OBSERVATION", observation, true);
    }

    public static void stopSpectating(final ServerPlayer player) {
        final Spectating session = SPECTATORS.remove(player.getUUID());
        if (session == null) {
            return;
        }

        player.setCamera(player);
        final Origin origin = session.origin();
        if (origin.level().getServer() != null) {
            player.teleportTo(origin.level(), origin.x(), origin.y(), origin.z(), Set.of(),
                origin.yaw(), origin.pitch(), false);
        }
        if (channel != null) {
            channel.send(new Trace(session.npcId(), "", "STOP", "", false),
                PacketDistributor.PLAYER.with(player));
        }
    }

    public static void stopSpectatorsOf(final MinecraftServer server, final UUID npcId) {
        for (final Map.Entry<UUID, Spectating> entry : SPECTATORS.entrySet()) {
            if (!entry.getValue().npcId().equals(npcId)) {
                continue;
            }
            final ServerPlayer viewer = server.getPlayerList().getPlayer(entry.getKey());
            if (viewer != null) {
                stopSpectating(viewer);
            } else {
                SPECTATORS.remove(entry.getKey(), entry.getValue());
            }
        }
    }

    private static void refreshSpectators(final MinecraftServer server) {
        for (final Map.Entry<UUID, Spectating> entry : SPECTATORS.entrySet()) {
            final ServerPlayer viewer = server.getPlayerList().getPlayer(entry.getKey());
            if (viewer == null) {
                SPECTATORS.remove(entry.getKey(), entry.getValue());
                continue;
            }
            Mannequin npc = null;
            for (final ServerLevel level : server.getAllLevels()) {
                final net.minecraft.world.entity.Entity entity = level.getEntity(entry.getValue().npcId());
                if (entity instanceof Mannequin mannequin) {
                    npc = mannequin;
                    break;
                }
            }
            if (npc == null || !npc.isAlive()) {
                stopSpectating(viewer);
                continue;
            }
            final Spectating session = entry.getValue();
            final String state = NpcAgent.describeTraceState(npc);
            final String mission = buildMission(npc);
            final String observation = observe(npc);
            if (!state.equals(session.state())) {
                send(viewer, npc, "STATE", state, true);
            }
            if (!mission.equals(session.mission())) {
                send(viewer, npc, "MISSION", mission, true);
            }
            if (!observation.equals(session.observation())) {
                send(viewer, npc, "OBSERVATION", observation, true);
            }
            SPECTATORS.replace(entry.getKey(), session,
                new Spectating(session.npcId(), session.origin(), state, mission, observation));
        }
    }

    public static void publish(final MinecraftServer server, final UUID npcId, final String npcName,
                               final String type, final String details) {
        if (channel == null || SPECTATORS.values().stream().noneMatch(session -> session.npcId().equals(npcId))) {
            return;
        }
        final Runnable sendUpdates = () -> {
            for (final Map.Entry<UUID, Spectating> entry : SPECTATORS.entrySet()) {
                if (!entry.getValue().npcId().equals(npcId)) {
                    continue;
                }
                final ServerPlayer viewer = server.getPlayerList().getPlayer(entry.getKey());
                if (viewer != null) {
                    if ("STATE".equals(type) || "MISSION".equals(type) || "OBSERVATION".equals(type)) {
                        SPECTATORS.replace(entry.getKey(), entry.getValue(),
                            entry.getValue().withSnapshot(type, details));
                    }
                    send(viewer, npcId, npcName, type, details, true);
                }
            }
        };
        if (server.isSameThread()) {
            sendUpdates.run();
        } else {
            server.execute(sendUpdates);
        }
    }

    private static void send(final ServerPlayer player, final Mannequin npc, final String type,
                             final String details, final boolean active) {
        send(player, npc.getUUID(), npc.getCustomName() == null ? "AI Player" : npc.getCustomName().getString(),
            type, details, active);
    }

    private static void send(final ServerPlayer player, final UUID npcId, final String name,
                             final String type, final String details, final boolean active) {
        if (channel != null) {
            final String boundedName = name == null ? "AI Player" : name.substring(0, Math.min(name.length(), 256));
            final String boundedDetails = details == null ? "" : details.substring(0, Math.min(details.length(), MAX_DETAIL_LENGTH));
            final String boundedType = type.substring(0, Math.min(type.length(), 64));
            channel.send(new Trace(npcId, boundedName, boundedType, boundedDetails, active),
                PacketDistributor.PLAYER.with(player));
        }
    }

    private static String buildMission(final Mannequin npc) {
        return NpcAgent.describeTraceMission(npc.level().getServer(), npc);
    }

    private static String observe(final Mannequin npc) {
        final MinecraftServer server = npc.level().getServer();
        if (server == null) {
            return "World unavailable.";
        }
        return new NpcToolRegistry(server, npc).execute("perceive", "{}");
    }
}
