/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.compat.iris;

import com.unrealtrainmod.client.ClientModelManager;
import com.unrealtrainmod.client.RenderCategory;
import com.unrealtrainmod.client.renderer.RenderBatch;
import com.unrealtrainmod.client.texture.MaterialTexture;
import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.model.MaterialRenderMode;
import com.unrealtrainmod.model.ModelLightLayer;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.BitSet;
import java.util.IdentityHashMap;
import java.util.HashMap;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.resources.ResourceLocation;

/** Resource-local alpha decisions, shared by entities, cameras and frames. */
final class IrisBatch {
    private static final IdentityHashMap<RenderBatch, IrisBatch[]> BATCHES = new IdentityHashMap<>();
    private static final IdentityHashMap<RenderBatch, com.unrealtrainmod.client.ModelPreparation.Ticket<IrisBatch[]>> PENDING = new IdentityHashMap<>();
    final RenderBatch batch;
    private record SplitKey(IndexedMesh mesh, int first, int count) {}
    // The single geometry worker owns this map. A new pipeline starts with a separate generation.
    private static HashMap<SplitKey, Split> splits = new HashMap<>();
    private record Split(IndexedMesh solid, IndexedMesh clipped, BitSet triangles) {}
    final boolean emissive;
    final IndexedMesh solidMesh;
    final int firstSolid, solidCount;
    final IndexedMesh clippedMesh;
    final int firstClipped, clippedCount;
    final boolean forceOpaque;
    private final BitSet split;
    private final RenderType[] solidTypes = new RenderType[3], blendTypes = new RenderType[3], clippedTypes = new RenderType[3];

    static IrisBatch get(RenderBatch batch) { return get(batch, false); }
    static IrisBatch get(RenderBatch batch, boolean emissive) {
        return BATCHES.get(batch)[emissive ? 1 : 0];
    }
    static boolean prepare(RenderBatch batch) {
        if (BATCHES.containsKey(batch)) return true;
        // CUTOUT and BLEND already describe the complete range. Only MIXED needs a triangle scan.
        if (batch.category() != RenderCategory.MIXED) {
            BATCHES.put(batch, variants(batch, null));
            return true;
        }
        var ticket = PENDING.get(batch);
        if (ticket == null) {
            var key = new SplitKey(ClientModelManager.INSTANCE.canonicalMesh(batch.mesh()), batch.firstIndex(), batch.indexCount());
            var generation = splits;
            ticket = com.unrealtrainmod.client.ModelPreparation.geometry(() ->
                            variants(batch, generation.computeIfAbsent(key, IrisBatch::split)),
                    values -> (long)batch.indexCount() * Integer.BYTES, ignored -> {});
            if (ticket == null) return false;
            PENDING.put(batch, ticket);
        }
        if (!ticket.ready()) return false;
        try { BATCHES.put(batch, ticket.take()); }
        catch (RuntimeException exception) {
            ticket.close();
            BATCHES.put(batch, variants(batch, null));
            org.slf4j.LoggerFactory.getLogger(IrisBatch.class).warn("Cannot split Iris material; using complete material ranges", exception);
        }
        PENDING.remove(batch);
        return true;
    }
    static void clear() {
        splits = new HashMap<>();
        PENDING.values().forEach(com.unrealtrainmod.client.ModelPreparation.Ticket::close); PENDING.clear(); BATCHES.clear();
    }
    static void publish() {
        for (var batch : new java.util.ArrayList<>(PENDING.keySet())) if (PENDING.get(batch).ready()) prepare(batch);
    }

    private static IrisBatch[] variants(RenderBatch batch, Split splitMixed) {
        var base = new IrisBatch(batch, splitMixed);
        return new IrisBatch[] {base, new IrisBatch(base)};
    }

