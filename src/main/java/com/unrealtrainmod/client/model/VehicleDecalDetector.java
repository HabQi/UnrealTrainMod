/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.model;

import com.unrealtrainmod.client.RenderCategory;
import com.unrealtrainmod.client.renderer.RenderBatch;
import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.model.MaterialRenderMode;
import com.unrealtrainmod.model.ModelSource;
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
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import net.minecraft.resources.ResourceLocation;
import org.slf4j.LoggerFactory;

/** Reload-only classification of paint and lettering on the flat sides of fixed vehicle bodies. */
final class VehicleDecalDetector {
    private static final org.slf4j.Logger LOGGER = LoggerFactory.getLogger(VehicleDecalDetector.class);
    private static final double MIN_GAP = .0001, MAX_GAP = .003, MAX_SPREAD = .0005;
    private static final double LABEL_GAP = .012;
    static final double PLANE_EPS = .00002;
    private static final int MAX_CELLS = 512, MAX_NEIGHBORS = 4096, MAX_COVERS = 128;

    // Topology is positional: UV seams and flat shading duplicate vertices.
    record Point(long x, long y, long z) {
        static Point of(float[] v, int p) {
            return new Point(Math.round(v[p] / PLANE_EPS), Math.round(v[p+1] / PLANE_EPS),
                    Math.round(v[p+2] / PLANE_EPS));
        }
    }

    static final class Patch {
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

    static final class Face {
        final RenderBatch batch;
        final int rigidGroup, index, side;
        final double near, far, y0, y1, z0, z1, cross;
        Patch patch;
        Label label;
        Face visitedBy;
        boolean decal, support;

