/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import com.unrealtrainmod.client.compat.iris.IrisGeometryCache;
import com.unrealtrainmod.compat.rtm.script.RailStaticSnapshot;
import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.track.mesh.RailInstanceLayout;
import com.unrealtrainmod.track.mesh.RailMeshLod;
import com.unrealtrainmod.track.mesh.RailTrackMeshBuilder;
import com.unrealtrainmod.track.mesh.RailTrackMeshBuilder.Source;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.ChunkPos;
import org.joml.Matrix4fc;

/** Worker-side layout extraction for ordinary rails and fixed custom turnout geometry. */
final class PackRailLayouts {
    static final boolean ENABLED = Boolean.parseBoolean(System.getProperty("unrealtrainmod.packRailInstancing", "true"));
    static final boolean TURNOUTS = RailInstanceBuffer.ENABLED
            && Boolean.parseBoolean(System.getProperty("unrealtrainmod.packTurnoutInstancing", "true"));
    private record Material(ResourceLocation texture, boolean doubleSided) {}

    private PackRailLayouts() {}

    static RailInstanceLayout.Group chords(ClientRailModelManager.Model model, RailInstanceLayout layout, RailMeshLod lod) {
        var batches = new ArrayList<RailInstanceLayout.Batch>();
        for (var batch : model.batches()) {
            var mesh = lod == null ? batch.mesh() : lod.rigid(batch.mesh());
            if (mesh.indices().length == 0) continue;
            var source = new RailTrackMeshBuilder.Source("", batch.texture(), batch.doubleSided(), mesh);
            batches.add(RailTrackMeshBuilder.batch(layout, source));
        }
        int count = layout.placements().size();
        return batches.isEmpty() ? null : new RailInstanceLayout.Group(batches, count, (long)count * batches.size());
    }

    static RailInstanceLayout.Group distant(ClientRailModelManager.Model model, RailInstanceLayout layout,
                                             RailStaticSnapshot snapshot, long chunk, boolean turnout) {
        var batches = new ArrayList<RailInstanceLayout.Batch>();
        if (snapshot == null) {
            var sources = model.batches().stream()
                    .map(batch -> new Source("", batch.texture(), batch.doubleSided(), batch.mesh())).toList();
            var proxy = model.proxy().resolve(sources, model.lod(), model.period(), false);
            if (proxy.isEmpty()) return null;
            for (var source : proxy) batches.add(RailTrackMeshBuilder.batch(layout, source));
            int count = layout.placements().size();
            return new RailInstanceLayout.Group(batches, count, (long)count * proxy.size());
        }

        // Resolve exactly the parts drawn at each pose; never replace a script by periodic chords.
        var selections = new LinkedHashMap<Matrix4fc, List<Source>>();
        snapshot.visitPlacements(chunk, (pose, parts) ->
                selections.computeIfAbsent(pose, ignored -> new ArrayList<>()).addAll(parts));
        if (selections.isEmpty()) return null;
        var modules = new LinkedHashMap<List<Source>, List<RailInstanceLayout.Placement>>();
        for (var selection : selections.entrySet()) {
            var matrix = selection.getKey();
            if (!matrix.isAffine() || !IrisGeometryCache.supportsPose(matrix)) return null;
            var proxy = model.proxy().resolve(selection.getValue(), model.lod(), model.period(), turnout);
            if (proxy.isEmpty()) return null;
            modules.computeIfAbsent(proxy, ignored -> new ArrayList<>()).add(new RailInstanceLayout.Rigid(matrix));
        }
        var origin = snapshot.origin(ChunkPos.getX(chunk), ChunkPos.getZ(chunk));
        long inputs = 0;
        for (var module : modules.entrySet()) {
            var poses = new RailInstanceLayout(origin, 1, module.getValue());
            for (var source : module.getKey()) batches.add(RailTrackMeshBuilder.batch(poses, source));
            inputs += (long)module.getKey().size() * module.getValue().size();
        }
        return new RailInstanceLayout.Group(batches, selections.size(), inputs);
    }

    static RailInstanceLayout.Group scripted(ClientRailModelManager.Model model, RailStaticSnapshot snapshot,
                                              long chunk, RailMeshLod lod) {
        // Preserve each material's selected parts (including repeats) in script order at each exact pose.
        var selections = new LinkedHashMap<Material, LinkedHashMap<Matrix4fc, List<IndexedMesh>>>();
        snapshot.visitPlacements(chunk, (matrix, parts) -> {
            for (var part : parts) {
                var mesh = lod == null ? part.mesh() : lod.rigid(part.mesh());
                if (mesh.indices().length == 0) continue;
                var material = new Material(part.texture(), part.doubleSided());
                selections.computeIfAbsent(material, ignored -> new LinkedHashMap<>())
                        .computeIfAbsent(matrix, ignored -> new ArrayList<>()).add(mesh);
            }
        });
        if (selections.isEmpty()) return null;
        var origin = snapshot.origin(ChunkPos.getX(chunk), ChunkPos.getZ(chunk));
        var batches = new ArrayList<RailInstanceLayout.Batch>();
        int placements = 0;
        long inputs = 0;
        for (var entry : selections.entrySet()) {
            var material = entry.getKey();
            var modules = new LinkedHashMap<IndexedMesh, List<RailInstanceLayout.Placement>>();
            for (var selection : entry.getValue().entrySet()) {
                var matrix = selection.getKey();
                // Both shaders use the linear pose for normals and tangents. Reject the entire chunk
                // if any placement needs inverse-transpose handling or reverses the winding.
                if (!matrix.isAffine() || !IrisGeometryCache.supportsPose(matrix)) return null;
                var meshes = selection.getValue();
                inputs += meshes.size();
                placements++;
                var module = model.scriptModules().resolve(meshes);
                modules.computeIfAbsent(module, ignored -> new ArrayList<>()).add(new RailInstanceLayout.Rigid(matrix));
            }
            for (var module : modules.entrySet()) {
                var layout = new RailInstanceLayout(origin, 1, module.getValue());
                var source = new RailTrackMeshBuilder.Source("", material.texture, material.doubleSided, module.getKey());
                batches.add(RailTrackMeshBuilder.batch(layout, source));
            }
        }
        return new RailInstanceLayout.Group(batches, placements, inputs);
    }
}
