/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import static com.unrealtrainmod.client.track.TrackRenderStats.avg;
import static com.unrealtrainmod.client.track.SubmissionStats.ms;

import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Set;
import org.slf4j.Logger;

/** Per-view window. Geometry residency is shared between views and must not be summed across them. */
final class TurnoutInstanceStats {
    private final NativeTurnoutStats[] models = NativeTurnoutStats.IDS.stream()
            .map(id -> new NativeTurnoutStats()).toArray(NativeTurnoutStats[]::new);
    private final Set<RailPageSource> meshes = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<String> reasons = new HashSet<>();
    private long original, projected, all, placements, sources, singles, skipped, waiting, overruns;
    private long regional, estimated, switchTies, storageTies, staticBuckets, mixedBuckets, compactBuckets, savedBytes;
    private long staticDraws, instanceDraws, instances, expanded, failed, shared, poses, boxes, light, residual, upload;
    private long cacheHits, planBuilds, inputRanges, staticSpans, programSwitches;
    long resolveNanos;

    void plan(TurnoutBatching.Plan plan, boolean hit) {
        if (hit) cacheHits++; else planBuilds++;
        placements += plan.placements;
        sources += plan.sources;
        singles += plan.singletons;
        original += plan.original;
        regional += plan.regional;
        estimated += plan.estimated;
        switchTies += plan.switchTies;
        storageTies += plan.storageTies;
        savedBytes += plan.savedBytes;
        staticBuckets += plan.staticBuckets;
        mixedBuckets += plan.mixedBuckets;
        compactBuckets += plan.compactBuckets;
        projected += plan.projected;
        all += plan.all;
        skipped += plan.overBudget;
        overruns += plan.transitionOverruns;
        waiting += plan.waiting;
        if (plan.reason != null) reasons.add(plan.reason);
    }

    void draw(TrackStaticBuffers.Page page, int references, int inputs, int spans, int expandedInputs, int switches) {
        inputRanges += inputs;
        staticSpans += spans;
        expanded += expandedInputs;
        programSwitches += switches;
        if (page.instances == null) staticDraws++;
        else {
            instanceDraws++;
            instances += references / page.instances.references;
        }
    }

    NativeTurnoutStats model(String id) { return models[NativeTurnoutStats.IDS.indexOf(id)]; }

    void submitted(TrackStaticMesh owner, int triangles) {
        var mesh = (RailTrackGpuMesh)owner;
        models[mesh.turnoutIndex].submitted[mesh.pageDomain().trackTier()] += triangles;
    }

    void failure() { failed++; }

    void uploaded(TrackStaticBuffers.Page page) {
        if (!fixed(page)) return;
        upload += page.byteSize();
        for (int i = 0; i < models.length; i++) models[i].upload(page.turnoutBytes[i]);
    }

    private static boolean fixed(TrackStaticBuffers.Page page) {
        return page.domain.nativeFixed();
    }

    void page(TrackStaticBuffers.Page page) {
        if (!fixed(page)) return;
        for (int i = 0; i < models.length; i++) {
            if (page.turnoutBytes[i] > 0) models[i].page(page, page.turnoutBytes[i]);
        }
        light += page.light.byteSize();
        if (page.instances == null) residual += page.vertexBytes + (long)page.indexBytes;
        else {
            if (meshes.add(page.instances)) shared += page.instances.residentBytes();
            boxes += page.poses.boundsBytes();
            poses += page.vertexBytes - page.poses.boundsBytes();
        }
    }

    void endView() {
        meshes.clear();
        for (var model : models) model.endView();
    }

    void log(Logger logger, String scene, String path, int frames, SubmissionStats.Counter fixed) {
        for (int i = 0; i < models.length; i++) models[i].log(logger, scene, NativeTurnoutStats.IDS.get(i), frames);
        if (cacheHits + planBuilds + staticDraws + instanceDraws + failed + upload + residual + shared == 0) return;
        if (TurnoutParts.ENABLED) logger.info("Native turnout potential [{}] path={} perFrame inputs={} sourceGroups={} repeatPct={} "
                        + "originalCalls={} allCandidateCalls={} selectedCalls={} singletons={} overBudget={} budgetOverruns={} "
                        + "regionalCalls={} estimatedBuckets={} switchTieSkips={} storageTieSkips={} staticBuckets={} "
                        + "mixedBuckets={} instanceBuckets={} estimatedSavedBytes={}",
                scene, path, avg(placements,frames), avg(sources,frames),
                placements == 0 ? "n/a" : 100.0*(placements-sources)/placements, avg(original,frames),
                avg(all,frames), avg(projected,frames), avg(singles,frames), avg(skipped,frames), overruns,
                avg(regional,frames), avg(estimated,frames), avg(switchTies,frames), avg(storageTies,frames),
                avg(staticBuckets,frames), avg(mixedBuckets,frames), avg(compactBuckets,frames), savedBytes / frames);
        logger.info("Native turnout instances [{}] path={} mode={} enabled={} frames={} perFrame instanceDraws={} "
                        + "instances={} staticDraws={} expandedRanges={} waitingParts={} windowFailures={} reasons={}",
                scene, path, TurnoutParts.MODE, TurnoutParts.ENABLED, frames, avg(instanceDraws,frames), avg(instances,frames),
                avg(staticDraws,frames), avg(expanded,frames), avg(waiting,frames), failed, reasons);
        logger.info("Native turnout batching [{}] path={} mode={} regional={} optimized={} frames={} "
                        + "windowPlanHits={} windowPlanBuilds={} perFrame inputRanges={} staticSpans={} calls={} "
                        + "programSwitches={} shaderApplies={} resolveMs={} cpuDrawMs={} gpuDrawMs={} gpuSamples={}",
                scene, path, TurnoutParts.MODE, TurnoutParts.REGIONAL, RailInstanceBuffer.OPTIMIZE, frames,
                cacheHits, planBuilds, avg(inputRanges, frames), avg(staticSpans, frames),
                avg(instanceDraws + staticDraws, frames), avg(programSwitches, frames), avg(fixed.applies, frames),
                TurnoutParts.REGIONAL ? ms(resolveNanos, frames) : "n/a", ms(fixed.cpu, frames),
                ms(fixed.gpu, fixed.gpuViews), fixed.gpuViews);
        logger.info("Native turnout storage [{}] path={} sharedBytes={} poseBytes={} boundsBytes={} lightBytes={} "
                        + "staticGeometryBytes={} windowPageUploadBytes={}",
                scene, path, shared/frames, poses/frames, boxes/frames, light/frames, residual/frames, upload);
    }
}
