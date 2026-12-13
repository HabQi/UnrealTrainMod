/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.model;

import com.unrealtrainmod.client.ClientConfig;
import com.unrealtrainmod.client.renderer.RenderBatch;
import com.unrealtrainmod.client.RenderCategory;
import com.unrealtrainmod.compat.ir.IrAnimatrix;
import com.unrealtrainmod.compat.ir.IrLightingDefinition;
import com.unrealtrainmod.compat.ir.IrModelComponent;
import com.unrealtrainmod.compat.ir.IrModelComponents;
import com.unrealtrainmod.compat.ir.IrVehicleDefinition;
import com.unrealtrainmod.model.ModelSource;
import com.unrealtrainmod.model.MaterialRenderMode;
import com.unrealtrainmod.resource.PackageAsset;
import com.unrealtrainmod.resource.cache.ModelCache;
import com.unrealtrainmod.resource.cache.ModelCacheCodecs;
import com.unrealtrainmod.vehicle.VehiclePartRole;
import java.io.IOException;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import net.minecraft.resources.ResourceLocation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Compiles object-level chains once, so frame rendering neither scans names nor duplicates animated objects. */
final class IrModelPreparer {
    private static final Logger LOGGER = LoggerFactory.getLogger(IrModelPreparer.class);
    private static final Pattern PANTOGRAPH = Pattern.compile("(?i)(?:^|[^a-z])(?:pantograph|panto|t?sdg)(?=[^a-z]|$)|受[电電]弓");
    private record Resource(PackageAsset asset, float scale) {}
    private record Missing(ModelSource source, Resource resource, int track) {}
    private record Selection(VehiclePartRole role, IrModelComponent component, List<IrAnimationBinding> animations,
                             IrLightingDefinition.Rule lighting, boolean distant) {}
    private record PackingKey(List<ModelPart> parts, boolean ordered) {}
    private record MaterialState(ResourceLocation texture, MaterialRenderMode mode, boolean doubleSided, boolean decal) {}
    private record VertexMaterial(float[] vertices, int[] colors, MaterialState material) {}

    private static final class PackingStats {
        int staticBefore, staticAfter, movingBefore, movingAfter;
        int staticMixed, movingMixed, staticBlend, movingBlend;
        int staticCutoutBuckets, movingCutoutBuckets;
        int componentOnly, animationOnly, combined, wheels;
        long trianglesBefore, trianglesAfter, newIndexBytes;
        final Set<MaterialState> materials = new HashSet<>();
        final Map<Integer, Integer> movingOpaqueHistogram = new TreeMap<>();

        void add(PartSelection before, PartSelection after, boolean moving) {
            int beforeCount = 0, afterCount = 0;
            for (var batch : before.batches()) if (batch.category() == RenderCategory.CUTOUT) {
                beforeCount++;
                trianglesBefore += batch.indexCount() / 3;
            }
            int mixed = 0, blend = 0;
            var buckets = new HashSet<VertexMaterial>();
            for (var batch : after.batches()) {
                if (batch.category() == RenderCategory.CUTOUT) {
                    afterCount++;
                    trianglesAfter += batch.indexCount() / 3;
                    var material = new MaterialState(batch.texture(), batch.mode(), batch.doubleSided(), batch.decal());
                    materials.add(material);
                    buckets.add(new VertexMaterial(batch.mesh().vertices(), batch.mesh().colors(), material));
                } else if (batch.category() == RenderCategory.MIXED) mixed++;
                else blend++;
            }
            if (moving) {
                movingBefore += beforeCount;
                movingAfter += afterCount;
                movingMixed += mixed;
                movingBlend += blend;
                movingCutoutBuckets += buckets.size();
                movingOpaqueHistogram.merge(afterCount + mixed, 1, Integer::sum);
            } else {
                staticBefore += beforeCount;
                staticAfter += afterCount;
                staticMixed += mixed;
                staticBlend += blend;
                staticCutoutBuckets += buckets.size();
            }
        }
    }
    private final ModelCache cache;
    private final TexturePool textures;
    private final Map<Resource, IrAnimatrix> resources = new HashMap<>();
    private final Set<Missing> missing = new HashSet<>();

    IrModelPreparer(ModelCache cache, TexturePool textures) { this.cache = cache; this.textures = textures; }

    private IrAnimatrix loadAnimation(ModelSource source, Resource resource) {
        if (!resources.containsKey(resource)) {
            try {
                resources.put(resource, cache.load(resource.asset(), "animation", "srt:" + Float.floatToIntBits(resource.scale()),
                        ModelCacheCodecs.IR_ANIMATION, () -> IrAnimatrix.read(resource.asset(), resource.scale())));
            } catch (IOException | RuntimeException exception) {
                textures.incomplete = true;
                LOGGER.warn("IR {}: animation {} cannot be loaded: {}", source.model(), resource.asset(), exception.getMessage());
                resources.put(resource, null);
            }
        }
        return resources.get(resource);
    }

