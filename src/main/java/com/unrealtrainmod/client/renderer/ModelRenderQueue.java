/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.renderer;

import com.unrealtrainmod.client.GpuMemory;
import com.unrealtrainmod.client.compat.iris.IrisCompat;
import com.unrealtrainmod.client.compat.iris.IrisGeometryCache;
import com.unrealtrainmod.client.texture.MaterialTexture;
import java.nio.IntBuffer;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL14;
import org.lwjgl.system.MemoryUtil;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.unrealtrainmod.client.ClientConfig;
import com.unrealtrainmod.client.GpuModel;
import com.unrealtrainmod.client.RenderCategory;
import com.unrealtrainmod.client.StaticModelShader;
import com.unrealtrainmod.client.model.LoadedModel;
import com.unrealtrainmod.client.model.VehicleLivery;
import com.unrealtrainmod.client.model.PartSelection;
import com.unrealtrainmod.compat.rtm.script.VehicleScriptManager;
import com.unrealtrainmod.vehicle.VehicleFlare;
import com.unrealtrainmod.client.renderer.instancing.BatchPotential;
import com.unrealtrainmod.client.renderer.instancing.InstanceBatchKey;
import com.unrealtrainmod.client.renderer.instancing.InstanceBuffer;
import com.unrealtrainmod.client.renderer.instancing.InstancedModelShader;
import com.unrealtrainmod.client.renderer.instancing.InstancingStats;
import com.unrealtrainmod.client.renderer.instancing.VehiclePartCulling;
import com.unrealtrainmod.client.renderer.instancing.VehicleIndirect;
import com.unrealtrainmod.client.renderer.instancing.VehicleInstanceArray;
import com.unrealtrainmod.client.renderer.hiz.VehicleHiZCommands;
import com.unrealtrainmod.client.renderer.hiz.VehicleHiZPotential;
import com.unrealtrainmod.client.renderer.hiz.VehicleLightHiZ;
import com.unrealtrainmod.client.renderer.instancing.VehicleTranslucentPotential;
import com.unrealtrainmod.client.renderer.instancing.VehicleLayerStats;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.resources.ResourceLocation;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/** One world view or one preview. No per-triangle objects and no vertex uploads on the normal GPU path. */
public final class ModelRenderQueue implements ModelDrawSink, AutoCloseable {
    private record Draw(RenderBatch batch, GpuModel.Part gpu, IrisGeometryCache.Preview iris, PoseStack.Pose pose, int light,
                        boolean directionalLighting, float emission, PartSelection.Surface surface) {}
    private record MaterialKey(ResourceLocation texture, boolean doubleSided, int alphaPass,
                               boolean directionalLighting, float emission, boolean decal) {}
    private static final class PoseKey {
        private PoseStack.Pose pose;
        private int hash, id;

        void lookup(PoseStack.Pose pose) {
            this.pose = pose;
            hash = 31 * pose.pose().hashCode() + pose.normal().hashCode();
        }

        void set(PoseKey lookup, int id) {
            pose = lookup.pose;
            hash = lookup.hash;
            this.id = id;
        }

