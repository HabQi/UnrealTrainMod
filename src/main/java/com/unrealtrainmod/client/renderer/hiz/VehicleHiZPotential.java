/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.renderer.hiz;

import com.mojang.blaze3d.systems.RenderSystem;
import com.unrealtrainmod.client.GpuModel;
import com.unrealtrainmod.client.compat.iris.IrisCompat;
import com.unrealtrainmod.client.renderer.instancing.InstanceBuffer;
import com.unrealtrainmod.client.renderer.instancing.VehicleIndirect;
import com.unrealtrainmod.client.renderer.instancing.VehicleInstanceArray;
import com.unrealtrainmod.client.renderer.instancing.VehiclePartCulling;
import com.unrealtrainmod.client.renderer.instancing.VehicleTranslucentPotential;
import com.unrealtrainmod.client.renderer.instancing.VehicleLayerStats;
import com.unrealtrainmod.client.renderer.RenderBatch;
import com.unrealtrainmod.model.ModelBounds;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL20;
import org.slf4j.LoggerFactory;

/** Both backends consume only the current main view's depth. Shadow samples never suppress draws. */
public final class VehicleHiZPotential {
    public static final boolean ENABLED = !HiZPolicy.VEHICLES.equals("off") && VehiclePartCulling.MAIN_ENABLED;
    private static final HiZPolicy POLICY = new HiZPolicy(HiZPolicy.VEHICLES);
    private static final HiZPolicy LIGHT_POLICY = new HiZPolicy(HiZPolicy.LIGHTS);
    private static final boolean STATS = Boolean.parseBoolean(System.getProperty("unrealtrainmod.vehicleHiZStats", "true"));
    private static final VehicleHiZPotential MAIN = new VehicleHiZPotential("iris/main");
    private static final VehicleHiZPotential SHADOW = new VehicleHiZPotential("iris/shadow");
    private static VehicleHiZPotential active;
    private static int frame;
    private String scene;
    private final VehicleHiZReadback[] slots = new VehicleHiZReadback[2];
    private int nextSlot;
    private boolean failed, collect, diagnostics;
    private VehicleHiZCommands commands;
    private HiZDepth depth;
    private Sample sample;
    private Window window;

    private VehicleHiZPotential(String scene) { this.scene = scene; }

    private boolean culling() { return this == MAIN && ENABLED && POLICY.enabled(); }
    private boolean lightCulling() {
        return this == MAIN && ENABLED && LIGHT_POLICY.enabled() && !failed && !VehicleLightHiZ.failed()
                && GL.getCapabilities().OpenGL45;
    }
    private static boolean probing() { return ENABLED && (POLICY.automatic() || LIGHT_POLICY.automatic()); }

    public static boolean enabled() { return MAIN.culling() && !MAIN.failed && GL.getCapabilities().OpenGL45; }
    public static boolean lightsEnabled() { return MAIN.lightCulling(); }

    public static void beginView(boolean shadow, boolean logging) {
        frame = HiZDepth.frame();
        var pass = shadow ? SHADOW : MAIN;
        if (!shadow) {
            VehicleLightHiZ.resetView();
            pass.scene = IrisCompat.active() ? "iris/main" : "native/world";
            VehicleTranslucentPotential.beginView(pass.scene, logging, frame);
            VehicleLayerStats.beginView(pass.scene, logging, frame);
            POLICY.begin(RenderSystem.getProjectionMatrix());
            LIGHT_POLICY.begin(RenderSystem.getProjectionMatrix());
        }
        boolean probe = !shadow && probing();
        pass.diagnostics = STATS && logging;
        if (pass.diagnostics) {
            if (pass.window == null) pass.window = new Window();
            pass.window.views++;
            if (pass.culling()) pass.window.activeViews++;
            if (pass.lightCulling()) pass.window.lightViews++;
        }
        pass.collect = (pass.diagnostics || probe) && (frame & 31) == (shadow ? 23 : 7);
        if (pass.collect) {
            if (pass.window == null) pass.window = new Window();
            var slot = pass.slots[pass.nextSlot];
            if (slot != null && slot.pending != null) {
                pass.collect = false;
                pass.window.busy++;
            }
        }
        active = pass.collect || pass.culling() || pass.lightCulling() ? pass : null;
    }

