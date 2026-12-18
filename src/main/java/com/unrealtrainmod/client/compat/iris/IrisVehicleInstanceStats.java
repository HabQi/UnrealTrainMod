/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.compat.iris;

import com.unrealtrainmod.client.GpuTimeSpan;
import com.unrealtrainmod.client.renderer.instancing.VehiclePartCulling;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.lwjgl.opengl.GL;
import org.slf4j.LoggerFactory;

/** Compare the same opaque submission scopes in both modes, including missed-partner replays. */
final class IrisVehicleInstanceStats {
    private final boolean shadow, enabled;
    private final ArrayList<GpuTimeSpan> gpu = new ArrayList<>();
    private final Map<String, Long> reasons = new LinkedHashMap<>();
    private boolean sampled, pending, discard;
    private int untilSample, count, samples;
    private long start, cpuStart, cpuNanos, gpuNanos, views, before, fallbacks, viewCalls, savedAtStart;
    long queued, batches, instances, triangles, replayed, planNanos, batchNanos, replayNanos;

    IrisVehicleInstanceStats(boolean shadow, boolean enabled) {
        this.shadow = shadow;
        this.enabled = enabled;
    }

    void beginView() {
        if (pending && gpu.get(count - 1).ready()) {
            pending = false;
            if (!discard) {
                samples++;
                for (int i = 0; i < count; i++) gpuNanos += gpu.get(i).nanos();
            }
            discard = false;
        }
        sampled = !pending && untilSample == 0 && (GL.getCapabilities().OpenGL33 || GL.getCapabilities().GL_ARB_timer_query);
        if (sampled) count = 0;
        viewCalls = 0;
        savedAtStart = instances - batches;
    }

    void beginOpaque() {
        if (sampled) {
            if (count == gpu.size()) gpu.add(new GpuTimeSpan());
            gpu.get(count++).begin();
        }
        cpuStart = System.nanoTime();
    }

    void endOpaque() {
        cpuNanos += System.nanoTime() - cpuStart;
        if (sampled) gpu.get(count - 1).close();
    }

    void call() { viewCalls++; }

    void fallback(String reason, int calls) {
        fallbacks += calls;
        reasons.merge(reason, 1L, Long::sum);
    }

    void endView(long cleanup) {
        if (sampled && count > 0) {
            pending = true;
            untilSample = 15;
        } else if (viewCalls != 0 && untilSample > 0) untilSample--;
        if (viewCalls == 0) return;
        VehiclePartCulling.irisSubmitted(viewCalls - (instances - batches - savedAtStart));
        long now = System.nanoTime();
        if (start == 0) start = now;
        planNanos += now - cleanup;
        views++;
        before += viewCalls;
        if (now - start < 5_000_000_000L) return;
        long saved = instances - batches;
        LoggerFactory.getLogger("UnrealTrainMod/Iris").info(
                "Vehicle Iris cross instancing [{}] enabled={} views={} | perView callsBefore={} callsAfter={} "
                        + "callsSaved={} savedPct={} queued={} batches={} instances={} instancedTris={} "
                        + "replayed={} fallbackCalls={} | cpuMs opaque={} plan={} batch={} replay={} "
                        + "| gpuSamples={} opaqueGpuMs={} | window reasons={}",
                shadow ? "shadow" : "main", enabled, views, avg(before), avg(before - saved), avg(saved),
                String.format(Locale.ROOT, "%.2f", 100.0 * saved / before), avg(queued), avg(batches),
                avg(instances), avg(triangles), avg(replayed), avg(fallbacks), ms(cpuNanos), ms(planNanos),
                ms(batchNanos), ms(replayNanos), samples, samples == 0 ? "n/a" : format(gpuNanos, samples), reasons);
        discard = pending;
        resetWindow();
    }

    private String avg(long value) { return String.format(Locale.ROOT, "%.2f", (double) value / views); }
    private String ms(long nanos) { return format(nanos, views); }
    private static String format(long nanos, long n) { return String.format(Locale.ROOT, "%.4f", nanos / (n * 1e6)); }

    private void resetWindow() {
        start = views = before = fallbacks = queued = batches = instances = triangles = replayed = 0;
        cpuNanos = gpuNanos = planNanos = batchNanos = replayNanos = 0;
        samples = 0;
        reasons.clear();
    }

    void release() {
        gpu.forEach(GpuTimeSpan::release);
        gpu.clear();
        sampled = pending = discard = false;
        untilSample = count = 0;
        resetWindow();
    }
}
