/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.model;

import com.unrealtrainmod.client.RenderCategory;
import com.unrealtrainmod.model.IndexedMesh;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.joml.Matrix4fc;
import org.joml.Vector3f;

/** Samples the outside of the rigid mesh in vehicle space, without using material opacity. */
final class VehicleOcclusion {
    private static final double CLEARANCE = 0.20;
    private static final double EDGE_EPSILON = 1e-6;
    private static final Direction[] DIRECTIONS = directions();
    private static final Direction LEFT = new Direction(-1, 0, 0, -1, 0, 0);
    private static final Direction RIGHT = new Direction(1, 0, 0, 1, 0, 0);
    private static final Direction[] LEFT_FAN = sideFan(-1);
    private static final Direction[] RIGHT_FAN = sideFan(1);

    enum BogieVisibility { MARGIN, EXPOSED, DIRECT, OBLIQUE }

    private static Direction[] sideFan(int side) {
        double x = side * 2 / Math.sqrt(5), offset = 1 / Math.sqrt(5);
        return new Direction[] {
                new Direction(x, offset, 0, 1 / x, 1 / offset, 0),
                new Direction(x, -offset, 0, 1 / x, -1 / offset, 0),
                new Direction(x, 0, offset, 1 / x, 0, 1 / offset),
                new Direction(x, 0, -offset, 1 / x, 0, -1 / offset)
        };
    }

    record Point(float x, float y, float z) {
        Point {
            // A pose can introduce negative zero at the same position as an untransformed vertex.
            x += 0f;
            y += 0f;
            z += 0f;
        }

        static Point at(float[] vertices, int index, Matrix4fc pose) {
            int offset = index * 8;
            float x = vertices[offset], y = vertices[offset + 1], z = vertices[offset + 2];
            if (pose == null) return new Point(x, y, z);
            var transformed = new Vector3f(x, y, z);
            pose.transformPosition(transformed);
            return new Point(transformed.x(), transformed.y(), transformed.z());
        }

        Point midway(Point other) { return new Point((x + other.x) * .5f, (y + other.y) * .5f, (z + other.z) * .5f); }
    }

    private record Direction(double x, double y, double z, double invX, double invY, double invZ) {}

    private static Direction[] directions() {
        var directions = new ArrayList<Direction>(14);
        // Axial rays reject most exposed triangles before the oblique directions are considered.
        for (int axes : new int[]{1, 3}) {
            for (int x = -1; x <= 1; x++) for (int y = -1; y <= 1; y++) for (int z = -1; z <= 1; z++) {
                if (x * x + y * y + z * z != axes) continue;
                double length = Math.sqrt(axes);
                double dx = x / length, dy = y / length, dz = z / length;
                directions.add(new Direction(dx, dy, dz, 1 / dx, 1 / dy, 1 / dz));
            }
        }
        return directions.toArray(Direction[]::new);
    }

    private record Bounds(float minX, float minY, float minZ, float maxX, float maxY, float maxZ) {
        static Bounds of(Point a, Point b, Point c) {
            return new Bounds(Math.min(a.x, Math.min(b.x, c.x)), Math.min(a.y, Math.min(b.y, c.y)), Math.min(a.z, Math.min(b.z, c.z)),
                    Math.max(a.x, Math.max(b.x, c.x)), Math.max(a.y, Math.max(b.y, c.y)), Math.max(a.z, Math.max(b.z, c.z)));
        }

        Bounds union(Bounds b) {
            return new Bounds(Math.min(minX, b.minX), Math.min(minY, b.minY), Math.min(minZ, b.minZ),
                    Math.max(maxX, b.maxX), Math.max(maxY, b.maxY), Math.max(maxZ, b.maxZ));
        }

        boolean containsWithClearance(Bounds b) {
            return minX + CLEARANCE < b.minX && b.maxX < maxX - CLEARANCE && minY + CLEARANCE < b.minY && b.maxY < maxY - CLEARANCE
                    && minZ + CLEARANCE < b.minZ && b.maxZ < maxZ - CLEARANCE;
        }

        boolean withinClearance(Bounds b) {
            return minX <= b.maxX + CLEARANCE && b.minX <= maxX + CLEARANCE
                    && minY <= b.maxY + CLEARANCE && b.minY <= maxY + CLEARANCE
                    && minZ <= b.maxZ + CLEARANCE && b.minZ <= maxZ + CLEARANCE;
        }

        double span() { return Math.max(maxX - minX, Math.max(maxY - minY, maxZ - minZ)); }

        int longestAxis() {
            double x = maxX - minX, y = maxY - minY, z = maxZ - minZ;
            return x >= y && x >= z ? 0 : y >= z ? 1 : 2;
        }

        double center(int axis) {
            return switch (axis) {
                case 0 -> ((double)minX + maxX) * .5;
                case 1 -> ((double)minY + maxY) * .5;
                default -> ((double)minZ + maxZ) * .5;
            };
        }

