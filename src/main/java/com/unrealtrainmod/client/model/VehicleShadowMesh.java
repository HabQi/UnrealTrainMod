/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.model;

import com.unrealtrainmod.client.RenderCategory;
import com.unrealtrainmod.client.model.VehicleLod.Draw;
import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.model.VehicleMeshSlicer;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.Arrays;
import java.util.List;
import org.joml.Matrix4fc;
import org.joml.Vector3f;

/** A solid cross-car span for each cell of the side silhouette. Z runs along the vehicle. */
final class VehicleShadowMesh {
    private final Vector3f min = new Vector3f(Float.POSITIVE_INFINITY);
    private final Vector3f max = new Vector3f(Float.NEGATIVE_INFINITY);
    private final int[] size = new int[3];
    private final float[] step = new float[3];
    private int[] left, right;
    private final FloatArrayList vertices = new FloatArrayList();
    private final IntArrayList indices = new IntArrayList();
    private int input;

    int inputTriangles() { return input; }

    IndexedMesh build(List<Draw> draws, boolean body) {
        visit(draws, false);
        if (min.x > max.x) return null;
        // Coarsen only during generation. There is just one cached proxy at every Shadow 2 distance.
        int target = body ? 10_000 : 2_500;
        for (int scale = 1; ; scale *= 2) {
            float spacing = (body ? .14f : .11f) * scale;
            grid(0, spacing, 32 / scale);
            grid(1, spacing, (body ? 48 : 24) / scale);
            grid(2, spacing, (body ? 160 : 40) / scale);
            left = new int[size[1] * size[2]];
            right = new int[left.length];
            Arrays.fill(left, size[0]);
            visit(draws, true);
            vertices.clear();
            indices.clear();
            for (int axis = 0; axis < 3; axis++) surfaces(axis);
            int[] colors = new int[vertices.size() / 8];
            Arrays.fill(colors, 0xffffffff);
            var mesh = new VehicleMeshSlicer().slice(new IndexedMesh(vertices.toFloatArray(), colors, indices.toIntArray()));
            if (mesh.indices().length / 3 <= target || scale >= 8) return mesh;
        }
    }

    private void grid(int axis, float spacing, int limit) {
        float span = max.get(axis) - min.get(axis);
        size[axis] = Math.clamp((int)Math.ceil(span / spacing), 1, limit);
        step[axis] = Math.max(span / size[axis], .001f);
    }

    // Only the fixed script pose is baked. The body and each bogie keep their own runtime transform.
    private void visit(List<Draw> draws, boolean rasterize) {
        var a = new Vector3f();
        var b = new Vector3f();
        var c = new Vector3f();
        for (var draw : draws) {
            var group = draw.group();
            var pose = group.localPose() == null ? null : group.localPose().pose();
            for (var batch : draw.selection().irisBatches()) {
                if (batch.isLightLayer() || batch.category() == RenderCategory.BLEND) continue;
                boolean skip = batch.decal() || group.interior();
                if (rasterize && skip) continue;
                var mesh = batch.mesh();
                var source = mesh.indices();
                int end = batch.firstIndex() + batch.indexCount();
                for (int i = batch.firstIndex(); i < end; i += 3) {
                    int p = source[i], q = source[i + 1], r = source[i + 2];
                    if (batch.category() == RenderCategory.MIXED && !solid(mesh.colors(), p, q, r)) continue;
                    if (!rasterize) input++;
                    if (skip) continue;
                    point(a, mesh.vertices(), p, pose);
                    point(b, mesh.vertices(), q, pose);
                    point(c, mesh.vertices(), r, pose);
                    if (rasterize) triangle(a, b, c);
                    else {
                        min.min(a).min(b).min(c);
                        max.max(a).max(b).max(c);
                    }
                }
            }
        }
    }

    private static boolean solid(int[] colors, int a, int b, int c) {
        return ((colors[a] & colors[b] & colors[c]) >>> 24) == 255;
    }

