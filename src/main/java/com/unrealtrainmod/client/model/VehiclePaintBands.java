/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.model;

import com.mojang.blaze3d.platform.NativeImage;
import com.unrealtrainmod.client.model.VehicleDecalDetector.Face;
import com.unrealtrainmod.client.model.VehicleDecalDetector.Patch;
import com.unrealtrainmod.client.model.VehicleDecalDetector.Point;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;

/** Paint made of adjacent faces on the same sheet. These ranges never need a depth bias. */
final class VehiclePaintBands {
    private record Edge(Point start, Point end) {}
    private record Piece(Face face, Swatch paint, Patch patch) {}
    private record Row(int group, long plane, long top, int paint) {}

    // Compare actual colors, so adjacent triangles sampling different parts of one small swatch stay together.
    private record Region(double u0, double v0, double u1, double v1, int tint) {
        static Region of(Face f, TexturePool.Entry base) {
            var colors = f.batch.mesh().colors();
            int tint = colors[f.vertex(0)] & 0xffffff;
            if ((colors[f.vertex(1)] & 0xffffff) != tint || (colors[f.vertex(2)] & 0xffffff) != tint) return null;
            if (base == null || base.uniform()) return new Region(0, 0, 0, 0, tint);
            double u0 = Math.min(f.u(0), Math.min(f.u(1), f.u(2))), u1 = Math.max(f.u(0), Math.max(f.u(1), f.u(2)));
            double v0 = Math.min(f.v(0), Math.min(f.v(1), f.v(2))), v1 = Math.max(f.v(0), Math.max(f.v(1), f.v(2)));
            if ((u1 - u0) * base.width() > 16 || (v1 - v0) * base.height() > 16) return null;
            return new Region(u0, v0, u1, v1, tint);
        }

        int sample(NativeImage image) {
            int w = image.getWidth(), h = image.getHeight();
            int x0 = (int)Math.floor((u0 - Math.floor(u0)) * w), y0 = (int)Math.floor((v0 - Math.floor(v0)) * h);
            if ((u1 - u0) * w > 16 || (v1 - v0) * h > 16) return -1;
            int x1 = (int)Math.floor((u1 - Math.floor(u0)) * w), y1 = (int)Math.floor((v1 - Math.floor(v0)) * h);
            int pixel = image.getPixelRGBA(x0 % w, y0 % h);
            for (int y = y0; y <= y1; y++) for (int x = x0; x <= x1; x++) {
                if (image.getPixelRGBA(x % w, y % h) != pixel) return -1;
            }
            int red = (pixel & 255) * (tint >> 16 & 255) / 255;
            int green = (pixel >> 8 & 255) * (tint >> 8 & 255) / 255;
            int blue = (pixel >> 16 & 255) * (tint & 255) / 255;
            return red << 16 | green << 8 | blue;
        }
    }

    private static final class Swatch {
        int id, color;
        boolean invalid;
    }

    private static final class Seam {
        final Piece a, b;
        final double length;
        boolean contrast;

        Seam(Piece a, Piece b, double length) {
            this.a = a;
            this.b = b;
            this.length = length;
        }
    }

