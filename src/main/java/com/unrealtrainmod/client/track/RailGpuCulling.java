/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL31;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GL40;
import org.lwjgl.opengl.GL43;
import org.slf4j.LoggerFactory;

/** A separate command stream per view. Only resolved, contiguous ordinary rail runs enter it. */
final class RailGpuCulling implements AutoCloseable {
    static final String MODE = switch (System.getProperty("unrealtrainmod.railGpuCulling", "auto")) {
        case "auto" -> "auto";
        case "true" -> "indirect";
        case "compare" -> "compare";
        default -> "direct";
    };
    static final boolean VERIFY = MODE.equals("compare");
    private static final boolean AUTO = MODE.equals("auto");
    private static final int SAMPLE_INTERVAL = 32;
    record Run(TrackStaticBuffers.Page page, int first, int count, int header, int matrix, int end, TrackInstanceStats tier,
               SubmissionStats.Kind source, int depthMode, boolean selectedByFrustum, boolean joinsPrevious) {
        boolean ordinary() { return source != null; }
    }
    private final List<Run> runs = new ArrayList<>(), selected = new ArrayList<>();
    private final RailCullVolume volume = new RailCullVolume();
    private final RailCullOutput[] pool = new RailCullOutput[3];
    private final boolean shadow;
    private final RailHiZ hiz = new RailHiZ();
    private boolean wantsDepth, hasDepth, delayed;
    private Frustum pendingFrustum;
    private RailCullingStats pendingStats;
    private RailCullOutput active;
    private RailCullProgram program;
    private String disabled, reason;
    private int matrices, cursor, limit, previous, frames, nextOutput;
    private boolean captured, indirect;
    private long selectedTriangles;

    RailGpuCulling(boolean shadow) { this.shadow = shadow; }

    static boolean enabled() {
        return !MODE.equals("direct") && GL.getCapabilities().OpenGL43;
    }

    void begin(Frustum frustum, Matrix4f world, Matrix4f projection, Vec3 camera, boolean logging) {
        reason = disabled;
        if (reason != null) return;
        if (!enabled()) {
            reason = MODE.equals("direct") ? "disabled" : "opengl43";
            return;
        }
        try {
            if (!volume.capture(frustum, shadow)) reason = "unsupported_frustum";
            else if (!shadow && !VERIFY) hiz.begin(world, projection, camera, logging);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            disable(failure);
            reason = disabled;
        }
    }

    boolean automatic() { return AUTO && reason == null; }
    boolean inside(TrackStaticMesh mesh) { return volume.contains(mesh.bounds()); }

    void add(TrackStaticBuffers.Page page, int first, int count, int end, TrackInstanceStats tier,
             boolean select, SubmissionStats.Kind source, boolean joinsPrevious, RailCullingStats stats) {
        long triangles = (long)count * (page.instances.references / 3);
        int mode = source != null && !shadow && !VERIFY && reason == null ? hiz.mode(source, triangles) : 0;
        wantsDepth |= mode != 0;
        int header = (select || mode != 0) && reason == null ? selected.size() : -1;
        var run = new Run(page, first, count, header, matrices, end, tier, source, mode, select, joinsPrevious);
        runs.add(run);
        if (header >= 0) {
            selected.add(run);
            matrices += count;
            selectedTriangles += triangles;
        }
        if (stats != null) {
            stats.candidates += count;
            stats.triangles += triangles;
        }
    }

    boolean hasRuns() { return !runs.isEmpty(); }

    void prepare(Frustum frustum, RailCullingStats stats) {
        // Iris owns the framebuffer only after applying its instance shader.
        if (wantsDepth) {
            pendingFrustum = frustum;
            pendingStats = stats;
            delayed = true;
            return;
        }
        execute(frustum, stats);
    }

    private void execute(Frustum frustum, RailCullingStats stats) {
        if (!selected.isEmpty()) {
            try {
                reason = dispatch(frustum, stats);
            } catch (IOException | RuntimeException | LinkageError failure) {
                disable(failure);
                reason = disabled;
            }
        }
        indirect = reason == null && !selected.isEmpty();
        if (stats != null) {
            stats.views++;
            if (reason != null) stats.reasons.merge(reason, 1, Integer::sum);
            long bytes = 0;
            for (var output : pool) if (output != null) bytes += output.bytes();
            stats.peakBytes = Math.max(stats.peakBytes, bytes);
        }
    }

