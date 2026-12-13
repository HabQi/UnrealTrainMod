/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.model;

import com.mojang.blaze3d.vertex.PoseStack;
import com.unrealtrainmod.client.ModelPreparation;
import com.unrealtrainmod.client.RenderCategory;
import com.unrealtrainmod.client.renderer.ModelDrawSink;
import com.unrealtrainmod.client.renderer.RenderBatch;
import com.unrealtrainmod.client.renderer.SurfaceLighting;
import com.unrealtrainmod.compat.rtm.script.VehicleScriptSnapshot;
import com.unrealtrainmod.compat.rtm.script.VehicleScriptSnapshot.Draw;
import com.unrealtrainmod.compat.rtm.RtmScriptProfiles.VehicleProfile;
import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.model.MaterialRenderMode;
import com.unrealtrainmod.model.ModelSource;
import com.unrealtrainmod.vehicle.VehiclePartRole;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.resources.ResourceLocation;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** One static script pose per source, with separate storage for geometry that needs a baked transform. */
public final class VehicleScriptLod {
    private static final Logger LOGGER = LoggerFactory.getLogger(VehicleScriptLod.class);

    private record Submission(Draw draw, boolean baked) {}
    private record Result(List<Submission> submissions, LoadedModel.Geometry geometry,
                          Map<IndexedMesh, List<OpaqueBatchMerger.TileRange>> tiles,
                          List<List<Draw>> pantograph, VehicleLod.NativeFallback nativeRanges,
                          VehicleLod.NativeFallback pantographRanges, long bytes) {}
    private record BatchKey(ResourceLocation texture, MaterialRenderMode mode, boolean doubleSided,
                            int light, boolean directionalLighting, PartSelection.Surface surface) {}

    private final ModelSource asset;
    private final LoadedModel.Source source;
    private final VehicleProfile profile;
    private final VehicleScriptSnapshot.Capture capture;
    private final String modelName;
    private final VehiclePartRole role;
    private final Collection<List<PreparedModel.RollsignFrame>> rollsigns;
    private ModelPreparation.Ticket<Result> pending;
    private Result result;
    private boolean unavailable;
    private VehicleLod reduction;

    VehicleScriptLod(ModelSource asset, LoadedModel.Source source, VehicleScriptSnapshot.Capture capture,
                     String modelName, VehiclePartRole role, Collection<List<PreparedModel.RollsignFrame>> rollsigns) {
        this.asset = asset;
        this.source = source;
        this.profile = asset.scriptOptions().profile();
        this.capture = capture;
        this.modelName = modelName;
        this.role = role;
        this.rollsigns = rollsigns;
    }

    public boolean unavailable() { return unavailable; }
    public boolean captured() { return result != null; }
    public boolean usesE353Ranges() { return profile.usesE353Ranges(); }
    public boolean hasPantograph() { return profile.hasPantograph(); }

    VehicleLod reduction(String packageDigest) {
        if (reduction == null) {
            var groups = result.submissions().stream().map(submission -> {
                var draw = submission.draw();
                return new VehicleLod.Group(submission.baked() ? result.geometry() : source, draw.selection(),
                        draw.pose(), draw.light(), draw.directionalLighting(), null, draw.lightMask());
            }).toList();
            String slot = profile.name() + ':' + asset.rendererPath().entry();
            if (profile == VehicleProfile.WHOLE_MODEL || profile == VehicleProfile.PER_MATERIAL) slot += ':' + role.name();
            reduction = new VehicleLod(source, asset.model(), packageDigest, slot, groups, result.tiles(), rollsigns, List.of(),
                    false, role == VehiclePartRole.BODY);
        }
        return reduction;
    }

    public boolean request() {
        if (result != null) return true;
        if (!unavailable && pending == null) {
            pending = ModelPreparation.geometry(this::prepare, Result::bytes, ignored -> {});
            if (pending != null) pending.whenReady(this::publish);
        }
        return false;
    }

    private void publish() {
        try {
            result = pending.take();
        } catch (RuntimeException exception) {
            unavailable = true;
            LOGGER.warn("Vehicle LOD1 {} {} preparation failed; using LOD0", asset.model(), profile, exception);
        } finally {
            cancelPreparation();
        }
    }

    void cancelPreparation() {
        if (pending != null) { pending.close(); pending = null; }
    }

    void releaseGpu() {
        if (result != null) {
            result.geometry().close();
            if (result.nativeRanges() != null) result.nativeRanges().release();
            if (result.pantographRanges() != null) result.pantographRanges().release();
        }
        if (reduction != null) reduction.releaseGpu();
    }

