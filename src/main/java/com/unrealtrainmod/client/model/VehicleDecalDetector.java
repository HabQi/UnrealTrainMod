/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.model;

import com.unrealtrainmod.client.RenderCategory;
import com.unrealtrainmod.client.renderer.RenderBatch;
import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.model.ModelSource;
import com.unrealtrainmod.vehicle.VehicleActions;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.awt.geom.Area;
import java.awt.geom.Path2D;
import java.awt.geom.PathIterator;
import java.io.IOException;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import org.slf4j.LoggerFactory;

/** Reload-only detection of detached paint strips on the flat sides of fixed RTM bodies. */
final class VehicleDecalDetector {
    private static final org.slf4j.Logger LOGGER = LoggerFactory.getLogger(VehicleDecalDetector.class);
    private static final double MIN_GAP = .0001, MAX_GAP = .003, MAX_SPREAD = .0005;
    private static final double PLANE_EPS = .00002;
    private static final int MAX_CELLS = 512, MAX_NEIGHBORS = 4096, MAX_COVERS = 128;

    // Topology is positional: UV seams and flat shading duplicate vertices.
    private record Point(long x, long y, long z) {
        static Point of(float[] v, int p) {
            return new Point(Math.round(v[p] / PLANE_EPS), Math.round(v[p+1] / PLANE_EPS),
                    Math.round(v[p+2] / PLANE_EPS));
        }
    }

    private static final class Patch {
        Patch parent = this;
        boolean wall;
        double minY, maxY, minZ, maxZ, minX, maxX, area;

        Patch(Face face) {
            minY = face.y0; maxY = face.y1; minZ = face.z0; maxZ = face.z1;
            minX = face.near; maxX = face.far;
            area = Math.abs(face.cross) * .5;
        }

        Patch root() {
            Patch p = this;
            while (p.parent != p) {
                p.parent = p.parent.parent;
                p = p.parent;
            }
            return p;
        }

        void join(Patch other) {
            Patch a = root(), b = other.root();
            if (a == b) return;
            b.parent = a;
            a.wall |= b.wall;
            a.area += b.area;
            a.minY = Math.min(a.minY, b.minY); a.maxY = Math.max(a.maxY, b.maxY);
            a.minZ = Math.min(a.minZ, b.minZ); a.maxZ = Math.max(a.maxZ, b.maxZ);
            a.minX = Math.min(a.minX, b.minX); a.maxX = Math.max(a.maxX, b.maxX);
        }

        boolean strip() {
            double width = maxY - minY, length = maxZ - minZ;
            return !wall && maxX - minX <= PLANE_EPS && width >= .005 && width <= .30
                    && length >= .30 && length >= 4 * width && area >= .65 * width * length;
        }
    }

    private static final class Face {
        final RenderBatch batch;
        final int part, index, side;
        final double near, far, y0, y1, z0, z1, cross;
        Patch patch;
        Face visitedBy;
        boolean decal, support;

        Face(RenderBatch batch, int part, int index, int side) {
            this.batch = batch;
            this.part = part;
            this.index = index;
            this.side = side;
            near = Math.min(x(0), Math.min(x(1), x(2)));
            far = Math.max(x(0), Math.max(x(1), x(2)));
            y0 = Math.min(y(0), Math.min(y(1), y(2)));
            y1 = Math.max(y(0), Math.max(y(1), y(2)));
            z0 = Math.min(z(0), Math.min(z(1), z(2)));
            z1 = Math.max(z(0), Math.max(z(1), z(2)));
            cross = edge(0, y(2), z(2));
        }

        int vertex(int k) { return batch.mesh().indices()[index + k]; }
        double x(int k) { return side * batch.mesh().vertices()[vertex(k)*8]; }
        double y(int k) { return batch.mesh().vertices()[vertex(k)*8 + 1]; }
        double z(int k) { return batch.mesh().vertices()[vertex(k)*8 + 2]; }
        Point point(int k) { return Point.of(batch.mesh().vertices(), vertex(k)*8); }

        double edge(int k, double y, double z) {
            int next = (k + 1) % 3;
            return (y(next) - y(k)) * (z - z(k)) - (z(next) - z(k)) * (y - y(k));
        }

        boolean flat() {
            if (cross * side <= 1e-12 || far - near > PLANE_EPS) return false;
            double dy = (z(1)-z(0)) * (x(2)-x(0)) - (x(1)-x(0)) * (z(2)-z(0));
            double dz = (x(1)-x(0)) * (y(2)-y(0)) - (y(1)-y(0)) * (x(2)-x(0));
            // Each normal is within half a degree of its outward X axis.
            return dy*dy + dz*dz <= .000076 * cross*cross;
        }

