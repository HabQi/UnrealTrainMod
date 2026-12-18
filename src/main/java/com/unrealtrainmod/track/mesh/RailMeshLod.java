/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.track.mesh;

import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.model.MeshOptimizer;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.joml.Vector3d;
import org.joml.Vector3f;

/** Immutable low-detail index variants, shared by all placements of one prepared rail model. */
public final class RailMeshLod {
    private static final double EPSILON = 1e-6;
    private static final double MIN_AREA = 1e-12;
    private static final int MIN_NATIVE_TRIANGLES = 12;
    private final double period;
    private final Map<IndexedMesh, IndexedMesh> rigid = new ConcurrentHashMap<>();
    private final Map<IndexedMesh, IndexedMesh> curved = new ConcurrentHashMap<>();

    public RailMeshLod(double period) { this.period = period; }

    public IndexedMesh rigid(IndexedMesh mesh) { return rigid.computeIfAbsent(mesh, source -> simplify(source, false)); }

    /** Statistics must never start mesh simplification on the render thread. */
    public IndexedMesh cachedRigid(IndexedMesh mesh) { return rigid.get(mesh); }

    IndexedMesh repeated(IndexedMesh mesh, boolean rigidPlacement) {
        return rigidPlacement ? rigid(mesh) : curved.computeIfAbsent(mesh, source -> simplify(source, true));
    }

    /** Returns reduced indices into the already posed quads, preserving their original shading data. */
    public static int[] reducePlacedTrack(TrackMeshData data) {
        int count = data.vertexCount();
        if (count / 2 <= MIN_NATIVE_TRIANGLES) return null;
        float[] vertices = new float[count * 8];
        int[] colors = new int[count], indices = new int[count / 4 * 6];
        var normal = new Vector3f();
        for (int first = 0, index = 0; first < count; first += 4) {
            data.quadNormal(first, normal);
            for (int vertex = first; vertex < first + 4; vertex++) {
                int offset = vertex * 8;
                vertices[offset] = data.x(vertex);
                vertices[offset + 1] = data.y(vertex);
                vertices[offset + 2] = data.z(vertex);
                vertices[offset + 5] = normal.x;
                vertices[offset + 6] = normal.y;
                vertices[offset + 7] = normal.z;
                colors[vertex] = data.baseColor(vertex);
            }
            indices[index++] = first;
            indices[index++] = first + 1;
            indices[index++] = first + 2;
            indices[index++] = first;
            indices[index++] = first + 2;
            indices[index++] = first + 3;
        }
        int[] reduced = MeshOptimizer.simplifyRail(vertices, colors, indices, 0, true, null);
        return reduced.length > 0 && reduced.length < indices.length ? reduced : null;
    }

    /** Generated fallback boxes have no authored module. Keep only the fixed top faces, sharing vertices. */
    public static int[] turnoutTops(TrackMeshData data, int[] reduced) {
        int count = data.vertexCount();
        int limit = reduced == null ? count / 4 * 6 : reduced.length;
        var normal = new Vector3f();
        int[] indices = new int[limit * 7 / 10];
        int size = 0;
        for (int i = 0; i < count; i += 4) {
            data.quadNormal(i, normal);
            if (normal.y < .5f) continue;
            if (size + 6 > indices.length) return null;
            indices[size++] = i;
            indices[size++] = i + 1;
            indices[size++] = i + 2;
            indices[size++] = i;
            indices[size++] = i + 2;
            indices[size++] = i + 3;
        }
        return size == 0 ? null : Arrays.copyOf(indices, size);
    }

    private IndexedMesh simplify(IndexedMesh mesh, boolean bent) {
        byte[] vertexLocks = RailHeadProtection.vertexLocks(mesh, period);
        if (mesh.indices().length / 3 > MIN_NATIVE_TRIANGLES && MeshOptimizer.available()) {
            int[] indices = MeshOptimizer.simplifyRail(mesh.vertices(), mesh.colors(), mesh.indices(), period, bent, vertexLocks);
            if (indices.length > 0 && indices.length < mesh.indices().length) {
                return new IndexedMesh(mesh.vertices(), mesh.colors(), indices);
            }
        }
        return reduce(mesh, bent, vertexLocks);
    }

