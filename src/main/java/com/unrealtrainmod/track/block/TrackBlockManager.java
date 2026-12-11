/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.track.block;

import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.entity.TrainEntity;
import com.unrealtrainmod.track.assembly.TrackAssemblyInstance;
import com.unrealtrainmod.track.assembly.TrackReservationManager;
import com.unrealtrainmod.track.TrackGraph;
import com.unrealtrainmod.track.TrackGraphException;
import com.unrealtrainmod.track.TrackSegment;
import com.unrealtrainmod.track.TrackSegmentChange;
import com.unrealtrainmod.track.geometry.TrackGeometry;
import com.unrealtrainmod.track.persistence.TrackSavedData;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.world.entity.player.Player;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.common.util.BlockSnapshot;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;

/** One runtime manager per server level; all operations run on the server thread. */
public final class TrackBlockManager {
    private static final Map<ServerLevel, TrackBlockManager> LEVELS = new IdentityHashMap<>();
    private final ServerLevel level;
    private final TrackGraph graph;
    private final Map<UUID, Map<BlockPos, Integer>> volumes;
    private final Map<BlockPos, Map<UUID, Integer>> owners = new HashMap<>();
    private final Map<UUID, Map<BlockPos, Integer>> prepared = new HashMap<>();
    private boolean updatingWorld;

    public static void register(IEventBus bus) {
        bus.addListener(TrackBlockManager::levelUnloaded);
        bus.addListener(TrackBlockManager::serverStopped);
    }

    public static TrackBlockManager get(ServerLevel level) {
        return LEVELS.computeIfAbsent(level, key -> new TrackBlockManager(key, TrackSavedData.get(key)));
    }

    public static boolean hasLoadedChunk(ServerLevel level, BlockPos pos) {
        int chunkX = SectionPos.blockToSectionCoord(pos.getX());
        int chunkZ = SectionPos.blockToSectionCoord(pos.getZ());
        var source = level.getChunkSource();
        return source.hasChunk(chunkX, chunkZ) && source.getChunkNow(chunkX, chunkZ) != null;
    }

