/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client;

import com.unrealtrainmod.client.renderer.hiz.HiZPolicy;
import com.unrealtrainmod.client.renderer.hiz.VehicleHiZPotential;

import com.unrealtrainmod.client.compat.iris.IrisCompat;
import com.unrealtrainmod.client.compat.iris.IrisVehicleInstances;
import com.unrealtrainmod.client.renderer.instancing.VehiclePartCulling;
import com.unrealtrainmod.client.renderer.instancing.VehicleIndirect;
import com.unrealtrainmod.client.renderer.instancing.VehicleLayerStats;
import com.unrealtrainmod.client.track.RailInstanceBuffer;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import org.lwjgl.opengl.GL;
import org.slf4j.LoggerFactory;

/** Wall time includes presentation and limiting. CPU submission and GPU timestamps stop before swap. */
public final class FrameRenderStats {
    private static FrameRenderStats current;
    private final ClientLevel level;
    private final boolean iris = IrisCompat.active();
    private final boolean vehicleStats = ClientConfig.LOG_VEHICLE_INSTANCING_STATS.getAsBoolean();
    private final boolean trackStats = ClientConfig.LOG_TRACK_RENDER_STATS.getAsBoolean();
    private final int width, height;
    private final Series interval = new Series(), cpu = new Series(), gpu = new Series();
    private final GpuTimeSpan frame = GL.getCapabilities().OpenGL33 || GL.getCapabilities().GL_ARB_timer_query
            ? new GpuTimeSpan() : null;
    private final Spans vehicles = new Spans(), lights = new Spans(), translucent = new Spans();
    private boolean sampling, pending, discard;
    private int screenFrames, slow, missed;
    private long start, beforeDisplay, display;

    // A pass may run once per vehicle. Only read its disjoint spans after the enclosing frame is ready.
    private static final class Spans {
        final Series total = new Series();
        final ArrayList<GpuTimeSpan> spans = new ArrayList<>();
        int count;

        GpuTimeSpan begin() {
            if (count == spans.size()) spans.add(new GpuTimeSpan());
            return spans.get(count++).begin();
        }

        void collect() {
            if (count == 0) return;
            long sum = 0;
            for (int i = 0; i < count; i++) sum += spans.get(i).nanos();
            total.add(sum);
        }

        void release() { spans.forEach(GpuTimeSpan::release); }
    }

    private static final class Series {
        final LongArrayList values = new LongArrayList();
        long total;

        void add(long nanos) { values.add(nanos); total += nanos; }

        double percentile(int percent) {
            return values.getLong(Math.ceilDiv(values.size() * percent, 100) - 1) / 1e6;
        }

        String finish(String key) {
            int size = values.size();
            if (size == 0) return key + "Samples=0";
            Arrays.sort(values.elements(), 0, size);
            var result = String.format(Locale.ROOT, "%1$sSamples=%2$d %1$sAvgMs=%3$.4f %1$sP50Ms=%4$.4f "
                            + "%1$sP95Ms=%5$.4f %1$sP99Ms=%6$.4f %1$sMaxMs=%7$.4f",
                    key, size, total / (size * 1e6), percentile(50), percentile(95), percentile(99), percentile(100));
            total = 0;
            values.clear();
            return result;
        }
    }

    private FrameRenderStats(ClientLevel level, int width, int height) {
        this.level = level;
        this.width = width;
        this.height = height;
    }

    public static void beginFrame() {
        var client = Minecraft.getInstance();
        if (client.level == null || (!ClientConfig.LOG_VEHICLE_INSTANCING_STATS.getAsBoolean()
                && !ClientConfig.LOG_TRACK_RENDER_STATS.getAsBoolean())) {
            reset();
            return;
        }
        var window = client.getWindow();
        int width = window.getWidth(), height = window.getHeight();
        if (current != null && (current.level != client.level || current.iris != IrisCompat.active()
                || current.width != width || current.height != height
                || current.vehicleStats != ClientConfig.LOG_VEHICLE_INSTANCING_STATS.getAsBoolean()
                || current.trackStats != ClientConfig.LOG_TRACK_RENDER_STATS.getAsBoolean())) reset();
        if (current == null) current = new FrameRenderStats(client.level, width, height);
        current.begin(System.nanoTime());
    }

