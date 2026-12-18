/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.model;

import com.unrealtrainmod.client.GpuMemory;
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
import com.unrealtrainmod.client.texture.PbrSource;
import com.unrealtrainmod.client.texture.PreparedTexture;
import com.unrealtrainmod.client.RenderCategory;
import com.unrealtrainmod.client.renderer.RenderBatch;
import com.unrealtrainmod.model.MaterialRenderMode;
import com.unrealtrainmod.model.ModelLightLayer;
import com.unrealtrainmod.model.importer.ModelImporter;
import com.unrealtrainmod.resource.PackageAsset;
import com.unrealtrainmod.resource.cache.ModelCache;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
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
import java.util.concurrent.CancellationException;
import net.minecraft.resources.ResourceLocation;

/** Prepares vehicle geometry and pixels without registering textures or uploading GPU resources. */
public final class ModelPreparer {
    private static final Logger LOGGER = LoggerFactory.getLogger(ModelPreparer.class);
    /** Only immutable CPU data survives a reload. Recipes never hold decoded native pixels. */
    public record Snapshot(Map<ModelSource, PreparedModel> sources, Map<ModelSource, Map<String, VehicleLivery.Definition>> liveries,
                           List<VehicleDefinition> vehicles, Map<ResourceLocation, PreparedTexture> recipes,
                           Map<Path, String> digests, GeometryOptions options, VehicleGeometryPool.Index index) {
        boolean matches(List<VehicleDefinition> definitions, GeometryOptions current, ModelCache cache) {
            // Action selections use identity, so an equal but newly scanned catalog must be rebuilt.
            if (vehicles != definitions || !options.equals(current)) return false;
            for (var entry : digests.entrySet()) {
                checkCancelled();
                if (!entry.getValue().equals(cache.digest(entry.getKey()))) return false;
            }
            return true;
        }
    }

    public record PreparedReload(Snapshot cpu, Map<ResourceLocation, PreparedTexture> images,
                                 VehicleGeometryPool geometry, Map<ModelSource, VehicleGeometryPool.Layout> layouts) {}

    private record ClassifiedSource(List<ModelPart> parts, List<IrModelComponent> irComponents, List<String> materialNames,
                                    boolean voxelLod, Map<ResourceLocation, Set<TexturePool.Entry>> alternatives) {}
    private record PendingSource(VehicleGeometryStaging.Entry geometry, List<IrModelComponent> irComponents,
                                 List<String> materialNames, boolean voxelLod,
                                 Map<ResourceLocation, Set<TexturePool.Entry>> alternatives) {}
    public record GeometryOptions(boolean eliminateContacts, int maxTextureSize, boolean decals) {}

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

    public static PreparedReload prepare(List<VehicleDefinition> definitions, Snapshot previous) {
        var options = new GeometryOptions(ClientConfig.ELIMINATE_CONTACT_FACES.get(), GpuMemory.textureSize(),
                ClientConfig.VEHICLE_DECAL_OFFSET.get());
        try (var cache = ModelCache.vehicles()) {
            if (previous != null && previous.matches(definitions, options, cache)) {
                var geometry = previous.index().newPool();
                var layouts = new HashMap<ModelSource, VehicleGeometryPool.Layout>();
                previous.sources().forEach((source, model) -> {
                    checkCancelled();
                    layouts.put(source, geometry.restore(model.batches()));
                });
                geometry.log();
                LOGGER.info("Vehicle CPU reload: reusedSources={} rebuiltSources=0 textureRecipes={} verifiedPackages={}",
                        layouts.size(), previous.recipes().size(), previous.digests().size());
                return new PreparedReload(previous, recipes(previous.recipes()), geometry, layouts);
            }
            return rebuild(definitions, options, cache, previous);
        }
    }

    private static Map<ResourceLocation, PreparedTexture> recipes(Map<ResourceLocation, PreparedTexture> images) {
        var pbr = new PbrSource.PackageReload();
        var recipes = new LinkedHashMap<ResourceLocation, PreparedTexture>();
        images.forEach((id, texture) -> recipes.put(id, new PreparedTexture(null, pbr.copy(texture.pbr()), texture.source())));
        return Collections.unmodifiableMap(recipes);
    }