    // The mesh is shared by every definition. A single non-rigid binding rules out that object for all of them.
    BitSet fixedBodyParts(ModelSource source, List<ModelPart> parts, List<IrModelComponent> components,
                          Set<IrVehicleDefinition> definitions) {
        var excluded = new HashSet<String>();
        for (var component : components) excluded.addAll(component.objects());
        for (var definition : definitions) {
            excluded.addAll(definition.lighting().objects().keySet());
            for (var animation : definition.animations()) {
                var data = loadAnimation(source, new Resource(animation.asset(), source.scale()));
                if (data == null) return new BitSet();
                excluded.addAll(data.groups().keySet());
            }
        }
        var fixed = new BitSet(parts.size());
        for (var part : parts) {
            String name = part.name();
            if (!part.visible() || excluded.contains(name) || IrModelComponents.role(name) != VehiclePartRole.BODY
                    || IrModelComponents.isControl(name) || IrModelComponents.isReadout(name)
                    || name.equals("INTERIOR") || IrModelComponents.token(name, "INTERIOR")) continue;
            fixed.set(part.index());
        }
        return fixed;
    }

    static Map<String, IrModelComponent> componentsByName(List<IrModelComponent> components) {
        var namedComponents = new HashMap<String, IrModelComponent>();
        for (var component : components) for (String name : component.objects()) namedComponents.put(name, component);
        namedComponents.values().removeIf(component -> component.kind() != IrModelComponent.Kind.WHEEL && !component.hide()
                && component.degrees() == 0 && component.translation().x() == 0
                && component.translation().y() == 0 && component.translation().z() == 0);
        return namedComponents;
    }

    static List<ModelPart> rigidOrder(List<ModelPart> parts, Map<String, IrModelComponent> components) {
        var groups = new EnumMap<VehiclePartRole, List<ModelPart>>(VehiclePartRole.class);
        for (var part : parts) {
            var role = role(part.name(), components.get(part.name()));
            groups.computeIfAbsent(role, ignored -> new ArrayList<>()).add(part);
        }
        return groups.values().stream().flatMap(List::stream).toList();
    }

    private static VehiclePartRole role(String name, IrModelComponent component) {
        return component == null ? IrModelComponents.role(name) : component.role();
    }

