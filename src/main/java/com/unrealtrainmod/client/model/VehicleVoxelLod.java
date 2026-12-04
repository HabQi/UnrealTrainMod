/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.model;

import com.unrealtrainmod.client.renderer.RenderBatch;
import com.unrealtrainmod.model.IndexedMesh;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/** Position-only vertex clustering, with source color and shading seams rebuilt on the retained faces. */
final class VehicleVoxelLod {
    static final String RECIPE = "voxel-grid-008-1";
    private static final double CELL_WIDTH = 0.08;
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

    private record Cell(int x, int y, int z) {
        static Cell at(float[] vertices, int offset) {
            return new Cell((int)Math.floor(vertices[offset] / CELL_WIDTH),
                    (int)Math.floor(vertices[offset + 1] / CELL_WIDTH), (int)Math.floor(vertices[offset + 2] / CELL_WIDTH));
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

    private VehicleVoxelLod() {}

    static IndexedMesh reduce(RenderBatch batch, List<OpaqueBatchMerger.TileRange> ranges) {
        if (ranges == null || batch.indexCount() < 6) return null;
        var mesh = batch.mesh();
        var source = mesh.vertices();
        var colors = mesh.colors();
        var indices = mesh.indices();
        int start = batch.firstIndex(), end = start + batch.indexCount();

        // A batch with any non-bakeable tile must keep its original texture and draw state as one range.
        int covered = start;
        for (var range : ranges) {
            int first = Math.max(start, range.first()), last = Math.min(end, range.end());
            if (first >= last) continue;
            if (first != covered || range.tile().lodColor() == 0) return null;
            covered = last;
        }
        if (covered != end) return null;

        var cells = new HashMap<Cell, Integer>();
        var positions = new IntArrayList();
        int[] cellByVertex = new int[colors.length];
        Arrays.fill(cellByVertex, -1);
        for (int i = start; i < end; i++) {
            int vertex = indices[i];
            if (cellByVertex[vertex] >= 0) continue;
            if ((colors[vertex] >>> 24) != 255) return null;
            cellByVertex[vertex] = cells.computeIfAbsent(Cell.at(source, vertex * 8), cell -> {
                int offset = positions.size();
                // A fixed grid puts shared positions in the same place even across batch boundaries.
                positions.add(cell.x);
                positions.add(cell.y);
                positions.add(cell.z);
                return offset;
            });
        }

        var faces = new HashSet<Face>();
        var vertices = new HashMap<Vertex, Integer>();
        var output = new FloatArrayList();
        var outputColors = new IntArrayList();
        var outputIndices = new IntArrayList();
        int[] snapped = positions.elements();
        for (var range : ranges) {
            int last = Math.min(end, range.end());
            int tone = range.tile().lodColor();
            for (int i = Math.max(start, range.first()); i < last; i += 3) {
                int a = indices[i], b = indices[i + 1], c = indices[i + 2];
                int pa = cellByVertex[a], pb = cellByVertex[b], pc = cellByVertex[c];
                if (pa == pb || pb == pc || pa == pc) continue;
                int projection = projection(snapped, pa, pb, pc);
                if (projection < 0 || !faces.add(Face.oriented(pa, pb, pc))) continue;
                outputIndices.add(vertex(vertices, output, outputColors, source, snapped, a, pa, colors[a], tone, projection));
                outputIndices.add(vertex(vertices, output, outputColors, source, snapped, b, pb, colors[b], tone, projection));
                outputIndices.add(vertex(vertices, output, outputColors, source, snapped, c, pc, colors[c], tone, projection));
            }
        }
        if (outputIndices.isEmpty() || outputIndices.size() >= batch.indexCount()) return null;
        return new IndexedMesh(output.toFloatArray(), outputColors.toIntArray(), outputIndices.toIntArray());
    }

    private static int projection(int[] p, int a, int b, int c) {
        double ux = (double)p[b] - p[a], uy = (double)p[b + 1] - p[a + 1], uz = (double)p[b + 2] - p[a + 2];
        double vx = (double)p[c] - p[a], vy = (double)p[c + 1] - p[a + 1], vz = (double)p[c + 2] - p[a + 2];
        double x = Math.abs(uy * vz - uz * vy), y = Math.abs(uz * vx - ux * vz), z = Math.abs(ux * vy - uy * vx);
        if (x == 0 && y == 0 && z == 0) return -1;
        return x >= y && x >= z ? 0 : y >= z ? 1 : 2;
    }

    private static int vertex(Map<Vertex, Integer> vertices, FloatArrayList output, IntArrayList colors,
                              float[] source, int[] positions, int vertex, int position, int color, int tone, int projection) {
        int offset = vertex * 8;
        int red = ((color >>> 16) & 255) * ((tone >>> 16) & 255) / 255;
        int green = ((color >>> 8) & 255) * ((tone >>> 8) & 255) / 255;
        int blue = (color & 255) * (tone & 255) / 255;
        int tint = 0xff000000 | red << 16 | green << 8 | blue;
        var key = new Vertex(position, tint, projection, source[offset + 5], source[offset + 6], source[offset + 7]);
        return vertices.computeIfAbsent(key, value -> {
            int index = colors.size();
            int start = output.size();
            for (int axis = 0; axis < 3; axis++) output.add((float)((positions[position + axis] + 0.5) * CELL_WIDTH));
            // Project onto the face plane so Iris can derive a tangent even on the uniform white texture.
            output.add(output.getFloat(start + (projection + 1) % 3));
            output.add(output.getFloat(start + (projection + 2) % 3));
            output.add(value.nx); output.add(value.ny); output.add(value.nz);
            colors.add(tint);
            return index;
        });
    }
}
