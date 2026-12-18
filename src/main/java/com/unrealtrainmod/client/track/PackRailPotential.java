/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import static com.unrealtrainmod.client.track.TrackRenderStats.avg;

import com.unrealtrainmod.client.StaticModelShader;
import com.unrealtrainmod.client.compat.iris.IrisCompat;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.unrealtrainmod.compat.rtm.script.RailStaticSnapshot;
import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.track.mesh.RailMeshLod;
import com.unrealtrainmod.track.model.RailDefinition;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.resources.ResourceLocation;
import org.slf4j.Logger;

/** Compare the expanded footprint with the current module layout without creating extra GPU objects. */
final class PackRailPotential {
    record Source(String id, RailDefinition.Format format, List<ClientRailModelManager.Batch> batches,
                  RailMeshLod lod, RailStaticSnapshot snapshot) {}
    private record Key(String model, RailDefinition.Format format, int lod, boolean snapshot) {}
    private record Material(ResourceLocation texture, boolean doubleSided) {}
    private record Group(long region, IndexedMesh mesh, Material material) {}
    private static final class Submission {
        long refs, bytes, light, region, sourceChunk;
        final Set<Object> draws = Collections.newSetFromMap(new IdentityHashMap<>(2));
    }

    private static final class Tier {
        final Map<RailTrackGpuMesh, Submission> chunks = new IdentityHashMap<>();
        final Set<Object> draws = Collections.newSetFromMap(new IdentityHashMap<>());
        final Set<IndexedMesh> meshes = Collections.newSetFromMap(new IdentityHashMap<>());
        final Set<ResourceLocation> textures = new HashSet<>();
        final Set<Material> materials = new HashSet<>();
        final Object2LongOpenHashMap<Group> groups = new Object2LongOpenHashMap<>();
        long candidates, complete, partial, submittedDraws, expandedTris, expandedBytes, lightBytes;
        long sourceMeshes, sourceTextures, sourceMaterials, sourceTris, placements, instances, inputParts;
        long layoutChunks, staticChunks;
        long sharedBytes, instanceLightBytes, estimatedDraws;
        int stride;
        boolean iris;
        String reason;

        private void add(long region, IndexedMesh mesh, ResourceLocation texture, boolean doubleSided, long count) {
            if (mesh.indices().length == 0) return;
            var material = new Material(texture, doubleSided);
            groups.addTo(new Group(region, mesh, material), count);
        }

        private void collect(RailTrackGpuMesh rail, Submission chunk, boolean reduced) {
            if (rail.instances != null) {
                layoutChunks++;
                placements += rail.instances.placements();
                inputParts += rail.instances.sourceInstances();
                for (var batch : rail.instances.batches()) {
                    var part = batch.source();
                    add(chunk.region, part.mesh(), part.texture(), part.doubleSided(), batch.layout().placements().size());
                }
                return;
            }
            staticChunks++;
            var source = rail.pack;
            if (source.snapshot != null) {
                source.snapshot.visitPlacements(chunk.sourceChunk, (matrix, parts) -> {
                    if (!parts.isEmpty()) placements++;
                    for (var part : parts) {
                        var mesh = reduced ? source.lod.cachedRigid(part.mesh()) : part.mesh();
                        if (mesh == null) reason = "missing_lod";
                        else if (mesh.indices().length != 0) {
                            inputParts++;
                            add(chunk.region, mesh, part.texture(), part.doubleSided(), 1);
                        }
                    }
                });
                return;
            }
            // expandChords appends each source exactly once per placement.
            long refs = 0;
            for (var batch : source.batches) {
                var mesh = reduced ? source.lod.cachedRigid(batch.mesh()) : batch.mesh();
                if (mesh == null) {
                    reason = "missing_lod";
                    return;
                }
                refs += mesh.indices().length;
            }
            if (refs == 0 || chunk.refs % refs != 0) {
                reason = "incomplete_module";
                return;
            }
            long count = chunk.refs / refs;
            placements += count;
            for (var batch : source.batches) {
                var mesh = reduced ? source.lod.cachedRigid(batch.mesh()) : batch.mesh();
                if (mesh.indices().length != 0) inputParts += count;
                add(chunk.region, mesh, batch.texture(), batch.doubleSided(), count);
            }
        }