        boolean hit(Point p, Direction d) {
            if (d.x == 0 && (p.x < minX || p.x > maxX) || d.y == 0 && (p.y < minY || p.y > maxY)
                    || d.z == 0 && (p.z < minZ || p.z > maxZ)) return false;
            double near = CLEARANCE, far = Double.POSITIVE_INFINITY;
            if (d.x != 0) {
                double a = (minX - p.x) * d.invX, b = (maxX - p.x) * d.invX;
                near = Math.max(near, Math.min(a, b));
                far = Math.min(far, Math.max(a, b));
            }
            if (d.y != 0) {
                double a = (minY - p.y) * d.invY, b = (maxY - p.y) * d.invY;
                near = Math.max(near, Math.min(a, b));
                far = Math.min(far, Math.max(a, b));
            }
            if (d.z != 0) {
                double a = (minZ - p.z) * d.invZ, b = (maxZ - p.z) * d.invZ;
                near = Math.max(near, Math.min(a, b));
                far = Math.min(far, Math.max(a, b));
            }
            return near <= far;
        }
    }

    private record Triangle(Point a, Point b, Point c, Bounds bounds) {
        boolean hit(Point p, Direction d) {
            if (!bounds.hit(p, d)) return false;
            double ax = b.x - a.x, ay = b.y - a.y, az = b.z - a.z;
            double bx = c.x - a.x, by = c.y - a.y, bz = c.z - a.z;
            double hx = d.y * bz - d.z * by, hy = d.z * bx - d.x * bz, hz = d.x * by - d.y * bx;
            double determinant = ax * hx + ay * hy + az * hz;
            if (Math.abs(determinant) <= 1e-12) return false;
            double inverse = 1 / determinant;
            double px = p.x - a.x, py = p.y - a.y, pz = p.z - a.z;
            double u = (px * hx + py * hy + pz * hz) * inverse;
            if (u < -EDGE_EPSILON || u > 1 + EDGE_EPSILON) return false;
            double qx = py * az - pz * ay, qy = pz * ax - px * az, qz = px * ay - py * ax;
            double v = (d.x * qx + d.y * qy + d.z * qz) * inverse;
            return v >= -EDGE_EPSILON && u + v <= 1 + EDGE_EPSILON && (bx * qx + by * qy + bz * qz) * inverse > CLEARANCE;
        }
    }

    private record Node(Bounds bounds, int first, int end, Node left, Node right) {
        static Node build(Triangle[] triangles, int first, int end) {
            var bounds = triangles[first].bounds;
            for (int i = first + 1; i < end; i++) bounds = bounds.union(triangles[i].bounds);
            int count = end - first;
            if (count <= 8) return new Node(bounds, first, end, null, null);
            int axis = bounds.longestAxis(), middle = first;
            double split = bounds.center(axis);
            for (int i = first; i < end; i++) {
                if (triangles[i].bounds.center(axis) >= split) continue;
                var triangle = triangles[i];
                triangles[i] = triangles[middle];
                triangles[middle++] = triangle;
            }
            if (middle - first < count / 8 || end - middle < count / 8) {
                Arrays.sort(triangles, first, end, Comparator.comparingDouble(triangle -> triangle.bounds.center(axis)));
                middle = first + count / 2;
            }
            return new Node(bounds, first, end, build(triangles, first, middle), build(triangles, middle, end));
        }

        boolean blocked(Triangle[] triangles, Point origin, Direction direction) {
            if (!bounds.hit(origin, direction)) return false;
            if (left != null) return left.blocked(triangles, origin, direction) || right.blocked(triangles, origin, direction);
            for (int i = first; i < end; i++) if (triangles[i].hit(origin, direction)) return true;
            return false;
        }

        boolean nearExterior(Triangle[] triangles, Bounds region) {
            if (!bounds.withinClearance(region)) return false;
            if (left != null) return left.nearExterior(triangles, region) || right.nearExterior(triangles, region);
            for (int i = first; i < end; i++) if (triangles[i].bounds.withinClearance(region)) return true;
            return false;
        }
    }

    private final Triangle[] triangles;
    private final Node tree;
    private final Set<Point> seams;
    private final boolean markedInterior;
    private final Map<Point, Boolean> vertexVisibility = new HashMap<>();

    private VehicleOcclusion(Builder builder, boolean markedInterior) {
        triangles = builder.triangles.toArray(Triangle[]::new);
        tree = Node.build(triangles, 0, triangles.length);
        seams = builder.seams;
        this.markedInterior = markedInterior;
    }

