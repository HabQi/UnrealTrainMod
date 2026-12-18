/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import static com.unrealtrainmod.client.track.TrackRenderStats.avg;

import com.unrealtrainmod.client.StaticModelShader;
import com.unrealtrainmod.client.compat.iris.IrisCompat;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.track.mesh.RailInstanceLayout;
import it.unimi.dsi.fastutil.objects.Reference2LongOpenHashMap;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Set;
import net.minecraft.client.renderer.RenderType;
import org.slf4j.Logger;

/** One rail atlas, pack model or native turnout tier in one view's statistics window. */
final class TrackInstanceStats {
    record Key(String id, int lod, SubmissionStats.Kind kind) {}
    private record Group(long region, RenderType type, IndexedMesh mesh) {}

    private final Key key;
    private final Set<IndexedMesh> sources = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<Group> groups = new HashSet<>();
    private final Reference2LongOpenHashMap<RailInstanceLayout.Batch> splitReferences = new Reference2LongOpenHashMap<>();
    private long candidates, submitted, sourceMeshes, regionGroups, draws;
    private long sampled, visible, culledTriangles;
    private long instanceDraws, instances, fallbackDraws, pendingFrames, drawFailures;
    private long singletons, staticDraws, indirectDraws, staticChunks;
    private boolean pending;
    private final Set<String> reasons = new HashSet<>();
    private long expandedTriangles, sharedTriangles, expandedBytes, sharedBytes, lightBytes;

    final SubmissionStats.Counter counter;
    TrackInstanceStats(Key key, SubmissionStats.Counter counter) { this.key = key; this.counter = counter; }

    void requested(RailPageSource source) {
        if (source.fallback != null) {
            if (reasons.add(source.fallback)) counter.instanceReasons.add(source.fallback);
        } else if (!source.ready) pending = true;
    }

    void drawFailed() {
        drawFailures++;
        reasons.add("draw_failed");
        counter.instanceReasons.add("draw_failed");
    }

    void candidate(RailInstanceLayout.Group group) {
        for (var batch : group.batches()) candidates += batch.layout().placements().size();
    }

    void turnoutCandidate(RailTrackGpuMesh rail) {
        if (!rail.canInstanceTrack()) {
            staticChunks++;
            String reason = !PackRailLayouts.TURNOUTS ? "disabled" : "unsupported_layout";
            if (reasons.add(reason)) counter.instanceReasons.add(reason);
            return;
        }
        candidate(rail.instances);
        for (var batch : rail.instances.batches()) {
            if (batch.layout().placements().size() == 1) singletons++;
        }
    }

    void staticDraw() { staticDraws++; }

    void submitted(RailInstanceLayout.Batch batch, TrackStaticBuffers.Range range, boolean firstInDraw, boolean indirect) {
        var page = range.page();
        var mesh = batch.source().mesh();
        int stride, indexSize;
        if (page.instances != null) {
            if (firstInDraw) instanceDraws++;
            if (firstInDraw && indirect) indirectDraws++;
            instances += range.count() / mesh.indices().length;
            boolean iris = page.instances.iris;
            stride = iris ? IrisCompat.entityVertexSize() : DefaultVertexFormat.NEW_ENTITY.getVertexSize();
            indexSize = iris ? 0 : page.light.byteSize() / Integer.BYTES <= 65_536 ? Short.BYTES : Integer.BYTES;
        } else {
            if (firstInDraw) fallbackDraws++;
            stride = page.buffer.getFormat().getVertexSize();
            indexSize = page.buffer.indexSize();
        }
        if (firstInDraw) draws++;
        expandedTriangles += range.count() / 3;
        expandedBytes += (long)range.storedVertices() * stride + (long)range.count() * indexSize;
        lightBytes += (long)range.storedVertices() * Integer.BYTES;

        // Native GpuModel uses uint indices. Iris stores one extended vertex per index.
        if ((page.instances != null || key.kind == SubmissionStats.Kind.R3 || key.kind == SubmissionStats.Kind.R4)
                && sources.add(mesh)) {
            sharedTriangles += mesh.indices().length / 3;
            sharedBytes += indexSize == 0 ? (long)mesh.indices().length * stride
                    : (long)mesh.colors().length * StaticModelShader.FORMAT.getVertexSize()
                            + (long)mesh.indices().length * Integer.BYTES;
        }
        groups.add(new Group(page.chunk, page.type, mesh));

        // A static fallback page can split a module. Credit the layout only once,
        // when all its original references have actually reached the GPU in this view.
        int count = batch.layout().placements().size();
        long expected = (long)count * mesh.indices().length;
        if (range.count() == expected || splitReferences.addTo(batch, range.count()) + range.count() == expected) {
            submitted += count;
        }
    }