    private static PreparedReload rebuild(List<VehicleDefinition> definitions, GeometryOptions options, ModelCache cache,
                                          Snapshot previous) {
        var pending = new LinkedHashMap<ModelSource, PendingSource>();
        var failed = new HashSet<ModelSource>();
        var actions = collectActions(definitions);
        boolean decals = options.decals();
        var bodies = new HashSet<ModelSource>();
        var otherRoles = new HashSet<ModelSource>();
        var irDefinitions = new HashMap<ModelSource, Set<IrVehicleDefinition>>();
        var rollsigns = new HashMap<ModelSource, Set<RtmRollsign>>();
        for (var definition : definitions) for (var instance : definition.parts()) {
            if (decals && instance.source().format() == ModelSource.Format.MQO && instance.source().rendererPath() == null) {
                (instance.role() == VehiclePartRole.BODY ? bodies : otherRoles).add(instance.source());
            }
            if (instance.source().format() == ModelSource.Format.IR_OBJ) {
                irDefinitions.computeIfAbsent(instance.source(), ignored -> new HashSet<>()).add(definition.ir());
            }
            if (definition.rollsign() != null && instance.role() == VehiclePartRole.BODY) {
                rollsigns.computeIfAbsent(instance.source(), ignored -> new LinkedHashSet<>()).add(definition.rollsign());
            }
        }
        LOGGER.info("Vehicle decal offset enabled={}", decals);
        try (var atlasCache = new ModelCache("vehicle atlas");
             var textures = new TexturePool(options.maxTextureSize(), cache);
             var staging = new VehicleGeometryStaging()) {
            var irPreparer = new IrModelPreparer(cache, textures);
            var atlas = new TextureAtlas();
            for (var source : irDefinitions.keySet()) for (var variant : source.variants()) {
                textures.reserveLiverySlots(variant.replacements().keySet());
            }
            int atlasHits = 0;
            for (var definition : definitions) {
                for (var instance : definition.parts()) {
                    checkCancelled();
                    var source = instance.source();
                    if (!pending.containsKey(source) && !failed.contains(source)) {
                        try {
                            var staged = planAtlasSource(source, options, atlas, textures, cache, atlasCache, staging);
                            pending.put(source, staged);
                            if (staged == null) atlasHits++;
                        } catch (CancellationException exception) {
                            throw exception;
                        } catch (IOException | RuntimeException e) {
                            checkCancelled();
                            failed.add(source);
                            LOGGER.error("Unable to load vehicle model {}", source.model(), e);
                        }
                    }
                }
            }
            checkCancelled();
            // Swappable materials keep their own texture coordinates, including on an atlas cache hit.
            textures.excludeLiverySlots(atlas);
            var regions = atlas.build(textures, options.maxTextureSize());
            LOGGER.info("Vehicle atlas inputs: reusedSources={} rebuiltSources={}", atlasHits, pending.size() - atlasHits);
            var prepared = new LinkedHashMap<ModelSource, PreparedModel>();
            var merger = new OpaqueBatchMerger(previous == null ? Map.of() : previous.sources());
            var layouts = new HashMap<ModelSource, VehicleGeometryPool.Layout>();
            var geometry = new VehicleGeometryPool();
            var iterator = pending.entrySet().iterator();
            while (iterator.hasNext()) {
                checkCancelled();
                var entry = iterator.next();
                var source = entry.getKey();
                var staged = entry.getValue();
                iterator.remove();
                try {
                    var classified = restoreSource(source, staged, textures, cache, options);
                    boolean detectDecals = decals && source.cullFaces() && !classified.voxelLod()
                            && (source.format() == ModelSource.Format.IR_OBJ || bodies.contains(source) && !otherRoles.contains(source));
                    var model = prepareSource(merger, source, classified, regions, actions.getOrDefault(source, List.of()), detectDecals,
                            irDefinitions.getOrDefault(source, Set.of()), irPreparer,
                            rollsigns.getOrDefault(source, Set.of()), textures, cache.digest(source.model().archive()));
                    layouts.put(source, geometry.prepare(model.batches(), false));
                    prepared.put(source, model);
                } catch (CancellationException exception) {
                    throw exception;
                } catch (IOException | RuntimeException e) {
                    checkCancelled();
                    LOGGER.error("Unable to prepare vehicle model {}", source.model(), e);
                }
            }
            checkCancelled();
            var vehicles = definitions.stream().filter(definition -> definition.parts().stream()
                    .allMatch(instance -> prepared.containsKey(instance.source()))).toList();
            if (vehicles.stream().anyMatch(v -> v.rtmControls() != null && !v.rtmControls().forwardLights().isEmpty()))
                textures.registerRtmFlare();
            geometry.log();
            merger.log();
            boolean complete = vehicles.size() == definitions.size();
            var digests = complete && !textures.incomplete ? cache.packageDigests() : Map.<Path, String>of();
            var images = textures.usedImages(prepared.values(), regions.keySet());
            var recipes = digests.isEmpty() ? Map.<ResourceLocation, PreparedTexture>of() : recipes(images);
            var cpu = new Snapshot(Collections.unmodifiableMap(prepared), textures.liveries(), complete ? definitions : vehicles,
                    recipes, digests, options, digests.isEmpty() ? null : geometry.index());
            LOGGER.info("Vehicle CPU reload: reusedSources=0 rebuiltSources={} textureRecipes={} verifiedPackages={}",
                    prepared.size(), recipes.size(), digests.size());
            return new PreparedReload(cpu, textures.takeImages(), geometry, layouts);
        }
    }

