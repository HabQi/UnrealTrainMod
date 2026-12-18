/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.train;

import com.unrealtrainmod.ServerConfig;
import com.unrealtrainmod.entity.TrainEntity;
import com.unrealtrainmod.network.payload.TrainRouteProfile;
import com.unrealtrainmod.track.TrackConnection;
import com.unrealtrainmod.track.TrackGraph;
import com.unrealtrainmod.track.TrackGraphException;
import com.unrealtrainmod.track.TrackSegmentChange;
import com.unrealtrainmod.track.assembly.TrackAssemblyInstance;
import com.unrealtrainmod.track.assembly.TrackReservationManager;
import com.unrealtrainmod.track.assembly.TrackTransitionResolver;
import com.unrealtrainmod.track.assembly.TrackTraversalContext;
import com.unrealtrainmod.track.block.TrackBlockManager;
import com.unrealtrainmod.track.geometry.TrackVector;
import com.unrealtrainmod.train.TrainConsist.StopReason;
import com.unrealtrainmod.train.TrainMotion.Candidate;
import com.unrealtrainmod.train.TrainMotion.CarPose;
import com.unrealtrainmod.train.TrainPerformance.Phase;
import com.unrealtrainmod.train.map.TrainMapData;
import com.unrealtrainmod.vehicle.VehicleCatalog;
import com.unrealtrainmod.vehicle.VehicleMotionSpec;
import com.unrealtrainmod.vehicle.VehiclePose;
import com.unrealtrainmod.vehicle.VehiclePoseSolver;
import com.unrealtrainmod.vehicle.VehicleRuntimeState;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.AABB;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.entity.EntityLeaveLevelEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.LevelTickEvent;
import org.joml.Vector3f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** One authority per level. Membership, candidate checks and commits all use the server thread. */
public final class TrainManager {
    private static final Logger LOGGER = LoggerFactory.getLogger(TrainManager.class);
    private static final int PROXY_RETRY_TICKS = 20;
    private static final Map<ServerLevel, TrainManager> LEVELS = new IdentityHashMap<>();
    private final ServerLevel level;
    private final TrainChunkView chunks;
    private final TrainDriverManager drivers;
    private final IrControlManager irControls;
    private final TrainPassengerManager passengers;
    private final Map<UUID, TrainConsist> trains = new HashMap<>();
    private final Map<UUID, UUID> entityTrains = new HashMap<>();
    private final Set<UUID> attached = new HashSet<>();
    // Complete visibility is independent of whether all member snapshots have been captured.
    private final Set<UUID> restored = new HashSet<>();
    private final Set<UUID> pending = new HashSet<>();
    private final Set<UUID> failedImports = new HashSet<>();
    // Includes visible virtual members and vehicles awaiting deferred registration.
    private final Set<UUID> loadedVehicles = new LinkedHashSet<>();
    private TrainSavedData savedData;
    private TrainEntity materializing;
    private final TrainPerformance performance = new TrainPerformance();
    private StateException storageFailure;
    private TrackGraph graph;
    private TrackReservationManager reservations;
    private final TrackOccupancyManager occupancy = new TrackOccupancyManager();
    private final Consumer<TrackSegmentChange> listener = this::trackChanged;
    private final Map<UUID, Long> assemblyRevisions = new HashMap<>();
    private final Consumer<TrackAssemblyInstance> assemblyListener = this::assemblyChanged;
    private final Consumer<TrackAssemblyInstance> assemblyRemoveListener = this::assemblyRemoved;

    private record CouplerPair(TrainCarEnd referenceEnd, TrainCarEnd otherEnd, double distanceSquared) {}

    private TrainManager(ServerLevel level) {
        this.level = level;
        this.chunks = new TrainChunkView(level);
        this.irControls = new IrControlManager(level, this);
        this.drivers = new TrainDriverManager(level, this);
        this.passengers = new TrainPassengerManager(level, this);
    }

    public TrainDriverManager drivers() { return drivers; }
    public IrControlManager irControls() { return irControls; }
    public TrainPassengerManager passengers() { return passengers; }

    public static TrainManager get(ServerLevel level) {
        return LEVELS.computeIfAbsent(level, TrainManager::new);
    }

    public static void register(IEventBus bus) {
        bus.addListener(TrainManager::levelLoaded);
        bus.addListener(TrainManager::entityJoined);
        bus.addListener(TrainManager::entityLeft);
        bus.addListener(TrainManager::levelTicked);
        bus.addListener(TrainManager::levelUnloaded);
        bus.addListener(TrainManager::serverStopped);
        bus.addListener(TrainManager::playerStartTracking);
        bus.addListener(TrainManager::playerClone);
        bus.addListener(TrainManager::playerLoggedOut);
    }

    // Virtual trains have no entity join to trigger registration. Load the identity index before chunk entities.
    private static void levelLoaded(LevelEvent.Load event) {
        if (event.getLevel() instanceof ServerLevel level && !Files.notExists(TrainSavedData.file(level))) {
            try {
                get(level).data();
            } catch (StateException ignored) {
                // data() logs and retains the storage failure for subsequent operations.
            }
        }
    }

    private static void entityJoined(EntityJoinLevelEvent event) {
        if (event.getLevel() instanceof ServerLevel level && event.getEntity() instanceof TrainEntity entity) {
            // Joining can precede FULL chunk promotion. Do not access the world or data storage here.
            var manager = get(level);
            if (entity == manager.materializing) return;
            var train = manager.trains.get(manager.entityTrains.get(entity.getUUID()));
            if (train != null) {
                var vehicle = manager.savedData.vehicle(entity.getUUID());
                if (manager.savedData.owns(entity.getUUID()) || event.loadedFromDisk() && vehicle != null
                        && vehicle.generation() > entity.vehicleData().generation()) {
                    event.setCanceled(true);
                    return;
                }
            }
            manager.loadedVehicles.add(entity.getUUID());
            manager.pending.add(entity.getUUID());
        }
    }

    private static void entityLeft(EntityLeaveLevelEvent event) {
        if (event.getLevel() instanceof ServerLevel level && event.getEntity() instanceof TrainEntity entity) {
            var manager = LEVELS.get(level);
            if (manager != null) {
                try {
                    manager.detach(entity);
                } catch (StateException exception) {
                    LOGGER.error("Cannot detach vehicle {}: {}", entity.getUUID(), exception.reason(), exception);
                }
            }
        }
    }

    private static void levelTicked(LevelTickEvent.Post event) {
        if (event.getLevel() instanceof ServerLevel level) {
            var manager = LEVELS.get(level);
            if (manager != null) manager.tick();
        }
    }

