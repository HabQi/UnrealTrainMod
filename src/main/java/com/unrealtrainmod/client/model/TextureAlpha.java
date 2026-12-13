/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.model;

import com.mojang.blaze3d.platform.NativeImage;
import com.unrealtrainmod.client.RenderCategory;
import com.unrealtrainmod.model.MaterialRenderMode;

/** Conservative alpha queries for nearest-filtered, repeating textures. Exists only during preparation. */
final class TextureAlpha {
    private static final int PARTIAL = 1;
    static final int OPAQUE = 2;
    static final TextureAlpha FULLY_OPAQUE = new TextureAlpha(OPAQUE);
    private final int width, height, stride;
    private final int constantMask;
    private final int[] partial, opaque;
    private boolean faintTexels;

    TextureAlpha(int mask) {
        width = height = stride = 0;
        constantMask = mask;
        partial = opaque = null;
    }

    static long tableBytes(int width, int height, boolean hasBacking) {
        return (width + 1L) * (height + 1L) * (hasBacking ? 1 : 2) * Integer.BYTES;
    }

    /** A nonnegative mask means every texel has that alpha class; -1 requests spatial queries. */
    TextureAlpha(NativeImage image, int constantMask, NativeImage backing) {
        width = image.getWidth();
        height = image.getHeight();
        stride = Math.addExact(width, 1);
        // Only images with different alpha classes need spatial queries.
        this.constantMask = constantMask;
        if (constantMask >= 0) {
            partial = opaque = null;
            return;
        }
        int size = Math.multiplyExact(stride, Math.addExact(height, 1));
        partial = new int[size];
        opaque = backing == null ? new int[size] : null;
        for (int y = 0; y < height; y++) {
            int partialRow = 0, opaqueRow = 0;
            for (int x = 0; x < width; x++) {
                int alpha = image.getPixelRGBA(x, y) >>> 24;
                if (backing == null) {
                    if (alpha > 0 && alpha < 26) faintTexels = true;
                    if (alpha >= 26 && alpha < 255) partialRow++;
                    if (alpha == 255) opaqueRow++;
                } else if (alpha >= 26 && (backing.getPixelRGBA(x, y) >>> 24) != 255) {
                    partialRow++;
                }
                int i = (y + 1) * stride + x + 1;
                partial[i] = partial[i - stride] + partialRow;
                if (opaque != null) opaque[i] = opaque[i - stride] + opaqueRow;
            }
        }
    }

    static int pixelMask(int alpha) {
        return alpha == 255 ? OPAQUE : alpha >= 26 ? PARTIAL : 0;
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
        // Preserve the existing threshold decision when a texture also contains faint nonzero alpha.
        if (faintTexels) return true;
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
                Math.max(ax, Math.max(bx, cx)), Math.max(ay, Math.max(by, cy)), false) != 0;
    }

    /** A paired table marks light texels where the corresponding base texel cannot write opaque depth. */
    boolean lightHasOpaqueBacking(float[] vertices, int a, int b, int c) {
        return triangleMask(vertices, a, b, c) == 0;
    }

    boolean fullyOpaque(float[] vertices, int a, int b, int c) {
        return triangleMask(vertices, a, b, c, true) == OPAQUE;
    }

    private int triangleMask(float[] vertices, int a, int b, int c) {
        return triangleMask(vertices, a, b, c, false);
    }

    private int triangleMask(float[] vertices, int a, int b, int c, boolean requireFull) {
        if (constantMask >= 0) return constantMask;
        float minU = Math.min(vertices[a * 8 + 3], Math.min(vertices[b * 8 + 3], vertices[c * 8 + 3]));
        float maxU = Math.max(vertices[a * 8 + 3], Math.max(vertices[b * 8 + 3], vertices[c * 8 + 3]));
        float minV = Math.min(vertices[a * 8 + 4], Math.min(vertices[b * 8 + 4], vertices[c * 8 + 4]));
        float maxV = Math.max(vertices[a * 8 + 4], Math.max(vertices[b * 8 + 4], vertices[c * 8 + 4]));
        return mask(minU, minV, maxU, maxV, requireFull);
    }

    private int mask(double minU, double minV, double maxU, double maxV, boolean requireFull) {
        // Inclusive texel bounds, expanded by one texel on each side. Long/double arithmetic avoids UV overflow.
        double x0 = Math.floor(minU * width) - 1;
        double y0 = Math.floor(minV * height) - 1;
        double xLength = Math.floor(maxU * width) + 2 - x0;
        double yLength = Math.floor(maxV * height) + 2 - y0;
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
        int a = y0 * stride + x0, b = y0 * stride + x1;
        int c = y1 * stride + x0, d = y1 * stride + x1;
        if (requireFull) {
            return opaque[d] - opaque[b] - opaque[c] + opaque[a] == (x1 - x0) * (y1 - y0) ? OPAQUE : PARTIAL;
        }
        return (partial[d] - partial[b] - partial[c] + partial[a] > 0 ? PARTIAL : 0)
                | (opaque != null && opaque[d] - opaque[b] - opaque[c] + opaque[a] > 0 ? OPAQUE : 0);
    }
}
