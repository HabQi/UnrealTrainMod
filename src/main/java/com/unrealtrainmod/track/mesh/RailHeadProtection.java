/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.track.mesh;

import com.unrealtrainmod.model.IndexedMesh;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.HashMap;

/** Retains authored running surfaces in reference-gauge meshes aligned to the rail top at Y=0. */
final class RailHeadProtection {
    private static final double HEIGHT_TOLERANCE = 0.02;
    private static final double MIN_UPWARD_NORMAL = 0.98;
    private static final double MAX_HEAD_WIDTH = 0.18;

    private RailHeadProtection() {}

    static byte[] vertexLocks(IndexedMesh mesh, double period) {
        float[] vertices = mesh.vertices();
        int[] indices = mesh.indices();
        var faces = new IntArrayList();
        for (int face = 0; face < indices.length; face += 3) {
            if (nearRailTop(vertices, indices[face] * 8, indices[face + 1] * 8, indices[face + 2] * 8)) faces.add(face);
        }
        if (faces.isEmpty()) return null;

        // Positions identify shared edges even where the authored UVs or normals split the vertices.
        int[] positions = positionIndices(vertices);
        int[] parents = new int[faces.size()];
        var edges = new Long2IntOpenHashMap();
        edges.defaultReturnValue(-1);
        for (int i = 0; i < parents.length; i++) {
            parents[i] = i;
            int face = faces.getInt(i);
            for (int corner = 0; corner < 3; corner++) {
                int a = positions[indices[face + corner]], b = positions[indices[face + (corner + 1) % 3]];
                long edge = ((long)Math.min(a, b) << 32) | Math.max(a, b);
                int neighbor = edges.putIfAbsent(edge, i);
                if (neighbor >= 0) parents[root(parents, i)] = root(parents, neighbor);
            }
        }

        var bounds = new StripBounds[faces.size()];
        for (int i = 0; i < parents.length; i++) {
            int root = root(parents, i);
            var strip = bounds[root];
            if (strip == null) bounds[root] = strip = new StripBounds();
            int face = faces.getInt(i);
            for (int corner = 0; corner < 3; corner++) {
                int offset = indices[face + corner] * 8;
                strip.include(vertices[offset], vertices[offset + 2]);
            }
        }

        double minRun = Math.min(period / 2, 0.25);
        byte[] locks = null;
        for (int i = 0; i < parents.length; i++) {
            var strip = bounds[root(parents, i)];
            double width = strip.maxX - strip.minX, run = strip.maxZ - strip.minZ;
            if (width > MAX_HEAD_WIDTH || run < Math.max(width, minRun)) continue;
            if (locks == null) locks = new byte[positions.length];
            int face = faces.getInt(i);
            for (int corner = 0; corner < 3; corner++) locks[positions[indices[face + corner]]] = 1;
        }
        if (locks != null) {
            for (int i = 0; i < positions.length; i++) locks[i] = locks[positions[i]];
        }
        return locks;
    }

    private static boolean nearRailTop(float[] v, int a, int b, int c) {
        if (Math.abs(v[a + 1]) > HEIGHT_TOLERANCE || Math.abs(v[b + 1]) > HEIGHT_TOLERANCE
                || Math.abs(v[c + 1]) > HEIGHT_TOLERANCE) return false;
        double abX = (double)v[b] - v[a], abY = (double)v[b + 1] - v[a + 1], abZ = (double)v[b + 2] - v[a + 2];
        double acX = (double)v[c] - v[a], acY = (double)v[c + 1] - v[a + 1], acZ = (double)v[c + 2] - v[a + 2];
        double x = abY * acZ - abZ * acY, y = abZ * acX - abX * acZ, z = abX * acY - abY * acX;
        return y > 0 && y * y >= MIN_UPWARD_NORMAL * MIN_UPWARD_NORMAL * (x * x + y * y + z * z);
    }

    private static int[] positionIndices(float[] vertices) {
        var positions = new HashMap<Position, Integer>();
        int[] result = new int[vertices.length / 8];
        for (int i = 0; i < result.length; i++) {
            int offset = i * 8;
            var key = new Position(vertices[offset], vertices[offset + 1], vertices[offset + 2]);
            var previous = positions.putIfAbsent(key, i);
            result[i] = previous == null ? i : previous;
        }
        return result;
    }

    private static int root(int[] parents, int i) {
        while (parents[i] != i) {
            parents[i] = parents[parents[i]];
            i = parents[i];
        }
        return i;
    }

    private record Position(float x, float y, float z) {
        Position {
            x += 0.0f;
            y += 0.0f;
            z += 0.0f;
        }
    }

    private static final class StripBounds {
        double minX = Double.POSITIVE_INFINITY, maxX = Double.NEGATIVE_INFINITY;
        double minZ = Double.POSITIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;

        void include(double x, double z) {
            minX = Math.min(minX, x);
            maxX = Math.max(maxX, x);
            minZ = Math.min(minZ, z);
            maxZ = Math.max(maxZ, z);
        }
    }
}
