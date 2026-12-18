/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.compat.iris;

import com.unrealtrainmod.client.GpuMemory;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.unrealtrainmod.client.ClientConfig;
import com.unrealtrainmod.client.FrameRenderStats;
import com.unrealtrainmod.client.ModelUploads;
import com.unrealtrainmod.client.RenderCategory;
import com.unrealtrainmod.client.RenderDiagnostics;
import com.unrealtrainmod.client.TrainEntityRenderer;
import com.unrealtrainmod.client.model.LoadedModel;
import com.unrealtrainmod.client.model.VehicleLivery;
import com.unrealtrainmod.client.model.LoadedModel.Detail;
import com.unrealtrainmod.client.model.PartSelection;
import com.unrealtrainmod.client.renderer.ModelDrawSink;
import com.unrealtrainmod.client.renderer.RenderBatch;
import com.unrealtrainmod.client.renderer.instancing.BatchPotential;
import com.unrealtrainmod.client.renderer.instancing.VehicleQueuePotential;
import com.unrealtrainmod.client.renderer.instancing.VehiclePartCulling;
import com.unrealtrainmod.client.renderer.hiz.VehicleHiZPotential;
import com.unrealtrainmod.client.renderer.instancing.VehicleTranslucentPotential;
import com.unrealtrainmod.client.renderer.instancing.VehicleLayerStats;
import com.unrealtrainmod.client.renderer.SurfaceLighting;
import com.unrealtrainmod.client.renderer.VehicleFlareRenderer;
import com.unrealtrainmod.client.renderer.TrainModelRenderer;
import com.unrealtrainmod.client.renderer.TrainModelRenderer.PartStatus;
import com.unrealtrainmod.client.renderer.TrainModelRenderer.ShadowLevel;
import com.unrealtrainmod.client.texture.MaterialTexture;
import com.unrealtrainmod.compat.rtm.script.VehicleScriptManager;
import com.unrealtrainmod.vehicle.VehicleFlare;
import net.minecraft.resources.ResourceLocation;
import com.unrealtrainmod.entity.TrainEntity;
import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.vehicle.VehiclePose;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.world.entity.Entity;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryUtil;

/** Entity-local commands share a frame pool. The independent shadow view can be built before the main view. */
public final class IrisModelRenderer {
    private static final BatchPotential MAIN = new BatchPotential("iris/main");
    private static final BatchPotential SHADOW = new BatchPotential("iris/shadow");

    static void endFrame() {
        if (!GpuMemory.constrained()) prefetchApproachingLights();
        boolean logging = ClientConfig.LOG_VEHICLE_INSTANCING_STATS.getAsBoolean();
        if (logging) {
            MAIN.finishView();
            SHADOW.finishView();
        } else {
            MAIN.reset();
            SHADOW.reset();
        }
    }

    private static final class Command {
        private RenderBatch batch;
        private LoadedModel.Instance instance;
        private Detail detail;
        private PoseStack.Pose pose;
        private int light;
        private float emission;
        private PartSelection.Surface surface;
        private boolean exact, dedicated;

        void set(RenderBatch batch, PoseStack.Pose pose, int light, float emission, PartSelection.Surface surface) {
            this.batch = batch;
            this.pose = pose;
            this.light = light;
            this.emission = emission;
            this.surface = surface;
            exact = dedicated = false;
        }
        RenderBatch batch() { return batch; }
        PoseStack.Pose pose() { return pose; }
        int light() { return light; }
        void clear() { batch = null; pose = null; instance = null; }
    }
    private static final class Prepared {
        private VehicleHiZPotential.Box hiZ;
        private Command source;
        private IrisBatch material;
        private PoseStack.Pose pose;
        private Matrix4f view;
        private int light;
        private PartSelection.Surface surface;
        private IrisGeometryCache.Mesh solidGpu, clippedGpu, lightGpu;

        void set(IrisBatch material, PoseStack.Pose pose, Matrix4f view, int light,
                 IrisGeometryCache.Mesh solidGpu, IrisGeometryCache.Mesh clippedGpu, IrisGeometryCache.Mesh lightGpu,
                 PartSelection.Surface surface) {
            this.material = material;
            this.pose = pose;
            this.view = view;
            this.light = light;
            this.solidGpu = solidGpu;
            this.clippedGpu = clippedGpu;
            this.lightGpu = lightGpu;
            this.surface = surface;
            hiZ = null;
        }
        IrisBatch material() { return material; }
        PoseStack.Pose pose() { return pose; }
        Matrix4f view() { return view; }
        int light() { return light; }
        IrisGeometryCache.Mesh solidGpu() { return solidGpu; }
        IrisGeometryCache.Mesh clippedGpu() { return clippedGpu; }
        IrisGeometryCache.Mesh lightGpu() { return lightGpu; }
        void clear() {
            source = null;
            material = null;
            pose = null;
            view = null;
            solidGpu = clippedGpu = lightGpu = null;
            hiZ = null;
        }
    }
    /** Owned matrices are not reused until the next frame, after deferred transparency is discarded. */
    private static final class ViewPose {
        private final PoseStack.Pose pose = new PoseStack().last();
        private final Matrix4f view = new Matrix4f();

        void set(PoseStack.Pose viewPose, PoseStack.Pose local) {
            pose.pose().set(viewPose.pose()).mul(local.pose());
            pose.normal().set(viewPose.normal()).mul(local.normal());
            view.set(RenderSystem.getModelViewMatrix()).mul(pose.pose());
        }
    }
    private static final Comparator<Prepared> GPU_RANGE_ORDER = Comparator
            .comparingLong((Prepared draw) -> draw.solidGpu().storage.order)
            .thenComparingInt(draw -> draw.solidGpu().firstVertex)
            .thenComparingInt(draw -> draw.solidGpu().vertices);
    private static final class OpaqueCommand {
        VehicleHiZPotential.Box hiZ;
        Prepared draw;
        RenderType type;
        long state;
        int first, vertices;
        boolean mixedLod, decal;
        void set(Prepared draw, RenderType type, long state) {
            this.draw = draw;
            this.type = type;
            this.state = state;
            hiZ = draw.hiZ;
            mixedLod = false;
            decal = draw.material().batch.decal();
            first = draw.solidGpu().firstVertex;
            vertices = draw.solidGpu().vertices;
        }
    }
    /** View matrices are immutable for the frame; inserted keys retain a cached full-value hash. */
    private static final class PoseKey {
        private Matrix4f view;
        private int hash, id;

