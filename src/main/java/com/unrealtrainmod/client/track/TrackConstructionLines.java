/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.track;

import static com.unrealtrainmod.track.mesh.TrackMeshBuilder.RAIL_WIDTH;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.unrealtrainmod.track.geometry.TrackGeometry;
import com.unrealtrainmod.track.geometry.TrackPose;
import com.unrealtrainmod.track.geometry.TrackVector;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.world.phys.AABB;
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

    static Wireframe wireframe(List<TrackPose> poses) {
        int steps = poses.size() - 1;
        var rails = new ArrayList<Edge>(4 * steps);
        // Gauge measures the distance between the two inner edges at rail height.
        double inner = poses.getFirst().gauge() / 2;
        double outer = inner + RAIL_WIDTH;
        addRailEdge(rails, poses, -outer);
        addRailEdge(rails, poses, -inner);
        addRailEdge(rails, poses, inner);
        addRailEdge(rails, poses, outer);
        var center = new ArrayList<Edge>(steps);
        for (int step = 1; step <= steps; step++) {
            center.add(new Edge(poses.get(step - 1).position(), poses.get(step).position()));
        }
        return new Wireframe(List.copyOf(rails), List.copyOf(center));
    }

    private static void addRailEdge(List<Edge> rails, List<TrackPose> poses, double offset) {
        TrackVector previous = null;
        for (var pose : poses) {
            var p = pose.position();
            var lateral = pose.lateral();
            var point = new TrackVector(p.x() + lateral.x() * offset, p.y() + lateral.y() * offset,
                    p.z() + lateral.z() * offset);
            if (previous != null) rails.add(new Edge(previous, point));
            previous = point;
        }
    }

    static AABB handleBox(TrackVector tip, double radius) {
        return new AABB(tip.x() - radius, tip.y() - radius, tip.z() - radius,
                tip.x() + radius, tip.y() + radius, tip.z() + radius);
    }

    static void handle(PoseStack pose, VertexConsumer lines, Vec3 camera, TrackVector node, TrackVector tip,
                       AABB bounds, int color) {
        line(lines, node, tip, camera, color);
        LevelRenderer.renderLineBox(pose, lines, bounds.minX - camera.x, bounds.minY - camera.y, bounds.minZ - camera.z,
                bounds.maxX - camera.x, bounds.maxY - camera.y, bounds.maxZ - camera.z,
                ((color >> 16) & 255) / 255f, ((color >> 8) & 255) / 255f, (color & 255) / 255f, 1);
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
}
