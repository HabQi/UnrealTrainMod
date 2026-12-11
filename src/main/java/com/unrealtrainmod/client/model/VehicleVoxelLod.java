/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.model;

import com.unrealtrainmod.client.renderer.RenderBatch;
import com.unrealtrainmod.model.IndexedMesh;
import it.unimi.dsi.fastutil.doubles.DoubleArrayList;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Predicate;

/** Position-only vertex clustering, with source color and shading seams rebuilt on the retained faces. */
final class VehicleVoxelLod {
    static final String RECIPE = "voxel-grid-008-6";
    private static final double CELL_WIDTH = 0.08;
    private static final double INTERIOR_CELL_WIDTH = 0.24;
    private static final double EXTERIOR_PADDING = 0.08;
    private static final double AXIS_TOLERANCE_SQUARED = 1e-6;

    /** Counts geometric face normals independently of authored vertex normals and material names. */
    static final class Alignment {
        private int axialTriangles, triangles;

        void include(float[] vertices, int a, int b, int c) {
            a *= 8;
            b *= 8;
            c *= 8;
            double ux = (double)vertices[b] - vertices[a];
            double uy = (double)vertices[b + 1] - vertices[a + 1];
            double uz = (double)vertices[b + 2] - vertices[a + 2];
            double vx = (double)vertices[c] - vertices[a];
            double vy = (double)vertices[c + 1] - vertices[a + 1];
            double vz = (double)vertices[c + 2] - vertices[a + 2];
            double x = uy * vz - uz * vy, y = uz * vx - ux * vz, z = ux * vy - uy * vx;
            x *= x;
            y *= y;
            z *= z;
            double dominant = Math.max(x, Math.max(y, z));
            if (dominant == 0) return;
            triangles++;
            if (x + y + z - dominant <= dominant * AXIS_TOLERANCE_SQUARED) axialTriangles++;
        }

        int axialTriangles() { return axialTriangles; }
        int triangles() { return triangles; }
        boolean meetsThreshold() { return triangles > 0 && 100L * axialTriangles >= 90L * triangles; }
    }

    private record Point(double x, double y, double z) {
        static Point at(float[] vertices, int vertex) {
            int offset = vertex * 8;
            return new Point(0.0 + vertices[offset], 0.0 + vertices[offset + 1], 0.0 + vertices[offset + 2]);
        }

        Point onGrid(double width, boolean pinned) {
            return new Point(grid(x / width, pinned), grid(y / width, pinned), grid(z / width, pinned));
        }

        private static double grid(double coordinate, boolean pinned) {
            return pinned ? coordinate : Math.floor(coordinate) + 0.5;
        }
    }

    private record Cell(int x, int y, int z) {}

    private record CellBounds(Cell min, Cell max) {
        private static final double WIDTH = CELL_WIDTH * 3;

        static CellBounds around(Point a, Point b, Point c, double padding) {
            return new CellBounds(
                    new Cell(lower(a.x, b.x, c.x, padding), lower(a.y, b.y, c.y, padding), lower(a.z, b.z, c.z, padding)),
                    new Cell(upper(a.x, b.x, c.x, padding), upper(a.y, b.y, c.y, padding), upper(a.z, b.z, c.z, padding)));
        }

        private static int lower(double a, double b, double c, double padding) {
            return (int)Math.floor((Math.min(a, Math.min(b, c)) - padding) / WIDTH);
        }

        private static int upper(double a, double b, double c, double padding) {
            return (int)Math.floor((Math.max(a, Math.max(b, c)) + padding) / WIDTH);
        }

        boolean large() {
            return ((double)max.x - min.x + 1) * ((double)max.y - min.y + 1) * ((double)max.z - min.z + 1) > 4096;
        }

        boolean contains(Cell cell) {
            return min.x <= cell.x && cell.x <= max.x && min.y <= cell.y && cell.y <= max.y && min.z <= cell.z && cell.z <= max.z;
        }

        boolean overlaps(CellBounds other) {
            return min.x <= other.max.x && other.min.x <= max.x && min.y <= other.max.y && other.min.y <= max.y
                    && min.z <= other.max.z && other.min.z <= max.z;
        }

        boolean anyCell(Predicate<Cell> visit) {
            for (long x = min.x; x <= max.x; x++) {
                for (long y = min.y; y <= max.y; y++) {
                    for (long z = min.z; z <= max.z; z++) {
                        if (visit.test(new Cell((int)x, (int)y, (int)z))) return true;
                    }
                }
            }
            return false;
        }
    }

    /** Conservative spatial occupancy of the rigid's exterior, including window surfaces. */
    static final class Exterior {
        private final List<RenderBatch> shell;
        private final List<RenderBatch> interiors;
        private final HashSet<Cell> occupied = new HashSet<>();
        private final List<CellBounds> large = new ArrayList<>();
        private Set<Point> seams;
        private boolean prepared;

