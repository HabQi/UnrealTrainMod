/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.model;

import com.unrealtrainmod.client.renderer.RenderBatch;
import com.unrealtrainmod.model.IndexedMesh;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/** Rebuilds compatible axis-aligned surfaces, including rectangles that only share part of an edge. */
final class VehiclePlanarLod {
    private static final double GRID = 100_000;
    private static final double TEXEL_ERROR = 1.0 / 32;

    record Result(int[] remaining, IndexedMesh atlas, IndexedMesh repeating, int partialEdgeRemoved, int partialEdgeVerticesRemoved) {}
    private record PartialRemoval(int triangles, int vertices) {}
    private record Point(int x, int y, int z) {
        int axis(int axis) { return switch (axis) { case 0 -> x; case 1 -> y; default -> z; }; }
    }
    private record Plane(int axis, int coordinate, int normal, int winding, int color) {
        int x(Point point) { return point.axis((axis + 1) % 3); }
        int y(Point point) { return point.axis((axis + 2) % 3); }
    }
    private record Box(Plane plane, int left, int bottom, int right, int top) {
        int x(int corner) { return (corner & 1) == 0 ? left : right; }
        int y(int corner) { return (corner & 2) == 0 ? bottom : top; }
    }
    private record Triangle(int start, int missing, int[] corners) {}
    private record Edge(Plane plane, int at, int from, int to) {}
    private record Line(Plane plane, boolean vertical, int at) {}
    private record Span(int from, int to) {}
    private record Side(int patch, Span span) {}
    private record SweepEvent(int at, Span span, int delta) {}
    private record PatchOutput(List<Boundary> perimeter, int[] indices) {}
    private record Uv(double u, double v) {}
    private record Inset(double u, double v) {}
    private record Mapping(double u, double v, double ux, double uy, double vx, double vy) {
        Uv at(int x, int y) { return new Uv(u + ux * x + uy * y, v + vx * x + vy * y); }
        Mapping unwrap(Inset inset) {
            double su = 1 - 2 * inset.u, sv = 1 - 2 * inset.v;
            return new Mapping((u - inset.u) / su, (v - inset.v) / sv, ux / su, uy / su, vx / sv, vy / sv);
        }
    }
    private static final class Patch {
        Box box;
        Mapping mapping;
        boolean repeating;
        final IntArrayList triangles;
        Patch(Box box, Mapping mapping, Triangle first, Triangle second) {
            this.box = box;
            this.mapping = mapping;
            triangles = IntArrayList.of(first.start, second.start);
        }
    }

    private VehiclePlanarLod() {}

    /** A perimeter point can also be used by another material or by a transparent batch on the rigid. */
    static final class Uses {
        private final List<RenderBatch> batches;
        private Map<Point, Integer> counts;

        Uses(List<RenderBatch> batches) { this.batches = batches; }

        Map<Point, Integer> counts() {
            if (counts == null) {
                counts = new HashMap<>();
                for (var batch : batches) {
                    var mesh = batch.mesh();
                    int end = batch.firstIndex() + batch.indexCount();
                    for (int i = batch.firstIndex(); i < end; i++) {
                        counts.merge(point(mesh, mesh.indices()[i]), 1, Integer::sum);
                    }
                }
            }
            return counts;
        }
    }

    static final class Positions {
        private final Uses usage;
        private final Point[] corners;

        Positions(IndexedMesh mesh, Uses usage) {
            this.usage = usage;
            corners = new Point[mesh.colors().length];
        }
    }

