/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.track;

import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL33;

/** Sample the track stage with timestamp pairs, without waiting or using a nested query target. */
final class TrackGpuTimer implements AutoCloseable {
    private static final int SAMPLE_INTERVAL = 16;
    private static final int QUERY_PAIRS = 4;
    private final boolean supported = GL.getCapabilities().OpenGL33 || GL.getCapabilities().GL_ARB_timer_query;
    private final int[] starts = new int[QUERY_PAIRS];
    private final int[] ends = new int[QUERY_PAIRS];
    private final int[] submitStarts = new int[QUERY_PAIRS];
    private final int[] queueStarts = new int[QUERY_PAIRS], queueEnds = new int[QUERY_PAIRS];
    private final boolean[] queueTimed = new boolean[QUERY_PAIRS];
    private final boolean[] pending = new boolean[QUERY_PAIRS];
    private final boolean[] eligible = new boolean[QUERY_PAIRS];
    private final boolean[] animated = new boolean[QUERY_PAIRS];
    private final long[] windows = new long[QUERY_PAIRS];
    private final Spans[] spans = new Spans[QUERY_PAIRS];

    /** Timestamp only changes of source, never block on a query. Drop a fragmented sample as a unit. */
    private static final class Spans {
        final SubmissionStats.Counter[] owners = new SubmissionStats.Counter[128];
        final int[] stamps = new int[owners.length + 1];
        int size;
        boolean overflow;

        void change(SubmissionStats.Counter owner) {
            if (overflow || (size == 0 ? owner == null : owners[size-1] == owner)) return;
            if (size == owners.length && owner != null) { overflow = true; return; }
            if (stamps[size] == 0) stamps[size] = GL15.glGenQueries();
            GL33.glQueryCounter(stamps[size], GL33.GL_TIMESTAMP);
            if (owner != null) owners[size++] = owner;
        }

        void collect() {
            if (overflow || size == 0) return;
            long start = GL33.glGetQueryObjecti64(stamps[0], GL15.GL_QUERY_RESULT);
            for (int i = 0; i < size; i++) {
                long end = GL33.glGetQueryObjecti64(stamps[i+1], GL15.GL_QUERY_RESULT);
                owners[i].sample += end - start;
                start = end;
            }
            for (int i = 0; i < size; i++) {
                var c = owners[i];
                if (c.sample == 0) continue;
                c.gpu += c.sample;
                c.gpuViews++;
                c.sample = 0;
            }
        }
    }

    void source(SubmissionStats.Counter counter) {
        if (active >= 0) spans[active].change(counter);
    }
    private int active = -1;
    private int framesUntilSample;

    boolean supported() { return supported; }

    void beginFrame(long window, TrackRenderStats stats) {
        if (!supported) return;
        for (int i = 0; i < QUERY_PAIRS; i++) {
            if (!pending[i] || GL15.glGetQueryObjecti(ends[i], GL15.GL_QUERY_RESULT_AVAILABLE) == GL11.GL_FALSE) continue;
            pending[i] = false;
            // A result belongs to the window and render path that submitted it, not the one polling it.
            if (eligible[i] && windows[i] == window) {
                long start = GL33.glGetQueryObjecti64(starts[i], GL15.GL_QUERY_RESULT);
                long end = GL33.glGetQueryObjecti64(ends[i], GL15.GL_QUERY_RESULT);
                stats.gpuSpan(end - start, animated[i]);
                spans[i].collect();
                if (queueTimed[i]) {
                    long queueEnd = GL33.glGetQueryObjecti64(queueEnds[i], GL15.GL_QUERY_RESULT);
                    stats.culling.queueNanos += queueEnd - GL33.glGetQueryObjecti64(queueStarts[i], GL15.GL_QUERY_RESULT);
                    stats.culling.submitNanos += queueEnd - GL33.glGetQueryObjecti64(submitStarts[i], GL15.GL_QUERY_RESULT);
                    stats.culling.queueSamples++;
                }
            }
        }
        if (framesUntilSample > 0) {
            framesUntilSample--;
            return;
        }
        framesUntilSample = SAMPLE_INTERVAL - 1;
        for (int i = 0; i < QUERY_PAIRS; i++) {
            if (pending[i]) continue;
            if (starts[i] == 0) {
                starts[i] = GL15.glGenQueries();
                ends[i] = GL15.glGenQueries();
            }
            windows[i] = window;
            if (spans[i] == null) spans[i] = new Spans();
            spans[i].size = 0;
            spans[i].overflow = false;
            queueTimed[i] = false;
            GL33.glQueryCounter(starts[i], GL33.GL_TIMESTAMP);
            active = i;
            return;
        }
        // All pairs are still in flight. Skip this sample instead of synchronizing with the GPU.
    }

    void beginSubmit() {
        if (active < 0) return;
        if (submitStarts[active] == 0) {
            submitStarts[active] = GL15.glGenQueries();
            queueStarts[active] = GL15.glGenQueries();
            queueEnds[active] = GL15.glGenQueries();
        }
        GL33.glQueryCounter(submitStarts[active], GL33.GL_TIMESTAMP);
    }

    void beginQueue() {
        if (active < 0) return;
        GL33.glQueryCounter(queueStarts[active], GL33.GL_TIMESTAMP);
    }

    void endQueue() {
        if (active < 0) return;
        GL33.glQueryCounter(queueEnds[active], GL33.GL_TIMESTAMP);
        queueTimed[active] = true;
    }

    void endFrame(boolean include, boolean animation) {
        if (active == -1) return;
        GL33.glQueryCounter(ends[active], GL33.GL_TIMESTAMP);
        eligible[active] = include;
        animated[active] = animation;
        pending[active] = true;
        active = -1;
    }

    @Override
    public void close() {
        for (int i = 0; i < QUERY_PAIRS; i++) {
            if (starts[i] != 0) GL15.glDeleteQueries(starts[i]);
            if (spans[i] != null) for (int id : spans[i].stamps) if (id != 0) GL15.glDeleteQueries(id);
            if (ends[i] != 0) GL15.glDeleteQueries(ends[i]);
            if (submitStarts[i] != 0) GL15.glDeleteQueries(submitStarts[i]);
            if (queueStarts[i] != 0) GL15.glDeleteQueries(queueStarts[i]);
            if (queueEnds[i] != 0) GL15.glDeleteQueries(queueEnds[i]);
        }
    }
}
