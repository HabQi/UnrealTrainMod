/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.track;

import com.unrealtrainmod.track.TrackSegmentData;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.minecraft.world.level.ChunkPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** A single main-view sample. Draw ranges keep their segment identity even when pages are shared. */
final class TrackLodDiagnostics {
    private static final Logger LOGGER = LoggerFactory.getLogger("UnrealTrainMod/Track");
    private static final long INTERVAL_NANOS = 5_000_000_000L;
    private static long lastSample;

    static final class Sample {
        final TrackSegmentData track;
        final ChunkPos chunk;
        final String geometry;
        final double distance;
        final int requested;
        final String fullTriangles, reducedTriangles, distantTriangles;
        final boolean retired;
        final String layoutInstances, sourceTriangles;
        String drawn = "none";
        long drawnTriangles;

        Sample(ClientTrackCache.Entry entry, long chunk, ClientTrackCache.OrdinaryChunk variants,
               boolean hasModel, TrackStaticMesh display) {
            track = entry.data;
            this.chunk = new ChunkPos(chunk);
            geometry = entry.geometry.getClass().getSimpleName();
            distance = Math.sqrt(variants.lodDistanceSquared);
            requested = variants.mainTier;
            fullTriangles = triangles(variants, 0, hasModel);
            reducedTriangles = triangles(variants, 1, hasModel);
            distantTriangles = triangles(variants, 2, hasModel);
            retired = display != null && variants.active == null;
            var group = display instanceof RailTrackGpuMesh rail ? rail.instances : null;
            layoutInstances = group == null ? "n/a" : Integer.toString(group.placements());
            sourceTriangles = group == null || group.batches().size() != 1 ? "n/a"
                    : Integer.toString(group.batches().getFirst().source().mesh().indices().length / 3);
        }

        void submitted(TrackStaticMesh.PageDomain domain, int triangles) {
            drawn = "LOD" + domain.trackTier();
            drawnTriangles += triangles;
        }

        private static String triangles(ClientTrackCache.OrdinaryChunk variants, int tier, boolean hasModel) {
            var mesh = variants.meshes[tier];
            if (mesh != null) return Long.toString(mesh.triangleCount());
            if (tier > 0 && (!hasModel || (variants.meshes[0] != null && variants.meshes[0].source() == TrackRenderStats.NATIVE))) {
                return "unavailable";
            }
            long comparison = variants.comparisons[tier];
            if (comparison == ClientTrackCache.OrdinaryChunk.UNSUPPORTED) return "unsupported";
            if (variants.failed[tier] || comparison == ClientTrackCache.OrdinaryChunk.COMPARISON_FAILED) return "failed";
            return comparison == ClientTrackCache.OrdinaryChunk.COMPARISON_UNBUILT ? "unbuilt" : Long.toString(comparison);
        }
    }

    private final List<Sample> samples = new ArrayList<>();
    private final Map<TrackStaticMesh, Sample> byMesh = new IdentityHashMap<>();

    static TrackLodDiagnostics begin() {
        long now = System.nanoTime();
        if (lastSample != 0 && now - lastSample < INTERVAL_NANOS) return null;
        lastSample = now;
        return new TrackLodDiagnostics();
    }

    void observe(ClientTrackCache.Entry entry, long chunk, ClientTrackCache.OrdinaryChunk variants,
                 TrackStaticMesh display, boolean hasModel) {
        var sample = new Sample(entry, chunk, variants, hasModel, display);
        samples.add(sample);
        if (display != null) byMesh.put(display, sample);
    }

    Sample sample(TrackStaticMesh mesh) { return byMesh.get(mesh); }

    void log() {
        for (var sample : samples) {
            LOGGER.info("Track LOD detail [world] track={} chunk={},{} model={} geometry={} start={} end={} distance={} "
                            + "requested={} drawn={} drawnTris={} lod0Tris={} lod1Tris={} lod2Tris={} retired={} layoutInstances={} sourceTris={}",
                    sample.track.id(), sample.chunk.x, sample.chunk.z, sample.track.modelId(), sample.geometry,
                    sample.track.start(), sample.track.end(), String.format(Locale.ROOT, "%.2f", sample.distance),
                    "LOD" + sample.requested, sample.drawn, sample.drawnTriangles,
                    sample.fullTriangles, sample.reducedTriangles, sample.distantTriangles, sample.retired, sample.layoutInstances, sample.sourceTriangles);
        }
    }
}
