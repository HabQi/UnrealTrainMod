/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.model;

import com.unrealtrainmod.client.GpuModel;
import com.unrealtrainmod.client.renderer.RenderBatch;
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
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Vehicle assembly referencing shared source geometry. */
public final class LoadedModel {
    public enum Detail { FULL, RIGID, REDUCED }
    private final List<Instance> instances;
    private final ModelBounds bounds;
    private final IrVehicleDefinition ir;
    private final VehicleLivery livery;

    public LoadedModel(List<Instance> instances, ModelBounds bounds, IrVehicleDefinition ir, VehicleLivery livery) {
        this.instances = List.copyOf(instances);
        this.bounds = bounds;
        this.ir = ir;
        this.livery = livery;
    }

    public List<Instance> instances() { return instances; }
    public ModelBounds bounds() { return bounds; }
    public IrVehicleDefinition ir() { return ir; }
    public VehicleLivery livery() { return livery; }
    public boolean isIr() { return ir != IrVehicleDefinition.NONE; }

    /** Material selections refer to shared native blocks. A GPU lease starts only on first use. */
    public static class Geometry implements AutoCloseable, GpuModel.Parts {
        private final List<RenderBatch> batches;
        private final VehicleGeometryPool.Layout layout;
        private final List<net.minecraft.resources.ResourceLocation> textures;
        private long texturesFrame = -1, requestFrame = -1;
        private boolean texturesReady, retained, previewRequest, ready;

        Geometry(List<RenderBatch> batches, VehicleGeometryPool.Layout layout) {
            this.batches = List.copyOf(batches);
            this.layout = layout;
            textures = batches.stream().map(RenderBatch::texture).distinct().toList();
        }
        VehicleGeometryPool pool() { return layout.pool(); }
        public List<RenderBatch> batches() { return batches; }
        public boolean resident() {
            for (var block : layout.storage()) if (block.gpu == null) return false;
            return true;
        }
        public boolean uploadFailed() {
            for (var block : layout.storage()) if (block.uploadFailed) return true;
            return false;
        }
        public boolean texturesFailed() {
            for (var texture : textures) if (MaterialTexture.failed(texture)) return true;
            return false;
        }
        public boolean texturesReady() {
            if (texturesFrame != ModelUploads.frame()) {
                texturesFrame = ModelUploads.frame();
                texturesReady = true;
                for (var texture : textures) texturesReady &= MaterialTexture.ready(texture);
            }
            return texturesReady;
        }

        public boolean nativeReady() { return request(false); }
        public boolean previewReady() { return request(true); }

        private boolean request(boolean preview) {
            if (requestFrame == ModelUploads.frame() && (preview || !previewRequest)) return ready;
            requestFrame = ModelUploads.frame();
            previewRequest = preview;
            ready = true;
            for (var block : layout.storage()) {
                if (!retained) block.retain();
                block.request(preview, this instanceof Source);
                ready &= block.gpu != null || block.uploadFailed;
            }
            retained = true;
            return ready;
        }

        @Override public GpuModel.Part part(RenderBatch batch) {
            var range = layout.ranges().get(batch);
            return range == null ? null : range.part();
        }

        @Override public void close() {
            if (!retained) return;
            for (var block : layout.storage()) block.release();
            retained = false;
            requestFrame = -1;
        }
    }

    public static final class Source extends Geometry {
        private record RigidKey(VehiclePartRole role, PartSelection parts) {}
        private final PackageAsset asset;
        private final PreparedModel prepared;
        private final Map<RigidKey, VehicleLod> lods = new HashMap<>();
        private final Map<VehiclePartRole, VehicleScriptLod> scriptLods = new EnumMap<>(VehiclePartRole.class);

        public Source(ModelSource asset, PreparedModel prepared, VehicleGeometryPool.Layout layout,
                      VehicleScriptSnapshot.Capture capture, String modelName) {
            super(prepared.batches(), layout);
            this.asset = asset.model();
            this.prepared = prepared;
            if (asset.rendererPath() != null) {
                var profile = asset.scriptOptions().profile();
                for (var role : List.of(VehiclePartRole.BODY, VehiclePartRole.FRONT_BOGIE)) {
                    if (!profile.capturesLod(role)) continue;
                    var signs = role == VehiclePartRole.BODY ? prepared.rollsigns().values() : List.<List<PreparedModel.RollsignFrame>>of();
                    scriptLods.put(role, new VehicleScriptLod(asset, this, capture, modelName, role, signs));
                }
            }
        }
        public List<ModelPart> parts() { return prepared.parts(); }
        public PartSelection visibleParts() { return prepared.visibleParts(); }
        public Map<Set<String>, PartSelection> bodyParts() { return prepared.bodyParts(); }
        public Map<VehicleAction, ActionSelection> actionSelections() { return prepared.actionSelections(); }
        public Map<String, PartSelection> partsByName() { return prepared.partsByName(); }
        public VehicleScriptModel scriptModel() { return prepared.scriptModel(); }
        public Map<IrVehicleDefinition, IrModelBinding> irBindings() { return prepared.irBindings(); }
        public boolean hasScriptLod() { return !scriptLods.isEmpty(); }
        Map<com.unrealtrainmod.model.IndexedMesh, List<OpaqueBatchMerger.TileRange>> tiles() { return prepared.tiles(); }
        Map<RenderBatch, List<RenderBatch>> rigidLights() { return prepared.rigidLights(); }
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
                var distant = instance.definition.actions().pantographs().isEmpty()
                        ? instance.distantIrParts().stream().map(IrModelPart::selection)
                                .filter(part -> !part.batches().isEmpty()).toList()
                        : prepared.pantographParts();
                return new VehicleLod(this, asset, prepared.packageDigest(), role.name(), groups, tiles(), rollsigns,
                        distant, prepared.voxelLod(), role == VehiclePartRole.BODY);
            });
        }

        public void releaseLodGpu() {
            lods.values().forEach(VehicleLod::releaseGpu);
            scriptLods.values().forEach(VehicleScriptLod::releaseGpu);
        }

        public void cancelScriptLodPreparation() {
            scriptLods.values().forEach(VehicleScriptLod::cancelPreparation);
        }

        @Override public void close() {
            releaseLodGpu();
            super.close();
        }
    }

    public record Instance(Source model, VehicleDefinition.Instance definition, PartSelection visibleParts, PartSelection rigidParts,
                           IrModelBinding irBinding, List<PreparedModel.RollsignFrame> rollsigns, String modelName) {
        public ModelData.Position offset() { return definition.offset(); }
        public boolean hasRenderScript() { return definition.source().rendererPath() != null; }
        public VehicleScriptLod scriptLod() {
            var role = definition.role() == VehiclePartRole.BODY ? VehiclePartRole.BODY : VehiclePartRole.FRONT_BOGIE;
            var script = model.scriptLods.get(role);
            // A single captured body pose would freeze scripted movement and its configured fallback.
            if (script != null && !script.hasPantograph() && !definition.actions().pantographs().isEmpty()) return null;
            return script;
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
