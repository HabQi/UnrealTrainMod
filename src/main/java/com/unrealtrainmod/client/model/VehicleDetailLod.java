/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.model;

import com.mojang.blaze3d.vertex.PoseStack;
import com.unrealtrainmod.client.model.VehicleOcclusion.Point;
import com.unrealtrainmod.model.IndexedMesh;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import java.util.Collection;
import java.util.HashMap;
import org.joml.Vector3d;

/** Second pass on one rigid draw and texture tile. Only positions are shared across UV/normal splits. */
final class VehicleDetailLod {
    private static final float MAX_PART_SIZE = .20f;
    private static final double SMALL_CELL = .025;

    record Result(int[] retained, IndexedMesh clustered, int removed) {}

    static final class Part {
        float minX = Float.POSITIVE_INFINITY, minY = minX, minZ = minX;
        float maxX = Float.NEGATIVE_INFINITY, maxY = maxX, maxZ = maxX;
        int removed, kept;
        boolean rejected;

        void include(Point p) {
            minX = Math.min(minX, p.x());
            minY = Math.min(minY, p.y());
            minZ = Math.min(minZ, p.z());
            maxX = Math.max(maxX, p.x());
            maxY = Math.max(maxY, p.y());
            maxZ = Math.max(maxZ, p.z());
            rejected |= maxX - minX > MAX_PART_SIZE || maxY - minY > MAX_PART_SIZE || maxZ - minZ > MAX_PART_SIZE;
        }

        boolean reduced() { return !rejected && removed > 0 && kept >= 4; }
    }

    static final class Vertex {
        final Point p;
        final int index;
        Vertex parent = this, target = this;
        Part part;
        Cell cell;
        boolean pinned, outside, boundary, exposedNeighbor, paired;

        Vertex(Point p, int index) {
            this.p = p;
            this.index = index;
        }

        Vertex root() {
            var v = this;
            while (v.parent != v) {
                v.parent = v.parent.parent;
                v = v.parent;
            }
            return v;
        }

        void join(Vertex other) {
            var a = root();
            var b = other.root();
            if (a.index < b.index) b.parent = a;
            else a.parent = b;
        }
    }

    record Cell(double x, double y, double z) {
        static Cell at(Point p, double width) {
            return new Cell(center(p.x(), width), center(p.y(), width), center(p.z(), width));
        }

        private static double center(float coordinate, double width) {
            return (Math.floor(coordinate / width) + .5) * width;
        }

        double distanceSquared(Point p) {
            double dx = p.x() - x, dy = p.y() - y, dz = p.z() - z;
            return dx * dx + dy * dy + dz * dz;
        }
    }

    private VehicleDetailLod() {}

    static Result reduce(IndexedMesh mesh, int[] indices, PoseStack.Pose pose, VehicleOcclusion occlusion,
                         VehicleBogieLod.Stats bogieStats) {
        boolean bogie = bogieStats != null;
        var transform = pose == null ? null : pose.pose();
        var vertices = new Vertex[mesh.colors().length];
        var positions = new HashMap<Point, Vertex>();
        for (int index : indices) {
            if (vertices[index] != null) continue;
            var point = Point.at(mesh.vertices(), index, transform);
            vertices[index] = positions.computeIfAbsent(point, p -> new Vertex(p, index));
        }
        // Connect by geometric position, so a hard edge or UV split cannot detach a patch of the shell.
        for (int i = 0; i < indices.length; i += 3) {
            var a = vertices[indices[i]];
            a.join(vertices[indices[i + 1]]);
            a.join(vertices[indices[i + 2]]);
        }
        long classifyStart = bogie ? System.nanoTime() : 0;
        for (var v : positions.values()) {
            var root = v.root();
            if (root.part == null) root.part = new Part();
            v.part = root.part;
            if (bogie) VehicleBogieLod.classify(v, occlusion, bogieStats);
            else {
                v.part.include(v.p);
                if (occlusion.seam(v.p)) v.part.rejected = true;
            }
        }

        if (bogie) bogieStats.occlusionNanos += System.nanoTime() - classifyStart;
        protectEdges(indices, vertices, bogie);
        if (bogie) {
            if (!VehicleBogieLod.reduce(indices, vertices, bogieStats)) return null;
        } else {
            if (!cluster(positions.values(), SMALL_CELL)) return null;
            checkParts(indices, vertices);
            if (positions.values().stream().noneMatch(v -> v.part.reduced())) return null;
        }
        var retained = new IntArrayList();
        var moved = new IntArrayList();
        int removed = 0;
        for (int i = 0; i < indices.length; i += 3) {
            var a = vertices[indices[i]];
            var b = vertices[indices[i + 1]];
            var c = vertices[indices[i + 2]];
            if (!a.part.reduced() || a == a.target && b == b.target && c == c.target) {
                retained.addElements(retained.size(), indices, i, 3);
            } else if (collapsed(a, b, c)) removed++;
            else moved.addElements(moved.size(), indices, i, 3);
        }
        IndexedMesh clustered = null;
        if (!moved.isEmpty()) {
            var source = new IntArrayList();
            clustered = VehicleLod.compact(mesh, moved.toIntArray(), 0, moved.size(), source);
            for (int i = 0; i < source.size(); i++) {
                var v = vertices[source.getInt(i)];
                System.arraycopy(mesh.vertices(), v.target.index * 8, clustered.vertices(), i * 8, 3);
            }
        }
        return new Result(retained.toIntArray(), clustered, removed);
    }