    public static Sample forPart(boolean shadow) {
        var pass = active;
        if (pass == null || pass != (shadow ? SHADOW : MAIN)) return null;
        if (pass.sample == null) {
            if (!pass.collect && (pass.failed || !GL.getCapabilities().OpenGL45)) return null;
            pass.sample = new Sample(pass.collect, pass.culling(), pass.diagnostics, !shadow, pass.lightCulling());
            if (pass.failed) pass.sample.reason = "disabled_after_failure";
            else if (!GL.getCapabilities().OpenGL45) pass.sample.reason = "requires_gl45";
        }
        return pass.sample.reason == null ? pass.sample : null;
    }

    public static VehicleHiZCommands commands(int count) {
        if (active != MAIN || !MAIN.culling() || MAIN.sample == null || MAIN.sample.reason != null
                || count == 0 || count > VehicleHiZReadback.LIMIT) return null;
        if (MAIN.commands == null) MAIN.commands = new VehicleHiZCommands();
        MAIN.commands.begin(count);
        return MAIN.commands;
    }

    private VehicleHiZReadback acquire() {
        var slot = slots[nextSlot];
        if (slot == null) {
            slot = slots[nextSlot] = new VehicleHiZReadback();
            slot.initialize();
        }
        nextSlot ^= 1;
        slot.begin();
        return slot;
    }

    public static void beforeNativeDraw(Matrix4f projection, Matrix4f view, int program, Object material) {
        if (active != MAIN || MAIN.sample == null) return;
        var sample = MAIN.sample;
        if (!sample.view.equals(view)) {
            sample.reason = "view_changed";
            return;
        }
        if (program == sample.nativeProgram && material == sample.nativeMaterial) return;
        sample.nativeProgram = program;
        sample.nativeMaterial = material;
        beforeDraw(projection, program);
    }

    public static void beforeDraw(Matrix4f projection, int program) {
        var pass = active;
        if (pass == null || pass.sample == null || pass.sample.reason != null) return;
        var s = pass.sample;
        long start = s.clock();
        try {
            if (!s.projection.equals(projection)) {
                s.reason = "projection_changed";
                return;
            }
            if (!s.checkProjection(program)) {
                s.reason = "shader_projection_mismatch";
                return;
            }
            if (pass.depth == null) pass.depth = HiZDepth.get(pass == SHADOW);
            s.reason = pass.depth.check(!s.captured);
            s.stateCpu += s.clock() - start;
            if (s.reason == null && !s.captured) {
                if (s.collect) s.slot = pass.acquire();
                s.sharedDepth = !pass.depth.capture(projection, s.view, s.slot == null ? null : s.slot.build);
                s.depthGeneration = pass.depth.generation();
                s.captured = true;
            }
        } catch (IOException | RuntimeException | LinkageError failure) {
            pass.disable(failure);
            s.reason = "capture_failed";
        } finally {
            s.cpu += s.clock() - start;
        }
    }

    public static boolean draw(VehicleHiZCommands plan, int first, int count) {
        return draw(plan, first, count, null, null, null, first, count);
    }

    public static String nativeFailure() {
        var sample = MAIN.sample;
        if (active != MAIN || sample == null) return "inactive";
        if (sample.reason != null) return sample.reason;
        if (sample.unknownProjection) return "unknown_projection";
        return "no_depth";
    }

