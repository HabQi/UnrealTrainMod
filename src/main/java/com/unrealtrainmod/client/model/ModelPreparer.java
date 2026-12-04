/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.model;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.unrealtrainmod.client.ClientConfig;
import com.unrealtrainmod.model.ModelSource;
import com.unrealtrainmod.vehicle.VehicleAction;
import com.unrealtrainmod.vehicle.VehicleActions;
import com.unrealtrainmod.vehicle.VehicleDefinition;
import com.unrealtrainmod.compat.ir.IrModelComponent;
import com.unrealtrainmod.compat.ir.IrVehicleDefinition;
import com.unrealtrainmod.compat.rtm.RtmRollsign;
import com.unrealtrainmod.vehicle.VehiclePartRole;
import com.unrealtrainmod.client.texture.PreparedTexture;
import com.unrealtrainmod.client.RenderCategory;
import com.unrealtrainmod.client.renderer.RenderBatch;
import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.model.MaterialRenderMode;
import com.unrealtrainmod.model.ModelLightLayer;
import com.unrealtrainmod.model.importer.ModelImporter;
import com.unrealtrainmod.resource.cache.ModelCache;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.resources.ResourceLocation;

/** Prepares vehicle geometry and pixels without registering textures or uploading GPU resources. */
public final class ModelPreparer {
    private static final Logger LOGGER = LoggerFactory.getLogger(ModelPreparer.class);
    /** Base images belong to this reload; PBR descriptions do not decode auxiliary images. */
    public record PreparedReload(Map<ModelSource, PreparedModel> sources,
                                 List<VehicleDefinition> vehicles, Map<ResourceLocation, PreparedTexture> images) {}

    private record ClassifiedSource(List<ModelPart> parts, List<IrModelComponent> irComponents, boolean voxelLod) {}

    private ModelPreparer() {}

    /** Accumulates across objects so each source/material emits one classification summary. */
    private static final class MaterialSummary {
        private final MaterialRenderMode mode;
        private final String reason;
        private final int[] counts = new int[RenderCategory.values().length];
        private int skipped;
        private boolean alphaBlend, reducedAlpha;

        private MaterialSummary(MaterialRenderMode mode, String reason) {
            this.mode = mode;
            this.reason = reason;
        }
    }

    public static PreparedReload prepare(List<VehicleDefinition> definitions) {
        var classified = new LinkedHashMap<ModelSource, ClassifiedSource>();
        var failed = new HashSet<ModelSource>();
        var actions = collectActions(definitions);
        var irDefinitions = new HashMap<ModelSource, Set<IrVehicleDefinition>>();
        var rollsigns = new HashMap<ModelSource, Set<RtmRollsign>>();
        for (var definition : definitions) for (var instance : definition.parts()) {
            if (instance.source().format() == ModelSource.Format.IR_OBJ) {
                irDefinitions.computeIfAbsent(instance.source(), ignored -> new HashSet<>()).add(definition.ir());
            }
            if (definition.rollsign() != null && instance.role() == VehiclePartRole.BODY) {
                rollsigns.computeIfAbsent(instance.source(), ignored -> new LinkedHashSet<>()).add(definition.rollsign());
            }
        }
        try (var cache = new ModelCache("vehicles"); var textures = new TexturePool()) {
            var irPreparer = new IrModelPreparer(cache, textures);
            for (var definition : definitions) {
                for (var instance : definition.parts()) {
                    var source = instance.source();
                    if (!classified.containsKey(source) && !failed.contains(source)) {
                        try {
                            classified.put(source, classifySource(source, textures, cache));
                        } catch (IOException | RuntimeException e) {
                            failed.add(source);
                            LOGGER.error("Unable to load vehicle model {}", source.model(), e);
                        }
                    }
                }
            }
            var regions = TextureAtlas.build(classified.values().stream().map(ClassifiedSource::parts).toList(), textures);
            var prepared = new HashMap<ModelSource, PreparedModel>();
            var iterator = classified.entrySet().iterator();
            while (iterator.hasNext()) {
                var entry = iterator.next();
                try {
                    prepared.put(entry.getKey(), prepareSource(entry.getKey(), entry.getValue().parts(),
                            entry.getValue().irComponents(), entry.getValue().voxelLod(), regions,
                            actions.getOrDefault(entry.getKey(), List.of()),
                            irDefinitions.getOrDefault(entry.getKey(), Set.of()), irPreparer,
                            rollsigns.getOrDefault(entry.getKey(), Set.of()), textures,
                            cache.digest(entry.getKey().model().archive())));
                } catch (RuntimeException e) {
                    LOGGER.error("Unable to prepare vehicle model {}", entry.getKey().model(), e);
                }
                // Release each source's unmerged CUTOUT arrays as soon as its packed geometry is ready.
                iterator.remove();
            }
            var vehicles = definitions.stream().filter(definition -> definition.parts().stream()
                    .allMatch(instance -> prepared.containsKey(instance.source()))).toList();
            return new PreparedReload(Map.copyOf(prepared), vehicles, textures.takeImages(prepared.values(), regions.keySet()));
        }
    }

