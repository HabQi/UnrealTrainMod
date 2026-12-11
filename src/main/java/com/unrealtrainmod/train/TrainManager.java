/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.train;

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
import com.unrealtrainmod.train.map.TrainMapData;
import com.unrealtrainmod.vehicle.VehicleCatalog;
import com.unrealtrainmod.vehicle.VehicleDefinition;
import com.unrealtrainmod.vehicle.VehicleMotionSpec;
import com.unrealtrainmod.vehicle.VehiclePose;
import com.unrealtrainmod.vehicle.VehiclePoseSolver;
import com.unrealtrainmod.vehicle.VehicleRuntimeState;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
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
    private static final int RECOVERY_RETRY_TICKS = 20;
    private static final Map<ServerLevel, TrainManager> LEVELS = new IdentityHashMap<>();
    private final ServerLevel level;
    private final TrainDriverManager drivers;
    private final IrControlManager irControls;
    private final TrainPassengerManager passengers;
    private final Map<UUID, TrainConsist> trains = new HashMap<>();
    private final Map<UUID, UUID> entityTrains = new HashMap<>();
    private final Set<UUID> attached = new HashSet<>();
    // Recovery belongs to the consist, independently of individual entity tick ages.
    private final Set<UUID> restored = new HashSet<>();
    private final Set<UUID> pending = new HashSet<>();
    private final Map<UUID, Long> recoveryRetries = new LinkedHashMap<>();
    // Includes vehicles whose deferred registration has not run or has failed.
    private final Set<UUID> loadedVehicles = new LinkedHashSet<>();
    private TrainSavedData savedData;
    private StateException storageFailure;
    private TrackGraph graph;
    private TrackReservationManager reservations;
    private final TrackOccupancyManager occupancy = new TrackOccupancyManager();
    private final Consumer<TrackSegmentChange> listener = this::trackChanged;
    private final Map<UUID, Long> assemblyRevisions = new HashMap<>();
    private final Consumer<TrackAssemblyInstance> assemblyListener = this::assemblyChanged;
    private final Consumer<TrackAssemblyInstance> assemblyRemoveListener = this::assemblyRemoved;

    private record CarCandidate(TrainCarState member, TrainEntity entity, double progress,
                                VehiclePose pose, TrainAnchor anchor, AABB bounds) {}
    private record Candidate(double progress, List<CarCandidate> cars) {
        List<AABB> areas() { return cars.stream().map(CarCandidate::bounds).toList(); }
    }
    private record MovementStep(Candidate candidate, List<AABB> actual,
                                List<TrackOccupancyManager.Interval> intervals, TrackReservationManager.Query reservations) {}
    private record CouplerPair(TrainCarEnd referenceEnd, TrainCarEnd otherEnd, double distanceSquared) {}

    private TrainManager(ServerLevel level) {
        this.level = level;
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
        bus.addListener(TrainManager::entityJoined);
        bus.addListener(TrainManager::entityLeft);
        bus.addListener(TrainManager::levelTicked);
        bus.addListener(TrainManager::levelUnloaded);
        bus.addListener(TrainManager::serverStopped);
        bus.addListener(TrainManager::playerStartTracking);
        bus.addListener(TrainManager::playerClone);
        bus.addListener(TrainManager::playerLoggedOut);
    }

    private static void entityJoined(EntityJoinLevelEvent event) {
        if (event.getLevel() instanceof ServerLevel level && event.getEntity() instanceof TrainEntity entity) {
            // Joining can precede FULL chunk promotion. Do not access the world or data storage here.
            var manager = get(level);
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
        recoveryRetries.clear();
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
                    id -> occupancy.intervals(entityTrains.get(id)),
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

        private StateException(StopReason reason) {
            super(reason.name());
            this.reason = reason;
        }

        private StateException(StopReason reason, Throwable cause) {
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
        recoveryRetries.remove(train.id());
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
        if (train.cars().stream().anyMatch(car -> VehicleCatalog.find(car.modelId()) == null)) {
            throw new IllegalArgumentException("Missing saved vehicle model");
        }
        var snapshot = new TrainConsist(train.id(), train.cars(), train.configuredSpeed(), train.couplings());
        snapshot.setWindow(TrainRouteWindow.initial(tracks, train.anchor(), train));
        for (var car : train.cars()) {
            if (!TrainMotion.matchesAt(snapshot.window(), car, snapshot.progress() + car.offset())) {
                throw new IllegalArgumentException("Saved member anchors disagree");
            }
        }
        return TrackOccupancyManager.footprint(snapshot, snapshot.progress());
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
                var entity = level.getEntity(car.entityId()) instanceof TrainEntity value && !value.isRemoved() ? value : null;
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
                var train = state(entity);
                if (occupancy.intervals(train.id()).isEmpty()) seedOccupancy(train);
            }
        }
        reservations.refreshLoaded();
        if (segments.stream().anyMatch(id -> !occupancy.occupants(id).isEmpty())) {
            throw new TrackGraphException(TrackGraphException.Reason.VEHICLE_PRESENT);
        }
    }

    private void remove(TrainConsist train) {
        recoveryRetries.remove(train.id());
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

    private boolean reservationMemberConfirmed(UUID id) {
        var train = trains.get(entityTrains.get(id));
        if (train == null || !attached.contains(id) || !(level.getEntity(id) instanceof TrainEntity entity)) return false;
        var car = train.member(id);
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

    private TrainConsist state(TrainEntity entity) {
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
        if (!train.id().equals(entity.getTrainId())) entity.setTrainId(train.id());
        return train;
    }

    /** Membership-changing commands must not trigger migration or relocation during validation. */
    private TrainConsist registered(TrainEntity entity) {
        data();
        var train = trains.get(entityTrains.get(entity.getUUID()));
        if (train == null || entity.getTrainId() == null || !matches(entity, train, train.member(entity.getUUID()))) {
            throw new StateException(StopReason.MEMBER_MISMATCH);
        }
        return train;
    }

    public TrainCoupling.End couplingPeer(TrainEntity entity, TrainCarEnd end) {
        var train = registered(entity);
        if (!train.couplingsReady()) throw new StateException(StopReason.CONSIST_NOT_READY);
        return train.peer(entity.getUUID(), end);
    }

    private List<TrainEntity> loadedMembers(TrainConsist train) {
        var entities = new ArrayList<TrainEntity>(train.cars().size());
        for (var car : train.cars()) {
            if (!(level.getEntity(car.entityId()) instanceof TrainEntity entity) || entity.isRemoved()
                    || !attached.contains(car.entityId())) throw new StateException(StopReason.INCOMPLETE_CONSIST);
            if (!matches(entity, train, car)) throw new StateException(StopReason.MEMBER_MISMATCH);
            if (VehicleCatalog.find(car.modelId()) == null) throw new StateException(StopReason.MISSING_MODEL);
            entities.add(entity);
        }
        return entities;
    }

    public boolean memberLoaded(UUID entityId) {
        return level.getEntity(entityId) instanceof TrainEntity entity && !entity.isRemoved();
    }

    public boolean isRestored(TrainConsist train) { return restored.contains(train.id()); }

    boolean drivingReady(TrainConsist train) {
        if (!isRestored(train) || train.routeDirty()) return false;
        try {
            loadedMembers(train);
            return true;
        } catch (StateException exception) {
            return false;
        }
    }

    public TrainConsist knownTrain(UUID entityId) {
        data();
        return trains.get(entityTrains.get(entityId));
    }

    private List<TrainEntity> requireReady(TrainConsist train) {
        if (drivers.hasDriver(train)) throw new StateException(StopReason.DRIVER_PRESENT);
        return stoppedMembers(train);
    }

    private List<TrainEntity> stoppedMembers(TrainConsist train) {
        if (train.running() || train.commandControlled() && train.commandTarget() != 0) {
            throw new StateException(StopReason.CONSIST_NOT_STOPPED);
        }
        return readyMembers(train);
    }

    private List<TrainEntity> readyMembers(TrainConsist train) {
        var entities = loadedMembers(train);
        if (!isRestored(train) || train.routeDirty() || !train.couplingsReady()) throw new StateException(StopReason.CONSIST_NOT_READY);
        for (int i = 0; i < entities.size(); i++) {
            if (entities.get(i).hasInvalidAnchor()
                    || !Objects.equals(entities.get(i).getRailAnchor(), train.cars().get(i).anchor())) {
                throw new StateException(StopReason.CONSIST_NOT_READY);
            }
        }
        maintainWindow(train, entities);
        return entities;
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
        attached.remove(entityId);
        data();
        var train = trains.get(entityTrains.get(entityId));
        var reason = entity.getRemovalReason();
        boolean destroyed = reason != null && (reason.shouldDestroy() || reason == Entity.RemovalReason.CHANGED_DIMENSION);
        var oldWindow = train != null && isRestored(train) && !train.routeDirty() ? train.window() : null;
        if (train != null) {
            stop(train, StopReason.INCOMPLETE_CONSIST);
            train.clearRoute();
        }
        if (!destroyed) return;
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
        installParts(train, parts, false);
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
            if (window != null) part.setWindow(window.rebased(graph, window.progress(), group, part));
            parts.add(part);
        }
        return parts;
    }

    /** An unloaded member's entity NBT cannot be rewritten when destruction splits its consist. */
    private UUID previousTrainId(TrainCarState car, UUID original, UUID replacement) {
        if (original.equals(replacement) || memberLoaded(car.entityId())) return car.previousTrainId();
        return car.previousTrainId() != null ? car.previousTrainId() : original;
    }

    private void installParts(TrainConsist original, List<TrainConsist> parts, boolean ready) {
        remove(original);
        for (var part : parts) {
            put(part);
            for (var car : part.cars()) {
                if (level.getEntity(car.entityId()) instanceof TrainEntity entity && !entity.isRemoved()) {
                    entity.setTrainId(part.id());
                    if (!ready) {
                        attached.remove(car.entityId());
                        pending.add(car.entityId());
                    }
                }
            }
            if (part.window() != null) occupancy.update(part.id(), TrackOccupancyManager.footprint(part, part.progress()));
            if (ready) restored.add(part.id());
            sync(part);
        }
    }

    public TrainConsist info(TrainEntity entity) {
        var train = state(entity);
        if (attached.add(entity.getUUID())) restore(train);
        if (isRestored(train) && !train.routeDirty()) {
            try {
                maintainWindow(train, loadedMembers(train));
            } catch (StateException exception) {
                stop(train, exception.reason());
            }
        }
        return train;
    }

    private void prepare(TrainConsist train, List<TrainEntity> entities) {
        prepare(train, entities, true);
    }

    private void prepare(TrainConsist train, List<TrainEntity> entities, boolean existingFootprint) {
        var anchor = train.anchor();
        if (anchor == null) {
            throw new StateException(entities.getFirst().hasInvalidAnchor() ? StopReason.INVALID_ANCHOR : StopReason.UNBOUND);
        }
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

    /** Pure cache changes must preserve every committed checkpoint and never publish a new pose. */
    private void maintainWindow(TrainConsist train, List<TrainEntity> entities) {
        if (train.routeDirty()) throw new StateException(StopReason.TRACK_CHANGED);
        if (!TrainMotion.range(train).contains(train.progress())) throw new StateException(StopReason.INSUFFICIENT_ROUTE);
        try {
            var window = train.window().maintain(graph(), train);
            if (window == train.window()) return;
            var candidate = new TrainConsist(train.id(), train.cars(), train.configuredSpeed(), train.couplings());
            candidate.setWindow(window);
            checkCheckpoint(candidate, calculate(candidate, entities, candidate.progress()));
            train.setWindow(window);
            occupancy.update(train.id(), TrackOccupancyManager.footprint(train, train.progress()));
        } catch (IllegalArgumentException exception) {
            throw new StateException(StopReason.TRACK_CHANGED, exception);
        }
    }

    private CarCandidate solveCar(TrainConsist train, TrainCarState car, TrainEntity entity, double progress,
                                  VehicleDefinition model) {
        var spec = model.motionSpec();
        var solved = VehiclePoseSolver.solve(train.sampler(), progress, spec, car.direction());
        if (solved.failure() != null) throw new StateException(poseFailure(solved.failure()));
        var pose = solved.pose();
        return new CarCandidate(car, entity, progress, pose, TrainMotion.anchor(train.route(), train.sampler(), progress, car.direction()),
                protectedArea(model, solved));
    }

    private Candidate calculate(TrainConsist train, List<TrainEntity> entities, double progress) {
        return calculate(train, entities, progress, TrainMotion.prepare(train));
    }

    private Candidate calculate(TrainConsist train, List<TrainEntity> entities, double progress, TrainMotion.Prepared motion) {
        if (!motion.range().contains(progress)) throw new StateException(StopReason.INSUFFICIENT_ROUTE);
        var cars = new ArrayList<CarCandidate>(train.cars().size());
        for (int i = 0; i < train.cars().size(); i++) {
            var car = train.cars().get(i);
            var prepared = motion.cars().get(i);
            double local = TrainMotion.carProgress(progress, car.offset(), prepared.range());
            cars.add(solveCar(train, car, entities.get(i), local, prepared.model()));
        }
        return new Candidate(progress, List.copyOf(cars));
    }

    private static List<AABB> currentAreas(List<TrainEntity> entities) {
        return entities.stream().map(TrackReservationManager::area).toList();
    }

    private static List<AABB> swept(List<AABB> previous, List<AABB> next) {
        var areas = new ArrayList<AABB>(previous.size());
        for (int i = 0; i < previous.size(); i++) areas.add(previous.get(i).minmax(next.get(i)));
        return areas;
    }

    private MovementStep calculateStep(TrainConsist train, List<TrainEntity> entities, List<AABB> previous, double next,
                                       TrainMotion.Prepared motion, TrackTraversalContext context) {
        var candidate = calculate(train, entities, next, motion);
        var actual = candidate.areas();
        var areas = swept(previous, actual);
        var intervals = motion.footprint(next);
        var query = check(train, areas, intervals, next, context);
        return new MovementStep(candidate, actual, intervals, query);
    }

    /** Speculation stays read-only; a rejected whole-tick move falls back to the original substeps. */
    private MovementStep tryStraightStep(TrainConsist train, List<TrainEntity> entities, List<AABB> previous, double target,
                                         TrainMotion.Prepared motion, TrackTraversalContext context) {
        if (!TrainMotion.isSingleStraight(graph, motion, train.progress(), target)) return null;
        try {
            var start = calculate(train, entities, train.progress(), motion).areas();
            var step = calculateStep(train, entities, swept(previous, start), target, motion, context);
            if (!step.reservations().isEmpty()) return null;
            return step;
        } catch (StateException exception) {
            // Let the fine path accept its valid prefix and report the original stop reason.
            return null;
        }
    }

    private TrackReservationManager.Query check(TrainConsist train, List<AABB> areas, List<TrackOccupancyManager.Interval> intervals) {
        return check(train, areas, intervals, train.progress(), false);
    }

    private TrackReservationManager.Query check(TrainConsist train, List<AABB> areas, List<TrackOccupancyManager.Interval> intervals,
                                                double at, boolean candidates) {
        return check(train, areas, intervals, at, TrainRouteWindow.context(train, candidates));
    }

    private TrackReservationManager.Query check(TrainConsist train, List<AABB> areas, List<TrackOccupancyManager.Interval> intervals,
                                                double at, TrackTraversalContext context) {
        for (var area : areas) {
            var failure = areaFailure(area);
            if (failure != null) throw new StateException(failure);
        }
        if (!train.window().pathsEnabledAt(graph, train, at, context)) {
            throw new StateException(StopReason.TURNOUT_ROUTE_UNAVAILABLE);
        }
        return reservations.query(areas, intervals);
    }

    private void saveCandidate(TrainConsist train, Candidate candidate, List<TrackOccupancyManager.Interval> intervals) {
        var members = candidate.cars().stream().map(car -> car.member().withAnchor(car.anchor())).toList();
        if (!members.equals(train.cars())) {
            train.setCars(members);
            savedData.setDirty();
        }
        train.setProgress(candidate.progress());
        occupancy.update(train.id(), intervals);
    }

    private void commit(TrainConsist train, Candidate candidate, List<TrackOccupancyManager.Interval> intervals, boolean publish) {
        double movement = candidate.progress() - train.progress();
        saveCandidate(train, candidate, intervals);
        train.recordMovement(movement);
        for (var car : candidate.cars()) {
            car.entity().setRailAnchor(car.anchor());
            car.entity().advanceRailPose(car.pose());
        }
        if (publish) sync(train);
    }

    private void sync(TrainConsist train) {
        for (var car : train.cars()) {
            if (level.getEntity(car.entityId()) instanceof TrainEntity entity && !entity.isRemoved()) {
                entity.syncRailPose(train.actualSpeed() != 0);
            }
        }
    }

    private void stop(TrainConsist train, StopReason reason) {
        if (reason != StopReason.UNLOADED_AREA) recoveryRetries.remove(train.id());
        if (reason == StopReason.INCOMPLETE_CONSIST || reason == StopReason.MEMBER_MISMATCH || reason == StopReason.MISSING_MODEL) {
            restored.remove(train.id());
        }
        boolean keepDriver = reason == StopReason.END_OF_ROUTE && drivers.hasDriver(train);
        train.stop(reason, keepDriver);
        if (keepDriver) drivers.stoppedAtEnd(train);
        else drivers.close(train);
        sync(train);
    }

    /** Recovery never moves a subset of the consist; only unavailable areas are retried automatically. */
    private StopReason restore(TrainConsist train) {
        boolean waiting = recoveryRetries.remove(train.id()) != null;
        restored.remove(train.id());
        train.stop(StopReason.STOPPED);
        train.clearRoute();
        try {
            var entities = loadedMembers(train);
            prepare(train, entities);
            var candidate = calculate(train, entities, train.progress());
            checkCheckpoint(train, candidate);
            var areas = new ArrayList<AABB>(entities.size());
            var relocate = new ArrayList<Boolean>(entities.size());
            for (var car : candidate.cars()) {
                boolean move = car.entity().hasInvalidAnchor()
                        || !TrainMotion.matchesAt(train.window(), car.member().withAnchor(car.entity().getRailAnchor()), car.progress());
                relocate.add(move);
                areas.add(move ? car.bounds() : TrackReservationManager.area(car.entity()));
            }
            reservations.refreshLoaded();
            var intervals = TrackOccupancyManager.footprint(train, candidate.progress());
            check(train, areas, intervals);
            reservations.acquire(memberIds(train), areas, intervals);
            saveCandidate(train, candidate, intervals);
            for (int i = 0; i < candidate.cars().size(); i++) {
                var car = candidate.cars().get(i);
                car.entity().setRailAnchor(car.anchor());
                if (relocate.get(i)) {
                    LOGGER.info("Restoring vehicle {} of consist {} to {}", car.member().entityId(), train.id(), car.anchor());
                    car.entity().advanceRailPose(car.pose());
                    car.entity().resetRailPoseHistory();
                    car.entity().setOldPosAndRot();
                }
            }
            reservations.releaseOutside(memberIds(train), areas, intervals);
            train.dynamics().resetBrakes(train.cars());
            restored.add(train.id());
            sync(train);
            return null;
        } catch (StateException exception) {
            stop(train, exception.reason());
            if (exception.reason() == StopReason.UNLOADED_AREA) {
                recoveryRetries.put(train.id(), level.getGameTime() + RECOVERY_RETRY_TICKS);
                if (!waiting) LOGGER.debug("Consist {} recovery waiting for entity-ticking chunks", train.id());
            }
            return exception.reason();
        }
    }

    private static void checkCheckpoint(TrainConsist train, Candidate candidate) {
        for (var car : candidate.cars()) {
            if (!TrainMotion.matchesAt(train.window(), car.member(), car.progress())) {
                throw new StateException(StopReason.INVALID_ANCHOR);
            }
        }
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
        if (previous != null && drivers.hasDriver(previous)) return StopReason.DRIVER_PRESENT;
        if (previous != null && previous.cars().size() > 1) return StopReason.UNCOUPLE_REQUIRED;
        var train = single(entity, previous == null ? UUID.randomUUID() : previous.id(), anchor,
                previous == null ? TrainConsist.DEFAULT_SPEED : previous.configuredSpeed());
        try {
            prepare(train, List.of(entity), false);
            var candidate = calculate(train, List.of(entity), train.progress());
            var car = candidate.cars().getFirst();
            var areas = candidate.areas();
            reservations.refreshLoaded();
            var intervals = TrackOccupancyManager.footprint(train, candidate.progress());
            check(train, areas, intervals);
            var p = car.pose().body().position();
            if (!allowed.test(BlockPos.containing(p.x(), p.y(), p.z()))) return StopReason.INVALID_POSITION;
            entity.setTrainId(train.id());
            entity.setRailAnchor(car.anchor());
            entity.setRailPose(car.pose());
            entity.setOldPosAndRot();
            if (spawn && !level.addFreshEntity(entity)) {
                pending.remove(entity.getUUID());
                loadedVehicles.remove(entity.getUUID());
                return StopReason.INVALID_POSITION;
            }
            if (spawn) train.setControl(TrainControlProfile.control(0, 0, train.control().reverser(), false));
            put(train);
            saveCandidate(train, candidate, intervals);
            attached.add(entity.getUUID());
            restored.add(train.id());
            pending.remove(entity.getUUID());
            reservations.acquire(memberIds(train), areas, intervals);
            reservations.releaseOutside(memberIds(train), areas, intervals);
            return null;
        } catch (StateException exception) {
            return exception.reason();
        }
    }

    public StopReason start(TrainEntity entity) {
        var train = state(entity);
        if (drivers.hasDriver(train)) return StopReason.DRIVER_PRESENT;
        return activate(train, entity, train.configuredSpeed());
    }

    /** Validates/refreshes the route without replacing current speed or control inputs. */
    private StopReason activate(TrainConsist train, TrainEntity entity, Double commandTarget) {
        attached.add(entity.getUUID());
        if (!isRestored(train)) {
            var failure = restore(train);
            if (failure != null) return failure;
        }
        if (commandTarget != null) train.startCommand(commandTarget);
        try {
            var entities = loadedMembers(train);
            if (train.routeDirty()) prepare(train, entities);
            maintainWindow(train, entities);
            var candidate = calculate(train, entities, train.progress());
            checkCheckpoint(train, candidate);
            var actual = candidate.areas();
            var areas = swept(currentAreas(entities), actual);
            reservations.refreshLoaded();
            var intervals = TrackOccupancyManager.footprint(train, candidate.progress());
            check(train, areas, intervals, candidate.progress(), true);
            reservations.acquire(memberIds(train), areas, intervals);
            commit(train, candidate, intervals, true);
            reservations.releaseOutside(memberIds(train), actual, intervals);
            return null;
        } catch (StateException exception) {
            stop(train, exception.reason());
            return exception.reason();
        }
    }

    TrainConsist prepareDriving(TrainEntity entity) {
        var train = state(entity);
        var failure = activate(train, entity, null);
        if (failure != null) throw new StateException(failure);
        return train;
    }

    public void stop(TrainEntity entity) {
        var train = info(entity);
        stop(train, isRestored(train) ? StopReason.STOPPED : train.stopReason());
    }

    public StopReason setSpeed(TrainEntity entity, double speed) {
        if (!Double.isFinite(speed) || Math.abs(speed) > TrainConsist.MAX_SPEED) {
            throw new IllegalArgumentException("blocksPerSecond must be finite and within [-100, 100]");
        }
        var train = state(entity);
        if (drivers.hasDriver(train)) return StopReason.DRIVER_PRESENT;
        if (speed != 0) {
            train.setConfiguredSpeed(speed);
            savedData.setDirty();
        }
        return activate(train, entity, speed);
    }

    public StopReason reverse(TrainEntity entity) {
        var train = info(entity);
        if (drivers.hasDriver(train)) return StopReason.DRIVER_PRESENT;
        if (train.running()) return StopReason.CONSIST_NOT_STOPPED;
        stop(train, StopReason.STOPPED);
        train.setConfiguredSpeed(-train.configuredSpeed());
        train.setControl(new TrainControlState(train.configuredSpeed() > 0 ? TrainControlState.Reverser.FORWARD
                : TrainControlState.Reverser.REVERSE, 0, 1, false));
        savedData.setDirty();
        return null;
    }

    public StopReason dismantleFailure(TrainEntity entity) {
        data();
        var train = trains.get(entityTrains.get(entity.getUUID()));
        if (train == null) return null;
        if (drivers.hasDriver(train)) return StopReason.DRIVER_PRESENT;
        return passengers.hasPassenger(train) ? StopReason.PASSENGER_PRESENT : null;
    }

    public StopReason changeModel(TrainEntity entity, ResourceLocation modelId) {
        var model = VehicleCatalog.find(modelId);
        if (model == null) return StopReason.MISSING_MODEL;
        try {
            var train = registered(entity);
            var selected = train.member(entity.getUUID());
            if (selected.modelId().equals(modelId)) return null;
            var entities = requireReady(train);
            if (entities.stream().anyMatch(Entity::isVehicle)) return StopReason.PASSENGER_PRESENT;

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
            var members = new ArrayList<TrainCarState>(entities.size());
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
            var candidate = calculate(changed, entities, reference);
            var areas = new ArrayList<AABB>(entities.size());
            for (int i = 0; i < entities.size(); i++) {
                var car = train.cars().get(i);
                var destination = candidate.cars().get(i);
                var area = TrackReservationManager.area(destination.entity());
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
            var protection = check(changed, areas, sweptIntervals, reference, TrainRouteWindow.context(train, false));

            var owners = memberIds(train);
            protection.acquire(owners);
            train.stop(StopReason.STOPPED);
            train.setWindow(changed.window());
            entity.setModelId(modelId);
            saveCandidate(train, candidate, intervals);
            train.dynamics().resetBrakes(train.cars());
            for (var car : candidate.cars()) {
                car.entity().setRailAnchor(car.anchor());
                car.entity().setRailPose(car.pose());
                car.entity().setOldPosAndRot();
            }
            reservations.releaseOutside(owners, candidate.areas(), intervals);
            return null;
        } catch (StateException exception) {
            return exception.reason();
        }
    }

    private static double sideShift(TrainConsist train, TrainCarState car, int selectedIndex, double[] shifts) {
        int side = Integer.compare(train.formationIndex(car.entityId()), selectedIndex);
        return side == 0 ? 0 : shifts[(side + 1) / 2];
    }

    private AABB modelChangeSweep(TrainConsist train, double originalReference, TrainCarState car,
                                  CarCandidate destination, AABB start) {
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
                    : solveCar(train, car, destination.entity(), at, model).bounds();
            swept = swept.minmax(bounds);
        }
        return swept;
    }

    /** A manual push validates its complete sweep before committing any position or reservation. */
    public StopReason nudge(TrainEntity entity, boolean forward) {
        try {
            var train = registered(entity);
            var entities = requireReady(train);
            var motion = TrainMotion.prepare(train);
            double target = train.progress() + (forward ? 0.5 : -0.5) * train.member(entity.getUUID()).direction();
            if (!motion.range().contains(target)) return StopReason.END_OF_ROUTE;
            var previous = currentAreas(entities);
            var areas = new ArrayList<>(previous);
            double progress = train.progress();
            var context = TrainRouteWindow.context(train, false);
            MovementStep step;
            do {
                double next = TrainMotion.nextStep(train.route(), train.sampler(), motion.sampleOffsets(), progress, target);
                if (train.window().turnoutMovement(graph).requiresThrow(motion, progress, next)) {
                    return StopReason.TURNOUT_ROUTE_UNAVAILABLE;
                }
                step = calculateStep(train, entities, previous, next, motion, context);
                for (int i = 0; i < areas.size(); i++) areas.set(i, areas.get(i).minmax(step.actual().get(i)));
                previous = step.actual();
                progress = next;
            } while (progress != target);
            var candidate = step.candidate();
            var intervals = motion.footprint(target);
            var query = check(train, areas, intervals, target, false);
            query.acquire(memberIds(train));
            commit(train, candidate, intervals, true);
            reservations.releaseOutside(memberIds(train), candidate.areas(), intervals);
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
            List<TrainEntity> firstEntities, secondEntities;
            if (automatic) {
                firstEntities = readyMembers(first);
                secondEntities = readyMembers(second);
            } else {
                firstEntities = requireReady(first);
                secondEntities = requireReady(second);
            }
            var firstSpec = VehicleCatalog.find(reference.getModelId()).motionSpec();
            var secondSpec = VehicleCatalog.find(other.getModelId()).motionSpec();
            double gap = Math.max(firstSpec.defaultCouplerGap(), secondSpec.defaultCouplerGap());
            var pairs = couplingPairs(reference, other, first, second, automatic);
            // Stable sorting retains rear/rear, rear/front, front/rear, front/front order for ties.
            pairs.sort(Comparator.comparingDouble(CouplerPair::distanceSquared));
            StopReason failure = StopReason.COUPLING_REJECTED;
            for (var pair : pairs) {
                if (!(pair.distanceSquared() <= (gap + 1) * (gap + 1))) continue;
                StopReason reason;
                try {
                    reason = couplePair(reference, other, first, second, firstEntities, secondEntities, pair, gap, automatic);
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
                                  List<TrainEntity> firstEntities, List<TrainEntity> secondEntities,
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
        var entities = new ArrayList<>(firstEntities);
        entities.addAll(secondEntities);
        prepare(combined, entities);
        double target = combined.progress() + offset;
        double from;
        try {
            from = TrainMotion.nearestDistance(combined.window(), second.anchor(), target, direction);
        } catch (IllegalArgumentException exception) {
            return StopReason.COUPLING_REJECTED;
        }
        if (Math.abs(target - from) > 0.5) return StopReason.COUPLING_REJECTED;
        var candidate = calculate(combined, entities, combined.progress());
        for (int i = 0; i < members.size(); i++) {
            var car = members.get(i);
            double at = i < first.cars().size() ? candidate.cars().get(i).progress()
                    : from + direction * second.cars().get(i - first.cars().size()).offset();
            if (!TrainMotion.matchesAt(combined.window(), car, at)) return StopReason.COUPLING_REJECTED;
        }
        var actual = currentAreas(entities);
        var alignment = swept(actual, candidate.areas());
        var intervals = TrackOccupancyManager.footprint(combined, candidate.progress());
        var protection = check(combined, alignment, intervals);

        // All incoming members move by the same route translation, including reversed members.
        var moving = new TrainConsist(second.id(), incoming, second.configuredSpeed() * direction, second.couplings());
        moving.setWindow(combined.window());
        var motion = TrainMotion.prepare(moving);
        double accepted = combined.progress() + (from - target);
        if (accepted < motion.range().min() && TrainMotion.sameDistance(accepted, motion.range().min())) accepted = motion.range().min();
        else if (accepted > motion.range().max() && TrainMotion.sameDistance(accepted, motion.range().max())) accepted = motion.range().max();
        double destination = combined.progress();
        var previous = currentAreas(secondEntities);
        // Validate the start as well: a saved visual pose may differ from the route solution.
        var start = calculate(moving, secondEntities, accepted, motion);
        var startSweep = swept(previous, start.areas());
        var startIntervals = couplingFootprint(combined, first.cars().size(), accepted - destination);
        check(combined, startSweep, startIntervals);
        previous = start.areas();
        var turnoutMovement = combined.window().turnoutMovement(graph);
        while (accepted != destination) {
            double next = TrainMotion.nextStep(combined.route(), combined.sampler(), motion.sampleOffsets(), accepted, destination);
            if (turnoutMovement.requiresThrow(motion, accepted, next)) return StopReason.TURNOUT_ROUTE_UNAVAILABLE;
            var step = calculate(moving, secondEntities, next, motion);
            var sweep = swept(previous, step.areas());
            var footprint = couplingFootprint(combined, first.cars().size(), next - destination);
            check(combined, sweep, footprint);
            previous = step.areas();
            accepted = next;
        }
        protection.acquire(memberIds(combined));
        remove(first);
        remove(second);
        put(combined);
        saveCandidate(combined, candidate, intervals);
        for (int i = 0; i < candidate.cars().size(); i++) {
            var car = candidate.cars().get(i);
            car.entity().setTrainId(combined.id());
            car.entity().setRailAnchor(car.anchor());
            car.entity().resetRailPoseHistory();
            if (i >= first.cars().size()) {
                car.entity().advanceRailPose(car.pose());
                car.entity().setOldPosAndRot();
            }
            for (var end : TrainCarEnd.values()) car.entity().setCouplingEnabled(end, false);
        }
        restored.add(combined.id());
        reservations.releaseOutside(memberIds(combined), candidate.areas(), intervals);
        if (automatic) drivers.coupled(first, second, combined);
        couplingSound(reference, pair.referenceEnd(), other, pair.otherEnd());
        sync(combined);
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
        try {
            var train = registered(member);
            if (!train.couplingsReady()) return StopReason.CONSIST_NOT_READY;
            var selected = new TrainCoupling.End(member.getUUID(), end);
            var peer = train.peer(member.getUUID(), end);
            if (peer == null) return StopReason.NOT_COUPLED;
            var members = stoppedMembers(train);
            var peerEntity = members.stream().filter(entity -> entity.getUUID().equals(peer.vehicle())).findFirst()
                    .orElseThrow(() -> new StateException(StopReason.CONSIST_NOT_READY));
            var links = train.couplings().stream().filter(link -> link.peer(selected) == null).toList();
            var parts = partition(train, train.cars(), links, train.window());
            // Validate both new coordinate frames before changing identity or driver ownership.
            for (var part : parts) {
                var partEntities = part.cars().stream().map(car -> (TrainEntity) level.getEntity(car.entityId())).toList();
                var candidate = calculate(part, partEntities, part.progress());
                checkCheckpoint(part, candidate);
                check(part, candidate.areas(), TrackOccupancyManager.footprint(part, part.progress()));
            }
            installParts(train, parts, true);
            reservations.refreshLoaded();
            member.setCouplingEnabled(end, false);
            peerEntity.setCouplingEnabled(peer.end(), false);
            drivers.split(train, parts);
            return null;
        } catch (StateException exception) {
            return exception.reason();
        }
    }

    /** Rail-relative coupling reference shared by item interaction and manual/automatic coupling. */
    private static TrackVector coupler(TrainEntity entity, VehicleMotionSpec spec, TrainCarEnd end) {
        // Undo the solver's model-origin lift in body space, including its rotation on slopes.
        var local = VehiclePose.Body.rotation(entity.getYRot(), entity.getXRot())
                .transform(new Vector3f(0, (float) -spec.trackDatum(), (float) end.offset(spec)));
        return new TrackVector(entity.getX() + local.x, entity.getY() + local.y, entity.getZ() + local.z);
    }

    public static TrainCarEnd nearestCoupler(TrainEntity entity, net.minecraft.world.phys.Vec3 position) {
        var model = VehicleCatalog.find(entity.getModelId());
        if (model == null) throw new StateException(StopReason.MISSING_MODEL);
        var front = coupler(entity, model.motionSpec(), TrainCarEnd.FRONT);
        var rear = coupler(entity, model.motionSpec(), TrainCarEnd.REAR);
        return distanceSquared(front, position.x, position.y, position.z) <= distanceSquared(rear, position.x, position.y, position.z)
                ? TrainCarEnd.FRONT : TrainCarEnd.REAR;
    }

    private static double distanceSquared(TrackVector point, double x, double y, double z) {
        double dx = point.x() - x, dy = point.y() - y, dz = point.z() - z;
        return dx * dx + dy * dy + dz * dz;
    }

    private static ArrayList<CouplerPair> couplingPairs(TrainEntity reference, TrainEntity other,
                                                       TrainConsist first, TrainConsist second, boolean automatic) {
        var firstSpec = VehicleCatalog.find(reference.getModelId()).motionSpec();
        var secondSpec = VehicleCatalog.find(other.getModelId()).motionSpec();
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
            if (train == null || !isRestored(train) || train.routeDirty()) continue;
            if (level.getEntity(id) instanceof TrainEntity entity && !entity.isRemoved() && hasFreeEnd(train, entity)) {
                vehicles.add(entity);
                for (var end : TrainCarEnd.values()) enabled |= train.peer(id, end) == null && entity.isCouplingEnabled(end);
            }
        }
        return enabled && vehicles.size() > 1 ? vehicles : List.of();
    }

    private boolean couplersNear(TrainEntity firstEntity, TrainEntity secondEntity, double extra) {
        if (firstEntity.isRemoved() || secondEntity.isRemoved()) return false;
        var first = trains.get(entityTrains.get(firstEntity.getUUID()));
        var second = trains.get(entityTrains.get(secondEntity.getUUID()));
        if (first == null || second == null || first == second || !isRestored(first) || !isRestored(second)
                || first.routeDirty() || second.routeDirty()) return false;
        var firstSpec = VehicleCatalog.find(firstEntity.getModelId()).motionSpec();
        var secondSpec = VehicleCatalog.find(secondEntity.getModelId()).motionSpec();
        double radius = Math.max(firstSpec.defaultCouplerGap(), secondSpec.defaultCouplerGap()) + 1 + extra;
        return couplingPairs(firstEntity, secondEntity, first, second, true).stream().anyMatch(pair -> pair.distanceSquared() <= radius * radius);
    }

    private boolean tryAutoCouple(TrainConsist train, List<TrainEntity> vehicles) {
        if (trains.get(train.id()) != train || !isRestored(train) || train.routeDirty()) return false;
        for (var car : train.cars()) {
            if (!(level.getEntity(car.entityId()) instanceof TrainEntity entity) || !hasFreeEnd(train, entity)) continue;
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

    /** Retry at most one complete consist per normal tick, in waiting order. */
    private void retryRecovery() {
        TrainConsist retry = null;
        long now = level.getGameTime();
        for (var iterator = recoveryRetries.entrySet().iterator(); iterator.hasNext();) {
            var entry = iterator.next();
            var train = trains.get(entry.getKey());
            if (train == null || isRestored(train) || train.stopReason() != StopReason.UNLOADED_AREA) {
                iterator.remove();
            } else if (entry.getValue() <= now) {
                retry = train;
                break;
            }
        }
        if (retry == null) return;
        var failure = restore(retry);
        if (failure == null) {
            LOGGER.info("Consist {} recovery completed after waiting for entity-ticking chunks", retry.id());
        } else if (failure != StopReason.UNLOADED_AREA) {
            LOGGER.warn("Consist {} recovery stopped: {}", retry.id(), failure);
        }
    }

    private void tick() {
        if (graph != null) reservations.refreshLoaded();
        for (UUID id : Set.copyOf(pending)) {
            pending.remove(id);
            if (level.getEntity(id) instanceof TrainEntity entity) {
                try {
                    var train = info(entity);
                    if (train.stopReason() != StopReason.STOPPED && train.stopReason() != StopReason.INCOMPLETE_CONSIST
                            && train.stopReason() != StopReason.UNLOADED_AREA) {
                        LOGGER.warn("Consist {} restored stopped: {}", train.id(), train.stopReason());
                    }
                } catch (StateException exception) {
                    LOGGER.warn("Vehicle {} could not be registered: {}", id, exception.reason());
                }
            }
        }
        if (!level.tickRateManager().runsNormally()) {
            publishRuntimeStates();
            return;
        }
        retryRecovery();
        drivers.tick();
        irControls.tick();
        var couplingVehicles = autoCouplingVehicles();
        for (var train : List.copyOf(trains.values())) tryAutoCouple(train, couplingVehicles);
        for (var train : List.copyOf(trains.values())) {
            if (trains.get(train.id()) == train && train.simulationActive()) advance(train, couplingVehicles);
        }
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

    private void advance(TrainConsist train, List<TrainEntity> couplingVehicles) {
        boolean moved = false;
        var owners = memberIds(train);
        try {
            var entities = loadedMembers(train);
            for (var entity : entities) entity.beginRailMotionTick();
            var endVehicles = entities.stream().filter(entity -> hasFreeEnd(train, entity)).toList();
            var couplingPeers = couplingVehicles.stream().filter(other -> endVehicles.stream()
                    .anyMatch(entity -> couplersNear(entity, other, TrainConsist.MAX_SPEED / 20))).toList();
            var previous = currentAreas(entities);
            maintainWindow(train, entities);
            var motion = TrainMotion.prepare(train);
            double oldSpeed = train.actualSpeed();
            double remaining = TrainDynamics.advance(train);
            double nextSpeed = train.actualSpeed();
            double acceleration = train.dynamics().acceleration(), grade = train.dynamics().grade();
            // The last braking tick still travels in the old direction before reaching zero.
            if (nextSpeed == 0 && oldSpeed != 0) train.dynamics().update(oldSpeed, acceleration, grade);
            double movementDirection = Math.signum(remaining);
            var context = TrainRouteWindow.context(train, true);
            boolean tryStraight = couplingPeers.isEmpty();
            while (remaining != 0 && train.simulationActive()) {
                maintainWindow(train, entities);
                if (motion.window() != train.window()) motion = TrainMotion.prepare(train);
                double progress = train.progress();
                check(train, previous, occupancy.intervals(train.id()), progress, context);
                var range = motion.range();
                double requested = progress + remaining;
                double target = Math.clamp(requested, range.min(), range.max());
                if (target == progress) break;
                MovementStep step = null;
                if (tryStraight) {
                    tryStraight = false;
                    step = tryStraightStep(train, entities, previous, target, motion, context);
                }
                List<TrainTurnoutMovement.Action> actions = List.of();
                if (step == null) {
                    double next = TrainMotion.nextStep(train.route(), train.sampler(), motion.sampleOffsets(), progress, target);
                    var turnoutMovement = train.window().turnoutMovement(graph);
                    next = turnoutMovement.nextBoundary(motion, progress, next);
                    step = calculateStep(train, entities, previous, next, motion, context);
                    try {
                        actions = turnoutMovement.propose(motion, context, progress, next);
                        for (var action : actions) {
                            if (!reservations.canThrowTrailingPass(action.assemblyId(), owners)) {
                                throw new StateException(StopReason.TURNOUT_OCCUPIED);
                            }
                            graph.validateTrailingPass(action.assemblyId(), owners, action.pathId());
                        }
                    } catch (IllegalArgumentException exception) {
                        throw new StateException(StopReason.TURNOUT_ROUTE_UNAVAILABLE, exception);
                    }
                }
                double next = step.candidate().progress();
                step.reservations().acquire(owners);
                for (var action : actions) graph.throwTrailingPass(action.assemblyId(), action.pathId());
                // Commit each accepted substep before release can restore a turnout and notify route observers.
                commit(train, step.candidate(), step.intervals(), false);
                moved = true;
                previous = step.actual();
                remaining = next == requested ? 0 : remaining - (next - progress);
                reservations.releaseOutside(owners, previous, step.intervals());
                if (tryAutoCouple(train, couplingPeers)) return;
            }
            if (train.simulationActive()) train.dynamics().update(nextSpeed, acceleration, grade);
            if (moved && (level.getGameTime() % 2 == 0 || oldSpeed != 0 && nextSpeed == 0)) sync(train);
            var range = motion.range();
            if ((movementDirection < 0 && train.progress() == range.min() && train.window().startBoundary())
                    || (movementDirection > 0 && train.progress() == range.max() && train.window().endBoundary())) {
                stop(train, StopReason.END_OF_ROUTE);
            }
        } catch (StateException exception) {
            stop(train, exception.reason());
        }
    }

    private static AABB protectedArea(VehicleDefinition model, VehiclePoseSolver.Result solved) {
        AABB bounds = solved.pose().bounds(model);
        for (var p : List.of(solved.frontTrackPosition(), solved.rearTrackPosition())) {
            bounds = bounds.minmax(new AABB(p.x(), p.y(), p.z(), p.x(), p.y(), p.z()));
        }
        return bounds.inflate(0.01);
    }

    /** Only non-loading status queries; include the complete body, bogies and entity-owning origin. */
    private StopReason areaFailure(AABB bounds) {
        var border = level.getWorldBorder();
        if (bounds.minY < level.getMinBuildHeight() || bounds.maxY > level.getMaxBuildHeight()
                || bounds.minX < border.getMinX() || bounds.maxX > border.getMaxX()
                || bounds.minZ < border.getMinZ() || bounds.maxZ > border.getMaxZ()) return StopReason.INVALID_POSITION;
        int minX = (int) Math.floor(bounds.minX / 16), maxX = (int) Math.floor(Math.nextDown(bounds.maxX) / 16);
        int minZ = (int) Math.floor(bounds.minZ / 16), maxZ = (int) Math.floor(Math.nextDown(bounds.maxZ) / 16);
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                if (!level.getChunkSource().hasChunk(x, z)
                        || !level.isPositionEntityTicking(new BlockPos(x << 4, level.getMinBuildHeight(), z << 4))) {
                    return StopReason.UNLOADED_AREA;
                }
            }
        }
        return null;
    }

    private static StopReason poseFailure(VehiclePoseSolver.Failure failure) {
        return switch (failure) {
            case INSUFFICIENT_ROUTE -> StopReason.INSUFFICIENT_ROUTE;
            case DEGENERATE_GEOMETRY -> StopReason.DEGENERATE_GEOMETRY;
        };
    }
}