        @Override public int hashCode() { return hash; }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            return other instanceof PoseKey key && pose.pose().equals(key.pose.pose())
                    && pose.normal().equals(key.pose.normal());
        }
    }
    private static final class OpaqueCommand {
        private List<Draw> instances;
        private MaterialKey material;
        private long[] instanceStates = new long[0];
        private int firstIndex, rangeHash;
        private int indexCount, coveredRequests;
        private int startInstance, hiZFirst, header, callCount, testRows;
        private boolean attributes, multiPose, promoted, untested;
        private boolean mixedParts;

        void set(List<Draw> instances) {
            this.instances = instances;
            callCount = 1;
            multiPose = promoted = untested = mixedParts = false;
            var first = instances.getFirst();
            material = materialKey(first, false);
            firstIndex = first.gpu() == null ? 0 : first.gpu().firstIndex();
            indexCount = first.batch().indexCount();
            coveredRequests = instances.size();
        }

        Draw first() { return instances.getFirst(); }
        boolean instanced() { return instances.size() >= 2; }
        boolean batchable() { return first().gpu() != null && !material.decal() && !first().batch().isLightLayer(); }

        boolean prepareSignature(IdentityHashMap<PoseStack.Pose, PoseKey> poseIds) {
            int count = instances.size();
            boolean grew = instanceStates.length < count;
            if (grew) instanceStates = new long[count];
            int hash = 31 * System.identityHashCode(first().gpu().mesh()) + material.hashCode();
            for (int i = 0; i < count; i++) {
                var draw = instances.get(i);
                long value = ((long)poseIds.get(draw.pose()).id << 32) | (draw.light() & 0xffffffffL);
                instanceStates[i] = value;
                hash = 31 * hash + Long.hashCode(value);
            }
            rangeHash = hash;
            return grew;
        }

        @Override public int hashCode() { return rangeHash; }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof OpaqueCommand command)) return false;
            int count = instances.size();
            return first().gpu().mesh() == command.first().gpu().mesh() && material.equals(command.material)
                    && count == command.instances.size()
                    && Arrays.equals(instanceStates, 0, count, command.instanceStates, 0, count);
        }
    }
    private static final Comparator<OpaqueCommand> INDEX_ORDER = Comparator.comparingInt(command -> command.firstIndex);
    private final String scene;
    private final boolean frontLighting;
    private final IdentityHashMap<Draw, VehicleHiZPotential.Box> hiZBoxes = new IdentityHashMap<>();
    private final IdentityHashMap<Draw, VehicleHiZPotential.Box> lightBoxes = new IdentityHashMap<>();
    private int[] lightCommands = new int[0];
    private VehicleHiZCommands hiZ;
    private final boolean vehicleScene;
    private final List<Draw> draws = new ArrayList<>();
    private final List<OpaqueCommand> opaqueCommands = new ArrayList<>();
    private final List<OpaqueCommand> inputOpaqueCommands = new ArrayList<>(), commandPool = new ArrayList<>();
    private final List<List<OpaqueCommand>> rangeBucketPool = new ArrayList<>();
    private final IdentityHashMap<PoseStack.Pose, PoseKey> rangeSnapshotIds = new IdentityHashMap<>();
    private final Map<PoseKey, PoseKey> rangePoseIds = new HashMap<>();
    private final PoseKey rangePoseLookup = new PoseKey();
    private final List<PoseKey> rangePosePool = new ArrayList<>();
    private final Map<OpaqueCommand, List<OpaqueCommand>> rangeBuckets = new LinkedHashMap<>();
    private int commandCount, rangeBucketCount, commandGrowths, bucketGrowths, rangePoseCount, poseKeyGrowths;
    private PoseStack.Pose lastSnapshot;
    private final IdentityHashMap<GpuModel.Mesh, Boolean> sortedMeshes = new IdentityHashMap<>();
    private final VehicleInstanceArray instanceArray = new VehicleInstanceArray();
    private final InstanceBuffer instanceBuffer = new InstanceBuffer();
    private final VehicleIndirect indirect = new VehicleIndirect();
    private final Long2IntOpenHashMap sharedPoses = new Long2IntOpenHashMap();
    private final BatchPotential potential;
    private final InstancingStats stats = new InstancingStats();
    private final Matrix4f modelView = new Matrix4f(), projection = new Matrix4f();
    private final Vector3f normal = new Vector3f();
    private int[] triangleDraw = new int[0], triangleIndex = new int[0], order = new int[0];
    private int[] sortScratch = new int[0], gpuOffset = new int[0];
    private float[] depth = new float[0];
    private int triangles;
    private int lights;
    private VehicleLivery livery = VehicleLivery.DEFAULT;
    private boolean started, customShader, collectStats, statsFrameStarted;
    private ByteBufferBuilder fallbackBuffer;
    private boolean previewPending;
    private IntBuffer sortedFirst, sortedCount;

    static boolean irisPreview() { return IrisCompat.active() && StaticModelShader.state() != null; }
    public boolean previewPending() { return previewPending; }

    public ModelRenderQueue() { this("world", false); }

    public ModelRenderQueue(String scene) { this(scene, false); }

    /** Front lighting is reserved for GUI vehicle previews; world queues retain scene lighting. */
    public ModelRenderQueue(String scene, boolean frontLighting) {
        this.scene = scene;
        potential = new BatchPotential("native/" + scene);
        this.frontLighting = frontLighting;
        this.vehicleScene = scene.equals("world") || scene.equals("preview");
    }

    /** Latch the diagnostic switch before submission so pose, script and enqueue scopes share one frame. */
    public InstancingStats statistics() {
        if (!statsFrameStarted) {
            statsFrameStarted = true;
            collectStats = vehicleScene && ClientConfig.LOG_VEHICLE_INSTANCING_STATS.getAsBoolean();
            if (collectStats) stats.beginFrame();
            else { stats.close(); potential.reset(); }
        }
        return collectStats ? stats : null;
    }

    public void resetStatistics() { potential.reset(); stats.close(); statsFrameStarted = collectStats = false; }
    void releaseVehicleBuffers() {
        instanceArray.close();
        indirect.close();
    }

    int partStart() { return VehiclePartCulling.current() == null ? -1 : draws.size(); }

    void finishPart(int first, LoadedModel.Instance instance, LoadedModel.Detail detail) {
        if (first == draws.size()) return;
        var culling = VehiclePartCulling.current();
        culling.beginPart();
        for (int i = first; i < draws.size(); i++) {
            var draw = draws.get(i);
            var batch = draw.batch();
            culling.include(batch.mesh(), batch.firstIndex(), batch.indexCount(), draw.pose().pose(),
                    drawsOpaque(draw) && !batch.isLightLayer() ? batch.indexCount() / 3 : 0);
        }
        if (culling.finishPart(instance.definition().role())) {
            draws.subList(first, draws.size()).clear();
            return;
        }
        var probe = worldView() ? VehicleHiZPotential.forPart(false) : null;
        if (probe != null) {
            probe.beginPart();
            for (int i = first; i < draws.size(); i++) {
                var draw = draws.get(i);
                var batch = draw.batch();
                if (batch.decal()) continue;
                boolean lamp = batch.isLightLayer();
                boolean opaque = probe.needsOpaque() && !lamp && draw.gpu() != null && drawsOpaque(draw);
                boolean layer = probe.probeLayer(lamp) && (lamp || draw.surface().translucent()
                        && batch.category() != RenderCategory.CUTOUT);
                if (!opaque && !layer) continue;
                var bounds = culling.cachedBounds(batch.mesh(), batch.firstIndex(), batch.indexCount());
                if (opaque) probe.nativeRange(bounds, draw.pose().pose(), batch.indexCount() / 3);
                if (layer) {
                    var lightBox = probe.layerRange(bounds, draw.pose().pose(), batch, true);
                    if (lightBox != null) lightBoxes.put(draw, lightBox);
                }
            }
            var box = probe.endPart();
            if (box != null) for (int i = first; i < draws.size(); i++) {
                var draw = draws.get(i);
                if (!draw.batch().isLightLayer() && !draw.batch().decal()) hiZBoxes.put(draw, box);
            }
        }
        var sample = collectStats ? potential.sample() : null;
        if (sample == null) return;
        for (int i = first; i < draws.size(); i++) {
            var draw = draws.get(i);
            if (draw.gpu() != null && drawsOpaque(draw) && !draw.batch().isLightLayer())
                sample.nativePart(instance, detail, draw.batch(), draw.pose().pose());
        }
        sample.visibility.finishParts();
    }

    @Override public boolean worldView() { return scene.equals("world"); }
    @Override public int lights() { return lights; }
    @Override public VehicleLivery livery() { return livery; }
    @Override public void livery(VehicleLivery value) { livery = value; }
    @Override public void lights(int value) { lights = value; }

    public void submit(LoadedModel model, PoseStack pose, int light) {
        for (var instance : model.instances()) submit(instance, instance.visibleParts(), pose, light);
    }

    /** Geometry-only submission for a caller that already applied a component's complete transform. */
    public void submitGeometry(LoadedModel.Geometry source, PartSelection selection, PoseStack pose, int light) {
        submitGeometry(source, selection, pose.last(), light);
    }

    /** Records an already captured pose so script commands can be discarded until the script succeeds. */
    public void submitGeometry(LoadedModel.Geometry source, PartSelection selection, PoseStack.Pose pose, int light) {
        submitGeometry(source, selection, pose, light, true);
    }

    /** Script lighting is captured per draw; existing geometry submissions keep directional lighting. */
    public void submitGeometry(LoadedModel.Geometry source, PartSelection selection, PoseStack.Pose pose, int light,
                               boolean directionalLighting) {
        submitGeometry(source, selection, pose, light, directionalLighting, SurfaceLighting.NONE);
    }

    @Override public void submitGeometry(LoadedModel.Geometry source, PartSelection selection, PoseStack.Pose pose,
                                          int light, boolean directionalLighting, SurfaceLighting lighting) {
        boolean extended = frontLighting && vehicleScene && irisPreview();
        var batches = extended ? selection.irisBatches() : selection.batches();
        if (batches.isEmpty()) return;
        if (!extended) {
            if (frontLighting) source.previewReady(); else source.nativeReady();
        }
        submitBatches(extended ? null : source, batches,
                pose, lighting.light(light), directionalLighting, lighting.emission(), selection.surface(), extended);
    }

    @Override public void submitFlare(VehicleFlare flare, ResourceLocation texture, PoseStack.Pose pose, int color, float strength) {
        VehicleFlareRenderer.enqueue(flare, texture, pose.pose(), RenderSystem.getModelViewMatrix(),
                RenderSystem.getProjectionMatrix(), color, strength);
    }

    /** Static geometry submission without a vehicle definition or named-part selection. */
    public void submitBatches(GpuModel gpu, List<RenderBatch> batches, PoseStack.Pose pose, int light,
                              boolean directionalLighting) {
        submitBatches(gpu == null ? null : gpu::part, batches, pose, light, directionalLighting, 0, PartSelection.Surface.ALL, false);
    }

    private void submitBatches(GpuModel.Parts gpu, List<RenderBatch> batches, PoseStack.Pose pose, int light,
                               boolean directionalLighting, float emission, PartSelection.Surface surface, boolean extended) {
        RenderSystem.assertOnRenderThread();
        var frameStats = statistics();
        long enqueueStart = frameStats == null ? 0L : System.nanoTime();
        if (!started) {
            modelView.set(RenderSystem.getModelViewMatrix());
            projection.set(RenderSystem.getProjectionMatrix());
            customShader = StaticModelShader.state() != null;
            started = true;
        }
        boolean sorted = extended && GpuMemory.transparency() == ClientConfig.TranslucentRenderMode.SORTED;
        PoseStack.Pose snapshot = null;
        for (var batch : batches) {
            if (!batch.lightLayer().enabled(lights)) continue;
            if (snapshot == null) snapshot = captureSnapshot(pose);
            boolean emissive = batch.lightLayer().emissive();
            // The native part table is keyed by the source batch. Iris uses the bound material.
            var bound = livery.bind(batch);
            IrisGeometryCache.Preview iris = null;
            if (frontLighting && vehicleScene) {
                boolean textureReady = MaterialTexture.ready(bound.texture(), true);
                if (extended) iris = IrisGeometryCache.requestPreview(bound, sorted);
                if (!textureReady || extended && iris == null) { previewPending = true; continue; }
                if (iris == IrisGeometryCache.Preview.FAILED) iris = null;
            }
            draws.add(new Draw(bound, customShader && gpu != null ? gpu.part(batch) : null, iris, snapshot,
                    emissive ? LightTexture.FULL_BRIGHT : light,
                    !emissive && directionalLighting && emission < 1, emissive ? 1 : emission, surface));
        }
        if (frameStats != null) frameStats.addEnqueue(System.nanoTime() - enqueueStart);
    }

    /** Only the static shader consumes the two matrices directly; vanilla fallback also uses pose flags. */
    private PoseStack.Pose captureSnapshot(PoseStack.Pose pose) {
        boolean reused = vehicleScene && customShader && lastSnapshot != null
                && lastSnapshot.pose().equals(pose.pose()) && lastSnapshot.normal().equals(pose.normal());
        if (!reused) lastSnapshot = pose.copy();
        if (collectStats) stats.snapshotCapture(reused);
        return lastSnapshot;
    }

    public void drawOpaque() {
        RenderSystem.assertOnRenderThread();
        var frameStats = statistics();
        if (draws.isEmpty()) return;
        if (frameStats != null) frameStats.beginGpu(true);
        long opaqueStart = collectStats ? System.nanoTime() : 0L;
        boolean completed = false;
        long restoreStart = 0;
        try (var state = new ModelRenderState(frontLighting, collectStats)) {
            if (collectStats) stats.stateCapture(System.nanoTime() - opaqueStart);
            if (vehicleScene) drawVehicleOpaque(state);
            else drawOpaqueDirect(state);
            if (collectStats) {
                stats.addShaderCounts(state.shaderBinds(), state.shaderSwitches());
                stats.stateTimes(state.setupNanos, state.bindNanos, state.switchNanos, state.textureNanos);
                stats.addOpaqueStateCounts(state.stateSetups(), state.textureRebinds(), state.matrixUpdates());
                restoreStart = System.nanoTime();
            }
            completed = true;
        } catch (RuntimeException | Error e) {
            completed = false;
            clear();
            throw e;
        } finally {
            // Includes state capture, GL submission, instance-reference cleanup and caller-state restoration.
            if (frameStats != null) {
                long end = System.nanoTime();
                if (completed) frameStats.stateRestore(end - restoreStart);
                frameStats.addOpaque(end - opaqueStart);
                frameStats.endGpu(true, completed);
                if (completed) potential.finishView(); else potential.reset();
            }
        }
    }

    private void drawOpaqueDirect(ModelRenderState state) {
        var materials = new LinkedHashMap<MaterialKey, List<Draw>>();
        for (var draw : draws) {
            if (!drawsOpaque(draw)) continue;
            if (collectStats) stats.request(draw.batch().category());
            addMaterialDraw(materials, draw, false);
        }
        drawOpaqueMaterials(state, materials);
    }

    private void drawOpaqueMaterials(ModelRenderState state, Map<MaterialKey, List<Draw>> materials) {
        for (var material : materials.values()) for (var draw : material) drawOpaqueSingle(state, draw);
    }

    private static MaterialKey materialKey(Draw draw, boolean blended) {
        var batch = draw.batch();
        return new MaterialKey(batch.texture(), batch.doubleSided(), batch.alphaPass(blended), draw.directionalLighting(), draw.emission(), batch.decal());
    }

    private static void addMaterialDraw(Map<MaterialKey, List<Draw>> materials, Draw draw, boolean blended) {
        materials.computeIfAbsent(materialKey(draw, blended), ignored -> new ArrayList<>()).add(draw);
    }

    private void drawOpaqueSingle(ModelRenderState state, Draw draw) {
        var batch = draw.batch();
        int alphaPass = batch.alphaPass(false);
        state.use(ModelRenderTypes.get(batch.texture(), batch.doubleSided(), false,
                alphaPass == StaticModelShader.FORCE_OPAQUE), false, batch.doubleSided());
        if (draw.gpu() != null) {
            var part = draw.gpu();
            state.prepareGpu(draw.pose(), draw.light(), alphaPass, draw.directionalLighting(), draw.emission(), modelView, projection);
            part.mesh().draw(false, part.firstIndex(), batch.indexCount());
            if (collectStats) stats.gpuDraw(batch.indexCount());
        } else {
            state.endGpu();
            drawFallback(state, draw, alphaPass, 0, batch.indexCount() / 3, false);
            if (collectStats) stats.fallbackDraw(batch.indexCount());
        }
    }

    /** Preserve global geometry groups, then join contiguous ranges with identical ordered instance data. */
    private void drawVehicleOpaque(ModelRenderState state) {
        boolean instancing = instancingEnabled();
        long groupingStart = collectStats ? System.nanoTime() : 0L;
        var groups = new LinkedHashMap<InstanceBatchKey, List<Draw>>();
        var commands = inputOpaqueCommands;
        int fallback = 0;
        var sample = collectStats ? potential.sample() : null;
        for (var draw : draws) {
            if (!drawsOpaque(draw)) continue;
            if (collectStats) stats.request(draw.batch().category());
            if (sample != null && draw.gpu() != null) {
                sample.nativeSource(draw.batch(), draw.gpu().mesh(), draw.gpu().firstIndex(),
                        draw.directionalLighting(), draw.emission());
            }
            if (instancing && draw.gpu() != null) {
                groups.computeIfAbsent(instanceKey(draw), key -> new ArrayList<>()).add(draw);
            } else {
                commands.add(opaqueCommand(List.of(draw)));
                if (draw.gpu() == null && draw.iris() == null) fallback++;
            }
        }
        for (var group : groups.values()) commands.add(opaqueCommand(group));
        if (collectStats) stats.addGrouping(System.nanoTime() - groupingStart);

        long mergeStart = collectStats ? System.nanoTime() : 0L;
        mergeOpaqueRanges(commands);
        if (collectStats) stats.addRangeMerge(commands.size() - fallback, opaqueCommands.size() - fallback,
                System.nanoTime() - mergeStart);
        long planStart = collectStats ? System.nanoTime() : 0L;
        var instancedMaterials = new LinkedHashMap<MaterialKey, List<OpaqueCommand>>();
        var directMaterials = new LinkedHashMap<MaterialKey, List<OpaqueCommand>>();
        boolean hasDecals = false;
        for (var command : opaqueCommands) {
            hasDecals |= command.material.decal();
            var materials = command.instanced() ? instancedMaterials : directMaterials;
            materials.computeIfAbsent(command.material, ignored -> new ArrayList<>()).add(command);
        }
        instanceBuffer.begin();
        if (worldView() && !hiZBoxes.isEmpty()) {
            int rows = 0;
            for (var command : opaqueCommands) rows += command.instances.size();
            hiZ = VehicleHiZPotential.commands(rows);
        }
        boolean multi = worldView() && indirect.available();
        planCommands(instancedMaterials, multi, instancing);
        boolean unified = planCommands(directMaterials, multi, instancing);
        long packingStart = collectStats ? System.nanoTime() : 0L;
        if (collectStats && worldView()) stats.mdiPlanning(packingStart - planStart, unified,
                multi ? null : indirect.unavailableReason());
        int first = packCommands(instancedMaterials, 0, false);
        packCommands(directMaterials, first, unified);
        long uploadStart = collectStats ? System.nanoTime() : 0L;
        if (collectStats) stats.addPacking(uploadStart - packingStart);
        instanceBuffer.upload();
        instanceArray.begin(multi, instanceBuffer.size() == 0 ? null : InstancedModelShader.state().attributes(), collectStats);
        try {
            int commandBytes = indirect.upload();
            if (collectStats) {
                stats.addUpload(instanceBuffer.uploadedBytes() + commandBytes, System.nanoTime() - uploadStart);
                stats.commandBytes(commandBytes);
                stats.poseRows(instanceBuffer.size(), sharedPoses.size());
            }
            long submitStart = collectStats ? System.nanoTime() : 0L;
            // Bases precede paint even when only one of the two groups can be instanced.
            for (int pass = 0; pass < (hasDecals ? 2 : 1); pass++) {
                for (var material : instancedMaterials.entrySet()) if (material.getKey().decal() == (pass == 1)) {
                    drawMaterial(state, material.getValue());
                }
                for (var material : directMaterials.entrySet()) if (material.getKey().decal() == (pass == 1)) {
                    drawMaterial(state, material.getValue());
                }
            }
            if (collectStats) stats.mdiSubmission(System.nanoTime() - submitStart);
        } finally {
            long finishStart = collectStats ? System.nanoTime() : 0;
            try {
                try {
                    if (hiZ != null) hiZ.finish();
                    indirect.finish();
                } finally {
                    long releaseStart = collectStats ? System.nanoTime() : 0;
                    instanceArray.finish();
                    if (collectStats) stats.instanceArray(instanceArray, releaseStart - finishStart,
                            System.nanoTime() - releaseStart);
                }
            } finally {
                long cleanupStart = collectStats ? System.nanoTime() : 0L;
                resetOpaqueWork();
                if (collectStats) stats.addRangeCleanup(System.nanoTime() - cleanupStart);
            }
        }
    }

    /** Plan contiguous mesh runs without moving coplanar surfaces or crossing material boundaries. */
    private boolean planCommands(Map<MaterialKey, List<OpaqueCommand>> materials, boolean multi, boolean instancing) {
        if (!multi) return false;
        boolean unified = false;
        for (var group : materials.values()) {
            boolean hasMixed = false;
            for (int i = 0; i < group.size();) {
                var head = group.get(i);
                int end = i + 1;
                boolean mixed = false;
                if (head.batchable()) {
                    var mesh = head.first().gpu().mesh();
                    while (end < group.size()) {
                        var next = group.get(end);
                        if (!next.batchable() || next.first().gpu().mesh() != mesh) break;
                        if (!head.instanced() && next.instanceStates[0] != head.instanceStates[0]) {
                            if (!instancing) break;
                            mixed = true;
                        }
                        end++;
                    }
                }
                int count = end - i;
                boolean small = VehicleIndirect.UNIFIED && count == 2 && (hiZ == null || mixed);
                if (collectStats && count > 1) stats.mdiCandidate(count, small);
                if (!small) {
                    head.callCount = count;
                    head.multiPose = mixed;
                    hasMixed |= mixed;
                }
                i = end;
            }
            if (hasMixed && VehicleIndirect.ADAPTIVE) selectInstanceRuns(group);
            unified |= hasMixed && VehicleIndirect.UNIFIED;
        }
        return unified;
    }

    /** Static runs stay static. Only bridge one singleton between two instance runs in this material. */
    private void selectInstanceRuns(List<OpaqueCommand> group) {
        boolean previous = false;
        for (int i = 0; i < group.size();) {
            var head = group.get(i);
            int end = i + head.callCount;
            boolean next = end < group.size() && group.get(end).multiPose;
            // An isolated mixed pair saves one call but needs an extra shader segment.
            if (head.multiPose && head.callCount == 2 && !previous && !next) {
                head.callCount = 1;
                head.multiPose = false;
                if (collectStats) stats.skippedPair();
            }
            boolean bridge = end == i + 1 && previous && next && head.batchable();
            head.promoted = head.multiPose || bridge;
            if (collectStats && bridge) stats.bridged();
            previous = head.promoted;
            i = end;
        }
    }

    private int packCommands(Map<MaterialKey, List<OpaqueCommand>> materials, int row, boolean unified) {
        for (var group : materials.values()) for (int i = 0; i < group.size();) {
            var head = group.get(i);
            int end = i + head.callCount;
            boolean promote = head.promoted || (unified && head.batchable());
            if (collectStats && promote) stats.promoted(head.callCount);
            head.attributes = head.instanced() || head.multiPose || promote;
            head.hiZFirst = row;
            for (int j = i; j < end; j++) {
                var command = group.get(j);
                command.promoted = promote;
                command.startInstance = 0;
                if (promote) {
                    // A single-instance row is never compacted in place. Only these rows may alias.
                    long key = command.instanceStates[0];
                    int slot = sharedPoses.getOrDefault(key, -1);
                    if (slot < 0) {
                        slot = instanceBuffer.size();
                        sharedPoses.put(key, slot);
                        var draw = command.first();
                        instanceBuffer.add(draw.pose(), draw.light());
                    }
                    command.startInstance = slot;
                } else if (head.attributes) {
                    command.startInstance = instanceBuffer.size();
                    for (var draw : command.instances) instanceBuffer.add(draw.pose(), draw.light());
                }
                int length = command.instances.size();
                if (hiZ != null) {
                    command.hiZFirst = row;
                    command.header = hiZ.indexed(command.firstIndex, command.indexCount, length, command.startInstance);
                    for (var draw : command.instances) {
                        hiZ.row(command.header, command.indexCount, command.mixedParts ? null : hiZBoxes.get(draw), length);
                        length = 0;
                        row++;
                    }
                } else if (head.callCount > 1) {
                    command.header = indirect.append(command.firstIndex, command.indexCount, length, command.startInstance);
                }
            }
            head.testRows = row - head.hiZFirst;
            if (hiZ != null && head.callCount > 1 && !hiZ.eligible(head.hiZFirst, head.testRows)) {
                head.untested = true;
                if (VehicleIndirect.UNIFIED && head.callCount == 2) {
                    // Both commands can use the original VBO directly. No state change or replay.
                    head.callCount = 1;
                    if (collectStats) stats.mdiUntestedPair();
                }
            }
            i = end;
        }
        return row;
    }

    private void drawMaterial(ModelRenderState state, List<OpaqueCommand> group) {
        var material = group.getFirst().material;
        var type = ModelRenderTypes.get(material.texture(), material.doubleSided(), false,
                material.alphaPass() == StaticModelShader.FORCE_OPAQUE, material.decal());
        state.use(type, false, material.doubleSided());
        for (int i = 0; i < group.size();) {
            var head = group.get(i);
            int end = i + head.callCount;
            if (head.callCount == 1 || !drawMulti(state, head, type)) {
                if (collectStats && head.callCount > 1) stats.mdiFallback(head.callCount, hiZ == null ? "upload_failed"
                        : head.untested && !VehicleIndirect.OPTIMIZE ? "no_testable_box" : VehicleHiZPotential.nativeFailure());
                for (int j = i; j < end; j++) drawOpaqueCommand(state, group.get(j), type);
            } else if (collectStats) {
                int rows = 0, covered = 0;
                long triangles = 0;
                var ranges = IntBuffer.allocate(head.callCount * 3);
                for (int j = i; j < end; j++) {
                    var command = group.get(j);
                    int size = command.instances.size();
                    rows += size;
                    covered += command.coveredRequests;
                    triangles += (long) (command.indexCount / 3) * size;
                    ranges.put(command.firstIndex).put(command.indexCount).put(size);
                }
                stats.mdi(head.callCount, head.multiPose, head.attributes, hiZ != null, head.untested, covered, triangles);
                var draw = head.first();
                potential.nativeDraw(draw.gpu().mesh(), head.firstIndex, head.indexCount, ranges.flip(),
                        draw.batch(), draw.directionalLighting(), draw.emission(), rows);
            }
            i = end;
        }
    }

    private boolean drawMulti(ModelRenderState state, OpaqueCommand head, RenderType type) {
        if (hiZ == null && !indirect.bound()) return false;
        var draw = head.first();
        var mesh = draw.gpu().mesh();
        var material = head.material;
        int program;
        if (head.attributes) {
            state.prepareInstanced(material.alphaPass(), draw.directionalLighting(), draw.emission(), modelView, projection);
            program = InstancedModelShader.state().shader().getId();
        } else {
            state.prepareGpu(draw.pose(), draw.light(), material.alphaPass(), draw.directionalLighting(), draw.emission(), modelView, projection);
            program = StaticModelShader.state().shader().getId();
        }
        VehicleHiZPotential.beforeNativeDraw(projection, modelView, program, type);
        if (hiZ != null) {
            return VehicleHiZPotential.draw(hiZ, head.hiZFirst, head.testRows, mesh, instanceBuffer,
                    head.attributes ? instanceArray : null, head.header, head.callCount);
        }
        if (!head.attributes) mesh.bindIndexedSource();
        else instanceArray.bind(mesh, instanceBuffer.handle(), 0);
        indirect.draw(head.header, head.callCount);
        return true;
    }

    private OpaqueCommand opaqueCommand(List<Draw> instances) {
        if (commandCount == commandPool.size()) {
            commandPool.add(new OpaqueCommand());
            commandGrowths++;
        }
        var command = commandPool.get(commandCount++);
        command.set(instances);
        return command;
    }

    /** Pose snapshots are immutable for this frame, so value keys can reference their matrices directly. */
    private void mergeOpaqueRanges(List<OpaqueCommand> commands) {
        long phaseStart = collectStats ? System.nanoTime() : 0L;
        int instanceValues = 0;
        for (var command : commands) {
            if (command.first().gpu() == null) continue;
            instanceValues += command.instances.size();
            for (var draw : command.instances) {
                if (rangeSnapshotIds.containsKey(draw.pose())) continue;
                var pose = draw.pose();
                rangePoseLookup.lookup(pose);
                var poseId = rangePoseIds.get(rangePoseLookup);
                if (poseId == null) {
                    if (rangePoseCount == rangePosePool.size()) {
                        rangePosePool.add(new PoseKey());
                        poseKeyGrowths++;
                    }
                    poseId = rangePosePool.get(rangePoseCount);
                    poseId.set(rangePoseLookup, rangePoseCount++);
                    rangePoseIds.put(poseId, poseId);
                }
                rangeSnapshotIds.put(pose, poseId);
            }
        }
        long poseEnd = collectStats ? System.nanoTime() : 0L;
        int signatureGrowths = 0;
        for (var command : commands) if (command.first().gpu() != null) {
            if (command.prepareSignature(rangeSnapshotIds)) signatureGrowths++;
        }
        long signatureEnd = collectStats ? System.nanoTime() : 0L;
        for (var command : commands) {
            if (command.first().gpu() == null) {
                opaqueCommands.add(command);
                continue;
            }
            // The key's mesh, material and primitive signature stay fixed; merging only changes index counts.
            var bucket = rangeBuckets.get(command);
            if (bucket == null) {
                if (rangeBucketCount == rangeBucketPool.size()) {
                    rangeBucketPool.add(new ArrayList<>());
                    bucketGrowths++;
                }
                bucket = rangeBucketPool.get(rangeBucketCount++);
                rangeBuckets.put(command, bucket);
            }
            bucket.add(command);
        }
        long bucketEnd = collectStats ? System.nanoTime() : 0L;
        for (int i = 0; i < rangeBucketCount; i++) {
            var bucket = rangeBucketPool.get(i);
            if (bucket.size() >= 2) bucket.sort(INDEX_ORDER);
        }
        long sortEnd = collectStats ? System.nanoTime() : 0L;
        for (int i = 0; i < rangeBucketCount; i++) {
            var group = rangeBucketPool.get(i);
            OpaqueCommand pending = null;
            for (var command : group) {
                if (pending != null && pending.firstIndex + pending.indexCount == command.firstIndex) {
                    if (!hiZBoxes.isEmpty() && !pending.mixedParts) {
                        for (int j = 0; j < command.instances.size(); j++) {
                            if (hiZBoxes.get(pending.instances.get(j)) != hiZBoxes.get(command.instances.get(j))) {
                                pending.mixedParts = true;
                                break;
                            }
                        }
                    }
                    pending.indexCount += command.indexCount;
                    pending.coveredRequests += command.coveredRequests;
                } else {
                    opaqueCommands.add(command);
                    pending = command;
                }
            }
        }
        if (collectStats) {
            stats.addRangePhases(poseEnd - phaseStart, signatureEnd - poseEnd, bucketEnd - signatureEnd,
                    sortEnd - bucketEnd, System.nanoTime() - sortEnd);
            stats.addRangeWork(rangeSnapshotIds.size(), rangePoseIds.size(), instanceValues, rangeBucketCount,
                    commandGrowths, signatureGrowths, bucketGrowths, poseKeyGrowths);
        }
    }

    /** Drop frame-owned references before pooled commands or their signatures are reused. */
    private void resetOpaqueWork() {
        hiZ = null;
        hiZBoxes.clear();
        sharedPoses.clear();
        rangeBuckets.clear();
        rangeSnapshotIds.clear();
        rangePoseIds.clear();
        rangePoseLookup.pose = null;
        for (int i = 0; i < rangePoseCount; i++) rangePosePool.get(i).pose = null;
        for (int i = 0; i < rangeBucketCount; i++) rangeBucketPool.get(i).clear();
        for (int i = 0; i < commandCount; i++) {
            var command = commandPool.get(i);
            command.instances = null;
            command.material = null;
        }
        inputOpaqueCommands.clear();
        opaqueCommands.clear();
        commandCount = rangeBucketCount = commandGrowths = bucketGrowths = 0;
        rangePoseCount = poseKeyGrowths = 0;
    }

    private void drawOpaqueCommand(ModelRenderState state, OpaqueCommand command, RenderType type) {
        var first = command.first();
        var batch = first.batch();
        int alphaPass = batch.alphaPass(false);
        if (collectStats && batch.decal()) stats.decal(command.instances.size(), command.indexCount);
        var part = first.gpu();
        if (command.instanced() || command.promoted) {
            state.prepareInstanced(alphaPass, first.directionalLighting(), first.emission(), modelView, projection);
            if (worldView()) VehicleHiZPotential.beforeNativeDraw(projection, modelView, InstancedModelShader.state().shader().getId(), type);
            if (!VehicleHiZPotential.draw(hiZ, command.hiZFirst, command.instances.size(), part.mesh(),
                    instanceBuffer, instanceArray, command.header, 1)) {
                instanceArray.draw(part.mesh(), command.firstIndex, command.indexCount, instanceBuffer,
                        command.startInstance, command.instances.size());
            }
            if (collectStats) stats.instancedDraw(command.instances.size(), command.indexCount, command.coveredRequests);
        } else if (first.iris() != null) {
            state.prepareGpu(first.pose(), first.light(), alphaPass, first.directionalLighting(), first.emission(), modelView, projection);
            first.iris().draw(false);
            if (collectStats) stats.gpuDraw(first.iris().solid().vertices);
        } else if (part != null) {
            state.prepareGpu(first.pose(), first.light(), alphaPass, first.directionalLighting(), first.emission(), modelView, projection);
            if (worldView()) VehicleHiZPotential.beforeNativeDraw(projection, modelView, StaticModelShader.state().shader().getId(), type);
            if (!VehicleHiZPotential.draw(hiZ, command.hiZFirst, 1, part.mesh(), instanceBuffer, null, command.header, 1))
                part.mesh().draw(false, command.firstIndex, command.indexCount);
            if (collectStats) stats.gpuDraw(command.indexCount);
        } else {
            state.endGpu();
            drawFallback(state, first, alphaPass, 0, command.indexCount / 3, false);
            if (collectStats) stats.fallbackDraw(command.indexCount);
        }
        if (collectStats && part != null) potential.nativeDraw(part.mesh(), command.firstIndex, command.indexCount, null,
                batch, first.directionalLighting(), first.emission(), command.instances.size());
    }

    private static InstanceBatchKey instanceKey(Draw draw) {
        var part = draw.gpu();
        var batch = draw.batch();
        return new InstanceBatchKey(part.mesh(), part.firstIndex(), batch.indexCount(), batch.texture(),
                batch.doubleSided(), batch.alphaPass(false), draw.directionalLighting(), draw.emission(), batch.decal());
    }

    private boolean drawsOpaque(Draw draw) {
        var category = draw.batch().category();
        return draw.surface().opaque() && (draw.iris() == null || draw.iris().solid() != null)
                && (category == RenderCategory.CUTOUT || (category == RenderCategory.MIXED && customShader));
    }

    private boolean instancingEnabled() {
        return vehicleScene && customShader && InstancedModelShader.usable();
    }

    public void drawTranslucent() {
        RenderSystem.assertOnRenderThread();
        var frameStats = statistics();
        if (frameStats != null) frameStats.beginGpu(false);
        long start = frameStats == null ? 0L : System.nanoTime();
        boolean completed = false;
        try {
            drawTranslucentPass();
            if (worldView()) VehicleFlareRenderer.draw(frameStats);
            completed = true;
        } finally {
            try {
                if (frameStats != null) {
                    frameStats.addTranslucent(System.nanoTime() - start);
                    frameStats.endGpu(false, completed);
                    if (completed) frameStats.endFrame(scene);
                }
            } finally { clear(); }
        }
    }

    private void drawTranslucentPass() {
        if (GpuMemory.transparency() == ClientConfig.TranslucentRenderMode.PERFORMANCE) {
            drawStaticTranslucent();
            drawLightPass();
            return;
        }
        collectTriangles();
        var probe = worldView() ? VehicleTranslucentPotential.current() : null;
        if (probe != null) probe.sorted(triangles);
        if (triangles != 0) {
            sortTriangles();
            try (var state = new ModelRenderState(frontLighting)) {
                prepareGpuIndices();
                for (int start = 0; start < triangles;) {
                    int drawIndex = triangleDraw[order[start]];
                    var draw = draws.get(drawIndex);
                    int end = start + 1;
                    while (end < triangles && canMerge(draw, draws.get(triangleDraw[order[end]]))) end++;
                    int alphaPass = draw.batch().alphaPass(true);
                    state.use(ModelRenderTypes.get(draw.batch().texture(), draw.batch().doubleSided(), true, false), true, draw.batch().doubleSided());
                    if (draw.iris() != null || draw.gpu() != null) {
                        state.prepareGpu(draw.pose(), draw.light(), alphaPass, draw.directionalLighting(), draw.emission(), modelView, projection);
                        if (draw.iris() != null) drawSortedPreview(draw.iris(), start, end);
                        else draw.gpu().mesh().draw(true, gpuOffset[start], (end - start) * 3);
                    } else {
                        state.endGpu();
                        drawFallback(state, draw, alphaPass, start, end, true);
                    }
                    if (collectStats) stats.translucentDraw(end - start);
                    start = end;
                }
            }
        }
        drawLightPass();
    }

    /** Static transparency favors material locality and canonical indices over surface submission order. */
    private void drawStaticTranslucent() {
        var materials = new LinkedHashMap<MaterialKey, List<Draw>>();
        for (var draw : draws) {
            if (draw.surface().translucent() && draw.batch().category() != RenderCategory.CUTOUT && !draw.batch().isLightLayer()) {
                addMaterialDraw(materials, draw, true);
            }
        }
        if (materials.isEmpty()) return;
        var probe = worldView() ? VehicleTranslucentPotential.current() : null;
        try (var state = new ModelRenderState(frontLighting)) {
            for (var material : materials.values()) {
                if (probe != null) probe.boundary();
                for (int start = 0; start < material.size();) {
                    var draw = material.get(start);
                    int end = start + 1;
                    int count = draw.batch().indexCount();
                    if (draw.gpu() != null) {
                        while (end < material.size()) {
                            var next = material.get(end);
                            if (!canMerge(draw, next)
                                    || next.gpu().firstIndex() != draw.gpu().firstIndex() + count) break;
                            count += next.batch().indexCount();
                            end++;
                        }
                    }
                    int alphaPass = draw.batch().alphaPass(true);
                    state.use(ModelRenderTypes.get(draw.batch().texture(), draw.batch().doubleSided(), true, false),
                            true, draw.batch().doubleSided());
                    if (draw.iris() != null || draw.gpu() != null) {
                        state.prepareGpu(draw.pose(), draw.light(), alphaPass, draw.directionalLighting(), draw.emission(), modelView, projection);
                        if (draw.iris() != null) draw.iris().draw(true);
                        else draw.gpu().mesh().draw(false, draw.gpu().firstIndex(), count);
                    } else {
                        state.endGpu();
                        drawFallback(state, draw, alphaPass, 0, count / 3, false);
                    }
                    if (probe != null) {
                        if (draw.gpu() != null) probe.draw(draw.gpu().mesh(), draw.gpu().firstIndex(), count,
                                draw.light(), draw.batch().decal());
                        else {
                            probe.fallback(count / 3);
                            probe.boundary();
                        }
                    }
                    if (collectStats) stats.translucentDraw(count / 3);
                    start = end;
                }
            }
        }
    }

    /** Draw RTM light overlays in submission order, avoiding the global translucent triangle sort. */
    private void drawLightPass() {
        boolean any = false;
        for (var draw : draws) if (draw.batch().isLightLayer()) { any = true; break; }
        if (!any) return;
        var lights = worldView() ? VehicleLayerStats.lights() : null;
        boolean plan = worldView() && VehicleLightHiZ.planning();
        if (plan) {
            long start = lights == null ? 0 : System.nanoTime();
            if (lightCommands.length < draws.size()) lightCommands = new int[draws.size()];
            int i = 0;
            for (var draw : draws) {
                if (!draw.batch().isLightLayer() || draw.gpu() == null || draw.iris() != null) continue;
                lightCommands[i++] = VehicleLightHiZ.add(lightBoxes.get(draw), draw.gpu().firstIndex(), draw.batch().indexCount());
            }
            if (lights != null) lights.lightPlan(System.nanoTime() - start);
        }
        int command = 0;
        try (var timer = lights == null ? null : lights.timeLights();
             var state = new ModelRenderState(frontLighting)) {
            for (var draw : draws) {
                var batch = draw.batch();
                if (!batch.isLightLayer()) continue;
                if (lights != null) lights.source(batch);
                int alphaPass = batch.alphaPass(true);
                var type = ModelRenderTypes.get(batch.texture(), batch.doubleSided(), true, false);
                state.use(type, true, batch.doubleSided());
                if (draw.iris() != null || draw.gpu() != null) {
                    state.prepareGpu(draw.pose(), draw.light(), alphaPass, draw.directionalLighting(), draw.emission(), modelView, projection);
                    if (draw.iris() != null) draw.iris().draw(true);
                    else if (!plan || !VehicleLightHiZ.draw(lightCommands[command++], draw.gpu().mesh(),
                            projection, StaticModelShader.state().shader().getId(), false, state, type))
                        draw.gpu().mesh().draw(false, draw.gpu().firstIndex(), batch.indexCount());
                    if (worldView()) VehicleLightHiZ.submitted(batch.indexCount(), 1);
                    if (lights != null) lights.light(batch.indexCount(), 1, false);
                } else {
                    long fallbackStart = lights == null ? 0 : System.nanoTime();
                    state.endGpu();
                    drawFallback(state, draw, alphaPass, 0, batch.indexCount() / 3, false);
                    if (lights != null) lights.fallbackLight(batch.indexCount() / 3, fallbackStart);
                }
                if (collectStats) stats.translucentDraw(batch.indexCount() / 3);
            }
        }
    }

    /** Only adjacent triangles with the same alpha policy, GPU mesh and instance can join. */
    private static boolean canMerge(Draw first, Draw next) {
        if (first == next) return true;
        return first.gpu() != null && next.gpu() != null && first.gpu().mesh() == next.gpu().mesh()
                && first.pose() == next.pose() && first.light() == next.light()
                && first.directionalLighting() == next.directionalLighting() && first.emission() == next.emission()
                && first.batch().alphaPass(true) == next.batch().alphaPass(true)
                && first.batch().doubleSided() == next.batch().doubleSided()
                && first.batch().texture().equals(next.batch().texture());
    }

    private void collectTriangles() {
        triangles = 0;
        for (int d = 0; d < draws.size(); d++) {
            var draw = draws.get(d);
            if (!draw.surface().translucent() || draw.batch().category() == RenderCategory.CUTOUT || draw.batch().isLightLayer()) continue;
            float[] centers = draw.batch().centers();
            ensureCapacity(Math.addExact(triangles, centers.length / 3));
            var viewPose = new Matrix4f(modelView).mul(draw.pose().pose());
            for (int i = 0; i < centers.length; i += 3) {
                triangleDraw[triangles] = d;
                triangleIndex[triangles] = i / 3;
                depth[triangles] = -(viewPose.m02() * centers[i] + viewPose.m12() * centers[i + 1]
                        + viewPose.m22() * centers[i + 2] + viewPose.m32());
                order[triangles] = triangles;
                triangles++;
            }
        }
    }

    private void ensureCapacity(int size) {
        if (order.length >= size) return;
        int capacity = Math.max(size, Math.max(256, order.length * 2));
        triangleDraw = Arrays.copyOf(triangleDraw, capacity);
        triangleIndex = Arrays.copyOf(triangleIndex, capacity);
        depth = Arrays.copyOf(depth, capacity);
        order = Arrays.copyOf(order, capacity);
        sortScratch = new int[capacity];
        gpuOffset = new int[capacity];
    }

    /** Stable merge sort: equal depth retains source/instance/triangle submission order. */
    private void sortTriangles() {
        for (int width = 1; width < triangles; width = width > triangles / 2 ? triangles : width * 2) {
            for (int start = 0; start < triangles;) {
                int mid = (int)Math.min((long)triangles, (long)start + width);
                int end = (int)Math.min((long)triangles, (long)mid + width);
                int left = start, right = mid;
                for (int out = start; out < end; out++) {
                    if (right == end || (left < mid && depth[order[left]] >= depth[order[right]])) {
                        sortScratch[out] = order[left++];
                    } else {
                        sortScratch[out] = order[right++];
                    }
                }
                start = end;
            }
            int[] swap = order; order = sortScratch; sortScratch = swap;
        }
    }

    private void drawSortedPreview(IrisGeometryCache.Preview preview, int start, int end) {
        int first = (preview.solid() != null ? preview.solid() : preview.clipped()).bindPreview();
        int size = end - start;
        if (size == 1) {
            GL11.glDrawArrays(GL11.GL_TRIANGLES, first + 3 * triangleIndex[order[start]], 3);
            return;
        }
        if (sortedFirst == null || sortedFirst.capacity() < size) {
            releaseSortedPreview();
            int capacity = Integer.highestOneBit(size - 1) << 1;
            sortedFirst = MemoryUtil.memAllocInt(capacity);
            sortedCount = MemoryUtil.memAllocInt(capacity);
            for (int i = 0; i < capacity; i++) sortedCount.put(i, 3);
        }
        sortedFirst.clear();
        for (int i = start; i < end; i++) sortedFirst.put(first + 3 * triangleIndex[order[i]]);
        GL14.glMultiDrawArrays(GL11.GL_TRIANGLES, sortedFirst.flip(), sortedCount.limit(size));
    }

    private void releaseSortedPreview() {
        if (sortedFirst == null) return;
        MemoryUtil.memFree(sortedFirst);
        MemoryUtil.memFree(sortedCount);
        sortedFirst = sortedCount = null;
    }

    private void prepareGpuIndices() {
        for (int i = 0; i < triangles; i++) {
            int triangle = order[i];
            var draw = draws.get(triangleDraw[triangle]);
            if (draw.gpu() == null) continue;
            var mesh = draw.gpu().mesh();
            if (sortedMeshes.put(mesh, Boolean.TRUE) == null) mesh.beginSortedIndices();
            gpuOffset[i] = mesh.appendTriangle(draw.batch().mesh().indices(), draw.batch().firstIndex() / 3 + triangleIndex[triangle]);
        }
        sortedMeshes.keySet().forEach(GpuModel.Mesh::uploadSortedIndices);
    }

    /** CPU submission is used only when upload or shader loading failed; triangles are never sorted a second time. */
    private void drawFallback(ModelRenderState state, Draw draw, int alphaPass, int start, int end, boolean sorted) {
        var custom = customShader ? StaticModelShader.state() : null;
        if (custom == null && alphaPass == StaticModelShader.FORCE_CUTOUT) StaticModelShader.warnCutoutFallback();
        var shader = custom != null ? custom.shader() : RenderSystem.getShader();
        if (shader == null) return;
        if (fallbackBuffer == null) fallbackBuffer = new ByteBufferBuilder(1 << 18);
        var format = custom != null ? StaticModelShader.FORMAT : DefaultVertexFormat.NEW_ENTITY;
        var builder = new BufferBuilder(fallbackBuffer, VertexFormat.Mode.TRIANGLES, format);
        int[] indices = draw.batch().mesh().indices();
        float[] vertices = draw.batch().mesh().vertices();
        int[] colors = draw.batch().mesh().colors();
        var matrix = draw.pose().pose();
        for (int t = start; t < end; t++) {
            int triangle = sorted ? triangleIndex[order[t]] : t;
            for (int corner = 0; corner < 3; corner++) {
                int v = indices[draw.batch().firstIndex() + triangle * 3 + corner], i = v * 8;
                float x = vertices[i], y = vertices[i + 1], z = vertices[i + 2];
                float nx = vertices[i + 5], ny = vertices[i + 6], nz = vertices[i + 7];
                if (custom == null) {
                    float px = matrix.m00() * x + matrix.m10() * y + matrix.m20() * z + matrix.m30();
                    float py = matrix.m01() * x + matrix.m11() * y + matrix.m21() * z + matrix.m31();
                    z = matrix.m02() * x + matrix.m12() * y + matrix.m22() * z + matrix.m32();
                    x = px; y = py;
                    if (draw.directionalLighting()) {
                        draw.pose().transformNormal(nx, ny, nz, normal);
                        nx = normal.x * (1 - draw.emission()); ny = normal.y * (1 - draw.emission());
                        nz = normal.z * (1 - draw.emission()) + draw.emission();
                    } else {
                        nx = 0; ny = 0; nz = 1;
                    }
                }
                builder.addVertex(x, y, z, colors[v], vertices[i + 3], vertices[i + 4],
                        OverlayTexture.NO_OVERLAY, draw.light(), nx, ny, nz);
            }
        }
        if (custom != null) custom.prepare(draw.pose(), draw.light(), alphaPass, draw.directionalLighting(), draw.emission());
        shader.setDefaultUniforms(VertexFormat.Mode.TRIANGLES, modelView, projection, Minecraft.getInstance().getWindow());
        try {
            state.setupLights(shader, custom != null || draw.directionalLighting());
            shader.apply();
            BufferUploader.draw(builder.buildOrThrow());
        } finally {
            try {
                shader.clear();
            } finally {
                state.restoreLights(shader, customShader || draw.directionalLighting());
            }
        }
    }

    public void clear() {
        draws.clear();
        lightBoxes.clear();
        previewPending = false;
        lastSnapshot = null;
        indirect.finish();
        resetOpaqueWork();
        sortedMeshes.clear();
        triangles = 0;
        started = false;
        lights = 0;
        statsFrameStarted = collectStats = false;
    }

    @Override
    public void close() {
        VehicleScriptManager.releasePreview(this);
        clear();
        resetStatistics();
        releaseVehicleBuffers();
        instanceBuffer.close();
        releaseSortedPreview();
        commandPool.clear();
        rangeBucketPool.clear();
        rangePosePool.clear();
        if (fallbackBuffer != null) {
            fallbackBuffer.close();
            fallbackBuffer = null;
        }
    }
}
