/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.model;

import com.unrealtrainmod.client.RenderCategory;
import com.unrealtrainmod.client.renderer.RenderBatch;
import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.model.MaterialRenderMode;
import com.unrealtrainmod.model.ModelLightLayer;
import com.unrealtrainmod.model.ModelSource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.resources.ResourceLocation;
import org.slf4j.LoggerFactory;

/** Packs static cutout geometry once; part selections and the visible union only differ in index ranges. */
final class OpaqueBatchMerger {
    record Result(List<ModelPart> parts, List<RenderBatch> visibleBatches,
                  Map<IndexedMesh, List<TileRange>> tiles, Map<RenderBatch, List<RenderBatch>> rigidLights) {}
    record Tile(ResourceLocation texture, TextureAtlas.Region region, int width, int height, boolean uniform, int lodColor) {
        float scaleU() { return region == null ? 1 : (float)(region.pageWidth() / (width * region.uvScale())); }
        float scaleV() { return region == null ? 1 : (float)(region.pageHeight() / (height * region.uvScale())); }
        float sourceU(float u) { return region == null ? u : region.sourceU(u); }
        float sourceV(float v) { return region == null ? v : region.sourceV(v); }
        float atlasU(float u) { return region == null ? u : region.u(u); }
        float atlasV(float v) { return region == null ? v : region.v(v); }
    }
    record TileRange(Tile tile, int first, int end, boolean protectedSurface) {}
    private record Key(ResourceLocation texture, MaterialRenderMode mode, boolean doubleSided) {
        static Key of(RenderBatch batch, Map<ResourceLocation, TextureAtlas.Region> regions) {
            var region = regions.get(batch.texture());
            return new Key(region == null ? batch.texture() : region.texture(), batch.mode(), batch.doubleSided());
        }
    }
    private record State(Key key, boolean decal) {}
    private record PartKey(State state, int materialId) {}
    private record Range(int part, int materialId, int firstIndex, int indexCount, boolean decal) {}
    private record PartBatches(ModelPart part, List<RenderBatch> batches) {}
    private record VertexSource(float[] vertices, ResourceLocation texture) {}
    private record PackedIndices(int vertices, int[] indices) {}

    private final Map<ModelSource, PreparedModel> previous;
    private int directGroups, packedGroups;
    private long sharedBytes;

    OpaqueBatchMerger(Map<ModelSource, PreparedModel> previous) { this.previous = previous; }

    void log() {
        LoggerFactory.getLogger(OpaqueBatchMerger.class).info(
                "Vehicle cutout packing: directGroups={} packedGroups={} sharedPreviousBytes={}B",
                directGroups, packedGroups, sharedBytes);
    }

    /** A changed atlas can leave indices and colors intact even when every UV has moved. */
    private IndexedMesh share(IndexedMesh mesh, IndexedMesh old) {
        var vertices = Arrays.equals(mesh.vertices(), old.vertices()) ? old.vertices() : mesh.vertices();
        var colors = Arrays.equals(mesh.colors(), old.colors()) ? old.colors() : mesh.colors();
        var indices = Arrays.equals(mesh.indices(), old.indices()) ? old.indices() : mesh.indices();
        if (vertices == old.vertices()) sharedBytes += (long)vertices.length * Float.BYTES;
        if (colors == old.colors()) sharedBytes += (long)colors.length * Integer.BYTES;
        if (indices == old.indices()) sharedBytes += (long)indices.length * Integer.BYTES;
        return new IndexedMesh(vertices, colors, indices);
    }

    static int visibleBatchCount(List<ModelPart> parts) {
        var states = new HashSet<Key>();
        for (var part : parts) if (part.visible()) {
            for (var batch : part.batches()) if (batch.category() == RenderCategory.CUTOUT) {
                states.add(Key.of(batch, Map.of()));
            }
        }
        return states.size();
    }

