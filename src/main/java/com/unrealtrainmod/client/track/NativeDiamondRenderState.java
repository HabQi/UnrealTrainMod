/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import com.unrealtrainmod.track.geometry.TrackVector;
import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.track.mesh.NativeDiamondLayout;
import com.unrealtrainmod.track.mesh.RailMeshAccumulator;
import com.unrealtrainmod.track.mesh.RailTrackMeshBuilder;
import com.unrealtrainmod.track.mesh.RailTrackMeshBuilder.Source;
import com.unrealtrainmod.track.mesh.RailTrackMeshData;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.world.level.ChunkPos;
import org.joml.Matrix3f;
import org.joml.Vector3f;

/** Immutable CPU layout and shared resource-time components. Owning caches manage all GPU pages. */
final class NativeDiamondRenderState {
    final NativeDiamondLayout layout;
    private final Map<String, List<Source>> sources, farSources, distantSources;
    private final Map<Long, List<NativeDiamondLayout.Part>> chunks;
    private final Map<NativeDiamondLayout.Part,List<Source>> fixedRails = new java.util.HashMap<>();
    private final Map<NativeDiamondLayout.Part,List<Source>> farRails = new java.util.HashMap<>();
    private final Map<NativeDiamondLayout.Part,List<Source>> distantRails = new java.util.HashMap<>();

    NativeDiamondRenderState(NativeDiamondLayout layout, ClientRailModelManager.Model model) {
        this.layout = layout;
        sources = NativeTurnoutModels.sources(model.parts());
        farSources = NativeTurnoutModels.lodSources(sources, model.nativeLod());
        distantSources = model.nativeDistant();
        for (var part : layout.parts()) if (!sources.containsKey(part.name())) {
            throw new IllegalArgumentException("Missing native diamond part: "+part.name());
        }
        for (var group : layout.ordinary().values()) for (var support : group)
            if (!sources.containsKey(support.name())) throw new IllegalArgumentException("Missing native diamond part: "+support.name());
        var groups = new LinkedHashMap<Long, List<NativeDiamondLayout.Part>>();
        for (var part : layout.parts()) {
            var keys = List.of(part.chunk());
            if (isLongRail(part)) {
                var prepared = prepareRail(part, sources.get(part.name()));
                fixedRails.put(part, prepared);
                var alternative = model.nativeLod().get(part.name());
                var reduced = alternative == null ? prepared : prepareRail(part, alternative);
                farRails.put(part, reduced);
                var transform = part.transform(layout.origin(), layout.scale());
                var owners = new java.util.LinkedHashSet<>(NativeTurnoutMeshes.railChunks(layout.origin(), transform, prepared, layout.scale()));
                if (reduced != prepared) owners.addAll(NativeTurnoutMeshes.railChunks(layout.origin(), transform, reduced, layout.scale()));
                if (!distantSources.isEmpty()) {
                    var proxy = prepareRail(part, distantSources.get(part.name()));
                    distantRails.put(part, proxy);
                    owners.addAll(NativeTurnoutMeshes.railChunks(layout.origin(), transform, proxy, layout.scale()));
                }
                keys = List.copyOf(owners);
            }
            for (long key : keys) groups.computeIfAbsent(key,ignored -> new java.util.ArrayList<>()).add(part);
        }
        groups.replaceAll((chunk, parts) -> List.copyOf(parts));
        chunks = Map.copyOf(groups);
    }
    TrackStaticMesh build(long chunk) { return new RailTrackGpuMesh(build(layout, sources, chunk, chunks.getOrDefault(chunk, List.of()),fixedRails)); }
    java.util.Set<Long> railChunks() { return chunks.keySet(); }
    TrackPreparation.Mesh worldMesh(long chunk, int tier) {
        if (tier == 2 && distantSources.isEmpty()) return null;
        var rigid = new TurnoutParts();
        var models = tier == 2 ? distantSources : tier == 1 ? farSources : sources;
        var rails = tier == 2 ? distantRails : tier == 1 ? farRails : fixedRails;
        return rigid.finish(build(layout, models, chunk, chunks.getOrDefault(chunk, List.of()), rails, rigid));
    }
    private static List<Source> prepareRail(NativeDiamondLayout.Part part, List<Source> sources) {
        return sources.stream().map(source -> new Source(source.part(), source.texture(), source.doubleSided(), mesh(part, source))).toList();
    }
    static RailTrackMeshData build(NativeDiamondLayout layout, Map<String, List<Source>> sources, Long chunk) {
        var selected = chunk == null ? layout.parts() : layout.parts().stream().filter(part -> part.chunk() == chunk.longValue()).toList();
        return build(layout, sources, chunk, selected,Map.of());
    }
    private static RailTrackMeshData build(NativeDiamondLayout layout, Map<String, List<Source>> sources,
                                           Long chunk, List<NativeDiamondLayout.Part> parts, Map<NativeDiamondLayout.Part,List<Source>> fixedRails) {
        return build(layout, sources, chunk, parts, fixedRails, null);
    }
    private static RailTrackMeshData build(NativeDiamondLayout layout, Map<String, List<Source>> sources,
                                           Long chunk, List<NativeDiamondLayout.Part> parts, Map<NativeDiamondLayout.Part,List<Source>> fixedRails,
                                           TurnoutParts rigid) {
        var origin = chunk == null ? layout.origin() : new TrackVector(ChunkPos.getX(chunk)*16.0,
                Math.floor(layout.origin().y()/16)*16, ChunkPos.getZ(chunk)*16.0);
        var output = new RailMeshAccumulator(origin);
        var position = new Vector3f(); var normal = new Vector3f();
        for (var part : parts) {
            var matrix = part.transform(origin, layout.scale());
            var normals = matrix.normal(new Matrix3f());
            var cached = fixedRails.get(part);
            for (var source : cached == null ? sources.get(part.name()) : cached) {
                var prepared = cached == null ? mesh(part,source) : source.mesh();
                if (rigid != null && cached == null && prepared == source.mesh() && rigid.capture(source, matrix)) continue;
                if (chunk != null && isLongRail(part)) {
                    NativeTurnoutMeshes.appendRailChunk(output,source,prepared,matrix,position,normal);
                    continue;
                }
                output.append(source.texture(), source.doubleSided(), prepared, (index, values) -> {
                    int v = index*8; var data = prepared.vertices();
                    matrix.transformPosition(position.set(data[v], data[v+1], data[v+2]));
                    normals.transform(normal.set(data[v+5], data[v+6], data[v+7]));
                    if (normal.lengthSquared() > 0) normal.normalize();
                    values.add(position.x); values.add(position.y); values.add(position.z);
                    values.add(data[v+3]); values.add(data[v+4]);
                    values.add(normal.x); values.add(normal.y); values.add(normal.z);
                });
            }
        }
        if (chunk == null) {
            for (var group : layout.ordinary().values()) appendOrdinary(output, origin, layout.scale(), sources, group);
        } else appendOrdinary(output, origin, layout.scale(), sources, layout.ordinary().getOrDefault(chunk, List.of()));
        return output.finish();
    }

