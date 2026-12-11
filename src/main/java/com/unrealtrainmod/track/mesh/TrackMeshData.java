/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.track.mesh;

import com.unrealtrainmod.track.geometry.TrackVector;
import org.joml.Vector3f;

/** Owned immutable quad data. No GPU, Minecraft or vehicle-model objects are retained. */
public final class TrackMeshData {
    public record Bounds(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {}
    public static final TrackMeshData EMPTY = new TrackMeshData(new TrackVector(0, 0, 0),
            new float[0], new int[0], new int[0], new Bounds(0, 0, 0, 0, 0, 0));

    private final TrackVector origin;
    private final float[] positions;
    private final int[] colors, baseColors;
    private final Bounds bounds;

    TrackMeshData(TrackVector origin, float[] positions, int[] colors, int[] baseColors, Bounds bounds) {
        this.origin = origin;
        this.positions = positions;
        this.colors = colors;
        this.baseColors = baseColors;
        this.bounds = bounds;
    }

    public TrackVector origin() { return origin; }
    public Bounds bounds() { return bounds; }
    public int vertexCount() { return colors.length; }
    public float x(int index) { return positions[index * 3]; }
    public float y(int index) { return positions[index * 3 + 1]; }
    public float z(int index) { return positions[index * 3 + 2]; }
    public int color(int index) { return colors[index]; }
    public int baseColor(int index) { return baseColors[index]; }

    public void quadNormal(int first, Vector3f result) {
        double ax = x(first + 1) - x(first), ay = y(first + 1) - y(first), az = z(first + 1) - z(first);
        double bx = x(first + 2) - x(first), by = y(first + 2) - y(first), bz = z(first + 2) - z(first);
        double nx = ay * bz - az * by, ny = az * bx - ax * bz, nz = ax * by - ay * bx;
        double length = Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (length == 0) result.zero();
        else result.set((float)(nx / length), (float)(ny / length), (float)(nz / length));
    }
}