    private IrisBatch(IrisBatch base) {
        batch = base.batch; emissive = true; forceOpaque = base.forceOpaque;
        solidMesh = base.solidMesh; firstSolid = base.firstSolid; solidCount = base.solidCount;
        clippedMesh = base.clippedMesh; firstClipped = base.firstClipped; clippedCount = base.clippedCount;
        split = base.split;
    }
    private static Split split(SplitKey key) {
        var selected = new IntArrayList();
        var clipped = new IntArrayList();
        var triangles = new BitSet();
        int[] indices = key.mesh.indices(), colors = key.mesh.colors();
        for (int relative = 0; relative < key.count; relative += 3) {
            int offset = key.first + relative;
            boolean solid = (colors[indices[offset]] >>> 24) == 255 && (colors[indices[offset + 1]] >>> 24) == 255
                    && (colors[indices[offset + 2]] >>> 24) == 255;
            if (solid) triangles.set(relative / 3);
            var target = solid ? selected : clipped;
            target.addElements(target.size(), indices, offset, 3);
        }
        return new Split(new IndexedMesh(key.mesh.vertices(), colors, selected.toIntArray()),
                new IndexedMesh(key.mesh.vertices(), colors, clipped.toIntArray()), triangles);
    }

    private IrisBatch(RenderBatch batch, Split mixed) {
        this.batch = batch;
        emissive = false;
        forceOpaque = batch.mode() == MaterialRenderMode.OPAQUE;
        if (mixed != null) {
            split = mixed.triangles;
            solidMesh = mixed.solid;
            clippedMesh = mixed.clipped;
            firstSolid = firstClipped = 0;
            solidCount = solidMesh.indices().length;
            clippedCount = clippedMesh.indices().length;
        } else {
            split = new BitSet();
            solidMesh = clippedMesh = batch.mesh();
            firstSolid = firstClipped = batch.firstIndex();
            solidCount = batch.category() == RenderCategory.CUTOUT ? batch.indexCount() : 0;
            clippedCount = batch.indexCount() - solidCount;
        }
    }

    private RenderType shadowType;

    ResourceLocation solidTexture(boolean shadow) {
        if (forceOpaque) return IrisMaterials.texture(batch.texture(), IrisMaterials.Mask.OPAQUE);
        if (batch.category() == RenderCategory.MIXED && !(shadow && batch.decal()))
            return IrisMaterials.texture(batch.texture(), IrisMaterials.Mask.SOLID);
        return batch.texture();
    }

    RenderType solidType(int temporal, boolean shadow) {
        if (shadow && batch.decal()) {
            if (shadowType == null) {
                shadowType = IrisRenderTypes.get(solidTexture(true), batch.doubleSided(), false, forceOpaque, 0, emissive);
            }
            return shadowType;
        }
        if (solidTypes[temporal] == null) {
            solidTypes[temporal] = IrisRenderTypes.get(solidTexture(false), batch.doubleSided(), false, forceOpaque, temporal, emissive, batch.decal());
        }
        return solidTypes[temporal];
    }

    RenderType translucentType(int triangle) { return translucentType(triangle, 0); }

    // A light batch has no mixed-material split. Its two slots hold the fill and original maps.
    RenderType readyLightType(int temporal, boolean fill) {
        if (!fill) return MaterialTexture.ready(batch.texture()) ? translucentType(false, temporal) : null;
        if (!IrisMaterials.ready(batch.texture(), IrisMaterials.Mask.FILL)) return null;
        if (blendTypes[temporal] == null) blendTypes[temporal] = IrisRenderTypes.get(
                IrisMaterials.texture(batch.texture(), IrisMaterials.Mask.FILL), batch.doubleSided(), true, false, temporal, true);
        return blendTypes[temporal];
    }

    RenderType translucentType(int triangle, int temporal) {
        return translucentType(split.get(triangle), temporal);
    }

    RenderType translucentType(boolean blend, int temporal) {
        if (batch.lightLayer() != ModelLightLayer.BASE) {
            if (clippedTypes[temporal] == null) clippedTypes[temporal] = IrisRenderTypes.get(
                    batch.texture(), batch.doubleSided(), true, false, temporal, batch.lightLayer().emissive());
            return clippedTypes[temporal];
        }
        if (blend) {
            if (blendTypes[temporal] == null) blendTypes[temporal] = IrisRenderTypes.get(
                    IrisMaterials.texture(batch.texture(), IrisMaterials.Mask.BLEND), batch.doubleSided(), true, false, temporal, emissive);
            return blendTypes[temporal];
        }
        if (clippedTypes[temporal] == null) clippedTypes[temporal] = IrisRenderTypes.get(
                IrisMaterials.texture(batch.texture(), IrisMaterials.Mask.CLIPPED), batch.doubleSided(), true, false, temporal, emissive);
        return clippedTypes[temporal];
    }
}
