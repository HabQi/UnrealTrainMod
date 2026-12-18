/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.model;

import com.mojang.blaze3d.vertex.PoseStack;
import com.unrealtrainmod.client.ModelPreparation;
import com.unrealtrainmod.client.ModelUploads;
import com.unrealtrainmod.client.RenderCategory;
import com.unrealtrainmod.client.model.VehicleDetailLod.Cell;
import com.unrealtrainmod.client.renderer.IrModelRenderer;
import com.unrealtrainmod.client.renderer.ModelDrawSink;
import com.unrealtrainmod.client.renderer.ModelRenderQueue;
import com.unrealtrainmod.client.renderer.RenderBatch;
import com.unrealtrainmod.client.renderer.SurfaceLighting;
import com.unrealtrainmod.client.texture.MaterialTexture;
import com.unrealtrainmod.compat.ir.IrLightingDefinition;
import com.unrealtrainmod.compat.ir.IrModelComponents;
import com.unrealtrainmod.compat.rtm.script.VehicleScriptSnapshot;
import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.model.MeshOptimizer;
import com.unrealtrainmod.model.ModelMesh;
import com.unrealtrainmod.model.VehicleMeshSlicer;
import com.unrealtrainmod.resource.PackageAsset;
import com.unrealtrainmod.resource.cache.ModelCache;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import net.minecraft.resources.ResourceLocation;
import org.slf4j.LoggerFactory;

/** LOD2 uses the selections and draw state of one prepared LOD1 rigid part. */
public final class VehicleLod {
    record Group(LoadedModel.Geometry source, PartSelection selection, PoseStack.Pose localPose,
                 int light, boolean directionalLighting, IrLightingDefinition.Rule lighting, int lightMask) {
        static Group rigid(LoadedModel.Source source, PartSelection selection, IrLightingDefinition.Rule lighting) {
            return new Group(source, selection, null, VehicleScriptSnapshot.AMBIENT_LIGHT, true, lighting, -1);
        }

        boolean interior() { return lighting != null && lighting.interior(); }
    }

    record Draw(Group group, PartSelection selection, boolean replaced) {}
    private record Piece(ResourceLocation texture, IndexedMesh mesh) {}
    private record Replacement(int[] indices, List<Piece> pieces, int planarRemoved, int partialEdgeRemoved,
                               int partialEdgeVerticesRemoved, int interiorRemoved, int detailRemoved, int sliceAdded, float error) {
        int indexCount() {
            int size = indices.length;
            for (var piece : pieces) size += piece.mesh.indices().length;
            return size;
        }
    }
    private static final double INTERIOR_CELL = 0.24;
    private static final long COLD_REDUCTION_WAIT_NANOS = 250_000_000L;

    private record InteriorFace(int a, int b, int c) {
        static InteriorFace oriented(int a, int b, int c) {
            if (b < a && b < c) return new InteriorFace(b, c, a);
            if (c < a && c < b) return new InteriorFace(c, a, b);
            return new InteriorFace(a, b, c);
        }
    }
    record Candidate(Replacement[] replacements, long originalTriangles, long triangles, long bytes) {}
    private static final String CACHE_RECIPE = MeshOptimizer.VEHICLE_RECIPE + "-planar-regions-1";
    private static final org.slf4j.Logger LOGGER = LoggerFactory.getLogger(VehicleLod.class);

    // Per candidate, in nanoseconds. Never serialize timings alongside the mesh.
    private static final class Timings {
        boolean generated;
        long totalReduction, occlusionBuild, planar, meshopt, interior, detail, voxelCluster, slice;

        String stages(boolean voxel) {
            if (!generated) return "";
            String stages = voxel ? " voxelClusterMs=" + ms(voxelCluster)
                    : " occlusionBuildMs=" + ms(occlusionBuild) + " planarMs=" + ms(planar)
                    + " meshoptMs=" + ms(meshopt) + " interiorMs=" + ms(interior) + " detailMs=" + ms(detail);
            return stages + " sliceMs=" + ms(slice);
        }
    }

    static double ms(long nanos) { return Math.round(nanos / 1_000.0) / 1_000.0; }

    private record NativeCopy(LoadedModel.Geometry geometry, Map<PartSelection, PartSelection> selections, int batches, long bytes) {}

    /** Source ranges are shared until the native renderer needs a stand-alone upload. */
    static final class NativeFallback {
        private final List<PartSelection> selections;
        private final List<RenderBatch> signs;
        private final List<ResourceLocation> textures;
        private ModelPreparation.Ticket<NativeCopy> pending;
        private NativeCopy copy;
        private boolean failed;
        private long texturesFrame = -1;
        private boolean texturesReady, texturesFailed;

        NativeFallback(List<PartSelection> selections, List<RenderBatch> signs) {
            this.selections = List.copyOf(selections);
            this.signs = List.copyOf(signs);
            textures = Stream.concat(selections.stream().flatMap(selection -> selection.batches().stream()), signs.stream())
                    .map(RenderBatch::texture).distinct().toList();
        }

        boolean ready(LoadedModel.Geometry source, PackageAsset asset, String slot, String detail) {
            boolean ready = texturesReady();
            if (source.resident()) {
                cancelPending();
                return ready;
            }
            if (copy != null) return copy.geometry.nativeReady() && !copy.geometry.uploadFailed() && ready;
            if (!failed && pending == null) {
                var copies = source.pool().nativeCopies();
                var job = ModelPreparation.geometry(() -> prepare(copies), NativeCopy::bytes, ignored -> {});
                if (job != null) {
                    pending = job;
                    job.whenReady(() -> {
                        try {
                            if (!source.resident()) {
                                copy = job.take();
                                LOGGER.info("Vehicle {} native copy {} {} copiedBatches={} nativeCopyBytes={}",
                                        detail, asset.entry(), slot, copy.batches, copy.bytes);
                            }
                        } catch (RuntimeException exception) {
                            failed = true;
                            LOGGER.warn("Cannot prepare native vehicle {} copy for {} {}", detail, asset, slot, exception);
                        } finally {
                            job.close();
                            pending = null;
                        }
                    });
                }
            }
            return false;
        }

        private boolean texturesReady() {
            if (texturesFrame != ModelUploads.frame()) {
                texturesFrame = ModelUploads.frame();
                texturesReady = true;
                texturesFailed = false;
                for (var texture : textures) {
                    texturesReady &= MaterialTexture.ready(texture);
                    texturesFailed |= MaterialTexture.failed(texture);
                }
            }
            return texturesReady && !texturesFailed;
        }

