/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.compat.iris;

import com.mojang.blaze3d.systems.RenderSystem;
import com.unrealtrainmod.client.VehicleInteriorBrightness;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.resources.ResourceLocation;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL;

/** Draw cached vehicle transparency after Iris has copied opaque depth and finished deferred lighting. */
public final class IrisTranslucentQueue {
    private static final class Draw {
        private IrisGeometryCache.Mesh mesh;
        private RenderType type;
        private IrisBatch lamp;
        private int temporal;
        private Matrix4f view;
        private int light, opaqueLightCount;

        void set(IrisGeometryCache.Mesh mesh, RenderType type, Matrix4f view, int light) {
            this.mesh = mesh;
            this.type = type;
            this.view = view;
            this.light = light;
        }

        void clear() {
            mesh = null;
            type = null;
            lamp = null;
            view = null;
        }

        void prepareLight(boolean fill) {
            type = lamp.readyLightType(temporal, fill);
            if (type == null) IrisRenderStats.lightBatchSkipped();
        }
    }

    static final class Batch {
        private final int[] identity = new int[3];
        private final Matrix4f projection = new Matrix4f();
        private final List<Draw> draws = new ArrayList<>();
        private final LinkedHashMap<RenderType, List<Draw>> materials = new LinkedHashMap<>();
        private final List<List<Draw>> materialLists = new ArrayList<>();
        private final List<Draw> lights = new ArrayList<>();
        private final List<Draw> backgroundLights = new ArrayList<>();
        private int drawCount, materialCount, remainingLights;
        private float brightness;

        private void capture() {
            IrisCompat.currentIdentity(identity);
            projection.set(RenderSystem.getProjectionMatrix());
        }

        private Draw next(IrisGeometryCache.Mesh mesh, RenderType type, Matrix4f view, int light) {
            if (drawCount == draws.size()) draws.add(new Draw());
            var draw = draws.get(drawCount++);
            draw.set(mesh, type, view, light);
            return draw;
        }

        void add(IrisGeometryCache.Mesh mesh, RenderType type, Matrix4f view, int light) {
            var group = materials.get(type);
            if (group == null) {
                if (materialCount == materialLists.size()) materialLists.add(new ArrayList<>());
                group = materialLists.get(materialCount++);
                materials.put(type, group);
            }
            group.add(next(mesh, type, view, light));
        }

        void addLight(IrisGeometryCache.Mesh mesh, IrisBatch lamp, int temporal, Matrix4f view, int light) {
            int opaqueLightCount = lamp.batch.opaqueLightCount();
            var draw = next(mesh, null, view, light);
            draw.lamp = lamp;
            draw.temporal = temporal;
            draw.opaqueLightCount = opaqueLightCount;
            lights.add(draw);
            if (opaqueLightCount < mesh.vertices) remainingLights++;
            if (opaqueLightCount != 0) {
                backgroundLights.add(draw);
                hasBackgroundLights = true;
            }
        }

        private void drawBackgroundLights(IrisEmissivePass.Background mode) {
            if (backgroundLights.isEmpty()) return;
            if (mode.usesFill() && brightness == 0) return;
            float blendGain = 1;
            if (mode == IrisEmissivePass.Background.MODEL_FILL) {
                IrisEmissivePass.setInteriorBrightness(brightness);
            } else if (mode == IrisEmissivePass.Background.FILL && brightness != 1 && GL.getCapabilities().OpenGL40) {
                // Legacy shaders can add at most one more pass with a blend factor in [0, 1].
                blendGain = Math.min(brightness, 2f);
            }
            for (var draw : backgroundLights) draw.prepareLight(mode.usesFill());
            IrisCompat.restoreTrackIdentity(identity);
            try (var metrics = IrisRenderStats.beginTranslucentDraw(); var scope = IrisDrawScope.backgroundLight(blendGain)) {
                for (var draw : backgroundLights) {
                    if (draw.type == null) continue;
                    scope.drawCachedRange(draw.mesh, draw.mesh.firstVertex, draw.opaqueLightCount,
                            draw.type, draw.view, projection, draw.light);
                    IrisRenderStats.lightGpu(draw.opaqueLightCount / 3);
                }
            }
        }