    public boolean nativeReady() {
        var geometry = result.geometry();
        boolean ready = geometry.texturesReady() && geometry.nativeReady() && !geometry.uploadFailed();
        if (result.nativeRanges() != null) ready &= result.nativeRanges().ready(source, asset.model(), profile.name(), "LOD1");
        return ready & pantographNativeReady();
    }

    public boolean nativeFailed() {
        if (result == null) return unavailable;
        return result.geometry().uploadFailed() || result.geometry().texturesFailed() || pantographNativeFailed()
                || result.nativeRanges() != null && result.nativeRanges().uploadFailed(source);
    }

    public boolean pantographNativeReady() {
        return result.pantographRanges() == null || result.pantographRanges().ready(source, asset.model(), profile.name(), "pantograph");
    }

    public boolean pantographNativeFailed() {
        return result.pantographRanges() != null && result.pantographRanges().uploadFailed(source);
    }

    public void submit(ModelDrawSink queue, PoseStack pose, int ambientLight) {
        int lights = queue.lights();
        try {
            for (var submission : result.submissions()) {
                var draw = submission.draw();
                int mask = draw.lightMask();
                if (!VehicleScriptSnapshot.lightPassEnabled(mask, lights)) continue;
                queue.lights(mask < 0 ? lights : mask);
                int light = draw.light() == VehicleScriptSnapshot.AMBIENT_LIGHT ? ambientLight : draw.light();
                var geometry = submission.baked() ? result.geometry() : source;
                var current = worldPose(pose, draw);
                if (!submission.baked() && result.nativeRanges() != null) {
                    result.nativeRanges().submit(queue, source, draw.selection(), current, light,
                            draw.directionalLighting(), SurfaceLighting.NONE);
                } else queue.submitGeometry(geometry, draw.selection(), current, light, draw.directionalLighting());
            }
        } finally {
            queue.lights(lights);
        }
    }

    public LoadedModel.Geometry rollsignGeometry(ModelDrawSink queue) {
        return result.nativeRanges() == null ? source : result.nativeRanges().geometry(queue, source);
    }

    public void submitPantograph(ModelDrawSink queue, PoseStack pose, int ambientLight, int step) {
        if (result.pantograph().isEmpty()) return;
        for (var draw : result.pantograph().get(step)) {
            int light = draw.light() == VehicleScriptSnapshot.AMBIENT_LIGHT ? ambientLight : draw.light();
            var current = worldPose(pose, draw);
            result.pantographRanges().submit(queue, source, draw.selection(), current, light,
                    draw.directionalLighting(), SurfaceLighting.NONE);
        }
    }

    private static PoseStack.Pose worldPose(PoseStack pose, Draw draw) {
        if (draw.pose() == null) return pose.last();
        var current = pose.last().copy();
        current.pose().mul(draw.pose().pose());
        current.normal().mul(draw.pose().normal());
        return current;
    }

