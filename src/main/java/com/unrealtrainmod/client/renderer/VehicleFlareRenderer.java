/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.renderer;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.unrealtrainmod.client.compat.iris.IrisCompat;
import com.unrealtrainmod.client.compat.iris.IrisDrawScope;
import com.unrealtrainmod.client.compat.iris.IrisEmissivePass;
import com.unrealtrainmod.client.compat.iris.IrisRenderStats;
import com.unrealtrainmod.client.renderer.instancing.InstancingStats;
import com.unrealtrainmod.client.texture.MaterialTexture;
import com.unrealtrainmod.vehicle.VehicleFlare;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.resources.ResourceLocation;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/** Small transient billboards only; no vehicle vertices or world references are retained. */
public final class VehicleFlareRenderer extends RenderStateShard {
    private record Draw(ResourceLocation texture, Matrix4f projection, float x, float y, float z,
                        float radius, int color, int alpha, int[] identity) {}
    private static final List<Draw> DRAWS = new ArrayList<>();
    private static final Map<ResourceLocation, RenderType> TYPES = new HashMap<>();
    private static ByteBufferBuilder bytes;
    private static VertexBuffer buffer;
    private static final Matrix4f IDENTITY = new Matrix4f();

    private VehicleFlareRenderer() { super("utm_vehicle_flare", () -> {}, () -> {}); }

    public static void enqueue(VehicleFlare flare, ResourceLocation texture, Matrix4f pose,
                               Matrix4f modelView, Matrix4f projection, int color, float strength) {
        var view = new Matrix4f(modelView).mul(pose);
        var point = flare.center();
        var center = view.transformPosition(new Vector3f((float)point.x(), (float)point.y(), (float)point.z()));
        if (center.z >= 0) return;
        var direction = view.transformDirection(new Vector3f(0, 0, flare.direction())).normalize();
        float distance = center.length();
        float facing = -center.dot(direction) / distance;
        if (facing <= 0) return;
        int alpha = Math.round(255 * Math.clamp(strength * facing * facing, 0, 1));
        if (alpha == 0) return;
        if (!MaterialTexture.ready(texture)) return;
        float scale = Math.max(view.transformDirection(direction.set(1, 0, 0)).length(),
                view.transformDirection(direction.set(0, 1, 0)).length());
        // Move toward the viewer slightly, retaining depth occlusion by other surfaces.
        center.fma(-0.01f / distance, center);
        DRAWS.add(new Draw(texture, new Matrix4f(projection), center.x, center.y, center.z,
                flare.radius() * scale, color, alpha,
                IrisCompat.active() ? IrisCompat.currentIdentity() : null));
    }

    private static RenderType type(ResourceLocation texture) {
        return TYPES.computeIfAbsent(texture, key -> RenderType.create("utm_vehicle_flare", DefaultVertexFormat.NEW_ENTITY,
                VertexFormat.Mode.TRIANGLES, 256, false, false, RenderType.CompositeState.builder()
                        // Keep faint texels below the translucent emissive shader's 0.1 alpha cutoff.
                        .setShaderState(RENDERTYPE_EYES_SHADER)
                        .setTextureState(new TextureStateShard(key, true, false))
                        .setTransparencyState(TRANSLUCENT_TRANSPARENCY).setCullState(NO_CULL)
                        .setLightmapState(LIGHTMAP).setOverlayState(OVERLAY)
                        .setLayeringState(new LayeringStateShard("utm_vehicle_flare_emission",
                                () -> IrisEmissivePass.setDrawing(true), () -> IrisEmissivePass.setDrawing(false)))
                        .setDepthTestState(LEQUAL_DEPTH_TEST).setWriteMaskState(COLOR_WRITE)
                        .createCompositeState(false)));
    }

    public static void draw(InstancingStats nativeStats) {
        if (DRAWS.isEmpty()) return;
        try {
            if (bytes == null) bytes = new ByteBufferBuilder(2048);
            if (buffer == null) buffer = new VertexBuffer(VertexBuffer.Usage.DYNAMIC);
            DRAWS.sort(Comparator.comparingDouble(Draw::z));
            if (IrisCompat.active()) {
                try (var metrics = IrisRenderStats.beginTranslucentDraw(); var scope = IrisDrawScope.flare()) {
                    for (int first = 0, end; first < DRAWS.size(); first = end) {
                        var draw = DRAWS.get(first);
                        end = batchEnd(first, draw);
                        scope.endBatch();
                        IrisCompat.restoreTrackIdentity(draw.identity());
                        upload(first, end);
                        IrisDrawScope.draw(buffer, type(draw.texture()), IDENTITY, draw.projection());
                        if (metrics != null) IrisRenderStats.lightOwned((end - first) * 2, buffer.getFormat().getVertexSize());
                    }
                }
            } else {
                try (var state = new ModelRenderState(false)) {
                    for (int first = 0, end; first < DRAWS.size(); first = end) {
                        var draw = DRAWS.get(first);
                        end = batchEnd(first, draw);
                        state.use(type(draw.texture()), true, true);
                        var shader = RenderSystem.getShader();
                        if (shader == null) continue;
                        upload(first, end);
                        buffer.drawWithShader(IDENTITY, draw.projection(), shader);
                        if (nativeStats != null) nativeStats.translucentDraw((end - first) * 2);
                    }
                }
            }
        } finally { clear(); }
    }

    // Only merge neighbours in back-to-front order. Tint and opacity are per vertex.
    private static int batchEnd(int first, Draw draw) {
        int end = first + 1;
        while (end < DRAWS.size()) {
            var next = DRAWS.get(end);
            if (!draw.texture().equals(next.texture()) || !draw.projection().equals(next.projection())
                    || !Arrays.equals(draw.identity(), next.identity())) break;
            end++;
        }
        return end;
    }

    private static void upload(int first, int end) {
        var mesh = new BufferBuilder(bytes, VertexFormat.Mode.TRIANGLES, DefaultVertexFormat.NEW_ENTITY);
        for (int i = first; i < end; i++) {
            var draw = DRAWS.get(i);
            vertex(mesh, draw, -1, -1, 0, 1); vertex(mesh, draw, 1, -1, 1, 1); vertex(mesh, draw, 1, 1, 1, 0);
            vertex(mesh, draw, -1, -1, 0, 1); vertex(mesh, draw, 1, 1, 1, 0); vertex(mesh, draw, -1, 1, 0, 0);
        }
        buffer.bind();
        buffer.upload(mesh.buildOrThrow());
    }

    private static void vertex(BufferBuilder mesh, Draw draw, int x, int y, float u, float v) {
        mesh.addVertex(draw.x() + x * draw.radius(), draw.y() + y * draw.radius(), draw.z())
                .setColor((draw.color() >>> 16) & 255, (draw.color() >>> 8) & 255, draw.color() & 255, draw.alpha())
                .setUv(u, v).setOverlay(OverlayTexture.NO_OVERLAY).setLight(LightTexture.FULL_BRIGHT).setNormal(0, 0, 1);
    }

    public static void clear() { DRAWS.clear(); }
    public static void release() {
        clear();
        TYPES.clear();
        if (buffer != null) { buffer.close(); buffer = null; }
        if (bytes != null) { bytes.close(); bytes = null; }
    }
}
