/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.model;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.mojang.blaze3d.platform.NativeImage;
import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.client.ClientConfig;
import com.unrealtrainmod.model.ModelSource;
import com.unrealtrainmod.model.ModelTexture;
import com.unrealtrainmod.resource.PackageAsset;
import com.unrealtrainmod.resource.ResourceIds;
import com.unrealtrainmod.resource.cache.ModelCache;
import com.unrealtrainmod.resource.cache.VehicleAnalysis;
import com.unrealtrainmod.client.texture.PbrDiscovery;
import com.unrealtrainmod.client.texture.PbrSource;
import com.unrealtrainmod.client.texture.PreparedTexture;
import com.unrealtrainmod.client.texture.TextureSizing;
import java.io.IOException;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.DoubleUnaryOperator;
import net.minecraft.resources.ResourceLocation;

/** Metadata survives the reload; decoded pixels and alpha tables have bounded working caches. */
final class TexturePool implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(TexturePool.class);
    private static final long WORKING_BYTES = 64L << 20;
    private static final ResourceLocation DEFAULT_FLARE = ResourceLocation.fromNamespaceAndPath(
            UnrealTrainMod.MODID, "textures/ir/default_flare");
    private static final int[] FLARE_WEIGHTS = {1, 4, 6, 4, 1};
    record Entry(ResourceLocation id, int width, int height, int alphaMask, int opaqueColor,
                 boolean uniform, PbrSource pbr) {}
    private record PixelKey(int width, int height, long hash, PackageAsset slot) {}
    private record Candidate(Entry entry, String equivalence) {}
    private record LightPair(ResourceLocation head, ResourceLocation tail) {}
    private record AlphaKey(Entry texture, Entry backing, boolean emissive) {
        long tableBytes() { return TextureAlpha.tableBytes(texture.width(), texture.height(), emissive); }
    }

    private final Map<PackageAsset, Entry> assets = new HashMap<>();
    private final Map<PixelKey, List<Candidate>> fingerprints = new HashMap<>();
    private final Map<LightPair, Entry> lightPairs = new HashMap<>();
    private final Map<ResourceLocation, Entry> entries = new HashMap<>();
    private final Map<ResourceLocation, PreparedTexture> images = new LinkedHashMap<>();
    private final Map<ResourceLocation, NativeImage> rgba = new LinkedHashMap<>();
    private final LinkedHashMap<AlphaKey, TextureAlpha> alphas = new LinkedHashMap<>(16, .75f, true);
    private final PbrDiscovery pbr;
    final VehicleAnalysis analysis;
    boolean incomplete;
    private final int maximumTextureSize;
    private final long warmLimit = (long)Math.min(32, ClientConfig.VEHICLE_TEXTURE_PIXELS_MIB.get()) << 20;
    private long cachedRgbaBytes, liveRgbaBytes, peakRgbaBytes, alphaBytes, peakAlphaBytes, warmBytes;
    private int atlasPages;
    private final Set<ResourceLocation> flareTextures = new HashSet<>();
    private final Set<PackageAsset> liverySlots = new HashSet<>();
    private final Set<ResourceLocation> liveryTextures = new HashSet<>();
    private final Map<ModelSource, Map<String, VehicleLivery.Definition>> liveries = new HashMap<>();

    TexturePool(int maximumTextureSize, ModelCache cache) {
        this.maximumTextureSize = maximumTextureSize;
        pbr = new PbrDiscovery(cache.packages());
        analysis = new VehicleAnalysis(cache, maximumTextureSize);
    }

    // Two identical (often transparent) default images may have different replacements.
    void reserveLiverySlots(Set<PackageAsset> slots) { liverySlots.addAll(slots); }

    Map<ModelSource, Map<String, VehicleLivery.Definition>> liveries() { return Map.copyOf(liveries); }

    void excludeLiverySlots(TextureAtlas atlas) {
        for (var asset : liverySlots) {
            var entry = assets.get(asset);
            if (entry != null) atlas.include(entry, TextureAtlas.Usage.EXCLUDED);
        }
    }

    Map<ResourceLocation, Set<Entry>> prepareLiveries(ModelSource source, Collection<ModelTexture> bindings)
            throws IOException {
        if (source.variants().isEmpty()) return Map.of();
        var used = new HashSet<PackageAsset>();
        for (var binding : bindings) used.add(binding.asset());
        var choices = new LinkedHashMap<String, VehicleLivery.Definition>();
        var alternatives = new HashMap<ResourceLocation, Set<Entry>>();
        for (var variant : source.variants()) {
            var replacements = new HashMap<ResourceLocation, ResourceLocation>();
            for (var pair : variant.replacements().entrySet()) {
                if (!used.contains(pair.getKey())) continue;
                var base = load(pair.getKey());
                Entry replacement;
                try {
                    replacement = load(pair.getValue());
                } catch (IOException | RuntimeException exception) {
                    incomplete = true;
                    LOGGER.warn("IR livery {}: cannot read {}; keeping base texture: {}", variant.key(),
                            pair.getValue(), exception.getMessage());
                    continue;
                }
                replacements.put(base.id(), replacement.id());
                liveryTextures.add(replacement.id());
                alternatives.computeIfAbsent(base.id(), ignored -> new HashSet<>()).add(replacement);
            }
            if (!replacements.isEmpty()) choices.put(variant.key(), new VehicleLivery.Definition(replacements));
        }
        liveries.put(source, Map.copyOf(choices));
        return alternatives;
    }

    ResourceLocation missingBase() throws IOException {
        if (!images.containsKey(TextureLoader.MISSING)) {
            var image = acquire(TextureLoader.readMissing());
            try {
                register(TextureLoader.MISSING, null, TextureLoader::readMissing, scan(image, false), false);
            } finally { recycle(TextureLoader.MISSING, image); }
        }
        return TextureLoader.MISSING;
    }

    Entry load(PackageAsset asset) throws IOException {
        var cached = assets.get(asset);
        if (cached != null) return cached;
        var info = analysis.pixels(asset);
        NativeImage image = null;
        ResourceLocation owner = null;
        try {
            PbrSource auxiliary;
            if (info == null) {
                var original = TextureLoader.read(asset);
                int w = original.getWidth(), h = original.getHeight();
                image = acquire(TextureSizing.limit(original, maximumTextureSize));
                auxiliary = pbr.find(asset, image.getWidth(), image.getHeight());
                info = scan(image, auxiliary == null, w, h, analysis.identity(asset, w, h));
            } else {
                auxiliary = pbr.find(asset, info.width(), info.height());
            }
            int width = info.width(), height = info.height();
            boolean slot = liverySlots.contains(asset);
            var key = new PixelKey(width, height, info.hash(), slot ? asset : null);
            var candidates = fingerprints.computeIfAbsent(key, ignored -> new ArrayList<>());
            for (var match : candidates) {
                var candidate = match.entry();
                if (auxiliary != candidate.pbr()) continue;
                // Only a previous complete comparison (or the same package entry) proves equality.
                if (!info.equivalence().isEmpty() && info.equivalence().equals(match.equivalence())) {
                    analysis.reusedAlias();
                } else {
                    if (image == null) image = acquire(TextureLoader.readBase(asset, maximumTextureSize));
                    try (var comparison = pixels(candidate.id())) {
                        if (!samePixels(image, comparison.image())) continue;
                    }
                    if (!match.equivalence().isEmpty()) info = info.verifiedAs(match.equivalence());
                }
                analysis.remember(asset, info);
                assets.put(asset, candidate);
                return candidate;
            }
            var id = TextureLoader.textureId(asset);
            var entry = register(id, auxiliary,
                    TextureLoader.source(asset, maximumTextureSize, width, height), info, auxiliary == null && !slot);
            owner = id;
            analysis.remember(asset, info);
            candidates.add(new Candidate(entry, info.equivalence()));
            assets.put(asset, entry);
            return entry;
        } finally {
            if (image != null) {
                if (owner == null) release(image);
                else recycle(owner, image);
            }
        }
    }

    private static VehicleAnalysis.Pixels scan(NativeImage image, boolean sampleColor) {
        return scan(image, sampleColor, image.getWidth(), image.getHeight(), "");
    }

    private static VehicleAnalysis.Pixels scan(NativeImage image, boolean sampleColor,
                                               int originalWidth, int originalHeight, String identity) {
        long hash = 0xcbf29ce484222325L, red = 0, green = 0, blue = 0;
        int firstPixel = image.getPixelRGBA(0, 0);
        int mask = TextureAlpha.pixelMask(firstPixel >>> 24);
        boolean uniform = true;
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                int pixel = image.getPixelRGBA(x, y);
                hash = (hash ^ Integer.toUnsignedLong(pixel)) * 0x100000001b3L;
                uniform &= pixel == firstPixel;
                if (mask >= 0 && TextureAlpha.pixelMask(pixel >>> 24) != mask) mask = -1;
                if (sampleColor && mask == TextureAlpha.OPAQUE) {
                    red += pixel & 255;
                    green += (pixel >>> 8) & 255;
                    blue += (pixel >>> 16) & 255;
                }
            }
        }
        long count = (long)image.getWidth() * image.getHeight();
        int color = sampleColor && mask == TextureAlpha.OPAQUE
                ? 0xff000000 | (int)(red / count) << 16 | (int)(green / count) << 8 | (int)(blue / count) : 0;
        return new VehicleAnalysis.Pixels(originalWidth, originalHeight, image.getWidth(), image.getHeight(),
                hash, mask, color, uniform, identity);
    }

    private Entry register(ResourceLocation id, PbrSource auxiliary,
                           PreparedTexture.Source source, VehicleAnalysis.Pixels info, boolean normalizeUvs) {
        var entry = new Entry(id, info.width(), info.height(), info.alphaMask(),
                info.opaqueColor(), normalizeUvs && info.uniform(), auxiliary);
        entries.put(id, entry);
        images.put(id, new PreparedTexture(null, auxiliary, source));
        return entry;
    }

    TextureAlpha alpha(Entry entry) throws IOException {
        return alpha(entry, false);
    }

    TextureAlpha alpha(Entry entry, boolean emissive) throws IOException {
        if (entry.alphaMask() >= 0) return new TextureAlpha(entry.alphaMask());
        return alpha(new AlphaKey(entry, null, emissive));
    }

    TextureAlpha lightBacking(Entry backing, Entry light) throws IOException {
        if (backing == light || backing.width() != light.width() || backing.height() != light.height()) return null;
        return alpha(new AlphaKey(light, backing, true));
    }

    private TextureAlpha alpha(AlphaKey key) throws IOException {
        var cached = alphas.get(key);
        if (cached != null) return cached;
        long size = key.tableBytes();
        if (size <= WORKING_BYTES) {
            var oldest = alphas.entrySet().iterator();
            while (alphaBytes + size > WORKING_BYTES && oldest.hasNext()) {
                alphaBytes -= oldest.next().getKey().tableBytes();
                oldest.remove();
            }
        }
        try (var pixels = pixels(key.texture().id());
             var backing = key.backing() == null ? null : pixels(key.backing().id())) {
            var result = new TextureAlpha(pixels.image(), backing == null ? null : backing.image(), key.emissive());
            peakAlphaBytes = Math.max(peakAlphaBytes, alphaBytes + size);
            if (size <= WORKING_BYTES) {
                alphas.put(key, result);
                alphaBytes += size;
            }
            return result;
        }
    }

    final class Pixels implements AutoCloseable {
        private final ResourceLocation id;
        private final NativeImage image;
        private Pixels(ResourceLocation id, NativeImage image) { this.id = id; this.image = image; }
        NativeImage image() { return image; }
        @Override public void close() { recycle(id, image); }
    }

    Pixels pixels(ResourceLocation id) throws IOException {
        var image = rgba.remove(id);
        if (image == null) image = acquire(source(id).read());
        else cachedRgbaBytes -= PreparedTexture.bytes(image);
        return new Pixels(id, image);
    }

    private NativeImage acquire(NativeImage image) {
        liveRgbaBytes += PreparedTexture.bytes(image);
        peakRgbaBytes = Math.max(peakRgbaBytes, liveRgbaBytes);
        return image;
    }

    private void release(NativeImage image) {
        liveRgbaBytes -= PreparedTexture.bytes(image);
        image.close();
    }

    private void recycle(ResourceLocation id, NativeImage image) {
        long size = PreparedTexture.bytes(image);
        if (size > WORKING_BYTES) {
            release(image);
            return;
        }
        var old = rgba.put(id, image);
        if (old != null) {
            cachedRgbaBytes -= PreparedTexture.bytes(old);
            release(old);
        }
        cachedRgbaBytes += size;
        var oldest = rgba.values().iterator();
        while (cachedRgbaBytes > WORKING_BYTES) {
            var evicted = oldest.next();
            cachedRgbaBytes -= PreparedTexture.bytes(evicted);
            oldest.remove();
            release(evicted);
        }
    }

    void registerRtmFlare() {
        flareTextures.add(TextureLoader.RTM_FLARE);
        images.put(TextureLoader.RTM_FLARE, new PreparedTexture(null, null,
                () -> radialFlare(128, t -> t * t * (3 - 2 * t))));
    }

    ResourceLocation flare(PackageAsset asset) throws IOException {
        if (asset == null) {
            if (flareTextures.add(DEFAULT_FLARE))
                images.put(DEFAULT_FLARE, new PreparedTexture(null, null, () -> radialFlare(64, t -> t * t * t)));
            return DEFAULT_FLARE;
        }
        // A package may also bind this image to a regular mesh. Only the flare gets filtered pixels.
        var base = load(asset).id();
        var id = base.withSuffix("_ir_flare");
        if (flareTextures.add(id)) {
            var original = source(base);
            images.put(id, new PreparedTexture(null, null, () -> smoothFlare(original.read())));
        }
        return id;
    }

    /** Filter the freshly decoded copy in place, with one scratch line for both separable passes. */
    private static NativeImage smoothFlare(NativeImage image) {
        int width = image.getWidth(), height = image.getHeight();
        if (Math.min(width, height) < FLARE_WEIGHTS.length) return image;
        try {
            int[] line = new int[Math.max(width, height)];
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) line[x] = image.getPixelRGBA(x, y);
                for (int x = 0; x < width; x++) image.setPixelRGBA(x, y, flarePixel(line, x, width));
            }
            for (int x = 0; x < width; x++) {
                for (int y = 0; y < height; y++) line[y] = image.getPixelRGBA(x, y);
                for (int y = 0; y < height; y++) image.setPixelRGBA(x, y, flarePixel(line, y, height));
            }
            return image;
        } catch (RuntimeException | Error exception) {
            image.close();
            throw exception;
        }
    }

    private static int flarePixel(int[] line, int index, int length) {
        int pixel = line[index], alpha = pixel >>> 24;
        // Full smoothing below 25% opacity, tapering to zero at 75% to preserve the bright core.
        if (alpha >= 192) return pixel;
        int sum = 0, red = 0, green = 0, blue = 0;
        for (int i = 0; i < FLARE_WEIGHTS.length; i++) {
            int sample = line[Math.clamp(index + i - 2, 0, length - 1)];
            int weight = (sample >>> 24) * FLARE_WEIGHTS[i];
            sum += weight;
            if (alpha == 0) {
                red += (sample & 255) * weight;
                green += ((sample >>> 8) & 255) * weight;
                blue += ((sample >>> 16) & 255) * weight;
            }
        }
        if (sum == 0) return pixel;
        // Extend visible colour into transparent texels so linear sampling does not pick up black.
        int rgb = alpha == 0 ? (blue / sum << 16) | (green / sum << 8) | (red / sum) : pixel & 0xffffff;
        float blend = Math.min(1f, (192 - alpha) / 128f);
        return (Math.round(alpha + (sum / 16f - alpha) * blend) << 24) | rgb;
    }

    private static NativeImage radialFlare(int size, DoubleUnaryOperator falloff) {
        var image = new NativeImage(size, size, false);
        double half = size * 0.5;
        for (int y = 0; y < size; y++) for (int x = 0; x < size; x++) {
            double dx = (x + 0.5 - half) / half, dy = (y + 0.5 - half) / half;
            double radius = Math.sqrt(dx * dx + dy * dy);
            int alpha = (int)Math.round(255 * falloff.applyAsDouble(Math.max(0, 1 - radius)));
            image.setPixelRGBA(x, y, alpha << 24 | 0xffffff);
        }
        return image;
    }

    /** Build the dual-light surface once for classification and keep its pixel reconstruction recipe. */
    Entry mergeLights(Entry head, Entry tail) throws IOException {
        if (head == null) return tail;
        if (tail == null || head.id().equals(tail.id())) return head;
        var key = new LightPair(head.id(), tail.id());
        var cached = lightPairs.get(key);
        if (cached != null) return cached;
        int width = Math.max(head.width(), tail.width()), height = Math.max(head.height(), tail.height());
        var tailPixels = head.pbr() == null && tail.pbr() == null ? null
                : new BitSet(Math.multiplyExact(width, height));
        try (var front = pixels(head.id()); var back = pixels(tail.id())) {
            var image = acquire(mergeLightPixels(front.image(), back.image(), tailPixels));
            ResourceLocation owner = null;
            try {
                var auxiliary = tailPixels == null ? null
                        : new PbrSource.LightMerge(width, height, head.pbr(), tail.pbr(), tailPixels);
                var id = ResourceLocation.fromNamespaceAndPath(UnrealTrainMod.MODID, "textures/vehicle_lights/"
                        + ResourceIds.hash("alpha_max_head_tie_v1\0" + head.id() + "\0" + tail.id()));
                var frontSource = source(head.id());
                var backSource = source(tail.id());
                var entry = register(id, auxiliary, () -> {
                    try (var frontImage = frontSource.read(); var backImage = backSource.read()) {
                        return mergeLightPixels(frontImage, backImage, null);
                    }
                }, scan(image, auxiliary == null), false);
                owner = id;
                lightPairs.put(key, entry);
                return entry;
            } finally {
                if (owner == null) release(image);
                else recycle(owner, image);
            }
        }
    }

    private static NativeImage mergeLightPixels(NativeImage front, NativeImage back, BitSet tailPixels) {
        int width = Math.max(front.getWidth(), back.getWidth());
        int height = Math.max(front.getHeight(), back.getHeight());
        var image = new NativeImage(width, height, false);
        try {
            int[] frontColumns = new int[width], backColumns = new int[width];
            for (int x = 0; x < width; x++) {
                frontColumns[x] = (int)((x + 0.5) * front.getWidth() / width);
                backColumns[x] = (int)((x + 0.5) * back.getWidth() / width);
            }
            for (int y = 0; y < height; y++) {
                int frontRow = (int)((y + 0.5) * front.getHeight() / height);
                int backRow = (int)((y + 0.5) * back.getHeight() / height);
                int offset = y * width;
                for (int x = 0; x < width; x++) {
                    int frontPixel = front.getPixelRGBA(frontColumns[x], frontRow);
                    int backPixel = back.getPixelRGBA(backColumns[x], backRow);
                    boolean useTail = (backPixel >>> 24) > (frontPixel >>> 24);
                    int pixel = useTail ? backPixel : frontPixel;
                    if ((pixel >>> 24) == 0) pixel = 0;
                    image.setPixelRGBA(x, y, pixel);
                    if (useTail && tailPixels != null) tailPixels.set(offset + x);
                }
            }
            return image;
        } catch (RuntimeException | Error exception) {
            image.close();
            throw exception;
        }
    }

    private static boolean samePixels(NativeImage first, NativeImage second) {
        // Width and height already matched through PixelKey; a hash alone never proves equality.
        for (int y = 0; y < first.getHeight(); y++) {
            for (int x = 0; x < first.getWidth(); x++) {
                if (first.getPixelRGBA(x, y) != second.getPixelRGBA(x, y)) return false;
            }
        }
        return true;
    }

    Entry entry(ResourceLocation id) { return entries.get(id); }
    PbrSource pbr(ResourceLocation id) { return images.get(id).pbr(); }
    PreparedTexture.Source source(ResourceLocation id) { return images.get(id).source(); }
    boolean canNormalizeUvs(ResourceLocation id) { return entry(id).uniform(); }
    int opaqueLodColor(ResourceLocation id) { return entry(id).opaqueColor(); }

    NativeImage warmAtlas(int width, int height) {
        return warmBytes + (long)width * height * Integer.BYTES <= warmLimit
                ? acquire(new NativeImage(width, height, true)) : null;
    }

    void discardAtlas(NativeImage image) { release(image); }

    /** Takes ownership of optional warm pixels and records how to rebuild the page on demand. */
    ResourceLocation addAtlas(NativeImage image, PbrSource auxiliary, PreparedTexture.Source source) {
        var id = ResourceLocation.fromNamespaceAndPath(UnrealTrainMod.MODID, "textures/vehicle_atlas/" + atlasPages++);
        images.put(id, new PreparedTexture(image, auxiliary, source));
        if (image != null) warmBytes += PreparedTexture.bytes(image);
        return id;
    }

    Map<ResourceLocation, PreparedTexture> usedImages(Collection<PreparedModel> models, Set<ResourceLocation> atlasSources) {
        int unique = fingerprints.values().stream().mapToInt(List::size).sum();
        var used = new HashSet<ResourceLocation>(flareTextures);
        used.addAll(liveryTextures);
        used.addAll(atlasSources); // Periodic LOD2 faces may bind the atlas source directly.
        for (var model : models) for (var batch : model.batches()) used.add(batch.texture());
        var iterator = images.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            // Include hidden-part batches too. Forced OPAQUE can still require an alpha-zero image.
            if (!used.contains(entry.getKey())) {
                var image = entry.getValue().image();
                if (image != null) {
                    warmBytes -= PreparedTexture.bytes(image);
                    release(image);
                }
                iterator.remove();
            }
        }
        pbr.log("vehicles");
        LOGGER.info("Prepared vehicle textures: {} assets -> {} unique source images; {} merged light textures; {} atlas pages; "
                        + "{} ready for registration, preparationPoolPeak={}B alphaTablePeak={}B startupRetained={}B",
                assets.size(), unique, lightPairs.size(), atlasPages, images.size(), peakRgbaBytes, peakAlphaBytes, warmBytes);
        return images;
    }

    Map<ResourceLocation, PreparedTexture> takeImages() {
        var transferred = new LinkedHashMap<>(images);
        images.clear();
        return transferred;
    }

    @Override
    public void close() {
        images.values().forEach(PreparedTexture::close);
        images.clear();
        rgba.values().forEach(NativeImage::close);
        rgba.clear();
        alphas.clear();
        analysis.close();
    }
}