        private NativeCopy prepare(VehicleGeometryPool pool) {
            var copies = new IdentityHashMap<PartSelection, PartSelection>();
            var batches = new IdentityHashMap<RenderBatch, RenderBatch>();
            var packed = new ArrayList<RenderBatch>();
            var sourceVertices = new IntArrayList();
            long bytes = 0;
            for (var selection : selections) {
                if (copies.containsKey(selection)) continue;
                var ranges = new ArrayList<RenderBatch>(selection.batches().size());
                for (var batch : selection.batches()) {
                    var replacement = batches.get(batch);
                    if (replacement == null) {
                        var mesh = compact(batch.mesh(), batch.mesh().indices(), batch.firstIndex(), batch.indexCount(), sourceVertices);
                        replacement = withMesh(batch, mesh, batch.texture());
                        batches.put(batch, replacement);
                        packed.add(replacement);
                        bytes += bytes(mesh);
                    }
                    ranges.add(replacement);
                }
                copies.put(selection, new PartSelection(List.of(), ranges, selection.surface()));
            }
            packed.addAll(signs);
            return new NativeCopy(new LoadedModel.Geometry(packed, pool.prepare(packed, true)), copies, batches.size(), bytes);
        }

        boolean uploadFailed(LoadedModel.Geometry source) {
            return texturesFailed || !source.resident() && (failed || copy != null && copy.geometry.uploadFailed());
        }

        private NativeCopy available(ModelDrawSink queue, LoadedModel.Geometry source) {
            return queue instanceof ModelRenderQueue && !source.resident() ? copy : null;
        }

        LoadedModel.Geometry geometry(ModelDrawSink queue, LoadedModel.Geometry source) {
            var current = available(queue, source);
            return current == null ? source : current.geometry;
        }

        void submit(ModelDrawSink queue, LoadedModel.Geometry source, PartSelection selection, PoseStack.Pose pose,
                    int light, boolean directionalLighting, SurfaceLighting lighting) {
            if (selection.batches().isEmpty()) return;
            var current = available(queue, source);
            if (current == null) queue.submitGeometry(source, selection, pose, light, directionalLighting, lighting);
            else queue.submitGeometry(current.geometry, current.selections.get(selection), pose, light, directionalLighting, lighting);
        }

        private void cancelPending() {
            if (pending != null) { pending.close(); pending = null; }
        }

        void release() {
            cancelPending();
            if (copy != null) { copy.geometry.close(); copy = null; }
            failed = false;
            texturesFrame = -1;
        }
    }

    public static final class Result {
        private final List<Draw> draws;
        private final long[] savedByLights;
        private final long[] shadowSavings;
        private final LoadedModel.Geometry changed;
        private final Map<LoadedModel.Geometry, NativeFallback> nativeFallbacks;
        private final PackageAsset asset;
        private final String slot;
        private final long bytes;

        private Result(List<Draw> draws, long[] savedByLights, LoadedModel.Geometry changed,
                       Map<LoadedModel.Geometry, NativeFallback> nativeFallbacks, PackageAsset asset, String slot, long bytes) {
            this.draws = List.copyOf(draws);
            this.savedByLights = savedByLights;
            this.shadowSavings = null;
            this.changed = changed;
            this.nativeFallbacks = Map.copyOf(nativeFallbacks);
            this.asset = asset;
            this.slot = slot;
            this.bytes = bytes;
        }

        // Iris consumes the selections directly. No native storage or native upload leases for shadow meshes.
        Result(List<Draw> draws, Result baseline, long[] savings, long bytes) {
            this.draws = List.copyOf(draws);
            savedByLights = savings.clone();
            if (baseline != null) {
                for (int i = 0; i < savings.length; i++) savedByLights[i] += baseline.savedByLights[i];
            }
            shadowSavings = baseline == null ? new long[4] : savings;
            changed = null;
            nativeFallbacks = Map.of();
            asset = null;
            slot = null;
            this.bytes = bytes;
        }

        public boolean dedicatedShadow() { return shadowSavings != null; }
        public long savedVsLod2(int lights) { return shadowSavings[lights & 3]; }

        /** Opaque triangles removed from the rigid snapshot, including fully culled ranges. */
        public long savedVsRigid(int lights) { return savedByLights[lights & 3]; }

        public boolean nativeReady() {
            boolean ready = changed.texturesReady() && !changed.texturesFailed();
            ready &= changed.nativeReady() && !changed.uploadFailed();
            for (var entry : nativeFallbacks.entrySet()) {
                ready &= entry.getValue().ready(entry.getKey(), asset, slot, "LOD2");
            }
            return ready;
        }

        public boolean nativeResident() {
            if (!changed.resident()) return false;
            for (var entry : nativeFallbacks.entrySet()) {
                var copy = entry.getValue().copy;
                if (!entry.getKey().resident() && (copy == null || !copy.geometry.resident())) return false;
            }
            return true;
        }

        public boolean uploadFailed() {
            if (changed.uploadFailed() || changed.texturesFailed()) return true;
            for (var entry : nativeFallbacks.entrySet()) {
                if (entry.getValue().uploadFailed(entry.getKey())) return true;
            }
            return false;
        }

        public LoadedModel.Geometry originalGeometry(ModelDrawSink queue, LoadedModel.Geometry source) {
            var copy = nativeCopy(queue, source);
            return copy == null ? source : copy.geometry;
        }

        public void submitOriginal(ModelDrawSink queue, LoadedModel.Geometry source, PartSelection selection,
                                   PoseStack.Pose pose, int light, SurfaceLighting lighting) {
            var fallback = nativeFallbacks.get(source);
            if (fallback == null) queue.submitGeometry(source, selection, pose, light, true, lighting);
            else fallback.submit(queue, source, selection, pose, light, true, lighting);
        }

        private NativeCopy nativeCopy(ModelDrawSink queue, LoadedModel.Geometry source) {
            if (!(queue instanceof ModelRenderQueue) || source.resident()) return null;
            var fallback = nativeFallbacks.get(source);
            return fallback == null ? null : fallback.copy;
        }

