/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.model;

import com.unrealtrainmod.client.renderer.RenderBatch;
import com.unrealtrainmod.client.texture.MaterialTexture;
import java.util.IdentityHashMap;
import java.util.Map;
import net.minecraft.resources.ResourceLocation;

/** Render-thread material overrides. All index ranges and GPU geometry remain source-owned. */
public final class VehicleLivery {
    public record Definition(Map<ResourceLocation, ResourceLocation> replacements) {
        public Definition { replacements = Map.copyOf(replacements); }
    }

    public static final VehicleLivery DEFAULT = new VehicleLivery(new Definition(Map.of()));
    private final Map<ResourceLocation, ResourceLocation> replacements;
    private final Map<RenderBatch, RenderBatch> batches = new IdentityHashMap<>();

    public VehicleLivery(Definition definition) {
        this.replacements = definition.replacements();
    }

    public boolean ready() { return ready(false); }

    public boolean ready(boolean preview) {
        if (this == DEFAULT) return true;
        boolean ready = true;
        for (var id : replacements.values()) ready &= MaterialTexture.ready(id, preview);
        return ready;
    }

    public RenderBatch bind(RenderBatch batch) {
        if (this == DEFAULT) return batch;
        var cached = batches.get(batch);
        if (cached != null) return cached;
        var texture = replacements.get(batch.texture());
        var bound = texture == null ? batch : new RenderBatch(batch.mesh(), batch.firstIndex(), batch.indexCount(), texture, batch.category(),
                batch.mode(), batch.doubleSided(), batch.centers(), batch.lightLayer(), batch.opaqueLightCount(),
                batch.materialId(), batch.decal());
        batches.put(batch, bound);
        return bound;
    }
}
