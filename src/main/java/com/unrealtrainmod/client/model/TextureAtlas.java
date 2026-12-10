/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.model;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.mojang.blaze3d.platform.NativeImage;
import com.unrealtrainmod.client.RenderCategory;
import com.unrealtrainmod.client.renderer.RenderBatch;
import com.unrealtrainmod.client.texture.PbrSource;
import com.unrealtrainmod.client.texture.PreparedTexture;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.resources.ResourceLocation;

/** Reload-wide atlas assembled from classified texture usages. */
final class TextureAtlas {
    private static final Logger LOGGER = LoggerFactory.getLogger(TextureAtlas.class);
    private static final int MAX_IMAGE_SIZE = 512, MAX_PAGE_SIZE = 2048;

    /** x/y point to the first content texel, after the one-texel repeating border. */
    record Region(ResourceLocation texture, int x, int y, int width, int height, int pageWidth, int pageHeight,
                  double offsetU, double offsetV, double uvScale) {
        float u(float u) {
            float normalized = (float)((u - offsetU) * uvScale);
            return (x + normalized * width) / pageWidth;
        }
        float v(float v) {
            float normalized = (float)((v - offsetV) * uvScale);
            return (y + normalized * height) / pageHeight;
        }
        float sourceU(float u) { return (float)((u * pageWidth - x) / width / uvScale + offsetU); }
        float sourceV(float v) { return (float)((v * pageHeight - y) / height / uvScale + offsetV); }
    }

    private record Tile(ResourceLocation texture, int width, int height, UvBounds uniformUvs) {}
    private record Placement(Tile tile, int x, int y) {}
    private record SourceTile(PreparedTexture.Source source, int x, int y) {}
    record Usage(boolean eligible, UvBounds uniformUvs) {
        static final Usage EXCLUDED = new Usage(false, null);
        static final Usage UNIT = new Usage(true, null);
    }

    /** One affine UV transform per shared image preserves triangle UV directions across every source. */
    static final class UvBounds {
        double minU = Double.POSITIVE_INFINITY, minV = Double.POSITIVE_INFINITY;
        double maxU = Double.NEGATIVE_INFINITY, maxV = Double.NEGATIVE_INFINITY;

        void include(RenderBatch batch) {
            int[] indices = batch.mesh().indices();
            float[] vertices = batch.mesh().vertices();
            for (int i = batch.firstIndex(); i < batch.firstIndex() + batch.indexCount(); i++) {
                int vertex = indices[i] * 8;
                float u = vertices[vertex + 3], v = vertices[vertex + 4];
                minU = Math.min(minU, u); maxU = Math.max(maxU, u);
                minV = Math.min(minV, v); maxV = Math.max(maxV, v);
            }
        }

        void include(UvBounds other) {
            minU = Math.min(minU, other.minU); maxU = Math.max(maxU, other.maxU);
            minV = Math.min(minV, other.minV); maxV = Math.max(maxV, other.maxV);
        }

        boolean unit() { return minU >= 0 && maxU <= 1 && minV >= 0 && maxV <= 1; }
        double scale() { return 1 / Math.max(1, Math.max(maxU - minU, maxV - minV)); }
    }

    private final Map<ResourceLocation, TexturePool.Entry> candidates = new HashMap<>();
    private final Map<ResourceLocation, UvBounds> uniformUvs = new HashMap<>();
    private final HashSet<ResourceLocation> excluded = new HashSet<>();

    static Map<ResourceLocation, Usage> summarize(List<ModelPart> parts, TexturePool textures) {
        var usages = new LinkedHashMap<ResourceLocation, Usage>();
        for (var part : parts) for (var batch : part.batches()) {
            var id = batch.texture();
            if (id.equals(TextureLoader.WHITE) || usages.get(id) == Usage.EXCLUDED) continue;
            var entry = textures.entry(id);
            if (batch.category() != RenderCategory.CUTOUT || entry.width() > MAX_IMAGE_SIZE || entry.height() > MAX_IMAGE_SIZE) {
                usages.put(id, Usage.EXCLUDED);
            } else if (entry.uniform()) {
                usages.computeIfAbsent(id, ignored -> new Usage(true, new UvBounds())).uniformUvs.include(batch);
            } else {
                usages.put(id, unitUvs(batch) ? Usage.UNIT : Usage.EXCLUDED);
            }
        }
        return usages;
    }

    void include(TexturePool.Entry entry, Usage usage) {
        var id = entry.id();
        if (excluded.contains(id)) return;
        if (!usage.eligible) {
            candidates.remove(id);
            uniformUvs.remove(id);
            excluded.add(id);
        } else {
            candidates.putIfAbsent(id, entry);
            if (usage.uniformUvs != null) {
                uniformUvs.computeIfAbsent(id, ignored -> new UvBounds()).include(usage.uniformUvs);
            }
        }
    }