        public void submit(ModelDrawSink queue, PoseStack pose, int ambientLight, IrModelRenderer.Frame irFrame) {
            Group active = null;
            NativeCopy copy = null;
            PoseStack.Pose current = null;
            int light = ambientLight;
            var lighting = SurfaceLighting.NONE;
            int lights = queue.lights();
            try {
                for (var draw : draws) {
                    var group = draw.group;
                    if (!VehicleScriptSnapshot.lightPassEnabled(group.lightMask, lights)) continue;
                    if (active != group) {
                        active = group;
                        queue.lights(group.lightMask < 0 ? lights : group.lightMask);
                        copy = nativeCopy(queue, group.source);
                        current = pose.last();
                        if (group.localPose != null) {
                            current = current.copy();
                            current.pose().mul(group.localPose.pose());
                            current.normal().mul(group.localPose.normal());
                        }
                        light = group.light == VehicleScriptSnapshot.AMBIENT_LIGHT ? ambientLight : group.light;
                        lighting = group.lighting == null ? SurfaceLighting.NONE : irFrame.rigidLighting(group.lighting);
                    }
                    if (draw.replaced) {
                        queue.submitGeometry(changed, draw.selection, current, light, group.directionalLighting, lighting);
                    } else if (copy != null) {
                        queue.submitGeometry(copy.geometry, copy.selections.get(draw.selection),
                                current, light, group.directionalLighting, lighting);
                    } else {
                        queue.submitGeometry(group.source, draw.selection, current, light, group.directionalLighting, lighting);
                    }
                }
            } finally {
                queue.lights(lights);
            }
        }

        private void releaseGpu() {
            changed.close();
            nativeFallbacks.values().forEach(NativeFallback::release);
        }
    }

    private final LoadedModel.Source source;
    private final PackageAsset asset;
    private final String packageDigest, slot;
    private final List<Group> groups;
    private final List<RenderBatch> batches;
    private final Map<IndexedMesh, List<OpaqueBatchMerger.TileRange>> tiles;
    private final Collection<List<PreparedModel.RollsignFrame>> rollsigns;
    private final List<PartSelection> distantParts;
    private final boolean voxel, body, bogie, inferInterior, markedInterior;
    private final float errorLimit;
    private ModelPreparation.Ticket<Candidate> pending;
    private ModelPreparation.Ticket<Result> packing;
    private Candidate candidate;
    private Result result;
    private ModelPreparation.Ticket<Result> shadowPending;
    private Result shadowResult;
    private boolean shadowUnavailable;
    private String reductionKey;
    private long reductionRequested;
    private boolean delayed, unavailable;

    VehicleLod(LoadedModel.Source source, PackageAsset asset, String packageDigest, String slot, List<Group> groups,
               Map<IndexedMesh, List<OpaqueBatchMerger.TileRange>> tiles,
               Collection<List<PreparedModel.RollsignFrame>> rollsigns, List<PartSelection> distantParts,
               boolean voxel, boolean body) {
        this.source = source;
        this.asset = asset;
        this.packageDigest = packageDigest;
        this.slot = slot;
        this.groups = groups;
        this.batches = groups.stream().flatMap(group -> group.selection.batches().stream()).toList();
        this.tiles = tiles;
        this.rollsigns = rollsigns;
        this.distantParts = distantParts;
        this.voxel = voxel;
        this.body = body;
        bogie = !voxel && !body;
        errorLimit = body ? .18f : .24f;
        markedInterior = !voxel && body && groups.stream().anyMatch(Group::interior);
        inferInterior = !voxel && body && !markedInterior
                && source.parts().stream().noneMatch(part -> part.visible() && IrModelComponents.token(part.name(), "INTERIOR"));
    }

    public Result result() { return result; }
    public boolean unavailable() { return unavailable; }

    public boolean shadowUnavailable() { return shadowUnavailable; }
    public boolean shadowPreparing() { return shadowResult == null && !shadowUnavailable; }

    public Result requestShadow() {
        if (shadowResult != null || shadowUnavailable || shadowPending != null || (result == null && !unavailable))
            return shadowResult;
        shadowPending = ModelPreparation.reduction(this::prepareShadow,
                value -> value == null ? 0 : value.bytes);
        if (shadowPending != null) shadowPending.whenReady(this::publishShadow);
        return null;
    }

    private Result prepareShadow() {
        var baseline = result == null ? groups.stream().map(group -> new Draw(group, group.selection, false)).toList()
                : result.draws;
        try {
            var key = reductionKey != null ? reductionKey : slot + ":" + fingerprint(true);
            return VehicleShadowLod.prepare(asset, packageDigest, slot, key, baseline, result, body);
        } catch (IOException exception) {
            throw new IllegalStateException("Cannot prepare cached vehicle shadow geometry", exception);
        }
    }

    private void publishShadow() {
        try {
            shadowResult = shadowPending.take();
            shadowUnavailable = shadowResult == null;
        } catch (RuntimeException exception) {
            shadowUnavailable = true;
            LOGGER.warn("Vehicle shadow LOD preparation failed for {} {}; keeping regular geometry", asset, slot, exception);
        } finally {
            shadowPending.close();
            shadowPending = null;
        }
    }

    /** Once started, keep the rigid fallback available while the reduced mesh uploads. */
    public boolean reductionDelayed() {
        if (!delayed && result == null) delayed = System.nanoTime() - reductionRequested >= COLD_REDUCTION_WAIT_NANOS;
        return delayed;
    }

    public void requestReduction() {
        if (unavailable || result != null) return;
        if (reductionRequested == 0) reductionRequested = System.nanoTime();
        if (candidate == null) {
            request();
            return;
        }
        if (candidate.triangles() >= candidate.originalTriangles()) {
            LOGGER.info("Vehicle LOD2 {} {} triangles={}->{} no triangle reduction; using LOD1",
                    asset.entry(), slot, candidate.originalTriangles(), candidate.triangles());
            candidate = null;
            unavailable = true;
            return;
        }
        requestGeometry();
    }

    private void request() {
        if (candidate != null || unavailable) return;
        if (pending == null) {
            pending = ModelPreparation.reduction(this::prepareCandidate, value -> value == null ? 0 : value.bytes);
            if (pending != null) pending.whenReady(this::publishCandidate);
        }
    }

    private void publishCandidate() {
        try {
            candidate = pending.take();
            unavailable = candidate == null;
        } catch (RuntimeException exception) {
            unavailable = true;
            LOGGER.warn("Vehicle LOD2 preparation failed for {} {}; using LOD1", asset, slot, exception);
        } finally {
            pending.close();
            pending = null;
        }
    }