    public static boolean draw(VehicleHiZCommands plan, int first, int count, GpuModel.Mesh mesh,
                               InstanceBuffer instances, VehicleInstanceArray array, int header, int draws) {
        if (plan == null || first < 0 || active != MAIN) return false;
        // Native MDI can also consume intact headers for a run with no testable boxes.
        // Its zero-depth rows stay visible. Keep the original eligibility rule for single draws and Iris.
        boolean stream = mesh != null && VehicleIndirect.OPTIMIZE;
        if (!(stream && draws > 1) && !plan.eligible(first, count)) return false;
        var s = MAIN.sample;
        if (s.reason != null || !s.captured || s.unknownProjection) return false;
        long start = s.clock();
        try {
            plan.prepare(MAIN.depth, s.slot, instances);
        } catch (RuntimeException | LinkageError failure) {
            MAIN.disable(failure);
            s.reason = "commands_failed";
            return false;
        }
        // No fallback after submission: an already issued draw must never be replayed.
        if (mesh != null) {
            if (array == null) mesh.bindIndexedSource();
            else array.bind(mesh, MAIN.depth.commandBuffer(), plan.vertexOffset());
        }
        MAIN.depth.draw(header, draws, mesh != null);
        if (s.collect) {
            plan.record(s, first, count, draws);
            s.indirectCpu += s.clock() - start;
        }
        return true;
    }

    public static void endView() {
        var pass = active;
        active = null;
        if (pass == null || pass.sample == null) return;
        var s = pass.sample;
        pass.sample = null;
        if (s.reason == null && !s.captured) s.reason = "no_gpu_draw";
        if (pass == MAIN && s.lightApplied && (s.reason != null || s.unknownProjection))
            VehicleLightHiZ.reject(s.reason != null ? s.reason : "unknown_projection");
        if (s.reason != null) {
            if (s.collect) pass.window.reject(s.reason);
            return;
        }
        long start = s.clock();
        try {
            if (s.collect) {
                s.pack(pass.depth);
                pass.depth.submit(s, frame);
                s.cpu += s.clock() - start;
            }
            if (pass == MAIN && !s.unknownProjection && s.lights != null && s.lights.ranges > 0)
                VehicleLightHiZ.arm(s, pass.depth);
        } catch (RuntimeException | LinkageError failure) {
            pass.disable(failure);
            pass.window.reject("submit_failed");
        }
    }

    public static void endFrame(boolean logging) {
        VehicleLightHiZ.resetView();
        VehicleTranslucentPotential.endFrame(logging);
        VehicleLayerStats.endFrame(logging);
        frame = HiZDepth.frame();
        boolean diagnostics = logging && STATS;
        if (diagnostics || probing()) MAIN.poll(diagnostics);
        else MAIN.stopStats();
        if (diagnostics) SHADOW.poll(true);
        else SHADOW.stopStats();
    }

    private void poll(boolean logging) {
        if (window == null) return;
        for (var slot : slots) {
            if (slot == null || slot.pending == null || frame - slot.frame < 5) continue;
            long start = System.nanoTime();
            try {
                boolean ready = slot.ready();
                long checked = System.nanoTime();
                window.fence += checked - start;
                if (!ready) {
                    window.deferred++;
                    continue;
                }
                slot.read();
                long read = System.nanoTime();
                window.read += read - checked;
                slot.timestamps();
                window.timestamps += System.nanoTime() - read;
                var s = slot.pending;
                if (this == MAIN && ENABLED && !s.unknownProjection && s.uncopied == 0) {
                    long hidden = s.skippedTris;
                    if (!s.applied) {
                        int i = 5;
                        for (var box : s.boxes) {
                            if (box.part && s.data[i] > 0) hidden += box.tris;
                            i += 5;
                        }
                    }
                    POLICY.feedback(s.epoch, s.tris, hidden);
                }
                window.add(s);
                slot.pending = null;
            } catch (RuntimeException | LinkageError failure) {
                disable(failure);
                window.reject("read_failed");
                break;
            } finally {
                window.poll += System.nanoTime() - start;
            }
        }
        if (System.nanoTime() - window.start >= 5_000_000_000L) {
            if (logging) window.report(scene, culling());
            window = new Window();
        }
    }

