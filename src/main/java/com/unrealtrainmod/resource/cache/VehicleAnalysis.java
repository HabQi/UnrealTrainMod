/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.resource.cache;

import com.unrealtrainmod.resource.PackageAsset;
import com.unrealtrainmod.resource.ResourceIds;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.slf4j.LoggerFactory;

import static com.unrealtrainmod.resource.cache.ModelCache.Reader.require;

/** One small index per archive digest. No pixel arrays or runtime texture IDs are persisted. */
public final class VehicleAnalysis implements AutoCloseable {
    public static final int OPAQUE = 2;
    private static final String KIND = "vehicle-analysis";
    private static final String RECIPE = "nearest-alpha-2";
    public record Pixels(int originalWidth, int originalHeight, int width, int height,
                         long hash, int alphaMask, int opaqueColor, boolean uniform,
                         String equivalence) {
        public Pixels verifiedAs(String identity) {
            return new Pixels(originalWidth, originalHeight, width, height, hash, alphaMask, opaqueColor, uniform, identity);
        }

        int effectiveLimit() { return originalWidth == width && originalHeight == height ? 0 : Math.max(width, height); }
    }
    private record ImageKey(String entry, int limit) {}
    private static final class Index {
        final Map<ImageKey, Pixels> images = new LinkedHashMap<>();
        final Map<String, Map<Integer, List<String>>> meshes = new LinkedHashMap<>();
        boolean dirty;

        Pixels find(String entry, int limit) {
            var original = images.get(new ImageKey(entry, 0));
            if (original != null && (limit == 0 || Math.max(original.width(), original.height()) <= limit)) return original;
            return images.get(new ImageKey(entry, limit));
        }
    }

    private final ModelCache cache;
    private final int limit;
    private final Map<Path, Index> indexes = new HashMap<>();
    private int restored, scanned, aliases, sharedMeshes;

    public VehicleAnalysis(ModelCache cache, int limit) {
        this.cache = cache;
        this.limit = limit;
    }

    private Index index(Path archive) {
        return indexes.computeIfAbsent(archive, path -> {
            var saved = cache.lookup(new PackageAsset(path, ""), KIND, RECIPE, CODEC);
            return saved == null ? new Index() : saved;
        });
    }

    public Pixels pixels(PackageAsset asset) {
        var value = index(asset.archive()).find(asset.entry(), limit);
        if (value == null) scanned++;
        else restored++;
        return value;
    }

    public String identity(PackageAsset asset, int width, int height) {
        var digest = cache.digest(asset.archive());
        int effectiveLimit = Math.max(width, height) <= limit ? 0 : limit;
        return digest == null ? "" : ResourceIds.hash(digest + "\0" + asset.entry() + "\0" + effectiveLimit);
    }

    public void remember(PackageAsset asset, Pixels pixels) {
        var index = index(asset.archive());
        var previous = index.images.put(new ImageKey(asset.entry(), pixels.effectiveLimit()), pixels);
        if (!pixels.equals(previous)) index.dirty = true;
    }

    public void reusedAlias() { aliases++; }

    /** Only reuse a different resolution when every input to contact elimination has the same opacity. */
    public int meshLimit(PackageAsset model, String recipe, Opacity opacity) throws IOException {
        var index = index(model.archive());
        var variants = index.meshes.get(recipe);
        if (variants == null || variants.containsKey(limit)) return limit;
        for (var candidate : variants.entrySet()) {
            boolean matches = true;
            for (var entry : candidate.getValue()) {
                var previous = index.find(entry, candidate.getKey());
                if (previous == null) {
                    matches = false;
                    break;
                }
                var current = index.find(entry, limit);
                boolean opaque = current != null ? current.alphaMask() == OPAQUE
                        : opacity.opaque(new PackageAsset(model.archive(), entry));
                if ((previous.alphaMask() == OPAQUE) != opaque) {
                    matches = false;
                    break;
                }
            }
            if (matches) {
                sharedMeshes++;
                return candidate.getKey();
            }
        }
        return limit;
    }