    void releaseGpu() {
        reductionRequested = 0;
        delayed = false;
        if (pending != null) { pending.close(); pending = null; }
        if (packing != null) { packing.close(); packing = null; }
        if (shadowPending != null) { shadowPending.close(); shadowPending = null; }
        if (result != null) result.releaseGpu();
    }

    private void requestGeometry() {
        if (result != null || unavailable || packing != null) return;
        var replacements = candidate.replacements;
        packing = ModelPreparation.geometry(() -> compactGeometry(replacements), value -> value.bytes, ignored -> {});
        if (packing != null) packing.whenReady(this::publishGeometry);
    }

    private void publishGeometry() {
        try {
            result = packing.take();
            candidate = new Candidate(null, candidate.originalTriangles, candidate.triangles, 0);
        } catch (RuntimeException exception) {
            unavailable = true;
            LOGGER.warn("Vehicle LOD2 geometry packing failed for {} {}; using LOD1", asset, slot, exception);
        } finally {
            packing.close();
            packing = null;
        }
    }

    private Candidate prepareCandidate() {
        if (!voxel && !MeshOptimizer.available()) return null;
        try (var cache = new ModelCache("vehicle LOD2")) {
            long keyStart = System.nanoTime();
            String recipe = voxel ? VehicleVoxelLod.RECIPE : CACHE_RECIPE;
            if (!voxel) recipe += bogie ? "-bogie-core-3" : "-small-parts-1";
            if (markedInterior) recipe += "-marked-interior-2";
            else if (inferInterior) recipe += "-interior-4";
            int protectedTriangles = protectedSurfaceTriangles();
            boolean decals = protectedTriangles > 0 || batches.stream().anyMatch(RenderBatch::decal);
            if (decals) recipe += "-decals-2";
            String key = recipe + ModelMesh.VEHICLE_SLICE_RECIPE + ":" + slot + ":" + fingerprint(decals);
            reductionKey = key;
            long keyNanos = System.nanoTime() - keyStart;
            var timing = new Timings();
            var bogieStats = bogie ? new VehicleBogieLod.Stats() : null;
            long cacheStart = System.nanoTime();
            var reduced = cache.load(asset, packageDigest, "vehicle-lod2", key, codec(bogieStats), () -> {
                long start = System.nanoTime();
                if (bogie) bogieStats.clearCachedCounts();
                timing.generated = true;
                var replacements = new Replacement[batches.size()];
                var usage = voxel ? null : new VehiclePlanarLod.Uses(groups.stream().filter(group -> group.localPose == null)
                        .flatMap(group -> group.selection.batches().stream()).toList());
                var exterior = voxel && groups.stream().anyMatch(Group::interior)
                        ? new VehicleVoxelLod.Exterior(groups.stream().filter(group -> !group.interior())
                                .flatMap(group -> group.selection.batches().stream()).filter(batch -> !batch.isLightLayer()).toList(),
                                groups.stream().filter(Group::interior).flatMap(group -> group.selection.batches().stream())
                                        .filter(batch -> !batch.isLightLayer()).toList())
                        : null;
                long buildStart = System.nanoTime();
                var occlusion = voxel ? null : VehicleOcclusion.prepare(groups, tiles, markedInterior, bogie);
                timing.occlusionBuild = System.nanoTime() - buildStart;
                int i = 0;
                for (var group : groups) {
                    for (var batch : group.selection.batches()) {
                        if (reducible(batch)) {
                            replacements[i] = voxel ? reduceVoxel(batch, exterior, group.interior(), timing)
                                    : reduce(batch, usage, group, occlusion, bogieStats, timing);
                            if (bogie) bogieStats.finishBatch(replacements[i] != null);
                        }
                        i++;
                    }
                }
                timing.totalReduction = System.nanoTime() - start;
                return replacements;
            });
            long cacheNanos = System.nanoTime() - cacheStart - timing.totalReduction;
            long before = 0, after = 0, indexed = 0, rebuilt = 0, planar = 0, partialEdges = 0;
            long partialVertices = 0, interior = 0, details = 0, sliceAdded = 0;
            int outputBatches = 0;
            float maxError = 0;
            var standalone = new HashSet<ResourceLocation>();
            for (int i = 0; i < batches.size(); i++) {
                var batch = batches.get(i);
                var replacement = reduced[i];
                if (!batch.isLightLayer()) {
                    before += batch.indexCount() / 3;
                    after += (replacement == null ? batch.indexCount() : replacement.indexCount()) / 3;
                }
                if (replacement == null) { outputBatches++; continue; }
                indexed += (long)replacement.indices.length * Integer.BYTES;
                planar += replacement.planarRemoved;
                partialEdges += replacement.partialEdgeRemoved;
                partialVertices += replacement.partialEdgeVerticesRemoved;
                interior += replacement.interiorRemoved;
                details += replacement.detailRemoved;
                sliceAdded += replacement.sliceAdded;
                maxError = Math.max(maxError, replacement.error);
                var textures = new HashSet<ResourceLocation>();
                if (replacement.indices.length != 0) textures.add(batch.texture());
                for (var piece : replacement.pieces) {
                    rebuilt += bytes(piece.mesh);
                    textures.add(piece.texture);
                    if (!voxel && !piece.texture.equals(batch.texture())) standalone.add(piece.texture);
                }
                outputBatches += textures.size();
            }
            long removed = before - after + sliceAdded;
            long clustered = voxel ? removed : 0;
            String cacheState = timing.generated ? "miss" : "hit";
            LOGGER.info("Vehicle LOD2 {} {} cache={} triangles={}->{} clusterRemoved={} planarRemoved={} partialEdgeRemoved={} partialEdgeVerticesRemoved={} simplifyRemoved={} interiorRemoved={} sliceAdded={} approximateError={} batches={}->{} standaloneTextures={} indexBytes={} rebuiltBytes={} smallPartRemoved={} bogieInnerRemoved={}"
                            + " protectedSurfaceTriangles={} keyMs={} cacheMs={} totalReductionMs={}{}",
                    asset.entry(), slot, cacheState, before, after, clustered, planar, partialEdges, partialVertices,
                    removed - planar - clustered, interior, sliceAdded, voxel ? "n/a" : Float.toString(maxError),
                    batches.size(), outputBatches, standalone.size(), indexed, rebuilt, bogie ? 0 : details, bogie ? details : 0,
                    protectedTriangles, ms(keyNanos), ms(cacheNanos), ms(timing.totalReduction), timing.stages(voxel));
            if (bogie) LOGGER.info("Vehicle bogie LOD2 {} {} cache={} vertices {} bogieInnerRemoved={}{}",
                    asset.entry(), slot, cacheState, bogieStats, details, timing.generated ? bogieStats.timings() : "");
            return new Candidate(reduced, before, after, indexed + rebuilt);
        } catch (IOException exception) {
            throw new IllegalStateException("Cannot prepare cached reduced geometry", exception);
        }
    }