    void visibility(int inputs, int kept, int triangles) {
        counter.inputs += inputs;
        counter.visible += kept;
        counter.culledTris += (long)(inputs - kept) * triangles;
        sampled += inputs;
        visible += kept;
        culledTriangles += (long)(inputs - kept) * triangles;
    }

    void endFrame() {
        if (pending) pendingFrames++;
        pending = false;
        sourceMeshes += sources.size();
        regionGroups += groups.size();
        sources.clear();
        groups.clear();
        splitReferences.clear();
    }

    void log(Logger logger, String scene, String path, int frames) {
        if (key.kind == SubmissionStats.Kind.TURNOUT) return;
        if (key.kind.packTurnout()) {
            logger.info("Track pack turnout instances [{}] path={} source={} model={} lod={} enabled={} frames={} "
                            + "perFrame candidates={} submitted={} instances={} sourceMeshes={} singletons={} "
                            + "instanceDraws={} indirect={} staticDraws={} fallbackDraws={} staticChunks={} "
                            + "sharedBytes={} poseBytes={} lightBytes={} window geometryPendingFrames={} drawFailures={} "
                            + "reasons={} sampleInputs={} sampleVisible={} sampleCulledTris={}",
                    scene, path, key.kind, key.id, key.lod, PackRailLayouts.TURNOUTS, frames,
                    avg(candidates, frames), avg(submitted, frames), avg(instances, frames), avg(sourceMeshes, frames),
                    avg(singletons, frames), avg(instanceDraws, frames), avg(indirectDraws, frames),
                    avg(staticDraws + fallbackDraws, frames), avg(fallbackDraws, frames), avg(staticChunks, frames),
                    sharedBytes / frames, instances * RailInstanceBuffer.STRIDE / frames, lightBytes / frames,
                    pendingFrames, drawFailures, reasons, sampled, visible, culledTriangles);
            return;
        }
        if (key.kind == SubmissionStats.Kind.IR || key.kind == SubmissionStats.Kind.RTM) {
            logger.info("Track pack instances [{}] path={} model={} lod={} frames={} perFrame candidates={} "
                            + "submitted={} instanceDraws={} instances={} fallbackDraws={} triangles={} "
                            + "sharedBytes={} poseBytes={} lightBytes={} window geometryPendingFrames={} "
                            + "drawFailures={} reasons={} sampleInputs={} sampleVisible={} sampleCulledTris={}",
                    scene, path, key.id, key.lod, frames, avg(candidates, frames), avg(submitted, frames),
                    avg(instanceDraws, frames), avg(instances, frames), avg(fallbackDraws, frames),
                    avg(expandedTriangles, frames), sharedBytes / frames, instances * RailInstanceBuffer.STRIDE / frames,
                    lightBytes / frames, pendingFrames, drawFailures, reasons, sampled, visible, culledTriangles);
            return;
        }
        logger.info("Track instances [{}] path={} texture={} lod={} window frames={} draws={} instances={} "
                        + "geometryPendingFrames={} drawFailures={} fallbackDraws={} reasons={} sampleInputs={} sampleVisible={} sampleCulledTris={}",
                scene, path, key.id, key.lod, frames, instanceDraws, instances, pendingFrames, drawFailures, fallbackDraws, reasons,
                sampled, visible, culledTriangles);
        logger.info("Track instance potential [{}] path={} texture={} lod={} perFrame candidateInstances={} "
                        + "submittedInstances={} sourceMeshes={} regionGroups={} draws={} expandedTriangles={} "
                        + "sharedTriangles={} expandedBytes={} sharedBytes={} instanceBytes={} lightBytes={}",
                scene, path, key.id, key.lod, avg(candidates, frames), avg(submitted, frames), avg(sourceMeshes, frames),
                avg(regionGroups, frames), avg(draws, frames), avg(expandedTriangles, frames), avg(sharedTriangles, frames),
                expandedBytes / frames, sharedBytes / frames, instances * RailInstanceBuffer.STRIDE / frames, lightBytes / frames);
    }
}
