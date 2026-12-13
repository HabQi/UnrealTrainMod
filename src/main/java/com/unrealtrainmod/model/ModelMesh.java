/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.model;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Prepared once on resource reload. Source coordinates are scaled to blocks without changing the origin. */
public record ModelMesh(List<Part> parts, int triangleCount, int fanFallbackCount) {
    public static final String VEHICLE_SLICE_RECIPE = ":vehicle-z" + VehicleMeshSlicer.STEP + "-v1";

    public record Part(String name, boolean visible, List<Batch> batches) {}
    public record Batch(int materialIndex, ModelData.Material material, IndexedMesh mesh) {}

    public ModelMesh(List<Part> parts, int triangleCount) {
        this(parts, triangleCount, 0);
    }

    public static ModelMesh prepare(ModelData model, float scale, boolean smoothing) throws IOException {
        return prepare(model, scale, smoothing, false);
    }

    /** IR exports with crossed or collapsed polygons may use an original-corner fan if ear clipping fails. */
    public static ModelMesh prepare(ModelData model, float scale, boolean smoothing, boolean allowFanFallback) throws IOException {
        return prepare(model, scale, smoothing, allowFanFallback, null);
    }

    public static ModelMesh prepareVehicle(ModelData model, float scale, boolean smoothing, boolean allowFanFallback) throws IOException {
        return prepare(model, scale, smoothing, allowFanFallback, new VehicleMeshSlicer());
    }

    private static ModelMesh prepare(ModelData model, float scale, boolean smoothing, boolean allowFanFallback,
                                     VehicleMeshSlicer slicer) throws IOException {
        if (!Float.isFinite(scale) || scale <= 0) throw new IOException("Model scale must be positive");
        List<Part> parts = new ArrayList<>();
        int triangles = 0, fanFallbacks = 0;
        for (var part : model.parts()) {
            boolean smooth = smoothing && part.smooth();
            int faceCount = part.faces().size();
            float[][] normals = new float[faceCount][];
            for (int f = 0; f < faceCount; f++) {
                normals[f] = normal(part.faces().get(f), part.positions());
            }
            int[] offsets = null, neighbors = null;
            if (smooth) {
                offsets = new int[part.positions().size() + 1];
                for (var face : part.faces()) for (int v : face.indices()) offsets[v + 1]++;
                for (int i = 1; i < offsets.length; i++) offsets[i] += offsets[i - 1];
                neighbors = new int[offsets[offsets.length - 1]];
                int[] cursor = offsets.clone();
                for (int f = 0; f < faceCount; f++) for (int v : part.faces().get(f).indices()) {
                    neighbors[cursor[v]++] = f;
                }
            }
            float threshold = (float)Math.cos(Math.toRadians(Math.clamp(part.facet(), 0, 180)));
            Map<Integer, BatchBuilder> batches = new LinkedHashMap<>();
            int[] vertexIndices = new int[3];
            for (int f = 0; f < faceCount; f++) {
                var face = part.faces().get(f);
                if (face.indices().length < 3 || isZero(normals[f])) continue;
                int[] corners;
                try {
                    corners = triangulate(face, part.positions(), normals[f]);
                } catch (IOException e) {
                    if (!allowFanFallback) {
                        throw new IOException("Object '" + part.name() + "' face " + (f + 1) + ": " + e.getMessage(), e);
                    }
                    corners = triangleFan(face, part.positions());
                    fanFallbacks++;
                }
                if (corners.length == 0) continue;
                var material = face.material() < 0 ? ModelData.Material.DEFAULT : model.materials().get(face.material());
                BatchBuilder batch = batches.computeIfAbsent(face.material(), ignored -> new BatchBuilder(material));
                if (vertexIndices.length < face.indices().length) vertexIndices = new int[face.indices().length];
                // Compute each original face corner once, even when triangulation reuses it.
                for (int corner = 0; corner < face.indices().length; corner++) {
                    int index = face.indices()[corner];
                    var p = part.positions().get(index);
                    float nx = normals[f][0], ny = normals[f][1], nz = normals[f][2];
                    if (face.normals() != null) {
                        nx = face.normals()[corner * 3];
                        ny = face.normals()[corner * 3 + 1];
                        nz = face.normals()[corner * 3 + 2];
                    } else if (smooth) {
                        nx = 0; ny = 0; nz = 0;
                        // The smoothing path uses the adjacency arrays built above.
                        @SuppressWarnings("null")
                        int start = offsets[index], end = offsets[index + 1];
                        for (int j = start; j < end; j++) {
                            @SuppressWarnings("null")
                            float[] n = normals[neighbors[j]];
                            if (dot(normals[f], n) >= threshold) { nx += n[0]; ny += n[1]; nz += n[2]; }
                        }
                        float magnitude = (float)Math.sqrt(nx * nx + ny * ny + nz * nz);
                        if (magnitude > 0) { nx /= magnitude; ny /= magnitude; nz /= magnitude; }
                        else { nx = normals[f][0]; ny = normals[f][1]; nz = normals[f][2]; }
                    }
                    vertexIndices[corner] = batch.mesh.vertex(p.x() * scale, p.y() * scale, p.z() * scale,
                            face.uv()[corner * 2], face.uv()[corner * 2 + 1], nx, ny, nz,
                            tint(face.colors()[corner], material));
                }
                for (int t = 0; t < corners.length; t += 3) {
                    // Importers supply clockwise faces; emit the opposite winding for Minecraft.
                    int a = vertexIndices[corners[t + 2]], b = vertexIndices[corners[t + 1]], c = vertexIndices[corners[t]];
                    if (slicer == null) batch.mesh.triangle(a, b, c);
                    else slicer.emit(batch.mesh, a, b, c);
                }
            }
            var built = batches.entrySet().stream().map(entry -> entry.getValue().build(entry.getKey())).toList();
            for (var batch : built) triangles += batch.mesh().indices().length / 3;
            parts.add(new Part(part.name(), part.visible(), built));
        }
        if (triangles == 0) throw new IOException("Model contains no renderable faces");
        return new ModelMesh(List.copyOf(parts), triangles, fanFallbacks);
    }