    private void disable(Throwable failure) {
        failed = true;
        LoggerFactory.getLogger("UnrealTrainMod/Vehicle").warn("Vehicle Hi-Z disabled [{}]", scene, failure);
        release();
    }

    public static void clear() {
        VehicleTranslucentPotential.endFrame(false);
        VehicleLayerStats.endFrame(false);
        POLICY.reset();
        LIGHT_POLICY.reset();
        VehicleLightHiZ.clear();
        HiZDepth.clear();
        active = null;
        MAIN.reset();
        SHADOW.reset();
    }

    private void releaseSlots() {
        for (int i = 0; i < slots.length; i++) {
            if (slots[i] != null) slots[i].close();
            slots[i] = null;
        }
        nextSlot = 0;
    }

    private void release() {
        releaseSlots();
        depth = null;
        commands = null;
    }

    private void stopStats() {
        if (window == null) return;
        if (culling()) releaseSlots(); else release();
        window = null;
    }

    private void reset() {
        release();
        failed = false;
        window = null;
        sample = null;
    }

    public static final class Box {
        float left = 1, bottom = 1, right, top, nearest = 1;
        int index;
        long tris, skippedTris;
        final boolean part;

        Box(boolean part) { this.part = part; }

        void include(float x, float y, float z) {
            left = Math.min(left, x);
            bottom = Math.min(bottom, y);
            right = Math.max(right, x);
            top = Math.max(top, y);
            nearest = Math.min(nearest, z);
        }
    }

    /** Layer probe rows live after opaque rows. Light draw commands have a separate index space. */
    private static final class LayerRows {
        final ArrayList<Box> boxes = new ArrayList<>();
        int first, count;
        long tris, ranges, missing, clipped, overflow, cpu;

        int reserve(int start) {
            first = start;
            count = Math.min(boxes.size(), VehicleHiZReadback.LIMIT - start);
            overflow += boxes.size() - count;
            return start + count;
        }
    }

    public static final class Sample {
        final int epoch = POLICY.epoch();
        final int lightEpoch = LIGHT_POLICY.epoch();
        final boolean indexedLights = !IrisCompat.active();
        final boolean lightApplied;
        int depthGeneration;
        long lightCalls, lightTris, lightIndirect, lightIndirectTris, lightHidden, lightSaved, lightGpu;
        final boolean applied;
        boolean sharedDepth;
        final Matrix4f view = new Matrix4f(RenderSystem.getModelViewMatrix());
        final Matrix4f projection = new Matrix4f(RenderSystem.getProjectionMatrix());
        private final Matrix4f clip = new Matrix4f();
        private final float[] uniform = new float[16];
        private final IntOpenHashSet checkedPrograms = new IntOpenHashSet();
        private final boolean collect, details;
        VehicleHiZReadback slot;
        int width, height, levels, texture, format;
        int checkedHeaders;
        long indirectTris, skippedCommands, skippedTris, indirectCalls, indirectCommands, uncopied, mdiCalls, mdiCommands;
        long buildGpu, testGpu, cullGpu, stateCpu, indirectCpu;

        private boolean unknownProjection;
        private int nativeProgram;
        private Object nativeMaterial;
        private final Vector4f point = new Vector4f();
        private final ArrayList<Box> boxes = new ArrayList<>();
        private final LayerRows translucent, lights;
        private Box part;
        private boolean incomplete;
        private long started, cpu, tris, parts, ranges, missing, clipped;
        private String reason;
        private boolean captured;
        float[] data;

        Sample(boolean collect, boolean applied, boolean diagnostics, boolean main, boolean lightApplied) {
            this.collect = collect;
            this.details = collect && diagnostics;
            this.applied = applied;
            this.lightApplied = lightApplied;
            translucent = details && main && VehicleTranslucentPotential.ENABLED ? new LayerRows() : null;
            lights = main && (lightApplied || details && VehicleLayerStats.LIGHT_STATS
                    || collect && ENABLED && LIGHT_POLICY.automatic()) ? new LayerRows() : null;
        }
        long clock() { return collect ? System.nanoTime() : 0; }