    /** Keep every instance's action objects, including equal definitions with distinct identities. */
    private static Map<ModelSource, List<VehicleActions>> collectActions(List<VehicleDefinition> definitions) {
        var result = new HashMap<ModelSource, List<VehicleActions>>();
        for (var definition : definitions) {
            for (var instance : definition.parts()) {
                if (instance.actions().isEmpty()) continue;
                result.computeIfAbsent(instance.source(), ignored -> new ArrayList<>()).add(instance.actions());
            }
        }
        return result;
    }

    private static ClassifiedSource classifySource(ModelSource source, TexturePool textures, ModelCache cache) throws IOException {
        var imported = ModelImporter.load(source, cache, ClientConfig.ELIMINATE_CONTACT_FACES.get(),
                ClientConfig.MAX_PACKAGE_TEXTURE_SIZE.get(), textures::isFullyOpaque);
        var mesh = imported.mesh();
        var parts = new ArrayList<ModelPart>();
        var summaries = new LinkedHashMap<String, MaterialSummary>();
        int[] counts = new int[RenderCategory.values().length];
        boolean ir = source.format() == ModelSource.Format.IR_OBJ;
        var alignment = new VehicleVoxelLod.Alignment();
        boolean littleTilesMaterial = false;
        for (var part : mesh.parts()) {
            int index = parts.size();
            var batches = new ArrayList<RenderBatch>();
            boolean measureAlignment = ir && part.visible();
            for (var batch : part.batches()) {
                var material = batch.material();
                if (ir && !littleTilesMaterial) littleTilesMaterial = material.name().startsWith("littletiles_");
                var modes = source.materialRenderModes();
                var mode = modes.getOrDefault(material.name(), modes.get("default"));
                var summary = summaries.computeIfAbsent(material.name(), name -> new MaterialSummary(mode,
                        modes.containsKey(name) ? "materialRenderModes exact match"
                                : mode != null ? "materialRenderModes default" : "legacy RTM alpha rules"));
                var binding = imported.textures().get(material);
                ResourceLocation texture = TextureLoader.WHITE;
                TextureAlpha alpha = TextureAlpha.FULLY_OPAQUE;
                if (binding != null) {
                    if (binding.asset() == null) {
                        texture = textures.missingBase();
                    } else {
                        var shared = textures.load(binding.asset());
                        texture = shared.id();
                        alpha = shared.alpha();
                    }
                }
                boolean alphaBlend = material.alpha() < 1 || (binding != null && binding.alphaBlend());
                summary.alphaBlend |= binding != null && binding.alphaBlend();
                boolean doubleSided = !source.cullFaces() || material.doubleSided();
                var original = batch.mesh();
                if (!summary.reducedAlpha) {
                    for (int color : original.colors()) if ((color >>> 24) < 255) {
                        summary.reducedAlpha = true;
                        break;
                    }
                }
                IntArrayList[] classified = {new IntArrayList(), new IntArrayList(), new IntArrayList()};
                float[] vertices = original.vertices();
                int[] vertexColors = original.colors();
                int[] indices = original.indices();
                for (int i = 0; i < indices.length; i += 3) {
                    int a = indices[i], b = indices[i + 1], c = indices[i + 2];
                    if (measureAlignment) alignment.include(vertices, a, b, c);
                    var category = alpha.classify(vertices, vertexColors, a, b, c, alphaBlend, mode);
                    if (category == null) {
                        summary.skipped++;
                        continue;
                    }
                    summary.counts[category.ordinal()]++;
                    var target = classified[category.ordinal()];
                    target.add(a); target.add(b); target.add(c);
                }
                for (var category : RenderCategory.values()) {
                    var selected = classified[category.ordinal()];
                    if (selected.isEmpty()) continue;
                    counts[category.ordinal()] += selected.size() / 3;
                    // Categories retain the same vertex/color arrays; upload these vertices only once.
                    var selectedMesh = new IndexedMesh(original.vertices(), original.colors(), selected.toIntArray());
                    batches.add(new RenderBatch(selectedMesh, texture, category, mode, doubleSided));
                }
                if (binding != null && binding.lights() != null) {
                    var lightTextures = new EnumMap<ModelLightLayer, TexturePool.Entry>(ModelLightLayer.class);
                    for (var layer : List.of(ModelLightLayer.OFF, ModelLightLayer.HEAD, ModelLightLayer.TAIL)) {
                        var asset = binding.lights().texture(layer);
                        if (asset != null) lightTextures.put(layer, textures.load(asset));
                    }
                    var combined = textures.mergeLights(lightTextures.get(ModelLightLayer.HEAD), lightTextures.get(ModelLightLayer.TAIL));
                    if (combined != null) lightTextures.put(ModelLightLayer.BOTH, combined);
                    int[] emissiveColors = null;
                    var lightMeshes = new ArrayList<IndexedMesh>(4);
                    for (var lightEntry : lightTextures.entrySet()) {
                        var layer = lightEntry.getKey();
                        var lightTexture = lightEntry.getValue();
                        var selected = new IntArrayList();
                        for (int i = 0; i < indices.length; i += 3) {
                            if (lightTexture.alpha().classify(original.vertices(), original.colors(),
                                    indices[i], indices[i + 1], indices[i + 2], true, MaterialRenderMode.TRANSLUCENT) != null) {
                                selected.add(indices[i]); selected.add(indices[i + 1]); selected.add(indices[i + 2]);
                            }
                        }
                        if (selected.isEmpty()) continue;
                        int[] colors = original.colors();
                        if (layer.emissive()) {
                            if (emissiveColors == null) {
                                emissiveColors = colors.clone();
                                for (int i = 0; i < emissiveColors.length; i++) {
                                    emissiveColors[i] = (colors[i] & 0xffffff)
                                            | Math.round((colors[i] >>> 24) * 0.8f) << 24;
                                }
                            }
                            colors = emissiveColors;
                        }
                        int[] lightIndices = selected.toIntArray();
                        IndexedMesh lightMesh = null;
                        // Single/dual-light textures can differ while their static geometry and alpha are identical.
                        for (var candidate : lightMeshes) {
                            if (candidate.colors() == colors && Arrays.equals(candidate.indices(), lightIndices)) {
                                lightMesh = candidate;
                                break;
                            }
                        }
                        if (lightMesh == null) {
                            lightMesh = new IndexedMesh(original.vertices(), colors, lightIndices);
                            lightMeshes.add(lightMesh);
                        }
                        batches.add(RenderBatch.light(lightMesh, lightTexture.id(), doubleSided, layer));
                    }
                }
            }
            parts.add(new ModelPart(index, part.name(), part.visible(), batches));
        }
        summaries.forEach((name, summary) -> LOGGER.info(
                "Model {} material '{}': mode={} ({}); AlphaBlend={}, bakedAlphaBelowOne={}; CUTOUT={}, BLEND={}, MIXED={}, skipped={}",
                source.model(), name, summary.mode == null ? "LEGACY" : summary.mode, summary.reason,
                summary.alphaBlend, summary.reducedAlpha, summary.counts[0], summary.counts[1], summary.counts[2], summary.skipped));
        LOGGER.info("Prepared {} {}: {} parts, {} triangles; CUTOUT={}, BLEND={}, MIXED={}",
                source.format(), source.model(), mesh.parts().size(), mesh.triangleCount(), counts[0], counts[1], counts[2]);
        boolean axial = alignment.meetsThreshold();
        boolean voxelLod = axial || littleTilesMaterial;
        if (ir) {
            String reason = axial ? "axis-aligned" : littleTilesMaterial ? "littletiles-material" : "default";
            LOGGER.info("Vehicle LOD strategy {} mode={} reason={} axisAlignedTriangles={}/{}", source.model(),
                    voxelLod ? "voxel" : "standard", reason, alignment.axialTriangles(), alignment.triangles());
        }
        return new ClassifiedSource(List.copyOf(parts), imported.irComponents(), voxelLod);
    }

