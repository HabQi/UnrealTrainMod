/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.model;

import com.unrealtrainmod.client.RenderCategory;
import com.unrealtrainmod.client.renderer.RenderBatch;
import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.model.MaterialRenderMode;
import com.unrealtrainmod.model.ModelLightLayer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.resources.ResourceLocation;

/** Classification of one imported batch, independent of the mesh arrays and atlas placement. */
record VehicleBatchPlan(ResourceLocation texture, MaterialRenderMode mode, boolean doubleSided, int materialId,
                        Triangles base, List<Light> lights) {
    record Light(ResourceLocation texture, ModelLightLayer layer, Triangles triangles) {}

    /** Zero skips a triangle. Other labels select a base category or the two ordered light ranges. */
    static final class Triangles {
        private final int size;
        private final int[] counts = new int[4];
        private byte uniform;
        private byte[] labels;

        Triangles(int size) { this.size = size; }

        // Called once for every triangle in source order, including invisible triangles.
        void add(int triangle, int label) {
            if (triangle == 0) uniform = (byte)label;
            if (labels == null && label != uniform) {
                labels = new byte[size];
                Arrays.fill(labels, 0, triangle, uniform);
            }
            if (labels != null) labels[triangle] = (byte)label;
            counts[label] += 3;
        }

        int count(int label) { return counts[label]; }

        int[] indices(int[] original, int label) {
            if (labels == null) return original;
            var result = new int[counts[label]];
            copy(original, label, result, 0);
            return result;
        }

        int[] lightIndices(int[] original) {
            if (labels == null) return original;
            var result = new int[counts[1] + counts[2]];
            copy(original, 1, result, 0);
            copy(original, 2, result, counts[1]);
            return result;
        }

        private void copy(int[] original, int label, int[] result, int offset) {
            if (counts[label] == 0) return;
            for (int i = 0; i < size; i++) {
                if (labels[i] != label) continue;
                System.arraycopy(original, i * 3, result, offset, 3);
                offset += 3;
            }
        }

        int labelBytes() { return labels == null ? 0 : labels.length; }
    }

    long labelBytes() {
        long bytes = base.labelBytes();
        for (var light : lights) bytes += light.triangles().labelBytes();
        return bytes;
    }

    void emit(IndexedMesh original, List<RenderBatch> batches) {
        for (var category : RenderCategory.values()) {
            int label = category.ordinal() + 1;
            if (base.count(label) == 0) continue;
            var indices = base.indices(original.indices(), label);
            var mesh = indices == original.indices() ? original : new IndexedMesh(original.vertices(), original.colors(), indices);
            batches.add(new RenderBatch(mesh, texture, category, mode, doubleSided).withMaterialId(materialId));
        }
        if (lights.isEmpty()) return;
        int[] emissiveColors = null;
        var meshes = new ArrayList<IndexedMesh>(lights.size());
        for (var light : lights) {
            int[] colors = original.colors();
            if (light.layer().emissive()) {
                if (emissiveColors == null) emissiveColors = RenderBatch.emissiveColors(colors);
                colors = emissiveColors;
            }
            var indices = light.triangles().lightIndices(original.indices());
            IndexedMesh mesh = null;
            // Single and combined light textures may have exactly the same geometry.
            for (var candidate : meshes) {
                if (candidate.colors() == colors && Arrays.equals(candidate.indices(), indices)) {
                    mesh = candidate;
                    break;
                }
            }
            if (mesh == null) {
                mesh = new IndexedMesh(original.vertices(), colors, indices);
                meshes.add(mesh);
            }
            batches.add(RenderBatch.light(mesh, light.texture(), doubleSided, light.layer(), light.triangles().count(1))
                    .withMaterialId(materialId));
        }
    }
}
