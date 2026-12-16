package com.example.aiplayer;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.decoration.Mannequin;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

/** Runtime-only, sparse memory of confirmed cells seen by each NPC's local walk grid. */
public final class NpcSpatialMemory {
    public static final int RADIUS_CHUNKS = 8;
    private static final int MAX_CELLS_PER_NPC = 32_768;

    public enum CellKind {
        SURFACE,
        OBSTACLE,
        WATER,
        LAVA
    }

    public record Cell(String blockId, CellKind kind, long observedTick) {}

    public record LocatedCell(BlockPos pos, Cell cell) {}

    private static final class NpcMap {
        private final String dimension;
        private final LinkedHashMap<Long, Cell> cells = new LinkedHashMap<>();

        private NpcMap(final String dimension) {
            this.dimension = dimension;
        }
    }

    private static final Map<UUID, NpcMap> MAPS = new HashMap<>();

    private NpcSpatialMemory() {}

    /** Stores this scan, merges maps with AI Players in the same chunk, and prunes distant cells. */
    public static void observe(final MinecraftServer server, final Mannequin npc,
                               final Map<BlockPos, Cell> observedCells) {
        final Level level = npc.level();
        final String dimension = level.dimension().identifier().toString();
        final NpcMap ownMap = getMap(npc.getUUID(), dimension);
        addObservedCells(ownMap, observedCells, server.getTickCount());
        prune(ownMap, npc.blockPosition());

        final ChunkPos chunk = ChunkPos.containing(npc.blockPosition());
        final double minX = chunk.getMinBlockX();
        final double minZ = chunk.getMinBlockZ();
        final AABB chunkBounds = new AABB(minX, -4096.0D, minZ,
            minX + 16.0D, 4096.0D, minZ + 16.0D);
        final List<Mannequin> participants = new ArrayList<>(
            level.getEntitiesOfClass(Mannequin.class, chunkBounds, NpcData::isNpcEntity));
        if (!participants.contains(npc)) {
            participants.add(npc);
        }
        if (participants.size() < 2) {
            return;
        }

        final Map<Mannequin, NpcMap> participantMaps = new LinkedHashMap<>();
        final LinkedHashMap<Long, Cell> sharedCells = new LinkedHashMap<>();
        for (final Mannequin participant : participants) {
            final NpcMap participantMap = getMap(participant.getUUID(), dimension);
            prune(participantMap, participant.blockPosition());
            participantMaps.put(participant, participantMap);
            for (final Map.Entry<Long, Cell> entry : participantMap.cells.entrySet()) {
                mergeNewest(sharedCells, entry.getKey(), entry.getValue());
            }
        }

        for (final Map.Entry<Mannequin, NpcMap> entry : participantMaps.entrySet()) {
            final NpcMap participantMap = entry.getValue();
            participantMap.cells.clear();
            participantMap.cells.putAll(sharedCells);
            prune(participantMap, entry.getKey().blockPosition());
        }
    }

    /**
     * Records a single block change (place/mine) so the remembered lattice does not keep stale
     * surface info. Inspects the new state at {@code pos}: water/lava become WATER/LAVA cells, a
     * solid block with air above becomes a SURFACE cell, any other solid becomes an OBSTACLE cell,
     * and air removes any stale cell at that position.
     */
    public static void recordBlockChange(final MinecraftServer server, final Mannequin npc,
                                         final BlockPos pos) {
        final Level level = npc.level();
        final NpcMap map = getMap(npc.getUUID(), level.dimension().identifier().toString());
        final long key = pos.asLong();
        final BlockState state = level.getBlockState(pos);
        final long tick = server.getTickCount();

        if (state.isAir()) {
            map.cells.remove(key);
            return;
        }
        final String blockId = net.minecraft.core.registries.BuiltInRegistries.BLOCK
            .getKey(state.getBlock()).toString();
        if (state.getFluidState().is(net.minecraft.tags.FluidTags.LAVA)) {
            map.cells.put(key, new Cell(blockId, CellKind.LAVA, tick));
        } else if (state.getFluidState().is(net.minecraft.tags.FluidTags.WATER)) {
            map.cells.put(key, new Cell(blockId, CellKind.WATER, tick));
        } else if (state.getCollisionShape(level, pos).isEmpty()) {
            map.cells.remove(key);
        } else if (level.getBlockState(pos.above()).getCollisionShape(level, pos.above()).isEmpty()) {
            map.cells.put(key, new Cell(blockId, CellKind.SURFACE, tick));
        } else {
            map.cells.put(key, new Cell(blockId, CellKind.OBSTACLE, tick));
        }
        prune(map, npc.blockPosition());
    }