    static Result reduce(IndexedMesh mesh, int[] indices, OpaqueBatchMerger.Tile tile, Positions positions) {
        if (indices.length < 12) return new Result(indices, null, null, 0, 0);
        var pending = new LinkedHashMap<Box, Triangle[]>();
        var corners = positions.corners;
        for (int i = 0; i < indices.length; i += 3) {
            int a = indices[i], b = indices[i + 1], c = indices[i + 2];
            var p = point(mesh, corners, a);
            var q = point(mesh, corners, b);
            var r = point(mesh, corners, c);
            int axis = faceAxis(mesh.vertices(), a, b, c);
            if (axis < 0 || p.axis(axis) != q.axis(axis) || p.axis(axis) != r.axis(axis)) continue;
            int color = mesh.colors()[a];
            if (color != mesh.colors()[b] || color != mesh.colors()[c]) continue;
            int x = (axis + 1) % 3, y = (axis + 2) % 3;
            int x0 = Math.min(p.axis(x), Math.min(q.axis(x), r.axis(x)));
            int x1 = Math.max(p.axis(x), Math.max(q.axis(x), r.axis(x)));
            int y0 = Math.min(p.axis(y), Math.min(q.axis(y), r.axis(y)));
            int y1 = Math.max(p.axis(y), Math.max(q.axis(y), r.axis(y)));
            if (x0 == x1 || y0 == y1) continue;
            int ca = corner(p, x, y, x0, y0, x1, y1), cb = corner(q, x, y, x0, y0, x1, y1);
            int cc = corner(r, x, y, x0, y0, x1, y1);
            if (ca < 0 || cb < 0 || cc < 0 || ca == cb || cb == cc || cc == ca) continue;
            long winding = (long)(q.axis(x) - p.axis(x)) * (r.axis(y) - p.axis(y))
                    - (long)(q.axis(y) - p.axis(y)) * (r.axis(x) - p.axis(x));
            var plane = new Plane(axis, p.axis(axis), mesh.vertices()[a * 8 + 5 + axis] > 0 ? 1 : -1,
                    Long.signum(winding), color);
            var box = new Box(plane, x0, y0, x1, y1);
            var slot = pending.computeIfAbsent(box, ignored -> new Triangle[5]);
            int missing = 6 - ca - cb - cc;
            // A repeated half or two overlapping triangulations must not be removed.
            if (slot[missing] != null || slot[4] != null) { slot[4] = new Triangle(-1, -1, null); continue; }
            var vertices = new int[4];
            vertices[ca] = a; vertices[cb] = b; vertices[cc] = c;
            slot[missing] = new Triangle(i, missing, vertices);
        }
        var patches = new ArrayList<Patch>();
        var inset = inset(mesh, indices, tile);
        pending.forEach((box, halves) -> {
            if (halves[4] != null) return;
            for (int i = 0; i < 2; i++) {
                var first = halves[i];
                var second = halves[3 - i];
                if (first == null || second == null || halves[1 - i] != null || halves[2 + i] != null) continue;
                var mapping = mapping(mesh, box, first, second, tile);
                if (mapping != null) patches.add(new Patch(box, mapping, first, second));
            }
        });
        if (patches.size() < 2) return new Result(indices, null, null, 0, 0);
        var replaced = new boolean[indices.length / 3];
        var atlas = new MeshBuilder();
        var repeat = new MeshBuilder();
        var partial = mergePartialEdges(patches, mesh, indices, tile, inset, positions, replaced, atlas, repeat);
        if (partial.triangles != 0) patches.removeIf(patch -> replaced[patch.triangles.getInt(0) / 3]);
        int lastCount;
        do {
            lastCount = patches.size();
            merge(patches, tile, inset, true);
            merge(patches, tile, inset, false);
        } while (patches.size() < lastCount);
        for (var patch : patches) {
            if (patch.triangles.size() <= 2 || !preservesSampling(patch.box.plane, patch.mapping, patch.repeating,
                    patch.triangles, mesh, indices, tile, corners)) continue;
            var perimeter = perimeter(patch, indices, mesh, corners, positions.usage.counts());
            var triangulated = triangulate(patch.box.plane, perimeter);
            if (triangulated == null || triangulated.length / 3 >= patch.triangles.size()) continue;
            var out = patch.repeating ? repeat : atlas;
            out.append(mesh, patch.box.plane, patch.mapping, patch.repeating, perimeter, triangulated, tile, null);
            for (int start : patch.triangles) replaced[start / 3] = true;
        }
        var atlasMesh = atlas.build();
        var repeatingMesh = repeat.build();
        if (atlasMesh == null && repeatingMesh == null) return new Result(indices, null, null, 0, 0);
        var remaining = new IntArrayList();
        for (int i = 0; i < replaced.length; i++) if (!replaced[i]) remaining.addElements(remaining.size(), indices, i * 3, 3);
        return new Result(remaining.toIntArray(), atlasMesh, repeatingMesh, partial.triangles, partial.vertices);
    }