    static VehicleOcclusion prepare(List<VehicleLod.Group> groups, Map<IndexedMesh, List<OpaqueBatchMerger.TileRange>> tiles,
                                    boolean markedInterior, boolean bogie) {
        var builder = new Builder();
        for (var group : groups) {
            var pose = group.localPose() == null ? null : group.localPose().pose();
            var points = new IdentityHashMap<IndexedMesh, Point[]>();
            for (var batch : group.selection().batches()) {
                if (batch.isLightLayer()) continue;
                boolean includeSurface = bogie ? batch.category() == RenderCategory.CUTOUT && !batch.decal()
                        : !markedInterior || !group.interior();
                var mesh = batch.mesh();
                var coordinates = points.computeIfAbsent(mesh, key -> new Point[key.colors().length]);
                var ranges = batch.category() == RenderCategory.CUTOUT ? tiles.getOrDefault(mesh, List.of())
                        : List.<OpaqueBatchMerger.TileRange>of();
                int start = batch.firstIndex(), end = start + batch.indexCount();
                int covered = start;
                for (var range : ranges) {
                    int first = Math.max(start, range.first()), last = Math.min(end, range.end());
                    if (first >= last) continue;
                    if (covered < first) builder.add(mesh, coordinates, pose, covered, first, includeSurface);
                    builder.add(mesh, coordinates, pose, first, last, includeSurface);
                    covered = last;
                }
                if (covered < end) builder.add(mesh, coordinates, pose, covered, end, includeSurface);
            }
        }
        return builder.triangles.isEmpty() ? null : new VehicleOcclusion(builder, markedInterior);
    }

    private static final class Builder {
        final List<Triangle> triangles = new ArrayList<>();
        final Map<Point, Integer> owners = new HashMap<>();
        final Set<Point> seams = new HashSet<>();
        private int nextRange;

        void add(IndexedMesh mesh, Point[] points, Matrix4fc pose, int first, int end, boolean includeSurface) {
            int range = nextRange++;
            var indices = mesh.indices();
            for (int i = first; i < end; i += 3) {
                int ia = indices[i], ib = indices[i + 1], ic = indices[i + 2];
                var a = point(mesh, points, ia, pose);
                var b = point(mesh, points, ib, pose);
                var c = point(mesh, points, ic, pose);
                mark(a, range);
                mark(b, range);
                mark(c, range);
                if (includeSurface) triangles.add(new Triangle(a, b, c, Bounds.of(a, b, c)));
            }
        }

        private void mark(Point point, int range) {
            var previous = owners.putIfAbsent(point, range);
            if (previous != null && previous != range) seams.add(point);
        }

        private static Point point(IndexedMesh mesh, Point[] points, int index, Matrix4fc pose) {
            var point = points[index];
            if (point == null) points[index] = point = Point.at(mesh.vertices(), index, pose);
            return point;
        }
    }

    boolean seam(Point point) { return seams.contains(point); }

    BogieVisibility bogieVisibility(Point p) {
        var b = tree.bounds;
        double width = b.maxX - b.minX;
        double margin = Math.max(CLEARANCE, width * .15);
        if (p.x <= b.minX + margin || p.x >= b.maxX - margin
                || p.y <= b.minY + .08 || p.y >= b.maxY - .08
                || p.z <= b.minZ + .12 || p.z >= b.maxZ - .12) return BogieVisibility.MARGIN;

        boolean left = tree.blocked(triangles, p, LEFT);
        boolean right = tree.blocked(triangles, p, RIGHT);
        if (left && right) return BogieVisibility.DIRECT;
        // Near a side frame, an unobstructed horizontal view still protects the outer detail.
        if (Math.abs(p.x - b.center(0)) > width * .20) return BogieVisibility.EXPOSED;
        int required = left || right ? 2 : 3;
        return (left || covered(p, LEFT_FAN, required)) && (right || covered(p, RIGHT_FAN, required))
                ? BogieVisibility.OBLIQUE : BogieVisibility.EXPOSED;
    }

    private boolean covered(Point p, Direction[] fan, int required) {
        int hits = 0;
        for (int i = 0; i < fan.length; i++) {
            if (tree.blocked(triangles, p, fan[i]) && ++hits >= required) return true;
            if (hits + fan.length - i - 1 < required) return false;
        }
        return false;
    }

    boolean deep(Point a, Point b, Point c) {
        var bounds = Bounds.of(a, b, c);
        if (!tree.bounds.containsWithClearance(bounds)) return false;
        if (markedInterior) return !tree.nearExterior(triangles, bounds);
        if (!vertexVisibility.computeIfAbsent(a, this::hidden) || !vertexVisibility.computeIfAbsent(b, this::hidden)
                || !vertexVisibility.computeIfAbsent(c, this::hidden)) return false;
        var middle = new Point((a.x + b.x + c.x) / 3, (a.y + b.y + c.y) / 3, (a.z + b.z + c.z) / 3);
        if (!hidden(middle)) return false;
        return bounds.span() <= .5 || hidden(a.midway(b)) && hidden(b.midway(c)) && hidden(c.midway(a));
    }

    private boolean hidden(Point point) {
        for (var direction : DIRECTIONS) if (!tree.blocked(triangles, point, direction)) return false;
        return true;
    }
}