    Result merge(ModelSource source, List<ModelPart> parts, List<ModelPart> packingOrder,
                        Map<ResourceLocation, TextureAtlas.Region> regions, TexturePool textures, boolean voxelLod,
                        Set<RenderBatch> backing, boolean alignLights) {
        var groups = new LinkedHashMap<Key, Group>();
        var sourceTiles = new HashMap<ResourceLocation, Tile>();
        var lightsByVertices = new IdentityHashMap<float[], List<RenderBatch>>();
        // Pack visible base, visible decals, then hidden parts into the same vertex/index storage.
        for (int pass = 0; pass < 2; pass++) {
            for (var part : packingOrder) {
                if (part.visible() != (pass == 0)) continue;
                var byState = new LinkedHashMap<State, List<RenderBatch>>();
                for (var batch : part.batches()) {
                    if (batch.category() == RenderCategory.CUTOUT) {
                        var state = new State(Key.of(batch, regions), batch.decal());
                        byState.computeIfAbsent(state, ignored -> new ArrayList<>()).add(batch);
                    } else if (alignLights && part.visible() && batch.lightLayer().emissive()
                            && batch.opaqueLightCount() == batch.indexCount()) {
                        lightsByVertices.computeIfAbsent(batch.mesh().vertices(), ignored -> new ArrayList<>()).add(batch);
                    }
                }
                byState.forEach((state, batches) -> groups.computeIfAbsent(state.key(), Group::new).add(part, batches));
            }
        }

        var replacements = new ArrayList<Map<PartKey, RenderBatch>>();
        for (int i = 0; i < parts.size(); i++) replacements.add(new HashMap<>());
        var visibleByState = new HashMap<State, RenderBatch>();
        var rigidLights = new HashMap<RenderBatch, List<RenderBatch>>();
        var tiles = new HashMap<IndexedMesh, List<TileRange>>();
        var old = previous.get(source);
        var candidates = new HashMap<Key, IndexedMesh>();
        if (old != null) {
            for (var part : old.parts()) for (var batch : part.batches()) {
                if (batch.category() == RenderCategory.CUTOUT) {
                    candidates.putIfAbsent(new Key(batch.texture(), batch.mode(), batch.doubleSided()), batch.mesh());
                }
            }
        }
        for (var group : groups.values()) {
            var candidate = candidates.get(group.key);
            var mesh = group.directMesh(regions);
            if (mesh == null) {
                packedGroups++;
                mesh = group.pack(regions, sourceTiles, textures, voxelLod, backing, candidate);
            } else {
                directGroups++;
                var part = group.parts.getFirst();
                var batch = part.batches().getFirst();
                group.ranges.add(new Range(part.part().index(), batch.materialId(), 0, group.indexCount, batch.decal()));
                if (part.part().visible()) group.visibleIndexCount = group.indexCount;
                group.addTile(batch, null, sourceTiles, textures, voxelLod, backing, 0, group.indexCount);
            }
            if (candidate != null) mesh = share(mesh, candidate);
            for (var range : group.ranges) {
                var key = new PartKey(new State(group.key, range.decal()), range.materialId());
                replacements.get(range.part()).put(key,
                        group.batch(mesh, range.firstIndex(), range.indexCount(), range.materialId(), range.decal()));
            }
            int base = group.visibleIndexCount - group.decalCount;
            if (base > 0) {
                var visible = group.batch(mesh, 0, base, -1, false);
                visibleByState.put(new State(group.key, false), visible);
                if (!lightsByVertices.isEmpty() && group.decalCount == 0 && group.tiles.size() == 1) {
                    var tile = group.tiles.getFirst().tile();
                    if (tile.region() == null && !tile.uniform() && textures.entry(tile.texture()).alphaMask() == TextureAlpha.OPAQUE) {
                        var lights = group.rigidLights(lightsByVertices);
                        if (!lights.isEmpty()) rigidLights.put(visible, lights);
                    }
                }
            }
            if (group.decalCount > 0) visibleByState.put(new State(group.key, true),
                    group.batch(mesh, base, group.decalCount, -1, true));
            tiles.put(mesh, List.copyOf(group.tiles));
        }

        var mergedParts = new ArrayList<ModelPart>();
        var visibleBatches = new ArrayList<RenderBatch>();
        for (var part : parts) {
            var batches = new ArrayList<RenderBatch>();
            for (var batch : part.batches()) {
                if (batch.category() == RenderCategory.CUTOUT) {
                    var key = new State(Key.of(batch, regions), batch.decal());
                    var replacement = replacements.get(part.index()).remove(new PartKey(key, batch.materialId()));
                    if (replacement != null) batches.add(replacement);
                    if (part.visible()) {
                        var combined = visibleByState.remove(key);
                        if (combined != null) visibleBatches.add(combined);
                    }
                } else {
                    // Keep transparent batch objects and their relative order, including MIXED's opaque pass.
                    batches.add(batch);
                    if (part.visible()) visibleBatches.add(batch);
                }
            }
            mergedParts.add(new ModelPart(part.index(), part.name(), part.visible(), batches));
        }
        return new Result(List.copyOf(mergedParts), List.copyOf(visibleBatches), Map.copyOf(tiles), Map.copyOf(rigidLights));
    }