    // Exact fallback for platforms without meshoptimizer and batches that it cannot simplify.
    private static IndexedMesh reduce(IndexedMesh mesh, boolean crossSectionOnly, byte[] vertexLocks) {
        int[] indices = mesh.indices();
        if (indices.length < 9) return mesh;
        var incident = new int[mesh.colors().length];
        var next = new int[indices.length];
        Arrays.fill(incident, -1);
        for (int i = 0; i < indices.length; i++) {
            int vertex = indices[i];
            next[i] = incident[vertex];
            incident[vertex] = i;
        }

        var removed = new boolean[indices.length / 3];
        var added = new IntArrayList();
        var ring = new IntArrayList();
        var sides = new Int2IntOpenHashMap();
        sides.defaultReturnValue(-1);
        for (int center = 0; center < incident.length; center++) {
            if (vertexLocks != null && vertexLocks[center] != 0) continue;
            int first = incident[center];
            if (first < 0 || next[first] < 0 || next[next[first]] < 0) continue;
            if (!collectRing(center, first, indices, next, removed, sides, ring)
                    || !canReplace(mesh, center, ring, crossSectionOnly)) continue;
            for (int i = first; i >= 0; i = next[i]) removed[i / 3] = true;
            int root = ring.getInt(0);
            for (int j = 1; j < ring.size() - 1; j++) {
                added.add(root); added.add(ring.getInt(j)); added.add(ring.getInt(j + 1));
            }
        }
        if (added.isEmpty()) return mesh;
        var output = new IntArrayList(indices.length);
        for (int i = 0; i < indices.length; i += 3) {
            if (!removed[i / 3]) output.addElements(output.size(), indices, i, 3);
        }
        output.addAll(added);
        return new IndexedMesh(mesh.vertices(), mesh.colors(), output.toIntArray());
    }

    private static boolean collectRing(int center, int first, int[] indices, int[] next, boolean[] removed,
                                       Int2IntOpenHashMap sides, IntArrayList ring) {
        sides.clear();
        ring.clear();
        int start = -1;
        for (int i = first; i >= 0; i = next[i]) {
            int face = i / 3;
            if (removed[face]) return false;
            int a = indices[face * 3 + (i + 1) % 3];
            int b = indices[face * 3 + (i + 2) % 3];
            if (a == center || b == center || a == b || sides.putIfAbsent(a, b) != -1) return false;
            start = a;
        }
        // Exactly one oriented cycle is required. A split ring keeps its existing boundary vertices.
        int vertex = start;
        do {
            ring.add(vertex);
            vertex = sides.get(vertex);
        } while (vertex != start && vertex >= 0 && ring.size() < sides.size());
        return vertex == start && ring.size() == sides.size();
    }

    private static boolean canReplace(IndexedMesh mesh, int center, IntArrayList ring, boolean crossSectionOnly) {
        float[] p = mesh.vertices();
        int c = center * 8, a = ring.getInt(0) * 8, b = ring.getInt(1) * 8;
        var normal = offset(p, a, c).cross(offset(p, b, c));
        if (normal.lengthSquared() <= MIN_AREA * MIN_AREA) return false;
        normal.normalize();
        double nx = Math.abs(normal.x), ny = Math.abs(normal.y), nz = Math.abs(normal.z);
        int axis = nx >= ny && nx >= nz ? 0 : ny >= nz ? 1 : 2;
        int x = (axis + 1) % 3, y = (axis + 2) % 3;
        double area = turn(p, c, a, b, x, y);
        if (Math.abs(area) <= MIN_AREA) return false;
        double sign = Math.signum(area);
        int winding = 0;
        for (int i = 0; i < ring.size(); i++) {
            int vertex = ring.getInt(i), v = vertex * 8;
            int w = ring.getInt((i + 1) % ring.size()) * 8;
            int z = ring.getInt((i + 2) % ring.size()) * 8;
            if ((crossSectionOnly && p[v + 2] != p[c + 2]) || mesh.colors()[vertex] != mesh.colors()[center]) return false;
            double dx = (double)p[v] - p[c], dy = (double)p[v + 1] - p[c + 1], dz = (double)p[v + 2] - p[c + 2];
            if (Math.abs(normal.x * dx + normal.y * dy + normal.z * dz) > EPSILON) return false;
            for (int k = 5; k < 8; k++) if (Math.abs(p[v + k] - p[c + k]) > EPSILON) return false;
            if (sign * turn(p, c, v, w, x, y) <= MIN_AREA || sign * turn(p, v, w, z, x, y) <= MIN_AREA) return false;
            if (p[v + y] <= p[c + y] && p[w + y] > p[c + y] && sign > 0) winding++;
            if (p[v + y] > p[c + y] && p[w + y] <= p[c + y] && sign < 0) winding--;

            double u = turn(p, c, v, b, x, y) / area;
            double t = turn(p, c, a, v, x, y) / area;
            for (int k = 3; k < 5; k++) {
                double affine = p[c + k] + u * ((double)p[a + k] - p[c + k]) + t * ((double)p[b + k] - p[c + k]);
                if (Math.abs(p[v + k] - affine) > EPSILON) return false;
            }
        }
        return Math.abs(winding) == 1;
    }

    private static Vector3d offset(float[] p, int a, int b) {
        return new Vector3d((double)p[a] - p[b], (double)p[a + 1] - p[b + 1], (double)p[a + 2] - p[b + 2]);
    }

    private static double turn(float[] p, int a, int b, int c, int x, int y) {
        return ((double)p[b + x] - p[a + x]) * ((double)p[c + y] - p[a + y])
                - ((double)p[b + y] - p[a + y]) * ((double)p[c + x] - p[a + x]);
    }
}
