/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.train;

import com.unrealtrainmod.track.path.TrackPathSampler;
import com.unrealtrainmod.track.path.TrackRoute;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Persistent members, coupler chain and server-owned runtime state for a complete consist. */
public final class TrainConsist {
    /** Sent as ordinals. Reordering or removing reasons requires a network protocol bump. */
    public enum StopReason {
        STOPPED, END_OF_ROUTE, UNLOADED_AREA, INVALID_POSITION, TRACK_CHANGED,
        INVALID_ANCHOR, MISSING_MODEL, STORAGE_ERROR, UNBOUND,
        INSUFFICIENT_ROUTE, DEGENERATE_GEOMETRY, TURNOUT_OCCUPIED, TURNOUT_ROUTE_UNAVAILABLE,
        MEMBER_MISMATCH, INCOMPLETE_CONSIST, CONSIST_NOT_STOPPED, CONSIST_NOT_READY,
        COUPLING_REJECTED, UNCOUPLE_REQUIRED, TURNOUT_OPERATION_BLOCKED, NOT_COUPLED, DRIVER_PRESENT,
        PASSENGER_PRESENT, WAITING_FOR_CHUNKS, CHUNK_WAIT_TIMEOUT
    }

    public static final double DEFAULT_SPEED = 4;
    public static final double MAX_SPEED = 100;
    private final UUID id;
    private List<TrainCarState> cars;
    private final Map<UUID, Integer> memberIndices = new HashMap<>();
    // Null only for a legacy two-car record awaiting model-dependent end migration.
    private List<TrainCoupling> couplings;
    private Map<TrainCoupling.End, TrainCoupling.End> peers = Map.of();
    private Map<UUID, Integer> formationIndices = Map.of();
    private TrainRouteWindow window;
    private double configuredSpeed;
    private boolean simulationActive;
    VirtualTrain virtual;
    private boolean commandControlled;
    private double commandTarget;
    private TrainControlState control;
    private final TrainDynamicsState dynamics = new TrainDynamicsState();
    private boolean routeDirty = true;
    private UUID monitorEpoch = UUID.randomUUID();
    private double monitorDistance;
    private StopReason stopReason = StopReason.STOPPED;
    private int chunkWaitTicks;
    // Signed distance from the committed pose, independent of route window rebasing and control input.
    private double blockedStep;

    TrainConsist(UUID id, List<TrainCarState> cars, double configuredSpeed) {
        this(id, cars, configuredSpeed, List.of());
    }

    TrainConsist(UUID id, List<TrainCarState> cars, double configuredSpeed, List<TrainCoupling> couplings) {
        this.id = id;
        this.cars = List.copyOf(cars);
        for (int i = 0; i < cars.size(); i++) memberIndices.put(cars.get(i).entityId(), i);
        setCouplings(couplings);
        this.configuredSpeed = configuredSpeed;
        this.control = new TrainControlState(configuredSpeed < 0 ? TrainControlState.Reverser.REVERSE
                : TrainControlState.Reverser.FORWARD, 0, 1, false);
        dynamics.resetBrakes(this.cars);
    }

    public UUID id() { return id; }
    boolean snapshotsComplete() { return virtual != null && virtual.missing == 0; }
    public List<TrainCarState> cars() { return cars; }
    public List<TrainCoupling> couplings() { return couplings; }
    public boolean couplingsReady() { return couplings != null; }
    public TrainCoupling.End peer(UUID vehicle, TrainCarEnd end) {
        return peers.get(new TrainCoupling.End(vehicle, end));
    }
    void setCouplings(List<TrainCoupling> value) {
        couplings = value == null ? null : List.copyOf(value);
        var endpoints = new HashMap<TrainCoupling.End, TrainCoupling.End>();
        if (couplings != null) for (var link : couplings) {
            endpoints.put(link.first(), link.second());
            endpoints.put(link.second(), link.first());
        }
        peers = Map.copyOf(endpoints);
        formationIndices = indexFormation();
    }

    int formationIndex(UUID vehicle) { return formationIndices.getOrDefault(vehicle, -1); }

