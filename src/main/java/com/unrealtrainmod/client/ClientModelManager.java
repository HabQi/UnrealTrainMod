/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client;

import com.unrealtrainmod.model.ModelSource;
import com.unrealtrainmod.vehicle.VehicleCatalog;
import com.unrealtrainmod.vehicle.VehiclePartRole;
import com.mojang.blaze3d.systems.RenderSystem;
import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.client.model.LoadedModel;
import com.unrealtrainmod.client.model.VehicleLivery;
import com.unrealtrainmod.client.model.VehicleGeometryPool;
import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.client.model.ModelPreparer;
import com.unrealtrainmod.client.model.ModelPreparer.PreparedReload;
import com.unrealtrainmod.client.model.TextureLoader;
import com.unrealtrainmod.client.texture.MaterialTexture;
import com.unrealtrainmod.client.texture.PreparedTexture;
import com.unrealtrainmod.client.renderer.TrainModelRenderer;
import com.unrealtrainmod.compat.rtm.script.ScriptDiagnostics;
import com.unrealtrainmod.compat.rtm.script.VehicleScriptManager;
import com.unrealtrainmod.compat.rtm.script.VehicleScriptSnapshot;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.SimplePreparableReloadListener;
import net.minecraft.util.profiling.ProfilerFiller;

/** Owns loaded vehicle textures and GPU geometry, separate from CPU preparation. */
public final class ClientModelManager extends SimplePreparableReloadListener<PreparedReload> {
    public static final ClientModelManager INSTANCE = new ClientModelManager();
    public static final ResourceLocation WHITE = TextureLoader.WHITE;
    private Map<ResourceLocation, LoadedModel> models = Map.of();
    private Map<ResourceLocation, Map<String, LoadedModel>> liveries = Map.of();
    private Map<ModelSource, LoadedModel.Source> sources = Map.of();
    private Set<ResourceLocation> textures = Set.of();
    private VehicleGeometryPool geometry;
    private volatile ModelPreparer.Snapshot snapshot;

    public IndexedMesh canonicalMesh(IndexedMesh mesh) {
        return geometry == null ? mesh : geometry.canonical(mesh);
    }

    private ClientModelManager() {}
    public LoadedModel model(ResourceLocation id) { return id == null ? null : models.get(id); }
    public LoadedModel model(ResourceLocation id, String livery) {
        if (id == null || livery.isEmpty()) return model(id);
        return liveries.getOrDefault(id, Map.of()).getOrDefault(livery, models.get(id));
    }

    public Set<String> liveries(ResourceLocation id) {
        return liveries.getOrDefault(id, Map.of()).keySet();
    }
    public void releaseGpu() { sources.values().forEach(LoadedModel.Source::close); }
    public void releaseLodGpu() {
        sources.values().forEach(LoadedModel.Source::releaseLodGpu);
        if (geometry != null) geometry.dropNativeCopies();
    }

    public void prewarmIris() {
        if (!com.unrealtrainmod.client.compat.iris.IrisPrewarmer.scheduled()) {
            com.unrealtrainmod.client.compat.iris.IrisPrewarmer.schedule(sources.values());
        }
    }

    @Override
    protected PreparedReload prepare(ResourceManager resources, ProfilerFiller profiler) {
        return ModelPreparer.prepare(VehicleCatalog.all(), snapshot);
    }