        Exterior(List<RenderBatch> shell, List<RenderBatch> interiors) {
            this.shell = shell;
            this.interiors = interiors;
        }

        boolean available() {
            if (!prepared) {
                for (var batch : shell) {
                    var mesh = batch.mesh();
                    var vertices = mesh.vertices();
                    var indices = mesh.indices();
                    int end = batch.firstIndex() + batch.indexCount();
                    for (int i = batch.firstIndex(); i < end; i += 3) {
                        var bounds = CellBounds.around(Point.at(vertices, indices[i]), Point.at(vertices, indices[i + 1]),
                                Point.at(vertices, indices[i + 2]), 0);
                        if (bounds.large()) large.add(bounds);
                        else bounds.anyCell(cell -> { occupied.add(cell); return false; });
                    }
                }
                prepared = true;
            }
            return !occupied.isEmpty() || !large.isEmpty();
        }

        boolean near(Point a, Point b, Point c) {
            var bounds = CellBounds.around(a, b, c, EXTERIOR_PADDING);
            for (var box : large) if (bounds.overlaps(box)) return true;
            if (!bounds.large()) return bounds.anyCell(occupied::contains);
            for (var cell : occupied) if (bounds.contains(cell)) return true;
            return false;
        }

        Set<Point> seams() {
            if (seams != null) return seams;
            if (!available()) return Set.of();
            var owners = new HashMap<Point, RenderBatch>();
            var shared = new HashSet<Point>();
            forEachPoint(interiors, (batch, point) -> {
                var owner = owners.putIfAbsent(point, batch);
                if (owner != null && owner != batch) shared.add(point);
            });
            forEachPoint(shell, (batch, point) -> {
                if (owners.containsKey(point)) shared.add(point);
            });
            seams = shared;
            return seams;
        }

        private static void forEachPoint(List<RenderBatch> batches, BiConsumer<RenderBatch, Point> visit) {
            var visited = new BitSet();
            for (var batch : batches) {
                visited.clear();
                var vertices = batch.mesh().vertices();
                var indices = batch.mesh().indices();
                int end = batch.firstIndex() + batch.indexCount();
                for (int i = batch.firstIndex(); i < end; i++) {
                    int vertex = indices[i];
                    if (visited.get(vertex)) continue;
                    visited.set(vertex);
                    visit.accept(batch, Point.at(vertices, vertex));
                }
            }
        }
    }

    private record Face(int a, int b, int c) {
        static Face oriented(int a, int b, int c) {
            if (b < a && b < c) return new Face(b, c, a);
            if (c < a) return new Face(c, a, b);
            return new Face(a, b, c);
        }
    }

    private record Vertex(int cell, int color, int projection, float nx, float ny, float nz) {}

    record Reduction(int[] originalIndices, IndexedMesh clustered) {}

    private VehicleVoxelLod() {}

    static Reduction reduce(RenderBatch batch, List<OpaqueBatchMerger.TileRange> ranges, Exterior exterior,
                            boolean interior) {
        if (ranges == null || batch.indexCount() < 6) return null;
        var mesh = batch.mesh();
        var source = mesh.vertices();
        var colors = mesh.colors();
        var indices = mesh.indices();
        int start = batch.firstIndex(), end = start + batch.indexCount();

        int covered = start, eligible = 0;
        int[] tones = new int[batch.indexCount() / 3];
        for (var range : ranges) {
            int first = Math.max(start, range.first()), last = Math.min(end, range.end());
            if (first >= last) continue;
            if (first != covered) return null;
            covered = last;
            int tone = range.tile().lodColor();
            if (tone == 0 && !interior) return null;
            if (tone == 0) continue;
            for (int i = first; i < last; i += 3) {
                if (((colors[indices[i]] & colors[indices[i + 1]] & colors[indices[i + 2]]) >>> 24) == 255) {
                    tones[(i - start) / 3] = tone;
                    eligible++;
                } else if (!interior) return null;
            }
        }
        if (covered != end || eligible < 2) return null;

        boolean coarseInterior = interior && exterior.available();
        if (!coarseInterior && eligible < tones.length) return null;
        double width = coarseInterior ? INTERIOR_CELL_WIDTH : CELL_WIDTH;
        var pinned = coarseInterior ? protectInterior(source, indices, start, tones, exterior) : Set.<Point>of();
        var seams = exterior == null ? Set.<Point>of() : exterior.seams();

        var cells = new HashMap<Point, Integer>();
        var positions = new DoubleArrayList();
        int[] cellByVertex = new int[colors.length];
        Arrays.fill(cellByVertex, -1);

        var faces = new HashSet<Face>();
        var vertices = new HashMap<Vertex, Integer>();
        var output = new FloatArrayList();
        var outputColors = new IntArrayList();
        var outputIndices = new IntArrayList();
        var originalIndices = new IntArrayList();
        for (int i = start, face = 0; i < end; i += 3, face++) {
            int tone = tones[face];
            if (tone == 0) {
                originalIndices.addElements(originalIndices.size(), indices, i, 3);
                continue;
            }
            int a = indices[i], b = indices[i + 1], c = indices[i + 2];
            int pa = cellOffset(a, source, cellByVertex, cells, positions, width, pinned, seams);
            int pb = cellOffset(b, source, cellByVertex, cells, positions, width, pinned, seams);
            int pc = cellOffset(c, source, cellByVertex, cells, positions, width, pinned, seams);
            if (pa == pb || pb == pc || pa == pc) continue;
            double[] snapped = positions.elements();
            int projection = projection(snapped, pa, pb, pc);
            if (projection < 0 || !faces.add(Face.oriented(pa, pb, pc))) continue;
            outputIndices.add(vertex(vertices, output, outputColors, source, snapped, a, pa, colors[a], tone, projection, width));
            outputIndices.add(vertex(vertices, output, outputColors, source, snapped, b, pb, colors[b], tone, projection, width));
            outputIndices.add(vertex(vertices, output, outputColors, source, snapped, c, pc, colors[c], tone, projection, width));
        }
        int bakeableCount = batch.indexCount() - originalIndices.size();
        if (outputIndices.isEmpty() || outputIndices.size() >= bakeableCount) return null;
        var clustered = new IndexedMesh(output.toFloatArray(), outputColors.toIntArray(), outputIndices.toIntArray());
        return new Reduction(originalIndices.toIntArray(), clustered);
    }

