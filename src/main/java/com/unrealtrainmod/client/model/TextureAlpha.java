/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.model;

import com.mojang.blaze3d.platform.NativeImage;
import com.unrealtrainmod.client.RenderCategory;
import com.unrealtrainmod.model.MaterialRenderMode;
import com.unrealtrainmod.resource.cache.VehicleAnalysis;

/** Conservative alpha queries for nearest-filtered, repeating textures. Exists only during preparation. */
final class TextureAlpha {
    private static final int PARTIAL = 1;
    static final int OPAQUE = VehicleAnalysis.OPAQUE;
    static final TextureAlpha FULLY_OPAQUE = new TextureAlpha(OPAQUE);
    private final int width, height, stride;
    private final int constantMask;
    private final int[] partial, opaque;

    TextureAlpha(int mask) {
        width = height = stride = 0;
        constantMask = mask;
        partial = opaque = null;
    }

    static long tableBytes(int width, int height, boolean emissive) {
        return (width + 1L) * (height + 1L) * (emissive ? 1 : 2) * Integer.BYTES;
    }

    /** Emission needs only coverage. A paired query counts lit pixels without an opaque base. */
    TextureAlpha(NativeImage image, NativeImage backing, boolean emissive) {
        width = image.getWidth();
        height = image.getHeight();
        stride = Math.addExact(width, 1);
        constantMask = -1;
        int size = Math.multiplyExact(stride, Math.addExact(height, 1));
        partial = new int[size];
        opaque = emissive ? null : new int[size];
        for (int y = 0; y < height; y++) {
            int partialRow = 0, opaqueRow = 0;
            for (int x = 0; x < width; x++) {
                int alpha = image.getPixelRGBA(x, y) >>> 24;
                if (emissive) {
                    if (alpha > 0 && (backing == null || (backing.getPixelRGBA(x, y) >>> 24) != 255)) partialRow++;
                } else {
                    if (alpha >= 26 && alpha < 255) partialRow++;
                    if (alpha == 255) opaqueRow++;
                }
                int i = (y + 1) * stride + x + 1;
                partial[i] = partial[i - stride] + partialRow;
                if (opaque != null) opaque[i] = opaque[i - stride] + opaqueRow;
            }
        }
    }

    static int pixelMask(int alpha) {
        // Faint texels are invisible to the base pass but can light opaque surfaces.
        return alpha == 255 ? OPAQUE : alpha >= 26 ? PARTIAL : alpha == 0 ? 0 : -1;
    }

    /** Null means that no fragment can contribute color. Vertex alpha already includes material alpha. */
    RenderCategory classify(float[] vertices, int[] colors, int a, int b, int c,
                            boolean alphaBlend, MaterialRenderMode mode) {
        // Forced opaque geometry must survive even entirely transparent textures and vertex colors.
        if (mode == MaterialRenderMode.OPAQUE) return RenderCategory.CUTOUT;
        int minAlpha = Math.min(colors[a] >>> 24, Math.min(colors[b] >>> 24, colors[c] >>> 24));
        int maxAlpha = Math.max(colors[a] >>> 24, Math.max(colors[b] >>> 24, colors[c] >>> 24));
        if (maxAlpha == 0) return null;
        if (mode == null && !alphaBlend && minAlpha == 255) return RenderCategory.CUTOUT;
        int mask = triangleMask(vertices, a, b, c);
        if (mask == 0) return null;
        // CUTOUT remains conservative: the shader evaluates the interpolated final alpha.
        if (mode == MaterialRenderMode.CUTOUT) return RenderCategory.CUTOUT;
        if (mode == MaterialRenderMode.TRANSLUCENT) return RenderCategory.BLEND;
        boolean blend = (mask & PARTIAL) != 0 || minAlpha < 255;
        boolean solid = (mask & OPAQUE) != 0 && maxAlpha == 255;
        return blend ? (solid ? RenderCategory.MIXED : RenderCategory.BLEND) : RenderCategory.CUTOUT;
    }

    /** Refine the UV box once, at bake time only. Each subtriangle retains the wrapped texel border. */
    boolean lightMayContribute(float[] v, int[] colors, int a, int b, int c) {
        if (((colors[a] | colors[b] | colors[c]) >>> 24) == 0) return false;
        if (constantMask >= 0) return constantMask != 0;
        if (triangleMask(v, a, b, c) == 0) return false;
        double ax = v[a * 8 + 3], ay = v[a * 8 + 4], bx = v[b * 8 + 3], by = v[b * 8 + 4];
        double cx = v[c * 8 + 3], cy = v[c * 8 + 4];
        double abx = (ax + bx) * 0.5, aby = (ay + by) * 0.5;
        double bcx = (bx + cx) * 0.5, bcy = (by + cy) * 0.5;
        double cax = (cx + ax) * 0.5, cay = (cy + ay) * 0.5;
        return covered(ax, ay, abx, aby, cax, cay) || covered(bx, by, bcx, bcy, abx, aby)
                || covered(cx, cy, cax, cay, bcx, bcy) || covered(abx, aby, bcx, bcy, cax, cay);
    }

    private boolean covered(double ax, double ay, double bx, double by, double cx, double cy) {
        return mask(Math.min(ax, Math.min(bx, cx)), Math.min(ay, Math.min(by, cy)),
                Math.max(ax, Math.max(bx, cx)), Math.max(ay, Math.max(by, cy)), 1, false) != 0;
    }

