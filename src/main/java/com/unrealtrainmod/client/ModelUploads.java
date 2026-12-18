/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import java.util.ArrayDeque;

/** Shared first-use budget, also active in menus. Finished resources become visible at a frame boundary. */
public final class ModelUploads {
    public static final int SLICE_BYTES = 512 * 1024;
    private static int maxSlices = 16;
    private static long budgetNanos = 2_000_000L;
    private static final ArrayDeque<Task> PREVIEWS = new ArrayDeque<>();
    private static ByteBufferBuilder workspace;

    private static final ArrayDeque<Task> TASKS = new ArrayDeque<>();
    private static final ArrayDeque<Runnable> COMMITS = new ArrayDeque<>();
    private static int slices;
    private static long elapsed, frame, uploadNanos, uploadBytes, packingNanos;

    public interface Task {
        /** Progress at most one bounded slice. True removes this task from the queue. */
        boolean step();
    }

    private ModelUploads() {}

    /** The render thread consumes and closes each result inside a single slice. */
    public static ByteBufferBuilder workspace() {
        if (workspace == null) workspace = new ByteBufferBuilder(SLICE_BYTES);
        else workspace.clear();
        return workspace;
    }
    public static void releaseWorkspace() {
        if (workspace != null) { workspace.close(); workspace = null; }
    }
    /** A preview can borrow a world resource, but only a world request can promote a preview. */
    public static final class Request {
        private Task previewTask;
        private boolean previewOnly;
        private long requestedFrame = -1;
        private int lastPriority;

        public void touch(Object owner, boolean preview, boolean reduced) {
            int priority = preview ? 0 : reduced ? 2 : 3;
            if (requestedFrame == frame && priority <= lastPriority) return;
            requestedFrame = frame;
            lastPriority = priority;
            if (!preview && previewOnly) {
                if (previewTask != null && PREVIEWS.remove(previewTask)) TASKS.addLast(previewTask);
                previewTask = null;
                previewOnly = false;
            }
            GpuResidency.used(owner, priority);
        }

        public void enqueue(Task task) {
            previewOnly = lastPriority == 0;
            if (previewOnly) {
                previewTask = task;
                PREVIEWS.addLast(task);
            } else TASKS.addLast(task);
        }

        public boolean previewOnly() { return previewOnly; }
        public boolean abandoned() { return previewOnly && requestedFrame < frame - 1; }
        public void finished() { previewTask = null; }
        public void reset() {
            previewTask = null;
            previewOnly = false;
            requestedFrame = -1;
        }
    }
    public static long frame() { return frame; }
    static boolean worldPending() { return !TASKS.isEmpty(); }
    public static void enqueue(Task task) { TASKS.addLast(task); }
    public static void commit(Runnable commit) { COMMITS.addLast(commit); }
    public static boolean run(int size, long allocation, Runnable operation) {
        if (slices >= maxSlices || elapsed >= budgetNanos || size > SLICE_BYTES) return false;
        if (allocation > 0 && !GpuResidency.canStartUpload(allocation)) return false;
        long start = System.nanoTime();
        try { operation.run(); }
        finally {
            long nanos = System.nanoTime() - start;
            elapsed += nanos; uploadNanos += nanos; uploadBytes += size; slices++;
        }
        return true;
    }
    public static void packed(long nanos) { packingNanos += nanos; }

    public static void beginFrame() {
        RenderSystem.assertOnRenderThread();
        frame++;
        boolean low = GpuMemory.low() || GpuMemory.critical();
        maxSlices = low ? 8 : 16;
        budgetNanos = low ? 1_500_000L : 2_000_000L;
        int commits = COMMITS.size();
        for (int i = 0; i < commits; i++) COMMITS.removeFirst().run();
        slices = 0; elapsed = 0;
        ModelPreparation.beginFrame();
        // Static track pages run during the views, after this queue. Leave room for their four steps.
        drain(TASKS, maxSlices - 4, budgetNanos / 2);
    }

    public static void endFrame() {
        // Selected previews still make progress under sustained world streaming.
        if (!PREVIEWS.isEmpty() && (frame & 3) == 0) drain(PREVIEWS, slices + 1, budgetNanos);
        drain(TASKS, maxSlices, budgetNanos);
        drain(PREVIEWS, GpuMemory.constrained() ? Math.min(maxSlices, slices + 1) : maxSlices, budgetNanos);
    }

    private static void drain(ArrayDeque<Task> queue, int sliceLimit, long timeLimit) {
        int idle = queue.size();
        while (idle > 0 && !queue.isEmpty() && slices < sliceLimit && slices < maxSlices && elapsed < timeLimit) {
            int previous = slices;
            var task = queue.removeFirst();
            if (!task.step()) queue.addLast(task);
            idle = slices == previous ? idle - 1 : queue.size();
        }
    }
    static void clear() { TASKS.clear(); PREVIEWS.clear(); COMMITS.clear(); releaseWorkspace(); }

    static String statistics() {
        String result = "uploadsPending=" + (TASKS.size() + PREVIEWS.size()) + " upload=" + uploadBytes + "B renderPrepareUpload="
                + uploadNanos / 1_000_000.0 + "ms renderPacking=" + packingNanos / 1_000_000.0 + "ms";
        uploadNanos = uploadBytes = packingNanos = 0;
        return result;
    }
}
