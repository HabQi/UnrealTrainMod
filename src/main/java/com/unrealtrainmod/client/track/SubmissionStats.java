/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import static com.unrealtrainmod.client.track.TrackRenderStats.avg;

import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import org.slf4j.Logger;

/** Per view. Each physical range submission belongs to exactly one bucket. */
final class SubmissionStats {
    enum Kind {
        R3, R4, IR, RTM, TURNOUT, ENDPOINT, IR_TURNOUT, RTM_TURNOUT, ASSEMBLY_MODEL,
        GENERATED_TRACK, GENERATED_ASSEMBLY, CACHED_PART, MOVING, SHARED;

        boolean pack() { return this == IR || this == RTM; }
        boolean packTurnout() { return this == IR_TURNOUT || this == RTM_TURNOUT; }
        boolean ordinary() { return this == R3 || this == R4 || pack(); }
    }

    static final class Counter {
        long direct, indirect, expanded, fallback, uniforms, binds, applies, cpu, gpu, gpuViews;
        long small, inside, boundary, inputs, visible, culledTris;
        long mdiCalls, mdiCommands, noBaseInstance, standalone;
        final Set<String> instanceReasons = new LinkedHashSet<>(), directReasons = new LinkedHashSet<>();
        long sample;
    }

    private final EnumMap<Kind, Counter> counters = new EnumMap<>(Kind.class);

    Counter get(Kind kind) { return counters.computeIfAbsent(kind, ignored -> new Counter()); }

    void log(Logger logger, String scene, String path, int frames) {
        counters.forEach((kind, c) -> logger.info("Track submission breakdown [{}] path={} optimized={} source={} frames={} "
                        + "perFrame direct={} indirect={} static={} fallback={} railUniforms={} bufferBinds={} shaderApplies={} "
                        + "cpuMs={} gpuMs={} gpuSamples={} skipSmall={} skipInside={} skipBoundary={} "
                        + "sampleInputs={} sampleVisible={} sampleCulledTris={} | perFrame standalone={} "
                        + "mdiCalls={} mdiCommands={} callsSaved={} noBaseInstance={} | window instanceReasons={} directReasons={}",
                scene, path, RailInstanceBuffer.OPTIMIZE, kind, frames, avg(c.direct,frames), avg(c.indirect,frames),
                avg(c.expanded,frames), avg(c.fallback,frames), avg(c.uniforms,frames), avg(c.binds,frames),
                avg(c.applies,frames), ms(c.cpu,frames), ms(c.gpu,c.gpuViews), c.gpuViews,
                avg(c.small,frames), avg(c.inside,frames), avg(c.boundary,frames), c.inputs, c.visible, c.culledTris,
                avg(c.standalone,frames), avg(c.mdiCalls,frames), avg(c.mdiCommands,frames),
                avg(c.mdiCommands - c.mdiCalls,frames), avg(c.noBaseInstance,frames), c.instanceReasons, c.directReasons));
    }

    static String ms(long ns, long count) {
        return count == 0 ? "n/a" : String.format(Locale.ROOT,"%.4f", ns / (count * 1e6));
    }
}