    static IndexedMesh mesh(NativeDiamondLayout.Part part, Source source) {
        if (isLongRail(part)) {
            double start = part.localZ(), end = start+part.visibleLength();
            return NativeTurnoutCurves.fixedRail(source.mesh(),start,end,part.localX(),part.curve(),
                    part.startMiter() ? part.miterSlope() : 0,part.startMiter() ? 0 : part.miterSlope());
        }
        var mesh = part.visibleLength() > 0 ? NativeTurnoutMeshes.trim(source.mesh(),
                (float)(-part.visibleLength()/2-0.0005), (float)(part.visibleLength()/2+0.0005)) : source.mesh();
        if (part.miterSlope() != 0) mesh = NativeTurnoutMeshes.miter(mesh, (float)part.localX(),
                (float)part.localZ(), (float)part.miterSlope(), part.name().equals("wingRm") || part.localZ() < 0);
        if (part.curve() != null) mesh = NativeTurnoutCurves.follow(mesh, (float)part.localZ(), part.localX(), part.curve());
        return mesh;
    }
    private static boolean isLongRail(NativeDiamondLayout.Part part) {
        return (part.name().equals("railL") || part.name().equals("railR")) && part.visibleLength() > 0 && part.curve() != null;
    }

    private static void appendOrdinary(RailMeshAccumulator output, TrackVector origin, double scale,
                                       Map<String, List<Source>> sources, List<NativeDiamondLayout.OrdinarySupport> groups) {
        for (var support : groups)
            RailTrackMeshBuilder.appendSwept(output, origin, support.geometry(), scale, support.station(), sources.get(support.name()));
    }
}
