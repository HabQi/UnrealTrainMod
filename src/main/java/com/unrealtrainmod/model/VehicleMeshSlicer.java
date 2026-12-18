/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.model;

import java.util.Arrays;
import org.slf4j.LoggerFactory;

/** Vehicle-local Z is longitudinal for both scaled MQO and reoriented IR OBJ geometry. */
public final class VehicleMeshSlicer {
    public static final int STEP = 3;
    // Bound expansion from untrusted model coordinates before walking the planes.
    private int remainingCuts = 1_000_000;
    private final int[] corners = new int[3];
    private final int[] previousCuts = new int[3];
    private final int[] polygon = new int[5]; // A triangle clipped between two parallel planes.

    public boolean limitReached() { return remainingCuts < 0; }

    private static boolean needsCut(IndexedMesh mesh, int[] indices, int i) {
        float[] v = mesh.vertices();
        float a = v[indices[i] * 8 + 2], b = v[indices[i + 1] * 8 + 2], c = v[indices[i + 2] * 8 + 2];
        return (double)Math.max(a, Math.max(b, c)) - Math.min(a, Math.min(b, c)) > STEP;
    }

    /** Planar and clustered LOD pieces already own their vertices. Leave untouched meshes shared. */
    public IndexedMesh slice(IndexedMesh mesh) {
        int[] indices = mesh.indices();
        int i = 0;
        while (i < indices.length && !needsCut(mesh, indices, i)) i += 3;
        if (i == indices.length) return mesh;
        var output = new IndexedMesh.Builder(mesh, i);
        for (; i < indices.length; i += 3) {
            emit(output, indices[i], indices[i + 1], indices[i + 2]);
        }
        return output.build();
    }

    public record IndexedResult(int[] retained, IndexedMesh sliced) {}

    /** Consumes the reduced index array in place. Only faces needing new vertices leave the LOD1 vertex pool. */
    public IndexedResult sliceIndices(IndexedMesh source, int[] indices) {
        IndexedMesh.Builder output = null;
        int kept = 0;
        for (int i = 0; i < indices.length; i += 3) {
            if (!needsCut(source, indices, i)) {
                if (kept != i) System.arraycopy(indices, i, indices, kept, 3);
                kept += 3;
                continue;
            }
            if (output == null) output = new IndexedMesh.Builder();
            emit(output, output.vertex(source, indices[i]), output.vertex(source, indices[i + 1]),
                    output.vertex(source, indices[i + 2]));
        }
        return output == null ? new IndexedResult(indices, null)
                : new IndexedResult(Arrays.copyOf(indices, kept), output.build());
    }

    void emit(IndexedMesh.Builder mesh, int a, int b, int c) {
        double min = Math.min(mesh.z(a), Math.min(mesh.z(b), mesh.z(c)));
        double max = Math.max(mesh.z(a), Math.max(mesh.z(b), mesh.z(c)));
        if (max - min <= STEP || remainingCuts < 0) {
            mesh.triangle(a, b, c);
            return;
        }

        double start = Math.floor(min / STEP);
        double cuts = Math.ceil(max / STEP) - start - 1;
        if (!(cuts <= remainingCuts)) {
            remainingCuts = -1;
            LoggerFactory.getLogger(VehicleMeshSlicer.class).warn("Vehicle mesh subdivision limit reached, preserving remaining triangles");
            mesh.triangle(a, b, c);
            return;
        }
        remainingCuts -= (int)cuts;
        corners[0] = a; corners[1] = b; corners[2] = c;
        Arrays.fill(previousCuts, -1);
        for (int strip = 0; strip <= cuts; strip++) {
            double lower = (start + strip) * STEP, upper = lower + STEP;
            int size = 0;
            // Walk the three original edges in winding order. Only strict crossings need new vertices.
            for (int edge = 0; edge < 3; edge++) {
                int from = corners[edge], to = corners[(edge + 1) % 3];
                float z = mesh.z(from), next = mesh.z(to);
                if (z >= lower && z <= upper) polygon[size++] = from;
                int low = previousCuts[edge], high = -1;
                if (z < upper && next > upper) high = mesh.vertexAtZ(from, to, (float)upper);
                if (next < upper && z > upper) high = mesh.vertexAtZ(to, from, (float)upper);
                previousCuts[edge] = high;
                if (z > next && high >= 0) polygon[size++] = high;
                if (low >= 0) polygon[size++] = low;
                if (z < next && high >= 0) polygon[size++] = high;
            }
            for (int i = 2; i < size; i++) {
                if (mesh.hasArea(polygon[0], polygon[i - 1], polygon[i])) {
                    mesh.triangle(polygon[0], polygon[i - 1], polygon[i]);
                }
            }
        }
    }
}
