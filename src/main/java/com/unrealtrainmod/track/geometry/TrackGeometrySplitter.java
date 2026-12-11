/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.track.geometry;

import java.util.ArrayList;
import java.util.List;

/** Splits a storable centerline into independently storable curves in travel order. */
public final class TrackGeometrySplitter {
    private TrackGeometrySplitter() {}

    public static List<TrackGeometry> split(TrackGeometry geometry, double maxLength) {
        if (!Double.isFinite(maxLength) || maxLength <= 0) throw new IllegalArgumentException("Invalid split length");
        double length = geometry.getLength();
        if (length <= maxLength) return List.of(geometry);
        int count = (int)Math.ceil(length / maxLength);
        // Independently rebuilt arc tables can place a nominally full-length piece just over the limit.
        while (true) {
            var pieces = new ArrayList<TrackGeometry>(count);
            double start = 0;
            for (int i = 1; i <= count; i++) {
                double end = i == count ? length : length * ((double)i / count);
                var piece = section(geometry, start, end);
                if (piece.getLength() > maxLength) break;
                pieces.add(piece);
                start = end;
            }
            if (pieces.size() == count) return List.copyOf(pieces);
            count++;
        }
    }

    private static TrackGeometry section(TrackGeometry source, double start, double end) {
        if (source instanceof VerticalTrackGeometry vertical) return vertical.subCurve(start, end);
        var a = source.sample(start);
        var b = source.sample(end);
        if (source instanceof BezierTrackGeometry bezier) {
            if (a.position().y() == b.position().y()) return bezier.subCurve(start, end);
            var horizontal = bezier.flatSection(start, end);
            double y0 = a.position().y(), y1 = b.position().y();
            double slope = a.tangent().y() / Math.hypot(a.tangent().x(), a.tangent().z());
            double h = horizontal.getLength(), handle = h / 3;
            return new VerticalTrackGeometry(horizontal, y0, y1,
                    new TrackPoint(handle, y0 + slope * handle),
                    new TrackPoint(h - handle, y1 - slope * handle));
        }
        if (source instanceof StraightTrackGeometry) return straight(a, b, a.position().y(), b.position().y());
        throw new IllegalArgumentException("Unsupported track geometry for splitting");
    }

    static TrackGeometry flatSection(TrackGeometry horizontal, double start, double end) {
        if (horizontal instanceof BezierTrackGeometry bezier) return bezier.flatSection(start, end);
        if (horizontal instanceof StraightTrackGeometry) return straight(horizontal.sample(start), horizontal.sample(end), 0, 0);
        throw new IllegalArgumentException("Unsupported horizontal geometry for splitting");
    }

    private static StraightTrackGeometry straight(TrackPose a, TrackPose b, double startHeight, double endHeight) {
        var first = a.position();
        var last = b.position();
        return new StraightTrackGeometry(new TrackPoint(first.x(), first.z()), new TrackPoint(last.x(), last.z()),
                new LinearGrade(startHeight, endHeight), a.gauge());
    }
}
