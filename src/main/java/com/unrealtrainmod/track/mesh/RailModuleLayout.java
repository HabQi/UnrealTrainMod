/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.track.mesh;

import com.unrealtrainmod.track.geometry.TrackGeometry;
import com.unrealtrainmod.track.geometry.TrackPose;
import com.unrealtrainmod.track.geometry.TrackVector;
import com.unrealtrainmod.track.mesh.RailTrackMeshBuilder.RtmEndGrid;

/** A whole ordinary segment, sampled by index before chunk ownership and LOD selection. */
public final class RailModuleLayout {
    /** Reference-gauge dimensions. Offset is the midpoint of the outer sleeper rows. */
    public record Module(int rows, double offset, double width, double halfLength, double coverage) {
        public double minimum(double period, double turn) {
            double pitch = period / rows;
            return period - pitch + Math.max(pitch / 2, width + .01 + halfLength * turn);
        }
    }

    private final TrackGeometry geometry;
    private final double length, period, pitch, margin, step, separation;
    private final long count, pair;
    private final double flatShift;
    private final int locked;

    public static long count(double length, double period, double coverage) {
        return Math.max(Math.round(length / period), (long)Math.ceil(Math.nextDown(length / coverage)));
    }

    public RailModuleLayout(TrackGeometry geometry, Module module, double scale, double referencePeriod, long count) {
        this.geometry = geometry;
        this.count = count;
        length = geometry.getLength();
        period = referencePeriod * scale;
        pitch = period / module.rows();
        double coverage = module.coverage() * scale;
        // The inner edges of wide sleepers approach by roughly halfLength * turn.
        double curvature = count > 1 && module.rows() > 1 ? Math.abs(geometry.sample(length / 2).curvature()) : 0;
        double minimum = Math.min(period, module.minimum(referencePeriod, curvature * period) * scale);
        // Only spacing is fixed at the ends. Every module follows its own interval.
        int ends = (int)Math.min(count / 2, Math.ceil(RtmEndGrid.REACH / period));
        double spacing = 0;
        for (; ends > 0; ends--) {
            spacing = (length - (2 * ends - 1) * period) / (count - 2 * ends + 1);
            if (spacing >= minimum && spacing <= coverage) break;
        }
        locked = ends;
        if (ends == 0 && count > 1 && module.rows() > 1 && length < count * minimum) {
            // One integer-pitch interval shares a rigid frame. Keep all other intervals free.
            pair = (count - 2) / 2;
            long free = count - 2;
            double span = length - period;
            double required = free == 0 ? length - coverage : span - free * coverage;
            // Keep some rail overlap on a curve when the free gaps could use all of it.
            double rows = free > 0 && curvature > 0 && coverage > period
                    ? Math.floor(required / pitch) + 1 : Math.ceil(Math.nextDown(required / pitch));
            separation = rows >= module.rows() ? period : Math.max(1, rows) * pitch;
            if (free > 0) {
                double turn = curvature * (period + separation / free);
                minimum = Math.min(period, module.minimum(referencePeriod, turn) * scale);
            }
            step = free == 0 ? 0 : Math.clamp((span - separation) / free, minimum, coverage);
            margin = (length - free * step - separation) / 2;
        } else {
            pair = -1;
            separation = 0;
            if (ends == 0 && count > 1) {
                spacing = Math.clamp((length - period) / (count - 1), minimum, coverage);
            }
            step = spacing;
            margin = ends > 0 ? period / 2 : (length - (count - 1) * step) / 2;
        }
        double slack = Math.max(0, coverage / 2 - margin);
        flatShift = Math.clamp(-module.offset() * scale, -slack, slack);
    }

    // Flat packs measure rail coverage around the mesh origin. Correct a uniform
    // sleeper offset only as far as both ends of the running rails still reach.
    TrackPose flatPose(long index) {
        var frame = pose(index);
        return flatShift == 0 ? frame : shifted(frame, frame.position(), flatShift);
    }

    public int locked() { return locked; }

    double center(long index) {
        if (index < locked) return (index + .5) * period;
        if (index >= count - locked) return length - (count - index - .5) * period;
        if (locked > 0) return (locked - .5) * period + (index - locked + 1) * step;
        if (pair >= 0 && index > pair) return margin + (index - 1) * step + separation;
        return margin + index * step;
    }

    /** World-space sleeper group frame. Script origins are applied only when recording the matrix. */
    public TrackPose pose(long index) {
        double center = center(index);
        // A full-period gap can overlap the rails without sharing any sleeper rows.
        if (pair >= 0 && separation < period && (index == pair || index == pair + 1)) {
            double station = margin + pair * step + separation / 2;
            double half = (period - pitch + separation) / 2;
            var frame = geometry.sample(station);
            var a = geometry.sample(station - half).position();
            var b = geometry.sample(station + half).position();
            var p = frame.position();
            // Center the rigid group between its outer rows and midpoint on the curve.
            var mean = new TrackVector((a.x() + p.x() + b.x()) / 3, (a.y() + p.y() + b.y()) / 3,
                    (a.z() + p.z() + b.z()) / 3);
            return shifted(frame, mean, center - station);
        }
        double half = count == 1 ? length / 2 : Math.min(period / 2, Math.min(center, length - center));
        return RailTrackMeshBuilder.chord(geometry, center - half, center + half, 0);
    }

    private static TrackPose shifted(TrackPose frame, TrackVector center, double distance) {
        var p = NativeRailCurve.add(center, frame.tangent(), distance);
        return new TrackPose(p, frame.tangent(), frame.lateral(), frame.normal(), 0, frame.gauge());
    }
}