        Face(RenderBatch batch, int rigidGroup, int index, int side) {
            this.batch = batch;
            this.rigidGroup = rigidGroup;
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
        double u(int k) { return batch.mesh().vertices()[vertex(k)*8 + 3]; }
        double v(int k) { return batch.mesh().vertices()[vertex(k)*8 + 4]; }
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

    // Lettering needs a complete, isolated quad. Neither half may be biased on its own.
    private record Quad(int group, long x, long y0, long y1, long z0, long z1) {
        static Quad of(Face f) {
            return new Quad(f.rigidGroup, Math.round(f.side * f.near / PLANE_EPS),
                    Math.round(f.y0 / PLANE_EPS), Math.round(f.y1 / PLANE_EPS),
                    Math.round(f.z0 / PLANE_EPS), Math.round(f.z1 / PLANE_EPS));
        }
    }

    private static final class Label {
        final Face first;
        final double u0, u1, v0, v1;
        Face second;
        boolean visible, mixed, invalid;
        int flip = -1;

        Label(Face f) {
            first = f;
            u0 = Math.min(f.u(0), Math.min(f.u(1), f.u(2)));
            u1 = Math.max(f.u(0), Math.max(f.u(1), f.u(2)));
            v0 = Math.min(f.v(0), Math.min(f.v(1), f.v(2)));
            v1 = Math.max(f.v(0), Math.max(f.v(1), f.v(2)));
        }

        void pair(Face f) {
            if (second != null || f.batch != first.batch) invalid = true;
            second = f;
        }

        // A mirrored UV map is fine, but both triangles must have the same axis mapping.
        int corners(Face f) {
            int mask = 0;
            for (int i = 0; i < 3; i++) {
                boolean right = f.z(i) > (first.z0 + first.z1) * .5;
                boolean top = f.y(i) > (first.y0 + first.y1) * .5;
                boolean highU = f.u(i) > (u0 + u1) * .5, highV = f.v(i) > (v0 + v1) * .5;
                int corner = (right ? 1 : 0) | (top ? 2 : 0);
                int mapping = corner ^ ((highU ? 1 : 0) | (highV ? 2 : 0));
                if (flip < 0) flip = mapping;
                if (mapping != flip || Math.abs(f.z(i) - (right ? first.z1 : first.z0)) > PLANE_EPS
                        || Math.abs(f.y(i) - (top ? first.y1 : first.y0)) > PLANE_EPS
                        || Math.abs(f.u(i) - (highU ? u1 : u0)) > 1e-5
                        || Math.abs(f.v(i) - (highV ? v1 : v0)) > 1e-5) return 0;
                mask |= 1 << corner;
            }
            return mask;
        }

        boolean rectangle() {
            if (invalid || second == null || u0 < 0 || v0 < 0 || u1 > 1 || v1 > 1 || u1 <= u0 || v1 <= v0) return false;
            int a = corners(first), b = corners(second);
            return (a | b) == 15 && ((a & b) == 9 || (a & b) == 6);
        }

        void check(TextureAlpha alpha) {
            if (invalid) return;
            switch (alpha.lettering(u0, v0, u1, v1)) {
                case EMPTY -> {} // An optional marking can be hidden by another livery.
                case INVALID -> invalid = true;
                case BINARY -> visible = true;
                case MIXED -> visible = mixed = true;
            }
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
    private int candidates, blocked, accepted, protectedCount, liveryRejected;
    private int inline, binaryLabels, mixedLabels, neighbors;

    static List<ModelPart> split(ModelSource source, List<ModelPart> parts, BitSet fixedParts,
                                 TexturePool textures, Map<ResourceLocation, Set<TexturePool.Entry>> alternatives,
                                 Set<RenderBatch> backing) throws IOException {
        long start = System.nanoTime();
        var detector = new VehicleDecalDetector();
        boolean ir = source.format() == ModelSource.Format.IR_OBJ;
        boolean complete = fixedParts.isEmpty() || detector.collect(parts, fixedParts, ir, textures, alternatives);
        if (complete && !detector.faces.isEmpty()) detector.identify();
        var result = detector.accepted + detector.inline + detector.mixedLabels == 0
                ? parts : detector.partition(parts, backing);
        LOGGER.info(
                "Vehicle decals {} complete={} sideTriangles={} candidates={} blocked={} accepted={} protected={} liveryRejected={}"
                        + " inlineStripeTriangles={} transparentDecalTriangles={} mixedDecalTriangles={} neighborTriangles={} elapsedMs={}",
                source.model().entry(), complete, detector.faces.size(), detector.candidates, detector.blocked,
                detector.accepted, detector.protectedCount, detector.liveryRejected, detector.inline,
                detector.binaryLabels, detector.mixedLabels, detector.neighbors, (System.nanoTime() - start) / 1e6);
        return result;
    }

    private static int cell(double value) { return (int)Math.floor(value * 4); }
    private static long key(int y, int z) { return ((long)y << 32) | (z & 0xffffffffL); }

    private boolean collect(List<ModelPart> parts, BitSet fixedParts, boolean ir, TexturePool textures,
                            Map<ResourceLocation, Set<TexturePool.Entry>> alternatives) throws IOException {
        var byTexture = new HashMap<ResourceLocation, List<Face>>();
        double maxX = 0;
        for (var part : parts) if (part.visible()) for (var batch : part.batches()) {
            if (batch.isLightLayer()) continue;
            var mesh = batch.mesh();
            for (int v : mesh.indices()) maxX = Math.max(maxX, Math.abs(mesh.vertices()[v*8]));
        }
        double sideLimit = maxX * .80;
        for (var part : parts) {
            if (!part.visible()) continue;
            boolean fixed = fixedParts.get(part.index());
            // Fixed IR objects share the body transform. RTM keeps its original per-part boundary.
            int rigidGroup = !fixed ? -1 : ir ? 0 : part.index();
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
                boolean eligible = fixed && batch.category() != RenderCategory.BLEND && !batch.doubleSided()
                        && !batch.texture().equals(TextureLoader.MISSING);
                List<Face> pending = null;
                for (int j = 0; j < mesh.indices().length; j += 3) {
                    if ((j & 4095) == 0 && Thread.currentThread().isInterrupted()) throw new CancellationException();
                    int a = mesh.indices()[j], b = mesh.indices()[j+1], c = mesh.indices()[j+2];
                    float xa = vertices[a*8], xb = vertices[b*8], xc = vertices[c*8];
                    double left = Math.min(xa, Math.min(xb, xc)), right = Math.max(xa, Math.max(xb, xc));
                    if (left > -sideLimit && right < sideLimit) continue;
                    // A spanning face can block either side, never use it as paint or backing.
                    for (int side = -1; side <= 1; side += 2) {
                        if (side < 0 ? left > -sideLimit : right < sideLimit) continue;
                        var f = new Face(batch, rigidGroup, j, side);
                        int y0 = cell(f.y0), y1 = cell(f.y1), z0 = cell(f.z0), z1 = cell(f.z1);
                        if (y1 == Integer.MAX_VALUE || z1 == Integer.MAX_VALUE
                                || (y1 - (double)y0 + 1) * (z1 - (double)z0 + 1) > MAX_CELLS) return false;
                        if (eligible && f.flat() && (lights == null || !(lights.get(a) || lights.get(b) || lights.get(c)))
                                && ((mesh.colors()[a] & mesh.colors()[b] & mesh.colors()[c]) >>> 24) == 255) {
                            if (pending == null) pending = byTexture.computeIfAbsent(batch.texture(), ignored -> new ArrayList<>());
                            pending.add(f);
                        }
                        faces.add(f);
                    }
                }
            }
        }
        // Validate one shared texture slot at a time, before atlas remapping.
        for (var group : byTexture.entrySet()) {
            var eligible = group.getValue();
            if (group.getKey().equals(TextureLoader.WHITE)) {
                eligible.removeIf(f -> f.batch.category() != RenderCategory.CUTOUT);
                inline += VehiclePaintBands.protect(eligible, null, Set.of(), textures);
                for (var f : eligible) f.patch = new Patch(f);
                continue;
            }
            var base = textures.entry(group.getKey());
            var variants = alternatives.getOrDefault(group.getKey(), Set.of());
            var labels = new HashMap<Quad, Label>();
            if (base.alphaMask() != TextureAlpha.OPAQUE) {
                for (var f : eligible) {
                    if (f.batch.mode() == MaterialRenderMode.OPAQUE) continue;
                    double length = f.z1 - f.z0, height = f.y1 - f.y0;
                    if (height < .02 || height > .5 || length < .08 || length > 3 || length < 2 * height
                            || Math.abs(f.cross) < .999 * length * height) continue;
                    var previous = labels.computeIfAbsent(Quad.of(f), ignored -> new Label(f));
                    if (previous.first != f) previous.pair(f);
                }
                labels.values().removeIf(label -> !label.rectangle());
            }
            eligible.removeIf(f -> f.batch.category() != RenderCategory.CUTOUT);
            checkTexture(eligible, labels, base, textures);
            int baseCount = eligible.size();
            for (var entry : variants) {
                if (eligible.isEmpty() && labels.isEmpty()) break;
                checkTexture(eligible, labels, entry, textures);
            }
            liveryRejected += baseCount - eligible.size();
            for (var label : labels.values()) if (label.visible && !label.invalid) {
                label.first.label = label.second.label = label;
            }
            if (!eligible.isEmpty()) inline += VehiclePaintBands.protect(eligible, base, variants, textures);
            for (var f : eligible) f.patch = new Patch(f);
        }
        return true;
    }

    private static void checkTexture(List<Face> opaque, Map<Quad, Label> labels, TexturePool.Entry entry,
                                     TexturePool textures) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new CancellationException();
        if (entry.alphaMask() == TextureAlpha.OPAQUE) {
            labels.clear();
            return;
        }
        if (opaque.isEmpty() && labels.isEmpty()) return;
        var alpha = textures.alpha(entry);
        opaque.removeIf(f -> !alpha.fullyOpaque(f.batch.mesh().vertices(), f.vertex(0), f.vertex(1), f.vertex(2)));
        for (var label : labels.values()) label.check(alpha);
    }

    private void identify() {
        var points = new HashMap<Point, Face>();
        for (var f : faces) if (f.patch != null) {
            for (int k = 0; k < 3; k++) {
                var adjacent = points.putIfAbsent(f.point(k), f);
                if (adjacent == null) continue;
                if (f.rigidGroup == adjacent.rigidGroup) f.patch.join(adjacent.patch);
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
        // A sign with a rim or side wall is a solid object, not a detached film.
        for (var f : faces) if (f.label != null) {
            for (int k = 0; k < 3; k++) points.put(f.point(k), f);
        }
        if (!points.isEmpty()) {
            for (var f : faces) for (int k = 0; k < 3; k++) {
                var adjacent = points.get(f.point(k));
                if (adjacent != null && adjacent.label != f.label) {
                    adjacent.label.invalid = true;
                    if (f.label != null) f.label.invalid = true;
                }
            }
            points.clear();
        }

        // Populate only occupied strip cells, pruning interior triangles before the pairwise queries.
        var strips = new ArrayList<Face>();
        for (var f : faces) {
            if (f.label != null ? f.label.invalid : f.patch == null || f.support || !f.patch.root().strip()) continue;
            strips.add(f);
            var grid = grid(f);
            double gap = f.label == null ? MAX_GAP : LABEL_GAP;
            for (int y = cell(f.y0); y <= cell(f.y1); y++) for (int z = cell(f.z0); z <= cell(f.z1); z++) {
                var cell = grid.computeIfAbsent(key(y, z), ignored -> new Cell());
                cell.minDepth = Math.min(cell.minDepth, f.near - gap);
            }
        }
        candidates = strips.size();
        if (!strips.isEmpty()) {
            for (var f : faces) {
                var grid = grid(f);
                for (int y = cell(f.y0); y <= cell(f.y1); y++) for (int z = cell(f.z0); z <= cell(f.z1); z++) {
                    var cell = grid.get(key(y, z));
                    if (cell != null && f.far >= cell.minDepth && cell.nearby.size() <= MAX_NEIGHBORS) cell.nearby.add(f);
                }
            }
        }
        for (var f : strips) {
            if (Thread.currentThread().isInterrupted()) throw new CancellationException();
            var label = f.label;
            if (label == null) {
                if (!supported(f, MAX_GAP)) continue;
                f.decal = true;
                accepted++;
            } else {
                if (label.first != f || !supported(f, LABEL_GAP)) continue;
                var first = List.copyOf(covers);
                if (!supported(label.second, LABEL_GAP)) continue;
                covers.addAll(first);
                double near = Double.POSITIVE_INFINITY, far = 0;
                for (var base : covers) {
                    near = Math.min(near, base.near);
                    far = Math.max(far, base.far);
                }
                if (far - near > MAX_SPREAD) continue;
                if (label.mixed || f.batch.category() == RenderCategory.MIXED) {
                    // Keep the original mixed passes and shadow mask. Only CUTOUT geometry can be reduced.
                    if (f.batch.category() == RenderCategory.CUTOUT) f.support = label.second.support = true;
                    mixedLabels += 2;
                } else {
                    f.decal = label.second.decal = true;
                    binaryLabels += 2;
                    accepted += 2;
                }
            }
            for (var base : covers) base.support = true;
        }

        // Include the one-ring boundary, even when only an embedded paint band needs protection.
        if (accepted + inline + mixedLabels == 0) return;
        for (var f : faces) if (f.support) {
            for (int k = 0; k < 3; k++) points.put(f.point(k), f);
        }
        for (var f : faces) if (f.rigidGroup >= 0 && !f.decal && !f.support && f.batch.category() == RenderCategory.CUTOUT) {
            for (int k = 0; k < 3; k++) {
                var adjacent = points.get(f.point(k));
                if (adjacent != null && adjacent.rigidGroup == f.rigidGroup) {
                    f.support = true;
                    neighbors++;
                    break;
                }
            }
        }
    }

    private boolean supported(Face f, double maxGap) {
        covers.clear();
        double min = maxGap, max = MIN_GAP;
        int scanned = 0;
        var patch = f.patch == null ? null : f.patch.root();
        var grid = grid(f);
        boolean extendsBeyond = false;
        for (int y = cell(f.y0); y <= cell(f.y1); y++) for (int z = cell(f.z0); z <= cell(f.z1); z++) {
            var nearby = grid.get(key(y, z)).nearby;
            if (nearby.size() > MAX_NEIGHBORS) return false;
            for (var other : nearby) {
                if (other == f || other.visitedBy == f) continue;
                if (++scanned > MAX_NEIGHBORS) return false;
                other.visitedBy = f;
                if (other.far < f.near - maxGap || other.y1 <= f.y0 || other.y0 >= f.y1
                        || other.z1 <= f.z0 || other.z0 >= f.z1 || f.separates(other) || other.separates(f)) continue;
                // Include every part and material as a potential obstruction, even glass and closed doors.
                double gap = f.near - other.far;
                if (gap < MIN_GAP) {
                    blocked++;
                    return false;
                }
                if (other.rigidGroup != f.rigidGroup || other.patch == null || f.far - other.near > maxGap) return false;
                min = Math.min(min, gap);
                max = Math.max(max, f.far - other.near);
                if (max - min > MAX_SPREAD || covers.size() == MAX_COVERS) return false;
                extendsBeyond |= other.y0 < (patch == null ? f.y0 : patch.minY) - .001
                        || other.y1 > (patch == null ? f.y1 : patch.maxY) + .001;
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