    private static boolean preservesSampling(Plane plane, Mapping mapping, boolean repeating, IntArrayList triangles,
                                             IndexedMesh mesh, int[] indices, OpaqueBatchMerger.Tile tile, Point[] corners) {
        if (tile.uniform()) return true;
        for (int start : triangles) {
            double shiftU = 0, shiftV = 0;
            for (int i = 0; i < 3; i++) {
                int index = indices[start + i];
                var original = uv(mesh, index, tile);
                var p = point(mesh, corners, index);
                var output = mapping.at(plane.x(p), plane.y(p));
                if (repeating && i == 0) {
                    shiftU = Math.rint(output.u - original.u);
                    shiftV = Math.rint(output.v - original.v);
                }
                if (!same(output, original, tile, shiftU, shiftV)) return false;
            }
        }
        return true;
    }

    private static int faceAxis(float[] v, int a, int b, int c) {
        for (int axis = 0; axis < 3; axis++) {
            int offset = 5 + axis;
            float n = v[a * 8 + offset];
            if (Math.abs(n) != 1 || v[b * 8 + offset] != n || v[c * 8 + offset] != n) continue;
            int u = 5 + (axis + 1) % 3, w = 5 + (axis + 2) % 3;
            if (v[a * 8 + u] == 0 && v[b * 8 + u] == 0 && v[c * 8 + u] == 0
                    && v[a * 8 + w] == 0 && v[b * 8 + w] == 0 && v[c * 8 + w] == 0) return axis;
        }
        return -1;
    }

    private static Point point(IndexedMesh mesh, Point[] cache, int index) {
        var point = cache[index];
        if (point == null) {
            point = point(mesh, index);
            cache[index] = point;
        }
        return point;
    }

    private static Point point(IndexedMesh mesh, int index) {
        int v = index * 8;
        var data = mesh.vertices();
        return new Point((int)Math.round(data[v] * GRID), (int)Math.round(data[v + 1] * GRID),
                (int)Math.round(data[v + 2] * GRID));
    }

    private static int corner(Point p, int x, int y, int x0, int y0, int x1, int y1) {
        int a = p.axis(x), b = p.axis(y);
        if (a != x0 && a != x1 || b != y0 && b != y1) return -1;
        return (a == x0 ? 0 : 1) | (b == y0 ? 0 : 2);
    }

    private static Mapping mapping(IndexedMesh mesh, Box box, Triangle one, Triangle two, OpaqueBatchMerger.Tile tile) {
        if (tile.uniform()) return new Mapping(.5, .5, 0, 0, 0, 0);
        var values = new Uv[4];
        for (int i = 0; i < 4; i++) {
            values[i] = uv(mesh, i == one.missing ? two.corners[i] : one.corners[i], tile);
            if (i != one.missing && i != two.missing &&
                    !same(values[i], uv(mesh, two.corners[i], tile), tile, 0, 0)) return null;
        }
        double width = box.right - box.left, height = box.top - box.bottom;
        double ux = (values[1].u - values[0].u) / width, uy = (values[2].u - values[0].u) / height;
        double vx = (values[1].v - values[0].v) / width, vy = (values[2].v - values[0].v) / height;
        var mapping = new Mapping(values[0].u - ux * box.left - uy * box.bottom,
                values[0].v - vx * box.left - vy * box.bottom, ux, uy, vx, vy);
        return same(mapping.at(box.right, box.top), values[3], tile, 0, 0) ? mapping : null;
    }

    private static Uv uv(IndexedMesh mesh, int index, OpaqueBatchMerger.Tile tile) {
        int v = index * 8;
        return new Uv(tile.sourceU(mesh.vertices()[v + 3]), tile.sourceV(mesh.vertices()[v + 4]));
    }