    private static void levelUnloaded(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel level) LEVELS.remove(level);
    }

    private static void serverStopped(ServerStoppedEvent event) {
        LEVELS.clear();
    }

    private TrackBlockManager(ServerLevel level, TrackSavedData data) {
        this.level = level;
        this.graph = data.graph();
        this.volumes = data.volumes();
        volumes.forEach(this::index);
        graph.setSegmentValidator(this::prepare);
        graph.addSegmentListener(this::changed);
    }

    public TrackGraph graph() {
        return graph;
    }

    /** Snapshot of the cell's owners, sorted to resolve placement ties consistently. */
    public List<TrackSegment> segmentsAt(BlockPos pos) {
        Map<UUID, Integer> indexed = owners.get(pos);
        return indexed == null ? List.of() : indexed.keySet().stream().sorted().map(graph::segment).toList();
    }

    public boolean mayDismantle(Player player, List<UUID> segments) {
        for (UUID id : segments) {
            for (BlockPos pos : volumes.getOrDefault(id, Map.of()).keySet()) {
                if (!level.mayInteract(player, pos) || !player.mayUseItemAt(pos, Direction.UP, player.getMainHandItem())) return false;
            }
        }
        return true;
    }

    /** True only when every indexed owner of the cell connects to this node. */
    public boolean isNodeTrackBlock(BlockPos pos, UUID nodeId) {
        Map<UUID, Integer> indexed = owners.get(pos);
        if (indexed == null) return false;
        for (UUID id : indexed.keySet()) {
            TrackSegment segment = graph.segment(id);
            if (!segment.startNodeId().equals(nodeId) && !segment.endNodeId().equals(nodeId)) return false;
        }
        return true;
    }

    private void index(UUID id, Map<BlockPos, Integer> volume) {
        volume.forEach((pos, height) -> owners.computeIfAbsent(pos, ignored -> new HashMap<>()).put(id, height));
    }

    private void prepare(List<TrackSegment> segments) {
        var batch = prepareVolumes(segments);
        prepared.clear();
        prepared.putAll(batch);
    }

    /** Performs the same checks as commit without touching staged volumes or saved/world state. */
    public void validatePlacement(List<TrackSegment> segments) {
        prepareVolumes(segments);
    }

    public record RouteFootprint(List<Map<BlockPos, Integer>> volumes, Map<Integer, TrackGraphException.Reason> failures) {}

    /** Checks the physical pieces in route order so failures can be traced back to their draft spans. */
    public RouteFootprint checkRoute(List<TrackGeometry> pieces) {
        if (pieces.isEmpty()) return new RouteFootprint(List.of(), Map.of());
        var checked = new ArrayList<Map<BlockPos, Integer>>(pieces.size());
        var failures = new HashMap<Integer, TrackGraphException.Reason>();
        var cells = new HashSet<BlockPos>();
        var trains = new ArrayList<AABB>();
        for (var entity : level.getAllEntities()) {
            if (entity instanceof TrainEntity train && !train.isRemoved()
                    && (train.getRailAnchor() != null || train.hasInvalidAnchor())) {
                trains.add(TrackReservationManager.area(train));
            }
        }
        for (int i = 0; i < pieces.size(); i++) {
            if (cells.size() > TrackSavedData.MAX_VOLUME_BLOCKS) {
                checked.add(Map.of());
                failures.put(i, TrackGraphException.Reason.VOLUME_TOO_LARGE);
                continue;
            }
            Map<BlockPos, Integer> volume = Map.of();
            try {
                volume = TrackBlockVolume.create(pieces.get(i));
                cells.addAll(volume.keySet());
                if (cells.size() > TrackSavedData.MAX_VOLUME_BLOCKS) {
                    throw new TrackGraphException(TrackGraphException.Reason.VOLUME_TOO_LARGE);
                }
                validateVolume(volume);
                if (hasRouteVehicle(volume, trains)) {
                    throw new TrackGraphException(TrackGraphException.Reason.VEHICLE_PRESENT);
                }
            } catch (TrackGraphException exception) {
                failures.put(i, exception.reason());
            }
            checked.add(volume);
        }
        return new RouteFootprint(List.copyOf(checked), Map.copyOf(failures));
    }

    private static boolean hasRouteVehicle(Map<BlockPos, Integer> volume, List<AABB> trains) {
        if (trains.isEmpty()) return false;
        AABB bounds = null;
        for (var pos : volume.keySet()) {
            var cell = new AABB(pos).expandTowards(0, 4, 0);
            bounds = bounds == null ? cell : bounds.minmax(cell);
        }
        if (bounds == null) return false;
        for (var train : trains) {
            if (!train.intersects(bounds)) continue;
            for (var pos : volume.keySet()) {
                if (train.intersects(pos.getX(), pos.getY(), pos.getZ(), pos.getX() + 1, pos.getY() + 5, pos.getZ() + 1)) return true;
            }
        }
        return false;
    }

    public void commitRoute(TrackGraph.PreparedRoute route, RouteFootprint footprint) {
        var batch = checkedBatch(route, footprint);
        graph.commitRoute(route, () -> install(batch));
    }

    public void commitBlueprintRoute(TrackGraph.PreparedRoute route, RouteFootprint footprint) {
        var batch = checkedBatch(route, footprint);
        var before = new HashMap<BlockPos, BlockSnapshot>();
        for (var volume : batch.values()) for (var pos : volume.keySet()) {
            before.computeIfAbsent(pos, p -> BlockSnapshot.create(level.dimension(), level, p));
        }
        graph.commitRoute(route, () -> {
            try {
                install(batch);
                for (var pos : before.keySet()) {
                    var actual = level.getBlockState(pos);
                    int height = owners.get(pos).values().stream().mapToInt(Integer::intValue).max().orElseThrow();
                    if (!actual.is(UnrealTrainMod.TRACK_BLOCK.get()) || actual.getValue(TrackBlock.HEIGHT) != height) {
                        throw new IllegalStateException("Track block changed during blueprint placement");
                    }
                }
            } catch (RuntimeException exception) {
                batch.forEach((id, volume) -> {
                    volumes.remove(id);
                    for (var pos : volume.keySet()) {
                        var indexed = owners.get(pos);
                        if (indexed == null) continue;
                        indexed.remove(id);
                        if (indexed.isEmpty()) owners.remove(pos);
                    }
                });
                updatingWorld = true;
                try {
                    for (var snapshot : before.values()) {
                        try {
                            if (snapshot.getState() != snapshot.getCurrentState() && !snapshot.restore()) {
                                throw new IllegalStateException("Could not restore blueprint track block at " + snapshot.getPos());
                            }
                        } catch (RuntimeException rollbackFailure) {
                            exception.addSuppressed(rollbackFailure);
                        }
                    }
                } finally {
                    updatingWorld = false;
                }
                throw exception;
            }
        });
    }

    private static Map<UUID, Map<BlockPos, Integer>> checkedBatch(TrackGraph.PreparedRoute route, RouteFootprint footprint) {
        if (!footprint.failures().isEmpty()) throw new IllegalArgumentException("Unchecked route");
        var batch = new HashMap<UUID, Map<BlockPos, Integer>>();
        for (int i = 0; i < route.segments().size(); i++) {
            batch.put(route.segments().get(i).id(), footprint.volumes().get(i));
        }
        return batch;
    }

    @SuppressWarnings("null") // Each prepared segment contributes cells to the batch bounds.
    private Map<UUID, Map<BlockPos, Integer>> prepareVolumes(List<TrackSegment> segments) {
        var batch = new HashMap<UUID, Map<BlockPos, Integer>>();
        for (var segment : segments) batch.put(segment.id(), prepareVolume(segment.geometry()));
        if (segments.size() > 1) {
            AABB bounds = null;
            for (var volume : batch.values()) {
                for (var pos : volume.keySet()) {
                    var cell = new AABB(pos).expandTowards(0, 4, 0);
                    bounds = bounds == null ? cell : bounds.minmax(cell);
                }
            }
            for (var entity : level.getAllEntities()) {
                if (entity instanceof TrainEntity train && !train.isRemoved()
                        && (train.getRailAnchor() != null || train.hasInvalidAnchor())
                        && TrackReservationManager.area(train).intersects(bounds)) {
                    throw new TrackGraphException(TrackGraphException.Reason.VEHICLE_PRESENT);
                }
            }
        }
        return batch;
    }

    private Map<BlockPos, Integer> prepareVolume(TrackGeometry geometry) {
        Map<BlockPos, Integer> volume = TrackBlockVolume.create(geometry);
        validateVolume(volume);
        return volume;
    }

    private void validateVolume(Map<BlockPos, Integer> volume) {
        for (BlockPos pos : volume.keySet()) {
            if (level.isOutsideBuildHeight(pos) || !level.getWorldBorder().isWithinBounds(pos)) {
                throw new TrackGraphException(TrackGraphException.Reason.INVALID_POSITION);
            }
            if (!hasLoadedChunk(level, pos)) throw new TrackGraphException(TrackGraphException.Reason.UNLOADED_VOLUME);
        }
    }

    private void install(Map<UUID, Map<BlockPos, Integer>> batch) {
        batch.forEach((segment, volume) -> { volumes.put(segment, volume); index(segment, volume); });
        var positions = new HashSet<BlockPos>();
        for (var volume : batch.values()) positions.addAll(volume.keySet());
        for (BlockPos pos : positions) update(pos, true);
    }

    private void changed(TrackSegmentChange change) {
        UUID id = change.segment().id();
        if (change.type() == TrackSegmentChange.Type.ADDED) {
            // The first notification installs the whole batch before any world block notifies neighbors.
            if (!prepared.containsKey(id)) return;
            var batch = new HashMap<>(prepared);
            prepared.clear();
            install(batch);
        } else {
            Map<BlockPos, Integer> volume = volumes.remove(id);
            // Segments from saves predating world blocks have no volume.
            if (volume == null) return;
            for (BlockPos pos : volume.keySet()) {
                Map<UUID, Integer> indexed = owners.get(pos);
                indexed.remove(id);
                if (indexed.isEmpty()) owners.remove(pos);
                update(pos, false);
            }
        }
    }

    private void update(BlockPos pos, boolean placing) {
        updatingWorld = true;
        try { updateBlock(pos, placing); }
        finally { updatingWorld = false; }
    }

    private void updateBlock(BlockPos pos, boolean placing) {
        // Removal loads the affected chunks too, so a long track cannot leave unloaded remnants.
        BlockState state = level.getBlockState(pos);
        if (!placing && !state.is(UnrealTrainMod.TRACK_BLOCK.get())) return;
        Map<UUID, Integer> indexed = owners.get(pos);
        if (indexed == null) {
            level.removeBlock(pos, false);
        } else {
            int height = indexed.values().stream().mapToInt(Integer::intValue).max().orElseThrow();
            level.setBlock(pos, UnrealTrainMod.TRACK_BLOCK.get().defaultBlockState().setValue(TrackBlock.HEIGHT, height),
                    Block.UPDATE_ALL);
        }
    }

    public void removed(BlockPos pos) {
        if (updatingWorld) return;
        Map<UUID, Integer> indexed = owners.get(pos);
        if (indexed == null) return;
        var assemblyIds = indexed.keySet().stream().map(graph::assemblyForSegment).filter(Objects::nonNull)
                .map(TrackAssemblyInstance::id).distinct().toList();
        if (!assemblyIds.isEmpty()) {
            for (UUID id : assemblyIds) graph.removeAssembly(id);
            // Preserve any ordinary track that also owns the removed cell.
            if (owners.containsKey(pos)) update(pos, true);
            return;
        }
        // A shared cell belongs to every segment crossing it; remove each of those segments once.
        for (UUID id : List.copyOf(indexed.keySet())) graph.removeSegment(id);
    }
}
