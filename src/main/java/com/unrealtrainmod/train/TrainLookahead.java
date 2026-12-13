/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.train;

import com.unrealtrainmod.track.TrackGraph;
import com.unrealtrainmod.vehicle.VehiclePoseSolver;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayDeque;
import net.minecraft.world.phys.AABB;

/** Rolling two-block slices of the whole formation's sweep. No entities, locks or actions are retained. */
final class TrainLookahead {
    record Slice(double end, LongOpenHashSet chunks) {}

    private static final int EXTENSION_MARGIN = 32;
    private final TrainRouteWindow live;
    private final TrainMotion.Prepared motion;
    private final int distance;
    private final int direction;
    private final double origin;
    private final double shift;
    private final AABB[] previous;
    private final ArrayDeque<Slice> slices = new ArrayDeque<>();
    private double lastUpdate;
    private double cursor;
    private boolean truncated;
    private boolean limited;

    TrainLookahead(TrackGraph graph, TrainConsist train, int distance) {
        live = train.window();
        this.distance = distance;
        direction = train.planningDirection();
        origin = live.progress();
        var window = live.lookahead(graph, train, direction, distance + EXTENSION_MARGIN);
        motion = TrainMotion.prepare(train, window);
        cursor = window.progress();
        shift = cursor - origin;
        previous = new AABB[train.cars().size()];
    }

    TrainRouteWindow window() { return motion.window(); }
    Iterable<Slice> slices() { return slices; }
    boolean limited() { return limited; }

    boolean reusable(TrainConsist train, int requested) {
        if (live != train.window() || requested != distance || direction != train.planningDirection()
                || direction * (live.progress() - lastUpdate) < 0) return false;
        // A long live segment can initially cover the preview, then run out before normal route refill.
        if (window() == live) {
            return direction > 0 ? motion.range().max() - live.progress() >= distance
                    : live.progress() - motion.range().min() >= distance;
        }
        return direction * (live.progress() - origin) < EXTENSION_MARGIN;
    }

    boolean update(TrainConsist train, TrainChunkTickets tickets) {
        if (previous[0] != null && direction * (live.progress() - lastUpdate) < Math.min(4, distance)) return false;
        lastUpdate = live.progress();
        double at = lastUpdate + shift;
        while (!slices.isEmpty() && direction * (at - slices.getFirst().end()) >= 0) slices.removeFirst();
        if (truncated) return true;
        if (previous[0] == null || direction * (at - cursor) > 0) {
            cursor = at;
            if (!sample(train, tickets, cursor, null)) {
                truncated = true;
                return true;
            }
        }
        var range = motion.range();
        double target = Math.clamp(at + direction * distance, range.min(), range.max());
        while (direction * (target - cursor) > 0) {
            double end = direction > 0 ? Math.min(cursor + 2, target) : Math.max(cursor - 2, target);
            var chunks = new LongOpenHashSet();
            do {
                double next = TrainMotion.nextStep(window().route(), window().sampler(), motion.sampleOffsets(), cursor, end, 2);
                if (!sample(train, tickets, next, chunks)) {
                    truncated = true;
                    return true;
                }
                cursor = next;
            } while (cursor != end);
            slices.addLast(new Slice(end, chunks));
        }
        return true;
    }

    private boolean sample(TrainConsist train, TrainChunkTickets tickets, double at, LongOpenHashSet chunks) {
        for (int i = 0; i < previous.length; i++) {
            var car = motion.cars().get(i);
            double local = TrainMotion.carProgress(at, car.offset(), car.range());
            var solved = VehiclePoseSolver.solve(window().sampler(), local, car.model().motionSpec(),
                    train.cars().get(i).direction());
            if (solved.failure() != null) return false;
            var bounds = TrainManager.protectedArea(car.model(), solved);
            if (!tickets.insideWorld(bounds)) return false;
            if (chunks != null && !tickets.include(chunks, previous[i].minmax(bounds))) {
                limited = true;
                return false;
            }
            previous[i] = bounds;
        }
        return true;
    }
}
