/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.compat.iris;

import com.mojang.blaze3d.systems.RenderSystem;
import com.unrealtrainmod.client.RenderDiagnostics;
import com.unrealtrainmod.client.VehicleInteriorBrightness;
import com.unrealtrainmod.client.renderer.hiz.VehicleHiZPotential;
import com.unrealtrainmod.client.renderer.hiz.VehicleLightHiZ;
import com.unrealtrainmod.client.renderer.instancing.VehicleLayerStats;
import com.unrealtrainmod.client.renderer.instancing.VehicleTranslucentPotential;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.resources.ResourceLocation;
import org.joml.Matrix4f;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL;
import org.slf4j.LoggerFactory;

/** Replay cached vehicle surfaces in the pack's entity stage, before or after deferred lighting. */
public final class IrisTranslucentQueue {
    private static final class Draw {
        private IrisGeometryCache.Mesh mesh;
        private RenderType type;
        private IrisBatch lamp;
        private boolean emissive, decal;
        private int temporal;
        private Matrix4f view;
        private int light, opaqueLightCount;
        private VehicleHiZPotential.Box lightBox;
        private int backgroundCommand, lightCommand;
        private String textureSkip;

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
            lightBox = null;
            textureSkip = null;
            view = null;
        }

        void prepareLight(boolean fill) {
            type = lamp.readyLightType(temporal, fill);
            if (type == null) {
                textureSkip = fill ? "fill_texture_unavailable" : "lamp_texture_unavailable";
                IrisRenderStats.lightBatchSkipped();
            }
        }

