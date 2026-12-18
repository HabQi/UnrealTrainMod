/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.renderer.instancing;

import com.unrealtrainmod.client.FrameRenderStats;
import com.unrealtrainmod.client.GpuTimeSpan;
import com.unrealtrainmod.client.renderer.RenderBatch;
import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.model.ModelLightLayer;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.resources.ResourceLocation;
import org.slf4j.LoggerFactory;

/** Render-thread counters. Source geometry is sampled before splitting lamps into render passes. */
public final class VehicleLayerStats {
    public static final boolean BATCHING = Boolean.parseBoolean(
            System.getProperty("unrealtrainmod.vehicleTranslucentBatching", "true"));
    public static final boolean LIGHT_STATS = Boolean.parseBoolean(
            System.getProperty("unrealtrainmod.vehicleLightStats", "true"));
    private static VehicleLayerStats current;
    private final String scene;
    private final long start = System.nanoTime();
    private int views, samples;
    private boolean sample;
    private final Timer lightCost = new Timer(true), surfaceCost = new Timer(false);
    private final HashSet<Geometry> sources = new HashSet<>();
    private final HashSet<Material> materials = new HashSet<>();
    private final Map<String, Integer> reasons = new LinkedHashMap<>();
    private final Map<String, Integer> lightSkips = new LinkedHashMap<>(), preparationSkips = new LinkedHashMap<>(),
            lightRejections = new LinkedHashMap<>();
    private long lightIndirect, lightSetup, lightPlan;
    private long inputs, tris, repeated, repeatedTris, compatible, compatibleTris, probeCpu;
    private long lightCalls, lightTris, backgroundCalls, backgroundTris, extraPasses, skipped;
    private long buffered, bufferedTris, bufferedCpu;
    private long before, skippedSurfaces, batches, batched, batchTris, saved, fallback, poseChanges, planCpu;

    private record Geometry(IndexedMesh mesh, int first, int count) {}
    private record Material(Geometry geometry, ResourceLocation texture, ModelLightLayer layer, boolean twoSided) {}

    private VehicleLayerStats(String scene) { this.scene = scene; }

    public static void beginView(String scene, boolean logging, int frame) {
        if (!logging || !(LIGHT_STATS || VehicleTranslucentPotential.ENABLED)) return;
        if (current == null || !current.scene.equals(scene)) current = new VehicleLayerStats(scene);
        current.views++;
        current.sample = LIGHT_STATS && (frame & 31) == 7;
        if (current.sample) {
            current.samples++;
            current.sources.clear();
            current.materials.clear();
        }
    }

    public static VehicleLayerStats lights() { return LIGHT_STATS ? current : null; }
    public static VehicleLayerStats surfaces() { return VehicleTranslucentPotential.ENABLED ? current : null; }

    public static void endFrame(boolean logging) {
        if (!logging) current = null;
        if (current == null) return;
        if (current.sample) {
            current.sources.clear();
            current.materials.clear();
        }
        if (System.nanoTime() - current.start >= 5_000_000_000L) {
            current.report();
            current = null;
        }
    }

    public static final class Timer implements AutoCloseable {
        private final boolean light;
        private long start, nanos;
        private GpuTimeSpan gpu;

        private Timer(boolean light) { this.light = light; }

        private Timer begin() {
            gpu = FrameRenderStats.timeLayer(light);
            start = System.nanoTime();
            return this;
        }

        @Override public void close() {
            nanos += System.nanoTime() - start;
            if (gpu != null) gpu.close();
            gpu = null;
        }
    }

    public Timer timeLights() { return lightCost.begin(); }
    public Timer timeSurfaces() { return surfaceCost.begin(); }

    public void source(RenderBatch batch) {
        if (!sample) return;
        long begin = System.nanoTime();
        var geometry = new Geometry(batch.mesh(), batch.firstIndex(), batch.indexCount());
        int triangles = batch.indexCount() / 3;
        inputs++;
        tris += triangles;
        if (!sources.add(geometry)) {
            repeated++;
            repeatedTris += triangles;
        }
        if (!materials.add(new Material(geometry, batch.texture(), batch.lightLayer(), batch.doubleSided()))) {
            compatible++;
            compatibleTris += triangles;
        }
        probeCpu += System.nanoTime() - begin;
    }

