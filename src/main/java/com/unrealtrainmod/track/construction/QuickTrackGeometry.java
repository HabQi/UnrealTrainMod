/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.track.construction;

import com.unrealtrainmod.track.TrackGeometryDefinition;
import com.unrealtrainmod.track.TrackCurveParameters;
import com.unrealtrainmod.track.TrackPlacementGeometry;
import com.unrealtrainmod.track.TrackVerticalCurveParameters;
import com.unrealtrainmod.track.geometry.TrackGeometry;
import com.unrealtrainmod.track.geometry.TrackGeometrySplitter;
import com.unrealtrainmod.track.geometry.TrackPoint;
import com.unrealtrainmod.track.geometry.TrackVector;
import com.unrealtrainmod.track.geometry.VerticalTrackGeometry;
import java.util.ArrayList;
import java.util.List;

public final class QuickTrackGeometry {
    public static final double HANDLE_REACH = 64;
    static final double MAX_ROUTE_LENGTH = 1024;

    public enum Side {
        INCOMING(-1), OUTGOING(1);
        private final int sign;
        Side(int sign) { this.sign = sign; }
        public int sign() { return sign; }
    }

    record End(TrackVector direction, double grade, double curvature) {
        static final End AUTOMATIC = new End(null, Double.NaN, Double.NaN);
    }

    record Manual(double yaw, double incoming, double outgoing) {
        static final Manual AUTOMATIC = new Manual(Double.NaN, 0, 0);

        Manual edit(Side side, double angle, double length) {
            return new Manual(angle, side == Side.INCOMING ? length : incoming, side == Side.OUTGOING ? length : outgoing);
        }
    }

    public record Controls(double yaw, double incoming, double outgoing, boolean locked,
                           boolean manualIn, boolean manualOut, double curvature) {
        public double length(Side side) { return side == Side.INCOMING ? incoming : outgoing; }
        private boolean freeHeading() { return !locked && !manualIn && !manualOut; }

        public Controls edit(Side side, double angle, double length) {
            return new Controls(locked ? yaw : angle, side == Side.INCOMING ? length : incoming,
                    side == Side.OUTGOING ? length : outgoing, locked,
                    manualIn || side == Side.INCOMING, manualOut || side == Side.OUTGOING, curvature);
        }

        public TrackVector direction() {
            double radians = Math.toRadians(yaw);
            return new TrackVector(-Math.sin(radians), 0, Math.cos(radians));
        }

        public TrackVector displayPoint(TrackVector anchor, Side side) {
            var point = control(anchor, direction(), side.sign() * length(side));
            return new TrackVector(point.x(), anchor.y(), point.z());
        }
    }

    public record Span(TrackGeometry geometry, boolean tooLong) {}

    private QuickTrackGeometry() {}

    public static List<TrackGeometry> constructionPieces(TrackGeometry geometry) {
        if (geometry.getLength() > MAX_ROUTE_LENGTH) throw new IllegalArgumentException("Quick route length exceeded");
        return TrackGeometrySplitter.split(geometry, TrackPlacementGeometry.MAX_LENGTH);
    }

    static List<Controls> resolveControls(List<TrackVector> points, List<Manual> edits, End start, End end) {
        int count = points.size();
        if (count < 2) return List.of();
        var chords = new TrackVector[count - 1];
        var lengths = new double[count - 1];
        for (int i = 0; i < chords.length; i++) {
            var a = points.get(i);
            var b = points.get(i + 1);
            chords[i] = unit(b.x() - a.x(), b.z() - a.z());
            lengths[i] = Math.hypot(b.x() - a.x(), b.z() - a.z());
        }

        var controls = new ArrayList<Controls>(count);
        for (int i = 0; i < count; i++) {
            var edit = edits.get(i);
            TrackVector before = i == 0 ? null : chords[i - 1];
            TrackVector after = i == count - 1 ? null : chords[i];
            TrackVector inherited = i == 0 ? start.direction() : i == count - 1 ? end.direction() : null;
            double yaw = edit.yaw();
            if (inherited != null) yaw = TrackVerticalCurveParameters.yaw(inherited);
            else if (Double.isNaN(yaw)) {
                TrackVector direction = before == null ? after : before;
                if (before != null && after != null) {
                    // A shorter approach changes heading over less distance. Bias the tangent towards it.
                    double weight = lengths[i - 1] / (lengths[i - 1] + lengths[i]);
                    direction = unit(before.x() * (1 - weight) + after.x() * weight,
                            before.z() * (1 - weight) + after.z() * weight);
                    if (direction == null) direction = after;
                }
                if (direction != null) yaw = TrackVerticalCurveParameters.yaw(direction);
            }
            double curvature = i == 0 ? start.curvature() : i == count - 1 ? end.curvature() : Double.NaN;
            controls.add(Double.isNaN(yaw) ? null : new Controls(yaw, edit.incoming(), edit.outgoing(),
                    inherited != null, edit.incoming() != 0, edit.outgoing() != 0, curvature));
        }
        fit(points, controls);
        return controls;
    }

