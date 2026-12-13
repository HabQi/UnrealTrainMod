/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.model;

import com.unrealtrainmod.client.GpuModel;
import com.unrealtrainmod.client.GpuResidency;
import com.unrealtrainmod.client.ModelPreparation;
import com.unrealtrainmod.client.ModelUploads;
import com.unrealtrainmod.client.StaticModelShader;
import com.unrealtrainmod.client.renderer.RenderBatch;
import com.unrealtrainmod.model.IndexedMesh;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.LoggerFactory;

/** One resource generation. CPU selections and texture/atlas metadata retain their original mesh identities. */
public final class VehicleGeometryPool {
    private record VertexSource(float[] vertices, int[] colors) {}
    private record Vertices(float[] data, int[] colors, int hash) {
        Vertices(IndexedMesh mesh) {
            this(mesh.vertices(), mesh.colors(), 31 * Arrays.hashCode(mesh.vertices()) + Arrays.hashCode(mesh.colors()));
        }
        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object other) {
            return other instanceof Vertices v && Arrays.equals(data, v.data) && Arrays.equals(colors, v.colors);
        }
    }
    private record Indices(int[] data, int hash) {
        Indices(int[] data) { this(data, Arrays.hashCode(data)); }
        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object other) {
            return other instanceof Indices i && Arrays.equals(data, i.data);
        }
    }

    private final Map<Vertices, Map<Indices, IndexedMesh>> vertices = new HashMap<>();
    private final Map<Set<IndexedMesh>, Storage> blocks = new HashMap<>();
    private final Map<IndexedMesh, IndexedMesh> aliases = new ConcurrentHashMap<>();
    private int groups, meshes, repeated;
    private long sharedVertexBytes, sharedIndexBytes;
    private VehicleGeometryPool nativeCopies;

    /** Frozen after base preparation, before LOD workers can extend the live pool. */
    public static final class Index {
        private final Map<Vertices, Map<Indices, IndexedMesh>> vertices = new HashMap<>();
        private final Map<IndexedMesh, IndexedMesh> aliases;

        private Index(VehicleGeometryPool pool) {
            pool.vertices.forEach((key, variants) -> vertices.put(key, Map.copyOf(variants)));
            aliases = Map.copyOf(pool.aliases);
        }

        VehicleGeometryPool newPool() {
            var pool = new VehicleGeometryPool();
            vertices.forEach((key, variants) -> pool.vertices.put(key, new HashMap<>(variants)));
            pool.aliases.putAll(aliases);
            return pool;
        }
    }

    Index index() { return new Index(this); }

    // Exact-range fallback copies are discarded when the world or rendering backend changes.
    VehicleGeometryPool nativeCopies() {
        if (nativeCopies == null) nativeCopies = new VehicleGeometryPool();
        return nativeCopies;
    }
    public void dropNativeCopies() { nativeCopies = null; }

    public IndexedMesh canonical(IndexedMesh mesh) { return aliases.getOrDefault(mesh, mesh); }

    // The same base batches already have canonical identities. Only upload blocks and ranges need rebuilding.
    Layout restore(List<RenderBatch> batches) {
        return layout(batches, false, true);
    }

    // Reload preparation and LOD workers build layouts. Only the render thread touches upload state.
    synchronized Layout prepare(List<RenderBatch> batches, boolean nativeOnly) {
        return layout(batches, nativeOnly, false);
    }

    private Layout layout(List<RenderBatch> batches, boolean nativeOnly, boolean indexed) {
        var sources = new LinkedHashMap<VertexSource, List<RenderBatch>>();
        for (var batch : batches) {
            var mesh = batch.mesh();
            sources.computeIfAbsent(new VertexSource(mesh.vertices(), mesh.colors()), unused -> new ArrayList<>()).add(batch);
        }
        var storage = new LinkedHashSet<Storage>();
        var ranges = new IdentityHashMap<RenderBatch, Range>();
        for (var source : sources.values()) {
            var original = source.getFirst().mesh();
            var variants = indexed ? null : vertices.computeIfAbsent(new Vertices(original), unused -> new HashMap<>());
            var resolved = new IdentityHashMap<IndexedMesh, IndexedMesh>();
            var representatives = new LinkedHashMap<IndexedMesh, RenderBatch>();
            for (var batch : source) {
                var mesh = batch.mesh();
                if (resolved.containsKey(mesh)) continue;
                var shared = indexed ? canonical(mesh) : variants.computeIfAbsent(new Indices(mesh.indices()), unused -> mesh);
                resolved.put(mesh, shared);
                meshes++;
                if (shared != mesh) {
                    repeated++;
                    if (!indexed && !nativeOnly) aliases.put(mesh, shared);
                }
                representatives.putIfAbsent(shared, batch);
            }
            // Preserve one VBO for all compact index variants already sharing a vertex array.
            var key = Set.copyOf(representatives.keySet());
            var block = blocks.get(key);
            groups++;
            if (block == null) {
                block = new Storage(representatives);
                blocks.put(key, block);
            } else {
                sharedVertexBytes += (long)original.colors().length * StaticModelShader.FORMAT.getVertexSize();
                for (var mesh : key) sharedIndexBytes += (long)mesh.indices().length * Integer.BYTES;
            }
            storage.add(block);
            for (var batch : source) {
                var representative = block.representatives.get(resolved.get(batch.mesh()));
                ranges.put(batch, new Range(block, representative, batch.firstIndex() - representative.firstIndex()));
            }
        }
        return new Layout(this, List.copyOf(storage), ranges);
    }

    void log() {
        LoggerFactory.getLogger(VehicleGeometryPool.class).info(
                "Vehicle geometry dedup: meshInputs={} matchingMeshes={} nativeGroups={} uniqueBlocks={} sharedBlocks={} nativePotentialBytes={}B (full residency)",
                meshes, repeated, groups, blocks.size(), groups - blocks.size(), sharedVertexBytes + sharedIndexBytes);
    }

    public record Layout(VehicleGeometryPool pool, List<Storage> storage, Map<RenderBatch, Range> ranges) {}

    /** The index base belongs to the first uploader. Each selection keeps its own relative range. */
    static final class Range {
        final Storage storage;
        final RenderBatch representative;
        final int offset;
        private GpuModel.Part cached;
        Range(Storage storage, RenderBatch representative, int offset) {
            this.storage = storage;
            this.representative = representative;
            this.offset = offset;
        }
        GpuModel.Part part() {
            if (storage.gpu == null) return null;
            var base = storage.gpu.part(representative);
            if (offset == 0) return base;
            if (cached == null || cached.mesh() != base.mesh()) cached = new GpuModel.Part(base.mesh(), base.firstIndex() + offset);
            return cached;
        }
    }

    static final class Storage {
        final Map<IndexedMesh, RenderBatch> representatives;
        final List<RenderBatch> batches;
        GpuModel gpu;
        boolean uploadFailed;
        private boolean previewOnly, full;
        private int owners;
        private ModelUploads.Task previewTask;
        private long previewFrame;
        private ModelPreparation.Ticket<GpuModel.Prepared> pending;
        private GpuModel.Upload upload;
        private long generation;

        Storage(Map<IndexedMesh, RenderBatch> representatives) {
            this.representatives = representatives;
            batches = List.copyOf(representatives.values());
        }

        void retain() { owners++; }
        void release() { if (--owners == 0) releaseStorage(); }

        void request(boolean preview, boolean source) {
            full |= source;
            if (preview) previewFrame = ModelUploads.frame();
            if (!preview && previewOnly) {
                if (previewTask != null) ModelUploads.promote(previewTask);
                previewTask = null;
                previewOnly = false;
            }
            if (gpu != null) {
                if (preview) GpuResidency.used(this);
                else GpuResidency.worldUse(this, !full);
                return;
            }
            if (uploadFailed || pending != null) return;
            previewOnly = preview;
            pending = ModelPreparation.geometry(() -> GpuModel.prepare(batches),
                    GpuModel.Prepared::byteSize, GpuModel.Prepared::close);
            if (pending != null) {
                long version = generation;
                ModelUploads.Task task = () -> {
                    if (version != generation) return true;
                    if (previewOnly && previewFrame < ModelUploads.frame() - 1) {
                        releaseStorage();
                        return true;
                    }
                    if (!pending.ready()) return false;
                    try {
                        if (upload == null) upload = new GpuModel.Upload(pending.value());
                        if (!upload.step()) return false;
                        ModelUploads.commit(() -> {
                            if (version != generation) return;
                            previewTask = null;
                            gpu = upload.finish(); upload.close(); upload = null;
                            pending.close(); pending = null;
                            GpuResidency.uploaded(this, GpuResidency.Kind.NATIVE_GEOMETRY, gpu.byteSize(), this::releaseStorage, null,
                                    previewOnly ? 0 : full ? 3 : 2);
                        });
                    } catch (RuntimeException exception) {
                        if (upload != null) { upload.close(); upload = null; }
                        pending.close(); pending = null;
                        previewTask = null;
                        uploadFailed = true;
                        LoggerFactory.getLogger(VehicleGeometryPool.class).warn("Cannot upload native vehicle geometry; keeping buffered submission", exception);
                    }
                    return true;
                };
                if (previewOnly) { previewTask = task; ModelUploads.enqueuePreview(task); }
                else ModelUploads.enqueue(task);
            }
        }

        private void releaseStorage() {
            previewTask = null;
            generation++;
            if (upload != null) { upload.close(); upload = null; }
            if (pending != null) { pending.close(); pending = null; }
            GpuResidency.released(this);
            if (gpu != null) { gpu.close(); gpu = null; }
        }
    }
}