        void lookup(Matrix4f view) {
            this.view = view;
            hash = view.hashCode();
        }
        void set(PoseKey lookup, int id) {
            view = lookup.view;
            hash = lookup.hash;
            this.id = id;
        }
        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object other) {
            return this == other || other instanceof PoseKey key && view.equals(key.view);
        }
    }
    private static final class MaterialGroup {
        private final Long2ObjectOpenHashMap<List<Prepared>> states = new Long2ObjectOpenHashMap<>();
        private final List<List<Prepared>> lists = new ArrayList<>();
        private long[] order = new long[0];
        private int count, poseRuns, lastPose = -1;
        private boolean decal;

        void add(Prepared draw, int pose, boolean diagnostics) {
            if (diagnostics) {
                if (lastPose != pose) poseRuns++;
                lastPose = pose;
            }
            long state = ((long) pose << 32) | (draw.light() & 0xffffffffL);
            var group = states.get(state);
            if (group == null) {
                if (count == lists.size()) lists.add(new ArrayList<>());
                if (count == order.length) order = Arrays.copyOf(order, Math.max(4, count * 2));
                order[count] = state;
                group = lists.get(count++);
                states.put(state, group);
            }
            group.add(draw);
        }
        int sort(boolean diagnostics) {
            if (count > 1) Arrays.sort(order, 0, count);
            if (!diagnostics) return 0;
            int poses = 0, previous = -1;
            for (int i = 0; i < count; i++) {
                int pose = (int) (order[i] >>> 32);
                if (pose != previous) poses++;
                previous = pose;
            }
            return poses;
        }
        void clear() {
            states.clear();
            for (int i = 0; i < count; i++) lists.get(i).clear();
            count = poseRuns = 0;
            lastPose = -1;
        }
    }
    /** Sample existing opaque groups only; no vertex reads, triangle walks or changes to draw order. */
    private static final class RangeDiagnostics {
        private record VertexSource(float[] vertices, int[] colors) {}
        private static final Comparator<Prepared> RANGE_ORDER = Comparator
                .comparingInt((Prepared draw) -> draw.material().firstSolid)
                .thenComparingInt(draw -> draw.material().solidCount);
        private final IdentityHashMap<IrisGeometryCache.Storage, Boolean> buffers = new IdentityHashMap<>();
        private final HashSet<VertexSource> vertices = new HashSet<>();
        private final IdentityHashMap<IndexedMesh, List<Prepared>> sources = new IdentityHashMap<>();
        private final List<List<Prepared>> sourceLists = new ArrayList<>();
        private int sourceCount;

        void inspect(Iterable<MaterialGroup> materials, IrisRenderStats.RangeSample sample, long start) {
            try {
                for (var material : materials) for (int i = 0; i < material.count; i++) {
                    var draws = material.states.get(material.order[i]);
                    sample.stateGroups++;
                    sample.requests += draws.size();
                    sample.maxGroup = Math.max(sample.maxGroup, draws.size());
                    if (draws.size() > 1) { sample.multiGroups++; sample.multiRequests += draws.size(); }
                    try {
                        for (var draw : draws) {
                            var batch = draw.material();
                            sample.triangles += batch.solidCount / 3;
                            buffers.put(draw.solidGpu().storage, Boolean.TRUE);
                            var mesh = batch.solidMesh;
                            vertices.add(new VertexSource(mesh.vertices(), mesh.colors()));
                            var ranges = sources.get(mesh);
                            if (ranges == null) {
                                if (sourceCount == sourceLists.size()) sourceLists.add(new ArrayList<>());
                                ranges = sourceLists.get(sourceCount++);
                                sources.put(mesh, ranges);
                            }
                            ranges.add(draw);
                        }
                        sample.bufferGroups += buffers.size();
                        sample.sourceGroups += sourceCount;
                        sample.vertexSets += vertices.size();
                        for (var ranges : sources.values()) inspectSource(ranges, sample);
                    } finally {
                        buffers.clear();
                        vertices.clear();
                        sources.clear();
                        for (int j = 0; j < sourceCount; j++) sourceLists.get(j).clear();
                        sourceCount = 0;
                    }
                }
            } finally {
                sample.nanos = System.nanoTime() - start;
                IrisRenderStats.rangeDiagnostics(sample.nanos);
            }
        }
        private static void inspectSource(List<Prepared> ranges, IrisRenderStats.RangeSample sample) {
            if (ranges.size() > 1) ranges.sort(RANGE_ORDER);
            int previousFirst = -1, previousCount = 0;
            long end = -1;
            for (var draw : ranges) {
                int first = draw.material().firstSolid, count = draw.material().solidCount;
                if (end >= 0 && first == end) sample.adjacentJoins++;
                else {
                    sample.contiguousRuns++;
                    if (end >= 0) {
                        if (first > end) sample.gapBreaks++;
                        else sample.overlapBreaks++;
                    }
                }
                if (first == previousFirst && count == previousCount) sample.duplicateRanges++;
                end = (long) first + count;
                previousFirst = first;
                previousCount = count;
            }
        }
    }
    private record FlareCommand(VehicleFlare definition, ResourceLocation texture, Matrix4f pose,
                                int color, float strength) {}

    /** Keep a FULL fallback once per part and frame, even if the first view is waiting for GPU data. */
    private static final class FullPart {
        private int first = -1, end;
        private final List<FlareCommand> flares = new ArrayList<>();
    }

    private static final class Snapshot implements ModelDrawSink, AutoCloseable {
        private final IrisGeometryCache.ShadowPools shadowPools = new IrisGeometryCache.ShadowPools();
        private final List<Command> commands = new ArrayList<>();
        private final List<Command> shadowCommands = new ArrayList<>();
        private final IdentityHashMap<LoadedModel.Instance, FullPart> fullParts = new IdentityHashMap<>();
        private FullPart capturing;
        private boolean shadowOnly, shadowUsedFull;
        private final List<Prepared> prepared = new ArrayList<>();
        private final List<Command> commandPool = new ArrayList<>();
        private final List<Prepared> preparedPool = new ArrayList<>();
        private final List<ViewPose> viewPosePool = new ArrayList<>();
        private int commandCount, preparedCount, viewPoseCount;
        private final LinkedHashMap<RenderType, MaterialGroup> opaque = new LinkedHashMap<>();
        private final List<MaterialGroup> opaqueGroups = new ArrayList<>();
        private final IdentityHashMap<Matrix4f, PoseKey> opaqueSnapshots = new IdentityHashMap<>();
        private final HashMap<PoseKey, PoseKey> opaquePoses = new HashMap<>();
        private final List<PoseKey> opaquePosePool = new ArrayList<>();
        private final PoseKey opaqueLookup = new PoseKey();
        private int opaquePoseCount;
        private final List<OpaqueCommand> opaqueCommands = new ArrayList<>();
        private int opaqueCommandCount;
        private IntBuffer multiRanges;
        private IrisVehicleBatch vehicleBatch;
        private RangeDiagnostics rangeDiagnostics;
        private final SortBuffer sorted = new SortBuffer();
        private boolean poseReady;
        private ShadowLevel shadowLevel = ShadowLevel.SHARED;
        private Detail detail, shadowDetail;
        private final IdentityHashMap<LoadedModel.Instance, Detail> lastParts = new IdentityHashMap<>();
        private final IdentityHashMap<LoadedModel.Instance, Long> lightWaitSince = new IdentityHashMap<>();
        private Detail requestedDetail;
        private boolean forceFull;
        private boolean reducedLightsVisible;
        private double lastDistance;
        private LoadedModel lastModel;
        private ResourceLocation modelId;
        private VehiclePose vehiclePose;
        private int lights;
        private VehicleLivery livery = VehicleLivery.DEFAULT;
        private final List<FlareCommand> flares = new ArrayList<>();

        private void addCommand(RenderBatch batch, PoseStack.Pose pose, int light, float emission, PartSelection.Surface surface) {
            if (commandCount == commandPool.size()) {
                commandPool.add(new Command());
                IrisRenderStats.commandPoolGrew();
            }
            var command = commandPool.get(commandCount++);
            command.set(batch, pose, light, emission, surface);
        }

        private FullPart captureFull(LoadedModel.Instance instance, Runnable draw) {
            var part = fullParts.computeIfAbsent(instance, ignored -> new FullPart());
            if (part.first < 0) {
                capturing = part;
                int first = commandCount;
                try {
                    draw.run();
                    part.first = first;
                    part.end = commandCount;
                } finally {
                    capturing = null;
                }
            }
            return part;
        }

        private void addPrepared(IrisBatch material, PoseStack.Pose pose, Matrix4f view, int light,
                                 IrisGeometryCache.Mesh solidGpu, IrisGeometryCache.Mesh clippedGpu,
                                 IrisGeometryCache.Mesh lightGpu, Command source) {
            if (preparedCount == preparedPool.size()) {
                preparedPool.add(new Prepared());
                IrisRenderStats.preparedPoolGrew();
            }
            var draw = preparedPool.get(preparedCount++);
            draw.source = source;
            draw.set(material, pose, view, light, solidGpu, clippedGpu, lightGpu, source.surface);
            prepared.add(draw);
        }

        private ViewPose viewPose(PoseStack.Pose view, PoseStack.Pose local) {
            if (viewPoseCount == viewPosePool.size()) {
                viewPosePool.add(new ViewPose());
                IrisRenderStats.viewPosePoolGrew();
            }
            var posed = viewPosePool.get(viewPoseCount++);
            posed.set(view, local);
            return posed;
        }

        private void clearCommands() {
            commands.clear();
            shadowCommands.clear();
            detail = shadowDetail = null;
            shadowUsedFull = false;
            flares.clear();
            for (var part : fullParts.values()) {
                part.first = -1;
                part.flares.clear();
            }
            for (int i = 0; i < commandCount; i++) commandPool.get(i).clear();
            commandCount = 0;
        }

        private void resetFrame() {
            clearCommands();
            reducedLightsVisible = false;
            prepared.clear();
            for (int i = 0; i < preparedCount; i++) preparedPool.get(i).clear();
            preparedCount = viewPoseCount = 0;
            poseReady = false;
            vehiclePose = null;
        }

        private int opaquePose(Matrix4f view) {
            var pose = opaqueSnapshots.get(view);
            if (pose != null) return pose.id;
            opaqueLookup.lookup(view);
            pose = opaquePoses.get(opaqueLookup);
            if (pose == null) {
                if (opaquePoseCount == opaquePosePool.size()) opaquePosePool.add(new PoseKey());
                pose = opaquePosePool.get(opaquePoseCount);
                pose.set(opaqueLookup, opaquePoseCount++);
                opaquePoses.put(pose, pose);
            }
            opaqueSnapshots.put(view, pose);
            return pose.id;
        }
        private void clearOpaque(int groups) {
            for (int i = 0; i < opaqueCommandCount; i++) {
                var command = opaqueCommands.get(i);
                command.draw = null;
                command.type = null;
                command.hiZ = null;
            }
            opaqueCommandCount = 0;
            opaque.clear();
            for (int i = 0; i < groups; i++) opaqueGroups.get(i).clear();
            opaqueSnapshots.clear();
            opaquePoses.clear();
            opaqueLookup.view = null;
            for (int i = 0; i < opaquePoseCount; i++) opaquePosePool.get(i).view = null;
            opaquePoseCount = 0;
        }
        private int mergeOpaque(boolean decals) {
            int before = 0;
            for (var material : opaque.entrySet()) {
                var group = material.getValue();
                if (group.decal != decals) continue;
                for (int i = 0; i < group.count; i++) {
                    var draws = group.states.get(group.order[i]);
                    before += draws.size();
                    if (draws.size() > 1) draws.sort(GPU_RANGE_ORDER);
                    OpaqueCommand previous = null;
                    for (var draw : draws) {
                        var mesh = draw.solidGpu();
                        mesh.markDraw();
                        if (previous != null && previous.draw.solidGpu().storage == mesh.storage
                                && (long) previous.first + previous.vertices == mesh.firstVertex) {
                            previous.vertices += mesh.vertices;
                            if (previous.hiZ != draw.hiZ) previous.hiZ = null;
                            previous.mixedLod |= previous.draw.source.detail != draw.source.detail
                                    || previous.draw.source.dedicated != draw.source.dedicated;
                            previous.decal |= draw.material().batch.decal();
                        } else {
                            if (opaqueCommandCount == opaqueCommands.size()) opaqueCommands.add(new OpaqueCommand());
                            previous = opaqueCommands.get(opaqueCommandCount++);
                            previous.set(draw, material.getKey(), group.order[i]);
                        }
                    }
                }
            }
            return before;
        }

        private int runEnd(int first) {
            var command = opaqueCommands.get(first);
            int end = first + 1;
            while (end < opaqueCommandCount) {
                var next = opaqueCommands.get(end);
                if (next.type != command.type || next.state != command.state
                        || next.draw.solidGpu().storage != command.draw.solidGpu().storage) break;
                end++;
            }
            return end;
        }

        // Only join complete adjacent calls. Never split an existing MultiDraw to fill the uniform table.
        private int drawVehicleRuns(IrisDrawScope scope, int first, int end, boolean shadow,
                                    IrisRenderStats.MainBatches stats, IrisVehicleInstances cross) {
            var command = opaqueCommands.get(first);
            var draw = command.draw;
            // RenderType includes texture, sidedness, emissive state, temporal slot and main-pass decal state.
            if ((!shadow && draw.material().batch.decal()) || scope.vehicleBatchRejected(command.type)) return end;
            int limit = first + IrisVehicleBatch.LIMIT;
            int next = end, calls = 1, poseChanges = 0;
            while (next < opaqueCommandCount && next < limit) {
                var candidate = opaqueCommands.get(next);
                if (candidate.type != command.type || candidate.draw.solidGpu().storage != draw.solidGpu().storage) break;
                int stop = runEnd(next);
                if (stop > limit) break;
                if (stats != null && (candidate.state >>> 32) != (opaqueCommands.get(next - 1).state >>> 32)) poseChanges++;
                next = stop;
                calls++;
            }
            if (calls == 1) return end;
            if (cross != null && !reorderable(first, next)) cross.barrier(scope);
            if (vehicleBatch == null) vehicleBatch = new IrisVehicleBatch();
            prepareRanges(first, next);
            for (int i = first; i < next; i++) {
                var part = opaqueCommands.get(i).draw;
                vehicleBatch.set(i - first, part.view(), part.light());
            }
            boolean submitted = scope.drawVehicleBatch(draw.solidGpu(), multiRanges, next - first, command.type,
                    draw.view(), draw.light(), vehicleBatch, shadow, stats, first);
            if (shadow) IrisRenderStats.shadowBatch(submitted, next - first, calls);
            else if (submitted && stats != null) {
                stats.batches++;
                stats.ranges += next - first;
                stats.saved += calls - 1;
                stats.poseSaved += poseChanges;
            }
            return submitted ? next : end;
        }

        private void prepareRanges(int first, int end) {
            int count = end - first;
            int size = Math.multiplyExact(count, 2);
            if (multiRanges == null || multiRanges.capacity() < size) {
                var replacement = MemoryUtil.memAllocInt(Math.max(16, size));
                MemoryUtil.memFree(multiRanges);
                multiRanges = replacement;
            }
            multiRanges.clear();
            for (int i = 0; i < count; i++) {
                var command = opaqueCommands.get(first + i);
                multiRanges.put(i, command.first);
                multiRanges.put(count + i, command.vertices);
            }
        }

        private boolean reorderable(int first, int end) {
            var draw = opaqueCommands.get(first).draw;
            var detail = draw.source.detail;
            int alpha = draw.material().batch.alphaPass(false);
            for (int j = first; j < end; j++) {
                var range = opaqueCommands.get(j);
                if (range.decal || range.mixedLod || range.draw.source.detail != detail
                        || range.draw.source.dedicated != draw.source.dedicated
                        || range.draw.material().batch.alphaPass(false) != alpha) return false;
            }
            return true;
        }

        private void sampleQueue(VehicleQueuePotential queue, int first, int end, IntBuffer ranges,
                                 boolean multiState, long identity, int temporal) {
            var command = opaqueCommands.get(first);
            var draw = command.draw;
            var material = draw.material();
            var detail = draw.source.detail;
            int alpha = material.batch.alphaPass(false);
            boolean capture;
            if (ranges == null) {
                capture = queue.draw(command.type, RenderSystem.getShader(), identity, detail, alpha,
                        draw.solidGpu().storage, command.first, command.vertices, command.decal, temporal,
                        command.mixedLod, material.solidMesh, material.firstSolid, material.solidCount);
            } else {
                boolean compatible = temporal == 0 && reorderable(first, end);
                capture = queue.multiDraw(command.type, RenderSystem.getShader(), identity, detail, alpha,
                        draw.solidGpu().storage, ranges, multiState, command.decal, compatible);
            }
            if (capture) for (int j = first; j < end; j++) {
                var part = opaqueCommands.get(j).draw;
                queue.capture(part.view(), part.light());
            }
        }

        @Override public void close() {
            try { VehicleScriptManager.releasePreview(this); }
            finally {
                MemoryUtil.memFree(multiRanges);
                multiRanges = null;
            }
        }
        @Override public boolean worldView() { return true; }
        @Override public int lights() { return lights; }
        @Override public VehicleLivery livery() { return livery; }
        @Override public void livery(VehicleLivery value) { livery = value; }
        @Override public void lights(int value) { lights = value; }
        @Override public void submitGeometry(LoadedModel.Geometry source, PartSelection selection,
                                             PoseStack.Pose pose, int light, boolean directionalLighting) {
            submitGeometry(source, selection, pose, light, directionalLighting, SurfaceLighting.NONE);
        }
        @Override public void submitGeometry(LoadedModel.Geometry source, PartSelection selection,
                                             PoseStack.Pose pose, int light, boolean directionalLighting, SurfaceLighting lighting) {
            if (shadowOnly && !selection.surface().opaque()) return;
            PoseStack.Pose local = null;
            var batches = selection.irisBatches();
            for (var batch : batches) {
                if (!batch.lightLayer().enabled(lights)) continue;
                if (shadowOnly && (batch.isLightLayer() || batch.category() == RenderCategory.BLEND)) continue;
                if (local == null) local = pose.copy();
                addCommand(livery.bind(batch), local, batch.lightLayer().emissive() ? LightTexture.FULL_BRIGHT : lighting.light(light),
                        batch.lightLayer().emissive() ? 1 : lighting.emission(), selection.surface());
            }
        }
        @Override public void submitFlare(VehicleFlare flare,
                                          ResourceLocation texture, PoseStack.Pose pose, int color, float strength) {
            if (shadowOnly) return;
            var target = capturing == null ? flares : capturing.flares;
            target.add(new FlareCommand(flare, texture, new Matrix4f(pose.pose()), color, strength));
        }
    }
    /** Stable ascending view-Z sort; no objects are allocated per triangle. */
    private static final class SortBuffer {
        private int[] command = new int[0], triangle = new int[0], order = new int[0], scratch = new int[0];
        private float[] depth = new float[0];
        private int count;
        void add(int commandIndex, int triangleIndex, float z) {
            if (count == order.length) {
                int capacity = Math.max(256, count * 2);
                command = Arrays.copyOf(command, capacity); triangle = Arrays.copyOf(triangle, capacity);
                order = Arrays.copyOf(order, capacity); scratch = new int[capacity]; depth = Arrays.copyOf(depth, capacity);
            }
            command[count] = commandIndex; triangle[count] = triangleIndex; depth[count] = z; order[count] = count;
            count++;
        }
        void sort() {
            for (int width = 1; width < count; width = width > count / 2 ? count : width * 2) {
                for (int start = 0; start < count;) {
                    int middle = (int)Math.min((long)count, (long)start + width);
                    int end = (int)Math.min((long)count, (long)middle + width);
                    int left = start, right = middle;
                    for (int out = start; out < end; out++) {
                        if (right == end || left < middle && depth[order[left]] <= depth[order[right]]) scratch[out] = order[left++];
                        else scratch[out] = order[right++];
                    }
                    start = end;
                }
                int[] swap = order; order = scratch; scratch = swap;
            }
        }
    }
    private static final IdentityHashMap<Entity, Snapshot> ENTITIES = new IdentityHashMap<>();
    private static final class BatchReadiness {
        long frame = -1;
        boolean ready, solidFailed;
        BatchReadiness range;
        IrisGeometryCache.Mesh solid, clipped;
    }
    private static final IdentityHashMap<RenderBatch, BatchReadiness> BATCH_READINESS = new IdentityHashMap<>();
    // A MIXED batch can cast a shadow before its translucent masks are ready for the main view.
    private static final IdentityHashMap<RenderBatch, BatchReadiness> MIXED_SHADOW_READINESS = new IdentityHashMap<>();
    private IrisModelRenderer() {}

    public static VehiclePose vehiclePose(TrainEntity entity, float partialTick) {
        var snapshot = ENTITIES.computeIfAbsent(entity, ignored -> new Snapshot());
        if (!snapshot.poseReady) {
            snapshot.vehiclePose = entity.renderPose(partialTick);
            snapshot.poseReady = true;
        }
        return snapshot.vehiclePose;
    }

    public static void render(Entity identity, LoadedModel model, VehiclePose vehiclePose, TrainEntity train,
                              float partialTick, PoseStack viewPose, MultiBufferSource buffers, int light, Detail requested) {
        boolean shadow = IrisCompat.shadowPass();
        if (RenderDiagnostics.enabled()) RenderDiagnostics.vehicle(shadow, train == null ? null : train.getModelId());
        try (var metrics = IrisRenderStats.begin(IrisRenderStats.VEHICLE, shadow)) {
            long start = IrisRenderStats.clock();
            var snapshot = ENTITIES.computeIfAbsent(identity, ignored -> new Snapshot());
            snapshot.modelId = train == null ? null : train.getModelId();
            if (snapshot.lastModel != model) {
                snapshot.clearCommands();
                snapshot.fullParts.clear();
                snapshot.lastParts.clear();
                snapshot.lightWaitSince.clear();
                snapshot.lastDistance = 0;
                snapshot.shadowLevel = ShadowLevel.SHARED;
                snapshot.lastModel = model;
            }
            if (shadow) snapshot.shadowLevel = shadowLevel(train, snapshot.shadowLevel);
            boolean independent = shadow && snapshot.shadowLevel != ShadowLevel.SHARED;
            var stats = shadow ? IrisShadowStats.shadowModel(train) : null;
            var detail = independent ? snapshot.shadowDetail : snapshot.detail;
            if (detail == null) {
                var pools = IrisVehicleBatch.SHADOW_ENABLED && shadow && train != null ? snapshot.shadowPools : null;
                try {
                    detail = selectDetail(snapshot, model, vehiclePose, train, partialTick, light, requested, independent, stats, pools);
                } finally {
                    if (pools != null) pools.clear();
                }
                if (detail == null) return;
                if (independent) snapshot.shadowDetail = detail;
                else snapshot.detail = detail;
            }
            if (detail != Detail.FULL) IrisRenderStats.rigidVehicle(detail == Detail.REDUCED);
            prepare(snapshot, viewPose, shadow, stats);
            IrisRenderStats.prepare(start);
            int temporal = IrisVehicleReprojection.capture(train, viewPose, shadow);
            var ranges = IrisRenderStats.rangeSample(train);
            var stream = IrisVehicleInstances.enter(train != null, shadow, buffers, temporal);
            try (var timer = shadow ? IrisShadowStats.timeVehicle() : train != null ? FrameRenderStats.timeVehicle() : null) {
                draw(snapshot, buffers, shadow, temporal, ranges, stream);
            }
            if (!snapshot.prepared.isEmpty()) IrisShadowStats.submitted(train, stats, independent && !snapshot.shadowUsedFull);
        } finally {
            RenderDiagnostics.mark(shadow ? "afterShadowVehicle" : "afterMainVehicle");
        }
    }

    // Use the last main view, after the translucent pass has selected its actual light texture.
    // Demand uploads have already been queued. Only warm the nearest one or two approaching cars.
    private static void prefetchApproachingLights() {
        var camera = Minecraft.getInstance().gameRenderer.getMainCamera().getPosition();
        double boundary = TrainEntityRenderer.reducedReturnDistance(GpuMemory.lod(false));
        double range = boundary + (GpuMemory.low() ? 4 : 8);
        TrainEntity first = null, second = null;
        double nearest = Double.POSITIVE_INFINITY, next = Double.POSITIVE_INFINITY;
        for (var entry : ENTITIES.entrySet()) {
            var snapshot = entry.getValue();
            if (!snapshot.reducedLightsVisible || snapshot.requestedDetail != Detail.REDUCED
                    || !(entry.getKey() instanceof TrainEntity train) || train.lights() == 0) {
                snapshot.lastDistance = 0;
                continue;
            }
            double distance = train.getBoundingBox().distanceToSqr(camera);
            double previous = snapshot.lastDistance;
            snapshot.lastDistance = distance;
            if (distance >= previous || distance > range * range || distance >= next) continue;
            if (distance < nearest) {
                second = first;
                next = nearest;
                first = train;
                nearest = distance;
            } else {
                second = train;
                next = distance;
            }
        }
        if (first != null) prefetchRigid(first);
        if (second != null && !GpuMemory.low()) prefetchRigid(second);
    }

    private static void prefetchRigid(TrainEntity train) {
        var snapshot = ENTITIES.get(train);
        var model = snapshot.lastModel;
        int lights = train.lights();
        long frame = ModelUploads.frame();
        for (var instance : model.instances()) {
            // Scripted parts need their actual pass selection. Never execute a script speculatively.
            if (snapshot.lastParts.get(instance) != Detail.REDUCED || instance.hasRenderScript()
                    || instance.irBinding() != null) continue;
            var batches = instance.rigidParts().irisBatches();
            boolean lit = false;
            for (var batch : batches) {
                if (!batch.lightLayer().emissive() || !batch.lightLayer().enabled(lights)) continue;
                readyBatch(model.livery().bind(batch), frame, false, false);
                lit = true;
            }
            if (!lit) continue;
            IrisRenderStats.lightLodPrefetch();
            for (var batch : batches) if (!batch.isLightLayer())
                readyBatch(model.livery().bind(batch), frame, false, false);
        }
    }

    private static ShadowLevel shadowLevel(TrainEntity train, ShadowLevel previous) {
        if (train == null || !GpuMemory.shadowLod()
                || TrainModelRenderer.forceFullDetail(train)) return ShadowLevel.SHARED;
        double scale = GpuMemory.lod(false);
        double near = (previous == ShadowLevel.SHARED ? 8 : 6) * scale;
        double far = (previous == ShadowLevel.DEDICATED ? 20 : 24) * scale;
        var camera = Minecraft.getInstance().gameRenderer.getMainCamera();
        double distanceSquared = train.getBoundingBox().distanceToSqr(camera.getPosition());
        if (distanceSquared >= far * far) return ShadowLevel.DEDICATED;
        return distanceSquared >= near * near ? ShadowLevel.REDUCED : ShadowLevel.SHARED;
    }

    private static Detail selectDetail(Snapshot snapshot, LoadedModel model, VehiclePose pose, TrainEntity train,
                                       float partialTick, int light, Detail requested, boolean independent,
                                       IrisShadowStats.Model stats, IrisGeometryCache.ShadowPools pools) {
        if (!independent) {
            if (snapshot.requestedDetail != requested) snapshot.lightWaitSince.clear();
            snapshot.requestedDetail = requested;
            snapshot.forceFull = train == null || TrainModelRenderer.forceFullDetail(train);
        }
        // Keep the distance hysteresis intact while comparing the two far geometries.
        var level = independent ? snapshot.shadowLevel : ShadowLevel.SHARED;
        var effective = level == ShadowLevel.DEDICATED && !GpuMemory.shadowLod2() ? ShadowLevel.REDUCED : level;
        return TrainModelRenderer.submitWorld(snapshot, model, pose, train, partialTick, new PoseStack(), light,
                independent ? Detail.REDUCED : requested, effective,
                (instance, detail, reduced, draw) -> {
                    boolean dedicated = reduced != null && reduced.dedicatedShadow();
                    var status = submitPart(snapshot, instance, detail, draw, independent, dedicated, pools);
                    if (independent && stats != null)
                        stats.attempt(instance, detail, reduced, snapshot.lights(), status, effective);
                    return status;
                },
                instance -> {
                    if (independent && requested != Detail.REDUCED) return false;
                    var last = snapshot.lastParts.get(instance);
                    return last == null || last == Detail.REDUCED && usesExactRanges(instance, last);
                }, independent ? Map.of() : snapshot.lastParts);
    }

    private static boolean castsShadow(Command command) {
        return command.surface.opaque() && !command.batch.isLightLayer() && command.batch.category() != RenderCategory.BLEND;
    }

    private static PartStatus submitPart(Snapshot snapshot, LoadedModel.Instance instance, Detail detail, Runnable draw,
                                         boolean independent, boolean dedicated, IrisGeometryCache.ShadowPools pools) {
        var target = independent ? snapshot.shadowCommands : snapshot.commands;
        int firstCommand = target.size(), first = snapshot.commandCount, firstFlare = snapshot.flares.size();
        boolean exact = usesExactRanges(instance, detail);
        boolean committed = false;
        try {
            FullPart full = null;
            int end;
            if (detail == Detail.FULL) {
                if (independent) snapshot.shadowUsedFull = true;
                full = snapshot.captureFull(instance, draw);
                first = full.first;
                end = full.end;
            } else {
                snapshot.shadowOnly = independent;
                draw.run();
                end = snapshot.commandCount;
            }
            long frame = ModelUploads.frame();
            boolean ready = true;
            boolean failed = false;
            var previous = snapshot.lastParts.get(instance);
            boolean switching = !independent && previous != null && previous != detail
                    && detail == snapshot.requestedDetail;
            boolean lightsReady = true;
            for (int i = first; i < end; i++) {
                var command = snapshot.commandPool.get(i);
                if (independent && full != null && !castsShadow(command)) continue;
                target.add(command);
                var batch = command.batch();
                command.instance = instance;
                command.detail = detail;
                command.dedicated = dedicated;
                command.exact = exact;
                if (batch.isLightLayer()) {
                    // Capture already filtered the light mask, including script-selected layers.
                    if (switching && batch.lightLayer().emissive())
                        lightsReady &= readyBatch(batch, frame, false, false).ready;
                    continue;
                }
                var state = readyBatch(batch, frame, exact, independent && batch.category() == RenderCategory.MIXED,
                        pools != null && castsShadow(command) ? pools : null);
                ready &= state.ready;
                if (detail != Detail.FULL) {
                    failed |= batch.category() == RenderCategory.CUTOUT && state.solidFailed;
                    failed |= MaterialTexture.failed(batch.texture());
                }
            }
            if (!independent && detail == Detail.REDUCED && instance.irBinding() != null) {
                // Register temporarily hidden distant parts in the same cache as their eventual draws.
                for (var part : instance.distantIrParts()) for (var original : part.selection().irisBatches()) {
                    var batch = snapshot.livery().bind(original);
                    if (batch.isLightLayer()) continue;
                    var state = readyBatch(batch, frame, exact, false);
                    ready &= state.ready;
                    failed |= MaterialTexture.failed(batch.texture());
                    failed |= batch.category() == RenderCategory.CUTOUT && state.solidFailed;
                }
            }
            if (failed) return PartStatus.FAILED;
            if (!ready) {
                IrisRenderStats.basePartPending();
                return PartStatus.PENDING;
            }
            if (!independent) {
                if (switching && !lightsReady && !snapshot.forceFull) {
                    long now = System.nanoTime();
                    long start = snapshot.lightWaitSince.computeIfAbsent(instance, ignored -> now);
                    int limitMillis = GpuMemory.critical() ? 100 : GpuMemory.constrained() ? 350 : 750;
                    if (now - start < limitMillis * 1_000_000L) {
                        IrisRenderStats.lightLodWait();
                        return PartStatus.LIGHT_PENDING;
                    }
                    IrisRenderStats.lightLodTimeout();
                }
                if (detail == snapshot.requestedDetail) snapshot.lightWaitSince.remove(instance);
                snapshot.lastParts.put(instance, detail);
                if (full != null && !full.flares.isEmpty()) snapshot.flares.addAll(full.flares);
            }
            committed = true;
            return PartStatus.DRAWN;
        } finally {
            snapshot.shadowOnly = false;
            if (!committed) target.subList(firstCommand, target.size()).clear();
            if (!committed && detail != Detail.FULL) {
                snapshot.flares.subList(firstFlare, snapshot.flares.size()).clear();
                for (int i = first; i < snapshot.commandCount; i++) snapshot.commandPool.get(i).clear();
                snapshot.commandCount = first;
            }
        }
    }

    private static boolean usesExactRanges(LoadedModel.Instance instance, Detail detail) {
        var script = instance.scriptLod();
        return detail == Detail.REDUCED && instance.irBinding() != null
                || detail != Detail.FULL && script != null && script.usesE353Ranges();
    }

    public static boolean renderPart(LoadedModel.Instance instance, String name, PoseStack pose, MultiBufferSource buffers, int light) {
        var selection = instance.model().partsByName().get(name);
        if (selection == null) return false;
        boolean shadow = IrisCompat.shadowPass();
        try (var metrics = IrisRenderStats.begin(IrisRenderStats.VEHICLE, shadow); var snapshot = new Snapshot()) {
            long start = IrisRenderStats.clock();
            snapshot.submit(instance, selection, new PoseStack(), light);
            snapshot.commands.addAll(snapshot.commandPool);
            if (!baseReady(snapshot)) {
                IrisRenderStats.basePartPending();
                return true;
            }
            prepare(snapshot, pose, shadow, null);
            IrisRenderStats.prepare(start);
            IrisVehicleInstances.beforeExternalDraw();
            try (var timer = shadow ? IrisShadowStats.timeVehicle() : null) {
                draw(snapshot, buffers, shadow, 0, null, null);
            }
        }
        return true;
    }

    private static boolean baseReady(Snapshot snapshot) {
        boolean ready = true;
        long frame = ModelUploads.frame();
        for (var command : snapshot.commands) {
            if (!command.batch().isLightLayer()) ready &= readyBatch(command.batch(), frame, false, false).ready;
        }
        return ready;
    }

    private static BatchReadiness readyBatch(RenderBatch batch, long frame, boolean exact, boolean mixedShadow) {
        return readyBatch(batch, frame, exact, mixedShadow, null);
    }

    private static BatchReadiness readyBatch(RenderBatch batch, long frame, boolean exact, boolean mixedShadow,
                                             IrisGeometryCache.ShadowPools pools) {
        var cache = mixedShadow ? MIXED_SHADOW_READINESS : BATCH_READINESS;
        var state = cache.computeIfAbsent(batch, ignored -> new BatchReadiness());
        if (exact) {
            if (state.range == null) state.range = new BatchReadiness();
            state = state.range;
        }
        if (state.frame != frame) {
            state.frame = frame;
            state.solid = state.clipped = null;
            state.solidFailed = false;
            // Only cold requests need a page assignment. Mesh views are valid for this frame.
            state.ready = prepareBatch(state, batch, exact, mixedShadow, state.ready ? null : pools);
        }
        return state;
    }

    private static IrisGeometryCache.Mesh requestSolid(IrisBatch material, boolean exact) {
        return exact
                ? IrisGeometryCache.requestRangeOpaque(material.solidMesh, material.firstSolid, material.solidCount, material.forceOpaque)
                : IrisGeometryCache.requestVehicleOpaque(material.solidMesh, material.firstSolid, material.solidCount, material.forceOpaque);
    }

    private static boolean prepareBatch(BatchReadiness state, RenderBatch batch, boolean exact, boolean shadowOnly,
                                        IrisGeometryCache.ShadowPools pools) {
        if (!IrisBatch.prepare(batch)) return false;
        if (batch.isLightLayer()) {
            var gpu = IrisGeometryCache.requestVehicleLight(batch.mesh(), batch.firstIndex(), batch.indexCount());
            state.solid = gpu;
            boolean ready = IrisGeometryCache.accepted(gpu, batch.mesh(), batch.firstIndex(), batch.indexCount(), false, true);
            // A failed geometry upload uses the existing buffered path with the original texture.
            boolean fill = IrisTranslucentQueue.usesFill() && batch.opaqueLightCount() != 0 && !(ready && gpu == null);
            if (fill) ready &= IrisMaterials.ready(batch.texture(), IrisMaterials.Mask.FILL);
            if (!fill || batch.opaqueLightCount() < batch.indexCount()) ready &= MaterialTexture.ready(batch.texture());
            return ready;
        }
        // Masks read the source pixels directly. Only stage the original GPU texture if a pass binds it.
        boolean ready = true;
        var material = IrisBatch.get(batch);
        if (material.solidCount != 0) {
            if (pools != null) pools.register(material, exact);
            var gpu = requestSolid(material, exact);
            if (gpu != null && gpu.ready()) state.solid = gpu;
            else {
                state.solidFailed = exact
                        ? IrisGeometryCache.rangeOpaqueFailed(material.solidMesh, material.firstSolid, material.solidCount, material.forceOpaque)
                        : IrisGeometryCache.vehicleOpaqueFailed(material.solidMesh, material.forceOpaque);
                ready = state.solidFailed;
            }
            if (material.forceOpaque) ready &= IrisMaterials.ready(batch.texture(), IrisMaterials.Mask.OPAQUE);
            else if (batch.category() == RenderCategory.MIXED) {
                ready &= IrisMaterials.ready(batch.texture(), IrisMaterials.Mask.SOLID);
                if (batch.decal()) ready &= MaterialTexture.ready(batch.texture());
                // Fully opaque vertex colors can still sample translucent pixels from a mixed texture.
                if (!shadowOnly) ready &= IrisMaterials.ready(batch.texture(), IrisMaterials.Mask.BLEND);
            } else ready &= MaterialTexture.ready(batch.texture());
        }
        if (!shadowOnly && material.clippedCount != 0) {
            ready &= IrisMaterials.ready(batch.texture(), IrisMaterials.Mask.CLIPPED);
            if (GpuMemory.transparency() == ClientConfig.TranslucentRenderMode.PERFORMANCE) {
                var gpu = IrisGeometryCache.requestVehicle(material.clippedMesh, material.firstClipped, material.clippedCount, false);
                state.clipped = gpu;
                ready &= IrisGeometryCache.accepted(gpu, material.clippedMesh, material.firstClipped, material.clippedCount, false, false);
            }
        }
        return ready;
    }

    private static void prepare(Snapshot snapshot, PoseStack viewPose, boolean shadow, IrisShadowStats.Model stats) {
        snapshot.prepared.clear();
        boolean staticTransparency = !shadow
                && GpuMemory.transparency() == ClientConfig.TranslucentRenderMode.PERFORMANCE;
        PoseStack.Pose local = null, posed = null;
        Matrix4f view = null;
        boolean supported = false;
        boolean independent = shadow && snapshot.shadowLevel != ShadowLevel.SHARED;
        long frame = ModelUploads.frame();
        var commands = independent ? snapshot.shadowCommands : snapshot.commands;
        for (var command : commands) {
            if (shadow && !independent && !castsShadow(command)) continue;
            var batch = command.batch();
            // One submission shares a local pose across its batches; each view prepares it independently.
            if (local != command.pose()) {
                local = command.pose();
                var slot = snapshot.viewPose(viewPose.last(), local);
                posed = slot.pose;
                supported = IrisGeometryCache.supportsPose(posed.pose());
                view = slot.view;
            }
            IrisGeometryCache.Mesh lightGpu = null;
            if (batch.isLightLayer()) {
                if (command.detail == Detail.REDUCED && batch.lightLayer().emissive()
                        && !command.instance.hasRenderScript()) snapshot.reducedLightsVisible = true;
                boolean materialReady = IrisBatch.prepare(batch);
                boolean geometryReady = true;
                if (supported) {
                    var state = BATCH_READINESS.get(batch);
                    lightGpu = state != null && state.frame == frame ? state.solid
                            : IrisGeometryCache.requestVehicleLight(batch.mesh(), batch.firstIndex(), batch.indexCount());
                    geometryReady = IrisGeometryCache.accepted(lightGpu, batch.mesh(), batch.firstIndex(), batch.indexCount(), false, true);
                }
                // Cached lights select their texture when the translucent shader is active.
                // Only failed uploads and unsupported poses may reach the CPU light path without a mesh.
                if (!materialReady || !geometryReady || lightGpu == null && !MaterialTexture.ready(batch.texture())) {
                    var lights = shadow || snapshot.modelId == null ? null : VehicleLayerStats.lights();
                    if (lights != null) lights.skipPreparation(!materialReady ? "material_pending"
                            : !geometryReady ? "geometry_pending" : "cpu_texture_unavailable");
                    IrisRenderStats.lightBatchSkipped();
                    continue;
                }
            }
            var material = IrisBatch.get(batch, command.emission >= 1);
            boolean opaque = command.surface.opaque();
            boolean cachedTranslucent = command.surface.translucent() && staticTransparency;
            IrisGeometryCache.Mesh solidGpu = null, clippedGpu = null;
            if (supported && !batch.isLightLayer() && (opaque || cachedTranslucent)) {
                var state = readyBatch(batch, frame, command.exact, independent && batch.category() == RenderCategory.MIXED);
                solidGpu = state.solid;
                if (cachedTranslucent) clippedGpu = state.clipped;
            }
            if (opaque && material.solidCount != 0) material.solidType(0, shadow);
            snapshot.addPrepared(material, posed, view, command.light(), solidGpu, clippedGpu, lightGpu, command);
        }
        if (snapshot.modelId != null) selectVisibleParts(snapshot, shadow, stats);
        if (!shadow && !snapshot.flares.isEmpty()) {
            var flareView = new Matrix4f(RenderSystem.getModelViewMatrix()).mul(viewPose.last().pose());
            for (var flare : snapshot.flares) {
                VehicleFlareRenderer.enqueue(flare.definition(), flare.texture(), flare.pose(), flareView,
                        RenderSystem.getProjectionMatrix(), flare.color(), flare.strength());
            }
        }
    }

    /** Compact only this view's prepared references. The other view can reuse the same animated commands. */
    private static void selectVisibleParts(Snapshot snapshot, boolean shadow, IrisShadowStats.Model stats) {
        var culling = VehiclePartCulling.current();
        if (culling == null && stats == null) return;
        var draws = snapshot.prepared;
        int kept = 0;
        for (int start = 0; start < draws.size();) {
            var source = draws.get(start).source;
            var instance = source.instance;
            int end = start, triangles = 0;
            if (culling != null) culling.beginPart();
            do {
                var draw = draws.get(end++);
                var material = draw.material();
                var batch = material.batch;
                int opaque = draw.surface.opaque() && !batch.isLightLayer() ? material.solidCount / 3 : 0;
                triangles += opaque;
                if (culling != null) {
                    if (shadow) culling.include(material.solidMesh, material.firstSolid, material.solidCount,
                            draw.pose().pose(), opaque);
                    else culling.include(batch.mesh(), batch.firstIndex(), batch.indexCount(), draw.pose().pose(), opaque);
                }
            } while (end < draws.size() && draws.get(end).source.instance == instance);
            if (culling == null || !culling.finishPart(instance.definition().role())) {
                var sample = VehicleHiZPotential.forPart(shadow);
                if (sample != null && culling != null) {
                    sample.beginPart();
                    for (int i = start; i < end; i++) {
                        var draw = draws.get(i);
                        var material = draw.material();
                        var batch = material.batch;
                        if (batch.decal()) continue;
                        boolean opaque = sample.needsOpaque() && draw.surface.opaque() && draw.solidGpu() != null;
                        boolean lamp = batch.isLightLayer();
                        boolean layer = sample.probeLayer(lamp) && (lamp || draw.surface.translucent()
                                && batch.category() != RenderCategory.CUTOUT);
                        if (!opaque && !layer) continue;
                        var bounds = shadow
                                ? culling.cachedBounds(material.solidMesh, material.firstSolid, material.solidCount)
                                : culling.cachedBounds(batch.mesh(), batch.firstIndex(), batch.indexCount());
                        if (opaque) sample.range(bounds, draw.view(), draw.solidGpu().vertices / 3);
                        if (layer) draw.hiZ = sample.layerRange(bounds, draw.view(), batch, false);
                    }
                    var box = sample.endPart();
                    if (!shadow && VehicleHiZPotential.ENABLED && box != null) {
                        for (int i = start; i < end; i++) {
                            var draw = draws.get(i);
                            if (!draw.material().batch.decal() && !draw.material().batch.isLightLayer()) draw.hiZ = box;
                        }
                    }
                }
                if (stats != null) stats.triangles(instance, source.detail, source.dedicated, triangles);
                if (kept == start) kept = end;
                else for (int i = start; i < end; i++) draws.set(kept++, draws.get(i));
            }
            start = end;
        }
        if (kept < draws.size()) draws.subList(kept, draws.size()).clear();
    }

    private static void draw(Snapshot snapshot, MultiBufferSource buffers, boolean shadow, int temporal,
                             IrisRenderStats.RangeSample ranges, IrisVehicleInstances stream) {
        long start = IrisRenderStats.clock();
        boolean diagnostics = IrisRenderStats.collecting();
        // Complete the direct drawing range before any BufferSource getBuffer() can flush a wrapped batch.
        var opaque = snapshot.opaque;
        boolean hasDecals = false;
        int groups = 0;
        try {
            for (var draw : snapshot.prepared) if (draw.surface.opaque() && draw.solidGpu() != null) {
                if (diagnostics && shadow && draw.solidGpu().storage.shadowPage) IrisRenderStats.shadowPage(false);
                var type = draw.material().solidType(temporal, shadow);
                var group = opaque.get(type);
                if (group == null) {
                    if (groups == snapshot.opaqueGroups.size()) snapshot.opaqueGroups.add(new MaterialGroup());
                    group = snapshot.opaqueGroups.get(groups++);
                    group.decal = !shadow && draw.material().batch.decal();
                    hasDecals |= group.decal;
                    opaque.put(type, group);
                }
                group.add(draw, snapshot.opaquePose(draw.view()), diagnostics);
            }
            int poseRuns = 0, poseGroups = 0, lightGroups = 0;
            for (var group : opaque.values()) {
                poseGroups += group.sort(diagnostics);
                if (diagnostics) {
                    poseRuns += group.poseRuns;
                    lightGroups += group.count;
                }
            }
            IrisRenderStats.opaqueGrouping(start, groups, snapshot.opaqueSnapshots.size(), snapshot.opaquePoses.size(),
                    poseRuns, poseGroups, lightGroups);
            if (ranges != null) {
                long rangeStart = System.nanoTime();
                if (snapshot.rangeDiagnostics == null) snapshot.rangeDiagnostics = new RangeDiagnostics();
                snapshot.rangeDiagnostics.inspect(opaque.values(), ranges, rangeStart);
            }
            long mergeStart = IrisRenderStats.clock();
            int callsBefore = snapshot.mergeOpaque(false);
            if (hasDecals) callsBefore += snapshot.mergeOpaque(true);
            IrisRenderStats.opaqueMerge(callsBefore, snapshot.opaqueCommandCount, mergeStart);
            boolean batchVehicle = snapshot.modelId != null
                    && (shadow ? IrisVehicleBatch.SHADOW_ENABLED : IrisVehicleBatch.MAIN_ENABLED);
            var cross = stream != null && stream.accepts() ? stream : null;
            var crossStats = stream == null ? null : stream.stats;
            if (!opaque.isEmpty() && crossStats != null) crossStats.beginOpaque();
            if (!opaque.isEmpty()) try (var scope = IrisDrawScope.vehicleOpaque(snapshot.modelId != null)) {
                if (!shadow && snapshot.modelId != null && VehicleHiZPotential.ENABLED) {
                    var plan = scope.beginVehicleCommands(snapshot.opaqueCommandCount);
                    if (plan != null) {
                        for (int i = 0; i < snapshot.opaqueCommandCount; i++) {
                            var command = snapshot.opaqueCommands.get(i);
                            plan.add(command.first, command.vertices, command.hiZ);
                        }
                    }
                }
                var potential = shadow ? SHADOW : MAIN;
                var sample = diagnostics && snapshot.modelId != null ? potential.sample() : null;
                VehicleQueuePotential queue = null;
                if (diagnostics && snapshot.modelId == null) VehicleQueuePotential.otherDraw();
                if (sample != null) {
                    queue = sample.beginVehicle(snapshot, snapshot.modelId, buffers);
                    long identity = scope.identityKey();
                    for (var part : snapshot.prepared) {
                        if (!part.surface.opaque() || part.solidGpu() == null) continue;
                        var material = part.material();
                        var gpu = part.solidGpu();
                        sample.irisSource(material.batch, material.solidTexture(shadow), material.emissive,
                                part.source.instance, part.source.detail, gpu.storage, gpu.firstVertex, gpu.vertices,
                                temporal, identity, material.solidMesh, material.firstSolid, part.pose().pose());
                    }
                    sample.visibility.finishParts();
                }
                var mainStats = diagnostics && !shadow && snapshot.modelId != null ? IrisRenderStats.mainBatches() : null;
                long submitStart = mainStats == null ? 0 : System.nanoTime();
                for (int i = 0; i < snapshot.opaqueCommandCount;) {
                    var command = snapshot.opaqueCommands.get(i);
                    var draw = command.draw;
                    int runEnd = snapshot.runEnd(i);
                    int end = batchVehicle ? snapshot.drawVehicleRuns(scope, i, runEnd, shadow, mainStats, cross) : runEnd;
                    int count = end - i;
                    if (crossStats != null) crossStats.call();
                    if (count == 1) {
                        boolean deferred = false;
                        if (cross != null) {
                            if (command.decal || command.mixedLod) cross.barrier(scope);
                            else deferred = cross.single(scope, snapshot, snapshot.modelId, draw.source.detail, draw.source.dedicated,
                                    command.type, draw.material().batch.alphaPass(false), draw.solidGpu(),
                                    command.first, command.vertices, draw.view(), draw.light());
                        }
                        if (!deferred) scope.drawVehicleRange(draw.solidGpu(), command.first, command.vertices, command.type,
                                draw.view(), RenderSystem.getProjectionMatrix(), draw.light(), i);
                    } else if (end == runEnd) {
                        if (cross != null && !snapshot.reorderable(i, end)) cross.barrier(scope);
                        snapshot.prepareRanges(i, end);
                        scope.drawCachedRanges(draw.solidGpu(), snapshot.multiRanges, count, command.type,
                                draw.view(), RenderSystem.getProjectionMatrix(), draw.light(), i);
                    }
                    if (cross != null && RenderSystem.getShader() == null) cross.barrier(scope);
                    if (diagnostics) {
                        long triangles = 0;
                        for (int j = i; j < end; j++) triangles += snapshot.opaqueCommands.get(j).vertices / 3;
                        if (RenderSystem.getShader() != null) {
                            var material = draw.material();
                            if (mainStats != null && !material.batch.decal()) {
                                mainStats.calls++;
                                mainStats.triangles += triangles;
                            }
                            var orderedRanges = potential.irisDraw(draw.solidGpu().storage, command.first, command.vertices,
                                    snapshot.multiRanges, count, material.batch, material.solidTexture(shadow),
                                    material.emissive, temporal, scope.identityKey());
                            if (sample != null) {
                                sample.irisCall(command.type, draw.solidGpu().storage, command.state,
                                        count, IrisVehicleBatch.LIMIT, material.batch.decal(), end > runEnd);
                                snapshot.sampleQueue(queue, i, end, orderedRanges, end > runEnd, scope.identityKey(), temporal);
                            }
                        } else if (sample != null) {
                            sample.breakRuns();
                            queue.barrier();
                        }
                        if (shadow && draw.solidGpu().storage.shadowPage) IrisRenderStats.shadowPage(true);
                        IrisRenderStats.opaqueDraw(count, triangles, !shadow && draw.material().batch.decal());
                    }
                    i = end;
                }
                if (mainStats != null) mainStats.submitNanos += System.nanoTime() - submitStart;
            } finally {
                if (crossStats != null) crossStats.endOpaque();
            }
        } finally {
            snapshot.clearOpaque(groups);
        }
        var writer = new IrisVertices();
        for (var draw : snapshot.prepared) {
            var material = draw.material();
            if (!draw.surface.opaque() || material.solidCount == 0 || draw.solidGpu() != null) continue;
            IrisVehicleInstances.beforeBuffer();
            var target = buffers.getBuffer(material.solidType(temporal, shadow));
            for (int i = material.firstSolid; i < material.firstSolid + material.solidCount; i++) {
                writer.vertex(target, material.solidMesh, material.solidMesh.indices()[i], draw.pose(), draw.light(), material.forceOpaque);
            }
            IrisRenderStats.buffered(material.solidCount / 3);
        }
        IrisRenderStats.submit(start);
        if (shadow) return;
        if (GpuMemory.transparency() == ClientConfig.TranslucentRenderMode.PERFORMANCE) {
            var windows = drawStaticTranslucent(snapshot, buffers, temporal);
            drawLightLayers(snapshot, buffers, temporal, windows);
            return;
        }
        start = IrisRenderStats.clock();
        var sorted = snapshot.sorted;
        sorted.count = 0;
        for (int d = 0; d < snapshot.prepared.size(); d++) {
            var draw = snapshot.prepared.get(d);
            var batch = draw.material().batch;
            if (!draw.surface.translucent() || batch.category() == RenderCategory.CUTOUT || batch.isLightLayer()) continue;
            float[] centers = batch.centers();
            var m = draw.view();
            for (int i = 0; i < centers.length; i += 3) sorted.add(d, i / 3,
                    m.m02() * centers[i] + m.m12() * centers[i + 1] + m.m22() * centers[i + 2] + m.m32());
        }
        sorted.sort();
        IrisRenderStats.sort(start);
        start = IrisRenderStats.clock();
        if (sorted.count != 0) IrisVehicleInstances.beforeBuffer();
        for (int i = 0; i < sorted.count; i++) {
            int index = sorted.order[i];
            var draw = snapshot.prepared.get(sorted.command[index]);
            var material = draw.material(); var batch = material.batch;
            int triangle = sorted.triangle[index], offset = batch.firstIndex() + triangle * 3;
            var target = buffers.getBuffer(material.translucentType(triangle, temporal));
            for (int corner = 0; corner < 3; corner++) writer.vertex(target, batch.mesh(),
                    batch.mesh().indices()[offset + corner], draw.pose(), draw.light(), false);
        }
        IrisRenderStats.buffered(sorted.count);
        var probe = VehicleTranslucentPotential.current();
        if (probe != null) probe.sorted(sorted.count);
        IrisRenderStats.submit(start);
        drawLightLayers(snapshot, buffers, temporal, null);
    }

    /** Replay shared local vertices in the pack's entity stage, keeping mixed alpha masks separate. */
    private static IrisTranslucentQueue.Batch drawStaticTranslucent(Snapshot snapshot, MultiBufferSource buffers, int temporal) {
        long start = IrisRenderStats.clock();
        IrisTranslucentQueue.Batch queued = null;
        var writer = new IrisVertices();
        var probe = VehicleTranslucentPotential.current();
        for (var draw : snapshot.prepared) {
            var material = draw.material();
            if (!draw.surface.translucent() || material.batch.category() == RenderCategory.CUTOUT || material.batch.isLightLayer()) continue;
            if (material.solidCount != 0) {
                var type = material.translucentType(true, temporal);
                if (draw.solidGpu() != null) {
                    if (queued == null) queued = IrisTranslucentQueue.beginSurfaces(snapshot.modelId != null);
                    queued.add(draw.solidGpu(), type, draw.view(), draw.light(), material.emissive, material.batch.decal());
                } else {
                    if (probe != null) probe.fallback(material.solidCount / 3);
                    IrisVehicleInstances.beforeBuffer();
                    var target = buffers.getBuffer(type);
                    for (int i = material.firstSolid; i < material.firstSolid + material.solidCount; i++) {
                        writer.vertex(target, material.solidMesh, material.solidMesh.indices()[i], draw.pose(), draw.light(), false);
                    }
                    IrisRenderStats.buffered(material.solidCount / 3);
                }
            }
            if (material.clippedCount != 0) {
                var type = material.translucentType(false, temporal);
                if (draw.clippedGpu() != null) {
                    if (queued == null) queued = IrisTranslucentQueue.beginSurfaces(snapshot.modelId != null);
                    queued.add(draw.clippedGpu(), type, draw.view(), draw.light(), material.emissive, material.batch.decal());
                } else {
                    if (probe != null) probe.fallback(material.clippedCount / 3);
                    IrisVehicleInstances.beforeBuffer();
                    var target = buffers.getBuffer(type);
                    for (int i = material.firstClipped; i < material.firstClipped + material.clippedCount; i++) {
                        writer.vertex(target, material.clippedMesh, material.clippedMesh.indices()[i], draw.pose(), draw.light(), false);
                    }
                    IrisRenderStats.buffered(material.clippedCount / 3);
                }
            }
        }
        IrisRenderStats.submit(start);
        return queued;
    }

    /** RTM light overlays use stable submission order; ordinary translucent triangles remain sorted above. */
    private static void drawLightLayers(Snapshot snapshot, MultiBufferSource buffers, int temporal,
                                        IrisTranslucentQueue.Batch windows) {
        long start = IrisRenderStats.clock();
        var lights = snapshot.modelId == null ? null : VehicleLayerStats.lights();
        var writer = new IrisVertices();
        IrisTranslucentQueue.Batch queued = null;
        for (var draw : snapshot.prepared) {
            var material = draw.material();
            var batch = material.batch;
            if (!batch.isLightLayer()) continue;
            if (lights != null) lights.source(batch);
            if (draw.lightGpu() != null) {
                if (queued == null) queued = IrisTranslucentQueue.begin(snapshot.modelId, windows);
                queued.addLight(draw.lightGpu(), material, temporal, draw.view(), draw.light(), draw.hiZ);
                continue;
            }
            long fallbackStart = lights == null ? 0 : System.nanoTime();
            IrisVehicleInstances.beforeBuffer();
            var target = buffers.getBuffer(material.translucentType(0, temporal));
            for (int i = batch.firstIndex(); i < batch.firstIndex() + batch.indexCount(); i++) {
                writer.vertex(target, batch.mesh(), batch.mesh().indices()[i], draw.pose(), draw.light(), false);
            }
            IrisRenderStats.lightBuffered(batch.indexCount() / 3);
            if (lights != null) lights.fallbackLight(batch.indexCount() / 3, fallbackStart);
        }
        IrisRenderStats.submit(start);
    }

    public static void beginFrame() {
        IrisTranslucentQueue.clear();
        var iterator = ENTITIES.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next(); var snapshot = entry.getValue();
            if (entry.getKey().isRemoved() || entry.getKey().level() != Minecraft.getInstance().level) {
                snapshot.close();
                iterator.remove();
            } else {
                snapshot.resetFrame();
            }
        }
    }

    static void clearBatchReadiness() {
        BATCH_READINESS.clear();
        MIXED_SHADOW_READINESS.clear();
    }

    public static void clear() {
        VehicleHiZPotential.clear();
        VehiclePartCulling.clear();
        IrisVehicleInstances.clear();
        FrameRenderStats.reset();
        com.unrealtrainmod.client.ClientModelManager.INSTANCE.releaseLodGpu();
        VehicleFlareRenderer.release();
        IrisVehicleReprojection.reset();
        ENTITIES.values().forEach(Snapshot::close);
        ENTITIES.clear();
        MAIN.reset();
        SHADOW.reset();
        IrisRenderStats.reset();
        IrisShadowStats.clear();
        IrisGeometryCache.clear();
    }
}