    private String dispatch(Frustum frustum, RailCullingStats stats) throws IOException {
        if (program == null) {
            program = new RailCullProgram();
            long storage = GL32.glGetInteger64(GL43.GL_MAX_SHADER_STORAGE_BLOCK_SIZE);
            limit = (int)Math.min(1 << 23, Math.min(storage / RailInstanceBuffer.STRIDE,
                    GL11.glGetInteger(GL31.GL_MAX_TEXTURE_BUFFER_SIZE) / 4));
        }
        int slots = matrices + selected.size();
        if (slots > limit) return "capacity";
        long poll = stats == null ? 0 : System.nanoTime();
        previous = GL11.glGetInteger(GL40.GL_DRAW_INDIRECT_BUFFER_BINDING);
        captured = true;
        // Rotate through the ring. Only poll until a reusable slot is found.
        for (int i = 0; i < pool.length; i++) {
            int index = nextOutput;
            nextOutput = (index + 1) % pool.length;
            var output = pool[index];
            if (output == null) output = pool[index] = new RailCullOutput();
            if (output.available(stats)) {
                active = output;
                break;
            }
        }
        if (stats != null) stats.pollNanos += System.nanoTime() - poll;
        if (active == null) {
            if (stats != null) stats.skipped++;
            return "in_flight";
        }
        active.bind(slots, limit);
        boolean sample = stats != null && frames++ % SAMPLE_INTERVAL == 0;
        if (wantsDepth) hasDepth = hiz.prepare();
        if (sample) active.sample(stats, slots, frustum, selected);
        long start = stats == null ? 0 : System.nanoTime();
        if (hasDepth) hiz.startCompute();
        int dispatches = program.dispatch(volume, selected, active.buffer,
                sample && active.readsCommands() || hasDepth && hiz.sampling(), hasDepth ? hiz : null);
        if (hasDepth) hiz.completed(selected, active.buffer);
        if (stats != null) {
            stats.dispatchNanos += System.nanoTime() - start;
            stats.dispatches += dispatches;
            stats.ranges += selected.size();
            stats.gpuCandidates += matrices;
            stats.gpuTriangles += selectedTriangles;
        }
        if (sample) active.dispatched();
        return VERIFY ? "compare" : null;
    }

    Run next() { return runs.get(cursor++); }

    void recordDirect(Run run, SubmissionStats.Counter counter) {
        if (reason != null) counter.directReasons.add(reason);
        else if (run.depthMode == 2) counter.directReasons.add("depth_incompatible");
        // Normal automatic selection is already counted in small/inside/boundary.
    }

    RailInstanceBuffer.Indirect command(Run run, boolean multi) {
        if (delayed) {
            delayed = false;
            execute(pendingFrustum, pendingStats);
        }
        if (!indirect || run.header < 0) return null;
        boolean depth = hasDepth && run.depthMode == 2;
        if (depth) {
            if (!hiz.compatible(false)) return null;
        } else if (!run.selectedByFrustum) return null;
        int draws = 1;
        if (multi && run.ordinary()) {
            for (int i = cursor; i < runs.size(); i++) {
                var next = runs.get(i);
                if (!next.joinsPrevious || next.source != run.source || next.header != run.header + draws
                        || depth != (hasDepth && next.depthMode == 2)
                        || (!depth && !next.selectedByFrustum)) break;
                draws++;
            }
        }
        // Multi-draw gets the compacted matrix offset from each command's baseInstance.
        return new RailInstanceBuffer.Indirect(active.texture, draws > 1 ? 0 : selected.size() + run.matrix,
                (long)run.header * RailInstanceBuffer.STRIDE, draws);
    }

    int submitted(Run run, int draws) {
        if (hasDepth && run.depthMode == 2) {
            for (int i = 0; i < draws; i++) hiz.used(run.header + i);
        }
        // Only consume additional runs once the graphics API call has succeeded.
        cursor += draws - 1;
        return runs.get(cursor - 1).end;
    }

    void finish() {
        try {
            if (active != null && disabled == null) active.finish();
        } catch (RuntimeException | LinkageError failure) {
            disable(failure);
        } finally {
            if (captured) GL15.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, previous);
            captured = indirect = delayed = wantsDepth = hasDepth = false;
            pendingFrustum = null;
            pendingStats = null;
            active = null;
            cursor = matrices = 0;
            selectedTriangles = 0;
            runs.clear();
            selected.clear();
        }
    }

    private void disable(Throwable failure) {
        disabled = "gpu_failure";
        LoggerFactory.getLogger(RailGpuCulling.class).warn("Rail GPU culling [{}] disabled, using direct instances",
                shadow ? "shadow" : "world", failure);
    }

    @Override public void close() {
        hiz.close();
        if (program != null) program.close();
        for (var output : pool) if (output != null) output.close();
    }
}
