/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.model;

import com.unrealtrainmod.client.renderer.RenderBatch;
import com.unrealtrainmod.model.ModelMesh;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import org.slf4j.LoggerFactory;

/** Waiting for global atlas placement must not write a second copy of the mesh cache. */
final class VehicleGeometryStaging implements AutoCloseable {
    private static final long RESIDENT_LIMIT = 64L << 20;
    private static final long LABEL_LIMIT = 64L << 20;
    private long residentBytes, labelBytes, largestSource;
    private int residentSources, compactSources, reclassifiedSources;

    sealed interface Entry permits Resident, Compact {}
    record Resident(List<ModelPart> parts) implements Entry {}
    record Compact(List<VehicleBatchPlan> plans) implements Entry {
        List<ModelPart> restore(ModelMesh mesh) {
            var parts = new ArrayList<ModelPart>(mesh.parts().size());
            var iterator = plans.iterator();
            for (var part : mesh.parts()) {
                var batches = new ArrayList<RenderBatch>();
                for (var batch : part.batches()) iterator.next().emit(batch.mesh(), batches);
                parts.add(new ModelPart(parts.size(), part.name(), part.visible(), batches));
            }
            return parts;
        }
    }

    // All stores precede the first restore, so cumulative bytes are the peak waiting arrays.
    Entry store(List<ModelPart> parts, List<VehicleBatchPlan> plans) {
        var arrays = new IdentityHashMap<Object, Boolean>();
        long bytes = 0;
        for (var part : parts) for (var batch : part.batches()) {
            var mesh = batch.mesh();
            if (arrays.put(mesh.vertices(), true) == null) bytes += (long)mesh.vertices().length * Float.BYTES;
            if (arrays.put(mesh.colors(), true) == null) bytes += (long)mesh.colors().length * Integer.BYTES;
            if (arrays.put(mesh.indices(), true) == null) bytes += (long)mesh.indices().length * Integer.BYTES;
            if (arrays.put(batch.centers(), true) == null) bytes += (long)batch.centers().length * Float.BYTES;
        }
        largestSource = Math.max(largestSource, bytes);
        if (bytes <= RESIDENT_LIMIT - residentBytes) {
            residentBytes += bytes;
            residentSources++;
            return new Resident(parts);
        }
        long labels = 0;
        for (var plan : plans) labels += plan.labelBytes();
        if (labels <= LABEL_LIMIT - labelBytes) {
            labelBytes += labels;
            compactSources++;
            return new Compact(plans);
        }
        reclassifiedSources++;
        return null;
    }

    @Override public void close() {
        LoggerFactory.getLogger(VehicleGeometryStaging.class).info(
                "Vehicle geometry staging: residentSources={} residentPeak={}B largestSource={}B compactSources={} "
                        + "labelBytes={}B reclassifiedSources={}",
                residentSources, residentBytes, largestSource, compactSources, labelBytes, reclassifiedSources);
    }
}