    private static void point(Vector3f point, float[] v, int i, Matrix4fc pose) {
        point.set(v[i * 8], v[i * 8 + 1], v[i * 8 + 2]);
        if (pose != null) point.mulPosition(pose);
    }

    // Sample across each triangle at half-cell intervals, including both ends of every scanline.
    private void triangle(Vector3f a, Vector3f b, Vector3f c) {
        a.sub(min).div(step[0], step[1], step[2]);
        b.sub(min).div(step[0], step[1], step[2]);
        c.sub(min).div(step[0], step[1], step[2]);
        int rows = Math.max(1, (int)Math.ceil(2 * Math.max(span(a, b), span(a, c))));
        float width = 2 * span(b, c);
        for (int i = 0; i <= rows; i++) {
            float t = (float)i / rows;
            float x = a.x + (b.x - a.x) * t, y = a.y + (b.y - a.y) * t, z = a.z + (b.z - a.z) * t;
            int columns = Math.max(1, (int)Math.ceil(t * width));
            for (int j = 0; j <= columns; j++) {
                float s = t * j / columns;
                int ix = cell(x + (c.x - b.x) * s, 0);
                int row = cell(y + (c.y - b.y) * s, 1) + size[1] * cell(z + (c.z - b.z) * s, 2);
                left[row] = Math.min(left[row], ix);
                right[row] = Math.max(right[row], ix + 1);
            }
        }
    }

    private static float span(Vector3f a, Vector3f b) {
        return Math.max(Math.abs(a.y - b.y), Math.abs(a.z - b.z));
    }

    private int cell(float value, int axis) { return Math.clamp((int)value, 0, size[axis] - 1); }

    private boolean inside(int[] p) {
        int row = p[1] + size[1] * p[2];
        return left[row] <= p[0] && p[0] < right[row];
    }

    // Compare adjacent cells on each plane, then combine equal outward faces into rectangles.
    private void surfaces(int axis) {
        int u = (axis + 1) % 3, v = (axis + 2) % 3;
        int width = size[u], height = size[v];
        var mask = new int[width * height];
        var p = new int[3];
        for (int plane = 0; plane <= size[axis]; plane++) {
            for (p[v] = 0; p[v] < height; p[v]++) {
                for (p[u] = 0; p[u] < width; p[u]++) {
                    p[axis] = plane - 1;
                    boolean back = plane > 0 && inside(p);
                    p[axis] = plane;
                    boolean front = plane < size[axis] && inside(p);
                    mask[p[v] * width + p[u]] = back == front ? 0 : back ? 1 : -1;
                }
            }
            for (int i = 0; i < mask.length; i++) {
                int sign = mask[i];
                if (sign == 0) continue;
                int x = i % width, y = i / width, w = 1, h = 1;
                while (x + w < width && mask[i + w] == sign) w++;
                rows: while (y + h < height) {
                    for (int j = 0; j < w; j++) if (mask[i + h * width + j] != sign) break rows;
                    h++;
                }
                for (int j = i; j < i + h * width; j += width) Arrays.fill(mask, j, j + w, 0);
                int first = vertices.size() / 8;
                for (int corner = 0; corner < 4; corner++) {
                    int s = corner == 1 || corner == 2 ? 1 : 0, t = corner >= 2 ? 1 : 0;
                    p[u] = x + s * w;
                    p[v] = y + t * h;
                    for (int k = 0; k < 3; k++) vertices.add(min.get(k) + p[k] * step[k]);
                    vertices.add(s);
                    vertices.add(t);
                    for (int k = 0; k < 3; k++) vertices.add(k == axis ? sign : 0);
                }
                indices.add(first);
                indices.add(first + (sign > 0 ? 1 : 3));
                indices.add(first + 2);
                indices.add(first);
                indices.add(first + 2);
                indices.add(first + (sign > 0 ? 3 : 1));
            }
        }
    }
}
