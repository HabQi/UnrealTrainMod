/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client;

import com.mojang.blaze3d.vertex.VertexBuffer;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import java.nio.IntBuffer;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import net.minecraft.resources.ResourceLocation;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.KHRNoError;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** GL checks run on the render thread. Only the long-frame observer reads the volatile markers. */
public final class RenderDiagnostics {
    private static final Logger LOG = LoggerFactory.getLogger("UnrealTrainMod/RenderDiag");
    private static RenderDiagnostics current;

    private final Thread renderer = Thread.currentThread();
    private final ScheduledExecutorService observer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon(true).name("UTM render diagnostics").factory());
    private final Set<String> reported = new HashSet<>();
    private final IntOpenHashSet checkedTargets = new IntOpenHashSet();
    private volatile long start, frame;
    private volatile String marker;
    private volatile ResourceLocation lastVehicle;
    private long lastStall, lastReport;
    private boolean sample, iris;
    private int frames, blits, presented, checks, ranges, multi, rejected, stateChecks, issues;
    private final int drawBuffers = GL11.glGetInteger(GL20.GL_MAX_DRAW_BUFFERS);

    private RenderDiagnostics() {
        int flags = GL11.glGetInteger(GL30.GL_CONTEXT_FLAGS);
        LOG.info("enabled renderer={} version={} contextFlags=0x{} noError={} profile={}",
                GL11.glGetString(GL11.GL_RENDERER), GL11.glGetString(GL11.GL_VERSION), Integer.toHexString(flags),
                (flags & KHRNoError.GL_CONTEXT_FLAG_NO_ERROR_BIT_KHR) != 0, GpuMemory.profile());
        observer.scheduleWithFixedDelay(this::watch, 100, 100, TimeUnit.MILLISECONDS);
    }

    public static void beginFrame(boolean inWorld, boolean iris) {
        if (!inWorld || !ClientConfig.LOG_RENDER_DIAGNOSTICS.getAsBoolean()) {
            if (current != null) stop();
            return;
        }
        if (current == null) current = new RenderDiagnostics();
        var d = current;
        long now = System.nanoTime();
        d.start = 0;
        d.sample = d.lastReport == 0 || now - d.lastReport >= 1_000_000_000L || d.iris != iris;
        if (d.sample) {
            if (d.frames > 0) d.report(now);
            d.lastReport = now;
            d.reported.clear();
            d.checkedTargets.clear();
        }
        d.iris = iris;
        d.frames++;
        d.frame++;
        d.lastVehicle = null;
        d.marker = "prepare";
        d.start = now;
    }

    private void report(long now) {
        LOG.info("windowMs={} backend={} frame={} frames={} blits={} presented={} irisChecks={} ranges={} multi={} rejected={} stateChecks={} issues={} pressure={} freeMiB={}",
                (now - lastReport) / 1_000_000L, iris ? "iris" : "native", frame, frames, blits, presented,
                checks, ranges, multi, rejected, stateChecks, issues, GpuMemory.pressure(), GpuMemory.availableMiB);
        frames = blits = presented = checks = ranges = multi = rejected = stateChecks = issues = 0;
    }

    public static void stop() {
        var d = current;
        if (d == null) return;
        current = null;
        d.start = 0;
        d.observer.shutdownNow();
        if (d.frames > 0) d.report(System.nanoTime());
        LOG.info("disabled");
    }

    private void watch() {
        long since = start;
        if (since == 0 || since == lastStall) return;
        long elapsed = (System.nanoTime() - since) / 1_000_000L;
        if (elapsed < 350) return;
        long id = frame;
        String stage = marker;
        var vehicle = lastVehicle;
        if (start != since) return;
        lastStall = since;
        // Emit the marker first, even if the JVM cannot obtain a stack during a driver failure.
        LOG.warn("longFrame frame={} elapsedMs={} lastMarker={} lastVehicle={}", id, elapsed, stage, vehicle);
        var stack = renderer.getStackTrace();
        if (start == since) LOG.warn("renderStack frame={} {}", id,
                Arrays.toString(Arrays.copyOf(stack, Math.min(stack.length, 18))));
    }

    public static boolean enabled() { return current != null; }
    public static boolean sampling() { return current != null && current.sample; }

    public static void mark(String stage) {
        if (current != null) current.marker = stage;
    }

    public static void vehicle(boolean shadow, ResourceLocation id) {
        if (current == null) return;
        current.lastVehicle = id;
        current.marker = shadow ? "shadowVehicle" : "mainVehicle";
    }

    public static void afterBlit() {
        if (current == null || current.start == 0) return;
        current.marker = "afterBlit";
        current.blits++;
    }

    public static void presented() {
        if (current == null || current.start == 0) return;
        current.start = 0;
        current.presented++;
    }

    private boolean first(String kind) {
        issues++;
        return reported.add(kind);
    }

    public static void check(String key, int expected, int actual) {
        var d = current;
        d.stateChecks++;
        if (expected != actual && d.first(key)) {
            LOG.warn("stateMismatch frame={} lastMarker={} key={} expected={} actual={} lastVehicle={}",
                    d.frame, d.marker, key, expected, actual, d.lastVehicle);
        }
    }

    public static void checkTargets(int fbo, int[] targets, boolean restored) {
        String phase = restored ? "emissive.restored" : "emissive.isolated";
        check(phase + ".fbo", fbo, GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING));
        for (int i = 0; i < current.drawBuffers; i++) {
            int target = GL11.glGetInteger(GL20.GL_DRAW_BUFFER0 + i);
            int expected = i < targets.length ? targets[i] : GL11.GL_NONE;
            check(phase + ".drawBuffer" + i, expected, target);
        }
    }

    public static void checkDrawTarget(boolean background) {
        int fbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        // The same target can be used with a different draw-buffer layout for background lights.
        if (!current.checkedTargets.add(background ? ~fbo : fbo)) return;
        check("drawFramebufferStatus[" + fbo + "]", GL30.GL_FRAMEBUFFER_COMPLETE,
                GL30.glCheckFramebufferStatus(GL30.GL_DRAW_FRAMEBUFFER));
    }

    static int allocated(int bytes) {
        int actual = GL15.glGetBufferParameteri(GL15.GL_ARRAY_BUFFER, GL15.GL_BUFFER_SIZE);
        check("vboBytes", bytes, actual);
        return Math.min(bytes, actual);
    }

    /** Vehicle ranges occupy two consecutive halves. Track pages supply separate first/count buffers. */
    public static boolean validDraw(VertexBuffer buffer, int first, int vertices, IntBuffer starts,
                                    int count, IntBuffer trackCounts) {
        var d = current;
        d.checks++;
        int capacity = buffer instanceof StagedVertexBuffer staged ? staged.vertexCapacity() : 0;
        if (buffer == null || buffer.isInvalid()) return d.reject("released", first, vertices, capacity, count);
        if (starts == null) return d.validRange(first, vertices, capacity, 0);
        long required = trackCounts == null ? 2L * count : count;
        if (count <= 0 || !starts.isDirect() || starts.position() != 0 || starts.remaining() < required
                || trackCounts != null && (!trackCounts.isDirect() || trackCounts.position() != 0 || trackCounts.remaining() != count)) {
            return d.reject("rangeBuffer", first, vertices, capacity, count);
        }
        if (count > 1) d.multi++;
        for (int i = 0; i < count; i++) {
            int size = trackCounts == null ? starts.get(count + i) : trackCounts.get(i);
            if (!d.validRange(starts.get(i), size, capacity, i)) return false;
        }
        return true;
    }

    private boolean validRange(int first, int size, int capacity, int index) {
        ranges++;
        if (first < 0 || size < 0 || size % 3 != 0 || (long)first + size > capacity)
            return reject("bounds", first, size, capacity, index);
        return true;
    }

    private boolean reject(String reason, int first, int size, int capacity, int index) {
        rejected++;
        if (first(reason)) LOG.warn("skipDraw frame={} lastMarker={} reason={} first={} vertices={} capacity={} index={} lastVehicle={}",
                frame, marker, reason, first, size, capacity, index, lastVehicle);
        return false;
    }
}