    private static Inset inset(IndexedMesh mesh, int[] indices, OpaqueBatchMerger.Tile tile) {
        double loU = 1, loV = 1, hiU = 0, hiV = 0;
        for (int i : indices) {
            var uv = uv(mesh, i, tile);
            loU = Math.min(loU, uv.u); hiU = Math.max(hiU, uv.u);
            loV = Math.min(loV, uv.v); hiV = Math.max(hiV, uv.v);
        }
        return new Inset(inset(loU, hiU, tile.width()), inset(loV, hiV, tile.height()));
    }

    private static double inset(double low, double high, int size) {
        return low > 0 && low * size <= TEXEL_ERROR && Math.abs(1 - high - low) < .00001 ? low : 0;
    }

    private static boolean same(Uv a, Uv b, OpaqueBatchMerger.Tile tile, double shiftU, double shiftV) {
        return Math.abs(a.u - b.u - shiftU) * tile.width() <= TEXEL_ERROR
                && Math.abs(a.v - b.v - shiftV) * tile.height() <= TEXEL_ERROR;
    }

    private static PartialRemoval mergePartialEdges(List<Patch> patches, IndexedMesh mesh, int[] indices,
                                                    OpaqueBatchMerger.Tile tile, Inset inset, Positions positions,
                                                    boolean[] replaced, MeshBuilder atlas, MeshBuilder repeat) {
        var seams = new LinkedHashMap<Line, Seam>();
        for (int i = 0; i < patches.size(); i++) {
            var b = patches.get(i).box;
            seams.computeIfAbsent(new Line(b.plane, true, b.left), ignored -> new Seam()).leading.add(new Side(i, new Span(b.bottom, b.top)));
            seams.computeIfAbsent(new Line(b.plane, true, b.right), ignored -> new Seam()).trailing.add(new Side(i, new Span(b.bottom, b.top)));
            seams.computeIfAbsent(new Line(b.plane, false, b.bottom), ignored -> new Seam()).leading.add(new Side(i, new Span(b.left, b.right)));
            seams.computeIfAbsent(new Line(b.plane, false, b.top), ignored -> new Seam()).trailing.add(new Side(i, new Span(b.left, b.right)));
        }
        var connected = new Connections(patches.size());
        for (var seam : seams.values()) seam.connect(patches, tile, inset, connected);
        var regions = new LinkedHashMap<Integer, List<Patch>>();
        for (int i = 0; i < patches.size(); i++) {
            int root = connected.find(i);
            if (connected.partial[root]) regions.computeIfAbsent(root, ignored -> new ArrayList<>()).add(patches.get(i));
        }
        int trianglesRemoved = 0, verticesRemoved = 0;
        for (var entry : regions.entrySet()) {
            boolean repeating = connected.repeating[entry.getKey()];
            var region = entry.getValue();
            var first = region.getFirst();
            var plane = first.box.plane;
            var mapping = repeating ? first.mapping.unwrap(inset) : first.mapping;
            var triangles = new IntArrayList(region.size() * 2);
            for (var patch : region) triangles.addAll(patch.triangles);
            if (!preservesSampling(plane, mapping, repeating, triangles, mesh, indices, tile, positions.corners)) continue;

            var horizontal = sweep(region, true);
            var vertical = sweep(region, false);
            if (horizontal.isEmpty() && vertical.isEmpty()) continue;
            var outline = new RegionOutline(plane, triangles, mesh, indices, positions);
            var one = triangulate(horizontal, outline);
            var two = triangulate(vertical, outline);
            var output = triangleCount(one) <= triangleCount(two) ? one : two;
            int count = triangleCount(output);
            if (count >= triangles.size()) continue;
            var vertices = new HashSet<Point>();
            for (var piece : output) for (var boundary : piece.perimeter) vertices.add(boundary.point);
            if (vertices.size() >= outline.original.size()) continue;
            var builder = repeating ? repeat : atlas;
            var shared = new HashMap<Point, Integer>();
            for (var piece : output) {
                builder.append(mesh, plane, mapping, repeating, piece.perimeter, piece.indices, tile, shared);
            }
            for (int start : triangles) replaced[start / 3] = true;
            trianglesRemoved += triangles.size() - count;
            verticesRemoved += outline.original.size() - vertices.size();
        }
        return new PartialRemoval(trianglesRemoved, verticesRemoved);
    }

