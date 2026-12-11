/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.track.geometry;

import com.unrealtrainmod.track.TrackGeometryDefinition;
import com.unrealtrainmod.track.TrackPlacementGeometry;
import java.util.ArrayList;
import java.util.List;

/** Fits a constant cross-section offset to ordinary, storable track curves. */
public final class ParallelTrackGeometry {
    private static final double FIT_ERROR = .015;
    private static final List<Double> PROBES = List.of(.125, .25, .375, .5, .625, .75, .875);

    public record Piece(double start, double end, TrackGeometry geometry) {
        public TrackPose sample(double distance) {
            double fraction = Math.clamp((distance - start) / (end - start), 0, 1);
            var horizontal = TrackGeometryDefinition.horizontal(geometry);
            if (geometry instanceof VerticalTrackGeometry vertical) {
                double mileage = horizontal instanceof BezierTrackGeometry bezier
                        ? bezier.distanceAtParameter(fraction) : fraction * horizontal.getLength();
                return vertical.sampleLinearProfile(mileage);
            }
            return geometry.sample(geometry instanceof BezierTrackGeometry bezier
                    ? bezier.distanceAtParameter(fraction) : fraction * geometry.getLength());
        }
    }

    private record Offset(TrackVector point, double dx, double dz, double slope) {
        Offset withSlope(double value) { return new Offset(point, dx, dz, value); }
    }

    private ParallelTrackGeometry() {}

    public static List<Piece> fit(List<TrackGeometry> source, double x, double y, double gauge, int pieceLimit) {
        var result = new ArrayList<Piece>();
        double station = 0;
        Offset previousEnd = null;
        for (int i = 0; i < source.size(); i++) {
            var span = source.get(i);
            double length = span.getLength();
            var a = offset(span.sample(0), x, y, gauge);
            var b = offset(span.sample(length), x, y, gauge);
            if (previousEnd != null) a = new Offset(previousEnd.point(), a.dx(), a.dz(), previousEnd.slope());
            if (i + 1 < source.size()) {
                var next = offset(source.get(i + 1).sample(0), x, y, gauge);
                b = b.withSlope((b.slope() + next.slope()) / 2);
            }
            // Check the inside rail as well as the center through bends between fitted endpoints.
            int checks = (int)Math.ceil(length * 4);
            for (int j = 1; j < checks; j++) offset(span.sample(length * j / checks), x, y, gauge);
            fit(result, span, station, 0, length, a, b, x, y, gauge, pieceLimit);
            station += length;
            previousEnd = b;
        }
        return List.copyOf(result);
    }

    private static Offset offset(TrackPose pose, double x, double y, double gauge) {
        double dilation = 1 - x * pose.curvature();
        if (dilation - Math.abs(pose.curvature()) * gauge / 2 <= .02) {
            throw new IllegalArgumentException("Parallel rail folds through the inside of the curve");
        }
        var p = pose.position();
        var t = pose.tangent();
        return new Offset(new TrackVector(p.x() + pose.lateral().x() * x, p.y() + y, p.z() + pose.lateral().z() * x),
                t.x() * dilation, t.z() * dilation, t.y() / (Math.hypot(t.x(), t.z()) * dilation));
    }

    private static void fit(List<Piece> result, TrackGeometry source, double station, double from, double to,
                            Offset a, Offset b, double x, double y, double gauge, int limit) {
        double length = to - from;
        var curve = candidate(a, b, length, gauge);
        if (curve != null && curve.getLength() <= TrackPlacementGeometry.MAX_LENGTH) {
            var piece = new Piece(station + from, station + to, curve);
            boolean withinTolerance = true;
            for (double fraction : PROBES) {
                var target = offset(source.sample(from + length * fraction), x, y, gauge).point();
                var actual = piece.sample(station + from + length * fraction).position();
                if (Math.hypot(Math.hypot(actual.x() - target.x(), actual.z() - target.z()), actual.y() - target.y()) > FIT_ERROR) {
                    withinTolerance = false;
                    break;
                }
            }
            if (withinTolerance) {
                if (result.size() == limit) throw new IllegalArgumentException("Too many parallel spans");
                result.add(piece);
                return;
            }
        }
        if (length <= .0625) throw new IllegalArgumentException("Parallel curve could not be fitted");
        double middle = (from + to) / 2;
        var mid = offset(source.sample(middle), x, y, gauge);
        fit(result, source, station, from, middle, a, mid, x, y, gauge, limit);
        fit(result, source, station, middle, to, mid, b, x, y, gauge, limit);
    }

    private static TrackGeometry candidate(Offset a, Offset b, double length, double gauge) {
        var start = a.point();
        var end = b.point();
        var first = new TrackPoint(start.x(), start.z());
        var last = new TrackPoint(end.x(), end.z());
        double handle = length / 3;
        var c1 = new TrackPoint(start.x() + a.dx() * handle, start.z() + a.dz() * handle);
        var c2 = new TrackPoint(end.x() - b.dx() * handle, end.z() - b.dz() * handle);
        try {
            var flat = new LinearGrade(0, 0);
            boolean straight = c1.distanceTo(first.interpolate(last, 1.0 / 3)) < 1e-7
                    && c2.distanceTo(first.interpolate(last, 2.0 / 3)) < 1e-7;
            TrackGeometry horizontal = straight ? new StraightTrackGeometry(first, last, flat, gauge)
                    : new BezierTrackGeometry(first, c1, c2, last, flat, gauge);
            double h = horizontal.getLength();
            double slope = (end.y() - start.y()) / h;
            if (Math.abs(slope - a.slope()) < 1e-9 && Math.abs(slope - b.slope()) < 1e-9) {
                var grade = new LinearGrade(start.y(), end.y());
                return straight ? new StraightTrackGeometry(first, last, grade, gauge)
                        : new BezierTrackGeometry(first, c1, c2, last, grade, gauge);
            }
            return new VerticalTrackGeometry(horizontal, start.y(), end.y(),
                    new TrackPoint(h / 3, start.y() + a.slope() * h / 3),
                    new TrackPoint(h * 2 / 3, end.y() - b.slope() * h / 3));
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }
}
