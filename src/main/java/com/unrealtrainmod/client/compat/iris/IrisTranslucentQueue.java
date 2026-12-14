/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.compat.iris;

import com.mojang.blaze3d.systems.RenderSystem;
import com.unrealtrainmod.client.RenderDiagnostics;
import com.unrealtrainmod.client.VehicleInteriorBrightness;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.resources.ResourceLocation;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL;
import org.slf4j.LoggerFactory;

/** Replay cached vehicle surfaces in the pack's entity stage, before or after deferred lighting. */
public final class IrisTranslucentQueue {
    private static final class Draw {
        private IrisGeometryCache.Mesh mesh;
        private RenderType type;
        private IrisBatch lamp;
        private boolean emissive;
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
        private Batch windows;
        private int glassGroups;
        private boolean separateGlass;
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

        void add(IrisGeometryCache.Mesh mesh, RenderType type, Matrix4f view, int light, boolean emissive) {
            var group = materials.get(type);
            if (group == null) {
                if (materialCount == materialLists.size()) materialLists.add(new ArrayList<>());
                group = materialLists.get(materialCount++);
                materials.put(type, group);
                if (!emissive) glassGroups++;
            }
            var draw = next(mesh, type, view, light);
            draw.emissive = emissive;
            group.add(draw);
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
                if (windows != null) hasLitWindows = true;
            }
        }

        private void drawBackgroundLights(IrisEmissivePass.Background mode) {
            if (backgroundLights.isEmpty()) return;
            if (brightness == 0 && (mode.usesModelBrightness() || mode.usesFill())) return;
            float blendGain = 1;
            if (mode.usesModelBrightness()) {
                IrisEmissivePass.setInteriorBrightness(brightness);
            } else if (mode == IrisEmissivePass.Background.FILL && brightness != 1 && GL.getCapabilities().OpenGL40) {
                // Legacy shaders can add at most one more pass with a blend factor in [0, 1].
                blendGain = Math.min(brightness, 2f);
            }
            for (var draw : backgroundLights) draw.prepareLight(mode.usesFill());
            IrisCompat.restoreTrackIdentity(identity);
            // Packs without a background pass use their native entity targets and the original lamp map.
            boolean nativeLight = mode == IrisEmissivePass.Background.NONE;
            try (var metrics = IrisRenderStats.beginTranslucentDraw();
                 var scope = nativeLight ? IrisDrawScope.entity() : IrisDrawScope.backgroundLight(blendGain)) {
                for (var draw : backgroundLights) {
                    if (draw.type == null) continue;
                    scope.drawCachedRange(draw.mesh, draw.mesh.firstVertex, draw.opaqueLightCount,
                            draw.type, draw.view, projection, draw.light);
                    if (nativeLight || scope.hasBackgroundTarget()) IrisRenderStats.lightGpu(draw.opaqueLightCount / 3);
                    if (nativeLight) windows.separateGlass = true;
                }
            }
        }

        private void drawGlass() {
            IrisCompat.restoreTrackIdentity(identity);
            try (var metrics = IrisRenderStats.beginTranslucentDraw(); var scope = IrisDrawScope.entity()) {
                drawMaterials(scope, true);
            }
        }

        private void drawMaterials(IrisDrawScope scope, boolean glassPass) {
            for (var material : materials.values()) {
                // Emissive and ordinary surfaces have distinct RenderTypes.
                boolean glass = separateGlass && !material.getFirst().emissive;
                if (glass != glassPass) continue;
                for (var draw : material) {
                    scope.drawCached(draw.mesh, draw.type, draw.view, projection, draw.light);
                    IrisRenderStats.gpu(draw.mesh.vertices / 3);
                }
            }
        }