    private static Set<Point> protectInterior(float[] source, int[] indices, int start, int[] tones, Exterior exterior) {
        var pinned = new HashSet<Point>();
        for (int face = 0, i = start; face < tones.length; face++, i += 3) {
            var a = Point.at(source, indices[i]);
            var b = Point.at(source, indices[i + 1]);
            var c = Point.at(source, indices[i + 2]);
            if (tones[face] != 0 && !exterior.near(a, b, c)) continue;
            tones[face] = 0;
            pinned.add(a);
            pinned.add(b);
            pinned.add(c);
        }
        return pinned;
    }

    private static int cellOffset(int vertex, float[] source, int[] cellByVertex, Map<Point, Integer> cells,
                                  DoubleArrayList positions, double width, Set<Point> pinned, Set<Point> seams) {
        int cached = cellByVertex[vertex];
        if (cached >= 0) return cached;
        var point = Point.at(source, vertex);
        int offset = cells.computeIfAbsent(point.onGrid(width, pinned.contains(point) || seams.contains(point)), cell -> {
            int start = positions.size();
            positions.add(cell.x);
            positions.add(cell.y);
            positions.add(cell.z);
            return start;
        });
        cellByVertex[vertex] = offset;
        return offset;
    }

    private static int projection(double[] p, int a, int b, int c) {
        double ux = p[b] - p[a], uy = p[b + 1] - p[a + 1], uz = p[b + 2] - p[a + 2];
        double vx = p[c] - p[a], vy = p[c + 1] - p[a + 1], vz = p[c + 2] - p[a + 2];
        double x = Math.abs(uy * vz - uz * vy), y = Math.abs(uz * vx - ux * vz), z = Math.abs(ux * vy - uy * vx);
        if (x == 0 && y == 0 && z == 0) return -1;
        return x >= y && x >= z ? 0 : y >= z ? 1 : 2;
    }

    private static int vertex(Map<Vertex, Integer> vertices, FloatArrayList output, IntArrayList colors,
                              float[] source, double[] positions, int vertex, int position, int color, int tone,
                              int projection, double width) {
        int offset = vertex * 8;
        int red = ((color >>> 16) & 255) * ((tone >>> 16) & 255) / 255;
        int green = ((color >>> 8) & 255) * ((tone >>> 8) & 255) / 255;
        int blue = (color & 255) * (tone & 255) / 255;
        int tint = 0xff000000 | red << 16 | green << 8 | blue;
        var key = new Vertex(position, tint, projection, source[offset + 5], source[offset + 6], source[offset + 7]);
        return vertices.computeIfAbsent(key, value -> {
            int index = colors.size();
            int start = output.size();
            for (int axis = 0; axis < 3; axis++) output.add((float)(positions[position + axis] * width));
            // Project onto the face plane so Iris can derive a tangent even on the uniform white texture.
            output.add(output.getFloat(start + (projection + 1) % 3));
            output.add(output.getFloat(start + (projection + 2) % 3));
            output.add(value.nx); output.add(value.ny); output.add(value.nz);
            colors.add(tint);
            return index;
        });
    }
}