    Map<IrVehicleDefinition, IrModelBinding> prepare(ModelSource source, List<ModelPart> parts,
            Map<String, IrModelComponent> namedComponents, Set<IrVehicleDefinition> definitions, List<RenderBatch> batches) {
        var visibleNames = new HashSet<String>();
        for (var part : parts) if (part.visible()) visibleNames.add(part.name());
        var pickBounds = new HashMap<ModelPart, net.minecraft.world.phys.AABB>();
        for (var part : parts) if (part.visible() && !part.batches().isEmpty()) pickBounds.put(part, IrPickPart.bounds(part));
        var result = new HashMap<IrVehicleDefinition, IrModelBinding>();
        // Shared configurations reuse the same packed index arrays; the cache ends with this source preparation.
        var packedSelections = new HashMap<PackingKey, PartSelection.Packed>();
        int bindingIndex = 0;
        for (var definition : definitions) {
            var stats = new PackingStats();
            var frames = new HashMap<Integer, IrAnimatrix>();
            var chains = new HashMap<String, List<IrAnimationBinding>>();
            var pantographTracks = new HashSet<Integer>();
            for (int i = 0; i < definition.animations().size(); i++) {
                var animation = definition.animations().get(i);
                var animationPath = animation.asset().entry();
                if (pantographControl(definition, animation.controlGroup())
                        || pantograph(animationPath.substring(animationPath.lastIndexOf('/') + 1))) pantographTracks.add(i);
                var resource = new Resource(animation.asset(), source.scale());
                var data = loadAnimation(source, resource);
                if (data == null) continue;
                frames.put(i, data);
                var matched = new boolean[data.tracks().size()];
                for (var group : data.groups().entrySet()) {
                    if (!visibleNames.contains(group.getKey())) continue;
                    chains.computeIfAbsent(group.getKey(), ignored -> new ArrayList<>()).add(new IrAnimationBinding(i, data, group.getValue()));
                    matched[group.getValue()] = true;
                }
                for (int track = 0; track < matched.length; track++) if (!matched[track] && missing.add(new Missing(source, resource, track))) {
                    int index = track;
                    String name = data.groups().entrySet().stream().filter(entry -> entry.getValue() == index)
                            .map(Map.Entry::getKey).findFirst().orElseThrow();
                    LOGGER.warn("IR {}: animation {} track '{}' has no matching visible OBJ group", source.model(), animation.asset(), name);
                }
            }
            var staticParts = new EnumMap<VehiclePartRole, List<ModelPart>>(VehiclePartRole.class);
            var rigidParts = new EnumMap<VehiclePartRole, List<ModelPart>>(VehiclePartRole.class);
            var rigidLighting = new EnumMap<VehiclePartRole, Map<IrLightingDefinition.Rule, List<ModelPart>>>(VehiclePartRole.class);
            var selected = new LinkedHashMap<Selection, List<ModelPart>>();
            for (var part : parts) {
                if (!part.visible()) continue;
                var component = namedComponents.get(part.name());
                var chain = chains.getOrDefault(part.name(), List.of());
                var role = role(part.name(), component);
                var lighting = definition.lighting().objects().get(part.name());
                boolean distant = lighting != null && (lighting.flare() != null
                        || !lighting.interior() && lighting.knownGroup() && (lighting.group() != null || lighting.emissive()));
                distant |= component != null && pantographControl(definition, component.controlGroup());
                distant |= chain.stream().anyMatch(animation -> pantographTracks.contains(animation.animation()));
                if (!distant) {
                    rigidParts.computeIfAbsent(role, ignored -> new ArrayList<>()).add(part);
                    if (interiorLighting(lighting)) rigidLighting.computeIfAbsent(role, ignored -> new LinkedHashMap<>())
                            .computeIfAbsent(lighting, ignored -> new ArrayList<>()).add(part);
                }
                if (component == null && chain.isEmpty() && lighting == null) staticParts.computeIfAbsent(role, ignored -> new ArrayList<>()).add(part);
                else selected.computeIfAbsent(new Selection(role, component, List.copyOf(chain), lighting, distant), ignored -> new ArrayList<>()).add(part);
            }
            var staticSelections = new EnumMap<VehiclePartRole, PartSelection>(VehiclePartRole.class);
            var moving = new EnumMap<VehiclePartRole, List<IrModelPart>>(VehiclePartRole.class);
            var distantParts = new EnumMap<VehiclePartRole, List<IrModelPart>>(VehiclePartRole.class);
            var distantAnimations = new HashMap<Integer, IrAnimatrix>();
            for (var role : VehiclePartRole.values()) {
                var selection = pack(staticParts.getOrDefault(role, List.of()), false, packedSelections, stats);
                staticSelections.put(role, selection);
                batches.addAll(selection.batches());
                moving.put(role, new ArrayList<>());
            }
            selected.forEach((key, objects) -> {
                var selection = pack(objects, true, packedSelections, stats);
                batches.addAll(selection.batches());
                ResourceLocation flareTexture = null;
                if (key.lighting() != null && key.lighting().flare() != null && key.lighting().flare().enabled()) {
                    try { flareTexture = textures.flare(key.lighting().flare().texture()); }
                    catch (IOException | RuntimeException exception) {
                        textures.incomplete = true;
                        LOGGER.warn("IR {}: disabling flare texture {}: {}", source.model(),
                                key.lighting().flare().texture(), exception.getMessage());
                    }
                }
                var part = new IrModelPart(key.component(), selection, key.animations(), key.lighting(), flareTexture);
                moving.get(key.role()).add(part);
                if (key.distant()) {
                    distantParts.computeIfAbsent(key.role(), ignored -> new ArrayList<>()).add(part);
                    for (var animation : key.animations()) distantAnimations.put(animation.animation(), animation.frames());
                }
                if (key.component() == null) stats.animationOnly++;
                else if (key.animations().isEmpty()) stats.componentOnly++;
                else stats.combined++;
                if (key.component() != null && key.component().kind() == IrModelComponent.Kind.WHEEL) stats.wheels++;
            });
            moving.replaceAll((role, values) -> List.copyOf(values));
            distantParts.replaceAll((role, values) -> List.copyOf(values));
            var rigidSelections = new EnumMap<VehiclePartRole, PartSelection>(VehiclePartRole.class);
            var rigidLightingParts = new EnumMap<VehiclePartRole, List<IrModelPart>>(VehiclePartRole.class);
            for (var role : VehiclePartRole.values()) {
                var selection = staticSelections.get(role);
                if (!moving.get(role).isEmpty()) {
                    // Keep gaps for distant moving ranges without copying the rigid indices.
                    selection = PartSelection.grouped(rigidParts.getOrDefault(role, List.of()));
                    batches.addAll(selection.batches());
                }
                rigidSelections.put(role, selection);
                var interior = rigidLighting.get(role);
                if (interior != null) {
                    var groups = new ArrayList<IrModelPart>();
                    var unlit = rigidParts.get(role).stream()
                            .filter(part -> !interiorLighting(definition.lighting().objects().get(part.name()))).toList();
                    addRigidPart(groups, batches, unlit, null);
                    interior.forEach((rule, objects) -> addRigidPart(groups, batches, objects, rule));
                    rigidLightingParts.put(role, List.copyOf(groups));
                }
            }
            var motions = new HashMap<ModelPart, IrModelPart>();
            moving.values().forEach(values -> values.forEach(value -> value.selection().parts().forEach(part -> motions.put(part, value))));
            var picking = new EnumMap<VehiclePartRole, List<IrPickPart>>(VehiclePartRole.class);
            for (var role : VehiclePartRole.values()) picking.put(role, new ArrayList<>());
            for (var part : parts) {
                if (!pickBounds.containsKey(part)) continue;
                String key = IrModelComponents.controlKey(part.name());
                var control = key == null ? null : definition.modelControls().get(key);
                picking.get(IrModelComponents.role(part.name())).add(new IrPickPart(part, pickBounds.get(part), motions.get(part), key, control));
            }
            picking.replaceAll((role, values) -> List.copyOf(values));
            result.put(definition, new IrModelBinding(Map.copyOf(staticSelections), Map.copyOf(moving),
                    Map.copyOf(frames), Map.copyOf(picking), Map.copyOf(rigidSelections),
                    Map.copyOf(rigidLightingParts), Map.copyOf(distantParts), Map.copyOf(distantAnimations)));
            LOGGER.info("IR batching {} binding={}: staticCutout {} -> {}, animatedCutout {} -> {}; "
                            + "cutoutTriangles {} -> {}; cutoutStates={} animatedGroups={} newIndexBytes={} extraVertexBytes=0",
                    source.model(), ++bindingIndex, stats.staticBefore, stats.staticAfter, stats.movingBefore, stats.movingAfter,
                    stats.trianglesBefore, stats.trianglesAfter, stats.materials.size(), selected.size(), stats.newIndexBytes);
            if (ClientConfig.LOG_VEHICLE_INSTANCING_STATS.getAsBoolean()) {
                LOGGER.info("IR batch layout {} binding={}: staticOpaque={} [cutout={} mixed={} blend={}]; "
                                + "animatedOpaque={} [cutout={} mixed={} blend={}]; "
                            + "transformGroups={} [componentOnly={} animationOnly={} combined={} wheels={}]; distantGroups={} animatedOpaqueHistogram={} "
                                + "| cutoutPacking staticVertexMaterialGroups={} animatedVertexMaterialGroups={}",
                        source.model(), bindingIndex, stats.staticAfter + stats.staticMixed,
                        stats.staticAfter, stats.staticMixed, stats.staticBlend, stats.movingAfter + stats.movingMixed,
                        stats.movingAfter, stats.movingMixed, stats.movingBlend, selected.size(),
                        stats.componentOnly, stats.animationOnly, stats.combined, stats.wheels,
                        distantParts.values().stream().mapToInt(List::size).sum(), stats.movingOpaqueHistogram,
                        stats.staticCutoutBuckets, stats.movingCutoutBuckets);
            }
        }
        return Map.copyOf(result);
    }