    /** Pair opposite sides by overlap, so a long edge can connect to several short edges. */
    private static final class Seam {
        private final List<Side> leading = new ArrayList<>(), trailing = new ArrayList<>();

        void connect(List<Patch> patches, OpaqueBatchMerger.Tile tile, Inset inset, Connections connected) {
            if (leading.isEmpty() || trailing.isEmpty() || overlaps(leading) || overlaps(trailing)) return;
            int a = 0, b = 0;
            while (a < leading.size() && b < trailing.size()) {
                var first = leading.get(a);
                var second = trailing.get(b);
                if (Math.max(first.span.from, second.span.from) < Math.min(first.span.to, second.span.to)) {
                    var left = patches.get(first.patch);
                    var right = patches.get(second.patch);
                    boolean partial = !first.span.equals(second.span);
                    if (matches(left.mapping, right.mapping, right.box, tile, false)) {
                        connected.join(first.patch, second.patch, partial, false);
                    } else if (matches(left.mapping.unwrap(inset), right.mapping.unwrap(inset), right.box, tile, true)) {
                        connected.join(first.patch, second.patch, partial, true);
                    }
                }
                if (first.span.to <= second.span.to) a++;
                if (second.span.to <= first.span.to) b++;
            }
        }

        private static boolean overlaps(List<Side> sides) {
            sides.sort(Comparator.comparingInt(side -> side.span.from));
            for (int i = 1; i < sides.size(); i++) {
                if (sides.get(i).span.from < sides.get(i - 1).span.to) return true;
            }
            return false;
        }
    }

    private static final class Connections {
        private final int[] parent, size;
        private final boolean[] partial, repeating;

        Connections(int count) {
            parent = new int[count];
            size = new int[count];
            partial = new boolean[count];
            repeating = new boolean[count];
            for (int i = 0; i < count; i++) { parent[i] = i; size[i] = 1; }
        }

        int find(int node) {
            while (node != parent[node]) {
                parent[node] = parent[parent[node]];
                node = parent[node];
            }
            return node;
        }

        void join(int first, int second, boolean partEdge, boolean repeat) {
            int a = find(first), b = find(second);
            if (size[a] < size[b]) { int swap = a; a = b; b = swap; }
            if (a != b) {
                parent[b] = a;
                size[a] += size[b];
            }
            partial[a] |= partial[b] || partEdge;
            repeating[a] |= repeating[b] || repeat;
        }
    }

    /** Retile the covered intervals only. An empty interval, including a window opening, stays empty. */
    private static List<Box> sweep(List<Patch> patches, boolean horizontal) {
        var events = new ArrayList<SweepEvent>(patches.size() * 2);
        var plane = patches.getFirst().box.plane;
        for (var patch : patches) {
            var b = patch.box;
            var span = horizontal ? new Span(b.bottom, b.top) : new Span(b.left, b.right);
            events.add(new SweepEvent(horizontal ? b.left : b.bottom, span, 1));
            events.add(new SweepEvent(horizontal ? b.right : b.top, span, -1));
        }
        events.sort(Comparator.comparingInt(SweepEvent::at));
        var sides = new TreeMap<Integer, Integer>();
        var boxes = new ArrayList<Box>();
        var open = new LinkedHashMap<Span, Integer>();
        int previous = events.getFirst().at;
        for (int i = 0; i < events.size();) {
            int at = events.get(i).at;
            if (at != previous) {
                var continued = new LinkedHashMap<Span, Integer>();
                int coverage = 0, from = 0;
                for (var side : sides.entrySet()) {
                    if (coverage == 0) from = side.getKey();
                    coverage += side.getValue();
                    if (coverage < 0 || coverage > 1) return List.of();
                    if (coverage == 0) {
                        var span = new Span(from, side.getKey());
                        var start = open.remove(span);
                        continued.put(span, start == null ? previous : start);
                    }
                }
                for (var entry : open.entrySet()) boxes.add(box(plane, entry.getKey(), entry.getValue(), previous, horizontal));
                open = continued;
                if (boxes.size() + open.size() >= patches.size()) return List.of();
            }
            do {
                var event = events.get(i++);
                change(sides, event.span.from, event.delta);
                change(sides, event.span.to, -event.delta);
            } while (i < events.size() && events.get(i).at == at);
            previous = at;
        }
        for (var entry : open.entrySet()) boxes.add(box(plane, entry.getKey(), entry.getValue(), previous, horizontal));
        return boxes;
    }

