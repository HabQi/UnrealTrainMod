/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.compat.rtm;

import com.unrealtrainmod.model.ModelBounds;
import com.unrealtrainmod.model.ModelData;
import com.unrealtrainmod.model.ModelData.Face;
import com.unrealtrainmod.model.ModelData.Position;
import java.util.ArrayList;
import java.util.List;

/** Original two-axle rigid bogie. Metres, +Z forward, rail head at Y = -1. */
public final class RtmBogieModel {
    public static final String KEY = "ModelBogie.class";
    public static final String CACHE_KEY = "builtin/rtm/bogie-v3";
    static final ModelBounds BOUNDS = new ModelBounds(-1.28f, -1.03f, -1.75f, 1.28f, 0.14f, 1.75f);

    private static final int FRAME = 0xff555b60, EDGE = 0xff777e82, STEEL = 0xffa5aaab;
    private static final int DARK = 0xff2c3035, HUB = 0xff43484d;
    private static final double AXLE = -0.57;
    private final List<Position> vertices = new ArrayList<>();
    private final List<Face> faces = new ArrayList<>();

    private RtmBogieModel() {}

    /** Construct only on a mesh cache miss. The vehicle pipeline owns batching, upload and lifetime. */
    public static ModelData build() {
        var bogie = new RtmBogieModel();
        bogie.assemble();
        var part = new ModelData.Part("bogie", true, true, 38, bogie.vertices, bogie.faces);
        return new ModelData(List.of(ModelData.Material.DEFAULT), List.of(part));
    }

    private void assemble() {
        // Twin crossmembers, centre bolster and pivot plate.
        for (int end : new int[]{-1, 1}) {
            box(0, -0.12, end * 0.38, 2.08, 0.26, 0.17, FRAME);
            double z = end * 1.25;
            cylinderX(0, AXLE, z, 2.28, 0.082, 12, STEEL);
            for (int side : new int[]{-1, 1}) {
                // Recessed wheel web, polished running surface, inboard flange and brake disc.
                double x = side * 0.755;
                cylinderX(x, AXLE, z, 0.094, 0.39, 20, HUB);
                rim(x, z, 0.15, 0.35, 0.43, 20, STEEL);
                rim(side * 0.687, z, 0.036, 0.35, 0.46, 20, EDGE);
                cylinderX(x, AXLE, z, 0.21, 0.155, 12, FRAME);
                cylinderX(side * 0.43, AXLE, z, 0.072, 0.278, 16, EDGE);
                cylinderX(side * 0.43, AXLE, z, 0.098, 0.14, 12, HUB);
                box(side * 0.43, -0.49, end * 0.99, 0.19, 0.24, 0.13, DARK);
                box(side * 0.43, -0.26, end * 0.72, 0.12, 0.12, 0.56, FRAME);

                double journal = side * 1.035;
                box(journal, -0.605, z, 0.26, 0.20, 0.77, FRAME);
                cylinderX(journal, AXLE, z, 0.28, 0.164, 12, DARK);
                cylinderX(side * 1.18, AXLE, z, 0.058, 0.122, 12, EDGE);
                cylinderX(side * 1.216, AXLE, z, 0.028, 0.075, 10, HUB);
                spring(journal, z - 0.255, -0.505, -0.165, 0.126);
                spring(journal, z + 0.255, -0.505, -0.165, 0.126);
            }
        }
        box(0, -0.115, 0, 0.59, 0.22, 0.68, HUB);
        cylinderY(0, 0.026, 0, 0.068, 0.285, 16, EDGE);
        cylinderY(0, 0.096, 0, 0.088, 0.088, 12, STEEL);

        for (int side : new int[]{-1, 1}) {
            double x = side * 1.035;
            // Taper the ends of each side frame above the paired primary springs.
            box(x, -0.068, 0, 0.25, 0.284, 1.42, FRAME);
            beam(x, -1.75, -0.71, -0.065, 0.074);
            beam(x, 0.71, 1.75, 0.074, -0.065);
            // Keep the lower seat and hangers aligned with the wider centre spring pair.
            box(x, -0.675, 0, 0.37, 0.11, 1.17, FRAME);
            for (int end : new int[]{-1, 1}) {
                box(x, -0.415, end * 0.53, 0.245, 0.43, 0.09, HUB);
                spring(x, end * 0.225, -0.62, -0.21, 0.18);
                cylinderX(side * 1.19, -0.265, end * 0.59, 0.18, 0.085, 10, EDGE);
            }
            box(side * 1.24, -0.265, 0, 0.06, 0.09, 1.18, HUB);
            box(side * 1.16, -0.105, 0, 0.09, 0.16, 0.49, EDGE);
        }
    }