        // A matching uniform checks the input matrix only. Shader code can still warp gl_Position.
        private boolean checkProjection(int program) {
            if (program <= 0 || GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM) != program) return false;
            if (!checkedPrograms.add(program)) return true;
            var reason = HiZDepth.checkProjection(program, projection, clip, uniform);
            if ("missing_projection".equals(reason)) {
                unknownProjection = true;
                return true;
            }
            return reason == null;
        }

        public boolean needsOpaque() { return collect || applied; }

        public void beginPart() {
            started = clock();
            if (needsOpaque()) part = new Box(true);
            incomplete = false;
            if (!projection.equals(RenderSystem.getProjectionMatrix())) reason = "projection_changed";
        }

        public void range(ModelBounds bounds, Matrix4f view, int triangles) {
            if (reason != null) return;
            if (boxes.size() >= VehicleHiZReadback.LIMIT - 1) {
                reason = "sample_limit";
                return;
            }
            ranges++;
            tris += triangles;
            part.tris += triangles;
            if (bounds == null) {
                missing++;
                incomplete = true;
                return;
            }
            if (incomplete && !details) return;
            var box = details ? new Box(false) : part;
            if (details) box.tris = triangles;
            if (!project(bounds, view, box)) {
                clipped++;
                incomplete = true;
                return;
            }
            if (!details) return;
            boxes.add(box);
            part.include(box.left, box.bottom, box.nearest);
            part.include(box.right, box.top, box.nearest);
        }

        private boolean project(ModelBounds bounds, Matrix4f view, Box box) {
            projection.mul(view, clip);
            for (int i = 0; i < 8; i++) {
                float x = (i & 1) == 0 ? bounds.minX() : bounds.maxX();
                float y = (i & 2) == 0 ? bounds.minY() : bounds.maxY();
                float z = (i & 4) == 0 ? bounds.minZ() : bounds.maxZ();
                clip.transform(point.set(x, y, z, 1));
                float w = point.w;
                if (!point.isFinite() || w <= 0 || Math.abs(point.x) >= w || Math.abs(point.y) >= w
                        || Math.abs(point.z) >= w) return false;
                box.include(0.5f + 0.5f * point.x / w, 0.5f + 0.5f * point.y / w, 0.5f + 0.5f * point.z / w);
            }
            return true;
        }

        public boolean probeLayer(boolean light) { return (light ? lights : translucent) != null && reason == null; }

        boolean ownsLight(Box box) {
            return box != null && box.index < lights.boxes.size() && lights.boxes.get(box.index) == box;
        }

        public Box layerRange(ModelBounds bounds, Matrix4f pose, RenderBatch batch, boolean nativePoseSpace) {
            long begin = clock();
            var rows = batch.isLightLayer() ? lights : translucent;
            Box candidate = null;
            int triangles = batch.indexCount() / 3;
            rows.tris += triangles;
            rows.ranges++;
            if (bounds == null) rows.missing++;
            else if (rows.boxes.size() == VehicleHiZReadback.LIMIT) rows.overflow++;
            else {
                var box = new Box(false);
                box.tris = triangles;
                if (project(bounds, nativePoseSpace ? view.mul(pose, nativePose) : pose, box)) {
                    box.index = rows.boxes.size();
                    rows.boxes.add(box);
                    if (batch.isLightLayer() && lightApplied) candidate = box;
                }
                else rows.clipped++;
            }
            rows.cpu += clock() - begin;
            return candidate;
        }

        public void nativeRange(ModelBounds bounds, Matrix4f pose, int triangles) {
            range(bounds, view.mul(pose, nativePose), triangles);
        }

        private final Matrix4f nativePose = new Matrix4f();