    private static void change(Map<Integer, Integer> sides, int at, int delta) {
        sides.compute(at, (key, old) -> {
            int count = (old == null ? 0 : old) + delta;
            return count == 0 ? null : count;
        });
    }

    private static Box box(Plane plane, Span span, int start, int end, boolean horizontal) {
        return horizontal ? new Box(plane, start, span.from, end, span.to)
                : new Box(plane, span.from, start, span.to, end);
    }

    private static int triangleCount(List<PatchOutput> output) {
        if (output.isEmpty()) return Integer.MAX_VALUE;
        int count = 0;
        for (var piece : output) count += piece.indices.length / 3;
        return count;
    }

    private static List<PatchOutput> triangulate(List<Box> boxes, RegionOutline outline) {
        var output = new ArrayList<PatchOutput>();
        if (boxes.isEmpty()) return output;
        var xEdges = new HashMap<Integer, TreeSet<Integer>>();
        var yEdges = new HashMap<Integer, TreeSet<Integer>>();
        var plane = outline.plane;
        for (var point : outline.protectedPoints) mark(xEdges, yEdges, plane.x(point), plane.y(point));
        // Match the vertices on generated rectangle seams as well as on the authored boundary.
        for (var box : boxes) for (int i = 0; i < 4; i++) mark(xEdges, yEdges, box.x(i), box.y(i));
        for (var box : boxes) {
            var vertices = new ArrayList<Boundary>();
            for (int x : yEdges.get(box.bottom).subSet(box.left, true, box.right, false))
                vertices.add(outline.vertex(x, box.bottom));
            for (int y : xEdges.get(box.right).subSet(box.bottom, true, box.top, false))
                vertices.add(outline.vertex(box.right, y));
            for (int x : yEdges.get(box.top).subSet(box.left, false, box.right, true).descendingSet())
                vertices.add(outline.vertex(x, box.top));
            for (int y : xEdges.get(box.left).subSet(box.bottom, false, box.top, true).descendingSet())
                vertices.add(outline.vertex(box.left, y));
            var indices = triangulate(plane, vertices);
            if (indices == null) return List.of();
            output.add(new PatchOutput(vertices, indices));
        }
        return output;
    }

    private static void mark(Map<Integer, TreeSet<Integer>> xEdges, Map<Integer, TreeSet<Integer>> yEdges, int x, int y) {
        xEdges.computeIfAbsent(x, ignored -> new TreeSet<>()).add(y);
        yEdges.computeIfAbsent(y, ignored -> new TreeSet<>()).add(x);
    }

    private static final class RegionOutline {
        private final Plane plane;
        private final Map<Point, Boundary> original = new HashMap<>();
        private final List<Point> protectedPoints = new ArrayList<>();

        RegionOutline(Plane plane, IntArrayList triangles, IndexedMesh mesh, int[] indices, Positions positions) {
            this.plane = plane;
            for (int start : triangles) for (int i = start; i < start + 3; i++) {
                int vertex = indices[i];
                var point = point(mesh, positions.corners, vertex);
                original.compute(point, (key, old) -> new Boundary(point, vertex, old == null ? 1 : old.count + 1));
            }
            var uses = positions.usage.counts();
            for (var item : original.values()) {
                if (uses.get(item.point) > item.count) protectedPoints.add(item.point);
            }
        }