    private static final class Group {
        private final Key key;
        private final List<PartBatches> parts = new ArrayList<>();
        private final List<Range> ranges = new ArrayList<>();
        private final List<TileRange> tiles = new ArrayList<>();
        private int indexCount;
        private int visibleIndexCount, decalCount;

        private Group(Key key) { this.key = key; }

        // Before packing, each material's base and light layers still share the original vertex array.
        // Only replace a layer when every visible source range uses the same opaque-backed light map.
        private List<RenderBatch> rigidLights(Map<float[], List<RenderBatch>> lightsByVertices) {
            var layers = new EnumMap<ModelLightLayer, List<RenderBatch>>(ModelLightLayer.class);
            int sources = 0;
            for (var part : parts) {
                if (!part.part().visible()) continue;
                for (var base : part.batches()) {
                    var lights = lightsByVertices.get(base.mesh().vertices());
                    if (lights == null) return List.of();
                    sources++;
                    for (var light : lights) {
                        layers.computeIfAbsent(light.lightLayer(), ignored -> new ArrayList<>()).add(light);
                    }
                }
            }
            var matched = new ArrayList<RenderBatch>();
            for (var layer : layers.values()) {
                if (layer.size() == sources && layer.stream().allMatch(light -> light.texture().equals(layer.getFirst().texture()))) {
                    matched.addAll(layer);
                }
            }
            return List.copyOf(matched);
        }

        private void add(ModelPart part, List<RenderBatch> batches) {
            parts.add(new PartBatches(part, batches));
            for (var batch : batches) {
                indexCount = Math.addExact(indexCount, batch.indexCount());
                if (batch.decal()) decalCount += batch.indexCount();
            }
        }

        // Preserve the packer's first-use numbering and omit unused vertices exactly as before.
        private IndexedMesh directMesh(Map<ResourceLocation, TextureAtlas.Region> regions) {
            if (parts.size() != 1 || parts.getFirst().batches().size() != 1) return null;
            var batch = parts.getFirst().batches().getFirst();
            var mesh = batch.mesh();
            if (regions.containsKey(batch.texture()) || batch.firstIndex() != 0 || indexCount != mesh.indices().length) return null;
            int next = 0;
            for (int index : mesh.indices()) {
                if (index > next) return null;
                if (index == next) next++;
            }
            return next == mesh.colors().length ? mesh : null;
        }

        // Finish the index stream first so remaps are no longer live when allocating packed vertices.
        private PackedIndices packIndices(IndexedMesh previous) {
            var remaps = new HashMap<VertexSource, int[]>();
            boolean shared = previous != null && previous.indices().length == indexCount;
            int[] indices = shared ? previous.indices() : new int[indexCount];
            int vertexCount = 0, next = 0;
            for (var part : parts) {
                for (var batch : part.batches()) {
                    var mesh = batch.mesh();
                    // Preserve vertex sharing by array identity and the UV transform by source texture.
                    int[] remap = remaps.computeIfAbsent(new VertexSource(mesh.vertices(), batch.texture()),
                            ignored -> new int[mesh.colors().length]);
                    int[] source = mesh.indices();
                    int end = batch.firstIndex() + batch.indexCount();
                    for (int i = batch.firstIndex(); i < end; i++) {
                        int vertex = source[i];
                        // A zero entry is unused. The assigned value is the destination index plus one.
                        if (remap[vertex] == 0) remap[vertex] = ++vertexCount;
                        int target = remap[vertex] - 1;
                        if (shared && indices[next] != target) {
                            var replacement = new int[indexCount];
                            System.arraycopy(indices, 0, replacement, 0, next);
                            indices = replacement;
                            shared = false;
                        }
                        if (!shared) indices[next] = target;
                        next++;
                    }
                }
            }
            return new PackedIndices(vertexCount, indices);
        }