    private static void levelUnloaded(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel level) {
            var manager = LEVELS.get(level);
            if (manager != null) manager.close();
            LEVELS.remove(level);
        }
    }

    private static void serverStopped(ServerStoppedEvent event) {
        for (var manager : LEVELS.values()) manager.close();
        LEVELS.clear();
    }

    private static void playerStartTracking(PlayerEvent.StartTracking event) {
        if (event.getEntity() instanceof ServerPlayer tracker) {
            var manager = LEVELS.get(tracker.serverLevel());
            if (manager != null) manager.passengers.startTracking(tracker, event.getTarget());
        }
    }

    private static void playerClone(PlayerEvent.Clone event) {
        UUID original = event.getOriginal().getUUID();
        for (var manager : LEVELS.values()) {
            manager.passengers.playerReplaced(original);
            manager.irControls.forget(original);
        }
    }

    private static void playerLoggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
        UUID player = event.getEntity().getUUID();
        for (var manager : LEVELS.values()) {
            manager.passengers.playerReplaced(player);
            manager.irControls.forget(player);
        }
    }

    private void close() {
        passengers.closeAll();
        drivers.closeAll();
        irControls.close();
        if (graph != null) {
            graph.removeSegmentListener(listener);
            graph.removeAssemblyListener(assemblyListener);
            graph.removeAssemblyRemoveListener(assemblyRemoveListener);
        }
        pending.clear();
        failedImports.clear();
        loadedVehicles.clear();
        attached.clear();
        restored.clear();
        entityTrains.clear();
        for (var train : trains.values()) {
            train.stop(StopReason.STOPPED);
            train.clearRoute();
        }
        trains.clear();
    }

    private TrackGraph graph() {
        if (graph == null) {
            graph = TrackBlockManager.get(level).graph();
            reservations = new TrackReservationManager(level, graph, this::reservationMembers, this::reservationMemberConfirmed,
                    id -> occupancy.intervals(entityTrains.get(id)), this::virtualAreas,
                    () -> trains.values().stream().map(train -> train.cars().getFirst().entityId()).toList(),
                    () -> loadedVehicles);
            graph.addSegmentListener(listener);
            for (var assembly : graph.assemblies()) assemblyRevisions.put(assembly.id(), assembly.revision());
            graph.addAssemblyListener(assemblyListener);
            graph.addAssemblyRemoveListener(assemblyRemoveListener);
            initializeOccupancy();
        }
        return graph;
    }

    /** Expected storage/identity failures are translated at command and item boundaries. */
    public static final class StateException extends IllegalStateException {
        private final StopReason reason;

        StateException(StopReason reason) {
            super(reason.name());
            this.reason = reason;
        }

        StateException(StopReason reason, Throwable cause) {
            super(reason.name(), cause);
            this.reason = reason;
        }

        public StopReason reason() { return reason; }
    }

    private TrainSavedData data() {
        if (storageFailure != null) throw storageFailure;
        if (savedData == null) {
            try {
                savedData = TrainSavedData.get(level);
            } catch (IllegalStateException exception) {
                storageFailure = new StateException(StopReason.STORAGE_ERROR, exception);
                LOGGER.error("Train storage unavailable in {}", level.dimension().location(), exception);
                throw storageFailure;
            }
            trains.putAll(savedData.trains());
            for (var train : trains.values()) {
                for (var car : train.cars()) entityTrains.put(car.entityId(), train.id());
            }
        }
        return savedData;
    }

    private void put(TrainConsist train) {
        trains.put(train.id(), train);
        for (var car : train.cars()) entityTrains.put(car.entityId(), train.id());
        savedData.put(train);
        if (graph != null && train.route() == null) seedOccupancy(train);
    }

    /** Reconstruct saved footprints without loading chunks or relocating entities. */
    private void initializeOccupancy() {
        for (var train : trains.values()) seedOccupancy(train);
    }

    private void seedOccupancy(TrainConsist train) {
        if (train.anchor() == null) return;
        List<TrackOccupancyManager.Interval> intervals;
        try {
            intervals = savedFootprint(train, graph);
        } catch (IllegalArgumentException exception) {
            // A damaged/closed route must not silently make the known member segments removable.
            intervals = anchorFootprint(train, graph);
            LOGGER.warn("Consist {} occupancy limited to saved member segments: {}", train.id(), exception.getMessage());
        }
        occupancy.update(train.id(), intervals);
    }

    private static List<TrackOccupancyManager.Interval> savedFootprint(TrainConsist train, TrackGraph tracks) {
        if (train.anchor() == null) return List.of();
        var snapshot = savedSnapshot(train, tracks);
        return TrackOccupancyManager.footprint(snapshot, snapshot.progress());
    }

    private static TrainConsist savedSnapshot(TrainConsist train, TrackGraph tracks) {
        if (train.cars().stream().anyMatch(car -> VehicleCatalog.find(car.modelId()) == null)) {
            throw new IllegalArgumentException("Missing saved vehicle model");
        }
        var snapshot = new TrainConsist(train.id(), train.cars(), train.configuredSpeed(), train.couplings());
        snapshot.setWindow(TrainRouteWindow.initial(tracks, snapshot.anchor(), snapshot));
        for (var car : train.cars()) {
            if (!TrainMotion.matchesAt(snapshot.window(), car, snapshot.progress() + car.offset())) {
                throw new IllegalArgumentException("Saved member anchors disagree");
            }
        }
        return snapshot;
    }

    private static List<TrackOccupancyManager.Interval> anchorFootprint(TrainConsist train, TrackGraph tracks) {
        var segments = tracks.segments().stream().collect(java.util.stream.Collectors.toMap(value -> value.id(), value -> value));
        var intervals = new ArrayList<TrackOccupancyManager.Interval>();
        for (var car : train.cars()) {
            var segment = car.anchor() == null ? null : segments.get(car.anchor().segmentId());
            if (segment != null) intervals.add(new TrackOccupancyManager.Interval(segment.id(), 0, segment.geometry().getLength()));
        }
        return intervals;
    }

    TrainRouteProfile routeProfile(TrainDriverSession session, int direction) {
        var train = session.train;
        if (train.routeDirty() || train.window() == null || train.window().refreshRequested()) {
            session.monitorPath.invalidate();
            return TrainRouteProfile.EMPTY;
        }
        var car = train.member(session.vehicle);
        var spec = VehicleCatalog.find(car.modelId()).motionSpec();
        double reference = TrainMotion.carProgress(train.progress(), car.offset(),
                VehiclePoseSolver.range(train.route().getLength(), spec, car.direction()));
        var cursor = train.sampler().locate(reference);
        int index = cursor.segmentIndex();
        double local = cursor.distance();
        // Match the sampler's outgoing-side convention when travelling backwards at a joint.
        if (direction < 0 && local == 0 && index > 0) {
            index--;
            local = train.route().segmentLength(index);
        }
        var connection = train.route().connections().get(index);
        var seed = new TrackConnection(connection.segmentId(), direction > 0 ? connection.fromStart() : !connection.fromStart());
        if (direction < 0) local = train.route().segmentLength(index) - local;
        return session.monitorPath.profile(graph, train, seed, local, direction);
    }

    /** No info(), graph(), recovery, reservations or world-loading queries belong to this path. */
    public List<TrainMapData.Entry> monitoringSnapshot(TrackGraph tracks) {
        data();
        var entries = new ArrayList<TrainMapData.Entry>();
        var displayOccupancy = new TrackOccupancyManager();
        var segments = tracks.segments().stream().collect(java.util.stream.Collectors.toMap(value -> value.id(), value -> value));
        var ordered = trains.values().stream().sorted(java.util.Comparator.comparing(TrainConsist::id)).toList();
        for (var train : ordered) {
            var cars = new ArrayList<TrainMapData.Car>();
            for (var car : train.cars()) {
                var entity = level.getEntity(car.entityId()) instanceof TrainEntity value
                        && !value.isRemoved() ? value : null;
                var source = TrainMapData.PositionSource.MISSING_ANCHOR;
                TrackVector position = null;
                double dx = 0, dz = 0;
                var anchor = car.anchor();
                if (anchor != null) {
                    var segment = segments.get(anchor.segmentId());
                    if (segment == null) source = TrainMapData.PositionSource.MISSING_TRACK;
                    else if (anchor.distance() > segment.geometry().getLength()) source = TrainMapData.PositionSource.INVALID_ANCHOR;
                    else {
                        var pose = segment.geometry().sample(anchor.distance());
                        position = pose.position();
                        source = TrainMapData.PositionSource.SAVED;
                        double direction = (anchor.fromStart() ? 1 : -1) * car.direction() * Math.signum(train.actualSpeed());
                        dx = pose.tangent().x() * direction;
                        dz = pose.tangent().z() * direction;
                    }
                }
                if (entity != null) {
                    position = new TrackVector(entity.getX(), entity.getY(), entity.getZ());
                    source = TrainMapData.PositionSource.LIVE;
                } else if (train.virtual != null && train.virtual.position != null && savedData.owns(car.entityId())) {
                    position = train.virtual.position.cars().get(cars.size()).pose().body().position();
                    source = TrainMapData.PositionSource.VIRTUAL;
                }
                cars.add(new TrainMapData.Car(car.entityId(), car.modelId(), entity != null, source, position, dx, dz));
            }
            entries.add(new TrainMapData.Train(train.id(), train.running(), train.stopReason(), isRestored(train),
                    train.configuredSpeed(), train.actualSpeed(), cars));
            List<TrackOccupancyManager.Interval> intervals;
            if (graph != null) intervals = occupancy.intervals(train.id());
            else {
                try { intervals = savedFootprint(train, tracks); }
                catch (IllegalArgumentException exception) { intervals = anchorFootprint(train, tracks); }
            }
            displayOccupancy.update(train.id(), intervals);
            for (var interval : displayOccupancy.intervals(train.id())) entries.add(new TrainMapData.Occupancy(train.id(), null,
                    interval.segmentId(), interval.start(), interval.end()));
        }
        for (var train : ordered) {
            for (var conflict : displayOccupancy.conflicts(train.id())) {
                if (train.id().compareTo(conflict.trainId()) < 0) entries.add(new TrainMapData.Occupancy(train.id(),
                        conflict.trainId(), conflict.segmentId(), conflict.start(), conflict.end()));
            }
        }
        return List.copyOf(entries);
    }

    public TrackOccupancyManager occupancy() {
        data();
        graph();
        return occupancy;
    }

    /** Ordinary edits are protected; only explicit administrative force bypasses this boundary. */
    public void removeTrack(UUID segmentId, boolean force) {
        data();
        var tracks = graph();
        tracks.segment(segmentId);
        var assembly = tracks.assemblyForSegment(segmentId);
        if (assembly != null) {
            removeTurnout(assembly.id(), force);
            return;
        }
        if (!force) requireUnoccupied(List.of(segmentId));
        tracks.removeSegment(segmentId);
    }

    public void removeTurnout(UUID assemblyId, boolean force) {
        data();
        var assembly = graph().assembly(assemblyId);
        if (!force) {
            requireUnoccupied(assembly.segments());
            if (graph.assembly(assemblyId).occupant() != null) {
                throw new TrackGraphException(TrackGraphException.Reason.VEHICLE_PRESENT);
            }
        }
        graph.removeAssembly(assemblyId);
    }

    private void requireUnoccupied(List<UUID> segments) {
        // A click can arrive after chunk/entity joining but before the deferred registration tick.
        for (UUID id : pending) {
            if (level.getEntity(id) instanceof TrainEntity entity && entity.getRailAnchor() != null) {
                var train = info(entity);
                if (occupancy.intervals(train.id()).isEmpty()) seedOccupancy(train);
            }
        }
        reservations.refreshLoaded();
        if (segments.stream().anyMatch(id -> !occupancy.occupants(id).isEmpty())) {
            throw new TrackGraphException(TrackGraphException.Reason.VEHICLE_PRESENT);
        }
    }

    private void remove(TrainConsist train) {
        occupancy.remove(train.id());
        trains.remove(train.id());
        restored.remove(train.id());
        for (var car : train.cars()) entityTrains.remove(car.entityId());
        savedData.remove(train.id());
    }

    private static List<UUID> memberIds(TrainConsist train) {
        return train.cars().stream().map(TrainCarState::entityId).toList();
    }

    private List<UUID> reservationMembers(UUID owner) {
        var train = trains.get(entityTrains.get(owner));
        return train == null ? List.of(owner) : memberIds(train);
    }

    private List<AABB> virtualAreas(UUID owner) {
        var train = trains.get(entityTrains.get(owner));
        return train == null || train.virtual == null ? List.of() : train.virtual.areas;
    }

    private boolean reservationMemberConfirmed(UUID id) {
        var train = trains.get(entityTrains.get(id));
        if (train == null || !attached.contains(id) || !(level.getEntity(id) instanceof TrainEntity entity)) return false;
        return matchesAnchor(train, entity);
    }

    private static boolean matchesAnchor(TrainConsist train, TrainEntity entity) {
        var car = train.member(entity.getUUID());
        return matches(entity, train, car) && !entity.hasInvalidAnchor() && Objects.equals(car.anchor(), entity.getRailAnchor());
    }

    private TrainConsist single(TrainEntity entity, UUID id, TrainAnchor anchor, double speed) {
        var modelId = entity.getModelId();
        if (modelId == null) throw new StateException(StopReason.MISSING_MODEL);
        return new TrainConsist(id, List.of(new TrainCarState(entity.getUUID(), modelId, 0, false, anchor)), speed);
    }

    private static boolean matches(TrainEntity entity, TrainConsist train, TrainCarState car) {
        return !entity.hasInvalidTrainId() && (entity.getTrainId() == null || entity.getTrainId().equals(train.id())
                || entity.getTrainId().equals(car.previousTrainId()))
                && car.modelId().equals(entity.getModelId());
    }

    private void bindVehicleData(TrainEntity entity) {
        UUID id = entity.getUUID();
        var stored = savedData.vehicle(id);
        if (stored == null) savedData.addVehicle(id, entity.vehicleData());
        else if (stored != entity.vehicleData()) entity.applyVehicleData(stored);
    }

    public TrainConsist info(TrainEntity entity) {
        data();
        var train = trains.get(entityTrains.get(entity.getUUID()));
        if (entity.hasInvalidTrainId() || (train == null && entity.getTrainId() != null)
                || (train != null && !matches(entity, train, train.member(entity.getUUID())))) {
            if (train != null) stop(train, StopReason.MEMBER_MISMATCH);
            throw new StateException(StopReason.MEMBER_MISMATCH);
        }
        if (train == null) {
            train = single(entity, UUID.randomUUID(), entity.getRailAnchor(), TrainConsist.DEFAULT_SPEED);
            put(train);
        }
        bindVehicleData(entity);
        return train;
    }

    /** Membership-changing commands must not trigger migration or relocation during validation. */
    private TrainConsist registered(TrainEntity entity) {
        data();
        var train = trains.get(entityTrains.get(entity.getUUID()));
        if (train == null || entity.isRemoved() || level.getEntity(entity.getUUID()) != entity
                || entity.getTrainId() == null || !matches(entity, train, train.member(entity.getUUID()))) {
            throw new StateException(StopReason.MEMBER_MISMATCH);
        }
        bindVehicleData(entity);
        return train;
    }

    public TrainCoupling.End couplingPeer(TrainEntity entity, TrainCarEnd end) {
        var train = registered(entity);
        if (!train.couplingsReady()) {
            requireOperationReady(train);
            throw new StateException(StopReason.CONSIST_NOT_READY);
        }
        return train.peer(entity.getUUID(), end);
    }

    public boolean memberLoaded(UUID entityId) {
        return level.getEntity(entityId) instanceof TrainEntity entity && !entity.isRemoved();
    }

    public List<TrainEntity> visibleVehicles() {
        var vehicles = new ArrayList<TrainEntity>(loadedVehicles.size());
        for (var id : loadedVehicles) {
            if (level.getEntity(id) instanceof TrainEntity entity && !entity.isRemoved()) vehicles.add(entity);
        }
        return vehicles;
    }

    public List<Component> chunkInfo(TrainConsist train) {
        var lines = new ArrayList<Component>();
        String key = "commands.unrealtrainmod.train.chunks.";
        if (train.snapshotsComplete()) {
            lines.add(Component.translatable(key + "occupied", occupiedCars(train).size(), train.cars().size()));
        }
        if (train.waitingForChunks()) {
            lines.add(Component.translatable(key + "waiting", train.chunkWaitTicks(), ServerConfig.CHUNK_WAIT_TIMEOUT_TICKS.get()));
        }
        if (!train.snapshotsComplete() && train.anchor() != null) {
            int total = train.cars().size();
            int missing = train.virtual == null ? total : train.virtual.missing;
            var first = train.cars().stream().filter(car -> !savedData.owns(car.entityId())).findFirst().orElseThrow();
            lines.add(Component.translatable(key + "migration", total - missing, total, first.entityId().toString()));
            if (train.virtual != null && train.virtual.position != null && !train.routeDirty()) {
                var car = train.virtual.position.cars().get(train.memberIndex(first.entityId()));
                var p = car.pose().body().position();
                var origin = new ChunkPos(BlockPos.containing(p.x(), p.y(), p.z()));
                lines.add(Component.translatable(key + "expected", origin.x, origin.z));
            }
        }
        return lines;
    }

    public boolean isRestored(TrainConsist train) { return restored.contains(train.id()); }

    /** Read-only level totals. Missing legacy entities are not simulated cars. */
    public List<Component> statistics(boolean detail) {
        data();
        int active = 0, visible = 0, occupied = 0, hidden = 0, pendingCars = 0;
        int moving = 0, sleeping = 0, waiting = 0;
        for (var train : trains.values()) {
            if (train.simulationActive()) active++;
            else if (train.snapshotsComplete() && train.virtual.position != null && !train.routeDirty()) sleeping++;
            if (train.running()) moving++;
            if (train.waitingForChunks()) waiting++;
            for (var car : train.cars()) {
                if (level.getEntity(car.entityId()) instanceof TrainEntity entity && !entity.isRemoved()) {
                    visible++;
                    if (entity.isVehicle()) occupied++;
                } else if (savedData.owns(car.entityId())) hidden++;
                else pendingCars++;
            }
        }
        String key = "commands.unrealtrainmod.train.stats.";
        var lines = new ArrayList<Component>();
        lines.add(Component.translatable(key + "members", trains.size(), active, visible, hidden, pendingCars, occupied));
        if (detail) lines.add(Component.translatable(key + "consists", visible + hidden + pendingCars,
                moving, waiting, sleeping, trains.size() - active - sleeping));
        performance.report(lines, detail);
        return lines;
    }

    public void recordMapRefresh(long nanos, int packets) {
        performance.mapRefresh(level.getServer().getTickCount(), nanos, packets);
    }

    public boolean partial(UUID vehicle) {
        var train = trains.get(entityTrains.get(vehicle));
        return train != null && train.virtual != null && !isRestored(train) && savedData.owns(vehicle);
    }

    boolean liveMemberReady(TrainConsist train, TrainEntity entity) {
        var id = entity.getUUID();
        return trains.get(entityTrains.get(id)) == train && train.snapshotsComplete() && train.virtual.position != null
                && !train.routeDirty() && train.couplingsReady() && attached.contains(id)
                && entity.dataManaged() && !entity.isRemoved() && level.getEntity(id) == entity
                && train.id().equals(entity.getTrainId()) && matchesAnchor(train, entity)
                && entity.atRailPose(train.virtual.position.cars().get(train.memberIndex(id)).pose());
    }

    public TrainConsist knownTrain(UUID entityId) {
        data();
        return trains.get(entityTrains.get(entityId));
    }

    /** Allow consist diagnostics during migration, but never access an uncaptured car's equipment. */
    public TrainConsist managedTarget(UUID id, boolean allowConsist) {
        var train = knownTrain(id);
        if (train == null && allowConsist) train = trains.get(id);
        if (train == null || train.virtual == null) return null;
        if (train.member(id) != null && !savedData.owns(id)) return null;
        return train;
    }

    public TrainVehicleData vehicleData(UUID vehicle) {
        return data().vehicle(vehicle);
    }

    public List<TrainConsist> managedTrains() {
        data();
        return trains.values().stream().filter(train -> train.virtual != null).toList();
    }

    private static void requireStopped(TrainConsist train) {
        if (train.waitingForChunks()) throw new StateException(StopReason.WAITING_FOR_CHUNKS);
        if (train.running() || train.commandControlled() && train.commandTarget() != 0) {
            throw new StateException(StopReason.CONSIST_NOT_STOPPED);
        }
    }

    private void requireReady(TrainConsist train) {
        if (drivers.hasDriver(train)) throw new StateException(StopReason.DRIVER_PRESENT);
        requireStopped(train);
        requireOperationReady(train);
        validateFormation(train);
    }

    private static void requireOperationReady(TrainConsist... participants) {
        for (var train : participants) {
            if (train.snapshotsComplete()) continue;
            if (train.stopReason() != StopReason.STOPPED) throw new StateException(train.stopReason());
            throw new StateException(train.anchor() == null ? StopReason.UNBOUND : StopReason.INCOMPLETE_CONSIST);
        }
    }

    /** Missing proxies are normal. Every live proxy must still represent its current checkpoint. */
    private void validateFormation(TrainConsist train) {
        validateMembers(train);
        TrainSimulation.maintainWindow(graph, train, occupancy);
    }

    private void validateMembers(TrainConsist train) {
        if (!train.snapshotsComplete() || train.virtual.position == null || train.routeDirty() || !train.couplingsReady()) {
            throw new StateException(StopReason.CONSIST_NOT_READY);
        }
        for (var car : train.cars()) {
            var id = car.entityId();
            if (VehicleCatalog.find(car.modelId()) == null) throw new StateException(StopReason.MISSING_MODEL);
            if (loadedVehicles.contains(id) && (!(level.getEntity(id) instanceof TrainEntity entity)
                    || !liveMemberReady(train, entity))) throw new StateException(StopReason.MEMBER_MISMATCH);
        }
    }

    /** Validate geometry for the entire train. Only the interacted cars and riders need live chunks. */
    private void validateOperation(TrainConsist train, Candidate candidate, List<AABB> areas, UUID... interacted) {
        for (var area : areas) {
            if (!chunks.insideWorld(area)) throw new StateException(StopReason.INVALID_POSITION);
        }
        for (var id : interacted) {
            int index = train.memberIndex(id);
            if (!proxyReady(candidate.cars().get(index), areas.get(index))) throw new StateException(StopReason.UNLOADED_AREA);
        }
        if (!occupiedReady(occupiedCars(train), candidate, areas)) throw new StateException(StopReason.UNLOADED_AREA);
    }

    /** Legacy saves did not record which ends touched; compare physical coupler midpoints, not model origins. */
    private void migrateCouplings(TrainConsist train) {
        if (train.couplingsReady()) return;
        var a = train.cars().getFirst();
        var b = train.cars().get(1);
        var first = VehicleCatalog.find(a.modelId());
        var second = VehicleCatalog.find(b.modelId());
        if (first == null || second == null) throw new StateException(StopReason.MISSING_MODEL);
        var sa = first.motionSpec();
        var sb = second.motionSpec();
        double middleA = a.offset() + a.direction() * (sa.frontCouplerOffset() / 2 + sa.rearCouplerOffset() / 2);
        double middleB = b.offset() + b.direction() * (sb.frontCouplerOffset() / 2 + sb.rearCouplerOffset() / 2);
        if (!Double.isFinite(middleA) || !Double.isFinite(middleB) || middleA == middleB) {
            throw new StateException(StopReason.MEMBER_MISMATCH);
        }
        int side = middleB > middleA ? 1 : -1;
        var endA = a.direction() == side ? TrainCarEnd.FRONT : TrainCarEnd.REAR;
        var endB = b.direction() == -side ? TrainCarEnd.FRONT : TrainCarEnd.REAR;
        train.setCouplings(List.of(new TrainCoupling(new TrainCoupling.End(a.entityId(), endA),
                new TrainCoupling.End(b.entityId(), endB))));
        savedData.setDirty();
    }

    private void detach(TrainEntity entity) {
        UUID entityId = entity.getUUID();
        entity.setRuntimeState(VehicleRuntimeState.IDLE);
        passengers.vehicleRemoved(entity);
        loadedVehicles.remove(entityId);
        pending.remove(entityId);
        failedImports.remove(entityId);
        attached.remove(entityId);
        data();
        var train = trains.get(entityTrains.get(entityId));
        var reason = entity.getRemovalReason();
        boolean destroyed = reason != null && (reason.shouldDestroy() || reason == Entity.RemovalReason.CHANGED_DIMENSION);
        if (!destroyed && train != null && train.virtual != null) {
            if (entity.dataManaged()) savedData.remember(entity);
            restored.remove(train.id());
            return;
        }
        var oldWindow = train != null && train.virtual != null && train.virtual.position != null
                && !train.routeDirty() ? train.window() : null;
        if (train != null) {
            stop(train, StopReason.INCOMPLETE_CONSIST);
            if (destroyed) passengers.close(train);
            train.clearRoute();
        }
        if (!destroyed) return;
        savedData.removeVehicle(entityId);
        if (train == null || train.cars().size() == 1) {
            if (train != null) remove(train);
            try {
                graph();
                reservations.release(entityId);
            } catch (IllegalStateException exception) {
                LOGGER.error("Cannot release turnout occupancy for vehicle {}", entityId, exception);
            }
            return;
        }
        var survivors = train.cars().stream().filter(car -> !car.entityId().equals(entityId)).toList();
        var links = train.couplingsReady() ? train.couplings().stream()
                .filter(link -> !link.first().vehicle().equals(entityId) && !link.second().vehicle().equals(entityId)).toList()
                : List.<TrainCoupling>of();
        var parts = partition(train, survivors, links, oldWindow);
        installParts(train, parts);
        try {
            graph();
            reservations.release(entityId);
            reservations.refreshLoaded();
        } catch (IllegalStateException exception) {
            LOGGER.error("Cannot refresh turnout occupancy after removing vehicle {}", entityId, exception);
        }
    }

    private List<TrainConsist> partition(TrainConsist original, List<TrainCarState> members,
                                       List<TrainCoupling> links, TrainRouteWindow window) {
        var parts = new ArrayList<TrainConsist>();
        for (var group : TrainCoupling.components(members, links)) {
            var reference = group.getFirst();
            int direction = reference.direction();
            UUID id = parts.isEmpty() ? original.id() : UUID.randomUUID();
            var rebased = group.stream().map(car -> new TrainCarState(car.entityId(), car.modelId(),
                    (car.offset() - reference.offset()) * direction, car.direction() * direction < 0, car.anchor(),
                    previousTrainId(car, original.id(), id))).toList();
            var ids = group.stream().map(TrainCarState::entityId).collect(java.util.stream.Collectors.toSet());
            var connections = links.stream().filter(link -> ids.contains(link.first().vehicle())).toList();
            var part = new TrainConsist(id, rebased,
                    original.configuredSpeed() * direction, connections);
            if (original.virtual != null) {
                part.virtual = new VirtualTrain(group.size());
                if (!original.snapshotsComplete()) {
                    for (var car : group) if (!savedData.owns(car.entityId())) part.virtual.missing++;
                    if (part.virtual.missing != 0) part.stop(StopReason.INCOMPLETE_CONSIST);
                }
                if (window != null) {
                    part.setWindow(window.rebased(graph, window.progress(), group, part));
                    var position = original.virtual.position.rebased(original, part);
                    part.virtual.update(position, position.areas());
                }
            }
            parts.add(part);
        }
        return parts;
    }

    /** An unloaded member's entity NBT cannot be rewritten when destruction splits its consist. */
    private UUID previousTrainId(TrainCarState car, UUID original, UUID replacement) {
        if (savedData.owns(car.entityId())) return null;
        if (original.equals(replacement) || memberLoaded(car.entityId())) return car.previousTrainId();
        return car.previousTrainId() != null ? car.previousTrainId() : original;
    }

    private void installParts(TrainConsist original, List<TrainConsist> parts) {
        remove(original);
        for (var part : parts) {
            put(part);
            boolean complete = part.snapshotsComplete() && part.window() != null;
            for (var car : part.cars()) {
                if (level.getEntity(car.entityId()) instanceof TrainEntity entity && !entity.isRemoved()) {
                    entity.setTrainId(part.id());
                    if (!entity.dataManaged()) {
                        attached.remove(car.entityId());
                        pending.add(car.entityId());
                    }
                } else complete = false;
            }
            if (part.window() != null) occupancy.update(part.id(), TrackOccupancyManager.footprint(part, part.progress()));
            if (complete) restored.add(part.id());
            sync(part);
        }
    }

    /** Only original entities currently visible to the level are candidates for adoption. */
    private void registerPending() {
        if (pending.isEmpty()) return;
        var originals = new ArrayList<TrainEntity>();
        for (var id : Set.copyOf(pending)) {
            // A join may precede visibility in the level UUID index. Detach cancels this entry.
            if (!(level.getEntity(id) instanceof TrainEntity entity)) continue;
            pending.remove(id);
            if (entity.dataManaged()) continue;
            try {
                var train = info(entity);
                if (train.anchor() == null) {
                    throw new StateException(entity.hasInvalidAnchor() ? StopReason.INVALID_ANCHOR : StopReason.UNBOUND);
                }
                prepareImport(train);
                originals.add(entity);
            } catch (StateException exception) {
                var train = trains.get(entityTrains.get(id));
                if (train != null && train.stopReason() != exception.reason()) stop(train, exception.reason());
                boolean retry = train != null && train.anchor() != null
                        && exception.reason() != StopReason.MEMBER_MISMATCH && exception.reason() != StopReason.STORAGE_ERROR;
                if (!failedImports.contains(id) && exception.reason() != StopReason.UNBOUND) {
                    LOGGER.warn("Vehicle {} could not be registered: {}", id, exception.reason());
                }
                if (retry) failedImports.add(id);
                else failedImports.remove(id);
            }
        }
        if (!originals.isEmpty()) commitImports(originals);
    }

    private void prepareImport(TrainConsist train) {
        if (train.virtual == null) {
            train.virtual = new VirtualTrain(train.cars().size());
            train.virtual.missing = train.cars().size();
        }
        if (train.virtual.position == null || train.routeDirty()) initializePosition(train);
    }

    /** Recheck the saved route and only the originals already present. Never start a train. */
    public StopReason retry(TrainConsist train) {
        if (drivers.hasDriver(train)) return StopReason.DRIVER_PRESENT;
        if (train.waitingForChunks()) return StopReason.WAITING_FOR_CHUNKS;
        if (train.simulationActive()) return StopReason.CONSIST_NOT_STOPPED;
        if (train.anchor() == null) return StopReason.UNBOUND;
        if (!occupiedCars(train).isEmpty()) return StopReason.PASSENGER_PRESENT;
        try {
            var originals = new ArrayList<TrainEntity>();
            for (var member : train.cars()) {
                var id = member.entityId();
                var live = level.getEntity(id);
                if (live == null) continue;
                if (!(live instanceof TrainEntity entity) || !matches(entity, train, member)
                        || entity.dataManaged() != savedData.owns(id)) {
                    throw new StateException(StopReason.MEMBER_MISMATCH);
                }
                if (!entity.dataManaged()) {
                    bindVehicleData(entity);
                    originals.add(entity);
                }
            }
            train.invalidate();
            prepareImport(train);
            if (!originals.isEmpty()) {
                var failure = commitImports(originals);
                if (failure != null) return failure;
            }
            train.stop(train.snapshotsComplete() ? StopReason.STOPPED : StopReason.INCOMPLETE_CONSIST);
            updateProxies(train, true);
            reservations.releaseOutside(memberIds(train), train.virtual.areas, occupancy.intervals(train.id()));
            return null;
        } catch (StateException exception) {
            stop(train, exception.reason());
            return exception.reason();
        }
    }

    private StopReason commitImports(List<TrainEntity> originals) {
        try {
            savedData.persistImports(originals, null);
        } catch (StateException exception) {
            for (var entity : originals) {
                pending.remove(entity.getUUID());
                if (level.noSave()) failedImports.add(entity.getUUID());
                else failedImports.remove(entity.getUUID());
                var train = trains.get(entityTrains.get(entity.getUUID()));
                if (train.stopReason() != exception.reason()) stop(train, exception.reason());
            }
            return exception.reason();
        }
        for (var entity : originals) {
            var id = entity.getUUID();
            var train = trains.get(entityTrains.get(id));
            var car = train.virtual.position.cars().get(train.memberIndex(id));
            pending.remove(id);
            failedImports.remove(id);
            attached.add(id);
            train.virtual.missing--;
            entity.setTrainId(train.id());
            entity.setRailAnchor(train.member(id).anchor());
            // A stale position may have been saved in an entirely different chunk.
            if (proxyReady(car, car.bounds())) {
                entity.setRailPose(car.pose());
                entity.setOldPosAndRot();
            } else entity.remove(Entity.RemovalReason.UNLOADED_TO_CHUNK);
            if (train.snapshotsComplete()) {
                train.stop(StopReason.STOPPED);
                if (train.cars().stream().allMatch(member -> attached.contains(member.entityId()))) restored.add(train.id());
            } else if (train.stopReason() != StopReason.INCOMPLETE_CONSIST) {
                train.stop(StopReason.INCOMPLETE_CONSIST);
            }
        }
        return null;
    }

    private void prepare(TrainConsist train, boolean existingFootprint) {
        var anchor = train.anchor();
        if (anchor == null) throw new StateException(StopReason.UNBOUND);
        for (var car : train.cars()) {
            if (VehicleCatalog.find(car.modelId()) == null) throw new StateException(StopReason.MISSING_MODEL);
        }
        migrateCouplings(train);
        TrackGraph tracks;
        try {
            tracks = graph();
        } catch (IllegalStateException exception) {
            throw new StateException(StopReason.STORAGE_ERROR, exception);
        }
        try {
            if (anchor.distance() > tracks.segment(anchor.segmentId()).geometry().getLength()) {
                throw new StateException(StopReason.INVALID_ANCHOR);
            }
            var context = existingFootprint ? TrainRouteWindow.context(train, false) : TrackTraversalContext.STRICT;
            if (!TrackTransitionResolver.isSegmentEnabled(tracks, anchor.segmentId(), context)) {
                throw new StateException(StopReason.TURNOUT_ROUTE_UNAVAILABLE);
            }
            train.setWindow(TrainRouteWindow.initial(tracks, anchor, train, existingFootprint));
        } catch (IllegalArgumentException exception) {
            throw new StateException(StopReason.INVALID_ANCHOR, exception);
        }
    }

    private TrackReservationManager.Query checkStep(TrainConsist train, List<AABB> areas,
            List<TrackOccupancyManager.Interval> intervals, double at, TrackTraversalContext context) {
        for (var area : areas) {
            if (!chunks.insideWorld(area)) throw new StateException(StopReason.INVALID_POSITION);
        }
        checkPath(train, at, context);
        return reservations.query(areas, intervals);
    }

    private void checkPath(TrainConsist train, double at, TrackTraversalContext context) {
        if (!train.window().pathsEnabledAt(graph, train, at, context)) {
            throw new StateException(StopReason.TURNOUT_ROUTE_UNAVAILABLE);
        }
    }

    private void saveCandidate(TrainConsist train, Candidate candidate, List<TrackOccupancyManager.Interval> intervals) {
        train.virtual.update(candidate, candidate.areas());
        if (train.commitPosition(candidate)) savedData.setDirty();
        occupancy.update(train.id(), intervals);
    }

    private void sync(TrainConsist train) {
        for (var car : train.cars()) {
            if (train.virtual != null && !loadedVehicles.contains(car.entityId())) continue;
            if (level.getEntity(car.entityId()) instanceof TrainEntity entity && !entity.isRemoved()) {
                entity.syncRailPose(train.actualSpeed() != 0);
            }
        }
    }

    private void stop(TrainConsist train, StopReason reason) {
        if (reason == StopReason.INCOMPLETE_CONSIST || reason == StopReason.MEMBER_MISMATCH || reason == StopReason.MISSING_MODEL) {
            restored.remove(train.id());
        }
        boolean keepDriver = (reason == StopReason.END_OF_ROUTE || reason == StopReason.UNLOADED_AREA
                || reason == StopReason.CHUNK_WAIT_TIMEOUT) && drivers.hasDriver(train);
        train.stop(reason, keepDriver);
        if (keepDriver) drivers.stopped(train);
        else drivers.close(train);
        sync(train);
    }

    public StopReason bind(TrainEntity entity, TrainAnchor anchor) {
        return bind(entity, anchor, ignored -> true, false);
    }

    public StopReason place(TrainEntity entity, TrainAnchor anchor, Predicate<BlockPos> allowed) {
        return bind(entity, anchor, allowed, true);
    }

    private StopReason bind(TrainEntity entity, TrainAnchor anchor, Predicate<BlockPos> allowed, boolean spawn) {
        data();
        var previous = trains.get(entityTrains.get(entity.getUUID()));
        if (previous != null && previous.waitingForChunks()) return StopReason.WAITING_FOR_CHUNKS;
        if (previous != null && drivers.hasDriver(previous)) return StopReason.DRIVER_PRESENT;
        if (previous != null && previous.cars().size() > 1) return StopReason.UNCOUPLE_REQUIRED;
        var train = single(entity, previous == null ? UUID.randomUUID() : previous.id(), anchor,
                previous == null ? TrainConsist.DEFAULT_SPEED : previous.configuredSpeed());
        try {
            prepare(train, false);
            var candidate = TrainMotion.calculate(train, train.progress());
            var car = candidate.cars().getFirst();
            var areas = candidate.areas();
            reservations.refreshLoaded();
            var intervals = TrackOccupancyManager.footprint(train, candidate.progress());
            checkPath(train, train.progress(), TrainRouteWindow.context(train, false));
            validateOperation(train, candidate, areas, entity.getUUID());
            var p = car.pose().body().position();
            if (!allowed.test(BlockPos.containing(p.x(), p.y(), p.z()))) return StopReason.INVALID_POSITION;
            if (!spawn) {
                bindVehicleData(entity);
                if (!entity.dataManaged()) savedData.persistImports(List.of(entity), train);
            }
            entity.setTrainId(train.id());
            entity.setRailAnchor(car.anchor());
            entity.setRailPose(car.pose());
            entity.setOldPosAndRot();
            if (spawn && !level.addFreshEntity(entity)) {
                pending.remove(entity.getUUID());
                loadedVehicles.remove(entity.getUUID());
                return StopReason.INVALID_POSITION;
            }
            if (spawn) {
                train.setControl(new TrainControlState(train.control().reverser(), 0, 0, false));
                bindVehicleData(entity);
            }
            put(train);
            train.virtual = new VirtualTrain(1);
            saveCandidate(train, candidate, intervals);
            attached.add(entity.getUUID());
            restored.add(train.id());
            if (spawn) savedData.adoptNew(entity);
            else savedData.remember(entity);
            pending.remove(entity.getUUID());
            failedImports.remove(entity.getUUID());
            reservations.acquire(memberIds(train), areas, intervals);
            reservations.releaseOutside(memberIds(train), areas, intervals);
            return null;
        } catch (StateException exception) {
            return exception.reason();
        }
    }

    public StopReason start(TrainConsist train) {
        if (train.waitingForChunks()) return StopReason.WAITING_FOR_CHUNKS;
        if (drivers.hasDriver(train)) return StopReason.DRIVER_PRESENT;
        return activate(train, train.configuredSpeed());
    }

    /** Validate the route for the requested target before publishing the new command. */
    private StopReason activate(TrainConsist train, double commandTarget) {
        boolean braking = commandTarget == 0;
        try {
            requireOperationReady(train);
            if (train.virtual.position == null) initializePosition(train);
            if (train.routeDirty()) return StopReason.TRACK_CHANGED;
            if (!braking) validateMembers(train);
            var plan = train.activationPreview(commandTarget);
            TrainSimulation.maintainWindow(graph, plan, null);
            var candidate = TrainMotion.calculate(plan, plan.progress());
            candidate.checkCheckpoint(plan.window());
            if (!braking) checkPath(plan, candidate.progress(), TrainRouteWindow.context(plan, true));
            train.setWindow(plan.window());
            startCommand(train, commandTarget);
            return null;
        } catch (StateException exception) {
            if (braking && train.snapshotsComplete()) stop(train, exception.reason());
            return exception.reason();
        }
    }

    private void startCommand(TrainConsist train, double target) {
        if (target != 0 && train.configuredSpeed() != target) {
            train.setConfiguredSpeed(target);
            savedData.setDirty();
        }
        train.startCommand(target);
    }

    TrainConsist prepareBoarding(TrainEntity entity, boolean driving) {
        var train = registered(entity);
        if (driving && train.waitingForChunks()) throw new StateException(StopReason.WAITING_FOR_CHUNKS);
        requireOperationReady(train);
        if (!liveMemberReady(train, entity)) throw new StateException(StopReason.CONSIST_NOT_READY);
        TrainSimulation.maintainWindow(graph, train, occupancy);
        if (driving) checkPath(train, train.progress(), TrainRouteWindow.context(train, true));
        var car = train.virtual.position.cars().get(train.memberIndex(entity.getUUID()));
        if (!proxyReady(car, car.bounds())) throw new StateException(StopReason.UNLOADED_AREA);
        return train;
    }

    public void stop(TrainConsist train) {
        stop(train, train.snapshotsComplete() ? StopReason.STOPPED : train.stopReason());
    }

    public StopReason setSpeed(TrainConsist train, double speed) {
        if (!Double.isFinite(speed) || Math.abs(speed) > TrainConsist.MAX_SPEED) {
            throw new IllegalArgumentException("blocksPerSecond must be finite and within [-100, 100]");
        }
        if (train.waitingForChunks()) {
            if (speed != 0) return StopReason.WAITING_FOR_CHUNKS;
            stop(train);
            return null;
        }
        if (drivers.hasDriver(train)) return StopReason.DRIVER_PRESENT;
        return activate(train, speed);
    }

    public StopReason reverse(TrainConsist train) {
        if (drivers.hasDriver(train)) return StopReason.DRIVER_PRESENT;
        if (train.running()) return StopReason.CONSIST_NOT_STOPPED;
        // Reversing an incomplete consist changes only the saved command direction, not its recovery state.
        if (train.snapshotsComplete()) stop(train, StopReason.STOPPED);
        train.reverseConfiguredSpeed();
        savedData.setDirty();
        return null;
    }

    public StopReason dismantleFailure(TrainEntity entity) {
        data();
        var train = trains.get(entityTrains.get(entity.getUUID()));
        if (train == null) return null;
        if (train.waitingForChunks()) return StopReason.WAITING_FOR_CHUNKS;
        if (drivers.hasDriver(train)) return StopReason.DRIVER_PRESENT;
        return passengers.hasPassenger(train) ? StopReason.PASSENGER_PRESENT : null;
    }

    public StopReason changeModel(TrainEntity entity, ResourceLocation modelId) {
        var model = VehicleCatalog.find(modelId);
        if (model == null) return StopReason.MISSING_MODEL;
        try {
            var train = registered(entity);
            var selected = train.member(entity.getUUID());
            requireReady(train);
            if (!occupiedCars(train).isEmpty()) return StopReason.PASSENGER_PRESENT;
            if (selected.modelId().equals(modelId)) {
                var current = train.virtual.position.cars().get(train.memberIndex(selected.entityId()));
                if (!proxyReady(current, current.bounds())) return StopReason.UNLOADED_AREA;
                return null;
            }

            var newSpec = model.motionSpec();
            double[] shifts = new double[2];
            for (var end : TrainCarEnd.values()) {
                var peer = train.peer(selected.entityId(), end);
                if (peer == null) continue;
                var neighbor = train.member(peer.vehicle());
                var neighborSpec = VehicleCatalog.find(neighbor.modelId()).motionSpec();
                double gap = Math.max(newSpec.defaultCouplerGap(), neighborSpec.defaultCouplerGap());
                int side = selected.direction() * end.sign();
                double neighborOffset = selected.offset() + selected.direction() * end.offset(newSpec)
                        + side * gap - neighbor.direction() * peer.end().offset(neighborSpec);
                shifts[(side + 1) / 2] = neighborOffset - neighbor.offset();
            }

            // Translate each side together, then express the new positions relative to the original reference car.
            int selectedIndex = train.formationIndex(selected.entityId());
            double referenceShift = sideShift(train, train.cars().getFirst(), selectedIndex, shifts);
            var members = new ArrayList<TrainCarState>(train.cars().size());
            for (var car : train.cars()) {
                double offset = car.offset() + sideShift(train, car, selectedIndex, shifts) - referenceShift;
                if (!Double.isFinite(offset)) return StopReason.INSUFFICIENT_ROUTE;
                members.add(new TrainCarState(car.entityId(), car == selected ? modelId : car.modelId(),
                        offset, car.reversed(), car.anchor(), car.previousTrainId()));
            }
            var changed = new TrainConsist(train.id(), members, train.configuredSpeed(), train.couplings());
            TrainRouteWindow window;
            try {
                window = train.window().extendForAdjustment(graph, train, changed, train.progress() + referenceShift);
            } catch (IllegalArgumentException exception) {
                return StopReason.TURNOUT_ROUTE_UNAVAILABLE;
            }
            double reference = window.progress() + referenceShift;
            var range = TrainMotion.range(window.route().getLength(), members);
            if (!range.contains(reference)) {
                if (TrainMotion.sameDistance(reference, range.min())) reference = range.min();
                else if (TrainMotion.sameDistance(reference, range.max())) reference = range.max();
                else return StopReason.INSUFFICIENT_ROUTE;
            }
            changed.setWindow(window.copyAt(graph, reference));
            var candidate = TrainMotion.calculate(changed, reference);
            var areas = new ArrayList<AABB>(members.size());
            for (int i = 0; i < members.size(); i++) {
                var car = train.cars().get(i);
                var destination = candidate.cars().get(i);
                var area = train.virtual.areas.get(i);
                if (car == selected) {
                    if (!TrainMotion.matchesAt(changed.window(), selected, destination.progress())) {
                        return StopReason.INVALID_ANCHOR;
                    }
                } else if (sideShift(train, car, selectedIndex, shifts) != 0) {
                    area = modelChangeSweep(changed, window.progress(), car, destination, area);
                }
                areas.add(area.minmax(destination.bounds()));
            }
            var intervals = TrackOccupancyManager.footprint(changed, reference);
            var sweptIntervals = new ArrayList<>(occupancy.intervals(train.id()));
            sweptIntervals.addAll(intervals);
            checkPath(changed, reference, TrainRouteWindow.context(train, false));
            validateOperation(train, candidate, areas, selected.entityId());
            var protection = reservations.query(areas, sweptIntervals);

            var owners = memberIds(train);
            protection.acquire(owners);
            train.stop(StopReason.STOPPED);
            train.setWindow(changed.window());
            entity.setModelId(modelId);
            saveCandidate(train, candidate, intervals);
            train.dynamics().resetBrakes(train.cars());
            updateProxies(train, true);
            savedData.remember(entity);
            reservations.releaseOutside(owners, train.virtual.areas, intervals);
            return null;
        } catch (StateException exception) {
            return exception.reason();
        }
    }

    private static double sideShift(TrainConsist train, TrainCarState car, int selectedIndex, double[] shifts) {
        int side = Integer.compare(train.formationIndex(car.entityId()), selectedIndex);
        return side == 0 ? 0 : shifts[(side + 1) / 2];
    }

    private static AABB modelChangeSweep(TrainConsist train, double originalReference, TrainCarState car,
                                         CarPose destination, AABB start) {
        var model = VehicleCatalog.find(car.modelId());
        var spec = model.motionSpec();
        int direction = car.direction();
        var range = VehiclePoseSolver.range(train.route().getLength(), spec, direction);
        double at = TrainMotion.carProgress(originalReference, car.offset(), range);
        var offsets = List.of(0.0, direction * spec.frontBogieOffset(), direction * spec.rearBogieOffset());
        var swept = start;
        while (at != destination.progress()) {
            at = TrainMotion.nextStep(train.route(), train.sampler(), offsets, at, destination.progress());
            var bounds = at == destination.progress() ? destination.bounds()
                    : TrainMotion.solveCar(train.window(), car, at, model).bounds();
            swept = swept.minmax(bounds);
        }
        return swept;
    }

    /** A manual push validates its complete sweep before committing any position or reservation. */
    public StopReason nudge(TrainEntity entity, boolean forward) {
        try {
            var train = registered(entity);
            requireReady(train);
            var motion = TrainMotion.prepare(train);
            double target = train.progress() + (forward ? 0.5 : -0.5) * train.member(entity.getUUID()).direction();
            if (!motion.range().contains(target)) return StopReason.END_OF_ROUTE;
            var areas = new ArrayList<>(train.virtual.areas);
            double progress = train.progress();
            var context = TrainRouteWindow.context(train, false);
            Candidate candidate;
            do {
                double next = TrainMotion.nextStep(train.route(), train.sampler(), motion.sampleOffsets(), progress, target);
                if (train.window().turnoutMovement(graph).requiresThrow(motion, progress, next)) {
                    return StopReason.TURNOUT_ROUTE_UNAVAILABLE;
                }
                candidate = motion.calculate(train, next);
                checkPath(train, next, context);
                for (int i = 0; i < areas.size(); i++) areas.set(i, areas.get(i).minmax(candidate.cars().get(i).bounds()));
                progress = next;
            } while (progress != target);
            validateOperation(train, candidate, areas, entity.getUUID());
            var intervals = motion.footprint(target);
            reservations.query(areas, intervals).acquire(memberIds(train));
            double movement = target - train.progress();
            saveCandidate(train, candidate, intervals);
            train.recordMovement(movement);
            updateProxies(train);
            reservations.releaseOutside(memberIds(train), train.virtual.areas, intervals);
            tryAutoCouple(train, autoCouplingVehicles());
            return null;
        } catch (StateException exception) {
            return exception.reason();
        }
    }

    public StopReason couple(TrainEntity reference, TrainEntity other) {
        return couple(reference, other, false);
    }

    private StopReason couple(TrainEntity reference, TrainEntity other, boolean automatic) {
        if (reference == other || reference.level() != level || other.level() != level) return StopReason.COUPLING_REJECTED;
        try {
            var first = registered(reference);
            var second = registered(other);
            if (first == second) return StopReason.COUPLING_REJECTED;
            if (!automatic) {
                if (drivers.hasDriver(first) || drivers.hasDriver(second)) return StopReason.DRIVER_PRESENT;
                requireStopped(first);
                requireStopped(second);
            }
            var firstModel = VehicleCatalog.find(reference.getModelId());
            var secondModel = VehicleCatalog.find(other.getModelId());
            if (firstModel == null || secondModel == null) return StopReason.MISSING_MODEL;
            var firstSpec = firstModel.motionSpec();
            var secondSpec = secondModel.motionSpec();
            double gap = Math.max(firstSpec.defaultCouplerGap(), secondSpec.defaultCouplerGap());
            var pairs = couplingPairs(reference, other, first, second, firstSpec, secondSpec, automatic);
            // Stable sorting retains rear/rear, rear/front, front/rear, front/front order for ties.
            pairs.sort(Comparator.comparingDouble(CouplerPair::distanceSquared));
            if (pairs.isEmpty() || !(pairs.getFirst().distanceSquared() <= (gap + 1) * (gap + 1))) {
                return StopReason.COUPLING_REJECTED;
            }
            if (!automatic) requireOperationReady(first, second);
            validateFormation(first);
            validateFormation(second);
            StopReason failure = StopReason.COUPLING_REJECTED;
            for (var pair : pairs) {
                if (!(pair.distanceSquared() <= (gap + 1) * (gap + 1))) continue;
                StopReason reason;
                try {
                    reason = couplePair(reference, other, first, second, pair, gap, automatic);
                } catch (StateException exception) {
                    reason = exception.reason();
                }
                if (reason == null) return null;
                if (failure == StopReason.COUPLING_REJECTED) failure = reason;
            }
            return failure;
        } catch (StateException exception) {
            return exception.reason();
        }
    }

    private StopReason couplePair(TrainEntity reference, TrainEntity other, TrainConsist first, TrainConsist second,
                                  CouplerPair pair, double gap, boolean automatic) {
        var a = first.member(reference.getUUID());
        var b = second.member(other.getUUID());
        var firstSpec = VehicleCatalog.find(a.modelId()).motionSpec();
        var secondSpec = VehicleCatalog.find(b.modelId()).motionSpec();
        int direction = -a.direction() * pair.referenceEnd().sign() * b.direction() * pair.otherEnd().sign();
        double offset = a.offset() + a.direction() * (pair.referenceEnd().offset(firstSpec) + pair.referenceEnd().sign() * gap)
                - direction * (b.offset() + b.direction() * pair.otherEnd().offset(secondSpec));
        if (!Double.isFinite(offset)) return StopReason.COUPLING_REJECTED;
        var incoming = new ArrayList<TrainCarState>(second.cars().size());
        for (var car : second.cars()) {
            double translated = offset + direction * car.offset();
            if (!Double.isFinite(translated)) return StopReason.COUPLING_REJECTED;
            incoming.add(new TrainCarState(car.entityId(), car.modelId(), translated,
                    direction * car.direction() < 0, car.anchor(), car.previousTrainId()));
        }
        var members = new ArrayList<>(first.cars());
        members.addAll(incoming);
        var links = new ArrayList<>(first.couplings());
        links.addAll(second.couplings());
        links.add(new TrainCoupling(new TrainCoupling.End(a.entityId(), pair.referenceEnd()),
                new TrainCoupling.End(b.entityId(), pair.otherEnd())));
        var combined = new TrainConsist(first.id(), members, first.configuredSpeed(), links);
        prepare(combined, true);
        double target = combined.progress() + offset;
        double from;
        try {
            from = TrainMotion.nearestDistance(combined.window(), second.anchor(), target, direction);
        } catch (IllegalArgumentException exception) {
            return StopReason.COUPLING_REJECTED;
        }
        if (Math.abs(target - from) > 0.5) return StopReason.COUPLING_REJECTED;
        var candidate = TrainMotion.calculate(combined, combined.progress());
        for (int i = 0; i < members.size(); i++) {
            var car = members.get(i);
            double at = i < first.cars().size() ? candidate.cars().get(i).progress()
                    : from + direction * second.cars().get(i - first.cars().size()).offset();
            if (!TrainMotion.matchesAt(combined.window(), car, at)) return StopReason.COUPLING_REJECTED;
        }
        var actual = new ArrayList<>(first.virtual.areas);
        actual.addAll(second.virtual.areas);
        var targetAreas = candidate.areas();
        var alignment = TrainMotion.swept(actual, targetAreas);
        var intervals = TrackOccupancyManager.footprint(combined, candidate.progress());
        checkPath(combined, combined.progress(), TrainRouteWindow.context(combined, false));

        // All incoming members move by the same route translation, including reversed members.
        var moving = new TrainConsist(second.id(), incoming, second.configuredSpeed() * direction, second.couplings());
        moving.setWindow(combined.window());
        var motion = TrainMotion.prepare(moving);
        double accepted = combined.progress() + (from - target);
        if (accepted < motion.range().min() && TrainMotion.sameDistance(accepted, motion.range().min())) accepted = motion.range().min();
        else if (accepted > motion.range().max() && TrainMotion.sameDistance(accepted, motion.range().max())) accepted = motion.range().max();
        double destination = combined.progress();
        var sweptIntervals = new ArrayList<>(intervals);
        sweptIntervals.addAll(couplingFootprint(combined, first.cars().size(), accepted - destination));
        var turnoutMovement = combined.window().turnoutMovement(graph);
        while (accepted != destination) {
            var sample = motion.calculate(moving, accepted);
            for (int i = 0; i < incoming.size(); i++) {
                int index = first.cars().size() + i;
                alignment.set(index, alignment.get(index).minmax(sample.cars().get(i).bounds()));
            }
            double next = TrainMotion.nextStep(combined.route(), combined.sampler(), motion.sampleOffsets(), accepted, destination);
            if (turnoutMovement.requiresThrow(motion, accepted, next)) return StopReason.TURNOUT_ROUTE_UNAVAILABLE;
            accepted = next;
        }
        validateOperation(combined, candidate, alignment, a.entityId(), b.entityId());
        reservations.acquire(memberIds(combined), alignment, sweptIntervals);
        remove(first);
        remove(second);
        put(combined);
        combined.virtual = new VirtualTrain(members.size());
        saveCandidate(combined, candidate, intervals);
        for (var car : members) {
            var equipment = savedData.vehicle(car.entityId());
            for (var end : TrainCarEnd.values()) equipment.setCouplingEnabled(end, false);
        }
        updateProxies(combined, true);
        reservations.releaseOutside(memberIds(combined), targetAreas, intervals);
        if (automatic) drivers.coupled(first, second, combined);
        couplingSound(reference, pair.referenceEnd(), other, pair.otherEnd());
        return null;
    }

    private static void couplingSound(TrainEntity reference, TrainCarEnd referenceEnd,
                                       TrainEntity other, TrainCarEnd otherEnd) {
        boolean first = VehicleCatalog.find(reference.getModelId()).ir().sounds().couple() != null;
        boolean second = VehicleCatalog.find(other.getModelId()).ir().sounds().couple() != null;
        if (first && (!second || reference.getUUID().compareTo(other.getUUID()) < 0)) {
            reference.recordIrCouplingSound(referenceEnd);
        } else if (second) {
            other.recordIrCouplingSound(otherEnd);
        }
    }

    private static List<TrackOccupancyManager.Interval> couplingFootprint(TrainConsist combined, int fixedCount, double adjustment) {
        double min = combined.progress(), max = min;
        for (int i = 0; i < combined.cars().size(); i++) {
            var car = combined.cars().get(i);
            var model = VehicleCatalog.find(car.modelId());
            double at = combined.progress() + car.offset() + (i < fixedCount ? 0 : adjustment);
            min = Math.min(min, at + TrackOccupancyManager.rear(model, car.direction()));
            max = Math.max(max, at + TrackOccupancyManager.front(model, car.direction()));
        }
        return TrackOccupancyManager.project(combined.route(), min, max);
    }

    public StopReason uncouple(TrainEntity member, TrainCarEnd end) {
        return uncouple(registered(member), member.getUUID(), end);
    }

    public StopReason uncouple(TrainConsist train, UUID vehicle, TrainCarEnd end) {
        try {
            requireStopped(train);
            requireOperationReady(train);
            validateFormation(train);
            var selected = new TrainCoupling.End(vehicle, end);
            var peer = train.peer(vehicle, end);
            if (peer == null) return StopReason.NOT_COUPLED;
            var links = train.couplings().stream().filter(link -> link.peer(selected) == null).toList();
            var parts = partition(train, train.cars(), links, train.window());
            // The split changes reference frames, never the physical placement of either half.
            for (var part : parts) {
                if (!TrainMotion.range(part).contains(part.progress())) return StopReason.INSUFFICIENT_ROUTE;
                part.virtual.position.checkCheckpoint(part.window());
                checkPath(part, part.progress(), TrainRouteWindow.context(part, false));
            }
            installParts(train, parts);
            reservations.refreshLoaded();
            savedData.vehicle(vehicle).setCouplingEnabled(end, false);
            savedData.vehicle(peer.vehicle()).setCouplingEnabled(peer.end(), false);
            drivers.split(train, parts);
            return null;
        } catch (StateException exception) {
            return exception.reason();
        }
    }

    /** Rail-relative reference for manual and automatic coupling. */
    private static TrackVector coupler(TrainEntity entity, VehicleMotionSpec spec, TrainCarEnd end) {
        // Undo the solver's model-origin lift in body space, including its rotation on slopes.
        var local = VehiclePose.Body.rotation(entity.getYRot(), entity.getXRot())
                .transform(new Vector3f(0, (float) -spec.trackDatum(), (float) end.offset(spec)));
        return new TrackVector(entity.getX() + local.x, entity.getY() + local.y, entity.getZ() + local.z);
    }

    private static double distanceSquared(TrackVector point, double x, double y, double z) {
        double dx = point.x() - x, dy = point.y() - y, dz = point.z() - z;
        return dx * dx + dy * dy + dz * dz;
    }

    private static ArrayList<CouplerPair> couplingPairs(TrainEntity reference, TrainEntity other,
                                                       TrainConsist first, TrainConsist second,
                                                       VehicleMotionSpec firstSpec, VehicleMotionSpec secondSpec, boolean automatic) {
        var pairs = new ArrayList<CouplerPair>(4);
        for (var a : new TrainCarEnd[]{TrainCarEnd.REAR, TrainCarEnd.FRONT}) {
            if (first.peer(reference.getUUID(), a) != null) continue;
            var point = coupler(reference, firstSpec, a);
            for (var b : new TrainCarEnd[]{TrainCarEnd.REAR, TrainCarEnd.FRONT}) {
                if (second.peer(other.getUUID(), b) != null
                        || automatic && !reference.isCouplingEnabled(a) && !other.isCouplingEnabled(b)) continue;
                var peer = coupler(other, secondSpec, b);
                pairs.add(new CouplerPair(a, b, distanceSquared(point, peer.x(), peer.y(), peer.z())));
            }
        }
        return pairs;
    }

    private static boolean hasFreeEnd(TrainConsist train, TrainEntity entity) {
        return train.couplingsReady() && (train.peer(entity.getUUID(), TrainCarEnd.FRONT) == null
                || train.peer(entity.getUUID(), TrainCarEnd.REAR) == null);
    }

    private List<TrainEntity> autoCouplingVehicles() {
        var vehicles = new ArrayList<TrainEntity>();
        boolean enabled = false;
        for (var id : loadedVehicles) {
            var train = trains.get(entityTrains.get(id));
            if (!canAutoCouple(train)) continue;
            if (level.getEntity(id) instanceof TrainEntity entity && !entity.isRemoved() && hasFreeEnd(train, entity)) {
                vehicles.add(entity);
                var vehicle = savedData.vehicle(id);
                for (var end : TrainCarEnd.values()) enabled |= train.peer(id, end) == null && vehicle.couplingEnabled(end);
            }
        }
        return enabled && vehicles.size() > 1 ? vehicles : List.of();
    }

    private static boolean canAutoCouple(TrainConsist train) {
        return train != null && train.snapshotsComplete() && train.virtual.position != null
                && !train.routeDirty() && !train.waitingForChunks();
    }

    private boolean couplersNear(TrainEntity firstEntity, TrainEntity secondEntity, double extra) {
        if (firstEntity.isRemoved() || secondEntity.isRemoved()) return false;
        var first = trains.get(entityTrains.get(firstEntity.getUUID()));
        var second = trains.get(entityTrains.get(secondEntity.getUUID()));
        if (first == second || !canAutoCouple(first) || !canAutoCouple(second)) return false;
        var firstSpec = VehicleCatalog.find(firstEntity.getModelId()).motionSpec();
        var secondSpec = VehicleCatalog.find(secondEntity.getModelId()).motionSpec();
        double radius = Math.max(firstSpec.defaultCouplerGap(), secondSpec.defaultCouplerGap()) + 1 + extra;
        return couplingPairs(firstEntity, secondEntity, first, second, firstSpec, secondSpec, true).stream()
                .anyMatch(pair -> pair.distanceSquared() <= radius * radius);
    }

    private boolean tryAutoCouple(TrainConsist train, List<TrainEntity> vehicles) {
        if (vehicles.isEmpty() || trains.get(train.id()) != train || !canAutoCouple(train)) return false;
        for (var car : train.cars()) {
            if (!loadedVehicles.contains(car.entityId()) || !(level.getEntity(car.entityId()) instanceof TrainEntity entity)
                    || !hasFreeEnd(train, entity)) continue;
            for (var other : vehicles) {
                if (couplersNear(entity, other, 0) && couple(entity, other, true) == null) return true;
            }
        }
        return false;
    }

    private void trackChanged(TrackSegmentChange change) {
        var segment = change.segment();
        drivers.trackChanged(segment);
        for (var train : trains.values()) {
            if (change.type() == TrackSegmentChange.Type.REMOVED
                    && (occupancy.occupies(train.id(), segment.id()) || (train.window() != null && train.window().occupies(segment.id(), train)))) {
                train.invalidate();
                stop(train, StopReason.TRACK_CHANGED);
            } else if (!train.routeDirty() && (train.usesNode(segment.startNodeId()) || train.usesNode(segment.endNodeId()))) {
                train.window().requestRefresh();
            }
        }
    }

    private void assemblyChanged(TrackAssemblyInstance assembly) {
        reservations.indexAssembly(assembly);
        Long previous = assemblyRevisions.put(assembly.id(), assembly.revision());
        if (previous == null || previous == assembly.revision()) return;
        drivers.assemblyChanged(assembly);
        for (var train : trains.values()) {
            if (train.routeDirty() || assembly.ports().values().stream().noneMatch(port -> train.usesNode(port.nodeId()))) continue;
            boolean occupiedPathClosed = !train.window().occupiedPathsEnabled(graph, train);
            if (occupiedPathClosed) {
                train.invalidate();
                stop(train, StopReason.TURNOUT_ROUTE_UNAVAILABLE);
            } else train.window().requestRefresh();
        }
    }

    private void assemblyRemoved(TrackAssemblyInstance assembly) {
        drivers.assemblyChanged(assembly);
        reservations.removeAssembly(assembly);
        assemblyRevisions.remove(assembly.id());
    }

    public void refreshTurnoutOccupancy() {
        data();
        graph();
        reservations.refreshLoaded();
    }

    private void prepareRepresentation(TrainConsist train) {
        if (train.virtual == null || train.virtual.position != null) return;
        if (train.stopReason() == StopReason.STOPPED || train.stopReason() == StopReason.INCOMPLETE_CONSIST) {
            initializePosition(train);
        }
    }

    private void initializePosition(TrainConsist train) {
        // Rebuild from saved anchors; an invalidated window cannot authorize a closed turnout.
        if (train.routeDirty() && train.window() != null) train.clearRoute();
        Candidate position;
        try {
            prepare(train, true);
            position = TrainMotion.calculate(train, train.progress());
            position.checkCheckpoint(train.window());
            for (var car : position.cars()) {
                if (!chunks.insideWorld(car.bounds())) throw new StateException(StopReason.INVALID_POSITION);
            }
            checkPath(train, train.progress(), TrainRouteWindow.context(train, false));
        } catch (StateException exception) {
            train.invalidate();
            throw exception;
        }
        train.dynamics().resetBrakes(train.cars());
        train.virtual.update(position, position.areas());
        var intervals = TrackOccupancyManager.footprint(train, train.progress());
        occupancy.update(train.id(), intervals);
        reservations.acquire(memberIds(train), train.virtual.areas, intervals);
    }

    /** Move only to the final accepted pose. Moving a tracked entity into an absent chunk would load it. */
    private void updateProxies(TrainConsist train) {
        updateProxies(train, false);
    }

    private void updateProxies(TrainConsist train, boolean snap) {
        var virtual = train.virtual;
        if (virtual.missing == train.cars().size()) return;
        var previous = performance.enter(Phase.VISIBILITY);
        boolean complete = true;
        for (int i = 0; i < train.cars().size(); i++) {
            performance.enter(Phase.VISIBILITY);
            var car = virtual.position.cars().get(i);
            var id = car.member().entityId();
            if (virtual.missing != 0 && !savedData.owns(id)) {
                complete = false;
                continue;
            }
            boolean present = loadedVehicles.contains(id);
            var existing = present ? level.getEntity(id) : null;
            // Occupied cars already passed the movement check and must survive tracking-view changes.
            if ((existing == null || !existing.isVehicle())
                    && (!chunks.watched(car.footprint(), !present) || !proxyReady(car, car.bounds()))) {
                if (existing instanceof TrainEntity entity && entity.dataManaged()) {
                    performance.enter(Phase.ENTITIES);
                    entity.remove(Entity.RemovalReason.UNLOADED_TO_CHUNK);
                    performance.recycled();
                }
                complete = false;
                continue;
            }
            if (!present) existing = level.getEntity(id);
            if (!(existing instanceof TrainEntity entity) || !entity.dataManaged()) {
                if (existing != null || level.getGameTime() < virtual.retryAt[i]) complete = false;
                else {
                    performance.enter(Phase.ENTITIES);
                    if (materialize(train, i)) performance.created();
                    else {
                        performance.rejected();
                        virtual.retryAt[i] = level.getGameTime() + PROXY_RETRY_TICKS;
                        complete = false;
                    }
                }
                continue;
            }
            if (!present) {
                loadedVehicles.add(id);
                attached.add(id);
            }
            performance.enter(Phase.SYNC);
            // A direct external move can leave the cached rail pose unchanged.
            boolean displaced = !snap && entity.getRailPose() == car.pose()
                    && (!entity.atRailPose(car.pose()) || !matchesAnchor(train, entity));
            if (displaced) {
                if (train.routeDirty() || !matches(entity, train, train.cars().get(i))
                        || entity.isVehicle() && (!proxyReady(car, car.bounds()) || !ridersReady(entity, car))) {
                    complete = false;
                    continue;
                }
                LOGGER.warn("Restoring vehicle {} in consist {} to its saved rail pose from {}",
                        id, train.id(), entity.position());
            }
            if (snap || displaced) {
                entity.setTrainId(train.id());
                entity.setRailAnchor(train.cars().get(i).anchor());
                entity.setRailPose(car.pose());
                entity.setOldPosAndRot();
            } else if (entity.getRailPose() != car.pose()) {
                entity.beginRailMotionTick();
                entity.setRailAnchor(train.cars().get(i).anchor());
                entity.advanceRailPose(car.pose());
                if (level.getGameTime() % 2 == 0 || !train.running()) entity.syncRailPose(train.running());
            }
        }
        if (complete) restored.add(train.id());
        else restored.remove(train.id());
        performance.enter(previous);
    }

    boolean pointReady(TrackVector p) {
        return chunks.entitiesReady(new ChunkPos(BlockPos.containing(p.x(), p.y(), p.z())));
    }

    private boolean proxyReady(CarPose car, AABB area) {
        return chunks.ready(area) && pointReady(car.pose().body().position());
    }

    private boolean materialize(TrainConsist train, int index) {
        var entity = train.virtual.createEntity(index, level, train, savedData);
        var pose = train.virtual.position.cars().get(index).pose();
        materializing = entity;
        try {
            if (!level.addFreshEntity(entity)) return false;
        } finally {
            materializing = null;
        }
        // Join listeners may have changed the world position since the ready-chunk check.
        if (!entity.atRailPose(pose)) {
            LOGGER.warn("Correcting vehicle {} displaced during entity creation", entity.getUUID());
            entity.setRailPose(pose);
            entity.setOldPosAndRot();
        }
        loadedVehicles.add(entity.getUUID());
        attached.add(entity.getUUID());
        return true;
    }

    private void tick() {
        boolean normal = level.tickRateManager().runsNormally();
        if (normal) performance.begin(level.getServer().getTickCount());
        try {
            tickTrains(normal);
        } finally {
            if (normal) performance.finish();
        }
    }

    private void tickTrains(boolean normal) {
        if (graph != null) reservations.refreshLoaded();
        performance.enter(Phase.PREPARE);
        if (!failedImports.isEmpty() && !level.noSave() && normal
                && level.getGameTime() % 100 == 0) {
            pending.addAll(failedImports);
        }
        registerPending();
        if (!normal) {
            publishRuntimeStates();
            return;
        }
        boolean scanNearby = level.getGameTime() % 10 == 0;
        drivers.tick();
        irControls.tick();
        var beforeCoupling = List.copyOf(trains.values());
        for (var train : beforeCoupling) {
            try {
                prepareRepresentation(train);
            } catch (StateException exception) {
                stop(train, exception.reason());
                LOGGER.warn("Cannot switch representation of consist {}: {}", train.id(), exception.reason());
            }
        }
        performance.enter(Phase.COUPLING);
        var couplingVehicles = autoCouplingVehicles();
        for (var train : beforeCoupling) tryAutoCouple(train, couplingVehicles);
        performance.enter(Phase.ROUTE);
        for (var train : List.copyOf(trains.values())) {
            if (trains.get(train.id()) != train) continue;
            boolean active = train.simulationActive();
            if (active) {
                train.beginMovementTick();
                if (train.waitingForChunks()) {
                    performance.enter(Phase.WAIT);
                    retryMovement(train);
                } else advance(train, couplingVehicles);
                performance.enter(Phase.ROUTE);
            }
            if (train.virtual != null && train.virtual.position != null && (active || scanNearby)
                    && trains.get(train.id()) == train) {
                updateProxies(train);
                if (active && train.simulationActive() && !drivers.hasDriver(train)) train.sleepIfSettled();
            }
        }
        performance.enter(Phase.SYNC);
        passengers.tick();
        drivers.publish();
        passengers.publish();
        publishRuntimeStates();
    }

    /** Publish the final complete-tick controls, including stationary and command-driven consists. */
    @SuppressWarnings("null") // A matching car belongs to a train, and only a matching car gets a formation index.
    private void publishRuntimeStates() {
        for (UUID id : loadedVehicles) {
            if (!(level.getEntity(id) instanceof TrainEntity entity) || entity.isRemoved()) continue;
            var train = trains.get(entityTrains.get(id));
            var car = train == null ? null : train.member(id);
            boolean front = train != null && train.peer(id, TrainCarEnd.FRONT) != null;
            boolean rear = train != null && train.peer(id, TrainCarEnd.REAR) != null;
            boolean member = car != null && matches(entity, train, car);
            int formationIndex = member ? train.formationIndex(id) : -1;
            int formationSize = formationIndex >= 0 ? train.cars().size() : 0;
            if (member && attached.contains(id) && entity.getRailAnchor() != null) {
                int direction = car.direction();
                var control = train.control();
                entity.setRuntimeState(new VehicleRuntimeState(direction * train.actualSpeed(), control.throttle(),
                        control.trainBrake(), control.emergencyBrake(), direction * control.reverser().direction(),
                        formationIndex, formationSize));
            } else {
                entity.setRuntimeState(VehicleRuntimeState.IDLE.withFormation(formationIndex, formationSize));
            }
            entity.updateIrState(front, rear);
        }
    }

    private boolean canResume(TrainConsist train) {
        return train.requestingPower() && (train.commandControlled() || drivers.hasDriver(train));
    }

    /** Probe the failed signed step, without running physics, throwing a turnout or acquiring reservations. */
    private void retryMovement(TrainConsist train) {
        if (!canResume(train)) {
            stop(train, StopReason.STOPPED);
            return;
        }
        try {
            var motion = TrainSimulation.maintainWindow(graph, train, occupancy);
            if (motion == null) motion = TrainMotion.prepare(train);
            var context = TrainRouteWindow.context(train, true);
            double at = train.progress();
            double requested = at + train.blockedStep();
            double target = Math.clamp(requested, motion.range().min(), motion.range().max());
            if (target == at || !TrainMotion.sameDistance(target, requested)) throw new StateException(StopReason.END_OF_ROUTE);
            double next = motion.nextBoundary(graph, at, target);
            if (!TrainMotion.sameDistance(next, target)) throw new StateException(StopReason.TRACK_CHANGED);
            checkPath(train, at, context);
            checkPath(train, next, context);
            validateTurnouts(motion, context, at, next, memberIds(train));
            var candidate = motion.calculate(train, next);
            var areas = TrainMotion.swept(train.virtual.areas, candidate.areas());
            if (occupiedReady(occupiedCars(train), candidate, areas)) {
                train.resumeFromChunks();
                chunks.notifyNearby(train, Component.translatable("commands.unrealtrainmod.train.chunks_resumed"));
            } else checkWaitTimeout(train);
        } catch (StateException exception) {
            stop(train, exception.reason());
        }
    }

    private boolean checkWaitTimeout(TrainConsist train) {
        if (!train.chunkWaitExpired(ServerConfig.CHUNK_WAIT_TIMEOUT_TICKS.get())) return false;
        if (!drivers.hasDriver(train)) {
            chunks.notifyNearby(train, Component.translatable("commands.unrealtrainmod.train.state.chunk_wait_timeout"));
        }
        stop(train, StopReason.CHUNK_WAIT_TIMEOUT);
        return true;
    }

    private List<TrainTurnoutMovement.Action> validateTurnouts(TrainMotion.Prepared motion,
            TrackTraversalContext context, double from, double to, List<UUID> owners) {
        try {
            var actions = motion.window().turnoutMovement(graph).propose(motion, context, from, to);
            for (var action : actions) {
                if (!reservations.canThrowTrailingPass(action.assemblyId(), owners)) {
                    throw new StateException(StopReason.TURNOUT_OCCUPIED);
                }
                graph.validateTrailingPass(action.assemblyId(), owners, action.pathId());
            }
            return actions;
        } catch (IllegalArgumentException exception) {
            throw new StateException(StopReason.TURNOUT_ROUTE_UNAVAILABLE, exception);
        }
    }

    private record OccupiedCar(int index, TrainEntity entity) {}

    /** Sample actual mounts once per movement tick, in candidate order, regardless of rider count. */
    private List<OccupiedCar> occupiedCars(TrainConsist train) {
        if (loadedVehicles.isEmpty()) return List.of();
        List<OccupiedCar> occupied = null;
        for (int i = 0; i < train.cars().size(); i++) {
            var id = train.cars().get(i).entityId();
            if (loadedVehicles.contains(id) && level.getEntity(id) instanceof TrainEntity entity && entity.isVehicle()) {
                if (occupied == null) occupied = new ArrayList<>();
                occupied.add(new OccupiedCar(i, entity));
            }
        }
        return occupied == null ? List.of() : occupied;
    }

    private boolean occupiedReady(List<OccupiedCar> occupied, Candidate candidate, List<AABB> sweep) {
        for (var mount : occupied) {
            var car = candidate.cars().get(mount.index());
            if (!proxyReady(car, sweep.get(mount.index())) || !ridersReady(mount.entity(), car)) return false;
        }
        return true;
    }

    private boolean ridersReady(TrainEntity entity, CarPose car) {
        // A custom walking plane can extend beyond the model bounds.
        for (var rider : entity.getPassengers()) {
            var seat = entity.passengerPosition(rider, car.pose().body());
            if (!car.bounds().contains(seat) && !pointReady(new TrackVector(seat.x, seat.y, seat.z))) return false;
        }
        return true;
    }

    /** A failed whole-tick probe must leave the fine path free to accept its valid prefix. */
    private TrainSimulation.Step tryStraightStep(TrainConsist train, TrainSimulation tick, List<OccupiedCar> occupied) {
        try {
            var step = tick.straightStep();
            if (step == null) return null;
            performance.enter(Phase.TURNOUT);
            var sweep = TrainMotion.swept(train.virtual.areas, step.actual());
            if (!checkStep(train, sweep, step.intervals(), step.candidate().progress(), tick.context()).isEmpty()) return null;
            if (!occupied.isEmpty()) performance.enter(Phase.VISIBILITY);
            return occupiedReady(occupied, step.candidate(), sweep) ? step : null;
        } catch (StateException exception) {
            return null;
        }
    }

    private void advance(TrainConsist train, List<TrainEntity> couplingVehicles) {
        double attemptedStep = 0;
        var owners = memberIds(train);
        try {
            var virtual = train.virtual;
            var occupied = occupiedCars(train);
            List<TrainEntity> couplingPeers = List.of();
            if (!couplingVehicles.isEmpty()) {
                performance.enter(Phase.COUPLING);
                var endVehicles = couplingVehicles.stream().filter(entity -> train.member(entity.getUUID()) != null
                        && hasFreeEnd(train, entity)).toList();
                couplingPeers = couplingVehicles.stream().filter(other -> endVehicles.stream()
                        .anyMatch(entity -> couplersNear(entity, other, TrainConsist.MAX_SPEED / 20))).toList();
            }
            performance.enter(Phase.ROUTE);
            var tick = new TrainSimulation(graph, train, occupancy, performance);
            while (tick.prepareStep()) {
                var step = !tick.moved() && couplingPeers.isEmpty() ? tryStraightStep(train, tick, occupied) : null;
                boolean fast = step != null;
                if (step == null) {
                    step = tick.fineStep();
                    performance.enter(Phase.TURNOUT);
                    double next = step.candidate().progress();
                    attemptedStep = next - train.progress();
                    var sweep = TrainMotion.swept(virtual.areas, step.actual());
                    var protection = checkStep(train, sweep, step.intervals(), next, tick.context());
                    var actions = validateTurnouts(tick.motion(), tick.context(), train.progress(), next, owners);
                    if (!occupied.isEmpty()) performance.enter(Phase.VISIBILITY);
                    if (!occupiedReady(occupied, step.candidate(), sweep)) {
                        throw new StateException(StopReason.UNLOADED_AREA);
                    }
                    performance.enter(Phase.TURNOUT);
                    protection.acquire(owners);
                    for (var action : actions) graph.throwTrailingPass(action.assemblyId(), action.pathId());
                }
                // Publish checkpoints and poses before turnout release notifies observers.
                if (tick.commit(step)) savedData.setDirty();
                performance.committed(fast);
                virtual.update(step.candidate(), step.actual());
                performance.enter(Phase.TURNOUT);
                reservations.releaseOutside(owners, step.actual(), step.intervals());
                if (!couplingPeers.isEmpty()) {
                    performance.enter(Phase.COUPLING);
                    updateProxies(train);
                    if (tryAutoCouple(train, couplingPeers)) return;
                }
            }
            boolean atEnd = tick.finishAndCheckEnd();
            if (atEnd) stop(train, StopReason.END_OF_ROUTE);
        } catch (StateException exception) {
            performance.enter(Phase.ROUTE);
            if (exception.reason() == StopReason.UNLOADED_AREA && attemptedStep != 0 && canResume(train)) {
                train.waitForChunks(attemptedStep);
                if (!checkWaitTimeout(train)) {
                    sync(train);
                    chunks.notifyNearby(train, Component.translatable("commands.unrealtrainmod.train.state.waiting_for_chunks"));
                }
            } else stop(train, exception.reason());
        }
    }
}