    private void spring(double x, double z, double bottom, double top, double radius) {
        double step = (top - bottom) / 5;
        cylinderY(x, (top + bottom) / 2, z, top - bottom, radius * 0.7, 8, DARK);
        for (int i = 0; i < 5; i++) cylinderY(x, bottom + (i + 0.5) * step, z, step * 0.6, radius, 8, EDGE);
    }

    private void box(double x, double y, double z, double width, double height, double length, int color) {
        prism(x, width, y - height / 2, z - length / 2, z + length / 2, y + height / 2, y + height / 2, color);
    }

    private void beam(double x, double z0, double z1, double h0, double h1) {
        prism(x, 0.25, -0.165, z0, z1, h0, h1, FRAME);
    }

    private void prism(double x, double width, double base, double z0, double z1, double h0, double h1, int color) {
        int start = vertices.size();
        for (double end : new double[]{x - width / 2, x + width / 2}) {
            vertex(end, base, z0);
            vertex(end, h0, z0);
            vertex(end, h1, z1);
            vertex(end, base, z1);
        }
        strip(start, start + 4, 4, color);
        quad(start, start + 1, start + 2, start + 3, color);
        quad(start + 7, start + 6, start + 5, start + 4, color);
    }

    private void cylinderX(double x, double y, double z, double width, double radius, int n, int color) {
        cylinder(x, y, z, width, radius, n, color, false);
    }

    private void cylinderY(double x, double y, double z, double height, double radius, int n, int color) {
        cylinder(x, y, z, height, radius, n, color, true);
    }

    private void cylinder(double x, double y, double z, double length, double radius, int n, int color, boolean upright) {
        int a = ring(x, y, z, -length / 2, radius, n, upright);
        int b = ring(x, y, z, length / 2, radius, n, upright);
        strip(a, b, n, color);
        int left = vertex(upright ? x : x - length / 2, upright ? y - length / 2 : y, z);
        int right = vertex(upright ? x : x + length / 2, upright ? y + length / 2 : y, z);
        for (int i = 0; i < n; i++) {
            int j = (i + 1) % n;
            triangle(left, a + i, a + j, color);
            triangle(right, b + j, b + i, color);
        }
    }

    private void rim(double x, double z, double width, double inner, double outer, int n, int color) {
        int a = ring(x, AXLE, z, -width / 2, outer, n, false);
        int b = ring(x, AXLE, z, width / 2, outer, n, false);
        int c = ring(x, AXLE, z, width / 2, inner, n, false);
        int d = ring(x, AXLE, z, -width / 2, inner, n, false);
        strip(a, b, n, color);
        strip(b, c, n, EDGE);
        strip(c, d, n, HUB);
        strip(d, a, n, EDGE);
    }

    private int ring(double x, double y, double z, double offset, double radius, int n, boolean upright) {
        int start = vertices.size();
        for (int i = 0; i < n; i++) {
            double angle = 2 * Math.PI * i / n;
            double u = radius * Math.cos(angle), v = radius * Math.sin(angle);
            if (upright) vertex(x + v, y + offset, z + u);
            else vertex(x + offset, y + u, z + v);
        }
        return start;
    }

    private int vertex(double x, double y, double z) {
        vertices.add(new Position((float)x, (float)y, (float)z));
        return vertices.size() - 1;
    }

    // The shared mesh importer expects clockwise source faces.
    private void strip(int a, int b, int n, int color) {
        for (int i = 0; i < n; i++) {
            int j = (i + 1) % n;
            quad(a + i, b + i, b + j, a + j, color);
        }
    }

    private void quad(int a, int b, int c, int d, int color) {
        faces.add(new Face(new int[]{a, b, c, d}, new float[]{0, 0, 1, 0, 1, 1, 0, 1},
                new int[]{color, color, color, color}, 0));
    }

    private void triangle(int a, int b, int c, int color) {
        faces.add(new Face(new int[]{a, b, c}, new float[]{0.5f, 0, 0, 1, 1, 1}, new int[]{color, color, color}, 0));
    }
}
