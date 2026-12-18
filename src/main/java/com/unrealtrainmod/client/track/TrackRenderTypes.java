/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.track;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.unrealtrainmod.client.StaticModelShader;
import com.unrealtrainmod.client.renderer.instancing.InstancedModelShader;
import com.mojang.blaze3d.vertex.VertexFormat;
import java.util.OptionalDouble;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;

final class TrackRenderTypes extends RenderStateShard {
    private record TextureKey(ResourceLocation texture, boolean doubleSided) {}
    private static final Map<TextureKey, RenderType> TEXTURED = new HashMap<>();
    private static final Map<TextureKey, RenderType> RAIL_INSTANCES = new HashMap<>();
    private record PartKey(ResourceLocation texture, boolean doubleSided, boolean instanced) {}
    private static final Map<PartKey, RenderType> PARTS = new HashMap<>();

    static RenderType part(ResourceLocation texture, boolean doubleSided, boolean instanced) {
        return PARTS.computeIfAbsent(new PartKey(texture, doubleSided, instanced), key -> RenderType.create(
                "utm_rail_part", StaticModelShader.FORMAT, VertexFormat.Mode.TRIANGLES,
                1536, false, false, RenderType.CompositeState.builder()
                        .setShaderState(new ShaderStateShard(() -> instanced
                                ? InstancedModelShader.state().shader()
                                : StaticModelShader.state().shader()))
                        .setTextureState(new TextureStateShard(texture, false, false))
                        .setTransparencyState(NO_TRANSPARENCY).setDepthTestState(LEQUAL_DEPTH_TEST)
                        .setWriteMaskState(COLOR_DEPTH_WRITE).setCullState(doubleSided ? NO_CULL : CULL)
                        .setLightmapState(LIGHTMAP).setOverlayState(OVERLAY).createCompositeState(false)));
    }

    static RenderType textured(ResourceLocation texture, boolean doubleSided) {
        return textured(texture, doubleSided, false);
    }

    static RenderType textured(ResourceLocation texture, boolean doubleSided, boolean instances) {
        return (instances ? RAIL_INSTANCES : TEXTURED).computeIfAbsent(new TextureKey(texture, doubleSided), key -> RenderType.create(
                instances ? "utm_rail_instances" : "utm_rail_model", instances ? StaticModelShader.FORMAT : DefaultVertexFormat.NEW_ENTITY,
                VertexFormat.Mode.TRIANGLES, 1536, false, false, RenderType.CompositeState.builder()
                        .setShaderState(instances ? new ShaderStateShard(RailInstanceShader::shader)
                                : new ShaderStateShard(RailInstanceShader::staticShader))
                        .setTextureState(new TextureStateShard(texture, false, false))
                        .setTransparencyState(NO_TRANSPARENCY).setDepthTestState(LEQUAL_DEPTH_TEST)
                        .setWriteMaskState(COLOR_DEPTH_WRITE).setCullState(doubleSided ? NO_CULL : CULL)
                        .setLightmapState(LIGHTMAP).setOverlayState(OVERLAY).createCompositeState(false)));
    }

    static void clearTextures() { TEXTURED.clear(); RAIL_INSTANCES.clear(); PARTS.clear(); }
    static final RenderType MORPH = RenderType.create("utm_turnout_leaf", TrackMorphShader.FORMAT,
            VertexFormat.Mode.QUADS, 1536, false, false, RenderType.CompositeState.builder()
                    .setShaderState(new ShaderStateShard(TrackMorphShader::shader)).setLightmapState(LIGHTMAP)
                    .setTransparencyState(NO_TRANSPARENCY).setDepthTestState(LEQUAL_DEPTH_TEST)
                    .setWriteMaskState(COLOR_DEPTH_WRITE).setCullState(CULL).createCompositeState(false));
    static final RenderType OPAQUE = RenderType.create("utm_track", DefaultVertexFormat.POSITION_COLOR_LIGHTMAP,
            VertexFormat.Mode.QUADS, 1536, false, false, RenderType.CompositeState.builder()
                    // This vanilla shader consumes packed block/sky UV2 and needs no surface texture or normals.
                    .setShaderState(RENDERTYPE_TEXT_BACKGROUND_SHADER)
                    .setLightmapState(LIGHTMAP)
                    .setTransparencyState(NO_TRANSPARENCY)
                    .setDepthTestState(LEQUAL_DEPTH_TEST)
                    .setWriteMaskState(COLOR_DEPTH_WRITE)
                    .setCullState(CULL).createCompositeState(false));

    // Use the main world target in Fabulous graphics too; the later item target is cleared by vanilla.
    static final RenderType PREVIEW = previewLines("utm_track_preview", 2);
    static final RenderType HANDLES = previewLines("utm_track_handles", 3);

    private static RenderType previewLines(String name, double width) {
        return RenderType.create(name, DefaultVertexFormat.POSITION_COLOR_NORMAL,
                VertexFormat.Mode.LINES, 4096, false, false, RenderType.CompositeState.builder()
                        .setShaderState(RENDERTYPE_LINES_SHADER)
                        .setLineState(new LineStateShard(OptionalDouble.of(width)))
                        .setTransparencyState(NO_TRANSPARENCY)
                        .setDepthTestState(LEQUAL_DEPTH_TEST)
                        .setWriteMaskState(COLOR_WRITE)
                        .setCullState(NO_CULL).createCompositeState(false));
    }

    private TrackRenderTypes() { super("utm_track", () -> {}, () -> {}); }
}