    Map<ResourceLocation, Region> build(TexturePool textures, int maxTextureSize) {
        var tiles = new ArrayList<Tile>();
        candidates.forEach((id, entry) -> tiles.add(new Tile(id, entry.width(), entry.height(), uniformUvs.get(id))));
        tiles.sort(Comparator.<Tile>comparingInt(tile -> -tile.height())
                .thenComparingInt(tile -> -tile.width()).thenComparing(tile -> tile.texture().toString()));
        var regions = new HashMap<ResourceLocation, Region>();
        int maximum = maxTextureSize == 0 ? MAX_PAGE_SIZE : Math.min(MAX_PAGE_SIZE, maxTextureSize);
        var page = new Page(maximum);
        int pages = 0;
        for (var tile : tiles) {
            if (!page.add(tile)) {
                if (page.emit(textures, regions)) pages++;
                page = new Page(maximum);
                page.add(tile);
            }
        }
        if (page.emit(textures, regions)) pages++;
        int uniformPacked = 0, normalizedUvs = 0;
        for (var tile : tiles) if (tile.uniformUvs() != null && regions.containsKey(tile.texture())) {
            uniformPacked++;
            if (!tile.uniformUvs().unit()) normalizedUvs++;
        }
        LOGGER.info("Vehicle texture atlases: {} eligible textures, {} packed textures, {} pages; "
                        + "uniformPacked={} normalizedUvTextures={}",
                tiles.size(), regions.size(), pages, uniformPacked, normalizedUvs);
        return Map.copyOf(regions);
    }

    private static boolean unitUvs(RenderBatch batch) {
        int[] indices = batch.mesh().indices();
        float[] vertices = batch.mesh().vertices();
        for (int i = batch.firstIndex(); i < batch.firstIndex() + batch.indexCount(); i++) {
            int vertex = indices[i] * 8;
            float u = vertices[vertex + 3], v = vertices[vertex + 4];
            if (!(u >= 0 && u <= 1 && v >= 0 && v <= 1)) return false;
        }
        return true;
    }

    private static void copyTile(NativeImage atlas, NativeImage image, int x, int y) {
        int w = image.getWidth(), h = image.getHeight();
        // Repeat, rather than clamp, so UV=1 samples the authored first texel too.
        for (int row = -1; row <= h; row++) {
            int sourceY = (row + h) % h;
            for (int column = -1; column <= w; column++) {
                int sourceX = (column + w) % w;
                atlas.setPixelRGBA(x + column + 1, y + row + 1, image.getPixelRGBA(sourceX, sourceY));
            }
        }
    }

    private static NativeImage rebuild(int width, int height, List<SourceTile> tiles) throws IOException {
        var atlas = new NativeImage(width, height, true);
        try {
            for (var tile : tiles) {
                try (var image = tile.source().read()) {
                    copyTile(atlas, image, tile.x(), tile.y());
                }
            }
            return atlas;
        } catch (IOException | RuntimeException | Error exception) {
            atlas.close();
            throw exception;
        }
    }

    private static final class Page {
        private final List<Placement> placements = new ArrayList<>();
        private final int maximum;
        private int x, y, rowHeight, width, height;

        Page(int maximum) { this.maximum = maximum; }

        private boolean add(Tile tile) {
            int tileWidth = tile.width() + 2, tileHeight = tile.height() + 2;
            if (tileWidth > maximum || tileHeight > maximum) return false;
            if (x + tileWidth > maximum) {
                x = 0;
                y += rowHeight;
                rowHeight = 0;
            }
            if (y + tileHeight > maximum) return false;
            placements.add(new Placement(tile, x, y));
            x += tileWidth;
            rowHeight = Math.max(rowHeight, tileHeight);
            width = Math.max(width, x);
            height = Math.max(height, y + tileHeight);
            return true;
        }

        private boolean emit(TexturePool textures, Map<ResourceLocation, Region> regions) {
            if (placements.size() < 2) return false;
            var atlas = textures.warmAtlas(width, height);
            boolean transferred = false;
            try {
                var sourceTiles = new ArrayList<SourceTile>(placements.size());
                var auxiliary = new ArrayList<PbrSource.Tile>();
                for (var placement : placements) {
                    var tile = placement.tile();
                    sourceTiles.add(new SourceTile(textures.source(tile.texture()), placement.x(), placement.y()));
                    var source = textures.pbr(tile.texture());
                    if (source != null) auxiliary.add(new PbrSource.Tile(source, placement.x() + 1, placement.y() + 1));
                }
                if (atlas != null) {
                    try {
                        for (var placement : placements) try (var pixels = textures.pixels(placement.tile().texture())) {
                            copyTile(atlas, pixels.image(), placement.x(), placement.y());
                        }
                    } catch (IOException exception) {
                        LOGGER.warn("Cannot warm vehicle texture atlas; it will be loaded on demand", exception);
                        textures.discardAtlas(atlas);
                        atlas = null;
                    }
                }
                int pageWidth = width, pageHeight = height;
                var tiles = List.copyOf(sourceTiles);
                var id = textures.addAtlas(atlas, auxiliary.isEmpty() ? null : new PbrSource.Atlas(width, height, auxiliary),
                        () -> rebuild(pageWidth, pageHeight, tiles));
                transferred = true;
                for (var placement : placements) {
                    var tile = placement.tile();
                    var uvs = tile.uniformUvs();
                    boolean normalize = uvs != null && !uvs.unit();
                    @SuppressWarnings("null") // normalize requires a UV range.
                    var region = new Region(id, placement.x() + 1, placement.y() + 1,
                            tile.width(), tile.height(), width, height,
                            normalize ? uvs.minU : 0, normalize ? uvs.minV : 0, normalize ? uvs.scale() : 1);
                    regions.put(tile.texture(), region);
                }
                LOGGER.info("Vehicle texture atlas {}: {}x{}, {} source images, {} RGBA bytes",
                        id, width, height, placements.size(), (long)width * height * Integer.BYTES);
                return true;
            } finally {
                if (!transferred && atlas != null) textures.discardAtlas(atlas);
            }
        }
    }
}