    private static void protectEdges(int[] indices, Vertex[] vertices, boolean bogie) {
        var edges = new Long2ByteOpenHashMap();
        for (int i = 0; i < indices.length; i += 3) {
            var a = vertices[indices[i]];
            if (a.part.rejected) continue;
            var b = vertices[indices[i + 1]];
            var c = vertices[indices[i + 2]];
            if (bogie && (a.outside || b.outside || c.outside)) {
                a.exposedNeighbor = b.exposedNeighbor = c.exposedNeighbor = true;
            }
            edge(edges, a.index, b.index);
            edge(edges, b.index, c.index);
            edge(edges, c.index, a.index);
        }
        for (var entry : edges.long2ByteEntrySet()) {
            if (entry.getByteValue() == 3) continue;
            long key = entry.getLongKey();
            var a = vertices[(int)(key >>> 32)];
            var b = vertices[(int)key];
            if (bogie) a.boundary = b.boundary = true;
            else a.part.rejected = true;
        }
    }

    private static boolean cluster(Collection<Vertex> positions, double width) {
        // Nearby independent parts may share a representative, but never create faces between them.
        var cells = new HashMap<Cell, Vertex>();
        for (var v : positions) {
            if (v.part.rejected) continue;
            var cell = Cell.at(v.p, width);
            v.cell = cell;
            var old = cells.putIfAbsent(cell, v);
            if (old == null) continue;
            int order = Double.compare(cell.distanceSquared(v.p), cell.distanceSquared(old.p));
            if (order < 0 || order == 0 && v.index < old.index) cells.put(cell, v);
        }
        boolean changed = false;
        for (var v : positions) {
            if (v.cell == null) continue;
            var target = cells.get(v.cell);
            if (target == v) continue;
            double dx = v.p.x() - target.p.x(), dy = v.p.y() - target.p.y(), dz = v.p.z() - target.p.z();
            if (dx * dx + dy * dy + dz * dz > width * width) continue;
            v.target = target;
            changed = true;
        }
        return changed;
    }

    private static void checkParts(int[] indices, Vertex[] vertices) {
        var edges = new Long2ByteOpenHashMap();
        for (int i = 0; i < indices.length; i += 3) {
            var a = vertices[indices[i]];
            var part = a.part;
            if (part.rejected) continue;
            var b = vertices[indices[i + 1]];
            var c = vertices[indices[i + 2]];
            if (a == b || b == c || c == a) part.rejected = true;
            else if (collapsed(a, b, c)) part.removed++;
            else {
                part.kept++;
                if ((a != a.target || b != b.target || c != c.target) && !sameFacing(a, b, c, a.target)) part.rejected = true;
                // A duplicate directed edge indicates that two faces folded onto the same side.
                if (!edge(edges, a.target.index, b.target.index)
                        || !edge(edges, b.target.index, c.target.index)
                        || !edge(edges, c.target.index, a.target.index)) part.rejected = true;
            }
        }
    }

    private static boolean edge(Long2ByteOpenHashMap edges, int a, int b) {
        long key = ((long)Math.min(a, b) << 32) | Math.max(a, b);
        int direction = a < b ? 1 : 2;
        int mask = edges.get(key);
        boolean unique = mask < 4 && (mask & direction) == 0;
        edges.put(key, (byte)(unique ? mask | direction : 4));
        return unique;
    }

    static boolean collapsed(Vertex a, Vertex b, Vertex c) {
        return a.target == b.target || b.target == c.target || c.target == a.target;
    }

    static boolean sameFacing(Vertex a, Vertex b, Vertex c, Vertex targetA) {
        var before = normal(a.p, b.p, c.p);
        var after = normal(targetA.p, b.target.p, c.target.p);
        double dot = before.dot(after);
        return dot > 0 && dot * dot >= .5 * before.lengthSquared() * after.lengthSquared();
    }

    private static Vector3d normal(Point a, Point b, Point c) {
        return new Vector3d(b.x() - a.x(), b.y() - a.y(), b.z() - a.z())
                .cross(c.x() - a.x(), c.y() - a.y(), c.z() - a.z());
    }
}