    private static void checkCancelled() {
        if (Thread.currentThread().isInterrupted()) throw new CancellationException("Vehicle preparation interrupted");
    }

    /** A null pending source has already contributed its cached atlas inputs. */
    private static PendingSource planAtlasSource(ModelSource source, GeometryOptions options, TextureAtlas atlas,
                                                 TexturePool textures, ModelCache cache, ModelCache atlasCache,
                                                 VehicleGeometryStaging staging) throws IOException {
        var staged = new PendingSource[1];
        var model = source.model();
        var key = VehicleAtlasInputs.options(source, options.eliminateContacts(), options.maxTextureSize(), cache);
        var digest = key == null ? null : cache.digest(model.archive());
        atlasCache.load(model, digest, VehicleAtlasInputs.KIND, key, VehicleAtlasInputs.CODEC, () -> {
            checkCancelled();
            var recorder = new VehicleAtlasInputs.Recorder(source);
            var plans = new ArrayList<VehicleBatchPlan>();
            var classified = classifySource(source, textures, cache, options, recorder, plans);
            var summary = recorder.finish(classified.parts(), textures);
            summary.apply(source, textures, atlas);
            staged[0] = new PendingSource(staging.store(classified.parts(), plans), classified.irComponents(),
                    classified.materialNames(), classified.voxelLod(), classified.alternatives());
            return summary;
        }, inputs -> inputs.apply(source, textures, atlas));
        return staged[0];
    }

