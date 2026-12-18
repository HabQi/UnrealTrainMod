/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.track.construction;

import com.unrealtrainmod.network.payload.TrackConstructionPayload.Feedback;
import com.unrealtrainmod.track.AssemblyPlacementGeometry;
import com.unrealtrainmod.track.TrackCurveParameters;
import com.unrealtrainmod.track.TrackPlacementEndpoint;
import com.unrealtrainmod.track.TrackPlacementGeometry;
import com.unrealtrainmod.track.assembly.TrackAssemblyDefinition.Geometry;
import com.unrealtrainmod.track.geometry.TrackVector;
import com.unrealtrainmod.track.mesh.NativeCrossoverLayout;
import com.unrealtrainmod.track.mesh.NativeDiamondLayout;
import com.unrealtrainmod.track.mesh.NativeDoubleSlipLayout;
import com.unrealtrainmod.track.mesh.NativeDoubleSlipSolver;
import com.unrealtrainmod.track.mesh.NativeLayoutDiagnostic;
import com.unrealtrainmod.track.mesh.NativeTurnoutLayout;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** Orders endpoints and validates immutable geometry without accessing the track graph or world. */
final class TurnoutPlacementSolver {
    private static final Comparator<Endpoint> POSITION = Comparator
            .comparingDouble((Endpoint e) -> e.position().x()).thenComparingDouble(e -> e.position().z());
    private static final Comparator<Order> ORDER = Comparator.comparingInt(Order::topologyPenalty)
            .thenComparingDouble(Order::tangentPenalty).thenComparingDouble(Order::shapePenalty)
            .thenComparing(Order::ports, TurnoutPlacementSolver::comparePorts);

    record Endpoint(TrackPlacementEndpoint point, TrackVector inward, TrackCurveParameters saved, TrackCurveParameters manual) {
        TrackVector position() { return point.position(); }
    }

    record Layout(List<TrackPlacementEndpoint> points, List<TrackCurveParameters> curves, List<Boolean> edited,
                  Geometry geometry, List<TrackCurveParameters> connections) {
        Layout { curves = Collections.unmodifiableList(new ArrayList<>(curves)); }
        int lockedPorts() {
            int mask = 0;
            for (int i = 0; i < connections.size(); i++) if (connections.get(i) != null) mask |= 1 << i;
            return mask;
        }
    }

    record Result(Layout layout, Feedback feedback, NativeLayoutDiagnostic diagnostic) {}

    private record Order(List<Endpoint> ports, int topologyPenalty, double tangentPenalty, double shapePenalty) {}

    private TurnoutPlacementSolver() {}

    static Result solve(TrackConstructionType kind, boolean nativeModel, double gauge, List<Endpoint> points,
                        List<TrackPlacementEndpoint> preferred, BooleanSupplier cancelled) {
        // Rank endpoints before looking at hardware. A failed layout must never change the selected routes.
        List<Endpoint> ports;
        if (!preferred.isEmpty()) {
            ports = preferred.stream().map(point -> points.stream().filter(e -> e.point().equals(point))
                    .findFirst().orElseThrow()).toList();
        } else {
            var sorted = points.stream().sorted(POSITION).toList();
            var orders = kind == TrackConstructionType.SIMPLE_TURNOUT ? turnoutOrders(sorted) : mainLineOrders(kind, sorted);
            ports = orders.getFirst().ports();
            if (kind == TrackConstructionType.SINGLE_CROSSOVER) {
                var other = otherDiagonal(ports);
                if (diagonalPenalty(other) < diagonalPenalty(ports)) ports = other;
            }
        }
        return validate(kind, nativeModel, gauge, ports, cancelled);
    }

    private static List<Order> turnoutOrders(List<Endpoint> points) {
        var orders = new ArrayList<Order>();
        for (var toe : points) {
            var branches = points.stream().filter(point -> point != toe).toList();
            var b = branches.getFirst();
            var c = branches.getLast();
            if (compareBranches(toe, b, c) > 0) {
                b = branches.getLast();
                c = branches.getFirst();
            }
            double separation = 1 - dot(direction(toe, b), direction(toe, c));
            double tangent = tangentPenalty(toe, b) + tangentPenalty(toe, c)
                    + tangentPenalty(b, toe) + tangentPenalty(c, toe);
            orders.add(new Order(List.of(toe, b, c), 0, tangent, separation));
        }
        orders.sort(ORDER);
        return orders;
    }

    private static int compareBranches(Endpoint toe, Endpoint b, Endpoint c) {
        int alignment = Double.compare(tangentPenalty(toe, b), tangentPenalty(toe, c));
        return alignment != 0 ? alignment : Double.compare(distance(toe, c), distance(toe, b));
    }

