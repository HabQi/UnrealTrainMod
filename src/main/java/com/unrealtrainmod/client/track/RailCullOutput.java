/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import com.unrealtrainmod.client.GpuResidency;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.world.phys.AABB;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL31;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GL33;
import org.lwjgl.opengl.GL40;
import org.lwjgl.opengl.GL44;
import org.lwjgl.system.MemoryUtil;

/** One in-flight view. A header and its visible matrices share storage, with disjoint slices per call. */
final class RailCullOutput implements AutoCloseable {
    private static final int STRIDE = RailInstanceBuffer.STRIDE;
    private static final int TARGET = GL40.GL_DRAW_INDIRECT_BUFFER;
    private static final int COPY = GL31.GL_COPY_WRITE_BUFFER;
    final int buffer = GL15.glGenBuffers();
    final int texture = GL11.glGenTextures();
    private int capacity, staging;
    private ByteBuffer mapped;
    private boolean persistent = GL.getCapabilities().OpenGL44;
    private long fence;
    private int start, culled;
    private RailCullingStats sample;
    private record Check(int header, int matrix, int first, int count, int vertices, TrackInstanceStats tier) {}
    private final List<Check> checks = new ArrayList<>();
    private boolean[] expected = new boolean[0];
    private ByteBuffer fallback;
    private int sampleBytes;

    long bytes() { return (long)capacity * STRIDE + (mapped == null ? 0 : mapped.capacity()); }
    boolean readsCommands() { return sampleBytes > 0; }

    void bind(int slots, int limit) {
        GL15.glBindBuffer(TARGET, buffer);
        if (slots <= capacity) return;
        int size = Math.min(limit, Integer.highestOneBit(Math.max(64, slots - 1)) * 2);
        GL15.glBufferData(TARGET, (long)size * STRIDE, GL15.GL_DYNAMIC_COPY);
        if (GL32.glGetBufferParameteri64(TARGET, GL15.GL_BUFFER_SIZE) != (long)size * STRIDE) {
            throw new IllegalStateException("rail indirect allocation failed");
        }
        int previous = GL11.glGetInteger(GL31.GL_TEXTURE_BINDING_BUFFER);
        try {
            GL11.glBindTexture(GL31.GL_TEXTURE_BUFFER, texture);
            GL31.glTexBuffer(GL31.GL_TEXTURE_BUFFER, GL30.GL_RGBA32F, buffer);
        } finally {
            GL11.glBindTexture(GL31.GL_TEXTURE_BUFFER, previous);
        }
        capacity = size;
        GpuResidency.pinned(this, bytes());
    }

    void sample(RailCullingStats stats, int slots, Frustum frustum, List<RailGpuCulling.Run> runs) {
        long begin = System.nanoTime();
        if (start == 0) {
            start = GL15.glGenQueries();
            culled = GL15.glGenQueries();
        }
        sample = stats;
        boolean verify = RailGpuCulling.VERIFY;
        sampleBytes = (verify ? slots : runs.size()) * STRIDE;
        if (persistent && (mapped == null || mapped.capacity() < sampleBytes)) allocateStaging();
        if (!persistent && !verify) sampleBytes = 0;
        if (readsCommands()) prepareChecks(frustum, runs, slots);
        stats.referenceNanos += System.nanoTime() - begin;
        stats.requests++;
        GL33.glQueryCounter(start, GL33.GL_TIMESTAMP);
    }

    private void prepareChecks(Frustum frustum, List<RailGpuCulling.Run> runs, int slots) {
        if (RailGpuCulling.VERIFY && expected.length < slots) expected = new boolean[capacity];
        for (var run : runs) {
            var page = run.page();
            int firstMatrix = runs.size() + run.matrix();
            checks.add(new Check(run.header(), firstMatrix, run.first(), run.count(), page.instances.references, run.tier()));
            if (!RailGpuCulling.VERIFY) continue;
            double x = page.origin.x(), z = page.origin.z();
            var bounds = page.poses.bounds;
            for (int i = 0; i < run.count(); i++) {
                int b = (run.first() + i) * 8;
                expected[firstMatrix + i] = frustum.isVisible(new AABB(
                        x + bounds[b], bounds[b + 1], z + bounds[b + 2],
                        x + bounds[b + 4], bounds[b + 5], z + bounds[b + 6]));
            }
        }
    }

    // Never map the draw buffer. Only the staging copy is host-visible and only after its fence.
    private void allocateStaging() {
        int previous = GL11.glGetInteger(COPY);
        try {
            releaseStaging();
            int size = Integer.highestOneBit(Math.max(256, sampleBytes - 1)) * 2;
            int flags = GL30.GL_MAP_READ_BIT | GL44.GL_MAP_PERSISTENT_BIT | GL44.GL_MAP_COHERENT_BIT;
            staging = GL15.glGenBuffers();
            GL15.glBindBuffer(COPY, staging);
            GL44.glBufferStorage(COPY, size, flags);
            mapped = GL30.glMapBufferRange(COPY, 0L, size, flags);
            if (mapped == null) {
                releaseStaging();
                persistent = false;
            }
            GpuResidency.pinned(this, bytes());
        } finally {
            GL15.glBindBuffer(COPY, previous);
        }
    }

