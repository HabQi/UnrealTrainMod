/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.train;

import com.unrealtrainmod.track.TrackGraph;
import com.unrealtrainmod.track.assembly.TrackTraversalContext;
import com.unrealtrainmod.train.TrainConsist.StopReason;
import com.unrealtrainmod.train.TrainManager.StateException;
import com.unrealtrainmod.train.TrainPerformance.Phase;
import java.util.List;
import net.minecraft.world.phys.AABB;

/** One dynamics tick. The caller admits each proposal before progress, checkpoints or occupancy change. */
final class TrainSimulation {
    record Step(TrainMotion.Candidate candidate, List<AABB> actual,
                List<TrackOccupancyManager.Interval> intervals) {}

    private final TrackGraph graph;
    private final TrainConsist train;
    private final TrackOccupancyManager occupancy;
    private final TrainPerformance performance;
    private final TrackTraversalContext context;
    private final double direction;
    private final boolean stopping;
    private TrainMotion.Prepared motion;
    private double remaining;
    private double requested;
    private double target;
    private boolean moved;

    TrainSimulation(TrackGraph graph, TrainConsist train, TrackOccupancyManager occupancy, TrainPerformance performance) {
        this.graph = graph;
        this.train = train;
        this.occupancy = occupancy;
        this.performance = performance;
        motion = maintainWindow(graph, train, occupancy);
        if (motion == null) motion = TrainMotion.prepare(train);
        double oldSpeed = train.actualSpeed();
        performance.enter(Phase.DYNAMICS);
        remaining = TrainDynamics.advance(train, motion);
        performance.enter(Phase.ROUTE);
        direction = Math.signum(remaining);
        stopping = train.actualSpeed() == 0 && oldSpeed != 0;
        // The final braking distance still follows the old direction, including at a route seam.
        if (stopping) train.dynamics().update(oldSpeed, train.dynamics().acceleration(), train.dynamics().grade());
        context = TrainRouteWindow.context(train, true);
    }

    /** Return the prepared replacement, or null when the current window still applies. */
    static TrainMotion.Prepared maintainWindow(TrackGraph graph, TrainConsist train, TrackOccupancyManager occupancy) {
        if (train.routeDirty()) throw new StateException(StopReason.TRACK_CHANGED);
        if (!TrainMotion.range(train).contains(train.progress())) throw new StateException(StopReason.INSUFFICIENT_ROUTE);
        return refreshWindow(graph, train, occupancy);
    }

    private static TrainMotion.Prepared refreshWindow(TrackGraph graph, TrainConsist train, TrackOccupancyManager occupancy) {
        try {
            var window = train.window().maintain(graph, train);
            if (window == train.window()) return null;
            var prepared = TrainMotion.prepare(train, window);
            prepared.calculate(train, window.progress()).checkCheckpoint(window);
            train.setWindow(window);
            // Activation previews use a private window and must not change the live occupancy.
            if (occupancy != null) occupancy.update(train.id(), prepared.footprint(window.progress()));
            return prepared;
        } catch (IllegalArgumentException exception) {
            throw new StateException(StopReason.TRACK_CHANGED, exception);
        }
    }

    TrainMotion.Prepared motion() { return motion; }
    TrackTraversalContext context() { return context; }
    boolean moved() { return moved; }

    boolean prepareStep() {
        performance.enter(Phase.ROUTE);
        if (remaining == 0 || !train.simulationActive()) return false;
        // A change in speed or a switch restored by the last step can replace the route window.
        if (train.routeDirty()) throw new StateException(StopReason.TRACK_CHANGED);
        // The previous accepted position was already checked against this window's range.
        var replacement = refreshWindow(graph, train, occupancy);
        if (replacement != null) motion = replacement;
        double at = train.progress();
        if (!train.window().pathsEnabledAt(graph, train, at, context)) {
            throw new StateException(StopReason.TURNOUT_ROUTE_UNAVAILABLE);
        }
        requested = at + remaining;
        target = Math.clamp(requested, motion.range().min(), motion.range().max());
        return target != at;
    }

    Step straightStep() {
        performance.probe();
        if (!TrainMotion.isSingleStraight(graph, motion, train.progress(), target)) return null;
        return propose(target);
    }

    Step fineStep() {
        performance.enter(Phase.ROUTE);
        return propose(motion.nextBoundary(graph, train.progress(), target));
    }

    private Step propose(double next) {
        performance.enter(Phase.POSE);
        var candidate = motion.calculate(train, next);
        performance.solved(candidate.cars().size());
        var areas = candidate.areas();
        performance.enter(Phase.OCCUPANCY);
        return new Step(candidate, areas, motion.footprint(next));
    }

    boolean commit(Step step) {
        performance.enter(Phase.OCCUPANCY);
        double next = step.candidate().progress();
        double distance = next - train.progress();
        boolean changed = train.commitPosition(step.candidate());
        train.recordMovement(distance);
        occupancy.update(train.id(), step.intervals());
        moved = true;
        remaining = next == requested ? 0 : remaining - distance;
        return changed;
    }

    boolean finishAndCheckEnd() {
        if (stopping && train.simulationActive()) {
            train.dynamics().update(0, train.dynamics().acceleration(), train.dynamics().grade());
        }
        var range = motion.range();
        return direction < 0 && train.progress() == range.min() && train.window().startBoundary()
                || direction > 0 && train.progress() == range.max() && train.window().endBoundary();
    }
}