    private Result compactGeometry(Replacement[] reduced) {
        long start = System.nanoTime();
        var draws = new ArrayList<Draw>();
        var savedByLights = new long[4];
        var changed = new ArrayList<RenderBatch>();
        var originalSelections = new IdentityHashMap<LoadedModel.Geometry, List<PartSelection>>();
        var sourceVertices = new IntArrayList();
        // Light batches can precede their base. Skip them only when that base actually has a replacement.
        var rigidLights = source.rigidLights();
        var replacedLights = new HashSet<RenderBatch>();
        if (!rigidLights.isEmpty()) {
            for (int n = 0; n < reduced.length; n++) {
                if (reduced[n] != null) replacedLights.addAll(rigidLights.getOrDefault(batches.get(n), List.of()));
            }
        }
        int alignedLightLayers = 0;
        long bytes = 0;
        int i = 0;
        for (var group : groups) {
            for (var batch : group.selection.batches()) {
                var replacement = reduced[i++];
                if (replacement == null) {
                    if (batch.isLightLayer() && replacedLights.contains(batch)) continue;
                    var selection = new PartSelection(List.of(), List.of(batch), group.selection.surface());
                    originalSelections.computeIfAbsent(group.source, ignored -> new ArrayList<>()).add(selection);
                    draws.add(new Draw(group, selection, false));
                } else {
                    var byTexture = new LinkedHashMap<ResourceLocation, MeshParts>();
                    if (replacement.indices.length != 0) {
                        byTexture.computeIfAbsent(batch.texture(), ignored -> new MeshParts())
                                .add(compact(batch.mesh(), replacement.indices, 0, replacement.indices.length, sourceVertices));
                    }
                    for (var piece : replacement.pieces) {
                        byTexture.computeIfAbsent(piece.texture, ignored -> new MeshParts()).add(piece.mesh);
                    }
                    var output = new ArrayList<RenderBatch>();
                    for (var entry : byTexture.entrySet()) {
                        var mesh = entry.getValue().build();
                        var render = withMesh(batch, mesh, entry.getKey());
                        output.add(render);
                        bytes += bytes(mesh);
                        var lights = rigidLights.get(batch);
                        if (lights != null) {
                            // Match the reduced depth exactly, including sliced and rebuilt faces.
                            var overlay = new IndexedMesh(mesh.vertices(), RenderBatch.emissiveColors(mesh.colors()), mesh.indices());
                            bytes += (long)overlay.colors().length * Integer.BYTES;
                            int layers = 0;
                            for (var light : lights) {
                                int bit = 1 << light.lightLayer().ordinal();
                                if ((layers & bit) != 0) continue;
                                layers |= bit;
                                output.add(RenderBatch.light(overlay, light.texture(), light.doubleSided(),
                                        light.lightLayer(), overlay.indices().length));
                                alignedLightLayers++;
                            }
                        }
                    }
                    changed.addAll(output);
                    draws.add(new Draw(group, new PartSelection(List.of(), output, group.selection.surface()), true));
                    if (group.selection.surface().opaque()) {
                        int saved = (batch.indexCount() - replacement.indexCount()) / 3;
                        for (int lights = 0; lights < savedByLights.length; lights++) {
                            if (VehicleScriptSnapshot.lightPassEnabled(group.lightMask, lights)) savedByLights[lights] += saved;
                        }
                    }
                }
            }
        }
        var signBatches = rollsignBatches(rollsigns);
        if (!distantParts.isEmpty()) originalSelections.computeIfAbsent(source, ignored -> new ArrayList<>()).addAll(distantParts);
        if (!signBatches.isEmpty()) originalSelections.computeIfAbsent(source, ignored -> List.of());
        var nativeFallbacks = new IdentityHashMap<LoadedModel.Geometry, NativeFallback>();
        originalSelections.forEach((geometry, values) -> nativeFallbacks.put(geometry,
                new NativeFallback(values, geometry == source ? signBatches : List.of())));
        var result = new Result(draws, savedByLights, new LoadedModel.Geometry(changed, source.pool().prepare(changed, false)), nativeFallbacks, asset, slot, bytes);
        LOGGER.info("Vehicle LOD2 geometry {} {} replacementBatches={} alignedLightLayers={} preparedBytes={} packMs={}",
                asset.entry(), slot, changed.size(), alignedLightLayers, bytes, ms(System.nanoTime() - start));
        return result;
    }

    static List<RenderBatch> rollsignBatches(Collection<List<PreparedModel.RollsignFrame>> rollsigns) {
        var signs = new ArrayList<RenderBatch>();
        for (var frames : rollsigns) for (var frame : frames) {
            signs.addAll(frame.lit().batches());
            signs.addAll(frame.fullBright().batches());
        }
        return signs.stream().distinct().toList();
    }

    private static RenderBatch withMesh(RenderBatch batch, IndexedMesh mesh, ResourceLocation texture) {
        return new RenderBatch(mesh, 0, mesh.indices().length, texture, batch.category(), batch.mode(),
                batch.doubleSided(), batch.centers(), batch.lightLayer(), batch.opaqueLightCount(), batch.materialId(), batch.decal());
    }

    private static boolean reducible(RenderBatch batch) { return batch.category() == RenderCategory.CUTOUT && !batch.isLightLayer() && !batch.decal(); }