    private static List<Order> mainLineOrders(TrackConstructionType kind, List<Endpoint> points) {
        boolean crossing = kind == TrackConstructionType.DIAMOND_CROSSING || kind == TrackConstructionType.DOUBLE_SLIP;
        var orders = new ArrayList<Order>();
        var a = points.getFirst();
        for (int i = 1; i < points.size(); i++) {
            var b = points.get(i);
            var remaining = points.subList(1, points.size()).stream().filter(point -> point != b).toList();
            var c = remaining.getFirst();
            var d = remaining.getLast();
            double alignment = dot(direction(a, b), direction(c, d));
            if (alignment < 0) {
                c = remaining.getLast();
                d = remaining.getFirst();
            }
            int topology = crosses(a, b, c, d) == crossing ? 0 : 1;
            double tangent = tangentPenalty(a, b) + tangentPenalty(b, a) + tangentPenalty(c, d) + tangentPenalty(d, c);
            double shape = -Math.min(distance(a, b), distance(c, d)) * (.75 + .25 * Math.abs(alignment));
            if (kind == TrackConstructionType.SCISSORS_CROSSOVER) {
                topology += crosses(a, d, c, b) ? 0 : 1;
            }
            orders.add(new Order(List.of(a, b, c, d), topology, tangent, shape));
        }
        orders.sort(ORDER);
        return orders;
    }

    static <T> List<T> otherDiagonal(List<T> p) {
        return List.of(p.get(1), p.get(0), p.get(3), p.get(2));
    }

    private static double diagonalPenalty(List<Endpoint> p) {
        var a = p.get(0);
        var b = p.get(1);
        var c = p.get(2);
        var d = p.get(3);
        return 2 - dot(direction(a, b), direction(a, d)) - dot(direction(d, c), direction(d, a));
    }