        Boundary vertex(int x, int y) {
            var point = switch (plane.axis) {
                case 0 -> new Point(plane.coordinate, x, y);
                case 1 -> new Point(y, plane.coordinate, x);
                default -> new Point(x, y, plane.coordinate);
            };
            var vertex = original.get(point);
            return vertex == null ? new Boundary(point, -1, 0) : vertex;
        }
    }

    private static void merge(List<Patch> patches, OpaqueBatchMerger.Tile tile, Inset inset, boolean horizontal) {
        patches.sort(Comparator.comparingInt(patch -> horizontal ? patch.box.left : patch.box.bottom));
        var trailing = new HashMap<Edge, Patch>();
        int size = 0;
        for (int i = 0; i < patches.size(); i++) {
            var next = patches.get(i);
            var box = next.box;
            int at = horizontal ? box.left : box.bottom;
            int from = horizontal ? box.bottom : box.left, to = horizontal ? box.top : box.right;
            var entry = new Edge(box.plane, at, from, to);
            var previous = trailing.get(entry);
            if (previous != null && join(previous, next, tile, inset, horizontal)) {
                trailing.remove(entry);
                next = previous;
            } else {
                patches.set(size++, next);
            }
            trailing.put(new Edge(box.plane, horizontal ? next.box.right : next.box.top, from, to), next);
        }
        patches.subList(size, patches.size()).clear();
    }

    private static boolean join(Patch a, Patch b, OpaqueBatchMerger.Tile tile, Inset inset, boolean horizontal) {
        boolean periodic = a.repeating || b.repeating || !matches(a.mapping, b.mapping, b.box, tile, false);
        if (periodic) {
            var first = a.repeating ? a.mapping : a.mapping.unwrap(inset);
            var second = b.repeating ? b.mapping : b.mapping.unwrap(inset);
            if (!matches(first, second, b.box, tile, true)) return false;
            a.mapping = first;
            a.repeating = true;
        }
        a.box = new Box(a.box.plane, a.box.left, a.box.bottom, horizontal ? b.box.right : a.box.right,
                horizontal ? a.box.top : b.box.top);
        a.triangles.addAll(b.triangles);
        return true;
    }

    private static boolean matches(Mapping a, Mapping b, Box box, OpaqueBatchMerger.Tile tile, boolean periodic) {
        var first = a.at(box.left, box.bottom);
        var second = b.at(box.left, box.bottom);
        double u = periodic ? Math.rint(first.u - second.u) : 0, v = periodic ? Math.rint(first.v - second.v) : 0;
        for (int i = 0; i < 4; i++) {
            if (!same(a.at(box.x(i), box.y(i)), b.at(box.x(i), box.y(i)), tile, u, v)) return false;
        }
        return true;
    }

    private record Boundary(Point point, int vertex, int count) {}

    private static List<Boundary> perimeter(Patch patch, int[] indices, IndexedMesh mesh, Point[] corners, Map<Point, Integer> uses) {
        var candidates = new HashMap<Point, Boundary>();
        var box = patch.box;
        var plane = box.plane;
        for (int start : patch.triangles) for (int i = start; i < start + 3; i++) {
            int index = indices[i];
            var point = point(mesh, corners, index);
            int x = plane.x(point), y = plane.y(point);
            if (edge(box, x, y) < 0) continue;
            candidates.compute(point, (key, old) -> new Boundary(point, index, old == null ? 1 : old.count + 1));
        }
        var result = new ArrayList<Boundary>();
        for (var candidate : candidates.values()) {
            var point = candidate.point;
            int x = plane.x(point), y = plane.y(point);
            if ((x == box.left || x == box.right) && (y == box.bottom || y == box.top)
                    || uses.get(point) > candidate.count) result.add(candidate);
        }
        result.sort(Comparator.<Boundary>comparingInt(v -> edge(box, plane.x(v.point), plane.y(v.point)))
                .thenComparingInt(v -> switch (edge(box, plane.x(v.point), plane.y(v.point))) {
                    case 0 -> plane.x(v.point);
                    case 1 -> plane.y(v.point);
                    case 2 -> -plane.x(v.point);
                    default -> -plane.y(v.point);
                }));
        return result;
    }