    private Replacement reduceVoxel(RenderBatch batch, VehicleVoxelLod.Exterior exterior, boolean interior, Timings timing) {
        long start = System.nanoTime();
        var reduction = VehicleVoxelLod.reduce(batch, tiles.get(batch.mesh()), exterior, interior);
        timing.voxelCluster += System.nanoTime() - start;
        if (reduction == null) return null;
        // Unclustered indices still describe the imported triangles.
        start = System.nanoTime();
        var slicer = new VehicleMeshSlicer();
        var clustered = slicer.slice(reduction.clustered());
        timing.slice += System.nanoTime() - start;
        int added = (clustered.indices().length - reduction.clustered().indices().length) / 3;
        if (slicer.limitReached() || added < 0) return null;
        var result = new Replacement(reduction.originalIndices(), List.of(new Piece(TextureLoader.WHITE, clustered)),
                0, 0, 0, 0, 0, added, 0);
        return result.indexCount() < batch.indexCount() ? result : null;
    }

    private Replacement reduce(RenderBatch batch, VehiclePlanarLod.Uses usage, Group group, VehicleOcclusion occlusion,
                               VehicleBogieLod.Stats bogieStats, Timings timing) {
        var pose = group.localPose();
        var mesh = batch.mesh();
        var ranges = tiles.get(mesh);
        if (ranges == null) return null;
        var reduced = new IntArrayList();
        var byTile = new LinkedHashMap<OpaqueBatchMerger.Tile, IntArrayList>();
        int end = batch.firstIndex() + batch.indexCount(), classified = 0;
        for (var range : ranges) {
            int first = Math.max(range.first(), batch.firstIndex());
            int last = Math.min(range.end(), end);
            if (first >= last) continue;
            var indices = range.protectedSurface() ? reduced : byTile.computeIfAbsent(range.tile(), ignored -> new IntArrayList());
            indices.addElements(indices.size(), mesh.indices(), first, last - first);
            classified += last - first;
        }
        if (classified != batch.indexCount()) return null;
        var positions = new VehiclePlanarLod.Positions(mesh, usage);
        var pieces = new ArrayList<Piece>();
        int planarRemoved = 0, partialEdgeRemoved = 0, partialEdgeVerticesRemoved = 0, interiorRemoved = 0, detailRemoved = 0;
        float maxError = 0;
        float[] error = new float[1];
        var sourceVertices = new IntArrayList();
        for (var entry : byTile.entrySet()) {
            var tile = entry.getKey();
            var indices = entry.getValue().toIntArray();
            long start = System.nanoTime();
            var planar = VehiclePlanarLod.reduce(mesh, indices, tile, positions);
            timing.planar += System.nanoTime() - start;
            var remaining = planar.remaining();
            int planarCount = remaining.length;
            if (planar.atlas() != null) {
                pieces.add(new Piece(batch.texture(), planar.atlas()));
                planarCount += planar.atlas().indices().length;
            }
            if (planar.repeating() != null) {
                pieces.add(new Piece(tile.texture(), planar.repeating()));
                planarCount += planar.repeating().indices().length;
            }
            planarRemoved += (indices.length - planarCount) / 3;
            partialEdgeRemoved += planar.partialEdgeRemoved();
            partialEdgeVerticesRemoved += planar.partialEdgeVerticesRemoved();
            if (remaining.length < 12) {
                reduced.addElements(reduced.size(), remaining);
                continue;
            }
            var compact = compact(mesh, remaining, 0, remaining.length, sourceVertices);
            start = System.nanoTime();
            var output = MeshOptimizer.simplifyVehicle(compact.vertices(), compact.colors(), compact.indices(),
                    tile.scaleU(), tile.scaleV(), errorLimit, error);
            timing.meshopt += System.nanoTime() - start;
            maxError = Math.max(maxError, error[0]);
            if ((inferInterior || markedInterior && group.interior()) && occlusion != null && output.length >= 12) {
                start = System.nanoTime();
                var interior = reduceInterior(compact, output, pose, occlusion);
                timing.interior += System.nanoTime() - start;
                interiorRemoved += (output.length - interior.length) / 3;
                output = interior;
            }
            if (occlusion != null && output.length >= 12 && (bogie || !group.interior())) {
                start = System.nanoTime();
                var detail = VehicleDetailLod.reduce(compact, output, pose, occlusion, bogieStats);
                timing.detail += System.nanoTime() - start;
                if (detail != null) {
                    detailRemoved += detail.removed();
                    output = detail.retained();
                    if (detail.clustered() != null) pieces.add(new Piece(batch.texture(), detail.clustered()));
                }
            }
            for (int index : output) reduced.add(sourceVertices.getInt(index));
        }
        if (reduced.size() >= batch.indexCount()) return null;
        // Planar merging, simplification and interior clustering can all join previously separated Z strips.
        long sliceStart = System.nanoTime();
        var slicer = new VehicleMeshSlicer();
        int added = 0;
        for (int i = 0; i < pieces.size(); i++) {
            var piece = pieces.get(i);
            var sliced = slicer.slice(piece.mesh);
            if (sliced == piece.mesh) continue;
            added += (sliced.indices().length - piece.mesh.indices().length) / 3;
            pieces.set(i, new Piece(piece.texture, sliced));
        }
        var indexed = slicer.sliceIndices(mesh, reduced.toIntArray());
        timing.slice += System.nanoTime() - sliceStart;
        if (slicer.limitReached()) return null;
        if (indexed.sliced() != null) {
            added += (indexed.retained().length + indexed.sliced().indices().length - reduced.size()) / 3;
            pieces.add(new Piece(batch.texture(), indexed.sliced()));
        }
        if (added < 0) return null;
        var result = new Replacement(indexed.retained(), List.copyOf(pieces), planarRemoved, partialEdgeRemoved,
                partialEdgeVerticesRemoved, interiorRemoved, detailRemoved, added, maxError);
        int count = result.indexCount();
        return count > 0 && count < batch.indexCount() ? result : null;
    }