    private static Result validate(TrackConstructionType kind, boolean nativeModel, double gauge,
                                   List<Endpoint> ports, BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) throw new CancellationException();
        var points = ports.stream().map(Endpoint::point).toList();
        var positions = ports.stream().map(Endpoint::position).toList();
        var edited = ports.stream().map(port -> port.manual() != null).toList();
        var curves = new ArrayList<TrackCurveParameters>(ports.size());
        var connections = new ArrayList<TrackCurveParameters>(ports.size());
        for (int i = 0; i < ports.size(); i++) {
            var port = ports.get(i);
            var partner = ports.get(AssemblyPlacementGeometry.partner(kind, i));
            var automatic = automaticCurve(port, partner);
            connections.add(port.inward() == null ? null : automatic);
            curves.add(port.manual() == null ? automatic : port.manual());
        }
        Feedback feedback;
        NativeLayoutDiagnostic diagnostic = null;
        Geometry geometry = null;
        try {
            geometry = AssemblyPlacementGeometry.create(kind, positions, gauge, curves, 0);
            if (cancelled.getAsBoolean()) throw new CancellationException();
            if (nativeModel) validateNative(kind, geometry, gauge);
            else if (kind == TrackConstructionType.DOUBLE_SLIP) NativeDoubleSlipLayout.validateBlades(geometry, gauge);
            AssemblyPlacementGeometry.validate(AssemblyPlacementGeometry.definition(kind), geometry);
            feedback = Feedback.READY;
        } catch (NativeDoubleSlipSolver.InvalidLayout failure) {
            diagnostic = failure.diagnostic();
            feedback = switch (failure.problem()) {
                case INTERSECTION -> Feedback.NATIVE_DOUBLE_SLIP_INTERSECTION;
                case ANGLE -> Feedback.NATIVE_DOUBLE_SLIP_ANGLE;
                case SPACE -> Feedback.NATIVE_DOUBLE_SLIP_SPACE;
            };
        } catch (NativeCrossoverLayout.InvalidLayout failure) {
            diagnostic = failure.diagnostic();
            feedback = kind == TrackConstructionType.SINGLE_CROSSOVER ? Feedback.NATIVE_CROSSOVER_INVALID
                    : switch (failure.problem()) {
                case INTERSECTION -> Feedback.NATIVE_SCISSORS_INTERSECTION;
                case ANGLE -> Feedback.NATIVE_SCISSORS_ANGLE;
                case SPACE -> Feedback.NATIVE_SCISSORS_SPACE;
            };
        } catch (NativeDiamondLayout.InvalidLayout failure) {
            diagnostic = failure.diagnostic();
            feedback = switch (failure.problem()) {
                case INTERSECTION -> kind == TrackConstructionType.DOUBLE_SLIP
                        ? Feedback.NATIVE_DOUBLE_SLIP_INTERSECTION : Feedback.NATIVE_DIAMOND_INTERSECTION;
                case ANGLE -> kind == TrackConstructionType.DOUBLE_SLIP
                        ? Feedback.NATIVE_DOUBLE_SLIP_ANGLE : Feedback.NATIVE_DIAMOND_ANGLE;
                case SPACE -> kind == TrackConstructionType.DOUBLE_SLIP
                        ? Feedback.NATIVE_DOUBLE_SLIP_SPACE : Feedback.NATIVE_DIAMOND_SPACE;
            };
        } catch (NativeTurnoutLayout.InvalidLayout failure) {
            diagnostic = failure.diagnostic();
            feedback = failure.problem() == NativeTurnoutLayout.Problem.FROG ? Feedback.NATIVE_FROG : Feedback.NATIVE_SPACE;
        } catch (AssemblyPlacementGeometry.PathTooLong failure) {
            diagnostic = NativeLayoutDiagnostic.at("path_length", failure.route, 0, 0, failure.length, TrackPlacementGeometry.MAX_LENGTH);
            feedback = Feedback.INVALID_GEOMETRY;
        } catch (IllegalArgumentException failure) {
            if (geometry == null) diagnostic = NativeLayoutDiagnostic.at("curve_constraints", "layout", 0, 0, 0, 0);
            feedback = Feedback.INVALID_GEOMETRY;
        }
        return new Result(new Layout(points, curves, edited, geometry, Collections.unmodifiableList(connections)), feedback, diagnostic);
    }

    private static TrackCurveParameters automaticCurve(Endpoint port, Endpoint partner) {
        if (port.inward() == null) {
            return port.saved() == null ? null : TrackPlacementGeometry.facing(port.saved(), direction(port, partner));
        }
        double length = port.saved() == null ? TrackPlacementGeometry.defaults(port.position(), partner.position(), 0).length()
                : port.saved().length();
        return new TrackCurveParameters(yaw(port.inward()), length);
    }

    private static void validateNative(TrackConstructionType kind, Geometry geometry, double gauge) {
        switch (kind) {
            case SIMPLE_TURNOUT -> NativeTurnoutLayout.build(geometry, gauge);
            case DIAMOND_CROSSING -> NativeDiamondLayout.build(geometry, gauge);
            case SINGLE_CROSSOVER, SCISSORS_CROSSOVER -> NativeCrossoverLayout.build(geometry, gauge);
            case DOUBLE_SLIP -> NativeDoubleSlipLayout.build(geometry, gauge);
        }
    }

    private static int comparePorts(List<Endpoint> first, List<Endpoint> second) {
        for (int i = 0; i < first.size(); i++) {
            int position = POSITION.compare(first.get(i), second.get(i));
            if (position != 0) return position;
        }
        return 0;
    }

    private static double tangentPenalty(Endpoint from, Endpoint to) {
        if (from.inward() != null) return 1 - dot(from.inward(), direction(from, to));
        if (from.saved() == null) return 0;
        double angle = Math.toRadians(from.saved().angle());
        return 1 - Math.abs(dot(new TrackVector(-Math.sin(angle), 0, Math.cos(angle)), direction(from, to)));
    }

    private static boolean crosses(Endpoint a, Endpoint b, Endpoint c, Endpoint d) {
        return opposite(side(a, b, c), side(a, b, d)) && opposite(side(c, d, a), side(c, d, b));
    }

    private static boolean opposite(double first, double second) {
        return first > 0 && second < 0 || first < 0 && second > 0;
    }

    private static double side(Endpoint from, Endpoint to, Endpoint point) {
        double dx = to.position().x() - from.position().x();
        double dz = to.position().z() - from.position().z();
        return dx * (point.position().z() - from.position().z()) - dz * (point.position().x() - from.position().x());
    }

    private static TrackVector direction(Endpoint from, Endpoint to) {
        double length = distance(from, to);
        return new TrackVector((to.position().x() - from.position().x()) / length, 0,
                (to.position().z() - from.position().z()) / length);
    }

    private static double distance(Endpoint first, Endpoint second) {
        return Math.hypot(first.position().x() - second.position().x(), first.position().z() - second.position().z());
    }

    private static double dot(TrackVector first, TrackVector second) {
        return first.x() * second.x() + first.z() * second.z();
    }

    private static double yaw(TrackVector direction) {
        return Math.toDegrees(Math.atan2(-direction.x(), direction.z()));
    }
}
