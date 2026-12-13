/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.compat.iris;

import com.unrealtrainmod.client.RenderCategory;
import com.unrealtrainmod.client.model.LoadedModel;
import com.unrealtrainmod.client.renderer.RenderBatch;
import com.unrealtrainmod.model.MaterialRenderMode;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.HashMap;
import net.minecraft.resources.ResourceLocation;

/** CPU-only range registration. No model buffers, textures or PBR channels are uploaded here. */
public final class IrisPrewarmer {
    private record Material(ResourceLocation texture, boolean opaque, boolean doubleSided, boolean decal) {}
    private static boolean scheduled;

    private IrisPrewarmer() {}
    public static boolean scheduled() { return scheduled; }

    public static void schedule(Collection<LoadedModel.Source> sources) {
        scheduled = true;
        var batches = Collections.newSetFromMap(new IdentityHashMap<RenderBatch, Boolean>());
        // Register the same ranges the Iris draw sink consumes.
        for (var source : sources) {
            batches.clear();
            batches.addAll(source.visibleParts().irisBatches());
            if (source.hasScriptLod()) {
                for (var selection : source.partsByName().values()) batches.addAll(selection.irisBatches());
            }
            for (var binding : source.irBindings().values()) {
                for (var selection : binding.staticParts().values()) {
                    batches.addAll(selection.irisBatches());
                }
                for (var selection : binding.rigidParts().values()) {
                    batches.addAll(selection.irisBatches());
                }
                for (var parts : binding.rigidLightingParts().values()) for (var part : parts) {
                    batches.addAll(part.selection().irisBatches());
                }
                for (var parts : binding.parts().values()) for (var part : parts) {
                    batches.addAll(part.selection().irisBatches());
                }
            }
            for (var selection : source.bodyParts().values()) {
                batches.addAll(selection.irisBatches());
            }
            for (var action : source.actionSelections().values()) {
                batches.addAll(action.selection().irisBatches());
            }
            for (var part : source.parts()) {
                batches.addAll(part.batches());
            }
            var pools = new HashMap<Material, IrisGeometryCache.Pool>();
            for (var batch : batches) if (batch.category() == RenderCategory.CUTOUT) {
                boolean opaque = batch.mode() == MaterialRenderMode.OPAQUE;
                var material = new Material(batch.texture(), opaque, batch.doubleSided(), batch.decal());
                IrisGeometryCache.registerVehicleOpaque(batch.mesh(), batch.firstIndex(), batch.indexCount(), opaque,
                        pools.computeIfAbsent(material, ignored -> new IrisGeometryCache.Pool()));
            }
        }
    }

    static void clear() { scheduled = false; }
}