    private static int[] reduceInterior(IndexedMesh mesh, int[] baseline, PoseStack.Pose pose, VehicleOcclusion occlusion) {
        var points = new VehicleOcclusion.Point[mesh.colors().length];
        var transform = pose == null ? null : pose.pose();
        var kept = new IntArrayList();
        var interior = new IntArrayList();
        var boundary = new HashSet<VehicleOcclusion.Point>();
        for (int i = 0; i < baseline.length; i += 3) {
            for (int j = i; j < i + 3; j++) {
                int index = baseline[j];
                if (points[index] == null) points[index] = VehicleOcclusion.Point.at(mesh.vertices(), index, transform);
            }
            var a = points[baseline[i]];
            var b = points[baseline[i + 1]];
            var c = points[baseline[i + 2]];
            if (occlusion.deep(a, b, c)) interior.addElements(interior.size(), baseline, i, 3);
            else {
                kept.addElements(kept.size(), baseline, i, 3);
                boundary.add(a);
                boundary.add(b);
                boundary.add(c);
            }
        }
        if (interior.size() < 12) return baseline;

        var representatives = new HashMap<Cell, Integer>();
        var cells = new Cell[points.length];
        var pinned = new boolean[points.length];
        for (int i = 0; i < interior.size(); i++) {
            int index = interior.getInt(i);
            if (cells[index] != null || pinned[index]) continue;
            var point = points[index];
            if (boundary.contains(point) || occlusion.seam(point)) {
                pinned[index] = true;
                continue;
            }
            var cell = Cell.at(point, INTERIOR_CELL);
            cells[index] = cell;
            var previous = representatives.putIfAbsent(cell, index);
            if (previous != null && cell.distanceSquared(point) < cell.distanceSquared(points[previous])) {
                representatives.put(cell, index);
            }
        }
        int[] remapped = new int[points.length];
        for (int i = 0; i < remapped.length; i++) remapped[i] = cells[i] == null ? i : representatives.get(cells[i]);

        var faces = new HashSet<InteriorFace>();
        var rejected = new HashSet<InteriorFace>();
        for (int i = 0; i < interior.size(); i += 3) {
            int originalA = interior.getInt(i), originalB = interior.getInt(i + 1), originalC = interior.getInt(i + 2);
            int a = remapped[originalA], b = remapped[originalB], c = remapped[originalC];
            var face = InteriorFace.oriented(a, b, c);
            if (faces.contains(face)) continue;
            if (a != originalA || b != originalB || c != originalC) {
                boolean collapsed = !hasArea(points[a], points[b], points[c]);
                if (collapsed && !pinned[originalA] && !pinned[originalB] && !pinned[originalC]) continue;
                if (collapsed || rejected.contains(face) || !occlusion.deep(points[a], points[b], points[c])) {
                    rejected.add(face);
                    a = originalA;
                    b = originalB;
                    c = originalC;
                    face = InteriorFace.oriented(a, b, c);
                }
            }
            if (faces.add(face)) {
                kept.add(a);
                kept.add(b);
                kept.add(c);
            }
        }
        return faces.isEmpty() || kept.size() >= baseline.length ? baseline : kept.toIntArray();
    }

    private static boolean hasArea(VehicleOcclusion.Point a, VehicleOcclusion.Point b, VehicleOcclusion.Point c) {
        double ux = (double)b.x() - a.x(), uy = (double)b.y() - a.y(), uz = (double)b.z() - a.z();
        double vx = (double)c.x() - a.x(), vy = (double)c.y() - a.y(), vz = (double)c.z() - a.z();
        return uy * vz != uz * vy || uz * vx != ux * vz || ux * vy != uy * vx;
    }

    static long bytes(IndexedMesh mesh) {
        return ((long)mesh.vertices().length + mesh.colors().length + mesh.indices().length) * Integer.BYTES;
    }

    static IndexedMesh compact(IndexedMesh mesh, int[] indices, int first, int count, IntArrayList source) {
        var remap = new Int2IntOpenHashMap();
        remap.defaultReturnValue(-1);
        source.clear();
        int[] remapped = new int[count];
        for (int i = 0; i < count; i++) {
            int index = indices[first + i], mapped = remap.get(index);
            if (mapped < 0) {
                mapped = source.size();
                remap.put(index, mapped);
                source.add(index);
            }
            remapped[i] = mapped;
        }
        float[] vertices = new float[source.size() * 8];
        int[] colors = new int[source.size()];
        for (int i = 0; i < source.size(); i++) {
            int index = source.getInt(i);
            System.arraycopy(mesh.vertices(), index * 8, vertices, i * 8, 8);
            colors[i] = mesh.colors()[index];
        }
        return new IndexedMesh(vertices, colors, remapped);
    }

    private static final class MeshParts {
        private final List<IndexedMesh> meshes = new ArrayList<>();
        void add(IndexedMesh mesh) { meshes.add(mesh); }
        IndexedMesh build() {
            if (meshes.size() == 1) return meshes.getFirst();
            int vertexCount = 0, indexCount = 0;
            for (var mesh : meshes) {
                vertexCount += mesh.colors().length;
                indexCount += mesh.indices().length;
            }
            var vertices = new float[vertexCount * 8];
            var colors = new int[vertexCount];
            var indices = new int[indexCount];
            int start = 0, cursor = 0;
            for (var mesh : meshes) {
                System.arraycopy(mesh.vertices(), 0, vertices, start * 8, mesh.vertices().length);
                System.arraycopy(mesh.colors(), 0, colors, start, mesh.colors().length);
                for (int index : mesh.indices()) indices[cursor++] = start + index;
                start += mesh.colors().length;
            }
            return new IndexedMesh(vertices, colors, indices);
        }
    }

    // A paint band or the backing of mixed lettering can be protected without any offset draw.
    private int protectedSurfaceTriangles() {
        if (voxel || bogie) return 0;
        int indices = 0;
        for (var batch : batches) if (reducible(batch)) {
            for (var range : tiles.getOrDefault(batch.mesh(), List.of())) {
                if (!range.protectedSurface()) continue;
                int first = Math.max(batch.firstIndex(), range.first());
                int end = Math.min(batch.firstIndex() + batch.indexCount(), range.end());
                if (end > first) indices += end - first;
            }
        }
        return indices / 3;
    }

