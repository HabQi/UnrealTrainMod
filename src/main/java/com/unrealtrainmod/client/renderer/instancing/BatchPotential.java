/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.renderer.instancing;

import com.unrealtrainmod.client.renderer.RenderBatch;
import com.unrealtrainmod.client.texture.MaterialTexture;
import java.nio.IntBuffer;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import net.minecraft.resources.ResourceLocation;
import org.slf4j.LoggerFactory;

/** Compare final opaque GPU calls in one view. Pose and packed light would be instance attributes. */
public final class BatchPotential {
    private record Key(Object buffer, int first, int count, IntBuffer ranges, int alpha, boolean doubleSided,
                       boolean directional, float emission, boolean decal, int temporal, long identity) {}
    private static final class Group {
        final ResourceLocation first;
        Set<ResourceLocation> textures;
        int calls, instances;
        Group(ResourceLocation first) { this.first = first; }
        void add(ResourceLocation texture, int count) {
            calls++;
            instances += count;
            if (!first.equals(texture)) {
                if (textures == null) {
                    textures = new HashSet<>();
                    textures.add(first);
                }
                textures.add(texture);
            }
        }
    }

    private final String scene;
    private VehicleSourcePotential sources;
    private final Map<Key, Group> groups = new HashMap<>();
    private long started, views, calls, instances, sameTexture, crossGroups, crossCalls, crossInstances, crossSaved, arraySaved;

    public BatchPotential(String scene) { this.scene = scene; }

    private boolean sampling() { return (views & 15) == 0; }

    /** Sample whole views so that repetitions across vehicles are preserved. */
    public VehicleSourcePotential sample() {
        if (!sampling()) return null;
        if (sources == null) sources = new VehicleSourcePotential();
        return sources;
    }

    public void nativeDraw(Object mesh, int first, int count, IntBuffer ranges, RenderBatch batch, boolean directional,
                           float emission, int instances) {
        var sample = sample();
        if (sample != null) sample.nativeCall();
        add(new Key(mesh, first, count, ranges, batch.alphaPass(false), batch.doubleSided(), directional,
                emission, batch.decal(), 0, 0), batch.texture(), instances);
    }

    public IntBuffer irisDraw(Object storage, int first, int count, IntBuffer ranges, int rangeCount,
                              RenderBatch batch, ResourceLocation texture, boolean emissive, int temporal, long identity) {
        // MultiDraw counts as one call. Match its complete ordered range list, never individual subdraws.
        IntBuffer copy = null;
        if (rangeCount > 1) {
            int size = 2 * rangeCount;
            copy = IntBuffer.allocate(size).put(0, ranges, 0, size);
        }
        add(new Key(storage, first, count, copy, batch.alphaPass(false), batch.doubleSided(), false,
                emissive ? 1 : 0, batch.decal(), temporal, identity), texture, 1);
        return copy;
    }

    private void add(Key key, ResourceLocation texture, int count) {
        var group = groups.get(key);
        if (group == null) groups.put(key, group = new Group(texture));
        group.add(texture, count);
    }

    public void finishView() {
        if (sources != null && sampling()) sources.finishView(!groups.isEmpty());
        if (groups.isEmpty()) return;
        long now = System.nanoTime();
        if (started == 0) started = now;
        views++;
        for (var group : groups.values()) {
            calls += group.calls;
            instances += group.instances;
            sameTexture += group.calls - (group.textures == null ? 1 : group.textures.size());
            if (group.textures == null) continue;
            crossGroups++;
            crossCalls += group.calls;
            crossInstances += group.instances;
            crossSaved += group.textures.size() - 1;
            var shapes = new HashSet<MaterialTexture.ArrayShape>();
            for (var texture : group.textures) {
                var shape = MaterialTexture.arrayShape(texture);
                if (shape != null && !shapes.add(shape)) arraySaved++;
            }
        }
        groups.clear();
        if (now - started < 5_000_000_000L) return;
        LoggerFactory.getLogger("UnrealTrainMod/Vehicle").info(
                "Vehicle batch potential [{}] views={} opaqueCalls={} instances={} sameTexturePotential={} "
                        + "crossTextureGroups={} crossTextureCalls={} crossTextureInstances={} crossTexturePotential={} "
                        + "arrayCompatiblePotential={} (window totals, hypothetical calls saved)",
                scene, views, calls, instances, sameTexture, crossGroups, crossCalls, crossInstances, crossSaved, arraySaved);
        if (sources != null) sources.log(scene);
        reset();
    }

    public void reset() {
        sources = null;
        groups.clear();
        started = views = calls = instances = sameTexture = crossGroups = crossCalls = crossInstances = crossSaved = arraySaved = 0;
    }
}