        private void draw(boolean background) {
            boolean split = background || windows != null;
            boolean noMaterials = separateGlass ? glassGroups == materialCount : materials.isEmpty();
            if (noMaterials && (split ? remainingLights == 0 : lights.isEmpty())) return;
            for (var draw : lights) {
                // The early native draw already prepared the same texture for both ranges.
                if (!background && split && draw.opaqueLightCount != 0) continue;
                if (!split || draw.opaqueLightCount < draw.mesh.vertices) draw.prepareLight(false);
            }
            IrisCompat.restoreTrackIdentity(identity);
            try (var metrics = IrisRenderStats.beginTranslucentDraw(); var scope = IrisDrawScope.entity()) {
                drawMaterials(scope, false);
                for (var draw : lights) {
                    int skipped = split ? draw.opaqueLightCount : 0;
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
            windows = null;
            separateGlass = false;
            drawCount = materialCount = glassGroups = remainingLights = 0;
        }
    }

    private static final ArrayList<Batch> BATCHES = new ArrayList<>();
    private static final int[] DRAW_IDENTITY = new int[3];
    private static int batchCount;
    private static boolean hasBackgroundLights, hasLitWindows;
    private static Boolean separateEntityDraws;
    // The entity shader may differ during opaque and shadow passes. Only sample it here.
    private static IrisEmissivePass.Background lastBackground = IrisEmissivePass.Background.NONE;

    static boolean usesFill() { return lastBackground.usesFill(); }

    private IrisTranslucentQueue() {}

    static Batch begin() { return begin(null, null); }

    static Batch begin(ResourceLocation modelId, Batch windows) {
        if (batchCount == BATCHES.size()) BATCHES.add(new Batch());
        var batch = BATCHES.get(batchCount);
        batch.windows = windows != null && windows.glassGroups > 0 ? windows : null;
        batch.brightness = modelId == null ? 1 : VehicleInteriorBrightness.percent(modelId) / 100f;
        batch.capture();
        batchCount++;
        return batch;
    }

    private static void drawNativeLightsAndGlass() {
        boolean ready = false;
        for (int i = 0; i < batchCount; i++) {
            var batch = BATCHES.get(i);
            if (batch.windows == null || batch.backgroundLights.isEmpty()) continue;
            batch.drawBackgroundLights(IrisEmissivePass.Background.NONE);
            ready |= batch.windows.separateGlass;
        }
        if (!ready) return;
        for (int i = 0; i < batchCount; i++) {
            var batch = BATCHES.get(i);
            if (batch.separateGlass) batch.drawGlass();
        }
    }

    // Match Iris's own entity batching. A pack with no separate translucent program needs
    // the vehicle in its G-buffer before the opaque depth copy and deferred lighting.
    public static boolean separateEntityDraws() {
        if (separateEntityDraws == null) {
            try {
                var settings = Class.forName("net.irisshaders.iris.shaderpack.materialmap.WorldRenderingSettings");
                var instance = settings.getField("INSTANCE").get(null);
                separateEntityDraws = (boolean) settings.getMethod("shouldSeparateEntityDraws").invoke(instance);
            } catch (ReflectiveOperationException exception) {
                separateEntityDraws = true;
                LoggerFactory.getLogger(IrisTranslucentQueue.class).warn(
                        "Cannot read Iris entity staging, drawing after deferred lighting", exception);
            }
        }
        return separateEntityDraws;
    }

    public static void draw() {
        if (batchCount == 0) return;
        try {
            IrisCompat.currentIdentity(DRAW_IDENTITY);
            try {
                var mode = hasBackgroundLights ? IrisEmissivePass.background(
                        GameRenderer.getRendertypeEntityTranslucentEmissiveShader()) : IrisEmissivePass.Background.NONE;
                if (hasBackgroundLights && lastBackground != mode) {
                    if (RenderDiagnostics.enabled()) LoggerFactory.getLogger(IrisTranslucentQueue.class).info(
                            "Iris background lights: mode={} separateEntityDraws={}", mode, separateEntityDraws());
                    lastBackground = mode;
                }
                boolean background = mode != IrisEmissivePass.Background.NONE;
                if (background) {
                    RenderDiagnostics.mark("backgroundLights");
                    try {
                        for (int i = 0; i < batchCount; i++) BATCHES.get(i).drawBackgroundLights(mode);
                    } finally {
                        IrisEmissivePass.setInteriorBrightness(1);
                    }
                } else if (hasLitWindows) {
                    RenderDiagnostics.mark("nativeLightsAndGlass");
                    drawNativeLightsAndGlass();
                }
                RenderDiagnostics.mark("translucentMaterials");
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
        hasBackgroundLights = hasLitWindows = false;
    }

    /** World and pipeline teardown also release the pooled workspace. Geometry belongs to its cache. */
    static void release() {
        clear();
        lastBackground = IrisEmissivePass.Background.NONE;
        separateEntityDraws = null;
        IrisEmissivePass.clearBackgroundSupport();
        BATCHES.clear();
        BATCHES.trimToSize();
    }
}