    private static int edge(Box b, int x, int y) {
        if (y == b.bottom && x < b.right) return 0;
        if (x == b.right && y < b.top) return 1;
        if (y == b.top && x > b.left) return 2;
        return x == b.left ? 3 : -1;
    }

    private static int[] triangulate(Plane plane, List<Boundary> vertices) {
        int[] next = new int[vertices.size()];
        int[] previous = new int[vertices.size()];
        for (int i = 0; i < next.length; i++) {
            next[i] = (i + 1) % next.length;
            previous[i] = (i + next.length - 1) % next.length;
        }
        var indices = new IntArrayList();
        int at = 0, size = next.length, skipped = 0;
        while (size > 2) {
            int p = previous[at], n = next[at];
            if (ear(plane, vertices, next, p, at, n)) {
                indices.add(p); indices.add(plane.winding > 0 ? at : n); indices.add(plane.winding > 0 ? n : at);
                next[p] = n; previous[n] = p;
                size--;
                skipped = 0;
            } else if (++skipped >= size) return null;
            at = n;
        }
        return indices.toIntArray();
    }

    private static boolean ear(Plane plane, List<Boundary> vertices, int[] next, int a, int b, int c) {
        var p = vertices.get(a).point;
        var q = vertices.get(b).point;
        var r = vertices.get(c).point;
        if (cross(plane, p, q, r) <= 0) return false;
        for (int i = next[c]; i != a; i = next[i]) {
            var test = vertices.get(i).point;
            if (cross(plane, p, q, test) >= 0 && cross(plane, q, r, test) >= 0 && cross(plane, r, p, test) >= 0) return false;
        }
        return true;
    }

    private static long cross(Plane p, Point a, Point b, Point c) {
        return (long)(p.x(b) - p.x(a)) * (p.y(c) - p.y(a)) - (long)(p.y(b) - p.y(a)) * (p.x(c) - p.x(a));
    }

    private static final class MeshBuilder {
        private final FloatArrayList vertices = new FloatArrayList();
        private final IntArrayList colors = new IntArrayList(), indices = new IntArrayList();

        void append(IndexedMesh source, Plane plane, Mapping mapping, boolean repeating, List<Boundary> perimeter,
                    int[] replacement, OpaqueBatchMerger.Tile tile, Map<Point, Integer> shared) {
            int[] remap = new int[perimeter.size()];
            for (int i = 0; i < remap.length; i++) {
                var boundary = perimeter.get(i);
                remap[i] = shared == null ? vertex(source, plane, mapping, repeating, boundary, tile)
                        : shared.computeIfAbsent(boundary.point, ignored -> vertex(source, plane, mapping, repeating, boundary, tile));
            }
            for (int index : replacement) indices.add(remap[index]);
        }

        private int vertex(IndexedMesh source, Plane plane, Mapping mapping, boolean repeating, Boundary boundary,
                           OpaqueBatchMerger.Tile tile) {
            int index = colors.size();
            var point = boundary.point;
            var uv = mapping.at(plane.x(point), plane.y(point));
            if (boundary.vertex < 0) {
                vertices.add((float)(point.x / GRID)); vertices.add((float)(point.y / GRID)); vertices.add((float)(point.z / GRID));
            } else {
                int v = boundary.vertex * 8;
                var data = source.vertices();
                vertices.add(data[v]); vertices.add(data[v + 1]); vertices.add(data[v + 2]);
            }
            vertices.add(repeating ? (float)uv.u : tile.atlasU((float)uv.u));
            vertices.add(repeating ? (float)uv.v : tile.atlasV((float)uv.v));
            vertices.add(plane.axis == 0 ? plane.normal : 0);
            vertices.add(plane.axis == 1 ? plane.normal : 0);
            vertices.add(plane.axis == 2 ? plane.normal : 0);
            colors.add(plane.color);
            return index;
        }

        IndexedMesh build() {
            return indices.isEmpty() ? null : new IndexedMesh(vertices.toFloatArray(), colors.toIntArray(), indices.toIntArray());
        }
    }
}