    public void light(int vertices, int passes, boolean background) {
        long triangles = (long)passes * (vertices / 3);
        lightCalls += passes;
        lightTris += triangles;
        extraPasses += passes - 1;
        if (background) {
            backgroundCalls += passes;
            backgroundTris += triangles;
        }
    }

    public void skipLight(String reason, int ranges) {
        skipped += ranges;
        lightSkips.merge(reason, ranges, Integer::sum);
    }

    public void skipPreparation(String reason) { preparationSkips.merge(reason, 1, Integer::sum); }
    public void lightRejected(String reason) { lightRejections.merge(reason, 1, Integer::sum); }
    public void lightIndirect() { lightIndirect++; }
    public void lightSetup(long nanos) { lightSetup += nanos; }
    public void lightPlan(long nanos) { lightPlan += nanos; }

    public void fallbackLight(int triangles, long begin) {
        buffered++;
        bufferedTris += triangles;
        bufferedCpu += System.nanoTime() - begin;
    }

    public void planned(long begin) { planCpu += System.nanoTime() - begin; }
    public void skippedSurface() { skippedSurfaces++; }

    public void surface(int ranges, int triangles, int changes, boolean submitted, String reason) {
        before += ranges;
        if (submitted) {
            batches++;
            batched += ranges;
            batchTris += triangles;
            saved += ranges - 1;
            poseChanges += changes;
        } else if (reason != null) {
            fallback += ranges;
            reasons.merge(reason, 1, Integer::sum);
        }
    }

    private void report() {
        var logger = LoggerFactory.getLogger("UnrealTrainMod/Vehicle");
        double avg = 1.0 / views;
        if (LIGHT_STATS) {
            double perSample = 1.0 / Math.max(1, samples);
            logger.info("Vehicle light layers [{}] views={} perView calls={} tris={} backgroundCalls={} backgroundTris={} "
                            + "extraPasses={} skippedRanges={} fallbackRanges={} fallbackTris={} cpuMs={} fallbackCpuMs={} "
                            + "| samples={} perSample ranges={} unique={} repeated={} repeatPct={} sourceTris={} "
                            + "repeatTris={} repeatTrisPct={} compatibleRepeats={} compatibleTris={} probeCpuMs={} "
                            + "| perView directCalls={} indirectCalls={} planCpuMs={} setupCpuMs={} "
                            + "| window preparationSkips={} skipReasons={} hiZFallbackReasons={}",
                    scene, views, lightCalls * avg, lightTris * avg, backgroundCalls * avg, backgroundTris * avg,
                    extraPasses * avg, skipped * avg, buffered * avg, bufferedTris * avg,
                    lightCost.nanos * avg / 1e6, bufferedCpu * avg / 1e6, samples,
                    inputs * perSample, (inputs - repeated) * perSample, repeated * perSample,
                    100.0 * repeated / Math.max(1, inputs), tris * perSample, repeatedTris * perSample,
                    100.0 * repeatedTris / Math.max(1, tris), compatible * perSample, compatibleTris * perSample,
                    probeCpu * perSample / 1e6, (lightCalls - lightIndirect) * avg, lightIndirect * avg,
                    lightPlan * avg / 1e6, lightSetup * avg / 1e6, preparationSkips, lightSkips, lightRejections);
        }
        if (VehicleTranslucentPotential.ENABLED && scene.equals("iris/main")) {
            long eligible = before - skippedSurfaces;
            logger.info("Vehicle Iris translucent batching [main] enabled={} views={} perView callsBefore={} callsAfter={} "
                            + "callsSaved={} savedPct={} batches={} batchedRanges={} batchedTris={} poseChanges={} "
                            + "fallbackRanges={} skippedRanges={} cpuMs={} planCpuMs={} | window fallbackReasons={}",
                    BATCHING, views, eligible * avg, (eligible - saved) * avg, saved * avg, 100.0 * saved / Math.max(1, eligible),
                    batches * avg, batched * avg, batchTris * avg, poseChanges * avg, fallback * avg,
                    skippedSurfaces * avg, surfaceCost.nanos * avg / 1e6, planCpu * avg / 1e6, reasons);
        }
    }
}