        // A shared edge or corner alone is not an occluder.
        boolean separates(Face other) {
            int sign = cross > 0 ? 1 : -1;
            for (int e = 0; e < 3; e++) {
                if (edge(e, other.y(0), other.z(0)) * sign <= 1e-12
                        && edge(e, other.y(1), other.z(1)) * sign <= 1e-12
                        && edge(e, other.y(2), other.z(2)) * sign <= 1e-12) return true;
            }
            return false;
        }

        Area projection() {
            var path = new Path2D.Double();
            path.moveTo(y(0), z(0));
            path.lineTo(y(1), z(1));
            path.lineTo(y(2), z(2));
            path.closePath();
            return new Area(path);
        }
    }

    private final List<Face> faces = new ArrayList<>();
    private static final class Cell {
        double minDepth = Double.POSITIVE_INFINITY;
        final List<Face> nearby = new ArrayList<>();
    }

    private final Long2ObjectOpenHashMap<Cell> leftGrid = new Long2ObjectOpenHashMap<>();
    private final Long2ObjectOpenHashMap<Cell> rightGrid = new Long2ObjectOpenHashMap<>();

    private Long2ObjectOpenHashMap<Cell> grid(Face face) { return face.side < 0 ? leftGrid : rightGrid; }

    private final List<Face> covers = new ArrayList<>();
    private int candidates, blocked, accepted, protectedCount;

    static List<ModelPart> split(ModelSource source, List<ModelPart> parts, Set<String> moving,
                                 TexturePool textures, Set<RenderBatch> backing) throws IOException {
        long start = System.nanoTime();
        var detector = new VehicleDecalDetector();
        boolean complete = detector.collect(parts, moving, textures);
        if (complete) detector.identify();
        var result = detector.accepted == 0 ? parts : detector.partition(parts, backing);
        LOGGER.info(
                "Vehicle decals {} complete={} sideTriangles={} candidates={} blocked={} accepted={} protected={} elapsedMs={}",
                source.model().entry(), complete, detector.faces.size(), detector.candidates, detector.blocked,
                detector.accepted, detector.protectedCount, (System.nanoTime() - start) / 1e6);
        return result;
    }

    private static int cell(double value) { return (int)Math.floor(value * 4); }
    private static long key(int y, int z) { return ((long)y << 32) | (z & 0xffffffffL); }

    private boolean collect(List<ModelPart> parts, Set<String> moving, TexturePool textures) throws IOException {
        double maxX = 0;
        for (var part : parts) if (part.visible()) for (var batch : part.batches()) {
            if (batch.isLightLayer()) continue;
            var mesh = batch.mesh();
            for (int v : mesh.indices()) maxX = Math.max(maxX, Math.abs(mesh.vertices()[v*8]));
        }
        double sideLimit = maxX * .80;
        for (var part : parts) {
            if (!part.visible()) continue;
            boolean fixed = !moving.contains(VehicleActions.key(part.name()));
            var lit = new IdentityHashMap<float[], BitSet>();
            for (var batch : part.batches()) if (batch.isLightLayer()) {
                var lights = lit.computeIfAbsent(batch.mesh().vertices(), ignored -> new BitSet());
                for (int v : batch.mesh().indices()) lights.set(v);
            }
            for (var batch : part.batches()) {
                if (batch.isLightLayer()) continue;
                var mesh = batch.mesh();
                var vertices = mesh.vertices();
                var lights = lit.get(vertices);
                boolean eligible = fixed && batch.category() == RenderCategory.CUTOUT && !batch.doubleSided()
                        && !batch.texture().equals(TextureLoader.MISSING);
                TextureAlpha alpha = null;
                for (int j = 0; j < mesh.indices().length; j += 3) {
                    if ((j & 4095) == 0 && Thread.currentThread().isInterrupted()) throw new CancellationException();
                    int a = mesh.indices()[j], b = mesh.indices()[j+1], c = mesh.indices()[j+2];
                    float xa = vertices[a*8], xb = vertices[b*8], xc = vertices[c*8];
                    double left = Math.min(xa, Math.min(xb, xc)), right = Math.max(xa, Math.max(xb, xc));
                    if (left > -sideLimit && right < sideLimit) continue;
                    // A spanning face can block either side, never use it as paint or backing.
                    for (int side = -1; side <= 1; side += 2) {
                        if (side < 0 ? left > -sideLimit : right < sideLimit) continue;
                        var f = new Face(batch, part.index(), j, side);
                        int y0 = cell(f.y0), y1 = cell(f.y1), z0 = cell(f.z0), z1 = cell(f.z1);
                        if (y1 == Integer.MAX_VALUE || z1 == Integer.MAX_VALUE
                                || (y1 - (double)y0 + 1) * (z1 - (double)z0 + 1) > MAX_CELLS) return false;
                        if (eligible && f.flat() && (lights == null || !(lights.get(a) || lights.get(b) || lights.get(c)))
                                && ((mesh.colors()[a] & mesh.colors()[b] & mesh.colors()[c]) >>> 24) == 255) {
                            if (alpha == null) alpha = batch.texture().equals(TextureLoader.WHITE)
                                    ? TextureAlpha.FULLY_OPAQUE : textures.alpha(textures.entry(batch.texture()));
                            if (alpha.fullyOpaque(vertices, a, b, c)) f.patch = new Patch(f);
                        }
                        faces.add(f);
                    }
                }
            }
        }
        return true;
    }