    private Result prepare() {
        VehicleScriptSnapshot.Captured captured;
        try {
            captured = capture.capture(asset, source, modelName, role);
        } catch (IOException | LinkageError exception) {
            throw new IllegalStateException("Cannot capture " + asset.rendererPath(), exception);
        }
        var submissions = new ArrayList<Submission>();
        var baked = new ArrayList<RenderBatch>();
        var tiles = new HashMap<>(source.tiles());
        var run = new LinkedHashMap<BatchKey, BatchBuilder>();
        int originalBatches = 0;
        long triangles = 0;
        for (var draw : captured.rigid()) {
            var batches = draw.selection().batches();
            if (batches.isEmpty()) continue;
            originalBatches += batches.size();
            for (var batch : batches) triangles += batch.indexCount() / 3;
            if ((draw.pose().pose().properties() & Matrix4fc.PROPERTY_IDENTITY) != 0) {
                flush(run, submissions, baked, tiles);
                submissions.add(new Submission(new Draw(draw.selection(), null, draw.light(), draw.directionalLighting(),
                        draw.lightMask()), false));
                continue;
            }
            for (var batch : batches) {
                if (batch.category() == RenderCategory.CUTOUT && !batch.isLightLayer()) {
                    var key = new BatchKey(batch.texture(), batch.mode(), batch.doubleSided(), draw.light(),
                            draw.directionalLighting(), draw.selection().surface());
                    run.computeIfAbsent(key, ignored -> new BatchBuilder()).append(batch, draw.pose(), source.tiles().get(batch.mesh()));
                } else {
                    flush(run, submissions, baked, tiles);
                    submissions.add(new Submission(new Draw(selection(batch, draw.selection().surface()), draw.pose(),
                            draw.light(), draw.directionalLighting(), draw.lightMask()), false));
                }
            }
        }
        flush(run, submissions, baked, tiles);
        if (submissions.isEmpty()) throw new IllegalStateException("Script did not draw any model geometry");
        long bytes = 0;
        for (var batch : baked) {
            var mesh = batch.mesh();
            bytes += (mesh.vertices().length + (long)mesh.colors().length + mesh.indices().length) * Integer.BYTES;
        }
        int finalBatches = 0;
        long finalTriangles = 0;
        for (var submission : submissions) for (var batch : submission.draw().selection().batches()) {
            finalBatches++;
            finalTriangles += batch.indexCount() / 3;
        }
        LOGGER.info("Vehicle LOD1 {} {} batches={}->{} triangles={}->{} bakedBytes={}", asset.model(), profile,
                originalBatches, finalBatches, triangles, finalTriangles, bytes);
        var pantographParts = captured.pantograph().isEmpty() ? List.<PartSelection>of()
                : captured.pantograph().getFirst().stream().map(Draw::selection).distinct().toList();
        VehicleLod.NativeFallback nativeRanges = null;
        if (usesE353Ranges()) {
            var original = new ArrayList<PartSelection>();
            for (var submission : submissions) if (!submission.baked()) original.add(submission.draw().selection());
            nativeRanges = new VehicleLod.NativeFallback(original, VehicleLod.rollsignBatches(rollsigns));
        }
        var pantographRanges = pantographParts.isEmpty() ? null : new VehicleLod.NativeFallback(pantographParts, List.of());
        return new Result(List.copyOf(submissions), new LoadedModel.Geometry(baked, source.pool().prepare(baked, false)), Map.copyOf(tiles),
                captured.pantograph(), nativeRanges, pantographRanges, bytes);
    }

    private static void flush(Map<BatchKey, BatchBuilder> run, List<Submission> submissions, List<RenderBatch> baked,
                              Map<IndexedMesh, List<OpaqueBatchMerger.TileRange>> tiles) {
        run.forEach((key, builder) -> {
            var batch = new RenderBatch(builder.build(), key.texture(), RenderCategory.CUTOUT, key.mode(), key.doubleSided());
            baked.add(batch);
            tiles.put(batch.mesh(), List.copyOf(builder.tiles));
            submissions.add(new Submission(new Draw(selection(batch, key.surface()), null, key.light(), key.directionalLighting()), true));
        });
        run.clear();
    }

    private static PartSelection selection(RenderBatch batch, PartSelection.Surface surface) {
        return new PartSelection(List.of(), List.of(batch), surface);
    }

    private static final class BatchBuilder {
        private final FloatArrayList vertices = new FloatArrayList();
        private final IntArrayList colors = new IntArrayList(), indices = new IntArrayList();
        private final List<OpaqueBatchMerger.TileRange> tiles = new ArrayList<>();

        void append(RenderBatch batch, PoseStack.Pose pose, List<OpaqueBatchMerger.TileRange> ranges) {
            var mesh = batch.mesh();
            var source = mesh.vertices();
            var remap = new Int2IntOpenHashMap();
            remap.defaultReturnValue(-1);
            var position = new Vector3f();
            var normal = new Vector3f();
            int end = batch.firstIndex() + batch.indexCount();
            int base = indices.size() - batch.firstIndex();
            for (var range : ranges) {
                int first = Math.max(batch.firstIndex(), range.first()), last = Math.min(end, range.end());
                if (first < last) tiles.add(new OpaqueBatchMerger.TileRange(range.tile(), first + base, last + base, range.protectedSurface()));
            }
            for (int i = batch.firstIndex(); i < end; i++) {
                int index = mesh.indices()[i];
                int vertex = remap.get(index);
                if (vertex < 0) {
                    vertex = colors.size();
                    remap.put(index, vertex);
                    int offset = index * 8;
                    position.set(source[offset], source[offset + 1], source[offset + 2]);
                    pose.pose().transformPosition(position);
                    normal.set(source[offset + 5], source[offset + 6], source[offset + 7]);
                    pose.normal().transform(normal);
                    vertices.add(position.x); vertices.add(position.y); vertices.add(position.z);
                    vertices.add(source[offset + 3]); vertices.add(source[offset + 4]);
                    vertices.add(normal.x); vertices.add(normal.y); vertices.add(normal.z);
                    colors.add(mesh.colors()[index]);
                }
                indices.add(vertex);
            }
        }

        IndexedMesh build() { return new IndexedMesh(vertices.toFloatArray(), colors.toIntArray(), indices.toIntArray()); }
    }
}
