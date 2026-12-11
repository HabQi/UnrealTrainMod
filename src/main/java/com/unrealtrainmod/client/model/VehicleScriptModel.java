/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.model;

import com.unrealtrainmod.client.RenderCategory;
import com.unrealtrainmod.client.renderer.RenderBatch;
import com.unrealtrainmod.compat.rtm.script.RenderPass;
import com.unrealtrainmod.model.ModelSource;
import com.unrealtrainmod.model.ModelTexture;
import com.unrealtrainmod.resource.PackageAsset;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Read-only RTM model metadata and selections over the shared vehicle meshes. */
public record VehicleScriptModel(ModelObject object, List<MaterialPass> passes) {
    private static final List<RenderPass> PASS_ORDER = List.of(RenderPass.NORMAL, RenderPass.LIGHT,
            RenderPass.LIGHT_FRONT, RenderPass.LIGHT_BACK, RenderPass.TRANSPARENT);

    public record MaterialPass(int materialId, RenderPass pass, Map<PartSelection, PartSelection> parts) {}

    public static final class ModelObject {
        private final String[] names;
        private final TextureSet[] textures;

        private ModelObject(String[] names, TextureSet[] textures) {
            this.names = names;
            this.textures = textures;
        }

        public String[] getAllObjNames() { return names.clone(); }
        public TextureSet[] getTextures() { return textures.clone(); }
    }

    public static final class TextureSet {
        public final Material material;
        public final boolean doAlphaBlend, doLighting;

        private TextureSet(int id, String name, ModelTexture binding) {
            material = new Material(id, name, binding == null ? null : Texture.of(binding.asset()));
            doAlphaBlend = binding != null && binding.alphaBlend();
            doLighting = binding != null && binding.lights() != null;
        }
    }

    public static final class Material {
        public final int id;
        public final String name;
        public final Texture texture;

        private Material(int id, String name, Texture texture) {
            this.id = id;
            this.name = name;
            this.texture = texture;
        }
    }

    /** Original resource name. The renderer retains the prepared atlas or standalone texture binding. */
    public record Texture(String namespace, String path) {
        private static Texture of(PackageAsset asset) {
            if (asset == null) return null;
            String entry = asset.entry();
            int start = entry.startsWith("assets/") ? 7 : entry.indexOf("/assets/") + 8;
            int separator = entry.indexOf('/', start);
            return new Texture(entry.substring(start, separator), entry.substring(separator + 1));
        }

        public String getNamespace() { return namespace; }
        public String getPath() { return path; }
        public String func_110624_b() { return namespace; }
        public String func_110623_a() { return path; }
        @Override public String toString() { return namespace + ':' + path; }
    }

    static VehicleScriptModel prepare(ModelSource source, List<String> materialNames, Map<String, List<ModelPart>> named,
                                      Map<String, PartSelection> wholeParts) {
        if (materialNames.isEmpty()) materialNames = List.of("default");
        var textures = new TextureSet[materialNames.size()];
        var materials = new ArrayList<Map<RenderPass, Map<PartSelection, PartSelection>>>(textures.length);
        for (int id = 0; id < textures.length; id++) {
            String name = materialNames.get(id);
            textures[id] = new TextureSet(id, name, source.textures().getOrDefault(name, source.textures().get("default")));
            materials.add(new EnumMap<>(RenderPass.class));
        }
        named.forEach((name, parts) -> {
            var selected = new HashMap<Integer, List<RenderBatch>>();
            for (var part : parts) for (var batch : part.batches()) {
                selected.computeIfAbsent(Math.max(0, batch.materialId()), ignored -> new ArrayList<>()).add(batch);
            }
            var whole = wholeParts.get(name);
            selected.forEach((id, batches) -> {
                for (var pass : PASS_ORDER) {
                    var filtered = batches.stream().filter(batch -> draws(pass, batch)).toList();
                    if (filtered.isEmpty()) continue;
                    var surface = switch (pass) {
                        case NORMAL -> PartSelection.Surface.OPAQUE;
                        case TRANSPARENT -> PartSelection.Surface.TRANSLUCENT;
                        default -> PartSelection.Surface.ALL;
                    };
                    materials.get(id).computeIfAbsent(pass, ignored -> new HashMap<>())
                            .put(whole, new PartSelection(parts, filtered, surface));
                }
            });
        });
        var passes = new ArrayList<MaterialPass>();
        for (var pass : PASS_ORDER) for (var texture : textures) {
            int id = texture.material.id;
            var parts = materials.get(id).get(pass);
            boolean invoke = switch (pass) {
                case NORMAL -> true;
                case TRANSPARENT -> texture.doAlphaBlend || parts != null;
                default -> texture.doLighting;
            };
            if (invoke) passes.add(new MaterialPass(id, pass, parts == null ? Map.of() : Map.copyOf(parts)));
        }
        return new VehicleScriptModel(new ModelObject(named.keySet().toArray(String[]::new), textures), List.copyOf(passes));
    }

    private static boolean draws(RenderPass pass, RenderBatch batch) {
        if (batch.lightLayer() != pass.layer()) return false;
        return switch (pass) {
            case NORMAL -> batch.category() != RenderCategory.BLEND;
            case TRANSPARENT -> batch.category() != RenderCategory.CUTOUT;
            default -> true;
        };
    }
}
