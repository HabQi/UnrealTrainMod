/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.track.construction;

import com.unrealtrainmod.track.TrackGeometryDefinition;
import com.unrealtrainmod.track.TrackPlacementGeometry;
import com.unrealtrainmod.track.geometry.TrackGeometry;
import com.unrealtrainmod.track.geometry.TrackPoint;
import com.unrealtrainmod.track.geometry.TrackVector;
import com.unrealtrainmod.track.geometry.VerticalTrackGeometry;
import java.util.ArrayList;
import java.util.List;

final class QuickTrackGeometry {
    record End(TrackVector direction, double grade) {
        static final End AUTOMATIC = new End(null, Double.NaN);
    }

    record Span(TrackGeometry geometry, boolean tooLong) {}

    private QuickTrackGeometry() {}

    static List<Span> solve(List<TrackVector> points, double gauge, End start, End end) {
        int count = points.size();
        if (count < 2) return List.of();
        var chords = new TrackVector[count - 1];
        var chordLengths = new double[count - 1];
        var tooLong = new boolean[count - 1];
        for (int i = 0; i < chords.length; i++) {
            var a = points.get(i);
            var b = points.get(i + 1);
            chords[i] = unit(b.x() - a.x(), b.z() - a.z());
            chordLengths[i] = Math.hypot(b.x() - a.x(), b.z() - a.z());
            tooLong[i] = Math.hypot(chordLengths[i], b.y() - a.y()) > TrackPlacementGeometry.MAX_LENGTH;
        }

        var directions = new TrackVector[count];
        directions[0] = start.direction() == null ? chords[0] : start.direction();
        directions[count - 1] = end.direction() == null ? chords[count - 2] : end.direction();
        for (int i = 1; i < count - 1; i++) {
            var before = chords[i - 1];
            var after = chords[i];
            directions[i] = before == null ? after : after == null ? before
                    : unit(before.x() + after.x(), before.z() + after.z());
        }

        var horizontal = new TrackGeometry[count - 1];
        var secants = new double[count - 1];
        for (int i = 0; i < horizontal.length; i++) {
            var a = points.get(i);
            var b = points.get(i + 1);
            var from = directions[i];
            var to = directions[i + 1];
            double chord = chordLengths[i];
            secants[i] = chord > 0 ? (b.y() - a.y()) / chord : 0;
            if (tooLong[i] || chords[i] == null || from == null || to == null) continue;
            try {
                List<TrackPoint> controls = aligned(from, chords[i]) && aligned(to, chords[i]) ? List.of()
                        : List.of(control(a, from, chord / 3), control(b, to, -chord / 3));
                var flat = new TrackGeometryDefinition(controls, List.of()).create(
                        new TrackVector(a.x(), 0, a.z()), new TrackVector(b.x(), 0, b.z()), gauge);
                horizontal[i] = flat;
                secants[i] = (b.y() - a.y()) / flat.getLength();
            } catch (IllegalArgumentException exception) {
                // The other spans are still useful to show while this one is edited.
            }
        }

        var grades = new double[count];
        grades[0] = Double.isNaN(start.grade()) ? secants[0] : start.grade();
        grades[count - 1] = Double.isNaN(end.grade()) ? secants[count - 2] : end.grade();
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
                spans.add(new Span(geometry, geometry.getLength() > TrackPlacementGeometry.MAX_LENGTH));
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