    private String fingerprint(boolean decals) throws IOException {
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException exception) { throw new IllegalStateException(exception); }
        var meshIds = new IdentityHashMap<IndexedMesh, Integer>();
        try (var out = new DataOutputStream(new BufferedOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest)))) {
            // The grouped batch layout defines the geometry boundaries. Live lighting is resolved at submission.
            for (var group : groups) {
                out.writeInt(group.light);
                out.writeBoolean(group.directionalLighting);
                if (voxel || markedInterior) out.writeBoolean(group.interior());
                out.writeInt(group.selection.batches().size());
                out.writeBoolean(group.localPose != null);
                if (group.localPose != null) for (float value : group.localPose.pose().get(new float[16])) out.writeFloat(value);
            }
            for (var batch : batches) {
                out.writeInt(batch.category().ordinal());
                out.writeInt(batch.firstIndex());
                out.writeInt(batch.indexCount());
                out.writeUTF(batch.texture().toString());
                out.writeInt(batch.mode() == null ? -1 : batch.mode().ordinal());
                out.writeBoolean(batch.doubleSided());
                if (decals) out.writeBoolean(batch.decal());
                var mesh = batch.mesh();
                var seen = meshIds.putIfAbsent(mesh, meshIds.size());
                out.writeInt(seen == null ? meshIds.size() - 1 : seen);
                if (seen != null) continue;
                writeMesh(out, mesh);
                var ranges = tiles.getOrDefault(mesh, List.of());
                out.writeInt(ranges.size());
                for (var range : ranges) {
                    var tile = range.tile();
                    out.writeUTF(tile.texture().toString());
                    out.writeInt(tile.width());
                    out.writeInt(tile.height());
                    out.writeBoolean(tile.uniform());
                    if (voxel) out.writeInt(tile.lodColor());
                    out.writeFloat(tile.scaleU());
                    out.writeFloat(tile.scaleV());
                    out.writeFloat(tile.sourceU(0));
                    out.writeFloat(tile.sourceV(0));
                    out.writeInt(range.first());
                    out.writeInt(range.end());
                    if (decals) out.writeBoolean(range.protectedSurface());
                }
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private ModelCache.Codec<Replacement[]> codec(VehicleBogieLod.Stats bogieStats) {
        return new ModelCache.Codec<>() {
            @Override public Replacement[] read(ModelCache.Reader input, PackageAsset asset) throws IOException {
                int count = input.count(1);
                ModelCache.Reader.require(count == batches.size(), "Invalid LOD batch count");
                var result = new Replacement[count];
                for (int i = 0; i < count; i++) {
                    if (!input.readBoolean()) continue;
                    var batch = batches.get(i);
                    ModelCache.Reader.require(reducible(batch), "Invalid LOD material");
                    int planar = input.readInt();
                    int partialEdges = input.readInt();
                    int partialVertices = input.readInt();
                    int interior = voxel ? 0 : input.readInt();
                    int details = voxel ? 0 : input.readInt();
                    int sliceAdded = input.readInt();
                    float error = input.number();
                    int[] indices = readIndices(input, batch.mesh().colors().length);
                    int pieces = input.count(10);
                    var allowed = new HashSet<String>();
                    if (voxel) {
                        ModelCache.Reader.require(pieces == 1 && planar == 0, "Invalid voxel LOD replacement");
                        allowed.add(TextureLoader.WHITE.toString());
                    } else {
                        allowed.add(batch.texture().toString());
                        for (var range : tiles.getOrDefault(batch.mesh(), List.of())) allowed.add(range.tile().texture().toString());
                    }
                    var output = new ArrayList<Piece>();
                    for (int p = 0; p < pieces; p++) {
                        String texture = input.readUTF();
                        ModelCache.Reader.require(allowed.contains(texture), "Invalid LOD texture");
                        var mesh = readMesh(input);
                        ModelCache.Reader.require(!voxel || mesh.indices().length > 0, "Empty clustered LOD geometry");
                        output.add(new Piece(ResourceLocation.parse(texture), mesh));
                    }
                    var replacement = new Replacement(indices, List.copyOf(output), planar, partialEdges, partialVertices, interior, details, sliceAdded, error);
                    int size = replacement.indexCount();
                    long removed = (batch.indexCount() - size) / 3L + sliceAdded;
                    ModelCache.Reader.require(size > 0 && size < batch.indexCount() && planar >= 0
                            && sliceAdded >= 0 && sliceAdded < size / 3
                            && partialEdges >= 0 && partialEdges <= planar && planar <= removed
                            && partialVertices >= 0 && partialVertices <= batch.indexCount()
                            && interior >= 0 && details >= 0 && (long)interior + details <= removed - planar
                            && (partialEdges == 0) == (partialVertices == 0),
                            "Invalid LOD index count");
                    result[i] = replacement;
                }
                if (bogie) bogieStats.read(input);
                return result;
            }

            @Override public void write(DataOutputStream output, Replacement[] values) throws IOException {
                output.writeInt(values.length);
                for (var replacement : values) {
                    output.writeBoolean(replacement != null);
                    if (replacement == null) continue;
                    output.writeInt(replacement.planarRemoved);
                    output.writeInt(replacement.partialEdgeRemoved);
                    output.writeInt(replacement.partialEdgeVerticesRemoved);
                    if (!voxel) {
                        output.writeInt(replacement.interiorRemoved);
                        output.writeInt(replacement.detailRemoved);
                    }
                    output.writeInt(replacement.sliceAdded);
                    output.writeFloat(replacement.error);
                    writeIndices(output, replacement.indices);
                    output.writeInt(replacement.pieces.size());
                    for (var piece : replacement.pieces) {
                        output.writeUTF(piece.texture.toString());
                        writeMesh(output, piece.mesh);
                    }
                }
                if (bogie) bogieStats.write(output);
            }
        };
    }

    private static void writeIndices(DataOutputStream out, int[] indices) throws IOException {
        out.writeInt(indices.length);
        for (int index : indices) out.writeInt(index);
    }

    private static int[] readIndices(ModelCache.Reader input, int vertexCount) throws IOException {
        int count = input.count(Integer.BYTES);
        ModelCache.Reader.require(count % 3 == 0, "Invalid LOD triangle indices");
        int[] indices = new int[count];
        for (int i = 0; i < count; i++) {
            int index = input.readInt();
            ModelCache.Reader.require(index >= 0 && index < vertexCount, "Invalid LOD vertex");
            indices[i] = index;
        }
        return indices;
    }

    static void writeMesh(DataOutputStream out, IndexedMesh mesh) throws IOException {
        out.writeInt(mesh.colors().length);
        for (float value : mesh.vertices()) out.writeFloat(value);
        for (int color : mesh.colors()) out.writeInt(color);
        writeIndices(out, mesh.indices());
    }

    static IndexedMesh readMesh(ModelCache.Reader input) throws IOException {
        int count = input.count(9 * Integer.BYTES);
        float[] vertices = new float[count * 8];
        int[] colors = new int[count];
        for (int i = 0; i < vertices.length; i++) vertices[i] = input.number();
        for (int i = 0; i < colors.length; i++) colors[i] = input.readInt();
        return new IndexedMesh(vertices, colors, readIndices(input, count));
    }
}
