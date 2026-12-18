/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.renderer.instancing;

import com.unrealtrainmod.client.GpuMemory;
import com.mojang.blaze3d.systems.RenderSystem;
import com.unrealtrainmod.client.ClientConfig;
import com.unrealtrainmod.client.RenderCategory;
import com.unrealtrainmod.client.model.PartSelection;
import com.unrealtrainmod.vehicle.VehicleCatalog;
import com.unrealtrainmod.compat.rtm.script.VehicleScriptManager;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import net.minecraft.resources.ResourceLocation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Five-second per-scene windows. CPU scopes overlap; GPU spans are sampled separately per pass. */
public final class InstancingStats implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("UnrealTrainMod/Instancing");
    private static final long LOG_INTERVAL = 5_000_000_000L;
    private static final long IDLE_RESET = 1_000_000_000L;

    private static final class Counters {
        long requests, cutout, mixed, groups, covered, gpuCalls, fallback, translucentCalls, binds, switches;
        long vehicles, rigidVehicles, reducedVehicles, scripts, opaqueTris, translucentTris, bytes;
        long irStaticGroups, irAnimatedGroups, irStaticCutout, irAnimatedCutout;
        long stateSetups, textureRebinds, matrixUpdates;
        long rangeCallsBefore, rangeCallsAfter, decalCalls, decalTris;
        long mdiCalls, mdiCommands, mdiHiZ, mdiPose, mdiFallback, commandBytes;
        long candidates, candidateCommands, skippedPairs, untestedPairs, passThrough, unified;
        long promoted, poseRows, sharedRows, planning, submission, setup, bind, shaderSwitch, texture;
        long pairs, bridges, sharedFrames, perMeshFrames, arrayBinds, layouts, geometryChanges, sourceChanges, releases;
        long capture, arrayBind, indirectFinish, arrayRelease, restore;
        long rangePoseIds, rangeSignature, rangeBucket, rangeSort, rangeJoin, rangeCleanup;
        long rangeSnapshots, rangePoses, rangeValues, rangeBuckets, commandGrowth, signatureGrowth, bucketGrowth;
        long snapshotCopies, snapshotReuses, poseKeyGrowth;
        long group, rangeMerge, pack, upload, opaque, translucent, entity, pose, submit, script, enqueue;

        void add(Counters c) {
            requests+=c.requests; cutout+=c.cutout; mixed+=c.mixed; groups+=c.groups; covered+=c.covered;
            gpuCalls+=c.gpuCalls; fallback+=c.fallback; translucentCalls+=c.translucentCalls;
            binds+=c.binds; switches+=c.switches; vehicles+=c.vehicles; rigidVehicles+=c.rigidVehicles; scripts+=c.scripts;
            reducedVehicles+=c.reducedVehicles;
            opaqueTris+=c.opaqueTris; translucentTris+=c.translucentTris; bytes+=c.bytes;
            irStaticGroups+=c.irStaticGroups; irAnimatedGroups+=c.irAnimatedGroups;
            irStaticCutout+=c.irStaticCutout; irAnimatedCutout+=c.irAnimatedCutout;
            stateSetups+=c.stateSetups; textureRebinds+=c.textureRebinds; matrixUpdates+=c.matrixUpdates;
            decalCalls+=c.decalCalls; decalTris+=c.decalTris;
            mdiCalls+=c.mdiCalls; mdiCommands+=c.mdiCommands; mdiHiZ+=c.mdiHiZ;
            mdiPose+=c.mdiPose; mdiFallback+=c.mdiFallback; commandBytes+=c.commandBytes;
            candidates+=c.candidates; candidateCommands+=c.candidateCommands; skippedPairs+=c.skippedPairs;
            untestedPairs+=c.untestedPairs; passThrough+=c.passThrough; unified+=c.unified;
            promoted+=c.promoted; poseRows+=c.poseRows; sharedRows+=c.sharedRows;
            planning+=c.planning; submission+=c.submission; setup+=c.setup; bind+=c.bind;
            shaderSwitch+=c.shaderSwitch; texture+=c.texture;
            pairs+=c.pairs; bridges+=c.bridges; sharedFrames+=c.sharedFrames; perMeshFrames+=c.perMeshFrames;
            arrayBinds+=c.arrayBinds; layouts+=c.layouts; geometryChanges+=c.geometryChanges;
            sourceChanges+=c.sourceChanges; releases+=c.releases;
            capture+=c.capture; arrayBind+=c.arrayBind; indirectFinish+=c.indirectFinish;
            arrayRelease+=c.arrayRelease; restore+=c.restore;
            rangeCallsBefore+=c.rangeCallsBefore; rangeCallsAfter+=c.rangeCallsAfter;
            rangePoseIds+=c.rangePoseIds; rangeSignature+=c.rangeSignature; rangeBucket+=c.rangeBucket;
            rangeSort+=c.rangeSort; rangeJoin+=c.rangeJoin; rangeCleanup+=c.rangeCleanup;
            rangeSnapshots+=c.rangeSnapshots; rangePoses+=c.rangePoses; rangeValues+=c.rangeValues; rangeBuckets+=c.rangeBuckets;
            commandGrowth+=c.commandGrowth; signatureGrowth+=c.signatureGrowth; bucketGrowth+=c.bucketGrowth;
            snapshotCopies+=c.snapshotCopies; snapshotReuses+=c.snapshotReuses; poseKeyGrowth+=c.poseKeyGrowth;
            group+=c.group; rangeMerge+=c.rangeMerge; pack+=c.pack; upload+=c.upload; opaque+=c.opaque; translucent+=c.translucent;
            entity+=c.entity; pose+=c.pose; submit+=c.submit; script+=c.script; enqueue+=c.enqueue;
        }
    }

    private Counters frame = new Counters(), window = new Counters();
    private final Map<ResourceLocation, Integer> models = new LinkedHashMap<>();
    private final Map<ResourceLocation, Long> windowModels = new LinkedHashMap<>();
    private final Map<String, Long> fallbackCommands = new LinkedHashMap<>(), unavailableFrames = new LinkedHashMap<>();
    private int frames;
    private long windowStart, lastFrame, windowId;
    private String transparency = "";
    private VehicleGpuTimer opaqueTimer, translucentTimer;
    private long maxOpaque, maxTranslucent, maxEntity;
    private long gpuOpaque, maxGpuOpaque, gpuTranslucent, maxGpuTranslucent;
    private int opaqueSamples, translucentSamples;
    private long prewarmCalls, prewarmNanos, prewarmFailures;

    public void beginFrame() {
        long now = System.nanoTime();
        String mode = GpuMemory.transparency() == ClientConfig.TranslucentRenderMode.PERFORMANCE
                ? "staticMaterial" : "sorted";
        if (windowStart == 0 || now - lastFrame > IDLE_RESET
                || !transparency.equals(mode)) {
            transparency = mode;
            resetWindow(now);
        }
        frame = new Counters();
        models.clear();
        if (opaqueTimer == null) {
            opaqueTimer = new VehicleGpuTimer(true);
            translucentTimer = new VehicleGpuTimer(false);
        }
    }

    public void vehicle(ResourceLocation model) { frame.vehicles++; models.merge(model, 1, Integer::sum); }
    public void rigidVehicle(boolean reduced) {
        if (reduced) frame.reducedVehicles++;
        else frame.rigidVehicles++;
    }
    public void addEntity(long nanos) { frame.entity += nanos; }
    public void addPose(long nanos) { frame.pose += nanos; }
    public void addSubmission(long nanos) { frame.submit += nanos; }
    public void addScript(long nanos) { frame.scripts++; frame.script += nanos; }
    public void addEnqueue(long nanos) { frame.enqueue += nanos; }
    public void snapshotCapture(boolean reused) {
        if (reused) frame.snapshotReuses++;
        else frame.snapshotCopies++;
    }
    public void request(RenderCategory category) {
        frame.requests++;
        if (category == RenderCategory.CUTOUT) frame.cutout++;
        else if (category == RenderCategory.MIXED) frame.mixed++;
    }
    public void decal(int instances, int indices) {
        frame.decalCalls++;
        frame.decalTris += (long)(indices / 3) * instances;
    }
    public void gpuDraw(int indices) { frame.gpuCalls++; frame.opaqueTris += indices / 3; }
    public long opaqueGpuCalls() { return frame.groups + frame.gpuCalls; }
    public void fallbackDraw(int indices) { frame.fallback++; frame.opaqueTris += indices / 3; }
    public void translucentDraw(int triangles) { frame.translucentCalls++; frame.translucentTris += triangles; }
    public void instancedDraw(int instances, int indices, int coveredRequests) {
        frame.groups++;
        frame.covered += coveredRequests;
        frame.opaqueTris += (long)(indices / 3) * instances;
    }
    public void addGrouping(long nanos) { frame.group += nanos; }
    public void commandBytes(int bytes) { frame.commandBytes += bytes; }
    public void mdiPlanning(long nanos, boolean unified, String unavailable) {
        frame.planning += nanos;
        if (unified) frame.unified++;
        if (unavailable != null) unavailableFrames.merge(unavailable, 1L, Long::sum);
    }
    public void mdiCandidate(int commands, boolean skipped) {
        frame.candidates++;
        frame.candidateCommands += commands;
        if (skipped) frame.skippedPairs++;
    }
    public void mdiUntestedPair() { frame.untestedPairs++; }
    public void skippedPair() { frame.skippedPairs++; }
    public void bridged() { frame.bridges++; }
    public void stateCapture(long nanos) { frame.capture += nanos; }
    public void stateRestore(long nanos) { frame.restore += nanos; }
    public void instanceArray(VehicleInstanceArray array, long finishNanos, long releaseNanos) {
        if (array.usedShared()) frame.sharedFrames++;
        else if (array.releases > 0) frame.perMeshFrames++;
        frame.arrayBinds += array.binds;
        frame.layouts += array.layouts;
        frame.geometryChanges += array.geometryChanges;
        frame.sourceChanges += array.sourceChanges;
        frame.releases += array.releases;
        frame.arrayBind += array.bindNanos;
        frame.indirectFinish += finishNanos;
        frame.arrayRelease += releaseNanos;
    }
    public void promoted(int commands) { frame.promoted += commands; }
    public void poseRows(int rows, int shared) {
        frame.poseRows += rows;
        frame.sharedRows += shared;
    }
    public void mdiSubmission(long nanos) { frame.submission += nanos; }
    public void stateTimes(long setup, long bind, long shaderSwitch, long texture) {
        frame.setup += setup;
        frame.bind += bind;
        frame.shaderSwitch += shaderSwitch;
        frame.texture += texture;
    }
    public void mdiFallback(int commands, String reason) {
        frame.mdiFallback += commands;
        fallbackCommands.merge(reason, (long) commands, Long::sum);
    }
    public void mdi(int commands, boolean multiPose, boolean attributes, boolean visibility,
                    boolean untested, int covered, long triangles) {
        frame.mdiCalls++;
        if (commands == 2) frame.pairs++;
        frame.mdiCommands += commands;
        if (visibility) frame.mdiHiZ++;
        if (multiPose) frame.mdiPose++;
        if (untested) frame.passThrough++;
        frame.opaqueTris += triangles;
        if (attributes) {
            frame.groups++;
            frame.covered += covered;
        } else frame.gpuCalls++;
    }
    public void addRangeMerge(int before, int after, long nanos) {
        frame.rangeCallsBefore += before;
        frame.rangeCallsAfter += after;
        frame.rangeMerge += nanos;
    }
    public void addRangePhases(long poseIds, long signature, long bucket, long sort, long join) {
        frame.rangePoseIds += poseIds;
        frame.rangeSignature += signature;
        frame.rangeBucket += bucket;
        frame.rangeSort += sort;
        frame.rangeJoin += join;
    }
    public void addRangeWork(int snapshots, int poses, int values, int buckets,
                             int commandsGrown, int signaturesGrown, int bucketsGrown, int poseKeysGrown) {
        frame.rangeSnapshots += snapshots;
        frame.rangePoses += poses;
        frame.rangeValues += values;
        frame.rangeBuckets += buckets;
        frame.commandGrowth += commandsGrown;
        frame.signatureGrowth += signaturesGrown;
        frame.bucketGrowth += bucketsGrown;
        frame.poseKeyGrowth += poseKeysGrown;
    }
    public void addRangeCleanup(long nanos) {
        frame.rangeCleanup += nanos;
        frame.rangeMerge += nanos;
    }
    public void addPacking(long nanos) { frame.pack += nanos; }
    public void addOpaque(long nanos) { frame.opaque += nanos; }
    public void addTranslucent(long nanos) { frame.translucent += nanos; }
    public void addShaderCounts(int binds, int switches) { frame.binds += binds; frame.switches += switches; }
    public void addOpaqueStateCounts(int setups, int textures, int matrices) {
        frame.stateSetups += setups;
        frame.textureRebinds += textures;
        frame.matrixUpdates += matrices;
    }
    /** Enabled IR selection submissions, before native instancing; not a second GPU draw count. */
    public void irSelection(PartSelection selection, boolean animated, int lights) {
        int cutout = 0;
        boolean visible = false;
        for (var batch : selection.batches()) {
            if (!batch.lightLayer().enabled(lights)) continue;
            visible = true;
            if (batch.category() == RenderCategory.CUTOUT) cutout++;
        }
        if (!visible) return;
        if (animated) { frame.irAnimatedGroups++; frame.irAnimatedCutout += cutout; }
        else { frame.irStaticGroups++; frame.irStaticCutout += cutout; }
    }
    public void addUpload(int bytes, long nanos) { frame.bytes += bytes; frame.upload += nanos; }

    public void beginGpu(boolean opaque) {
        (opaque ? opaqueTimer : translucentTimer).begin(windowId, this);
    }

    public void endGpu(boolean opaque, boolean completed) {
        boolean drawn = opaque ? frame.groups + frame.gpuCalls + frame.fallback > 0 : frame.translucentCalls > 0;
        (opaque ? opaqueTimer : translucentTimer).end(completed && drawn);
    }

    void gpuSample(boolean opaque, long nanos) {
        if (opaque) {
            gpuOpaque += nanos;
            maxGpuOpaque = Math.max(maxGpuOpaque, nanos);
            opaqueSamples++;
        } else {
            gpuTranslucent += nanos;
            maxGpuTranslucent = Math.max(maxGpuTranslucent, nanos);
            translucentSamples++;
        }
    }

    public void endFrame(String scene) {
        if (scene.equals("world")) {
            var prewarm = VehicleScriptManager.drainPrewarmMetrics();
            prewarmCalls += prewarm.calls();
            prewarmNanos += prewarm.nanos();
            prewarmFailures += prewarm.failures();
        }
        frames++;
        window.add(frame);
        maxOpaque = Math.max(maxOpaque, frame.opaque);
        maxTranslucent = Math.max(maxTranslucent, frame.translucent);
        maxEntity = Math.max(maxEntity, frame.entity);
        models.forEach((model,count) -> windowModels.merge(model, (long)count, Long::sum));
        long now = System.nanoTime();
        lastFrame = now;
        if (now - windowStart < LOG_INTERVAL) return;
        LOGGER.info("Vehicle render [{}] frames={} window={}ms fpsEstimate={} frameAvg={}ms transparency={} "
                        + "| perFrame vehicles={} rigidVehicles={} reducedVehicles={} requests={} cutout={} mixed={} groups={} covered={} gpuCalls={} cpuFallback={} "
                        + "opaqueCalls={} decalCalls={} decalTris={} rangeCallsBefore={} rangeCallsAfter={} rangeCallsSaved={} translucentCalls={} "
                        + "opaqueTris={} translucentTris={} shaderBinds={} shaderSwitches={} upload={}B scriptCalls={} "
                        + "| cpu entity={} pose={} submit={} script={} enqueue={} opaque={} translucent={} group={} rangeMerge={} pack={} upload={} ms/frame "
                        + "maxEntity={}ms maxOpaque={}ms maxTranslucent={}ms "
                        + "| gpuOpaque={} samples={} avg={} max={} gpuTranslucent={} samples={} avg={} max={} "
                        + "| ir staticGroups={} animatedGroups={} staticCutout={} animatedCutout={} "
                        + "| opaqueState setups={} textureRebinds={} matrixUpdates={} "
                        + "| sharedPrewarm calls={} total={}ms failures={} | models={}",
                scene, frames, ms(now-windowStart),
                String.format(Locale.ROOT, "%.1f", frames * 1_000_000_000d / (now-windowStart)),
                ms((now-windowStart)/frames), transparency,
                avg(window.vehicles), avg(window.rigidVehicles), avg(window.reducedVehicles), avg(window.requests),
                avg(window.cutout), avg(window.mixed), avg(window.groups), avg(window.covered),
                avg(window.gpuCalls), avg(window.fallback), avg(window.groups+window.gpuCalls+window.fallback),
                avg(window.decalCalls), avg(window.decalTris), avg(window.rangeCallsBefore), avg(window.rangeCallsAfter), avg(window.rangeCallsBefore-window.rangeCallsAfter),
                avg(window.translucentCalls), avg(window.opaqueTris), avg(window.translucentTris), avg(window.binds),
                avg(window.switches), avg(window.bytes), avg(window.scripts),
                ms(window.entity/frames), ms(window.pose/frames), ms(window.submit/frames), ms(window.script/frames),
                ms(window.enqueue/frames), ms(window.opaque/frames), ms(window.translucent/frames),
                ms(window.group/frames), ms(window.rangeMerge/frames), ms(window.pack/frames), ms(window.upload/frames),
                ms(maxEntity), ms(maxOpaque), ms(maxTranslucent),
                gpuState(opaqueSamples), opaqueSamples, sampleMs(gpuOpaque, opaqueSamples), sampleMs(maxGpuOpaque, opaqueSamples == 0 ? 0 : 1),
                gpuState(translucentSamples), translucentSamples, sampleMs(gpuTranslucent, translucentSamples),
                sampleMs(maxGpuTranslucent, translucentSamples == 0 ? 0 : 1),
                avg(window.irStaticGroups), avg(window.irAnimatedGroups), avg(window.irStaticCutout), avg(window.irAnimatedCutout),
                avg(window.stateSetups), avg(window.textureRebinds), avg(window.matrixUpdates),
                prewarmCalls, ms(prewarmNanos), prewarmFailures, modelSummary());
        if (window.rangeCallsBefore > 0) {
            if (scene.equals("world")) {
                long after = window.groups + window.gpuCalls;
                long saved = window.mdiCommands - window.mdiCalls;
                LOGGER.info("Vehicle MDI [native/world] enabled={} frames={} perFrame callsBefore={} callsAfter={} "
                                + "callsSaved={} mdiCalls={} mdiCommands={} hiZCalls={} multiPoseCalls={} fallbackCommands={} "
                                + "cpuCommandBytes={} packCpuMs={} uploadCpuMs={} opaqueCpuMs={} opaqueGpuMs={} plan={}",
                        VehicleIndirect.ENABLED, frames, avg(after + saved), avg(after), avg(saved), avg(window.mdiCalls),
                        avg(window.mdiCommands), avg(window.mdiHiZ), avg(window.mdiPose), avg(window.mdiFallback),
                        avg(window.commandBytes), ms(window.pack / frames), ms(window.upload / frames),
                        ms(window.opaque / frames), opaqueSamples == 0 ? "n/a" : ms(gpuOpaque / opaqueSamples), VehicleIndirect.PLAN);
                LOGGER.info("Vehicle MDI plan [native/world] plan={} frames={} unifiedFrames={} "
                                + "| perFrame candidateBatches={} candidateCommands={} skippedPairs={} untestedPairs={} passThroughCalls={} "
                                + "promotedCommands={} poseRows={} sharedPoseRows={} reusedPoseRows={} "
                                + "shaderBinds={} shaderSwitches={} stateSetups={} textureRebinds={} matrixUpdates={} "
                                + "| planCpuMs={} packCpuMs={} uploadCpuMs={} submitCpuMs={} stateSetupCpuMs={} "
                                + "shaderBindCpuMs={} shaderSwitchCpuMs={} textureRebindCpuMs={} "
                                + "| window fallbackCommandsByReason={} unavailableFrames={}",
                        VehicleIndirect.PLAN, frames, window.unified, avg(window.candidates), avg(window.candidateCommands),
                        avg(window.skippedPairs), avg(window.untestedPairs), avg(window.passThrough),
                        avg(window.promoted), avg(window.poseRows), avg(window.sharedRows), avg(window.promoted - window.sharedRows),
                        avg(window.binds), avg(window.switches), avg(window.stateSetups), avg(window.textureRebinds), avg(window.matrixUpdates),
                        ms(window.planning / frames), ms(window.pack / frames), ms(window.upload / frames), ms(window.submission / frames),
                        ms(window.setup / frames), ms(window.bind / frames), ms(window.shaderSwitch / frames), ms(window.texture / frames),
                        fallbackCommands.toString(), unavailableFrames.toString());
                // Range cleanup is already part of rangeMerge. VAO binding and shader timings are within submission.
                long other = window.opaque - window.capture - window.group - window.rangeMerge - window.planning
                        - window.pack - window.upload - window.submission - window.indirectFinish - window.arrayRelease
                        - window.restore;
                LOGGER.info("Vehicle VAO [native/world] plan={} sharedRequested={} frames={} sharedFrames={} perMeshFrames={} "
                                + "layoutBuilds={} | perFrame instanceBinds={} geometryChanges={} sourceChanges={} vaoReleases={} "
                                + "pairCalls={} bridgedSingles={} | captureCpuMs={} vaoBindCpuMs={} indirectFinishCpuMs={} "
                                + "vaoReleaseCpuMs={} rangeCleanupCpuMs={} restoreCpuMs={} otherCpuMs={}",
                        VehicleIndirect.PLAN, VehicleIndirect.SHARED_VAO, frames, window.sharedFrames, window.perMeshFrames,
                        window.layouts, avg(window.arrayBinds), avg(window.geometryChanges), avg(window.sourceChanges),
                        avg(window.releases), avg(window.pairs), avg(window.bridges), ms(window.capture / frames),
                        ms(window.arrayBind / frames), ms(window.indirectFinish / frames), ms(window.arrayRelease / frames),
                        ms(window.rangeCleanup / frames), ms(window.restore / frames), ms(other / frames));
            }
            LOGGER.info("Vehicle range [{}] | cpu poseIds={} signature={} bucket={} sort={} merge={} cleanup={} ms/frame "
                            + "| perFrame poseSnapshots={} poseStates={} instanceValues={} buckets={} snapshotCopies={} snapshotReuses={} "
                            + "| window poolGrowth commands={} signatures={} buckets={} poseKeys={}",
                    scene, ms(window.rangePoseIds/frames), ms(window.rangeSignature/frames), ms(window.rangeBucket/frames),
                    ms(window.rangeSort/frames), ms(window.rangeJoin/frames), ms(window.rangeCleanup/frames),
                    avg(window.rangeSnapshots), avg(window.rangePoses), avg(window.rangeValues), avg(window.rangeBuckets),
                    avg(window.snapshotCopies), avg(window.snapshotReuses),
                    window.commandGrowth, window.signatureGrowth, window.bucketGrowth, window.poseKeyGrowth);
        }
        resetWindow(now);
    }

    private String modelSummary() {
        var result = new LinkedHashMap<String, String>();
        windowModels.forEach((id,count) -> {
            var definition = VehicleCatalog.find(id);
            result.put((definition == null ? "missing" : definition.name()) + " (" + id + ")", avg(count));
        });
        return result.toString();
    }

    private String gpuState(int samples) {
        return !opaqueTimer.supported() ? "unsupported" : samples == 0 ? "noSamples" : "sampled";
    }
    private String avg(long value) { return String.format(Locale.ROOT, "%.1f", value/(double)frames); }
    private static String ms(long nanos) { return String.format(Locale.ROOT, "%.3f", nanos/1_000_000.0); }
    private static String sampleMs(long nanos, int samples) { return samples == 0 ? "n/a" : ms(nanos/samples) + "ms"; }

    private void resetWindow(long now) {
        windowId++;
        windowStart = now;
        frames = 0;
        window = new Counters();
        windowModels.clear();
        fallbackCommands.clear();
        unavailableFrames.clear();
        maxOpaque = maxTranslucent = maxEntity = gpuOpaque = maxGpuOpaque = gpuTranslucent = maxGpuTranslucent = 0;
        opaqueSamples = translucentSamples = 0;
        prewarmCalls = prewarmNanos = prewarmFailures = 0;
    }

    @Override
    public void close() {
        if (opaqueTimer == null) return;
        var opaque = opaqueTimer;
        var translucent = translucentTimer;
        opaqueTimer = translucentTimer = null;
        if (opaque != null) {
            Runnable release = () -> { opaque.close(); translucent.close(); };
            if (RenderSystem.isOnRenderThread()) release.run();
            else RenderSystem.recordRenderCall(release::run);
        }
        models.clear();
        resetWindow(System.nanoTime());
        lastFrame = 0;
    }
}
