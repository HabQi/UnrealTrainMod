/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.model;

import com.unrealtrainmod.client.ModelPreparation;
import com.unrealtrainmod.client.RenderCategory;
import com.unrealtrainmod.client.renderer.RenderBatch;
import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.resource.PackageAsset;
import com.unrealtrainmod.resource.cache.ModelCache;
import com.unrealtrainmod.vehicle.VehiclePartRole;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.LoggerFactory;

/** One source-local rigid selection and its independently resident reduced geometry. */
public final class VehicleLod {
    public record Result(PartSelection selection, LoadedModel.Geometry geometry, long bytes) {}
    record Candidate(int[][] indices, long originalTriangles, long triangles, long bytes) {}
    private record Compact(IndexedMesh mesh, int[] sourceVertices) {}
    private static final org.slf4j.Logger LOGGER = LoggerFactory.getLogger(VehicleLod.class);
    private final PackageAsset asset;
    private final String packageDigest;
    private final VehiclePartRole role;
    private final PartSelection original;
    private final Map<IndexedMesh, List<OpaqueBatchMerger.TileRange>> tiles;
    private final Collection<List<PreparedModel.RollsignFrame>> rollsigns;
    private ModelPreparation.Ticket<Candidate> pending;
    private ModelPreparation.Ticket<Result> packing;
    private Candidate candidate;
    private Result result;
    private boolean unavailable;

    VehicleLod(PackageAsset asset, String packageDigest, VehiclePartRole role, PartSelection original,
               Map<IndexedMesh, List<OpaqueBatchMerger.TileRange>> tiles,
               Collection<List<PreparedModel.RollsignFrame>> rollsigns) {
        this.asset = asset;
        this.packageDigest = packageDigest;
        this.role = role;
        this.original = original;
        this.tiles = tiles;
        this.rollsigns = rollsigns;
    }

    public Result result() { return result; }
    Candidate candidate() { return candidate; }
    boolean unavailable() { return unavailable; }

    void request() {
        if (candidate != null || unavailable) return;
        if (pending == null) {
            pending = ModelPreparation.geometry(this::prepareIndices, value -> value == null ? 0 : value.bytes(), ignored -> {});
            return;
        }
        if (!pending.ready()) return;
        try {
            candidate = pending.take();
            unavailable = candidate == null;
        } catch (RuntimeException exception) {
            unavailable = true;
            LOGGER.warn("Vehicle LOD2 preparation failed for {} {}; using LOD1", asset, role, exception);
        } finally {
            pending.close();
            pending = null;
        }
    }

    void releaseGpu() {
        if (pending != null) { pending.close(); pending = null; }
        if (packing != null) { packing.close(); packing = null; }
        if (result != null) result.geometry().close();
    }

    void requestGeometry() {
        if (result != null || unavailable) return;
        if (packing == null) {
            var indices = candidate.indices();
            packing = ModelPreparation.geometry(() -> compactGeometry(indices), Result::bytes, ignored -> {});
            return;
        }
        if (!packing.ready()) return;
        try {
            result = packing.take();
            candidate = new Candidate(null, candidate.originalTriangles(), candidate.triangles(), 0);
        } catch (RuntimeException exception) {
            unavailable = true;
            LOGGER.warn("Vehicle LOD2 geometry packing failed for {} {}; using LOD1", asset, role, exception);
        } finally {
            packing.close();
            packing = null;
        }
    }

    private Candidate prepareIndices() {
        if (!VehicleMeshOptimizer.available()) return null;
        var batches = original.batches();
        try (var cache = new ModelCache("vehicle LOD2")) {
            String key = VehicleMeshOptimizer.RECIPE + ":" + role + ":" + fingerprint(batches);
            boolean[] generated = {false};
            var reduced = cache.load(asset, packageDigest, "vehicle-lod2", key, codec(batches), () -> {
                generated[0] = true;
                int[][] indices = new int[batches.size()][];
                for (int i = 0; i < batches.size(); i++) {
                    var batch = batches.get(i);
                    if (batch.category() == RenderCategory.CUTOUT) indices[i] = reduce(batch);
                }
                return indices;
            });
            long before = 0, after = 0, bytes = 0;
            for (int i = 0; i < batches.size(); i++) {
                var batch = batches.get(i);
                var indices = reduced[i];
                if (indices != null) bytes += (long)indices.length * Integer.BYTES;
                if (!batch.isLightLayer()) {
                    before += batch.indexCount() / 3;
                    after += (indices == null ? batch.indexCount() : indices.length) / 3;
                }
            }
            LOGGER.info("Vehicle LOD2 {} {} cache={} triangles={}->{} indexBytes={}",
                    asset.entry(), role, generated[0] ? "miss" : "hit", before, after, bytes);
            return new Candidate(reduced, before, after, bytes);
        } catch (IOException exception) {
            throw new IllegalStateException("Cannot prepare cached reduced geometry", exception);
        }
    }