        private IndexedMesh pack(Map<ResourceLocation, TextureAtlas.Region> regions, Map<ResourceLocation, Tile> sourceTiles,
                                 TexturePool textures, boolean voxelLod, Set<RenderBatch> backing, IndexedMesh previous) {
            if (decalCount > 0) parts.sort(java.util.Comparator.comparingInt(p ->
                    !p.part().visible() ? 2 : p.batches().getFirst().decal() ? 1 : 0));
            var packed = packIndices(previous);
            int vertexCount = packed.vertices();
            float[] vertices = new float[Math.multiplyExact(vertexCount, 8)];
            int[] colors = new int[vertexCount];
            int[] indices = packed.indices();
            int nextVertex = 0, nextIndex = 0;
            for (var part : parts) {
                int first = nextIndex;
                int materialId = part.batches().getFirst().materialId();
                boolean decal = part.batches().getFirst().decal();
                for (var batch : part.batches()) {
                    if (batch.materialId() != materialId) {
                        ranges.add(new Range(part.part().index(), materialId, first, nextIndex - first, decal));
                        first = nextIndex;
                        materialId = batch.materialId();
                    }
                    var mesh = batch.mesh();
                    var region = regions.get(batch.texture());
                    float[] sourceVertices = mesh.vertices();
                    int[] sourceIndices = mesh.indices();
                    int[] sourceColors = mesh.colors();
                    int tileFirst = nextIndex;
                    int end = batch.firstIndex() + batch.indexCount();
                    for (int i = batch.firstIndex(); i < end; i++) {
                        int target = indices[nextIndex++];
                        // The index pass assigned vertices in this same order of first use.
                        if (target == nextVertex) {
                            int source = sourceIndices[i];
                            int sourceOffset = source * 8, targetOffset = target * 8;
                            System.arraycopy(sourceVertices, sourceOffset, vertices, targetOffset, 8);
                            if (region != null) {
                                vertices[targetOffset + 3] = region.u(sourceVertices[sourceOffset + 3]);
                                vertices[targetOffset + 4] = region.v(sourceVertices[sourceOffset + 4]);
                            }
                            colors[target] = sourceColors[source];
                            nextVertex++;
                        }
                    }
                    addTile(batch, region, sourceTiles, textures, voxelLod, backing, tileFirst, nextIndex);
                }
                ranges.add(new Range(part.part().index(), materialId, first, nextIndex - first, decal));
                if (part.part().visible()) visibleIndexCount = nextIndex;
            }
            return new IndexedMesh(vertices, colors, indices);
        }

        private void addTile(RenderBatch batch, TextureAtlas.Region region, Map<ResourceLocation, Tile> sourceTiles,
                             TexturePool textures, boolean voxelLod, Set<RenderBatch> backing, int first, int end) {
            var tile = sourceTiles.computeIfAbsent(batch.texture(), id -> {
                if (id.equals(TextureLoader.WHITE)) return new Tile(id, null, 1, 1, true, 0xffffffff);
                var entry = textures.entry(id);
                return new Tile(id, region, entry.width(), entry.height(), textures.canNormalizeUvs(id),
                        voxelLod ? textures.opaqueLodColor(id) : 0);
            });
            boolean protect = backing.contains(batch);
            if (!tiles.isEmpty() && tiles.getLast().tile().equals(tile) && tiles.getLast().protectedSurface() == protect) {
                first = tiles.removeLast().first();
            }
            tiles.add(new TileRange(tile, first, end, protect));
        }

        private RenderBatch batch(IndexedMesh mesh, int first, int count, int materialId, boolean decal) {
            return new RenderBatch(mesh, first, count, key.texture(), RenderCategory.CUTOUT, key.mode(), key.doubleSided(),
                    new float[0], ModelLightLayer.BASE, 0, materialId, decal);
        }
    }
}
