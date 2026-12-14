/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.model;

import com.unrealtrainmod.compat.ir.IrTextureVariant;
import com.unrealtrainmod.compat.rtm.RtmScriptProfiles.VehicleOptions;
import com.unrealtrainmod.resource.PackageAsset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

/** Geometry reference and import/render options, independent of vehicle catalogs. */
public record ModelSource(PackageAsset model, Map<String, ModelTexture> textures,
                          Map<String, MaterialRenderMode> materialRenderModes, boolean smoothing, boolean cullFaces,
                          Format format, float scale, PackageAsset rendererPath, VehicleOptions scriptOptions,
                          List<IrTextureVariant> variants) {
    public static final float MQO_SCALE = 0.01f;
    public enum Format { MQO, IR_OBJ, RTM_BOGIE }

    public static ModelSource ir(PackageAsset model, boolean cullFaces, float scale, List<IrTextureVariant> variants) {
        return new ModelSource(model, Map.of(), Map.of("default", MaterialRenderMode.AUTO), false, cullFaces,
                Format.IR_OBJ, scale, null, VehicleOptions.DEFAULT, variants);
    }

    public ModelSource(PackageAsset model, Map<String, ModelTexture> textures,
                       Map<String, MaterialRenderMode> materialRenderModes, boolean smoothing, boolean cullFaces) {
        this(model, textures, materialRenderModes, smoothing, cullFaces, Format.MQO, MQO_SCALE);
    }

    public ModelSource(PackageAsset model, Map<String, ModelTexture> textures,
                       Map<String, MaterialRenderMode> materialRenderModes, boolean smoothing, boolean cullFaces,
                       Format format, float scale) {
        this(model, textures, materialRenderModes, smoothing, cullFaces, format, scale, null, VehicleOptions.DEFAULT, List.of());
    }

    public ModelSource {
        variants = List.copyOf(variants);
        textures = Map.copyOf(textures);
        materialRenderModes = Map.copyOf(materialRenderModes);
    }

    /** Explicit base and light images, which can be supplied by different RTM packages. */
    public Stream<PackageAsset> textureAssets() {
        return textures.values().stream().flatMap(texture -> {
            var lights = texture.lights();
            return lights == null ? Stream.ofNullable(texture.asset())
                    : Stream.of(texture.asset(), lights.off(), lights.head(), lights.tail()).filter(Objects::nonNull);
        });
    }
}