    private Result compactGeometry(int[][] reduced) {
        var batches = original.batches();
        var nativeBatches = new ArrayList<RenderBatch>(batches.size());
        var irisBatches = new ArrayList<RenderBatch>(batches.size());
        long bytes = 0;
        for (int i = 0; i < batches.size(); i++) {
            var batch = batches.get(i);
            var indices = reduced[i];
            var mesh = batch.mesh();
            if (indices == null) indices = Arrays.copyOfRange(mesh.indices(), batch.firstIndex(),
                    batch.firstIndex() + batch.indexCount());
            var compact = compact(mesh, indices).mesh();
            var low = new RenderBatch(compact, 0, compact.indices().length, batch.texture(), batch.category(),
                    batch.mode(), batch.doubleSided(), batch.centers(), batch.lightLayer());
            nativeBatches.add(low);
            irisBatches.add(reduced[i] == null ? batch : low);
            bytes += ((long)compact.vertices().length + compact.colors().length + compact.indices().length) * Integer.BYTES;
        }
        var selection = new PartSelection(List.of(), nativeBatches, irisBatches);
        for (var frames : rollsigns) for (var frame : frames) {
            nativeBatches.addAll(frame.lit().batches());
            nativeBatches.addAll(frame.fullBright().batches());
        }
        return new Result(selection, new LoadedModel.Geometry(nativeBatches), bytes);
    }

    private int[] reduce(RenderBatch batch) {
        var mesh = batch.mesh();
        var byTile = new LinkedHashMap<OpaqueBatchMerger.Tile, IntArrayList>();
        int end = batch.firstIndex() + batch.indexCount();
        for (var range : tiles.get(mesh)) {
            int first = Math.max(range.first(), batch.firstIndex());
            int last = Math.min(range.end(), end);
            if (first >= last) continue;
            var indices = byTile.computeIfAbsent(range.tile(), ignored -> new IntArrayList());
            indices.addElements(indices.size(), mesh.indices(), first, last - first);
        }
        var reduced = new IntArrayList();
        for (var entry : byTile.entrySet()) {
            var tile = entry.getKey();
            var indices = entry.getValue().toIntArray();
            if (indices.length < 12) {
                reduced.addElements(reduced.size(), indices, 0, indices.length);
                continue;
            }
            var input = compact(mesh, indices);
            var compact = input.mesh();
            var output = VehicleMeshOptimizer.simplify(compact.vertices(), compact.colors(), compact.indices(),
                    tile.scaleU(), tile.scaleV());
            for (int index : output) reduced.add(input.sourceVertices()[index]);
        }
        return !reduced.isEmpty() && reduced.size() < batch.indexCount() ? reduced.toIntArray() : null;
    }

    private static Compact compact(IndexedMesh mesh, int[] indices) {
        var remap = new Int2IntOpenHashMap();
        remap.defaultReturnValue(-1);
        var source = new IntArrayList();
        int[] remapped = new int[indices.length];
        for (int i = 0; i < indices.length; i++) {
            int index = indices[i], mapped = remap.get(index);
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
        return new Compact(new IndexedMesh(vertices, colors, remapped), source.toIntArray());
    }

    private String fingerprint(List<RenderBatch> batches) throws IOException {
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException exception) { throw new IllegalStateException(exception); }
        var written = Collections.newSetFromMap(new IdentityHashMap<IndexedMesh, Boolean>());
        try (var out = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest))) {
            for (var batch : batches) {
                out.writeInt(batch.category().ordinal());
                out.writeInt(batch.firstIndex());
                out.writeInt(batch.indexCount());
                if (batch.category() != RenderCategory.CUTOUT) continue;
                var mesh = batch.mesh();
                if (!written.add(mesh)) continue;
                out.writeInt(mesh.colors().length);
                for (float value : mesh.vertices()) out.writeFloat(value);
                for (int value : mesh.colors()) out.writeInt(value);
                out.writeInt(mesh.indices().length);
                for (int value : mesh.indices()) out.writeInt(value);
                var ranges = tiles.get(mesh);
                out.writeInt(ranges.size());
                for (var range : ranges) {
                    out.writeUTF(range.tile().texture().toString());
                    out.writeFloat(range.tile().scaleU());
                    out.writeFloat(range.tile().scaleV());
                    out.writeInt(range.first());
                    out.writeInt(range.end());
                }
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static ModelCache.Codec<int[][]> codec(List<RenderBatch> batches) {
        return new ModelCache.Codec<>() {
            @Override public int[][] read(ModelCache.Reader input, PackageAsset asset) throws IOException {
                int count = input.count(Integer.BYTES);
                ModelCache.Reader.require(count == batches.size(), "Invalid LOD batch count");
                int[][] result = new int[count][];
                for (int i = 0; i < count; i++) {
                    int size = input.count(Integer.BYTES);
                    if (size == 0) continue;
                    var batch = batches.get(i);
                    ModelCache.Reader.require(batch.category() == RenderCategory.CUTOUT && size % 3 == 0
                            && size < batch.indexCount(), "Invalid LOD index count");
                    int[] indices = new int[size];
                    for (int j = 0; j < size; j++) {
                        int index = input.readInt();
                        ModelCache.Reader.require(index >= 0 && index < batch.mesh().colors().length, "Invalid LOD vertex");
                        indices[j] = index;
                    }
                    result[i] = indices;
                }
                return result;
            }
            @Override public void write(DataOutputStream output, int[][] values) throws IOException {
                output.writeInt(values.length);
                for (int[] indices : values) {
                    output.writeInt(indices == null ? 0 : indices.length);
                    if (indices != null) for (int index : indices) output.writeInt(index);
                }
            }
        };
    }
}
