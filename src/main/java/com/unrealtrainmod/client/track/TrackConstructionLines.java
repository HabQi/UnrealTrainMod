/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.track;

import static com.unrealtrainmod.track.mesh.TrackMeshBuilder.RAIL_HEIGHT;
import static com.unrealtrainmod.track.mesh.TrackMeshBuilder.RAIL_WIDTH;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.unrealtrainmod.track.geometry.TrackGeometry;
import com.unrealtrainmod.track.geometry.TrackPose;
import com.unrealtrainmod.track.geometry.TrackVector;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

/** World-space lines cached for the current construction draft. */
final class TrackConstructionLines {
    static final int WHITE = 0xFFFFFFFF;

    private TrackConstructionLines() {}

    record Edge(TrackVector start, TrackVector end) {
        void render(VertexConsumer lines, Vec3 camera, int color) {
            line(lines, start, end, camera, color);
        }
    }

    record Wireframe(List<Edge> rails, List<Edge> center) {
        void render(VertexConsumer lines, Vec3 camera, int railColor, int centerColor) {
            for (var edge : rails) edge.render(lines, camera, railColor);
            for (var edge : center) edge.render(lines, camera, centerColor);
        }
    }

    static List<TrackPose> sample(TrackGeometry geometry) {
        double length = geometry.getLength();
        int steps = Math.max(1, (int)Math.ceil(length / 0.5));
        var poses = new ArrayList<TrackPose>(steps + 1);
        for (int i = 0; i <= steps; i++) poses.add(geometry.sample(length * i / steps));
        return poses;
    }

    static Wireframe wireframe(List<TrackPose> poses, boolean capStart, boolean capEnd) {
        int steps = poses.size() - 1;
        var rails = new ArrayList<Edge>(8 * steps + (capStart ? 8 : 0) + (capEnd ? 8 : 0));
        var center = new ArrayList<Edge>(steps);
        var first = poses.getFirst();
        double offset = (first.gauge() + RAIL_WIDTH) / 2;
        TrackVector[][] previous = {section(first, -offset), section(first, offset)};
        for (int step = 1; step <= steps; step++) {
            var pose = poses.get(step);
            center.add(new Edge(poses.get(step - 1).position(), pose.position()));
            for (int side = 0; side < 2; side++) {
                var start = previous[side];
                var end = section(pose, side == 0 ? -offset : offset);
                for (int corner = 0; corner < 4; corner++) {
                    rails.add(new Edge(start[corner], end[corner]));
                    int next = (corner + 1) % 4;
                    if (step == 1 && capStart) rails.add(new Edge(start[corner], start[next]));
                    if (step == steps && capEnd) rails.add(new Edge(end[corner], end[next]));
                }
                previous[side] = end;
            }
        }
        return new Wireframe(List.copyOf(rails), List.copyOf(center));
    }

    static List<Edge> outline(Map<BlockPos, Integer> volume) {
        var edges = new ArrayList<Edge>();
        for (var entry : volume.entrySet()) {
            BlockPos p = entry.getKey();
            double y = p.getY() + entry.getValue() / 16.0 + 0.015;
            var a = new TrackVector(p.getX(), y, p.getZ());
            var b = new TrackVector(p.getX() + 1, y, p.getZ());
            var c = new TrackVector(p.getX() + 1, y, p.getZ() + 1);
            var d = new TrackVector(p.getX(), y, p.getZ() + 1);
            if (!volume.containsKey(p.north())) edges.add(new Edge(a, b));
            if (!volume.containsKey(p.east())) edges.add(new Edge(b, c));
            if (!volume.containsKey(p.south())) edges.add(new Edge(c, d));
            if (!volume.containsKey(p.west())) edges.add(new Edge(d, a));
        }
        return List.copyOf(edges);
    }

    static void line(VertexConsumer lines, TrackVector a, TrackVector b, Vec3 camera, int color) {
        double x = b.x() - a.x(), y = b.y() - a.y(), z = b.z() - a.z();
        double length = Math.sqrt(x * x + y * y + z * z);
        if (length == 0) return;
        float nx = (float)(x / length), ny = (float)(y / length), nz = (float)(z / length);
        lines.addVertex((float)(a.x() - camera.x), (float)(a.y() - camera.y), (float)(a.z() - camera.z))
                .setColor(color).setNormal(nx, ny, nz);
        lines.addVertex((float)(b.x() - camera.x), (float)(b.y() - camera.y), (float)(b.z() - camera.z))
                .setColor(color).setNormal(nx, ny, nz);
    }

    private static TrackVector[] section(TrackPose pose, double center) {
        double left = center - RAIL_WIDTH / 2, right = center + RAIL_WIDTH / 2;
        return new TrackVector[]{corner(pose, left, 0), corner(pose, right, 0),
                corner(pose, right, -RAIL_HEIGHT), corner(pose, left, -RAIL_HEIGHT)};
    }

    private static TrackVector corner(TrackPose pose, double lateral, double normal) {
        var p = pose.position();
        var l = pose.lateral();
        var n = pose.normal();
        return new TrackVector(p.x() + l.x() * lateral + n.x() * normal,
                p.y() + l.y() * lateral + n.y() * normal, p.z() + l.z() * lateral + n.z() * normal);
    }
}
