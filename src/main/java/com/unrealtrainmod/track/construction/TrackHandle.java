/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.track.construction;

import com.unrealtrainmod.track.TrackCurveParameters;
import com.unrealtrainmod.track.TrackPlacementGeometry;
import com.unrealtrainmod.track.TrackVerticalCurveParameters;
import com.unrealtrainmod.track.geometry.TrackGeometry;
import com.unrealtrainmod.track.geometry.TrackVector;
import net.minecraft.world.phys.Vec3;

/** World-space wrench target. Keep drawing, picking and server reach checks on the same control point. */
public record TrackHandle(TrackVector node, TrackVector tip, double length, double angle, double grade,
                          TrackVector opticalAxis, boolean locked) {
    public static final double STATION_FOOT_OFFSET = -0.3;
    public static final double STATION_PIVOT_HEIGHT = 1.38;
    private static final double LENS_FORWARD = 0.16;

    public boolean vertical() { return opticalAxis != null; }

    public TrackVector origin() { return vertical() ? lens(node, opticalAxis) : node; }

    public static TrackVector lens(TrackVector node, TrackVector direction) {
        return new TrackVector(node.x() + direction.x() * LENS_FORWARD,
                node.y() + STATION_FOOT_OFFSET + STATION_PIVOT_HEIGHT + direction.y() * LENS_FORWARD,
                node.z() + direction.z() * LENS_FORWARD);
    }

    public static double lensRun(double grade) {
        return LENS_FORWARD / Math.hypot(1, grade / 1000);
    }

    public static TrackHandle horizontal(TrackVector node, TrackVector other, TrackCurveParameters curve,
                                         boolean locked) {
        if (curve == null) {
            if (other == null) return null;
            curve = TrackPlacementGeometry.defaults(node, other, 0);
        }
        if (!locked && other != null) {
            curve = TrackPlacementGeometry.facing(curve, new TrackVector(other.x() - node.x(), 0, other.z() - node.z()));
        }
        var point = TrackPlacementGeometry.control(node, node, curve, true);
        var tip = new TrackVector(point.x(), node.y(), point.z());
        return new TrackHandle(node, tip, curve.length(), curve.angle(), 0, null, locked);
    }

    public static TrackHandle vertical(TrackGeometry flat, TrackVector start, TrackVector end,
                                       TrackVerticalCurveParameters first, TrackVerticalCurveParameters last,
                                       boolean atStart, boolean locked) {
        var curve = TrackPlacementGeometry.verticalDefaults(flat, start.y(), end.y(), first, last, atStart);
        return vertical(atStart ? start : end, atStart, curve.referenceYaw(), curve.grade(), curve.length(), locked);
    }

    public TrackHandle withProfile(boolean atStart, double grade, double length) {
        return vertical(node, atStart, angle, grade, length, locked);
    }

    /** The profile plane follows the endpoint tangent. Grade is always signed from start to end. */
    private static TrackHandle vertical(TrackVector node, boolean atStart, double yaw, double grade, double length, boolean locked) {
        double radians = Math.toRadians(yaw);
        double sign = atStart ? 1 : -1;
        double x = -Math.sin(radians) * sign, y = grade / 1000 * sign, z = Math.cos(radians) * sign;
        double scale = 1 / Math.hypot(1, y);
        var axis = new TrackVector(x * scale, y * scale, z * scale);
        var lens = lens(node, axis);
        var tip = new TrackVector(lens.x() + x * length, lens.y() + y * length, lens.z() + z * length);
        return new TrackHandle(node, tip, length, yaw, grade, axis, locked);
    }

    public boolean withinReach(Vec3 eye) {
        return eye.distanceToSqr(tip.x(), tip.y(), tip.z()) <= QuickTrackGeometry.HANDLE_REACH * QuickTrackGeometry.HANDLE_REACH;
    }
}
