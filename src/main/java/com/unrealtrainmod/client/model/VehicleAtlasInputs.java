/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.model;

import com.unrealtrainmod.model.ModelSource;
import com.unrealtrainmod.model.importer.ModelImporter;
import com.unrealtrainmod.resource.PackageAsset;
import com.unrealtrainmod.resource.cache.ModelCache;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.TreeMap;
import net.minecraft.resources.ResourceLocation;

/** Atlas input for one vehicle source, independent of the reload's winning texture aliases. */
record VehicleAtlasInputs(List<String> assets, List<VehicleAtlasInputs.Use> uses) {
    static final String KIND = "vehicle-atlas";
    private static final String RECIPE = "inputs-2";
    private static final int MISSING = -1;
    record Use(int texture, TextureAtlas.Usage usage) {}

    static String options(ModelSource source, boolean eliminateContacts, int maxTextureSize, ModelCache cache) {
        var key = new StringBuilder(RECIPE).append(':').append(maxTextureSize).append(':').append(source.cullFaces());
        append(key, ModelImporter.vehicleGeometryCacheOptions(source, eliminateContacts, maxTextureSize));
        key.append(':').append(source.materialRenderModes().size());
        new TreeMap<>(source.materialRenderModes()).forEach((material, mode) -> {
            append(key, material);
            append(key, mode.name());
        });
        key.append(':').append(source.textures().size());
        new TreeMap<>(source.textures()).forEach((material, texture) -> {
            append(key, material);
            appendAsset(key, texture.asset());
            key.append(':').append(texture.alphaBlend()).append(':').append(texture.lights() != null);
            if (texture.lights() != null) {
                appendAsset(key, texture.lights().off());
                appendAsset(key, texture.lights().head());
                appendAsset(key, texture.lights().tail());
            }
        });
        for (var archive : source.textureAssets().map(PackageAsset::archive).distinct().sorted().toList()) {
            if (archive.equals(source.model().archive())) continue;
            var digest = cache.digest(archive);
            if (digest == null) return null;
            append(key, archive.getFileName().toString());
            append(key, digest);
        }
        return key.toString();
    }

    private static void append(StringBuilder key, String value) {
        key.append(':').append(value.length()).append(':').append(value);
    }

    private static void appendAsset(StringBuilder key, PackageAsset asset) {
        if (asset == null) key.append(":-1");
        else append(key, textureKey(asset));
    }

    private static String textureKey(PackageAsset asset) {
        return asset.archive().getFileName() + "/" + asset.entry();
    }

    void apply(ModelSource source, TexturePool textures, TextureAtlas atlas) throws IOException {
        // Resolve cached RTM references only against this reload's actual bindings. IR uses local MTL paths.
        var bindings = new HashMap<String, PackageAsset>();
        source.textureAssets().forEach(asset -> bindings.put(textureKey(asset), asset));
        var entries = new ArrayList<TexturePool.Entry>(assets.size());
        for (var path : assets) {
            var asset = source.format() == ModelSource.Format.IR_OBJ
                    ? new PackageAsset(source.model().archive(), path) : bindings.get(path);
            if (asset == null) throw new IOException("Unknown atlas texture: " + path);
            entries.add(textures.load(asset));
        }
        var missing = uses.stream().anyMatch(use -> use.texture == MISSING) ? textures.entry(textures.missingBase()) : null;
        for (var use : uses) atlas.include(use.texture == MISSING ? missing : entries.get(use.texture), use.usage);
    }

    static final class Recorder {
        private final boolean ir;
        private final LinkedHashMap<String, Integer> assets = new LinkedHashMap<>();
        private final HashMap<ResourceLocation, Integer> representatives = new HashMap<>();

        Recorder(ModelSource source) {
            ir = source.format() == ModelSource.Format.IR_OBJ;
        }

        void loaded(PackageAsset asset, TexturePool.Entry texture) {
            int index = assets.computeIfAbsent(ir ? asset.entry() : textureKey(asset), ignored -> assets.size());
            representatives.putIfAbsent(texture.id(), index);
        }

        VehicleAtlasInputs finish(List<ModelPart> parts, TexturePool textures) {
            var uses = new ArrayList<Use>();
            TextureAtlas.summarize(parts, textures).forEach((id, usage) -> {
                if (id.equals(TextureLoader.MISSING)) uses.add(new Use(MISSING, usage));
                else {
                    var index = representatives.get(id);
                    // Distinct head/tail merges have their own ID and can only contribute an exclusion for that ID.
                    // Aliased light layers still map to a package asset and can exclude a shared base image.
                    if (index != null) uses.add(new Use(index, usage));
                }
            });
            return new VehicleAtlasInputs(List.copyOf(assets.keySet()), List.copyOf(uses));
        }
    }

    static final ModelCache.Codec<VehicleAtlasInputs> CODEC = new ModelCache.Codec<>() {
        @Override public VehicleAtlasInputs read(ModelCache.Reader input, PackageAsset model) throws IOException {
            int assetCount = input.count(Integer.BYTES + 1);
            var assets = new ArrayList<String>(assetCount);
            var paths = new HashSet<String>();
            for (int i = 0; i < assetCount; i++) {
                var path = input.text();
                ModelCache.Reader.require(!path.isEmpty() && paths.add(path), "Invalid atlas texture path");
                assets.add(path);
            }
            int useCount = input.count(Integer.BYTES + 1);
            ModelCache.Reader.require(useCount <= (long)assetCount + 1, "Invalid atlas use count");
            var uses = new ArrayList<Use>(useCount);
            var used = new HashSet<Integer>();
            for (int i = 0; i < useCount; i++) {
                int texture = input.readInt();
                ModelCache.Reader.require(texture >= MISSING && texture < assetCount && used.add(texture), "Invalid atlas texture index");
                var usage = switch (input.readUnsignedByte()) {
                    case 0 -> TextureAtlas.Usage.EXCLUDED;
                    case 1 -> TextureAtlas.Usage.UNIT;
                    case 2 -> readUniform(input);
                    default -> throw new IOException("Invalid atlas texture usage");
                };
                uses.add(new Use(texture, usage));
            }
            return new VehicleAtlasInputs(List.copyOf(assets), List.copyOf(uses));
        }

        private TextureAtlas.Usage readUniform(ModelCache.Reader input) throws IOException {
            var bounds = new TextureAtlas.UvBounds();
            bounds.minU = input.number(); bounds.minV = input.number();
            bounds.maxU = input.number(); bounds.maxV = input.number();
            ModelCache.Reader.require(bounds.minU <= bounds.maxU && bounds.minV <= bounds.maxV, "Invalid atlas UV bounds");
            return new TextureAtlas.Usage(true, bounds);
        }

        @Override public void write(DataOutputStream output, VehicleAtlasInputs value) throws IOException {
            output.writeInt(value.assets.size());
            for (var path : value.assets) {
                var bytes = path.getBytes(StandardCharsets.UTF_8);
                output.writeInt(bytes.length);
                output.write(bytes);
            }
            output.writeInt(value.uses.size());
            for (var use : value.uses) {
                output.writeInt(use.texture);
                var bounds = use.usage.uniformUvs();
                if (!use.usage.eligible()) output.writeByte(0);
                else if (bounds == null) output.writeByte(1);
                else {
                    output.writeByte(2);
                    output.writeFloat((float)bounds.minU); output.writeFloat((float)bounds.minV);
                    output.writeFloat((float)bounds.maxU); output.writeFloat((float)bounds.maxV);
                }
            }
        }
    };
}