    /** Returns the nearest cached cells within a 3D radius, for perception and the spectator. */
    public static List<LocatedCell> nearby(final UUID npcId, final String dimension,
                                          final BlockPos center, final int radius, final int limit) {
        final NpcMap map = MAPS.get(npcId);
        if (map == null || !map.dimension.equals(dimension)) {
            return List.of();
        }
        final double maxDistanceSqr = (double) radius * radius;
        return map.cells.entrySet().stream()
            .map(entry -> new LocatedCell(BlockPos.of(entry.getKey()), entry.getValue()))
            .filter(cell -> cell.pos().distSqr(center) <= maxDistanceSqr)
            .sorted(java.util.Comparator.comparingDouble(cell -> cell.pos().distSqr(center)))
            .limit(limit)
            .toList();
    }

    public static int cellCount(final UUID npcId, final String dimension) {
        final NpcMap map = MAPS.get(npcId);
        return map == null || !map.dimension.equals(dimension) ? 0 : map.cells.size();
    }

    public static int countWithin(final UUID npcId, final String dimension,
                                  final BlockPos center, final int radius) {
        final NpcMap map = MAPS.get(npcId);
        if (map == null || !map.dimension.equals(dimension)) {
            return 0;
        }
        final double maxDistanceSqr = (double) radius * radius;
        int count = 0;
        for (final long key : map.cells.keySet()) {
            if (BlockPos.of(key).distSqr(center) <= maxDistanceSqr) {
                count++;
            }
        }
        return count;
    }

    public static void clear() {
        MAPS.clear();
    }

    public static void clear(final UUID npcId) {
        MAPS.remove(npcId);
    }

    private static NpcMap getMap(final UUID npcId, final String dimension) {
        final NpcMap existing = MAPS.get(npcId);
        if (existing != null && existing.dimension.equals(dimension)) {
            return existing;
        }
        final NpcMap replacement = new NpcMap(dimension);
        MAPS.put(npcId, replacement);
        return replacement;
    }

    private static void addObservedCells(final NpcMap map, final Map<BlockPos, Cell> cells,
                                         final long observedTick) {
        for (final Map.Entry<BlockPos, Cell> entry : cells.entrySet()) {
            final long key = entry.getKey().asLong();
            map.cells.remove(key);
            final Cell cell = entry.getValue();
            map.cells.put(key, new Cell(cell.blockId(), cell.kind(), observedTick));
        }
    }

    private static void mergeNewest(final LinkedHashMap<Long, Cell> target,
                                    final long key, final Cell candidate) {
        final Cell existing = target.get(key);
        if (existing == null || candidate.observedTick() >= existing.observedTick()) {
            target.remove(key);
            target.put(key, candidate);
        }
    }

    private static void prune(final NpcMap map, final BlockPos center) {
        final int centerChunkX = center.getX() >> 4;
        final int centerChunkZ = center.getZ() >> 4;
        map.cells.entrySet().removeIf(entry -> {
            final BlockPos pos = BlockPos.of(entry.getKey());
            return Math.abs((pos.getX() >> 4) - centerChunkX) > RADIUS_CHUNKS
                || Math.abs((pos.getZ() >> 4) - centerChunkZ) > RADIUS_CHUNKS;
        });
        while (map.cells.size() > MAX_CELLS_PER_NPC) {
            map.cells.remove(map.cells.keySet().iterator().next());
        }
    }
}
