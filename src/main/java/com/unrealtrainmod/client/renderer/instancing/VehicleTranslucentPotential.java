/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.renderer.instancing;

import com.unrealtrainmod.client.ClientConfig;
import com.unrealtrainmod.client.GpuMemory;
import java.util.HashSet;
import org.slf4j.LoggerFactory;

/** Observes actual surface calls after material grouping. Never changes their order or GL state. */
public final class VehicleTranslucentPotential {
    public static final boolean ENABLED = Boolean.parseBoolean(
            System.getProperty("unrealtrainmod.vehicleTranslucentStats", "true"));
    private record Range(Object storage, int first, int count) {}
    private static VehicleTranslucentPotential window, current;
    private final String scene;
    private final long start = System.nanoTime();
    private final HashSet<Range> ranges = new HashSet<>();
    private Range previous;
    private int lastLight, frames, staticFrames, sortedFrames;
    private long calls, triangles, adjacent, sameLight, sameStorage, reordered, groups;
    private long sortedTriangles, fallbackTriangles, excluded, cpu;

    private VehicleTranslucentPotential(String scene) { this.scene = scene; }

    public static void beginView(String scene, boolean logging, int frame) {
        if (!ENABLED || !logging || (frame & 31) != 7 || current != null) return;
        if (window == null || !window.scene.equals(scene)) window = new VehicleTranslucentPotential(scene);
        current = window;
        current.frames++;
        if (GpuMemory.transparency() == ClientConfig.TranslucentRenderMode.PERFORMANCE) current.staticFrames++;
        else current.sortedFrames++;
    }

    public static VehicleTranslucentPotential current() { return current; }

    // Also a barrier between Iris identities, background/glass passes and incompatible surfaces.
    public void boundary() {
        previous = null;
        ranges.clear();
    }

    public void sorted(int tris) { sortedTriangles += tris; }
    public void fallback(int tris) { fallbackTriangles += tris; }

    public void draw(Object storage, int first, int count, int light, boolean decal) {
        long begin = System.nanoTime();
        calls++;
        triangles += count / 3;
        if (decal || storage == null) {
            excluded++;
            boundary();
        } else {
            var range = new Range(storage, first, count);
            if (previous == null) groups++;
            else if (previous.storage == storage) {
                sameStorage++;
                if (previous.equals(range)) {
                    adjacent++;
                    if (lastLight == light) sameLight++;
                }
            }
            if (!ranges.add(range)) reordered++;
            previous = range;
            lastLight = light;
        }
        cpu += System.nanoTime() - begin;
    }

    public static void endFrame(boolean logging) {
        if (current != null) current.boundary();
        current = null;
        if (!logging) window = null;
        if (window == null || System.nanoTime() - window.start < 5_000_000_000L) return;
        window.report();
        window = null;
    }

    private void report() {
        double avg = 1.0 / frames;
        LoggerFactory.getLogger("UnrealTrainMod/Vehicle").info(
                "Vehicle translucent batch potential [{}] estimateOnly=true sampledFrames={} staticFrames={} sortedFrames={} "
                        + "| perSample calls={} tris={} groups={} excludedCalls={} adjacentSaved={} sameLightSaved={} "
                        + "multiPoseSaved={} reorderUpperBound={} sortedTris={} fallbackTris={} probeCpuMs={}",
                scene, frames, staticFrames, sortedFrames, calls * avg, triangles * avg, groups * avg, excluded * avg,
                adjacent * avg, sameLight * avg, sameStorage * avg, reordered * avg,
                sortedTriangles * avg, fallbackTriangles * avg, cpu * avg / 1e6);
    }
}
