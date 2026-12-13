/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.renderer;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.client.GlStateBackup;

/** Scene-local ordering is authoritative; these types never sort or redirect the current framebuffer. */
public final class ModelRenderTypes extends RenderStateShard {
    private record Key(ResourceLocation texture, boolean doubleSided, boolean blended, boolean opaque, boolean decal) {}
    private static final Map<Key, RenderType> TYPES = new HashMap<>();

    private ModelRenderTypes() { super("train_model", () -> {}, () -> {}); }

    public static RenderType get(ResourceLocation texture, boolean doubleSided, boolean blended, boolean opaque) {
        return get(texture, doubleSided, blended, opaque, false);
    }

    // RenderType owns the offset even when a buffered fallback draws after the original submission.
    public static LayeringStateShard decalLayer(LayeringStateShard base) {
        var previous = new GlStateBackup();
        return new LayeringStateShard("utm_vehicle_decal", () -> {
            base.setupRenderState();
            RenderSystem.backupGlState(previous);
            RenderSystem.polygonOffset(0, -1);
            RenderSystem.enablePolygonOffset();
        }, () -> {
            RenderSystem.polygonOffset(previous.polyOffsetFactor, previous.polyOffsetUnits);
            if (previous.polyOffsetFillEnabled) RenderSystem.enablePolygonOffset();
            else RenderSystem.disablePolygonOffset();
            base.clearRenderState();
        });
    }

    static RenderType get(ResourceLocation texture, boolean doubleSided, boolean blended, boolean opaque, boolean decal) {
        return TYPES.computeIfAbsent(new Key(texture, doubleSided, blended, opaque, decal), key -> RenderType.create(
                "train_model", DefaultVertexFormat.NEW_ENTITY, VertexFormat.Mode.TRIANGLES, 1536, false, false,
                RenderType.CompositeState.builder()
                        .setShaderState(opaque ? RENDERTYPE_ENTITY_SOLID_SHADER
                                : blended ? RENDERTYPE_ENTITY_TRANSLUCENT_SHADER : RENDERTYPE_ENTITY_CUTOUT_SHADER)
                        .setTextureState(new TextureStateShard(texture, false, false))
                        .setTransparencyState(blended ? TRANSLUCENT_TRANSPARENCY : NO_TRANSPARENCY)
                        .setCullState(doubleSided ? NO_CULL : CULL)
                        .setLightmapState(LIGHTMAP).setOverlayState(OVERLAY)
                        .setLayeringState(decal ? decalLayer(NO_LAYERING) : NO_LAYERING)
                        .setWriteMaskState(blended ? COLOR_WRITE : COLOR_DEPTH_WRITE)
                        .createCompositeState(false)));
    }
}