    @FunctionalInterface
    public interface Opacity { boolean opaque(PackageAsset asset) throws IOException; }

    public void rememberMesh(PackageAsset model, String recipe, int owner, Supplier<List<String>> entries) {
        var index = index(model.archive());
        var variants = index.meshes.computeIfAbsent(recipe, ignored -> new LinkedHashMap<>());
        if (!variants.containsKey(owner)) {
            variants.put(owner, entries.get());
            index.dirty = true;
        }
    }

    @Override public void close() {
        if (Thread.currentThread().isInterrupted()) return;
        int changed = 0;
        for (var item : indexes.entrySet()) {
            if (!item.getValue().dirty) continue;
            cache.store(new PackageAsset(item.getKey(), ""), KIND, RECIPE, CODEC, item.getValue());
            changed++;
        }
        LoggerFactory.getLogger(VehicleAnalysis.class).info(
                "Vehicle analysis: restored={} scanned={} verifiedAliases={} sharedMeshKeys={} dirtyPackages={}",
                restored, scanned, aliases, sharedMeshes, changed);
    }

    private static int limit(ModelCache.Reader input) throws IOException {
        int value = input.readInt();
        require(value >= 0 && value <= 16384, "Invalid texture limit");
        return value;
    }

    private static final ModelCache.Codec<Index> CODEC = new ModelCache.Codec<>() {
        @Override public Index read(ModelCache.Reader input, PackageAsset asset) throws IOException {
            var index = new Index();
            int images = input.count(42);
            for (int i = 0; i < images; i++) {
                var key = new ImageKey(input.text(), limit(input));
                int originalWidth = input.readInt(), originalHeight = input.readInt();
                int width = input.readInt(), height = input.readInt();
                long hash = input.readLong();
                int mask = input.readByte();
                require(width > 0 && height > 0 && width <= originalWidth && height <= originalHeight
                        && (long)width * height <= Integer.MAX_VALUE / 4
                        && mask >= -1 && mask <= OPAQUE, "Invalid texture analysis");
                var value = new Pixels(originalWidth, originalHeight, width, height, hash, mask,
                        input.readInt(), input.readBoolean(), input.text());
                require(value.effectiveLimit() == key.limit(), "Incorrect cached texture size");
                require(index.images.put(key, value) == null, "Duplicate texture analysis");
            }
            int meshes = input.count(8);
            for (int i = 0; i < meshes; i++) {
                String recipe = input.text();
                var variants = new LinkedHashMap<Integer, List<String>>();
                int count = input.count(8);
                for (int j = 0; j < count; j++) {
                    int owner = limit(input);
                    int paths = input.count(4);
                    var entries = new ArrayList<String>(paths);
                    for (int k = 0; k < paths; k++) entries.add(input.text());
                    require(variants.put(owner, List.copyOf(entries)) == null, "Duplicate mesh limit");
                }
                require(index.meshes.put(recipe, variants) == null, "Duplicate mesh recipe");
            }
            return index;
        }

        @Override public void write(DataOutputStream output, Index index) throws IOException {
            output.writeInt(index.images.size());
            for (var item : index.images.entrySet()) {
                ModelCacheCodecs.text(output, item.getKey().entry());
                output.writeInt(item.getKey().limit());
                var value = item.getValue();
                output.writeInt(value.originalWidth());
                output.writeInt(value.originalHeight());
                output.writeInt(value.width());
                output.writeInt(value.height());
                output.writeLong(value.hash());
                output.writeByte(value.alphaMask());
                output.writeInt(value.opaqueColor());
                output.writeBoolean(value.uniform());
                ModelCacheCodecs.text(output, value.equivalence());
            }
            output.writeInt(index.meshes.size());
            for (var mesh : index.meshes.entrySet()) {
                ModelCacheCodecs.text(output, mesh.getKey());
                output.writeInt(mesh.getValue().size());
                for (var variant : mesh.getValue().entrySet()) {
                    output.writeInt(variant.getKey());
                    output.writeInt(variant.getValue().size());
                    for (var entry : variant.getValue()) ModelCacheCodecs.text(output, entry);
                }
            }
        }
    };
}