    private static PreparedModel prepareSource(ModelSource source, List<ModelPart> parts,
                                               List<IrModelComponent> irComponents, boolean voxelLod,
                                               Map<ResourceLocation, TextureAtlas.Region> regions,
                                               List<VehicleActions> actions, Set<IrVehicleDefinition> irDefinitions,
                                               IrModelPreparer irPreparer, Set<RtmRollsign> rollsigns, TexturePool textures,
                                               String packageDigest) {
        var originalVisible = parts.stream().filter(ModelPart::visible).flatMap(part -> part.batches().stream())
                .filter(batch -> batch.category() == RenderCategory.CUTOUT).toList();
        int beforeAtlas = OpaqueBatchMerger.visibleBatchCount(parts);
        boolean ir = source.format() == ModelSource.Format.IR_OBJ;
        var namedComponents = ir ? IrModelPreparer.componentsByName(irComponents) : Map.<String, IrModelComponent>of();
        var packingOrder = ir ? IrModelPreparer.rigidOrder(parts, namedComponents) : parts;
        var merged = OpaqueBatchMerger.merge(parts, packingOrder, regions, textures, voxelLod);
        var visible = merged.parts().stream().filter(ModelPart::visible).toList();
        var named = new HashMap<String, List<ModelPart>>();
        var allBatches = new ArrayList<RenderBatch>();
        for (var part : merged.parts()) {
            allBatches.addAll(part.batches());
            named.computeIfAbsent(part.name(), ignored -> new ArrayList<>()).add(part);
        }
        // Default ranges alias the same meshes as the per-part ranges; GPU upload deduplicates their storage.
        for (var batch : merged.visibleBatches()) {
            if (batch.category() == RenderCategory.CUTOUT) allBatches.add(batch);
        }
        var partsByName = new HashMap<String, PartSelection>();
        named.forEach((name, matching) -> {
            var selection = PartSelection.groupedInOrder(matching);
            partsByName.put(name, selection);
            allBatches.addAll(selection.batches());
        });
        // Body exclusions depend on names, while node selections retain each action object's identity.
        var actionSets = new LinkedHashSet<Set<String>>();
        for (var action : actions) {
            var names = new HashSet<String>();
            action.collectPartNames(names);
            actionSets.add(Set.copyOf(names));
        }
        var actionNames = new HashSet<String>();
        actionSets.forEach(actionNames::addAll);
        var actionObjects = new HashMap<String, List<ModelPart>>();
        for (var part : merged.parts()) {
            String name = VehicleActions.key(part.name());
            if (actionNames.contains(name)) {
                actionObjects.computeIfAbsent(name, ignored -> new ArrayList<>()).add(part);
            }
        }
        var actionSelections = new IdentityHashMap<VehicleAction, ActionSelection>();
        for (var action : actions) {
            prepareActions(action.leftDoors(), actionObjects, actionSelections, allBatches);
            prepareActions(action.rightDoors(), actionObjects, actionSelections, allBatches);
        }
        // Configured door objects are drawn by the action renderer instead of the static body ranges.
        var visibleSelection = new PartSelection(visible, merged.visibleBatches());
        var bodySelections = new LinkedHashMap<Set<String>, PartSelection>();
        for (var excludedNames : actionSets) {
            var selection = PartSelection.grouped(merged.parts().stream()
                    .filter(ModelPart::visible)
                    .filter(part -> !excludedNames.contains(VehicleActions.key(part.name())))
                    .toList());
            bodySelections.put(excludedNames, selection);
            // Register the extra ranges before GPU upload; they alias the same packed meshes.
            allBatches.addAll(selection.batches());
        }
        var irBindings = ir
                ? irPreparer.prepare(source, merged.parts(), namedComponents, irDefinitions, allBatches)
                : Map.<IrVehicleDefinition, IrModelBinding>of();
        var rollsignFrames = new HashMap<RtmRollsign, List<PreparedModel.RollsignFrame>>();
        for (var sign : rollsigns) {
            try {
                var frames = RtmRollsignPreparer.prepare(sign, textures);
                for (var frame : frames) {
                    allBatches.addAll(frame.lit().batches());
                    allBatches.addAll(frame.fullBright().batches());
                }
                rollsignFrames.put(sign, frames);
            } catch (IOException | RuntimeException exception) {
                LOGGER.warn("Unable to prepare rollsign {} for {}: {}", sign.texture(), source.model(), exception.getMessage());
            }
        }
        var mergedVisible = merged.visibleBatches().stream().filter(batch -> batch.category() == RenderCategory.CUTOUT).toList();
        LOGGER.info("Model {}: visible CUTOUT batches {} -> {}; triangles {} -> {}",
                source.model(), originalVisible.size(), mergedVisible.size(),
                originalVisible.stream().mapToInt(batch -> batch.indexCount() / 3).sum(),
                mergedVisible.stream().mapToInt(batch -> batch.indexCount() / 3).sum());
        LOGGER.info("Model {}: atlas visible CUTOUT batches {} -> {}",
                source.model(), beforeAtlas, mergedVisible.size());
        return new PreparedModel(merged.parts(), visibleSelection, Map.copyOf(bodySelections),
                Collections.unmodifiableMap(actionSelections), Map.copyOf(partsByName), irBindings,
                Map.copyOf(rollsignFrames), List.copyOf(allBatches), merged.tiles(), packageDigest, voxelLod);
    }

    /** Resolve one ordered selection per node; repeated names intentionally retain repeated geometry. */
    private static void prepareActions(List<VehicleAction> actions, Map<String, List<ModelPart>> objects,
                                       Map<VehicleAction, ActionSelection> selections, List<RenderBatch> batches) {
        for (var action : actions) {
            if (selections.containsKey(action)) continue;
            var selected = new ArrayList<ModelPart>();
            var missing = new ArrayList<String>();
            for (String name : action.objects()) {
                var matching = objects.get(VehicleActions.key(name));
                if (matching == null) missing.add(name);
                else selected.addAll(matching);
            }
            var selection = PartSelection.groupedInOrder(selected);
            selections.put(action, new ActionSelection(selection, missing));
            batches.addAll(selection.batches());
            prepareActions(action.children(), objects, selections, batches);
        }
    }
}
