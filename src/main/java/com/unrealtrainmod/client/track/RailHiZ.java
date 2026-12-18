/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import com.unrealtrainmod.client.GpuTimeSpan;
import com.unrealtrainmod.client.compat.iris.IrisCompat;
import com.unrealtrainmod.client.renderer.hiz.HiZDepth;
import com.unrealtrainmod.client.renderer.hiz.HiZPolicy;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.BitSet;
import java.util.List;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GL44;
import org.lwjgl.opengl.GL45;
import org.slf4j.LoggerFactory;

/** One main-view stream. Read compacted counts only, never page matrices or scene depth. */
final class RailHiZ implements AutoCloseable {
    private static final int STRIDE = RailInstanceBuffer.STRIDE;
    static final boolean PACK_ENABLED = !HiZPolicy.RAILS.equals("off")
            && Boolean.parseBoolean(System.getProperty("unrealtrainmod.packRailHiZ", "true"));
    private static final class Group {
        final String name;
        final HiZPolicy policy;
        final BitSet headers = new BitSet();
        int epoch;
        boolean applied;
        long samples, active, before, potential, saved, small;

        Group(String name, boolean enabled) {
            this.name = name;
            policy = new HiZPolicy(enabled ? HiZPolicy.RAILS : "off");
        }
    }

    private final Group nativeRails = new Group("R3_R4", true);
    private final Group ir = new Group("IR", PACK_ENABLED), rtm = new Group("RTM", PACK_ENABLED);
    private final Group[] groups = {nativeRails, ir, rtm};
    private final BitSet consumed = new BitSet();
    private final float[] uniform = new float[16];
    private final Matrix4f actual = new Matrix4f();
    final float[] clip = new float[16];
    HiZDepth depth;
    Vec3 camera;
    private Matrix4f projection, view;
    private int program, staging, submitted;
    private ByteBuffer mapped;
    private long fence;
    private GpuTimeSpan build, compute;
    private boolean failed, wanted, sample, copied, logging, built, active;
    private long start, views, activeViews, samples, skips, before, hidden, removed, buildNs, computeNs;
    private String fallback;

    private Group group(SubmissionStats.Kind source) {
        return switch (source) {
            case IR -> ir;
            case RTM -> rtm;
            case R3, R4 -> nativeRails;
            default -> throw new IllegalArgumentException("Not an ordinary rail: " + source);
        };
    }

    // Matches rail_cull.comp. A probe must never compact a different family's visible instances.
    int mode(SubmissionStats.Kind source, long triangles) {
        if (!wanted || source.pack() && !PACK_ENABLED) return 0;
        var group = group(source);
        if (!sample && !group.policy.enabled()) return 0;
        if (group != nativeRails && group.policy.automatic() && triangles < 8192) {
            if (logging) group.small++;
            return 0;
        }
        if (!group.policy.enabled()) return 1;
        active = true;
        return 2;
    }

    void begin(Matrix4f world, Matrix4f proj, Vec3 eye, boolean stats) {
        wanted = copied = active = false;
        if (failed || HiZPolicy.RAILS.equals("off") || !GL.getCapabilities().OpenGL45) return;
        logging = stats;
        projection = proj;
        view = world;
        camera = eye;
        for (var group : groups) group.policy.begin(proj);
        try {
            poll();
        } catch (RuntimeException | LinkageError failure) {
            disable(failure);
            return;
        }
        sample = (nativeRails.policy.automatic() || logging) && (HiZDepth.frame() & 31) == 7 && fence == 0;
        wanted = sample || nativeRails.policy.enabled() || ir.policy.enabled() || rtm.policy.enabled();
        if (logging && start == 0) start = System.nanoTime();
        if (logging && System.nanoTime() - start >= 5_000_000_000L) report();
    }

    boolean prepare() {
        try {
            depth = HiZDepth.get(false);
            program = -1;
            if (!compatible(true)) return false;
            if (sample && build == null) {
                build = new GpuTimeSpan();
                compute = new GpuTimeSpan();
            }
            boolean captured = depth.capture(projection, view, sample ? build : null);
            if (sample) built = captured;
            projection.mul(view, actual).get(clip);
            views++;
            if (active) activeViews++;
            return true;
        } catch (IOException | RuntimeException | LinkageError failure) {
            disable(failure);
            return false;
        }
    }

    boolean compatible(boolean first) {
        if (failed) return false;
        String reason = depth.check(first);
        int current = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        if (reason == null && current != program) {
            reason = HiZDepth.checkProjection(current, projection, actual, uniform);
            if (reason == null) program = current;
        }
        if (reason == null) return true;
        fallback = reason;
        skips++;
        return false;
    }

    boolean sampling() { return sample; }

    void startCompute() { if (sample) compute.begin(); }