    private static ClassifiedSource restoreSource(ModelSource source, PendingSource pending,
                                                   TexturePool textures, ModelCache cache, GeometryOptions options) throws IOException {
        if (pending == null || pending.geometry() == null) {
            return classifySource(source, textures, cache, options, null, null);
        }
        var parts = switch (pending.geometry()) {
            case VehicleGeometryStaging.Resident resident -> resident.parts();
            case VehicleGeometryStaging.Compact compact -> {
                var imported = ModelImporter.load(source, cache, options.eliminateContacts(), textures.analysis,
                        asset -> textures.load(asset).alphaMask() == TextureAlpha.OPAQUE);
                yield compact.restore(imported.mesh());
            }
        };
        return new ClassifiedSource(parts, pending.irComponents(), pending.materialNames(), pending.voxelLod(), pending.alternatives());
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

    private static TexturePool.Entry loadTexture(PackageAsset asset, TexturePool textures, VehicleAtlasInputs.Recorder recorder)
            throws IOException {
        var texture = textures.load(asset);
        if (recorder != null) recorder.loaded(asset, texture);
        return texture;
    }

    private static ClassifiedSource classifySource(ModelSource source, TexturePool textures, ModelCache cache,
                                                     GeometryOptions options, VehicleAtlasInputs.Recorder recorder,
                                                     List<VehicleBatchPlan> plans) throws IOException {
        var imported = ModelImporter.load(source, cache, options.eliminateContacts(), textures.analysis,
                asset -> loadTexture(asset, textures, recorder).alphaMask() == TextureAlpha.OPAQUE);
        var mesh = imported.mesh();
        var alternatives = textures.prepareLiveries(source, imported.textures().values());
        var parts = new ArrayList<ModelPart>();
        var summaries = new LinkedHashMap<String, MaterialSummary>();
        int[] counts = new int[RenderCategory.values().length];
        boolean ir = source.format() == ModelSource.Format.IR_OBJ;
        boolean scripted = source.rendererPath() != null;
        var alignment = new VehicleVoxelLod.Alignment();
        for (var part : mesh.parts()) {
            int index = parts.size();
            var batches = new ArrayList<RenderBatch>();
            boolean measureAlignment = ir && part.visible();
            for (var batch : part.batches()) {
                var material = batch.material();
                int materialId = scripted ? batch.materialIndex() : -1;
                var modes = source.materialRenderModes();
                var mode = modes.getOrDefault(material.name(), modes.get("default"));
                var summary = summaries.computeIfAbsent(material.name(), name -> new MaterialSummary(mode,
                        modes.containsKey(name) ? "materialRenderModes exact match"
                                : mode != null ? "materialRenderModes default" : "legacy RTM alpha rules"));
                var binding = imported.textures().get(material);
                ResourceLocation texture = TextureLoader.WHITE;
                TexturePool.Entry baseTexture = null;
                if (binding != null) {
                    if (binding.asset() == null) {
                        texture = textures.missingBase();
                    } else {
                        baseTexture = loadTexture(binding.asset(), textures, recorder);
                        texture = baseTexture.id();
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
                boolean needsAlpha = mode != MaterialRenderMode.OPAQUE && (mode != null || alphaBlend || summary.reducedAlpha);
                var alpha = baseTexture != null && needsAlpha ? textures.alpha(baseTexture) : TextureAlpha.FULLY_OPAQUE;
                var extra = alternatives.get(texture);
                List<TextureAlpha> variants = extra == null ? List.of() : new ArrayList<>(extra.size());
                if (extra != null) for (var entry : extra) variants.add(textures.alpha(entry));
                float[] vertices = original.vertices();
                int[] vertexColors = original.colors();
                int[] indices = original.indices();
                var classified = new VehicleBatchPlan.Triangles(indices.length / 3);
                var lights = binding == null ? null : binding.lights();
                var opaqueBacking = lights == null ? null : new BitSet(indices.length / 3);
                var mixedBacking = lights != null && baseTexture != null ? new BitSet() : null;
                for (int i = 0; i < indices.length; i += 3) {
                    int a = indices[i], b = indices[i + 1], c = indices[i + 2];
                    if (measureAlignment) alignment.include(vertices, a, b, c);
                    var category = alpha.classify(vertices, vertexColors, a, b, c, alphaBlend, mode);
                    // Keep decals that are transparent in the default livery but visible in another.
                    for (int layer = 0; layer < variants.size() && category != RenderCategory.MIXED; layer++) {
                        var other = variants.get(layer).classify(vertices, vertexColors, a, b, c, alphaBlend, mode);
                        if (category == null) category = other;
                        else if (other != null && other != category) category = RenderCategory.MIXED;
                    }
                    classified.add(i / 3, category == null ? 0 : category.ordinal() + 1);
                    if (category == null) {
                        summary.skipped++;
                        continue;
                    }
                    if (opaqueBacking != null && category == RenderCategory.CUTOUT) opaqueBacking.set(i / 3);
                    if (mixedBacking != null && category == RenderCategory.MIXED
                            && ((vertexColors[a] & vertexColors[b] & vertexColors[c]) >>> 24) == 255) {
                        mixedBacking.set(i / 3);
                    }
                    summary.counts[category.ordinal()]++;
                    counts[category.ordinal()]++;
                }
                List<VehicleBatchPlan.Light> layers = lights == null ? List.of() : new ArrayList<>(4);
                if (lights != null) {
                    var lightTextures = new EnumMap<ModelLightLayer, TexturePool.Entry>(ModelLightLayer.class);
                    for (var layer : List.of(ModelLightLayer.OFF, ModelLightLayer.HEAD, ModelLightLayer.TAIL)) {
                        var asset = lights.texture(layer);
                        if (asset != null) lightTextures.put(layer, loadTexture(asset, textures, recorder));
                    }
                    var combined = textures.mergeLights(lightTextures.get(ModelLightLayer.HEAD), lightTextures.get(ModelLightLayer.TAIL));
                    if (combined != null) lightTextures.put(ModelLightLayer.BOTH, combined);
                    for (var lightEntry : lightTextures.entrySet()) {
                        var layer = lightEntry.getKey();
                        var lightTexture = lightEntry.getValue();
                        boolean emissive = layer.emissive();
                        var lightAlpha = textures.alpha(lightTexture, emissive);
                        var lightBacking = emissive && mixedBacking != null && !mixedBacking.isEmpty()
                                ? textures.lightBacking(baseTexture, lightTexture) : null;
                        var selected = new VehicleBatchPlan.Triangles(indices.length / 3);
                        for (int i = 0; i < indices.length; i += 3) {
                            int label = 0;
                            if (lightAlpha.lightMayContribute(vertices, vertexColors, indices[i], indices[i + 1], indices[i + 2])) {
                                // This light pass has opaqueBacking; lightBacking also requires mixedBacking.
                                @SuppressWarnings("null")
                                boolean onOpaque = emissive && (opaqueBacking.get(i / 3)
                                        || lightBacking != null && mixedBacking.get(i / 3)
                                        && lightBacking.lightHasOpaqueBacking(vertices, indices[i], indices[i + 1], indices[i + 2]));
                                label = onOpaque ? 1 : 2;
                            }
                            selected.add(i / 3, label);
                        }
                        if (selected.count(1) + selected.count(2) > 0) {
                            layers.add(new VehicleBatchPlan.Light(lightTexture.id(), layer, selected));
                        }
                    }
                }
                var plan = new VehicleBatchPlan(texture, mode, doubleSided, materialId, classified, layers);
                plan.emit(original, batches);
                if (plans != null) plans.add(plan);
            }
            parts.add(new ModelPart(index, part.name(), part.visible(), batches));
        }
        summaries.forEach((name, summary) -> LOGGER.info(
                "Model {} material '{}': mode={} ({}); AlphaBlend={}, bakedAlphaBelowOne={}; CUTOUT={}, BLEND={}, MIXED={}, skipped={}",
                source.model(), name, summary.mode == null ? "LEGACY" : summary.mode, summary.reason,
                summary.alphaBlend, summary.reducedAlpha, summary.counts[0], summary.counts[1], summary.counts[2], summary.skipped));
        LOGGER.info("Prepared {} {}: {} parts, {} triangles; CUTOUT={}, BLEND={}, MIXED={}",
                source.format(), source.model(), mesh.parts().size(), mesh.triangleCount(), counts[0], counts[1], counts[2]);
        // The voxel reducer bakes the original paint into vertex colors.
        boolean voxelLod = ir && alternatives.isEmpty() && alignment.meetsThreshold();
        if (ir) {
            LOGGER.info("Vehicle LOD strategy {} mode={} reason={} axisAlignedTriangles={}/{}", source.model(),
                    voxelLod ? "voxel" : "standard", voxelLod ? "axis-aligned" : "default",
                    alignment.axialTriangles(), alignment.triangles());
        }
        return new ClassifiedSource(List.copyOf(parts), imported.irComponents(),
                scripted ? imported.materialNames() : List.of(), voxelLod, options.decals() ? alternatives : Map.of());
    }

    private static PreparedModel prepareSource(OpaqueBatchMerger merger, ModelSource source, ClassifiedSource classified,
                                               Map<ResourceLocation, TextureAtlas.Region> regions,
                                               List<VehicleActions> actions, boolean detectDecals, Set<IrVehicleDefinition> irDefinitions,
                                               IrModelPreparer irPreparer, Set<RtmRollsign> rollsigns, TexturePool textures,
                                               String packageDigest) throws IOException {
        var parts = classified.parts();
        var irComponents = classified.irComponents();
        boolean voxelLod = classified.voxelLod();
        // Body exclusions depend on names, while node selections retain each action object's identity.
        var actionSets = new LinkedHashSet<Set<String>>();
        for (var action : actions) {
            actionSets.add(action.partNames(true));
            if (!action.pantographs().isEmpty()) actionSets.add(action.partNames(false));
        }
        var actionNames = new HashSet<String>();
        actionSets.forEach(actionNames::addAll);
        boolean ir = source.format() == ModelSource.Format.IR_OBJ;
        Set<RenderBatch> backing = Set.of();
        if (detectDecals) {
            BitSet fixed;
            if (ir) {
                fixed = irPreparer.fixedBodyParts(source, parts, irComponents, irDefinitions);
            } else {
                fixed = new BitSet(parts.size());
                for (var part : parts) if (!actionNames.contains(VehicleActions.key(part.name()))) fixed.set(part.index());
            }
            backing = Collections.newSetFromMap(new IdentityHashMap<>());
            parts = VehicleDecalDetector.split(source, parts, fixed, textures, classified.alternatives(), backing);
        }
        var originalVisible = parts.stream().filter(ModelPart::visible).flatMap(part -> part.batches().stream())
                .filter(batch -> batch.category() == RenderCategory.CUTOUT).toList();
        int beforeAtlas = OpaqueBatchMerger.visibleBatchCount(parts);
        var namedComponents = ir ? IrModelPreparer.componentsByName(irComponents) : Map.<String, IrModelComponent>of();
        var packingOrder = ir ? IrModelPreparer.rigidOrder(parts, namedComponents) : parts;
        var merged = merger.merge(source, parts, packingOrder, regions, textures, voxelLod, backing,
                !ir && source.rendererPath() == null && !voxelLod);
        var visible = merged.parts().stream().filter(ModelPart::visible).toList();
        var named = new LinkedHashMap<String, List<ModelPart>>();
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
        var scriptModel = source.rendererPath() == null ? null
                : VehicleScriptModel.prepare(source, classified.materialNames(), named, partsByName);
        var actionObjects = new HashMap<String, List<ModelPart>>();
        for (var part : merged.parts()) {
            String name = VehicleActions.key(part.name());
            if (actionNames.contains(name)) {
                actionObjects.computeIfAbsent(name, ignored -> new ArrayList<>()).add(part);
            }
        }
        var actionSelections = new IdentityHashMap<VehicleAction, ActionSelection>();
        // A shared rigid selection may serve different action trees with the same excluded names.
        for (var action : actions) {
            prepareActions(action.pantographs(), actionObjects, actionSelections, allBatches);
        }
        var pantographParts = actionSelections.values().stream().map(ActionSelection::selection)
                .filter(part -> !part.batches().isEmpty()).toList();
        for (var action : actions) {
            prepareActions(action.leftDoors(), actionObjects, actionSelections, allBatches);
            prepareActions(action.rightDoors(), actionObjects, actionSelections, allBatches);
        }
        // Full detail excludes all configured actions. Rigid detail keeps doors in their closed pose.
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
                textures.incomplete = true;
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
                Collections.unmodifiableMap(actionSelections), pantographParts, Map.copyOf(partsByName), irBindings,
                Map.copyOf(rollsignFrames), List.copyOf(allBatches), merged.tiles(), merged.rigidLights(),
                packageDigest, voxelLod, scriptModel);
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