    private void identify() {
        var points = new HashMap<Point, Face>();
        for (var f : faces) if (f.patch != null) {
            for (int k = 0; k < 3; k++) {
                var adjacent = points.putIfAbsent(f.point(k), f);
                if (adjacent == null) continue;
                if (f.part == adjacent.part) f.patch.join(adjacent.patch);
                else f.patch.root().wall = adjacent.patch.root().wall = true;
            }
        }
        // Reject the whole connected sheet if even one corner attaches to a side wall or a moving part.
        for (var f : faces) if (f.patch == null) {
            for (int k = 0; k < 3; k++) {
                var adjacent = points.get(f.point(k));
                if (adjacent != null) adjacent.patch.root().wall = true;
            }
        }
        points.clear();
        // Populate only occupied strip cells, pruning interior triangles before the pairwise queries.
        var strips = new ArrayList<Face>();
        for (var f : faces) {
            if (f.patch == null || !f.patch.root().strip()) continue;
            strips.add(f);
            var grid = grid(f);
            for (int y = cell(f.y0); y <= cell(f.y1); y++) for (int z = cell(f.z0); z <= cell(f.z1); z++) {
                var cell = grid.computeIfAbsent(key(y, z), ignored -> new Cell());
                cell.minDepth = Math.min(cell.minDepth, f.near - MAX_GAP);
            }
        }
        candidates = strips.size();
        if (strips.isEmpty()) return;
        for (var f : faces) {
            var grid = grid(f);
            for (int y = cell(f.y0); y <= cell(f.y1); y++) for (int z = cell(f.z0); z <= cell(f.z1); z++) {
                var cell = grid.get(key(y, z));
                if (cell != null && f.far >= cell.minDepth && cell.nearby.size() <= MAX_NEIGHBORS) cell.nearby.add(f);
            }
        }
        for (var f : strips) {
            if (Thread.currentThread().isInterrupted()) throw new CancellationException();
            if (!supported(f)) continue;
            f.decal = true;
            accepted++;
            for (var base : covers) {
                base.support = true;
                for (int k = 0; k < 3; k++) points.put(base.point(k), base);
            }
        }
        // Keep the support and its one-ring boundary out of LOD2 simplification.
        if (accepted == 0) return;
        for (var f : faces) if (!f.decal && f.batch.category() == RenderCategory.CUTOUT) {
            for (int k = 0; k < 3 && !f.support; k++) f.support = points.containsKey(f.point(k));
        }
    }