        private void draw(boolean background) {
            if (materials.isEmpty() && (background ? remainingLights == 0 : lights.isEmpty())) return;
            for (var draw : lights) {
                if (!background || draw.opaqueLightCount < draw.mesh.vertices) draw.prepareLight(false);
            }
            IrisCompat.restoreTrackIdentity(identity);
            try (var metrics = IrisRenderStats.beginTranslucentDraw(); var scope = IrisDrawScope.entity()) {
                for (var material : materials.values()) for (var draw : material) {
                    scope.drawCached(draw.mesh, draw.type, draw.view, projection, draw.light);
                    IrisRenderStats.gpu(draw.mesh.vertices / 3);
                }
                for (var draw : lights) {
                    int skipped = background ? draw.opaqueLightCount : 0;
                    int vertices = draw.mesh.vertices - skipped;
                    if (vertices == 0 || draw.type == null) continue;
                    scope.drawCachedRange(draw.mesh, draw.mesh.firstVertex + skipped, vertices,
                            draw.type, draw.view, projection, draw.light);
                    IrisRenderStats.lightGpu(vertices / 3);
                }
            }
        }

        private void clear() {
            materials.clear();
            for (int i = 0; i < materialCount; i++) materialLists.get(i).clear();
            lights.clear();
            backgroundLights.clear();
            for (int i = 0; i < drawCount; i++) draws.get(i).clear();
            drawCount = materialCount = remainingLights = 0;
        }
    }

    private static final ArrayList<Batch> BATCHES = new ArrayList<>();
    private static final int[] DRAW_IDENTITY = new int[3];
    private static int batchCount;
    private static boolean hasBackgroundLights;
    // The entity shader may differ during opaque and shadow passes. Only sample it here.
    private static IrisEmissivePass.Background lastBackground = IrisEmissivePass.Background.NONE;

    static boolean usesFill() { return lastBackground.usesFill(); }

    private IrisTranslucentQueue() {}

    static Batch begin() { return begin(null); }

    static Batch begin(ResourceLocation modelId) {
        if (batchCount == BATCHES.size()) BATCHES.add(new Batch());
        var batch = BATCHES.get(batchCount);
        batch.brightness = modelId == null ? 1 : VehicleInteriorBrightness.percent(modelId) / 100f;
        batch.capture();
        batchCount++;
        return batch;
    }

    public static void draw() {
        if (batchCount == 0) return;
        try {
            IrisCompat.currentIdentity(DRAW_IDENTITY);
            try {
                var mode = hasBackgroundLights ? IrisEmissivePass.background(
                        GameRenderer.getRendertypeEntityTranslucentEmissiveShader()) : IrisEmissivePass.Background.NONE;
                if (hasBackgroundLights) lastBackground = mode;
                boolean background = mode != IrisEmissivePass.Background.NONE;
                if (background) {
                    try {
                        for (int i = 0; i < batchCount; i++) BATCHES.get(i).drawBackgroundLights(mode);
                    } finally {
                        IrisEmissivePass.setInteriorBrightness(1);
                    }
                }
                for (int i = 0; i < batchCount; i++) BATCHES.get(i).draw(background);
            } finally {
                IrisCompat.restoreTrackIdentity(DRAW_IDENTITY);
            }
        } finally {
            clear();
        }
    }

    /** Discard frame references while retaining the command and list capacity. */
    static void clear() {
        for (int i = 0; i < batchCount; i++) BATCHES.get(i).clear();
        batchCount = 0;
        hasBackgroundLights = false;
    }

    /** World and pipeline teardown also release the pooled workspace. Geometry belongs to its cache. */
    static void release() {
        clear();
        lastBackground = IrisEmissivePass.Background.NONE;
        IrisEmissivePass.clearBackgroundSupport();
        BATCHES.clear();
        BATCHES.trimToSize();
    }
}