    /** The member list retains its reference car first. Walk the couplers for physical order. */
    private Map<UUID, Integer> indexFormation() {
        if (couplings == null || couplings.size() != cars.size() - 1) return Map.of();
        for (var car : cars) {
            var back = car.direction() > 0 ? TrainCarEnd.REAR : TrainCarEnd.FRONT;
            if (peer(car.entityId(), back) != null) continue;
            var indices = new HashMap<UUID, Integer>();
            var exit = new TrainCoupling.End(car.entityId(), opposite(back));
            for (int index = 0; exit != null && index < cars.size(); index++) {
                indices.put(exit.vehicle(), index);
                var entry = peers.get(exit);
                exit = entry == null ? null : new TrainCoupling.End(entry.vehicle(), opposite(entry.end()));
            }
            return exit == null && indices.size() == cars.size() ? Map.copyOf(indices) : Map.of();
        }
        return Map.of();
    }

    private static TrainCarEnd opposite(TrainCarEnd end) {
        return end == TrainCarEnd.FRONT ? TrainCarEnd.REAR : TrainCarEnd.FRONT;
    }

    public TrainAnchor anchor() { return cars.getFirst().anchor(); }
    int memberIndex(UUID entityId) { return memberIndices.get(entityId); }
    public TrainCarState member(UUID entityId) {
        var index = memberIndices.get(entityId);
        return index == null ? null : cars.get(index);
    }
    public TrackRoute route() { return window == null ? null : window.route(); }
    public double progress() { return window == null ? 0 : window.progress(); }
    public double configuredSpeed() { return configuredSpeed; }
    public double actualSpeed() { return dynamics.speed(); }
    public boolean running() { return actualSpeed() != 0; }
    public TrainControlState control() { return control; }
    public TrainDynamicsState dynamics() { return dynamics; }
    UUID monitorEpoch() { return monitorEpoch; }
    double monitorDistance() { return monitorDistance; }
    void recordMovement(double distance) {
        monitorDistance += distance;
        if (distance == 0) return;
        if (blockedStep == 0) return;
        if (Math.signum(distance) != Math.signum(blockedStep) || Math.abs(distance) >= Math.abs(blockedStep)
                || TrainMotion.sameDistance(distance, blockedStep)) clearBlockedStep();
        else blockedStep -= distance;
    }
    boolean simulationActive() { return simulationActive; }

    /** Called after a dynamics step, so a momentary stop on a grade or during reversal cannot park the train. */
    void sleepIfSettled() {
        if (running() || requestingPower() || dynamics.acceleration() != 0 || waitingForChunks()) return;
        for (var car : cars) {
            var brake = dynamics.brake(car.entityId());
            if (brake.actualForce() != brake.targetForce(control)) return;
        }
        simulationActive = false;
    }
    boolean commandControlled() { return commandControlled; }
    double commandTarget() { return commandTarget; }

    int planningDirection() {
        if (waitingForChunks()) return blockedStep > 0 ? 1 : -1;
        if (actualSpeed() != 0) return actualSpeed() > 0 ? 1 : -1;
        if (commandControlled && commandTarget != 0) return commandTarget > 0 ? 1 : -1;
        return control.reverser().direction() != 0 ? control.reverser().direction() : configuredSpeed > 0 ? 1 : -1;
    }

    double planningSpeed() {
        double target = commandControlled ? Math.abs(commandTarget) : 0;
        double magnitude = Math.max(Math.abs(actualSpeed()), target);
        // Stable lookahead buckets avoid rebuilding the route for every accelerating tick.
        return planningDirection() * Math.max(16, Math.ceil(magnitude / 16) * 16);
    }
    public boolean routeDirty() { return routeDirty; }
    public StopReason stopReason() { return stopReason; }

    boolean waitingForChunks() { return stopReason == StopReason.WAITING_FOR_CHUNKS; }

    private static boolean tractionRequested(TrainControlState control) {
        return control.throttle() > 0 && control.trainBrake() == 0 && !control.emergencyBrake()
                && control.reverser() != TrainControlState.Reverser.NEUTRAL;
    }

    boolean requestingPower() {
        return simulationActive && (commandControlled ? commandTarget != 0 : tractionRequested(control));
    }

    void beginMovementTick() {
        // A transient ready tick may start releasing the brakes without getting past the obstruction.
        if (blockedStep != 0) chunkWaitTicks++;
    }

