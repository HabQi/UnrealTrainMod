/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.compat.iris;

import com.mojang.blaze3d.platform.NativeImage;

/** Prepared on the texture worker for opaque-backed RTM material fill only. */
final class IrisLightFill {
    // Stay above the low-alpha fade and below the default direct-lamp transition.
    private static final int FILL_ALPHA = 64;
    private static final int FILL_END = 152; // Last 8-bit value below 60% direct emission.
    private static final int PRECISION = 16;
    private static final float[] GAIN = new float[FILL_ALPHA * PRECISION + 1];
    static {
        // The material fill shader adds pow(rgb, 2.2) * alpha. Carry weak intensity in RGB
        // so a fragment cutoff cannot erase it.
        for (int i = 1; i < GAIN.length; i++) {
            GAIN[i] = (float)Math.pow((double)i / (GAIN.length - 1), 1 / 2.2);
        }
    }

    private final int width;
    private final float[] alpha;
    private final float colorLift;

    IrisLightFill(NativeImage source) {
        width = source.getWidth();
        int height = source.getHeight();
        alpha = new float[width * height];
        int opaque = 0;
        boolean gradient = false;
        for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) {
            int a = source.getPixelRGBA(x, y) >>> 24;
            alpha[y * width + x] = a;
            if (a == 255) opaque++;
            else if (a > 0) gradient = true;
        }
        // Broad, opaque light maps carry the lit material in RGB. Leave sparse lamp masks alone.
        float coverage = (float)opaque / alpha.length;
        colorLift = 0.45f * Math.clamp((coverage - 0.25f) * 4, 0f, 1f);
        if (!gradient) return;
        // Follow the same UV area after the user's texture resolution limit is applied.
        float decay = (float)Math.exp(-128.0 / Math.min(width, height));
        float[] forward = new float[Math.max(width, height)];
        for (int y = 0; y < height; y++) smooth(y * width, 1, width, decay, forward);
        for (int x = 0; x < width; x++) smooth(x, width, height, decay, forward);
    }

    // Symmetric exponential filter. Reset at transparent gaps and sharp light boundaries.
    private void smooth(int start, int step, int count, float decay, float[] forward) {
        float previous = 0, value = 0;
        int pos = start;
        for (int i = 0; i < count; i++, pos += step) {
            float a = alpha[pos];
            value = filter(a, previous, value, decay);
            forward[i] = value;
            previous = a;
        }
        previous = 0;
        for (int i = count - 1; i >= 0; i--) {
            pos -= step;
            float a = alpha[pos];
            value = filter(a, previous, value, decay);
            alpha[pos] = (forward[i] + value) * 0.5f;
            previous = a;
        }
    }

    private static float filter(float a, float previous, float value, float decay) {
        if (a == 0 || previous == 0 || a == 255 || previous == 255) return a;
        float weight = Math.clamp((24 - Math.abs(a - previous)) / 16, 0f, 1f);
        return a + decay * weight * (value - a);
    }

    int encode(int pixel, int x, int y) {
        int original = pixel >>> 24;
        if (original == 0) return pixel;
        if (original == 255 && colorLift == 0) return pixel;
        float a = alpha[y * width + x];
        // Attenuate the original near-zero background before lifting the shadows.
        if (a < 16) {
            float t = a / 16;
            a *= t * t * (3 - 2 * t);
        }
        // Boost reflected light without pushing a dim overlay into the direct lamp range.
        if (a < FILL_END) {
            float t = 1 - a / FILL_END;
            a *= 1 + 2 * t * t;
        }
        int red = pixel & 255, green = pixel >>> 8 & 255, blue = pixel >>> 16 & 255;
        float gain = 1;
        if (a < FILL_ALPHA) {
            gain = GAIN[Math.round(a * PRECISION)];
            a = FILL_ALPHA;
        } else if (colorLift > 0 && a > FILL_END) {
            // Preserve hue and roll off towards white without clipping individual channels.
            int peak = Math.max(red, Math.max(green, blue));
            float lift = colorLift * (a - FILL_END) / (255 - FILL_END);
            gain = (1 + lift) / (1 + lift * Math.max(0, peak - 120) / 135f);
        }
        // Fixed texture-space rounding breaks up residual 8-bit steps across the direct blend.
        int encoded = (int)a;
        if (a > encoded) {
            float noise = 52.9829189f * ((0.06711056f * x + 0.00583715f * y) % 1);
            if (a - encoded > noise % 1) encoded++;
        }
        return encoded << 24 | Math.round(red * gain) | Math.round(green * gain) << 8
                | Math.round(blue * gain) << 16;
    }
}