    /** Ignore the culling border when pairing nearest-filtered lamps with their base.
     * A translucent neighbor outside the UV bounds cannot affect the lamp's depth test. */
    boolean lightHasOpaqueBacking(float[] vertices, int a, int b, int c) {
        return triangleMask(vertices, a, b, c, 0, false) == 0;
    }

    enum Lettering { EMPTY, BINARY, MIXED, INVALID }

    // An isolated, horizontal UV rectangle. Reuse the base-pass integral tables, including its alpha cutoff.
    Lettering lettering(double u0, double v0, double u1, double v1) {
        if (constantMask >= 0) return constantMask == 0 ? Lettering.EMPTY : Lettering.INVALID;
        int x0 = (int)Math.floor(u0 * width), y0 = (int)Math.floor(v0 * height);
        int x1 = (int)Math.ceil(u1 * width), y1 = (int)Math.ceil(v1 * height);
        int area = (x1 - x0) * (y1 - y0);
        int ink = count(opaque, x0, y0, x1, y1);
        int soft = count(partial, x0, y0, x1, y1);
        if (ink + soft == 0) return Lettering.EMPTY;
        if (x1 - x0 < 12 || y1 - y0 < 4 || ink < area * .025 || ink + soft > area * .65
                || soft > area * .18 || soft > ink) return Lettering.INVALID;

        // Require separated strokes across the label, with ink inside the box (not just a window frame).
        int runs = 0, first = x1, last = x0;
        boolean occupied = false;
        int inset = (y1 - y0) / 4;
        for (int x = x0; x < x1; x++) {
            boolean solid = count(opaque, x, y0 + inset, x + 1, y1 - inset) > 0;
            if (solid) {
                if (!occupied) runs++;
                first = Math.min(first, x);
                last = x;
            }
            occupied = solid;
        }
        if (runs < 3 || last - first < (x1 - x0) * .45) return Lettering.INVALID;
        return soft == 0 ? Lettering.BINARY : Lettering.MIXED;
    }

    private int count(int[] table, int x0, int y0, int x1, int y1) {
        return table[y1 * stride + x1] - table[y0 * stride + x1]
                - table[y1 * stride + x0] + table[y0 * stride + x0];
    }

    boolean fullyOpaque(float[] vertices, int a, int b, int c) {
        return triangleMask(vertices, a, b, c, 1, true) == OPAQUE;
    }

    private int triangleMask(float[] vertices, int a, int b, int c) {
        return triangleMask(vertices, a, b, c, 1, false);
    }

    private int triangleMask(float[] vertices, int a, int b, int c, int border, boolean requireFull) {
        if (constantMask >= 0) return constantMask;
        float minU = Math.min(vertices[a * 8 + 3], Math.min(vertices[b * 8 + 3], vertices[c * 8 + 3]));
        float maxU = Math.max(vertices[a * 8 + 3], Math.max(vertices[b * 8 + 3], vertices[c * 8 + 3]));
        float minV = Math.min(vertices[a * 8 + 4], Math.min(vertices[b * 8 + 4], vertices[c * 8 + 4]));
        float maxV = Math.max(vertices[a * 8 + 4], Math.max(vertices[b * 8 + 4], vertices[c * 8 + 4]));
        return mask(minU, minV, maxU, maxV, border, requireFull);
    }

    private int mask(double minU, double minV, double maxU, double maxV, int border, boolean requireFull) {
        // Both endpoint texels are included, even for a single constant UV.
        double x0 = Math.floor(minU * width) - border;
        double y0 = Math.floor(minV * height) - border;
        double xLength = Math.floor(maxU * width) + 1 + border - x0;
        double yLength = Math.floor(maxV * height) + 1 + border - y0;
        // At extreme UV magnitudes a double cannot resolve individual texels. Query the full axis instead.
        if (Math.max(Math.abs(minU * width), Math.abs(maxU * width)) >= 0x1p50) xLength = width;
        if (Math.max(Math.abs(minV * height), Math.abs(maxV * height)) >= 0x1p50) yLength = height;
        int nx = (int)Math.min(width, xLength), ny = (int)Math.min(height, yLength);
        int x = nx == width ? 0 : wrapped(x0, width);
        int y = ny == height ? 0 : wrapped(y0, height);
        int xEnd = Math.min(width, x + nx), yEnd = Math.min(height, y + ny);
        int result = rectangle(x, y, xEnd, yEnd, requireFull);
        int wrapX = nx - (xEnd - x), wrapY = ny - (yEnd - y);
        if (wrapX > 0) result |= rectangle(0, y, wrapX, yEnd, requireFull);
        if (wrapY > 0) result |= rectangle(x, 0, xEnd, wrapY, requireFull);
        if (wrapX > 0 && wrapY > 0) result |= rectangle(0, 0, wrapX, wrapY, requireFull);
        return result;
    }

    private static int wrapped(double texel, int size) {
        double remainder = texel % size;
        return (int)(remainder < 0 ? remainder + size : remainder);
    }

    private int rectangle(int x0, int y0, int x1, int y1, boolean requireFull) {
        if (requireFull) return count(opaque, x0, y0, x1, y1) == (x1 - x0) * (y1 - y0) ? OPAQUE : PARTIAL;
        return (count(partial, x0, y0, x1, y1) > 0 ? PARTIAL : 0)
                | (opaque != null && count(opaque, x0, y0, x1, y1) > 0 ? OPAQUE : 0);
    }
}