    @Override
    protected void apply(PreparedReload prepared, ResourceManager resources, ProfilerFiller profiler) {
        RenderSystem.assertOnRenderThread();
        var pending = new HashMap<>(prepared.images());
        var textureManager = Minecraft.getInstance().getTextureManager();
        var registered = new HashSet<ResourceLocation>();
        var uploaded = new HashMap<ModelSource, LoadedModel.Source>();
        try {
            close();
            for (var entry : prepared.images().entrySet()) {
                var textureId = entry.getKey();
                var pixels = pending.remove(entry.getKey());
                MaterialTexture texture = null;
                try {
                    texture = new MaterialTexture(pixels);
                    textureManager.register(textureId, texture);
                    registered.add(textureId);
                } catch (RuntimeException | Error e) {
                    if (texture == null) pixels.close();
                    else texture.close();
                    throw e;
                }
            }
            var scriptCapture = new VehicleScriptSnapshot.Capture();
            var loaded = new HashMap<ResourceLocation, LoadedModel>();
            var variants = new HashMap<ResourceLocation, Map<String, LoadedModel>>();
            var bindings = new HashMap<VehicleLivery.Definition, VehicleLivery>();
            var cpu = prepared.cpu();
            for (var vehicle : cpu.vehicles()) {
                var instances = vehicle.parts().stream()
                        .map(instance -> {
                            var source = uploaded.computeIfAbsent(instance.source(), asset ->
                                    new LoadedModel.Source(asset, cpu.sources().get(asset), prepared.layouts().get(asset),
                                            scriptCapture, vehicle.name()));
                            var irBinding = source.irBindings().get(vehicle.ir());
                            var selection = irBinding == null ? source.visibleParts() : irBinding.staticParts().get(instance.role());
                            var rigid = irBinding == null ? source.visibleParts() : irBinding.rigidParts().get(instance.role());
                            // Scripts select from the full source. Static submissions exclude animated objects.
                            if (instance.role() == VehiclePartRole.BODY && !instance.actions().isEmpty()) {
                                selection = source.bodyParts().get(instance.actions().partNames(true));
                                if (!instance.actions().pantographs().isEmpty())
                                    rigid = source.bodyParts().get(instance.actions().partNames(false));
                            }
                            var rollsigns = source.rollsigns(instance.role() == VehiclePartRole.BODY ? vehicle.rollsign() : null);
                            return new LoadedModel.Instance(source, instance, selection, rigid, irBinding, rollsigns, vehicle.name());
                        }).toList();
                loaded.put(vehicle.id(), new LoadedModel(instances, vehicle.bounds(), vehicle.ir(), VehicleLivery.DEFAULT));
                if (!vehicle.variants().isEmpty()) {
                    var choices = new HashMap<String, LoadedModel>();
                    var source = vehicle.parts().getFirst().source();
                    cpu.liveries().get(source).forEach((key, livery) ->
                            choices.put(key, new LoadedModel(instances, vehicle.bounds(), vehicle.ir(),
                                    bindings.computeIfAbsent(livery, VehicleLivery::new))));
                    variants.put(vehicle.id(), Map.copyOf(choices));
                }
            }
            sources = Map.copyOf(uploaded);
            textures = Set.copyOf(registered);
            geometry = prepared.geometry();
            models = Map.copyOf(loaded);
            liveries = Map.copyOf(variants);
            com.unrealtrainmod.client.texture.TexturePixelCache.trim();
            VehicleScriptManager.schedulePrewarm(models.values());
            GpuMemory.logResourceQuality();
            if (!cpu.digests().isEmpty()) snapshot = cpu;
        } catch (RuntimeException | Error e) {
            releaseSources(uploaded);
            registered.forEach(textureManager::release);
            throw e;
        } finally {
            // Removed images were transferred to material textures or closed on construction failure.
            pending.values().forEach(PreparedTexture::close);
        }
    }

    public void close() {
        if (!RenderSystem.isOnRenderThread()) {
            RenderSystem.recordRenderCall(this::close);
            return;
        }
        ModelUploads.releaseWorkspace();
        snapshot = null;
        com.unrealtrainmod.client.compat.iris.IrisModelRenderer.clear();
        com.unrealtrainmod.client.compat.iris.IrisMaterials.clear();
        TrainModelRenderer.resetWorldQueue();
        VehicleScriptManager.clear();
        com.unrealtrainmod.client.renderer.IrModelRenderer.clear();
        IrControlInteraction.reset();
        com.unrealtrainmod.client.gui.TrainControlPanel.reset();
        ScriptDiagnostics.clear();
        models = Map.of();
        liveries = Map.of();
        releaseSources(sources);
        geometry = null;
        sources = Map.of();
        var textureManager = Minecraft.getInstance().getTextureManager();
        textures.forEach(textureManager::release);
        textures = Set.of();
    }

    private static void releaseSources(Map<ModelSource, LoadedModel.Source> sources) {
        for (var source : sources.values()) {
            source.cancelScriptLodPreparation();
            source.close();
        }
    }

    public static ResourceLocation id(String path) { return ResourceLocation.fromNamespaceAndPath(UnrealTrainMod.MODID, path); }
}