    private boolean supported(Face f) {
        covers.clear();
        double min = MAX_GAP, max = MIN_GAP;
        int scanned = 0;
        var patch = f.patch.root();
        var grid = grid(f);
        boolean extendsBeyond = false;
        for (int y = cell(f.y0); y <= cell(f.y1); y++) for (int z = cell(f.z0); z <= cell(f.z1); z++) {
            var nearby = grid.get(key(y, z)).nearby;
            if (nearby.size() > MAX_NEIGHBORS) return false;
            for (var other : nearby) {
                if (other == f || other.visitedBy == f) continue;
                if (++scanned > MAX_NEIGHBORS) return false;
                other.visitedBy = f;
                if (other.far < f.near - MAX_GAP || other.y1 <= f.y0 || other.y0 >= f.y1
                        || other.z1 <= f.z0 || other.z0 >= f.z1 || f.separates(other) || other.separates(f)) continue;
                // Include every part and material as a potential obstruction, even glass and closed doors.
                double gap = f.near - other.far;
                if (gap < MIN_GAP) {
                    blocked++;
                    return false;
                }
                if (other.part != f.part || other.patch == null || f.far - other.near > MAX_GAP) return false;
                min = Math.min(min, gap);
                max = Math.max(max, f.far - other.near);
                if (max - min > MAX_SPREAD || covers.size() == MAX_COVERS) return false;
                extendsBeyond |= other.y0 < patch.minY - .001 || other.y1 > patch.maxY + .001;
                covers.add(other);
            }
        }
        if (!extendsBeyond || !covered(f, 1.0 / 3, 1.0 / 3)
                || !covered(f, .8, .1) || !covered(f, .1, .8) || !covered(f, .1, .1)) return false;
        // Subtract the union, so overlapping backing triangles cannot hide holes by double counting.
        var gaps = f.projection();
        for (var base : covers) {
            gaps.subtract(base.projection());
            if (gaps.isEmpty()) return true;
        }
        return area(gaps) <= Math.abs(f.cross) * .005;
    }

    private boolean covered(Face f, double a, double b) {
        double y = a*f.y(0) + b*f.y(1) + (1-a-b)*f.y(2);
        double z = a*f.z(0) + b*f.z(1) + (1-a-b)*f.z(2);
        for (var base : covers) {
            if (base.edge(0, y, z) * f.side >= -1e-12 && base.edge(1, y, z) * f.side >= -1e-12
                    && base.edge(2, y, z) * f.side >= -1e-12) return true;
        }
        return false;
    }

    private static double area(Area gaps) {
        double twice = 0, x = 0, y = 0, startX = 0, startY = 0;
        double[] v = new double[2];
        for (var it = gaps.getPathIterator(null); !it.isDone(); it.next()) {
            int type = it.currentSegment(v);
            if (type == PathIterator.SEG_MOVETO) {
                startX = v[0]; startY = v[1];
            } else {
                if (type == PathIterator.SEG_CLOSE) { v[0] = startX; v[1] = startY; }
                twice += x * v[1] - y * v[0];
            }
            x = v[0]; y = v[1];
        }
        return Math.abs(twice) * .5;
    }

    private List<ModelPart> partition(List<ModelPart> parts, Set<RenderBatch> backing) {
        var decals = new IdentityHashMap<RenderBatch, BitSet>();
        var protectedFaces = new IdentityHashMap<RenderBatch, BitSet>();
        for (var f : faces) {
            if (f.decal) decals.computeIfAbsent(f.batch, ignored -> new BitSet()).set(f.index / 3);
            else if (f.support) protectedFaces.computeIfAbsent(f.batch, ignored -> new BitSet()).set(f.index / 3);
        }
        var empty = new BitSet();
        var result = new ArrayList<ModelPart>(parts.size());
        for (var part : parts) {
            var split = new ArrayList<RenderBatch>();
            for (var batch : part.batches()) {
                if (!decals.containsKey(batch) && !protectedFaces.containsKey(batch)) {
                    split.add(batch);
                    continue;
                }
                var paint = decals.getOrDefault(batch, empty);
                var keep = protectedFaces.getOrDefault(batch, empty);
                int paintStart = batch.indexCount() - paint.cardinality() * 3;
                int keepStart = paintStart - keep.cardinality() * 3;
                protectedCount += keep.cardinality();
                int normal = 0, fixed = keepStart, offset = paintStart;
                var mesh = batch.mesh();
                int[] indices = new int[batch.indexCount()];
                for (int j = 0; j < indices.length; j += 3) {
                    int target;
                    if (paint.get(j / 3)) { target = offset; offset += 3; }
                    else if (keep.get(j / 3)) { target = fixed; fixed += 3; }
                    else { target = normal; normal += 3; }
                    System.arraycopy(mesh.indices(), j, indices, target, 3);
                }
                var ordered = new IndexedMesh(mesh.vertices(), mesh.colors(), indices);
                if (keepStart > 0) split.add(batch.cutoutRange(ordered, 0, keepStart, false));
                if (paintStart > keepStart) {
                    var base = batch.cutoutRange(ordered, keepStart, paintStart - keepStart, false);
                    backing.add(base);
                    split.add(base);
                }
                if (offset > paintStart) split.add(batch.cutoutRange(ordered, paintStart, offset - paintStart, true));
            }
            result.add(new ModelPart(part.index(), part.name(), part.visible(), split));
        }
        return result;
    }
}
