/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.compat.iris;

import org.joml.Matrix4f;
import org.lwjgl.opengl.GL20;
import org.lwjgl.system.MemoryStack;

/** One slot per MultiDraw range, in the exact order consumed by gl_DrawIDARB. */
final class IrisVehicleBatch {
    static final boolean MAIN_ENABLED = Boolean.parseBoolean(System.getProperty("unrealtrainmod.vehicleMainBatching", "true"));
    static final boolean SHADOW_ENABLED = Boolean.parseBoolean(System.getProperty("unrealtrainmod.vehicleShadowBatching", "true"));
    static final int LIMIT = 16;
    private final Matrix4f[] views = new Matrix4f[LIMIT];
    private final int[] lights = new int[LIMIT];
    private final Matrix4f inverse = new Matrix4f();

    void set(int index, Matrix4f view, int light) {
        views[index] = view;
        lights[index] = light;
    }

    void clearViews() { java.util.Arrays.fill(views, null); }

    void upload(int count, int viewSlot, int inverseSlot, int lightSlot, IrisRenderStats.MainBatches stats) {
        long start = stats == null ? 0 : System.nanoTime();
        try (var stack = MemoryStack.stackPush()) {
            var data = stack.mallocFloat(count * 16);
            for (int i = 0; i < count; i++) views[i].get(i * 16, data);
            GL20.glUniformMatrix4fv(viewSlot, false, data);
            if (inverseSlot >= 0) {
                for (int i = 0; i < count; i++) {
                    if (i == 0 || views[i] != views[i - 1]) views[i].invert(inverse);
                    inverse.get(i * 16, data);
                }
                GL20.glUniformMatrix4fv(inverseSlot, false, data);
            }
            if (lightSlot >= 0) {
                var light = stack.mallocInt(count * 2);
                for (int i = 0; i < count; i++) light.put(lights[i] & 0xffff).put(lights[i] >>> 16);
                GL20.glUniform2iv(lightSlot, light.flip());
            }
        }
        if (stats != null) {
            stats.matrixBytes += count * 16L * Float.BYTES * (inverseSlot >= 0 ? 2 : 1);
            if (lightSlot >= 0) stats.lightBytes += count * 2L * Integer.BYTES;
            stats.uploadNanos += System.nanoTime() - start;
        }
    }
}
