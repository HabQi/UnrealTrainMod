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
        final boolean preferReduced;
        final String fullTriangles, reducedTriangles;
        final boolean retired;
        String drawn = "none";
        long drawnTriangles;

        Sample(ClientTrackCache.Entry entry, long chunk, ClientTrackCache.OrdinaryChunk variants,
               boolean hasModel, boolean retired) {
            track = entry.data;
            this.chunk = new ChunkPos(chunk);
            geometry = entry.geometry.getClass().getSimpleName();
            distance = Math.sqrt(variants.lodDistanceSquared);
            preferReduced = variants.preferReduced;
            fullTriangles = triangles(variants, false, hasModel);
            reducedTriangles = triangles(variants, true, hasModel);
            this.retired = retired;
        }

        void submitted(TrackStaticMesh.PageDomain domain, int triangles) {
            drawn = domain == TrackStaticMesh.PageDomain.REDUCED_TRACK ? "LOD1" : "LOD0";
            drawnTriangles += triangles;
        }

        private static String triangles(ClientTrackCache.OrdinaryChunk variants, boolean reduced, boolean hasModel) {
            var mesh = variants.mesh(reduced);
            if (mesh != null) return Long.toString(mesh.triangleCount());
            if (reduced && (!hasModel || (variants.full != null && variants.full.source() == TrackRenderStats.NATIVE))) {
                return "unavailable";
            }
            long comparison = variants.comparisonTriangles(reduced);
            if (variants.failed(reduced) || comparison == ClientTrackCache.OrdinaryChunk.COMPARISON_FAILED) return "failed";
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
        var sample = new Sample(entry, chunk, variants, hasModel, display != null && variants.active == null);
        samples.add(sample);
        if (display != null) byMesh.put(display, sample);
    }

    Sample sample(TrackStaticMesh mesh) { return byMesh.get(mesh); }

    void log() {
        for (var sample : samples) {
            LOGGER.info("Track LOD detail [world] track={} chunk={},{} model={} geometry={} start={} end={} distance={} "
                            + "requested={} drawn={} drawnTris={} lod0Tris={} lod1Tris={} retired={}",
                    sample.track.id(), sample.chunk.x, sample.chunk.z, sample.track.modelId(), sample.geometry,
                    sample.track.start(), sample.track.end(), String.format(Locale.ROOT, "%.2f", sample.distance),
                    sample.preferReduced ? "LOD1" : "LOD0", sample.drawn, sample.drawnTriangles,
                    sample.fullTriangles, sample.reducedTriangles, sample.retired);
        }
    }
}
