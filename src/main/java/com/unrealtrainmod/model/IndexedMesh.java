/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.model;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/** Indexed triangles. Eight floats per vertex: XYZ, UV, normal XYZ; colors are ARGB. */
public record IndexedMesh(float[] vertices, int[] colors, int[] indices) {
    /** Position, UV, normal and color all participate in vertex sharing within one batch. */
    static final class Builder {
        private float[] vertices;
        private int[] colors;
        private int[] indices;
        private final Map<VertexKey, Integer> lookup = new HashMap<>();
        private int vertexCount, indexCount;

        Builder() {
            vertices = new float[8192];
            colors = new int[1024];
            indices = new int[3072];
        }

        /** Retain existing vertex numbers and the unchanged index prefix when slicing a rebuilt LOD mesh. */
        Builder(IndexedMesh source, int prefix) {
            vertexCount = source.colors.length;
            vertices = Arrays.copyOf(source.vertices, (vertexCount + 64) * 8);
            colors = Arrays.copyOf(source.colors, vertexCount + 64);
            indices = new int[source.indices.length + 192];
            System.arraycopy(source.indices, 0, indices, 0, prefix);
            indexCount = prefix;
        }

        int vertex(IndexedMesh source, int index) {
            float[] v = source.vertices;
            int i = index * 8;
            return vertex(v[i], v[i + 1], v[i + 2], v[i + 3], v[i + 4], v[i + 5], v[i + 6], v[i + 7], source.colors[index]);
        }

        int vertex(float x, float y, float z, float u, float v, float nx, float ny, float nz, int color) {
            var key = new VertexKey(bits(x), bits(y), bits(z), bits(u), bits(v),
                    bits(nx), bits(ny), bits(nz), color);
            Integer existing = lookup.get(key);
            if (existing != null) return existing;
            if (vertexCount == colors.length) {
                colors = Arrays.copyOf(colors, vertexCount * 2);
                vertices = Arrays.copyOf(vertices, vertexCount * 16);
            }
            int index = vertexCount++, offset = index * 8;
            vertices[offset] = x; vertices[offset + 1] = y; vertices[offset + 2] = z;
            vertices[offset + 3] = u; vertices[offset + 4] = v;
            vertices[offset + 5] = nx; vertices[offset + 6] = ny; vertices[offset + 7] = nz;
            colors[index] = color;
            lookup.put(key, index);
            return index;
        }

        float z(int index) { return vertices[index * 8 + 2]; }

        /** Always interpolate from the lower endpoint so a shared edge gives the same result in either winding. */
        int vertexAtZ(int low, int high, float plane) {
            int a = low * 8, b = high * 8;
            double t = ((double)plane - z(low)) / ((double)z(high) - z(low));
            float nx = lerp(vertices[a + 5], vertices[b + 5], t);
            float ny = lerp(vertices[a + 6], vertices[b + 6], t);
            float nz = lerp(vertices[a + 7], vertices[b + 7], t);
            float length = (float)Math.sqrt(nx * nx + ny * ny + nz * nz);
            if (length > 0) {
                nx /= length; ny /= length; nz /= length;
            } else {
                nx = vertices[a + 5]; ny = vertices[a + 6]; nz = vertices[a + 7];
            }
            int color = 0;
            for (int shift = 0; shift < 32; shift += 8) {
                int from = colors[low] >>> shift & 255, to = colors[high] >>> shift & 255;
                color |= (int)Math.round(from + (to - from) * t) << shift;
            }
            return vertex(lerp(vertices[a], vertices[b], t), lerp(vertices[a + 1], vertices[b + 1], t), plane,
                    lerp(vertices[a + 3], vertices[b + 3], t), lerp(vertices[a + 4], vertices[b + 4], t),
                    nx, ny, nz, color);
        }

        private static float lerp(float a, float b, double t) { return (float)(a + ((double)b - a) * t); }

        /** Two intersections near the tip of a narrow triangle can round to the same position. */
        boolean hasArea(int a, int b, int c) {
            a *= 8; b *= 8; c *= 8;
            double ux = (double)vertices[b] - vertices[a], vx = (double)vertices[c] - vertices[a];
            double uy = (double)vertices[b + 1] - vertices[a + 1], vy = (double)vertices[c + 1] - vertices[a + 1];
            double uz = (double)vertices[b + 2] - vertices[a + 2], vz = (double)vertices[c + 2] - vertices[a + 2];
            return uy * vz != uz * vy || uz * vx != ux * vz || ux * vy != uy * vx;
        }

        void triangle(int a, int b, int c) {
            if (indexCount == indices.length) indices = Arrays.copyOf(indices, indexCount * 2);
            indices[indexCount++] = a;
            indices[indexCount++] = b;
            indices[indexCount++] = c;
        }

        IndexedMesh build() {
            return new IndexedMesh(Arrays.copyOf(vertices, vertexCount * 8), Arrays.copyOf(colors, vertexCount),
                    Arrays.copyOf(indices, indexCount));
        }

        private static int bits(float value) { return Float.floatToIntBits(value); }
    }

    private record VertexKey(int x, int y, int z, int u, int v, int nx, int ny, int nz, int color) {}
}