    private void begin(long now) {
        if (pending && frame.ready()) {
            pending = false;
            if (!discard) {
                gpu.add(frame.nanos());
                vehicles.collect();
                lights.collect();
                translucent.collect();
            }
            discard = false;
        }
        if (beforeDisplay != 0) {
            long elapsed = now - start;
            interval.add(elapsed);
            if (elapsed > 16_666_667L) slow++;
            cpu.add(beforeDisplay - start);
            if (interval.total >= 5_000_000_000L) report();
        }
        start = now;
        beforeDisplay = 0;
        if (Minecraft.getInstance().screen != null) screenFrames++;
        // Stagger against track/vehicle diagnostics sampled every 16 views.
        sampling = frame != null && interval.values.size() % 5 == 0;
        if (sampling && pending) { missed++; sampling = false; }
        if (sampling) {
            vehicles.count = lights.count = translucent.count = 0;
            frame.begin();
        }
    }

    public static GpuTimeSpan timeVehicle() {
        var stats = current;
        if (stats == null || !stats.sampling || !stats.vehicleStats) return null;
        return stats.vehicles.begin();
    }

    public static GpuTimeSpan timeLayer(boolean light) {
        var stats = current;
        if (stats == null || !stats.sampling || !stats.vehicleStats || stats.interval.values.size() % 20 != 0) return null;
        return (light ? stats.lights : stats.translucent).begin();
    }

    public static void beforeDisplay() {
        var stats = current;
        if (stats == null) return;
        stats.beforeDisplay = System.nanoTime();
        if (stats.sampling) {
            stats.frame.close();
            stats.pending = true;
            stats.sampling = false;
        }
    }

    public static void presented() {
        if (current != null && current.beforeDisplay != 0) current.display += System.nanoTime() - current.beforeDisplay;
    }

    private void report() {
        int frames = interval.values.size();
        LoggerFactory.getLogger("UnrealTrainMod/Frame").info(
                "Frame performance [{}] size={}x{} vehicleStats={} trackStats={} windowMs={} frames={} fps={} "
                        + "screenFrames={} over16_67ms={} displayAvgMs={} gpuSupported={} gpuBusySkips={} "
                        + "| {} | {} | {} | {} | vehicleMainInstancing={} vehicleShadowInstancing={} "
                        + "vehicleMainPartCulling={} vehicleShadowPartCulling={} vehicleMainHiZ={} vehicleHiZMode={} railHiZMode={} "
                        + "vehicleLightHiZ={} vehicleLightHiZMode={} "
                        + "nativeVehicleMdi={} railMdi={} nativeVehicleMdiPlan={} nativeVehicleSharedVao={} "
                        + "irisTranslucentBatching={} | {} | {}",
                iris ? "iris" : "native", width, height, vehicleStats, trackStats, interval.total / 1_000_000,
                frames, String.format(Locale.ROOT, "%.2f", frames * 1e9 / interval.total), screenFrames, slow,
                display / (frames * 1e6), frame != null, missed, interval.finish("frame"), cpu.finish("cpu"),
                gpu.finish("gpu"), vehicles.total.finish("irisVehicleMain"), iris && IrisVehicleInstances.MAIN_ENABLED,
                iris && IrisVehicleInstances.SHADOW_ENABLED, VehiclePartCulling.MAIN_ENABLED,
                iris && VehiclePartCulling.SHADOW_ENABLED, VehicleHiZPotential.enabled(), HiZPolicy.VEHICLES, HiZPolicy.RAILS,
                VehicleHiZPotential.lightsEnabled(), HiZPolicy.LIGHTS,
                !iris && VehicleIndirect.ENABLED, RailInstanceBuffer.MDI, iris ? "n/a" : VehicleIndirect.PLAN,
                !iris && VehicleIndirect.SHARED_VAO, iris && VehicleLayerStats.BATCHING,
                lights.total.finish("vehicleLightGpu"), translucent.total.finish("irisTranslucentGpu"));
        discard = pending;
        screenFrames = slow = missed = 0;
        display = 0;
    }

    public static void reset() {
        if (current == null) return;
        if (current.frame != null) current.frame.release();
        current.vehicles.release();
        current.lights.release();
        current.translucent.release();
        current = null;
    }
}