    private static float dot(float[] a, float[] b) { return a[0] * b[0] + a[1] * b[1] + a[2] * b[2]; }
    private static boolean isZero(float[] n) { return n[0] == 0 && n[1] == 0 && n[2] == 0; }

    /** Newell normal pointing out of a clockwise source face. Shared with OBJ normal generation. */
    static float[] normal(ModelData.Face face, List<ModelData.Position> positions) {
        double x = 0, y = 0, z = 0;
        int[] v = face.indices();
        for (int i = 0; i < v.length; i++) {
            var a = positions.get(v[i]); var b = positions.get(v[(i + 1) % v.length]);
            x += ((double)a.y() - b.y()) * ((double)a.z() + b.z());
            y += ((double)a.z() - b.z()) * ((double)a.x() + b.x());
            z += ((double)a.x() - b.x()) * ((double)a.y() + b.y());
        }
        double length = Math.sqrt(x * x + y * y + z * z);
        return length < 1e-12 ? new float[3] : new float[]{(float)(-x / length), (float)(-y / length), (float)(-z / length)};
    }

    /** Ear clipping on the dominant plane handles concave polygons as well as triangles and quads. */
    static int[] triangulate(ModelData.Face face, List<ModelData.Position> positions, float[] normal) throws IOException {
        int count = face.indices().length;
        if (count == 3) return new int[]{0, 1, 2};
        int axis = Math.abs(normal[0]) > Math.abs(normal[1]) ? 0 : 1;
        if (Math.abs(normal[2]) > Math.abs(normal[axis])) axis = 2;
        double[] x = new double[count], y = new double[count];
        List<Integer> remaining = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            var p = positions.get(face.indices()[i]);
            x[i] = axis == 0 ? p.y() : p.x(); y[i] = axis == 2 ? p.y() : p.z();
            remaining.add(i);
        }
        double area = 0;
        for (int i = 1; i < count - 1; i++) area += cross(x, y, 0, i, i + 1);
        double sign = Math.signum(area);
        int[] result = new int[(count - 2) * 3];
        int output = 0;
        while (remaining.size() > 3) {
            boolean clipped = false;
            for (int i = 0; i < remaining.size(); i++) {
                int a = remaining.get((i + remaining.size() - 1) % remaining.size());
                int b = remaining.get(i), c = remaining.get((i + 1) % remaining.size());
                if (cross(x, y, a, b, c) * sign <= 1e-12) continue;
                boolean contains = false;
                for (int p : remaining) if (p != a && p != b && p != c
                        && !samePoint(x, y, p, a) && !samePoint(x, y, p, b) && !samePoint(x, y, p, c)
                        && cross(x, y, a, b, p) * sign >= -1e-12
                        && cross(x, y, b, c, p) * sign >= -1e-12
                        && cross(x, y, c, a, p) * sign >= -1e-12) { contains = true; break; }
                if (contains) continue;
                result[output++] = a; result[output++] = b; result[output++] = c;
                remaining.remove(i); clipped = true; break;
            }
            if (!clipped) throw new IOException("Cannot triangulate degenerate or self-intersecting model polygon");
        }
        if (hasArea(face, positions, remaining.get(0), remaining.get(1), remaining.get(2))) {
            for (int corner : remaining) result[output++] = corner;
        }
        return output == result.length ? result : Arrays.copyOf(result, output);
    }

    private static boolean samePoint(double[] x, double[] y, int a, int b) {
        return x[a] == x[b] && y[a] == y[b];
    }

    private static int[] triangleFan(ModelData.Face face, List<ModelData.Position> positions) {
        int count = face.indices().length, output = 0;
        int[] result = new int[(count - 2) * 3];
        // ObjParser reverses corners, so the last corner is the OBJ's authored first vertex.
        // Keeping original corner indices also preserves each corner's UV, normal and color.
        for (int i = 0; i < count - 2; i++) {
            if (!hasArea(face, positions, count - 1, i, i + 1)) continue;
            result[output++] = count - 1;
            result[output++] = i;
            result[output++] = i + 1;
        }
        return output == result.length ? result : Arrays.copyOf(result, output);
    }

    private static boolean hasArea(ModelData.Face face, List<ModelData.Position> positions, int a, int b, int c) {
        var origin = positions.get(face.indices()[a]);
        var p = positions.get(face.indices()[b]);
        var q = positions.get(face.indices()[c]);
        double px = (double)p.x() - origin.x(), py = (double)p.y() - origin.y(), pz = (double)p.z() - origin.z();
        double qx = (double)q.x() - origin.x(), qy = (double)q.y() - origin.y(), qz = (double)q.z() - origin.z();
        return py * qz - pz * qy != 0 || pz * qx - px * qz != 0 || px * qy - py * qx != 0;
    }

    private static double cross(double[] x, double[] y, int a, int b, int c) {
        return (x[b] - x[a]) * (y[c] - y[a]) - (y[b] - y[a]) * (x[c] - x[a]);
    }

    private static int tint(int argb, ModelData.Material m) {
        return channel(argb >>> 24, m.alpha()) << 24 | channel(argb >>> 16 & 255, m.red()) << 16
                | channel(argb >>> 8 & 255, m.green()) << 8 | channel(argb & 255, m.blue());
    }

    private static int channel(int value, float multiplier) { return Math.clamp(Math.round(value * multiplier), 0, 255); }

    private static final class BatchBuilder {
        private final ModelData.Material material;
        private final IndexedMesh.Builder mesh = new IndexedMesh.Builder();
        private BatchBuilder(ModelData.Material material) { this.material = material; }
        private Batch build(int materialIndex) { return new Batch(materialIndex, material, mesh.build()); }
    }
}