        void drawLight(IrisDrawScope scope, Matrix4f projection, int offset, int vertices,
                       boolean background, boolean train, VehicleLayerStats stats) {
            int passes = type == null ? 0 : scope.drawLightRange(mesh, mesh.firstVertex + offset, vertices,
                    type, view, projection, light, background ? backgroundCommand : lightCommand);
            if (passes == 0) {
                if (stats != null) stats.skipLight(type == null ? textureSkip : scope.lightSkipReason(), 1);
                return;
            }
            if (train) VehicleLightHiZ.submitted(vertices, passes);
            if (stats != null) stats.light(vertices, passes, background);
            IrisRenderStats.lightGpu(vertices / 3);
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
        private boolean separateGlass, train;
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

        void add(IrisGeometryCache.Mesh mesh, RenderType type, Matrix4f view, int light, boolean emissive, boolean decal) {
            var group = materials.get(type);
            if (group == null) {
                if (materialCount == materialLists.size()) materialLists.add(new ArrayList<>());
                group = materialLists.get(materialCount++);
                materials.put(type, group);
                if (!emissive) glassGroups++;
            }
            var draw = next(mesh, type, view, light);
            draw.emissive = emissive;
            draw.decal = decal;
            group.add(draw);
        }

        void addLight(IrisGeometryCache.Mesh mesh, IrisBatch lamp, int temporal, Matrix4f view, int light,
                      VehicleHiZPotential.Box box) {
            int opaqueLightCount = lamp.batch.opaqueLightCount();
            var draw = next(mesh, null, view, light);
            draw.lamp = lamp;
            draw.lightBox = box;
            draw.backgroundCommand = draw.lightCommand = -1;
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

        private void planLights(IrisEmissivePass.Background mode) {
            if (!train || lights.isEmpty()) return;
            boolean split = mode != IrisEmissivePass.Background.NONE || windows != null;
            for (var draw : lights) {
                int early = split ? draw.opaqueLightCount : 0;
                if (early > 0 && !dark(mode))
                    draw.backgroundCommand = VehicleLightHiZ.add(draw.lightBox, draw.mesh.firstVertex, early);
                if (early < draw.mesh.vertices)
                    draw.lightCommand = VehicleLightHiZ.add(draw.lightBox, draw.mesh.firstVertex + early, draw.mesh.vertices - early);
            }
        }

        private boolean dark(IrisEmissivePass.Background mode) {
            return brightness == 0 && (mode.usesModelBrightness() || mode.usesFill());
        }

        private void drawBackgroundLights(IrisEmissivePass.Background mode) {
            if (backgroundLights.isEmpty()) return;
            var stats = train ? VehicleLayerStats.lights() : null;
            if (dark(mode)) {
                if (stats != null) stats.skipLight("brightness_zero", backgroundLights.size());
                return;
            }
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
                 var timer = stats == null ? null : stats.timeLights();
                 var scope = nativeLight ? IrisDrawScope.entity() : IrisDrawScope.backgroundLight(blendGain)) {
                for (var draw : backgroundLights) {
                    draw.drawLight(scope, projection, 0, draw.opaqueLightCount, true, train, stats);
                    if (nativeLight && draw.type != null) windows.separateGlass = true;
                }
            }
        }

        private void drawGlass() {
            IrisCompat.restoreTrackIdentity(identity);
            var stats = train ? VehicleLayerStats.surfaces() : null;
            try (var metrics = IrisRenderStats.beginTranslucentDraw();
                 var timer = stats == null ? null : stats.timeSurfaces(); var scope = IrisDrawScope.entity()) {
                drawMaterials(scope, true);
            }
        }

        private void drawMaterials(IrisDrawScope scope, boolean glassPass) {
            var probe = VehicleTranslucentPotential.current();
            for (var material : materials.values()) {
                // Emissive and ordinary surfaces have distinct RenderTypes.
                boolean glass = separateGlass && !material.getFirst().emissive;
                if (glass != glassPass) continue;
                if (probe != null) {
                    probe.boundary();
                    for (var draw : material) probe.draw(draw.mesh.storage, draw.mesh.firstVertex,
                            draw.mesh.vertices, draw.light, draw.decal);
                }
                drawOrdered(scope, material);
            }
        }

        // Keep the exact order produced by the original material and glass passes. One slot per original draw.
        private void drawOrdered(IrisDrawScope scope, List<Draw> material) {
            var stats = train ? VehicleLayerStats.surfaces() : null;
            boolean enabled = train && VehicleLayerStats.BATCHING;
            String rejection = null;
            for (int first = 0; first < material.size();) {
                var head = material.get(first);
                int end = first + 1;
                int triangles = head.mesh.vertices / 3, changes = 0;
                boolean submitted = false;
                if (enabled && !head.decal && end < material.size()) {
                    long start = stats == null ? 0 : System.nanoTime();
                    int limit = Math.min(material.size(), first + IrisVehicleBatch.LIMIT);
                    while (end < limit) {
                        var next = material.get(end);
                        if (next.decal || next.mesh.storage != head.mesh.storage || next.type != head.type) break;
                        triangles += next.mesh.vertices / 3;
                        end++;
                    }
                    int count = end - first;
                    if (count > 1 && rejection == null) {
                        RANGES.clear();
                        for (int slot = 0; slot < count; slot++) {
                            var next = material.get(first + slot);
                            RANGES.put(slot, next.mesh.firstVertex);
                            RANGES.put(count + slot, next.mesh.vertices);
                            POSES.set(slot, next.view, next.light);
                            if (stats != null && slot > 0 && next.view != material.get(first + slot - 1).view) changes++;
                        }
                        RANGES.limit(count * 2);
                    }
                    if (stats != null) stats.planned(start);
                    if (count > 1 && rejection == null) {
                        rejection = scope.drawTranslucentBatch(head.mesh, RANGES, count, head.type, head.view,
                                projection, head.light, POSES);
                        submitted = rejection == null;
                    }
                }
                if (submitted) {
                    for (int j = first; j < end; j++) material.get(j).mesh.markDraw();
                    IrisRenderStats.gpu(triangles);
                } else {
                    for (int j = first; j < end; j++) {
                        var draw = material.get(j);
                        if (scope.drawTranslucentRange(draw.mesh, draw.type, draw.view, projection, draw.light))
                            IrisRenderStats.gpu(draw.mesh.vertices / 3);
                        else if (stats != null) stats.skippedSurface();
                    }
                }
                if (stats != null) stats.surface(end - first, triangles, changes, submitted,
                        end > first + 1 ? rejection : null);
                first = end;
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
            // Surface and lamp queues are captured separately, even when both use the same entity program.
            var stats = !train ? null : noMaterials ? VehicleLayerStats.lights() : VehicleLayerStats.surfaces();
            try (var metrics = IrisRenderStats.beginTranslucentDraw();
                 var timer = stats == null ? null : noMaterials ? stats.timeLights() : stats.timeSurfaces();
                 var scope = IrisDrawScope.entity()) {
                drawMaterials(scope, false);
                for (var draw : lights) {
                    int skipped = split ? draw.opaqueLightCount : 0;
                    int vertices = draw.mesh.vertices - skipped;
                    if (vertices == 0) continue;
                    draw.drawLight(scope, projection, skipped, vertices, false, train, stats);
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
            separateGlass = train = false;
            drawCount = materialCount = glassGroups = remainingLights = 0;
        }
    }

    private static final ArrayList<Batch> BATCHES = new ArrayList<>();
    private static final IrisVehicleBatch POSES = new IrisVehicleBatch();
    private static final IntBuffer RANGES = BufferUtils.createIntBuffer(2 * IrisVehicleBatch.LIMIT);
    private static final int[] DRAW_IDENTITY = new int[3];
    private static int batchCount;
    private static boolean hasBackgroundLights, hasLitWindows;
    private static Boolean separateEntityDraws;
    // The entity shader may differ during opaque and shadow passes. Only sample it here.
    private static IrisEmissivePass.Background lastBackground = IrisEmissivePass.Background.NONE;

    static boolean usesFill() { return lastBackground.usesFill(); }

    private IrisTranslucentQueue() {}

    static Batch beginSurfaces(boolean train) {
        var batch = begin(null, null);
        batch.train = train;
        return batch;
    }

    static Batch begin(ResourceLocation modelId, Batch windows) {
        if (batchCount == BATCHES.size()) BATCHES.add(new Batch());
        var batch = BATCHES.get(batchCount);
        batch.train = modelId != null;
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
                if (VehicleLightHiZ.planning()) {
                    var stats = VehicleLayerStats.lights();
                    long start = stats == null ? 0 : System.nanoTime();
                    for (int i = 0; i < batchCount; i++) BATCHES.get(i).planLights(mode);
                    if (stats != null) stats.lightPlan(System.nanoTime() - start);
                }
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
        if (batchCount != 0) POSES.clearViews();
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
