/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.compat.iris;

import com.unrealtrainmod.client.GpuTimeSpan;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.lwjgl.opengl.GL;

/** Nested timestamp ranges from the same shadow pass. Never wait for an outstanding pass. */
final class IrisShadowTimer implements AutoCloseable {
    private final boolean supported = GL.getCapabilities().OpenGL33 || GL.getCapabilities().GL_ARB_timer_query;
    private final GpuTimeSpan pass = supported ? new GpuTimeSpan() : null;
    private final GpuTimeSpan track = supported ? new GpuTimeSpan() : null;
    private final List<GpuTimeSpan> vehicles = new ArrayList<>();
    private boolean active, pending, hasTrack, discard;
    private int nextSample, count, samples;
    private long totalNanos, vehicleNanos, trackNanos;

    void begin() {
        if (!supported || pending) return;
        if (nextSample > 0) { nextSample--; return; }
        nextSample = 15;
        count = 0;
        hasTrack = false;
        active = true;
        pass.begin();
    }

    GpuTimeSpan vehicle() {
        if (!active) return null;
        if (count == vehicles.size()) vehicles.add(new GpuTimeSpan());
        return vehicles.get(count++).begin();
    }

    GpuTimeSpan track() {
        if (!active) return null;
        hasTrack = true;
        return track.begin();
    }

    void end() {
        if (!active) return;
        pass.close();
        active = false;
        pending = true;
    }

    void poll() {
        // The enclosing end timestamp is issued after all vehicle and track timestamps.
        if (!pending || !pass.ready()) return;
        pending = false;
        if (discard) { discard = false; return; }
        samples++;
        totalNanos += pass.nanos();
        if (hasTrack) trackNanos += track.nanos();
        for (int i = 0; i < count; i++) vehicleNanos += vehicles.get(i).nanos();
    }

    String finishWindow() {
        discard = pending;
        if (!supported) return "gpu=unsupported";
        if (samples == 0) return "gpuSamples=0";
        double scale = 1e-6 / samples;
        String result = String.format(Locale.ROOT,
                "gpuSamples=%d shadowPassGpuMs=%.3f shadowVehicleGpuMs=%.3f shadowTrackGpuMs=%.3f",
                samples, totalNanos * scale, vehicleNanos * scale, trackNanos * scale);
        samples = 0;
        totalNanos = vehicleNanos = trackNanos = 0;
        return result;
    }

    @Override public void close() {
        if (!supported) return;
        pass.release();
        track.release();
        vehicles.forEach(GpuTimeSpan::release);
    }
}