    private static boolean interiorLighting(IrLightingDefinition.Rule rule) {
        return rule != null && rule.interior() && rule.knownGroup();
    }

    private static void addRigidPart(List<IrModelPart> groups, List<RenderBatch> batches, List<ModelPart> parts,
                                     IrLightingDefinition.Rule lighting) {
        var selection = PartSelection.grouped(parts);
        if (selection.batches().isEmpty()) return;
        batches.addAll(selection.batches());
        groups.add(new IrModelPart(null, selection, List.of(), lighting, null));
    }

    private static boolean pantographControl(IrVehicleDefinition definition, String group) {
        if (group == null) return false;
        var control = definition.controls().get(group);
        return pantograph(group) || control != null && pantograph(control.label());
    }

    private static boolean pantograph(String name) { return name != null && PANTOGRAPH.matcher(name).find(); }

    private static PartSelection pack(List<ModelPart> objects, boolean ordered,
                                      Map<PackingKey, PartSelection.Packed> cache, PackingStats stats) {
        var original = ordered ? PartSelection.groupedInOrder(objects) : PartSelection.grouped(objects);
        var key = new PackingKey(List.copyOf(objects), ordered);
        var packed = cache.get(key);
        if (packed == null) {
            packed = original.compactCutout();
            cache.put(key, packed);
            stats.newIndexBytes += packed.indexBytes();
        }
        stats.add(original, packed.selection(), ordered);
        return packed.selection();
    }
}
