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
import com.unrealtrainmod.model.ModelSource;
import com.unrealtrainmod.resource.PackageAsset;
import com.unrealtrainmod.vehicle.VehicleAction;
import com.unrealtrainmod.vehicle.VehicleDefinition;
import com.unrealtrainmod.compat.ir.IrVehicleDefinition;
import com.unrealtrainmod.compat.rtm.RtmRollsign;
import com.unrealtrainmod.compat.rtm.script.VehicleScriptSnapshot;
import com.unrealtrainmod.vehicle.VehiclePartRole;
import java.util.HashMap;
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
    private final boolean hasRenderScripts;
    private final boolean e353Pantograph;
    private Reduction reduction;
    private boolean reductionAccepted;

    public LoadedModel(List<Instance> instances, ModelBounds bounds, IrVehicleDefinition ir) {
        this.instances = List.copyOf(instances);
        this.bounds = bounds;
        this.ir = ir;
        hasRenderScripts = this.instances.stream().anyMatch(Instance::hasRenderScript);
        rigidAvailable = this.instances.stream().allMatch(instance -> !instance.hasRenderScript() || instance.scriptLod() != null);
        e353Pantograph = this.instances.stream().anyMatch(instance -> {
            var script = instance.scriptLod();
            return script != null && script.hasPantograph();
        });
        reduction = rigidAvailable ? Reduction.PENDING : Reduction.UNAVAILABLE;
    }

    public List<Instance> instances() { return instances; }
    public ModelBounds bounds() { return bounds; }
    public IrVehicleDefinition ir() { return ir; }
    public boolean isIr() { return ir != IrVehicleDefinition.NONE; }
    public boolean rigidAvailable() { return rigidAvailable; }
    public boolean hasRenderScripts() { return hasRenderScripts; }
    public boolean hasE353Pantograph() { return e353Pantograph; }
    public Reduction reduction() { return reduction; }

    public boolean requestScriptRigid() {
        if (!rigidAvailable) return false;
        boolean ready = true;
        for (var instance : instances) {
            var lod = instance.scriptLod();
            if (lod != null) ready &= lod.request();
        }
        return ready;
    }

    public boolean scriptRigidUnavailable() {
        for (var instance : instances) {
            var script = instance.scriptLod();
            if (script != null && script.unavailable()) return true;
        }
        return false;
    }

    public Reduction requestReduction() {
        if (reduction != Reduction.PENDING) return reduction;
        if (hasRenderScripts && !requestScriptRigid()) {
            if (scriptRigidUnavailable()) reduction = Reduction.UNAVAILABLE;
            return reduction;
        }
        if (!reductionAccepted) {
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
            if (reduced >= original) {
                LoggerFactory.getLogger(LoadedModel.class).info("Vehicle LOD2 {} triangles={}->{} no triangle reduction; using LOD1",
                        instances.getFirst().definition().source().model().entry(), original, reduced);
                return reduction = Reduction.UNAVAILABLE;
            }
            reductionAccepted = true;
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
        public boolean texturesFailed() {
            for (var texture : textures) if (MaterialTexture.failed(texture)) return true;
            return false;
        }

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
        private record RigidKey(VehiclePartRole role, PartSelection parts) {}
        private final PackageAsset asset;
        private final PreparedModel prepared;
        private final Map<RigidKey, VehicleLod> lods = new HashMap<>();
        private final VehicleScriptLod scriptLod;

        public Source(ModelSource asset, PreparedModel prepared, VehicleScriptSnapshot.Capture capture, String modelName) {
            super(prepared.batches());
            this.asset = asset.model();
            this.prepared = prepared;
            var profile = asset.scriptOptions().profile();
            scriptLod = profile.capturesLod() ? new VehicleScriptLod(asset, this, capture, modelName,
                    profile.captureRole() == VehiclePartRole.BODY ? prepared.rollsigns().values() : List.of()) : null;
        }
        public List<ModelPart> parts() { return prepared.parts(); }
        public PartSelection visibleParts() { return prepared.visibleParts(); }
        public Map<Set<String>, PartSelection> bodyParts() { return prepared.bodyParts(); }
        public Map<VehicleAction, ActionSelection> actionSelections() { return prepared.actionSelections(); }
        public Map<String, PartSelection> partsByName() { return prepared.partsByName(); }
        public VehicleScriptModel scriptModel() { return prepared.scriptModel(); }
        public Map<IrVehicleDefinition, IrModelBinding> irBindings() { return prepared.irBindings(); }
        public boolean hasScriptLod() { return scriptLod != null; }
        Map<com.unrealtrainmod.model.IndexedMesh, List<OpaqueBatchMerger.TileRange>> tiles() { return prepared.tiles(); }
        public List<PreparedModel.RollsignFrame> rollsigns(RtmRollsign sign) {
            return sign == null ? List.of() : prepared.rollsigns().getOrDefault(sign, List.of());
        }

        VehicleLod lod(Instance instance) {
            var script = instance.scriptLod();
            if (script != null) return script.reduction(prepared.packageDigest());
            var role = instance.definition.role();
            var rollsigns = role == VehiclePartRole.BODY ? prepared.rollsigns().values() : List.<List<PreparedModel.RollsignFrame>>of();
            var selection = instance.rigidParts();
            return lods.computeIfAbsent(new RigidKey(role, selection), ignored -> {
                var lit = instance.rigidIrParts();
                var groups = lit.isEmpty() ? List.of(VehicleLod.Group.rigid(this, selection, null))
                        : lit.stream().map(part -> VehicleLod.Group.rigid(this, part.selection(), part.lighting())).toList();
                var distant = instance.distantIrParts().stream().map(IrModelPart::selection)
                        .filter(part -> !part.batches().isEmpty()).toList();
                return new VehicleLod(this, asset, prepared.packageDigest(), role.name(), groups, tiles(), rollsigns,
                        distant, prepared.voxelLod());
            });
        }

        public void releaseLodGpu() {
            lods.values().forEach(VehicleLod::releaseGpu);
            if (scriptLod != null) scriptLod.releaseGpu();
        }

        public void cancelScriptLodPreparation() {
            if (scriptLod != null) scriptLod.cancelPreparation();
        }

        @Override public void close() {
            releaseLodGpu();
            super.close();
        }
    }

    public record Instance(Source model, VehicleDefinition.Instance definition, PartSelection visibleParts,
                           IrModelBinding irBinding, List<PreparedModel.RollsignFrame> rollsigns, String modelName) {
        public ModelData.Position offset() { return definition.offset(); }
        private boolean hasRenderScript() { return definition.source().rendererPath() != null; }
        public VehicleScriptLod scriptLod() {
            var lod = model.scriptLod;
            return lod != null && lod.appliesTo(definition.role()) ? lod : null;
        }
        public PartSelection rigidParts() {
            return irBinding == null ? model.visibleParts() : irBinding.rigidParts().get(definition.role());
        }
        public List<IrModelPart> rigidIrParts() {
            return irBinding == null ? List.of() : irBinding.rigidLightingParts().getOrDefault(definition.role(), List.of());
        }
        public List<IrModelPart> distantIrParts() {
            return irBinding == null ? List.of() : irBinding.distantParts().getOrDefault(definition.role(), List.of());
        }
        public VehicleLod lod() { return model.lod(this); }
    }
}