    static int protect(List<Face> opaque, TexturePool.Entry base, Set<TexturePool.Entry> variants,
                       TexturePool textures) throws IOException {
        var edges = new HashMap<Edge, Piece>();
        var palette = new HashMap<Region, Swatch>();
        var pieces = new ArrayList<Piece>();
        var seams = new ArrayList<Seam>();
        for (var face : opaque) {
            var region = Region.of(face, base);
            if (region == null) continue;
            var paint = palette.computeIfAbsent(region, ignored -> new Swatch());
            var piece = new Piece(face, paint, new Patch(face));
            pieces.add(piece);
            for (int i = 0; i < 3; i++) {
                int j = (i + 1) % 3;
                var from = face.point(i);
                var to = face.point(j);
                var other = edges.remove(new Edge(to, from));
                if (other == null) {
                    edges.put(new Edge(from, to), piece);
                } else if (face.rigidGroup == other.face.rigidGroup && face.side == other.face.side) {
                    if (paint == other.paint) {
                        piece.patch.join(other.patch);
                    } else {
                        double length = Math.abs(face.z(j) - face.z(i));
                        boolean horizontal = length > .001 && Math.abs(face.y(j) - face.y(i)) <= length * .1;
                        seams.add(new Seam(piece, other, horizontal ? length : 0));
                    }
                }
            }
        }
        if (seams.stream().noneMatch(s -> s.length > 0)) return 0;
        edges.clear();
        compare(palette, seams, base, textures);
        for (var variant : variants) compare(palette, seams, variant, textures);
        for (var seam : seams) {
            if (!seam.a.paint.invalid && !seam.b.paint.invalid && seam.a.paint.id == seam.b.paint.id) {
                seam.a.patch.join(seam.b.patch);
            }
        }
        joinSegments(pieces);
        var boundaries = new IdentityHashMap<Patch, Double>();
        for (var seam : seams) {
            if (!seam.contrast || seam.a.paint.invalid || seam.b.paint.invalid) continue;
            boundaries.merge(seam.a.patch.root(), seam.length, Double::sum);
            boundaries.merge(seam.b.patch.root(), seam.length, Double::sum);
        }
        int count = 0;
        for (var piece : pieces) {
            var patch = piece.patch.root();
            if (band(patch) && boundaries.getOrDefault(patch, 0d) >= .35 * (patch.maxZ - patch.minZ)) {
                piece.face.support = true;
                count++;
            }
        }
        return count;
    }

    // Some liveries taper into a series of separated diagonal strokes at the car ends.
    private static void joinSegments(List<Piece> pieces) {
        var rows = new HashMap<Row, List<Patch>>();
        for (var piece : pieces) {
            var p = piece.patch;
            if (piece.paint.invalid || p.parent != p || p.maxY - p.minY > .35) continue;
            var row = new Row(piece.face.rigidGroup, Math.round(piece.face.side * p.minX * 10000),
                    Math.round(p.maxY * 1000), piece.paint.id);
            rows.computeIfAbsent(row, ignored -> new ArrayList<>()).add(p);
        }
        for (var row : rows.values()) {
            row.sort(Comparator.comparingDouble(p -> p.minZ));
            var run = row.getFirst();
            for (int i = 1; i < row.size(); i++) {
                var next = row.get(i);
                if (next.minZ - run.maxZ <= .1 && Math.max(run.maxX, next.maxX) - Math.min(run.minX, next.minX)
                        <= VehicleDecalDetector.PLANE_EPS) run.join(next);
                else run = next;
            }
        }
    }

    private static boolean band(Patch p) {
        double height = p.maxY - p.minY, length = p.maxZ - p.minZ;
        return p.maxX - p.minX <= VehicleDecalDetector.PLANE_EPS && height >= .005 && height <= .35
                && length >= .5 && length >= 4 * height && p.area >= .45 * length * height
                && p.area <= 1.01 * length * height;
    }

    // Refine the color groups one livery at a time without retaining a per-face list of colors.
    private static void compare(HashMap<Region, Swatch> palette, List<Seam> seams, TexturePool.Entry entry,
                                TexturePool textures) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new CancellationException();
        var groups = new HashMap<Long, Integer>();
        try (var pixels = entry == null ? null : textures.pixels(entry.id())) {
            for (var pair : palette.entrySet()) {
                var swatch = pair.getValue();
                if (swatch.invalid) continue;
                var region = pair.getKey();
                swatch.color = pixels == null ? region.tint : region.sample(pixels.image());
                if (swatch.color < 0) {
                    swatch.invalid = true;
                    continue;
                }
                long key = ((long)swatch.id << 24) | swatch.color;
                swatch.id = groups.computeIfAbsent(key, ignored -> groups.size());
            }
        }
        for (var seam : seams) {
            if (seam.contrast || seam.length == 0) continue;
            int a = seam.a.paint.color, b = seam.b.paint.color;
            int r = (a >> 16) - (b >> 16), g = (a >> 8 & 255) - (b >> 8 & 255), blue = (a & 255) - (b & 255);
            seam.contrast = r*r + g*g + blue*blue >= 48*48;
        }
    }
}
