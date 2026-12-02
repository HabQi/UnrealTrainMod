/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.model;

import com.unrealtrainmod.client.GpuModel;
import com.unrealtrainmod.client.GpuResidency;
import com.unrealtrainmod.client.ModelPreparation;
import com.unrealtrainmod.client.ModelUploads;
import com.unrealtrainmod.client.texture.MaterialTexture;
import com.unrealtrainmod.model.ModelBounds;
import com.unrealtrainmod.model.ModelData;
import com.unrealtrainmod.resource.PackageAsset;
import com.unrealtrainmod.vehicle.VehicleAction;
import com.unrealtrainmod.vehicle.VehicleDefinition;
import com.unrealtrainmod.compat.ir.IrVehicleDefinition;
import com.unrealtrainmod.compat.rtm.RtmRollsign;
import com.unrealtrainmod.vehicle.VehiclePartRole;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.LoggerFactory;

/** Vehicle assembly referencing shared source geometry. */
public final class LoadedModel {
    public enum Detail { FULL, RIGID, REDUCED }
    public enum Reduction { PENDING, READY, UNAVAILABLE }
    private final List<Instance> instances;
    private final ModelBounds bounds;
    private final IrVehicleDefinition ir;
    private final boolean rigidAvailable;
    private Reduction reduction = Reduction.PENDING;
    private boolean enoughReduction;

    public LoadedModel(List<Instance> instances, ModelBounds bounds, IrVehicleDefinition ir) {
        this.instances = List.copyOf(instances);
        this.bounds = bounds;
        this.ir = ir;
        rigidAvailable = instances.stream().noneMatch(instance -> instance.definition().source().rendererPath() != null);
    }

    public List<Instance> instances() { return instances; }
    public ModelBounds bounds() { return bounds; }
    public IrVehicleDefinition ir() { return ir; }
    public boolean rigidAvailable() { return rigidAvailable; }
    public Reduction reduction() { return reduction; }

    public Reduction requestReduction() {
        if (reduction != Reduction.PENDING) return reduction;
        if (!enoughReduction) {
            long original = 0, reduced = 0;
            boolean ready = true;
            for (var instance : instances) {
                var lod = instance.lod();
                lod.request();
                if (lod.unavailable()) return reduction = Reduction.UNAVAILABLE;
                var candidate = lod.candidate();
                if (candidate == null) ready = false;
                else {
                    original += candidate.originalTriangles();
                    reduced += candidate.triangles();
                }
            }
            if (!ready) return Reduction.PENDING;
            enoughReduction = original > 0 && 10 * reduced <= 7 * original;
            if (!enoughReduction) {
                LoggerFactory.getLogger(LoadedModel.class).info("Vehicle LOD2 {} triangles={}->{} below 30% reduction; using LOD1",
                        instances.getFirst().definition().source().model().entry(), original, reduced);
                return reduction = Reduction.UNAVAILABLE;
            }
        }
        boolean ready = true;
        for (var instance : instances) {
            var lod = instance.lod();
            lod.requestGeometry();
            if (lod.unavailable()) return reduction = Reduction.UNAVAILABLE;
            ready &= lod.result() != null;
        }
        return reduction = ready ? Reduction.READY : Reduction.PENDING;
    }

    /** Owns the upload and residency state of one source or one independently renderable LOD. */
    public static class Geometry implements AutoCloseable {
        private final List<com.unrealtrainmod.client.renderer.RenderBatch> batches;
        private GpuModel gpu;
        private boolean uploadFailed;
        private ModelPreparation.Ticket<GpuModel.Prepared> pending;
        private GpuModel.Upload upload;
        private long generation;
        private final List<net.minecraft.resources.ResourceLocation> textures;
        private long texturesFrame = -1;
        private boolean texturesReady;

        Geometry(List<com.unrealtrainmod.client.renderer.RenderBatch> batches) {
            this.batches = List.copyOf(batches);
            textures = batches.stream().map(com.unrealtrainmod.client.renderer.RenderBatch::texture).distinct().toList();
        }
        public List<com.unrealtrainmod.client.renderer.RenderBatch> batches() { return batches; }
        public boolean resident() { return gpu != null || batches.isEmpty(); }
        public boolean uploadFailed() { return uploadFailed; }

