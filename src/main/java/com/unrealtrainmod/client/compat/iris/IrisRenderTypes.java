/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.compat.iris;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.unrealtrainmod.client.renderer.ModelRenderTypes;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.resources.ResourceLocation;

/** Vanilla entity shader suppliers let Iris choose the current view's program. */
public final class IrisRenderTypes extends RenderStateShard {
    private record Key(ResourceLocation texture, boolean doubleSided, boolean translucent, boolean opaque,
                       int temporal, boolean emissive, boolean decal, boolean lamp) {}
    private static final Map<Key, RenderType> TYPES = new HashMap<>();

    private IrisRenderTypes() { super("utm_iris", () -> {}, () -> {}); }

    public static RenderType get(ResourceLocation texture, boolean doubleSided, boolean translucent, boolean opaque) {
        return get(texture, doubleSided, translucent, opaque, 0);
    }

    static RenderType get(ResourceLocation texture, boolean doubleSided, boolean translucent, boolean opaque, int temporal) {
        return get(texture, doubleSided, translucent, opaque, temporal, false);
    }

    static RenderType get(ResourceLocation texture, boolean doubleSided, boolean translucent, boolean opaque,
                          int temporal, boolean emissive) {
        return get(texture, doubleSided, translucent, opaque, temporal, emissive, false);
    }

    static RenderType get(ResourceLocation texture, boolean doubleSided, boolean translucent, boolean opaque,
                          int temporal, boolean emissive, boolean decal) {
        return TYPES.computeIfAbsent(new Key(texture, doubleSided, translucent, opaque, temporal, emissive, decal, false),
                IrisRenderTypes::createType);
    }

    static RenderType lamp(ResourceLocation texture, boolean doubleSided, int temporal, boolean emissive) {
        return TYPES.computeIfAbsent(new Key(texture, doubleSided, true, false, temporal, emissive, false, true),
                IrisRenderTypes::createType);
    }

    private static RenderType createType(Key key) {
        return RenderType.create(
                key.temporal != 0 ? "utm_iris_vehicle_history_" + key.temporal : "utm_iris_entity",
                DefaultVertexFormat.NEW_ENTITY, VertexFormat.Mode.TRIANGLES, 1536, false, false,
                RenderType.CompositeState.builder()
                        .setShaderState(key.emissive ? RENDERTYPE_ENTITY_TRANSLUCENT_EMISSIVE_SHADER
                                : key.opaque ? RENDERTYPE_ENTITY_SOLID_SHADER : key.translucent
                                ? RENDERTYPE_ENTITY_TRANSLUCENT_SHADER : RENDERTYPE_ENTITY_CUTOUT_SHADER)
                        .setTextureState(new TextureStateShard(key.texture, false, false))
                        .setTransparencyState(key.translucent ? TRANSLUCENT_TRANSPARENCY : NO_TRANSPARENCY)
                        .setCullState(key.doubleSided ? NO_CULL : CULL)
                        .setLightmapState(LIGHTMAP).setOverlayState(OVERLAY)
                        .setLayeringState(layer(key.temporal, key.emissive, key.decal, key.lamp))
                        .setDepthTestState(LEQUAL_DEPTH_TEST).setWriteMaskState(COLOR_DEPTH_WRITE)
                        .createCompositeState(false));
    }

    private static LayeringStateShard layer(int temporal, boolean emissive, boolean decal, boolean lamp) {
        var base = temporal != 0 || emissive || lamp ? new LayeringStateShard("utm_vehicle_material",
            () -> {
                IrisVehicleReprojection.setDrawing(temporal);
                IrisEmissivePass.setDrawing(emissive);
                if (lamp) IrisEmissivePass.setLightLayer(true);
            }, () -> {
                if (lamp) IrisEmissivePass.setLightLayer(false);
                IrisEmissivePass.setDrawing(false);
                IrisVehicleReprojection.setDrawing(0);
            }) : NO_LAYERING;
        return decal ? ModelRenderTypes.decalLayer(base) : base;
    }

    public static void clear() { TYPES.clear(); IrisCompat.clearTypes(); }
}