    double blockedStep() { return blockedStep; }
    boolean restarting() { return blockedStep != 0 && !running(); }

    private void clearBlockedStep() {
        blockedStep = 0;
        chunkWaitTicks = 0;
    }

    void waitForChunks(double distance) {
        dynamics.stop();
        if (blockedStep == 0) chunkWaitTicks = 1;
        // A shorter acceleration step may hit the same boundary again. Keep the original deadline.
        if (Math.signum(distance) != Math.signum(blockedStep) || Math.abs(distance) > Math.abs(blockedStep)) {
            blockedStep = distance;
        }
        stopReason = StopReason.WAITING_FOR_CHUNKS;
    }

    int chunkWaitTicks() { return chunkWaitTicks; }
    boolean chunkWaitExpired(int timeout) { return chunkWaitTicks >= timeout; }

    void resumeFromChunks() { stopReason = StopReason.STOPPED; }

    TrainRouteWindow window() { return window; }
    TrackPathSampler sampler() { return window.sampler(); }
    boolean usesNode(UUID id) { return window != null && window.usesNode(id); }
    boolean usesSegment(UUID id) { return window != null && window.usesSegment(id); }

    void setWindow(TrainRouteWindow window) {
        this.window = window;
        this.routeDirty = false;
    }

    /** Install a complete accepted formation. Only changed member checkpoints require a save. */
    boolean commitPosition(TrainMotion.Candidate candidate) {
        var members = candidate.cars().stream().map(car -> car.member().withAnchor(car.anchor())).toList();
        window.setProgress(candidate.progress());
        if (members.equals(cars)) return false;
        cars = members;
        return true;
    }

    void setConfiguredSpeed(double speed) { configuredSpeed = speed; }

    void reverseConfiguredSpeed() {
        configuredSpeed = -configuredSpeed;
        control = new TrainControlState(configuredSpeed > 0 ? TrainControlState.Reverser.FORWARD
                : TrainControlState.Reverser.REVERSE, 0, 1, false);
    }

    /** Preserve the current travel direction while planning a possible change of command target. */
    TrainConsist activationPreview(double target) {
        var preview = new TrainConsist(id, cars, configuredSpeed, couplings);
        if (!routeDirty) preview.setWindow(window);
        preview.control = control;
        preview.dynamics.update(actualSpeed(), dynamics.acceleration(), dynamics.grade());
        preview.commandControlled = true;
        preview.commandTarget = target;
        return preview;
    }

    void startCommand(double target) {
        if (!commandControlled || commandTarget != target) clearBlockedStep();
        commandTarget = target;
        commandControlled = true;
        simulationActive = true;
        stopReason = StopReason.STOPPED;
    }

    void setDriverControl(TrainControlState control) {
        if (restarting()) {
            if (!tractionRequested(control) || this.control.reverser() != control.reverser()) {
                // Keep the parked brakes applied on slopes until the driver explicitly requests traction again.
                stop(StopReason.STOPPED);
            }
            this.control = control;
        } else if (!simulationActive && tractionRequested(control)) startManual(control);
        else {
            if (!tractionRequested(control) || this.control.reverser() != control.reverser()) clearBlockedStep();
            setControl(control);
        }
    }

    void setControl(TrainControlState control) {
        if (!this.control.equals(control)) stopReason = StopReason.STOPPED;
        this.control = control;
    }

    void startManual(TrainControlState control) {
        clearBlockedStep();
        commandControlled = false;
        simulationActive = true;
        this.control = control;
        stopReason = StopReason.STOPPED;
    }

    void safetyBrake() {
        startManual(new TrainControlState(control.reverser(), 0, 1, control.emergencyBrake()));
    }

    void stop(StopReason reason) {
        stop(reason, false);
    }

    void stop(StopReason reason, boolean keepSimulationActive) {
        clearBlockedStep();
        simulationActive = keepSimulationActive;
        commandControlled = false;
        dynamics.stop();
        control = new TrainControlState(control.reverser(), 0, 1, false);
        stopReason = reason;
    }

    void invalidate() {
        routeDirty = true;
    }

    void clearRoute() {
        window = null;
        routeDirty = true;
        monitorEpoch = UUID.randomUUID();
        monitorDistance = 0;
    }
}