        public boolean texturesReady() {
            if (texturesFrame != ModelUploads.frame()) {
                texturesFrame = ModelUploads.frame(); texturesReady = true;
                for (var texture : textures) texturesReady &= MaterialTexture.ready(texture);
            }
            return texturesReady;
        }

        public boolean nativeReady() {
            gpu();
            return resident() || uploadFailed;
        }

        /** Native world/preview submission requests storage; Iris world rendering never calls this. */
        public GpuModel gpu() {
            if (gpu == null && !uploadFailed && !batches.isEmpty()) {
                if (pending == null) {
                    pending = ModelPreparation.geometry(() -> GpuModel.prepare(batches),
                            GpuModel.Prepared::byteSize, GpuModel.Prepared::close);
                    if (pending != null) {
                        long version = generation;
                        ModelUploads.enqueue(() -> {
                            if (version != generation) return true;
                            if (!pending.ready()) return false;
                            try {
                                if (upload == null) upload = new GpuModel.Upload(pending.value());
                                if (!upload.step()) return false;
                                ModelUploads.commit(() -> {
                                    if (version != generation) return;
                                    gpu = upload.finish(); upload.close(); upload = null;
                                    pending.close(); pending = null;
                                    GpuResidency.uploaded(this, GpuResidency.Kind.NATIVE_GEOMETRY, gpu.byteSize(), this::releaseStorage);
                                });
                            } catch (RuntimeException exception) {
                                if (upload != null) { upload.close(); upload = null; }
                                pending.close(); pending = null;
                                uploadFailed = true;
                                LoggerFactory.getLogger(Source.class).warn("Cannot upload native vehicle geometry; keeping buffered submission", exception);
                            }
                            return true;
                        });
                    }
                }
            }
            GpuResidency.used(this);
            return gpu;
        }

        @Override public void close() { releaseStorage(); }

        private void releaseStorage() {
            generation++;
            if (upload != null) { upload.close(); upload = null; }
            if (pending != null) { pending.close(); pending = null; }
            GpuResidency.released(this);
            if (gpu != null) { gpu.close(); gpu = null; }
        }
    }

    public static final class Source extends Geometry {
        private final PackageAsset asset;
        private final PreparedModel prepared;
        private final Map<VehiclePartRole, VehicleLod> lods = new EnumMap<>(VehiclePartRole.class);

        public Source(PackageAsset asset, PreparedModel prepared) {
            super(prepared.batches());
            this.asset = asset;
            this.prepared = prepared;
        }
        public List<ModelPart> parts() { return prepared.parts(); }
        public PartSelection visibleParts() { return prepared.visibleParts(); }
        public Map<Set<String>, PartSelection> bodyParts() { return prepared.bodyParts(); }
        public Map<VehicleAction, ActionSelection> actionSelections() { return prepared.actionSelections(); }
        public Map<String, PartSelection> partsByName() { return prepared.partsByName(); }
        public Map<IrVehicleDefinition, IrModelBinding> irBindings() { return prepared.irBindings(); }
        public List<PreparedModel.RollsignFrame> rollsigns(RtmRollsign sign) {
            return sign == null ? List.of() : prepared.rollsigns().getOrDefault(sign, List.of());
        }

        VehicleLod lod(VehiclePartRole role, PartSelection selection) {
            return lods.computeIfAbsent(role, ignored -> new VehicleLod(asset, prepared.packageDigest(), role,
                    selection, prepared.tiles(), role == VehiclePartRole.BODY ? prepared.rollsigns().values() : List.of()));
        }

        public void releaseLodGpu() { lods.values().forEach(VehicleLod::releaseGpu); }

        @Override public void close() {
            releaseLodGpu();
            super.close();
        }
    }

    public record Instance(Source model, VehicleDefinition.Instance definition, PartSelection visibleParts,
                           IrModelBinding irBinding, List<PreparedModel.RollsignFrame> rollsigns) {
        public ModelData.Position offset() { return definition.offset(); }
        public PartSelection rigidParts() {
            return irBinding == null ? model.visibleParts() : irBinding.rigidParts().get(definition.role());
        }
        public VehicleLod lod() { return model.lod(definition.role(), rigidParts()); }
    }
}