        void endFrame(Key key) {
            long expected = 0;
            for (var entry : chunks.entrySet()) {
                var rail = entry.getKey();
                var chunk = entry.getValue();
                if (chunk.refs != rail.triangleCount() * 3) {
                    partial++;
                    continue;
                }
                complete++;
                draws.addAll(chunk.draws);
                expected += chunk.refs;
                expandedBytes += chunk.bytes;
                lightBytes += chunk.light;
                if (reason == null) collect(rail, chunk, key.lod == 1);
            }
            expandedTris += expected / 3;
            submittedDraws += draws.size();
            long actual = 0;
            for (var entry : groups.object2LongEntrySet()) {
                var group = entry.getKey();
                var mesh = group.mesh;
                long count = entry.getLongValue();
                int refs = mesh.indices().length;
                actual += refs * count;
                instances += count;
                materials.add(group.material);
                textures.add(group.material.texture);
                if (meshes.add(mesh)) {
                    sourceTris += refs / 3;
                    sharedBytes += iris ? (long)refs * stride
                            : (long)mesh.colors().length * StaticModelShader.FORMAT.getVertexSize() + (long)refs * Integer.BYTES;
                }
                instanceLightBytes += count * (iris ? refs : mesh.colors().length) * Integer.BYTES;
                int capacity = TrackStaticBuffers.MAX_REFERENCES / refs;
                if (capacity == 0) reason = "reference_limit";
                else estimatedDraws += (count + capacity - 1) / capacity;
            }
            if (reason == null && expected != actual) reason = "reference_mismatch";
            sourceMeshes += meshes.size();
            sourceTextures += textures.size();
            sourceMaterials += materials.size();
            meshes.clear();
            textures.clear();
            materials.clear();
            groups.clear();
            draws.clear();
            chunks.clear();
        }
    }

    private final Map<Key, Tier> tiers = new LinkedHashMap<>();
    private int samples;

    private Tier tier(RailTrackGpuMesh rail) {
        var source = rail.pack;
        var key = new Key(source.id, source.format, rail.pageDomain().trackTier(), source.snapshot != null);
        return tiers.computeIfAbsent(key, ignored -> new Tier());
    }

    void candidate(RailTrackGpuMesh rail) { tier(rail).candidates++; }

    void submitted(RailTrackGpuMesh rail, TrackStaticBuffers.Range range, Object draw) {
        var tier = tier(rail);
        var page = range.page();
        int indexSize;
        if (page.instances != null) {
            tier.iris = page.instances.iris;
            tier.stride = tier.iris ? IrisCompat.entityVertexSize() : DefaultVertexFormat.NEW_ENTITY.getVertexSize();
            indexSize = tier.iris ? 0 : page.light.byteSize() / Integer.BYTES <= 65_536 ? Short.BYTES : Integer.BYTES;
        } else {
            indexSize = page.buffer.indexSize();
            tier.iris = indexSize == 0;
            tier.stride = page.buffer.getFormat().getVertexSize();
        }
        var chunk = tier.chunks.computeIfAbsent(rail, ignored -> new Submission());
        chunk.refs += range.count();
        chunk.bytes += (long)range.storedVertices() * tier.stride + (long)range.count() * indexSize;
        chunk.light += (long)range.storedVertices() * Integer.BYTES;
        chunk.region = page.chunk;
        chunk.sourceChunk = range.sourceChunk();
        chunk.draws.add(draw);
    }

    void endFrame() {
        samples++;
        tiers.forEach((key, tier) -> tier.endFrame(key));
    }

    void reset() {
        samples = 0;
        tiers.clear();
    }

    void log(Logger logger, String scene, String path) {
        if (samples == 0) return;
        tiers.forEach((key, tier) -> {
            String reason = tier.reason;
            if (reason == null && tier.complete == 0) reason = "no_complete_chunk";
            long poses = tier.instances * RailInstanceBuffer.STRIDE;
            long bounds = tier.instances * RailInstanceBuffer.BOUNDS_BYTES;
            long estimate = tier.sharedBytes + tier.instanceLightBytes + poses;
            logger.info("Track pack potential [{}] path={} model={} format={} lod={} layout={} samples={} reason={} "
                            + "perFrame candidateChunks={} completeChunks={} partialChunks={} expandedTris={} "
                            + "expandedBytes={} lightBytes={} draws={} sourceMeshes={} textures={} materials={} sourceTris={} "
                            + "placements={} instances={} sharedBytes={} poseBytes={} instanceLightBytes={} "
                            + "estimatedBytes={} optionalBoundsBytes={} estimatedDraws={} inputParts={} "
                            + "layoutChunks={} staticChunks={} staticReason={}",
                    scene, path, key.model, key.format, key.lod, key.snapshot ? "script" : "chord",
                    samples, reason == null ? "ok" : reason, avg(tier.candidates, samples), avg(tier.complete, samples),
                    avg(tier.partial, samples), avg(tier.expandedTris, samples), tier.expandedBytes / samples,
                    tier.lightBytes / samples, avg(tier.submittedDraws, samples), avg(tier.sourceMeshes, samples),
                    avg(tier.sourceTextures, samples), avg(tier.sourceMaterials, samples), avg(tier.sourceTris, samples),
                    reason == null ? avg(tier.placements, samples) : "n/a", reason == null ? avg(tier.instances, samples) : "n/a",
                    reason == null ? tier.sharedBytes / samples : "n/a", reason == null ? poses / samples : "n/a",
                    reason == null ? tier.instanceLightBytes / samples : "n/a", reason == null ? estimate / samples : "n/a",
                    reason == null ? bounds / samples : "n/a", reason == null ? avg(tier.estimatedDraws, samples) : "n/a",
                    avg(tier.inputParts, samples), avg(tier.layoutChunks, samples), avg(tier.staticChunks, samples),
                    tier.staticChunks == 0 ? "none" : PackRailLayouts.ENABLED ? "unsupported_transform" : "disabled");
        });
    }
}