    private void releaseStaging() {
        if (staging == 0) return;
        if (mapped != null) {
            GL15.glBindBuffer(COPY, staging);
            GL15.glUnmapBuffer(COPY);
            mapped = null;
        }
        GL15.glDeleteBuffers(staging);
        staging = 0;
    }

    void dispatched() {
        GL33.glQueryCounter(culled, GL33.GL_TIMESTAMP);
        if (mapped == null) return;
        long begin = System.nanoTime();
        int previous = GL11.glGetInteger(COPY);
        try {
            GL15.glBindBuffer(COPY, staging);
            GL31.glCopyBufferSubData(TARGET, COPY, 0L, 0L, sampleBytes);
        } finally {
            GL15.glBindBuffer(COPY, previous);
        }
        sample.copyNanos += System.nanoTime() - begin;
    }

    void finish() {
        fence = GL32.glFenceSync(GL32.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        if (fence == 0) throw new IllegalStateException("rail indirect fence failed");
    }

    // No blocking wait and no readback outside statistics samples. Caller restores the indirect binding.
    boolean available(RailCullingStats stats) {
        if (fence == 0) return true;
        int status = GL32.glClientWaitSync(fence, 0, 0L);
        if (status == GL32.GL_TIMEOUT_EXPIRED) return false;
        if (status == GL32.GL_WAIT_FAILED) throw new IllegalStateException("rail indirect fence lost");
        GL32.glDeleteSync(fence);
        fence = 0;
        if (sample != null && sample == stats) {
            if (GL15.glGetQueryObjecti(culled, GL15.GL_QUERY_RESULT_AVAILABLE) != 0) {
                long begin = GL33.glGetQueryObjecti64(start, GL15.GL_QUERY_RESULT);
                long end = GL33.glGetQueryObjecti64(culled, GL15.GL_QUERY_RESULT);
                stats.gpuNanos += end - begin;
                stats.timerSamples++;
            } else stats.skipped++;
            if (readsCommands()) collect(stats);
        }
        checks.clear();
        sample = null;
        return true;
    }

    private void collect(RailCullingStats stats) {
        long begin = System.nanoTime();
        var result = mapped;
        if (result == null) {
            // Explicit verification on contexts without a persistent mapping.
            if (fallback == null || fallback.capacity() < sampleBytes) {
                var replacement = MemoryUtil.memAlloc(capacity * STRIDE);
                MemoryUtil.memFree(fallback);
                fallback = replacement;
            }
            GL15.glBindBuffer(TARGET, buffer);
            GL15.glGetBufferSubData(TARGET, 0L, fallback.clear().limit(sampleBytes));
            result = fallback;
            stats.syncReads++;
        }
        long read = System.nanoTime();
        for (var check : checks) compare(result, check, stats);
        stats.readNanos += read - begin;
        stats.compareNanos += System.nanoTime() - read;
        stats.samples++;
        stats.sampleBytes += sampleBytes;
        if (stats.invalid != 0 || stats.missing != 0)
            throw new IllegalStateException("rail visibility mismatch: missing=" + stats.missing + " invalid=" + stats.invalid);
    }

    private void compare(ByteBuffer result, Check check, RailCullingStats stats) {
        int offset = check.header * STRIDE;
        int count = result.getInt(offset + 4);
        if (count < 0 || count > check.count || result.getInt(offset) != check.vertices
                || result.getInt(offset + 8) != 0 || result.getInt(offset + 12) != 0 || result.getInt(offset + 16) != 0
                || result.getInt(offset + 28) != check.vertices || result.getInt(offset + 32) != count
                || result.getInt(offset + 36) != 0 || result.getInt(offset + 40) != check.matrix
                || result.getInt(offset + 44) != check.vertices || result.getInt(offset + 48) != count
                || result.getInt(offset + 52) != 0 || result.getInt(offset + 56) != 0 || result.getInt(offset + 60) != check.matrix) {
            stats.invalid++;
            return;
        }
        check.tier.visibility(check.count, count, check.vertices / 3);
        stats.sampled += check.count;
        stats.visible += count;
        stats.sampledTriangles += (long)check.count * (check.vertices / 3);
        stats.visibleTriangles += (long)count * (check.vertices / 3);
        if (!RailGpuCulling.VERIFY) return;
        int first = check.matrix;
        int cursor = 0;
        for (int i = 0; i < count; i++) {
            int slot = first + i;
            float delta = result.getFloat(slot * STRIDE + 12);
            int id = slot + (int)delta - check.first;
            if (delta != (int)delta || id < cursor || id >= check.count) {
                stats.invalid++;
                return;
            }
            for (; cursor < id; cursor++) if (expected[first + cursor]) stats.missing++;
            if (!expected[first + id]) stats.extra++;
            cursor = id + 1;
        }
        for (; cursor < check.count; cursor++) if (expected[first + cursor]) stats.missing++;
    }

    @Override public void close() {
        if (fence != 0) GL32.glDeleteSync(fence);
        if (start != 0) {
            GL15.glDeleteQueries(start);
            GL15.glDeleteQueries(culled);
        }
        if (staging != 0) {
            int previous = GL11.glGetInteger(COPY);
            releaseStaging();
            GL15.glBindBuffer(COPY, previous);
        }
        MemoryUtil.memFree(fallback);
        GpuResidency.released(this);
        GL11.glDeleteTextures(texture);
        GL15.glDeleteBuffers(buffer);
    }
}
