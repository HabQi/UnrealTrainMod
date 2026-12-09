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

/** CPU-only range registration. No model buffers, textures or PBR channels are uploaded here. */
public final class IrisPrewarmer {
    private static boolean scheduled;

    private IrisPrewarmer() {}
    public static boolean scheduled() { return scheduled; }

    public static void schedule(Collection<LoadedModel.Source> sources) {
        scheduled = true;
        var batches = Collections.newSetFromMap(new IdentityHashMap<RenderBatch, Boolean>());
        // Register the same ranges the Iris draw sink consumes.
        for (var source : sources) {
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
        }
        // Register descriptors only. A source's first accepted upload can then include all known ranges once.
        for (var batch : batches) if (batch.category() == RenderCategory.CUTOUT) {
            IrisGeometryCache.registerVehicleOpaque(batch.mesh(), batch.firstIndex(), batch.indexCount(),
                    batch.mode() == MaterialRenderMode.OPAQUE);
        }
    }

    static void clear() { scheduled = false; }
}
