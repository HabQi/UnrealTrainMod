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
import com.unrealtrainmod.resource.PackageAsset;
import com.unrealtrainmod.resource.ResourceIds;
import com.unrealtrainmod.client.texture.PbrDiscovery;
import com.unrealtrainmod.client.texture.PbrSource;
import com.unrealtrainmod.client.texture.PreparedTexture;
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
import net.minecraft.resources.ResourceLocation;

/** Reload-local pixel sharing. Only canonical images are owned and transferred for upload. */
final class TexturePool implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(TexturePool.class);
    record Entry(ResourceLocation id, NativeImage image, TextureAlpha alpha, PbrSource pbr) {}
    private record PixelKey(int width, int height, long hash) {}
    private record LightPair(ResourceLocation head, ResourceLocation tail) {}
    private record MergedLightPixels(NativeImage image, int constantMask) {}

    private final Map<PackageAsset, Entry> assets = new HashMap<>();
    private final Map<PixelKey, List<Entry>> pixels = new HashMap<>();
    private final Map<LightPair, Entry> lightPairs = new HashMap<>();
    private final Map<ResourceLocation, PreparedTexture> images = new LinkedHashMap<>();
    private final Set<ResourceLocation> uniformTextures = new HashSet<>();
    private final Map<ResourceLocation, Integer> lodColors = new HashMap<>();
    private final PbrDiscovery pbr = new PbrDiscovery();
    private final int maximumTextureSize = ClientConfig.MAX_PACKAGE_TEXTURE_SIZE.get();
    private int atlasPages;
    private final Set<ResourceLocation> flareTextures = new HashSet<>();
    private ResourceLocation defaultFlare;

    boolean isFullyOpaque(PackageAsset asset) throws IOException { return load(asset).alpha().isFullyOpaque(); }

    ResourceLocation missingBase() throws IOException {
        if (!images.containsKey(TextureLoader.MISSING)) {
            images.put(TextureLoader.MISSING, new PreparedTexture(TextureLoader.readMissing(), null, TextureLoader::readMissing));
        }
        return TextureLoader.MISSING;
    }

    Entry load(PackageAsset asset) throws IOException {
        var cached = assets.get(asset);
        if (cached != null) return cached;
        int maximum = maximumTextureSize;
        var image = TextureLoader.readBase(asset, maximum);
        boolean retained = false;
        try {
            var auxiliary = pbr.find(asset, image.getWidth(), image.getHeight());
            long hash = 0xcbf29ce484222325L;
            int firstPixel = image.getPixelRGBA(0, 0);
            int constantMask = TextureAlpha.pixelMask(firstPixel >>> 24);
            boolean uniform = true;
            for (int y = 0; y < image.getHeight(); y++) {
                for (int x = 0; x < image.getWidth(); x++) {
                    int pixel = image.getPixelRGBA(x, y);
                    hash = (hash ^ Integer.toUnsignedLong(pixel)) * 0x100000001b3L;
                    uniform &= pixel == firstPixel;
                    if (constantMask >= 0 && TextureAlpha.pixelMask(pixel >>> 24) != constantMask) constantMask = -1;
                }
            }
            var key = new PixelKey(image.getWidth(), image.getHeight(), hash);
            var candidates = pixels.computeIfAbsent(key, ignored -> new ArrayList<>());
            for (var candidate : candidates) {
                // PbrDiscovery interns file sources by their complete FileKey within this reload.
                if (auxiliary == candidate.pbr() && samePixels(image, candidate.image())) {
                    assets.put(asset, candidate);
                    return candidate;
                }
            }
            var entry = new Entry(TextureLoader.textureId(asset), image, new TextureAlpha(image, constantMask), auxiliary);
            images.put(entry.id(), new PreparedTexture(image, auxiliary,
                    packageSource(asset, maximum, key.width(), key.height())));
            retained = true;
            if (uniform && auxiliary == null) uniformTextures.add(entry.id());
            candidates.add(entry);
            assets.put(asset, entry);
            return entry;
        } finally {
            if (!retained) image.close();
        }
    }

    private static PreparedTexture.Source packageSource(PackageAsset asset, int maximum, int width, int height) {
        return () -> {
            var image = TextureLoader.readBase(asset, maximum);
            if (image.getWidth() == width && image.getHeight() == height) return image;
            image.close();
            throw new IOException("Texture dimensions changed during this resource generation: " + asset);
        };
    }

    ResourceLocation flare(PackageAsset asset) throws IOException {
        ResourceLocation id;
        if (asset != null) id = load(asset).id();
        else {
            if (defaultFlare == null) {
                defaultFlare = ResourceLocation.fromNamespaceAndPath(UnrealTrainMod.MODID, "textures/ir/default_flare");
                images.put(defaultFlare, new PreparedTexture(defaultFlareImage(), null, TexturePool::defaultFlareImage));
            }
            id = defaultFlare;
        }
        flareTextures.add(id);
        return id;
    }

    private static NativeImage defaultFlareImage() {
        var image = new NativeImage(64, 64, false);
        for (int y = 0; y < 64; y++) for (int x = 0; x < 64; x++) {
            double dx = (x + 0.5 - 32) / 32, dy = (y + 0.5 - 32) / 32;
            double radius = Math.sqrt(dx * dx + dy * dy);
            int alpha = (int)Math.round(255 * Math.pow(Math.max(0, 1 - radius), 3));
            image.setPixelRGBA(x, y, alpha << 24 | 0xffffff);
        }
        return image;
    }

    /** Build the dual-light surface once; the selected RGBA pixel is never blended with the other source. */
    Entry mergeLights(Entry head, Entry tail) {
        if (head == null) return tail;
        if (tail == null || head.id().equals(tail.id())) return head;
        var key = new LightPair(head.id(), tail.id());
        var cached = lightPairs.get(key);
        if (cached != null) return cached;
        var front = head.image(); var back = tail.image();
        int width = Math.max(front.getWidth(), back.getWidth());
        int height = Math.max(front.getHeight(), back.getHeight());
        // Only the PBR description needs the one-bit source selection after base-image preparation.
        var tailPixels = head.pbr() == null && tail.pbr() == null ? null
                : new BitSet(Math.multiplyExact(width, height));
        var merged = mergeLightPixels(front, back, tailPixels);
        var image = merged.image();
        boolean retained = false;
        try {
            var auxiliary = tailPixels == null ? null
                    : new PbrSource.LightMerge(width, height, head.pbr(), tail.pbr(), tailPixels);
            var id = ResourceLocation.fromNamespaceAndPath(UnrealTrainMod.MODID, "textures/vehicle_lights/"
                    + ResourceIds.hash("alpha_max_head_tie_v1\0" + head.id() + "\0" + tail.id()));
            var entry = new Entry(id, image, new TextureAlpha(image, merged.constantMask()), auxiliary);
            var frontSource = source(head.id());
            var backSource = source(tail.id());
            images.put(id, new PreparedTexture(image, auxiliary, () -> {
                try (var frontImage = frontSource.read(); var backImage = backSource.read()) {
                    return mergeLightPixels(frontImage, backImage, null).image();
                }
            }));
            retained = true;
            lightPairs.put(key, entry);
            return entry;
        } finally {
            if (!retained) image.close();
        }
    }

    private static MergedLightPixels mergeLightPixels(NativeImage front, NativeImage back, BitSet tailPixels) {
        int width = Math.max(front.getWidth(), back.getWidth());
        int height = Math.max(front.getHeight(), back.getHeight());
        var image = new NativeImage(width, height, false);
        try {
            int[] frontColumns = new int[width], backColumns = new int[width];
            for (int x = 0; x < width; x++) {
                frontColumns[x] = (int)((x + 0.5) * front.getWidth() / width);
                backColumns[x] = (int)((x + 0.5) * back.getWidth() / width);
            }
            int constantMask = TextureAlpha.pixelMask(Math.max(front.getPixelRGBA(0, 0) >>> 24,
                    back.getPixelRGBA(0, 0) >>> 24));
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
                    if (constantMask >= 0 && TextureAlpha.pixelMask(pixel >>> 24) != constantMask) constantMask = -1;
                }
            }
            return new MergedLightPixels(image, constantMask);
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

    NativeImage image(ResourceLocation id) { return images.get(id).image(); }
    PbrSource pbr(ResourceLocation id) { return images.get(id).pbr(); }
    PreparedTexture.Source source(ResourceLocation id) { return images.get(id).source(); }
    boolean canNormalizeUvs(ResourceLocation id) { return uniformTextures.contains(id); }

    /** Store only the opaque base tone, so late LOD requests can run after decoded pixels are released. */
    int opaqueLodColor(ResourceLocation id) {
        return lodColors.computeIfAbsent(id, texture -> {
            var prepared = images.get(texture);
            if (prepared.pbr() != null || texture.equals(TextureLoader.MISSING)) return 0;

            var image = prepared.image();
            long red = 0, green = 0, blue = 0;
            for (int y = 0; y < image.getHeight(); y++) {
                for (int x = 0; x < image.getWidth(); x++) {
                    int abgr = image.getPixelRGBA(x, y);
                    if ((abgr >>> 24) != 255) return 0;
                    red += abgr & 255;
                    green += (abgr >>> 8) & 255;
                    blue += (abgr >>> 16) & 255;
                }
            }
            long count = (long)image.getWidth() * image.getHeight();
            return 0xff000000 | (int)(red / count) << 16 | (int)(green / count) << 8 | (int)(blue / count);
        });
    }

    /** Takes ownership of a completed atlas page. */
    ResourceLocation addAtlas(NativeImage image, PbrSource auxiliary, PreparedTexture.Source source) {
        var id = ResourceLocation.fromNamespaceAndPath(UnrealTrainMod.MODID, "textures/vehicle_atlas/" + atlasPages++);
        images.put(id, new PreparedTexture(image, auxiliary, source));
        return id;
    }

    Map<ResourceLocation, PreparedTexture> takeImages(Collection<PreparedModel> models, Set<ResourceLocation> atlasSources) {
        int unique = pixels.values().stream().mapToInt(List::size).sum();
        long preparationPeakBytes = decodedPixels() * Integer.BYTES;
        var used = new HashSet<ResourceLocation>(flareTextures);
        for (var model : models) for (var batch : model.batches()) used.add(batch.texture());
        var iterator = images.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            // Include hidden-part batches too. Forced OPAQUE can still require an alpha-zero image.
            if (!used.contains(entry.getKey())) {
                var texture = entry.getValue();
                texture.close();
                if (atlasSources.contains(entry.getKey())) {
                    // Periodic LOD2 faces may bind the atlas source directly, on first use.
                    entry.setValue(new PreparedTexture(null, texture.pbr(), texture.source()));
                } else iterator.remove();
            }
        }
        long pixelCount = decodedPixels();
        pbr.log("vehicles");
        LOGGER.info("Prepared vehicle textures: {} assets -> {} unique source images; {} merged light textures; {} atlas pages; "
                        + "{} ready for registration, {} pixels ({} RGBA bytes), preparationPoolPeak={}B",
                assets.size(), unique, lightPairs.size(), atlasPages, images.size(), pixelCount, pixelCount * Integer.BYTES,
                preparationPeakBytes);
        var transferred = new LinkedHashMap<>(images);
        images.clear();
        return transferred;
    }

    private long decodedPixels() {
        return images.values().stream().map(PreparedTexture::image).filter(java.util.Objects::nonNull)
                .mapToLong(image -> (long)image.getWidth() * image.getHeight()).sum();
    }

    @Override
    public void close() {
        images.values().forEach(PreparedTexture::close);
        images.clear();
        uniformTextures.clear();
        lodColors.clear();
    }
}