        public Box endPart() {
            if (part == null) return null;
            if (part.tris > 0) parts++;
            boolean valid = !incomplete && part.tris > 0 && reason == null;
            if (valid && collect) {
                part.index = boxes.size();
                boxes.add(part);
            }
            cpu += clock() - started;
            return valid ? part : null;
        }

        void skipped(int index, int triangles) {
            if (index < 0) throw new IllegalStateException("Hi-Z suppressed an untested command");
            boxes.get(index).skippedTris += triangles;
            skippedCommands++;
            skippedTris += triangles;
        }

        void pack(HiZDepth depth) {
            width = depth.width;
            height = depth.height;
            levels = depth.levels;
            texture = depth.texture;
            format = depth.format;
            int count = boxes.size();
            if (translucent != null) count = translucent.reserve(count);
            if (lights != null) count = lights.reserve(count);
            data = new float[1 + count * 5];
            data[0] = -1;
            write(boxes, 0, boxes.size());
            if (translucent != null) write(translucent.boxes, translucent.first, translucent.count);
            if (lights != null) write(lights.boxes, lights.first, lights.count);
        }

        private void write(ArrayList<Box> rows, int first, int count) {
            for (int n = 0, i = 1 + first * 5; n < count; n++) {
                var box = rows.get(n);
                data[i++] = box.left;
                data[i++] = box.bottom;
                data[i++] = box.right;
                data[i++] = box.top;
                data[i++] = box.nearest;
            }
        }
    }

    private static final class LayerResults {
        long samples, tris, ranges, tested, testTris, hidden, saved, missing, clipped, overflow, cpu, unknown;

        void add(Sample sample, LayerRows rows) {
            if (rows == null || rows.ranges == 0) return;
            if (sample.unknownProjection) { unknown++; return; }
            samples++;
            tris += rows.tris;
            ranges += rows.ranges;
            missing += rows.missing;
            clipped += rows.clipped;
            overflow += rows.overflow;
            cpu += rows.cpu;
            for (int j = 0; j < rows.count; j++) {
                float result = sample.data[5 * (rows.first + j + 1)];
                if (result < 0) { clipped++; continue; }
                long triangles = rows.boxes.get(j).tris;
                tested++;
                testTris += triangles;
                if (result > 0) {
                    hidden++;
                    saved += triangles;
                }
            }
        }

        void report(String layer, String scene, Window window) {
            double scale = 1.0 / Math.max(1, samples);
            LoggerFactory.getLogger("UnrealTrainMod/Vehicle").info(
                    "Vehicle {} Hi-Z potential [{}] estimateOnly=true samples={} projectionUnknown={} "
                            + "viewRejected={} busy={} | perSample tris={} ranges={} testedRanges={} hiddenRanges={} "
                            + "testPct={} savedTris={} savedPct={} missingBounds={} clipped={} overflow={} boxCpuMs={}",
                    layer, scene, samples, unknown, window.rejected, window.busy, tris * scale, ranges * scale,
                    tested * scale, hidden * scale, 100.0 * testTris / Math.max(1, tris),
                    saved * scale, 100.0 * saved / Math.max(1, tris),
                    missing * scale, clipped * scale, overflow * scale, cpu * scale / 1e6);
        }
    }

    private static final class Window {
        final long start = System.nanoTime();
        final Map<String, Integer> rejected = new LinkedHashMap<>();
        int views, activeViews, lightViews, samples, applied, shared, busy, clear, matched, width, height, levels, texture, format;
        long parts, ranges, partTests, rangeTests, hiddenParts, hiddenRanges, missing, clipped;
        long tris, partTestTris, rangeTestTris, partSaved, rangeSaved, cpu, poll, build, test;
        long fence, read, timestamps, deferred, state, indirectCpu, cullGpu;
        long indirectCalls, indirectCommands, indirectTris, skippedCommands, skippedTris, uncopied, skippedParts, partialParts;
        long mdiCalls, mdiCommands, checkedHeaders;
        final LayerResults translucent = new LayerResults(), lights = new LayerResults();
        int lightSamples, lightActiveSamples;
        long lightCalls, lightTris, lightIndirect, lightIndirectTris, lightHidden, lightSaved, lightGpu;
        double coverage;

        void reject(String reason) { rejected.merge(reason, 1, Integer::sum); }

        void add(Sample s) {
            samples++;
            if (s.applied) applied++;
            if (s.sharedDepth) shared++;
            if (!s.unknownProjection) matched++;
            width = s.width;
            height = s.height;
            levels = s.levels;
            texture = s.texture;
            format = s.format;
            coverage += 100.0 * s.data[0] / (width * height);
            if (s.data[0] == 0) clear++;
            parts += s.parts;
            ranges += s.ranges;
            tris += s.tris;
            missing += s.missing;
            clipped += s.clipped;
            cpu += s.cpu;
            build += s.buildGpu;
            test += s.testGpu;
            state += s.stateCpu;
            indirectCpu += s.indirectCpu;
            cullGpu += s.cullGpu;
            indirectCalls += s.indirectCalls;
            mdiCalls += s.mdiCalls;
            mdiCommands += s.mdiCommands;
            checkedHeaders += s.checkedHeaders;
            indirectCommands += s.indirectCommands;
            indirectTris += s.indirectTris;
            skippedCommands += s.skippedCommands;
            skippedTris += s.skippedTris;
            uncopied += s.uncopied;
            int i = 5;
            for (var box : s.boxes) {
                if (box.part && box.skippedTris > 0) {
                    if (box.skippedTris == box.tris) skippedParts++;
                    else partialParts++;
                }
                float result = s.data[i];
                i += 5;
                if (result < 0) {
                    if (!box.part) clipped++;
                } else if (box.part) {
                    partTests++;
                    partTestTris += box.tris;
                    if (result > 0) {
                        hiddenParts++;
                        partSaved += box.tris;
                    }
                } else {
                    rangeTests++;
                    rangeTestTris += box.tris;
                    if (result > 0) {
                        hiddenRanges++;
                        rangeSaved += box.tris;
                    }
                }
            }
            translucent.add(s, s.translucent);
            long previous = lights.saved;
            lights.add(s, s.lights);
            if (s.lights == null || s.unknownProjection) return;
            if (s.lightCalls == 0) {
                if (s.lightApplied) LIGHT_POLICY.feedback(s.lightEpoch, 1, 0);
                return;
            }
            lightSamples++;
            if (s.lightApplied) lightActiveSamples++;
            lightCalls += s.lightCalls;
            lightTris += s.lightTris;
            lightIndirect += s.lightIndirect;
            lightIndirectTris += s.lightIndirectTris;
            lightHidden += s.lightHidden;
            lightSaved += s.lightSaved;
            lightGpu += s.lightGpu;
            // A high percentage of a tiny lamp cannot pay for a dispatch, especially without shaders.
            long minimum = s.indexedLights ? 131072 : 32768;
            long saving = s.lightApplied ? s.lightSaved : lights.saved - previous;
            long before = s.lightApplied ? s.lightTris : s.lights.tris;
            LIGHT_POLICY.feedback(s.lightEpoch, before, saving >= (s.lightApplied ? minimum / 2 : minimum) ? saving : 0);
        }

        void report(String scene, boolean culling) {
            if (samples == 0 && rejected.isEmpty() && busy == 0) return;
            double avg = 1.0 / Math.max(1, samples);
            double pct = 100.0 / Math.max(1, tris);
            LoggerFactory.getLogger("UnrealTrainMod/Vehicle").info(
                    "Vehicle Hi-Z potential [{}] estimateOnly={} mapping=unverified samples={} projectionMatchedSamples={} rejected={} busy={} "
                            + "lastDepth={} format={} size={}x{} levels={} clearSamples={} depthCoveragePct={} "
                            + "| perSample opaqueTris={} parts={} testedParts={} hiddenParts={} partTestPct={} partSavedTris={} partSavedPct={} "
                            + "ranges={} testedRanges={} hiddenRanges={} rangeTestPct={} rangeSavedTris={} rangeSavedPct={} "
                            + "missingBounds={} clippedRanges={} submitCpuMs={} pollCpuMs={} buildGpuMs={} testGpuMs={} "
                            + "stateCpuMs={} fenceCpuMs={} readCpuMs={} timestampCpuMs={} deferredPolls={}",
                    scene, applied == 0, samples, matched, rejected, busy, texture, Integer.toHexString(format), width, height, levels, clear, coverage * avg,
                    tris * avg, parts * avg, partTests * avg, hiddenParts * avg, partTestTris * pct, partSaved * avg, partSaved * pct,
                    ranges * avg, rangeTests * avg, hiddenRanges * avg, rangeTestTris * pct, rangeSaved * avg, rangeSaved * pct,
                    missing * avg, clipped * avg, cpu * avg / 1e6, poll * avg / 1e6, build * avg / 1e6, test * avg / 1e6,
                    state * avg / 1e6, fence * avg / 1e6, read * avg / 1e6, timestamps * avg / 1e6, deferred);
            if (!scene.equals("iris/shadow")) {
                if (VehicleTranslucentPotential.ENABLED) translucent.report("translucent", scene, this);
                if (VehicleLayerStats.LIGHT_STATS) {
                    lights.report("light", scene, this);
                    double per = 1.0 / Math.max(1, lightSamples);
                    LoggerFactory.getLogger("UnrealTrainMod/Vehicle").info(
                            "Vehicle light Hi-Z culling [{}] mode={} enabled={} transitions={} views={} activeViews={} "
                                    + "samples={} activeSamples={} | perSample apiCalls={} indirectCalls={} indirectTris={} "
                                    + "zeroInstanceCalls={} nonEmptyCalls={} trisBefore={} skippedTris={} trisAfter={} savedPct={} cullGpuMs={}",
                            scene, HiZPolicy.LIGHTS, MAIN.lightCulling(), LIGHT_POLICY.transitions(), views, lightViews,
                            lightSamples, lightActiveSamples, lightCalls * per, lightIndirect * per, lightIndirectTris * per,
                            lightHidden * per, (lightCalls - lightHidden) * per, lightTris * per, lightSaved * per,
                            (lightTris - lightSaved) * per, 100.0 * lightSaved / Math.max(1, lightTris), lightGpu * per / 1e6);
                }
                LoggerFactory.getLogger("UnrealTrainMod/Vehicle").info(
                        "Vehicle Hi-Z culling [{}] enabled={} mode={} transitions={} views={} activeViews={} "
                                + "samples={} activeSamples={} sharedDepthSamples={} projectionUnknown={} checkedHeaders={} | perSample "
                                + "opaqueTrisBefore={} indirectCalls={} indirectCommands={} indirectTris={} "
                                + "skippedParts={} partialParts={} skippedCommands={} skippedTris={} opaqueTrisAfter={} savedPct={} uncopiedCommands={} "
                                + "indirectCpuMs={} buildGpuMs={} cullGpuMs={} mdiCalls={} mdiCommands={}",
                        scene, culling, HiZPolicy.VEHICLES, POLICY.transitions(), views, activeViews, samples, applied, shared,
                        samples - matched, checkedHeaders, tris * avg, indirectCalls * avg, indirectCommands * avg,
                        indirectTris * avg, skippedParts * avg, partialParts * avg,
                        skippedCommands * avg, skippedTris * avg, (tris - skippedTris) * avg,
                        skippedTris * pct, uncopied * avg, indirectCpu * avg / 1e6, build * avg / 1e6, cullGpu * avg / 1e6,
                        mdiCalls * avg, mdiCommands * avg);
            }
        }
    }
}