    void completed(List<RailGpuCulling.Run> runs, int buffer) {
        if (!sample) return;
        compute.close();
        try {
            int bytes = runs.size() * STRIDE;
            if (mapped == null || mapped.capacity() < bytes) {
                releaseBuffer();
                int flags = GL30.GL_MAP_READ_BIT | GL44.GL_MAP_PERSISTENT_BIT | GL44.GL_MAP_COHERENT_BIT;
                staging = GL45.glCreateBuffers();
                GL45.glNamedBufferStorage(staging, bytes, flags);
                mapped = GL45.glMapNamedBufferRange(staging, 0, bytes, flags);
                if (mapped == null) throw new IllegalStateException("Rail Hi-Z readback mapping failed");
                mapped.order(ByteOrder.nativeOrder());
            }
            for (var group : groups) {
                group.headers.clear();
                group.epoch = group.policy.epoch();
                group.applied = group.policy.enabled();
            }
            consumed.clear();
            for (var run : runs) if (run.depthMode() != 0) group(run.source()).headers.set(run.header());
            GL45.glCopyNamedBufferSubData(buffer, staging, 0, 0, bytes);
            fence = GL32.glFenceSync(GL32.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
            if (fence == 0) throw new IllegalStateException("Rail Hi-Z fence unavailable");
            submitted = HiZDepth.frame();
            copied = true;
        } catch (RuntimeException | LinkageError failure) {
            disable(failure);
        }
    }

    void used(int header) { if (copied) consumed.set(header); }

    private void poll() {
        if (fence == 0 || HiZDepth.frame() - submitted < 4) return;
        int state = GL32.glClientWaitSync(fence, 0, 0L);
        if (state == GL32.GL_WAIT_FAILED) throw new IllegalStateException("Rail Hi-Z fence lost");
        if (state == GL32.GL_TIMEOUT_EXPIRED || !compute.ready()) return;
        GL32.glDeleteSync(fence);
        fence = 0;
        for (var group : groups) if (!group.headers.isEmpty()) feedback(group);
        samples++;
        if (built) buildNs += build.nanos();
        computeNs += compute.nanos();
    }

    private void feedback(Group group) {
        long total = 0, potential = 0, saved = 0;
        for (int i = group.headers.nextSetBit(0); i >= 0; i = group.headers.nextSetBit(i + 1)) {
            int base = i * STRIDE;
            long tris = mapped.getInt(base) / 3;
            int occluded = mapped.getInt(base + 20), visible = mapped.getInt(base + 24);
            if (occluded < 0 || occluded > visible) throw new IllegalStateException("Invalid rail depth counters");
            total += tris * visible;
            potential += tris * occluded;
            if (consumed.get(i)) saved += tris * occluded;
        }
        group.policy.feedback(group.epoch, total, group.applied ? saved : potential);
        group.samples++;
        if (group.applied) group.active++;
        group.before += total;
        group.potential += potential;
        group.saved += saved;
        before += total;
        hidden += potential;
        removed += saved;
    }

    private void report() {
        if (views > 0 || skips > 0 || samples > 0) {
            double avg = 1.0 / Math.max(1, samples);
            LoggerFactory.getLogger("UnrealTrainMod/Track").info(
                    "Rail Hi-Z [{}] mode={} enabled={} transitions={} depthViews={} activeViews={} samples={} "
                            + "fallbacks={} lastReason={} | perSample frustumTris={} potentialPct={} skippedTris={} savedPct={} "
                            + "buildGpuMs={} combinedCullGpuMs={}",
                    IrisCompat.active() ? "iris/main" : "native/world", HiZPolicy.RAILS,
                    nativeRails.policy.enabled() || ir.policy.enabled() || rtm.policy.enabled(),
                    nativeRails.policy.transitions() + ir.policy.transitions() + rtm.policy.transitions(),
                    views, activeViews, samples, skips, fallback, before * avg, 100.0 * hidden / Math.max(1, before),
                    removed * avg, 100.0 * removed / Math.max(1, before), buildNs * avg / 1e6, computeNs * avg / 1e6);
        }
        for (var group : groups) {
            if (group.samples != 0 || group.small != 0) LoggerFactory.getLogger("UnrealTrainMod/Track").info(
                    "Rail Hi-Z source [{}] source={} enabled={} transitions={} samples={} activeSamples={} smallBypass={} "
                            + "| perSample frustumTris={} potentialPct={} skippedTris={} savedPct={}",
                    IrisCompat.active() ? "iris/main" : "native/world", group.name, group.policy.enabled(),
                    group.policy.transitions(), group.samples, group.active, group.small,
                    group.before / (double)Math.max(1, group.samples), 100.0 * group.potential / Math.max(1, group.before),
                    group.saved / (double)Math.max(1, group.samples), 100.0 * group.saved / Math.max(1, group.before));
            group.samples = group.active = group.before = group.potential = group.saved = group.small = 0;
        }
        start = System.nanoTime();
        views = activeViews = samples = skips = before = hidden = removed = buildNs = computeNs = 0;
        fallback = null;
    }

    private void disable(Throwable failure) {
        failed = true;
        LoggerFactory.getLogger(RailHiZ.class).warn("Rail Hi-Z disabled, keeping frustum culling", failure);
        close();
    }

    private void releaseBuffer() {
        if (mapped != null) GL45.glUnmapNamedBuffer(staging);
        if (staging != 0) GL15.glDeleteBuffers(staging);
        mapped = null;
        staging = 0;
    }

    @Override public void close() {
        if (fence != 0) GL32.glDeleteSync(fence);
        fence = 0;
        releaseBuffer();
        if (build != null) build.release();
        if (compute != null) compute.release();
        build = compute = null;
    }
}