    /** Recompute automatic handles from the same constraints on the server and in the local drag preview. */
    public static void fit(List<TrackVector> points, List<Controls> controls) {
        var spans = new TrackCurveFit.Span[points.size() - 1];
        for (int i = 0; i < spans.length; i++) {
            var a = points.get(i);
            var b = points.get(i + 1);
            var first = controls.get(i);
            var last = controls.get(i + 1);
            if (first == null || last == null || a.x() == b.x() && a.z() == b.z()) continue;
            double from = i == 0 && first.freeHeading() ? Double.NaN : first.yaw();
            double to = i == spans.length - 1 && last.freeHeading() ? Double.NaN : last.yaw();
            spans[i] = new TrackCurveFit.Span(a, b, from, to,
                    first.manualOut() ? first.outgoing() : 0, last.manualIn() ? last.incoming() : 0,
                    first.curvature(), last.curvature());
        }
        TrackCurveFit.fit(spans);
        for (int i = 0; i < controls.size(); i++) {
            var current = controls.get(i);
            if (current == null) continue;
            var before = i == 0 ? null : spans[i - 1];
            var after = i == spans.length ? null : spans[i];
            double yaw = current.yaw();
            if (i == 0 && after != null && current.freeHeading()) yaw = after.startYaw();
            if (i == spans.length && before != null && current.freeHeading()) yaw = before.endYaw();
            double incoming = before == null ? 0 : current.manualIn() ? current.incoming() : before.incoming();
            double outgoing = after == null ? 0 : current.manualOut() ? current.outgoing() : after.outgoing();
            controls.set(i, new Controls(yaw, incoming, outgoing, current.locked(), current.manualIn(),
                    current.manualOut(), current.curvature()));
        }
    }

    public static List<Span> solve(List<TrackVector> points, double gauge, double startGrade, double endGrade,
                                   List<Controls> handles) {
        int count = points.size();
        if (count < 2) return List.of();
        var tooLong = new boolean[count - 1];
        var horizontal = new TrackGeometry[count - 1];
        var secants = new double[count - 1];
        for (int i = 0; i < horizontal.length; i++) {
            var a = points.get(i);
            var b = points.get(i + 1);
            var first = handles.get(i);
            var last = handles.get(i + 1);
            var axis = unit(b.x() - a.x(), b.z() - a.z());
            double chord = Math.hypot(b.x() - a.x(), b.z() - a.z());
            secants[i] = chord > 0 ? (b.y() - a.y()) / chord : 0;
            tooLong[i] = Math.hypot(chord, b.y() - a.y()) > MAX_ROUTE_LENGTH;
            if (tooLong[i] || axis == null || first == null || last == null) continue;
            try {
                var from = first.direction();
                var to = last.direction();
                // Preserve manual controls even on a straight alignment when a longer handle can make it fold.
                List<TrackPoint> controls = aligned(from, axis) && aligned(to, axis)
                        && first.outgoing() + last.incoming() <= chord ? List.of()
                        : List.of(control(a, from, first.outgoing()), control(b, to, -last.incoming()));
                var flat = new TrackGeometryDefinition(controls, List.of()).create(
                        new TrackVector(a.x(), 0, a.z()), new TrackVector(b.x(), 0, b.z()), gauge);
                horizontal[i] = flat;
                secants[i] = (b.y() - a.y()) / flat.getLength();
            } catch (IllegalArgumentException exception) {
                // The other spans are still useful to show while this one is edited.
            }
        }

        var grades = new double[count];
        grades[0] = Double.isNaN(startGrade) ? secants[0] : startGrade;
        grades[count - 1] = Double.isNaN(endGrade) ? secants[count - 2] : endGrade;
        for (int i = 1; i < count - 1; i++) {
            double before = secants[i - 1], after = secants[i];
            grades[i] = before * after <= 0 ? 0 : 2 * before * after / (before + after);
        }

        var spans = new ArrayList<Span>(horizontal.length);
        for (int i = 0; i < horizontal.length; i++) {
            var flat = horizontal[i];
            if (flat == null) {
                spans.add(new Span(null, tooLong[i]));
                continue;
            }
            var a = points.get(i);
            var b = points.get(i + 1);
            try {
                double h = flat.getLength(), handle = h / 3;
                TrackGeometry geometry = grades[i] == secants[i] && grades[i + 1] == secants[i]
                        ? TrackGeometryDefinition.from(flat).create(a, b, gauge)
                        : new VerticalTrackGeometry(flat, a.y(), b.y(),
                                new TrackPoint(handle, a.y() + grades[i] * handle),
                                new TrackPoint(h - handle, b.y() - grades[i + 1] * handle));
                boolean exceedsRoute = geometry.getLength() > MAX_ROUTE_LENGTH;
                spans.add(new Span(exceedsRoute ? null : geometry, exceedsRoute));
            } catch (IllegalArgumentException exception) {
                spans.add(new Span(null, false));
            }
        }
        return spans;
    }

    private static TrackVector unit(double x, double z) {
        double length = Math.hypot(x, z);
        return length <= 1e-12 ? null : new TrackVector(x / length, 0, z / length);
    }

    private static boolean aligned(TrackVector a, TrackVector b) {
        return Math.hypot(a.x() - b.x(), a.z() - b.z()) <= 1e-12;
    }

    private static TrackPoint control(TrackVector point, TrackVector direction, double length) {
        return new TrackPoint(point.x() + direction.x() * length, point.z() + direction.z() * length);
    }
}
