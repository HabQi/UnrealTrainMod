/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.texture;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.platform.TextureUtil;
import com.mojang.blaze3d.systems.RenderSystem;
import com.unrealtrainmod.client.GpuResidency;
import com.unrealtrainmod.client.GpuResidency.TextureGroup;
import com.unrealtrainmod.client.ModelPreparation;
import com.unrealtrainmod.client.ModelUploads;
import com.unrealtrainmod.client.compat.iris.IrisPbrBridge;
import com.unrealtrainmod.client.model.TextureLoader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManager;
import org.lwjgl.opengl.GL11;
import org.slf4j.LoggerFactory;

/** Owns a GPU texture independently of its decoded pixels. Alpha variants share auxiliary channels. */
public final class MaterialTexture extends AbstractTexture {
    private static final Set<MaterialTexture> OWNED = Collections.newSetFromMap(new IdentityHashMap<>());
    private record Decoded(NativeImage image, long nanos) {}
    private final PbrMaterial material;
    private final PreparedTexture.Source source;
    private final TexturePixelCache pixelCache;
    private final TextureGroup group;
    private NativeImage pixels;
    private ModelPreparation.Ticket<Decoded> decode;
    private long pixelsUsedFrame = Long.MIN_VALUE;
    private boolean uploaded;
    private int width, height;

    /** Base RGBA8 storage only. Reading statistics must never request pixels or allocate texture storage. */
    public record ArrayShape(int width, int height, boolean blur) {}
    public static ArrayShape arrayShape(ResourceLocation id) {
        var texture = Minecraft.getInstance().getTextureManager().getTexture(id, null);
        return texture instanceof MaterialTexture material && material.uploaded
                ? new ArrayShape(material.width, material.height, material.blur) : null;
    }
    private boolean pending, uploadFailed, restoreFailed;
    private int uploadRow, generation;
    private int readers;
    private boolean previewOnly;
    private ModelUploads.Task previewTask;
    private long previewFrame;
    private GpuResidency.Reservation reservation;

    private void allocate(int texture) {
        width = pixels.getWidth();
        height = pixels.getHeight();
        reservation = new GpuResidency.Reservation((long)width * height * 4, false);
        TextureUtil.prepareImage(texture, width, height);
    }

    private void publishStorage() {
        reservation.close();
        reservation = null;
        previewTask = null;
        GpuResidency.uploadedTexture(this, group, (long)width * height * 4, this::releaseId, previewOnly);
    }

    public MaterialTexture(PreparedTexture prepared) {
        this(prepared, TexturePixelCache.VEHICLE);
    }

    public static MaterialTexture rail(PreparedTexture prepared) {
        return new MaterialTexture(prepared, TexturePixelCache.RAIL);
    }

    private MaterialTexture(PreparedTexture prepared, TexturePixelCache pixelCache) {
        this(prepared.image(), prepared.pbr() == null ? null : new PbrMaterial(prepared.pbr()),
                prepared.source(), pixelCache, TextureGroup.ORIGINAL);
    }

    public MaterialTexture(NativeImage pixels) { this(pixels, null, null, TexturePixelCache.VEHICLE, TextureGroup.ORIGINAL); }

    private MaterialTexture(NativeImage pixels, PbrMaterial material, PreparedTexture.Source source,
                            TexturePixelCache pixelCache, TextureGroup group) {
        this.group = group;
        this.material = material;
        this.source = source;
        this.pixelCache = pixelCache;
        OWNED.add(this);
        if (material != null) material.retain();
        if (pixels != null) installPixels(pixels);
    }

    public final class Pixels implements AutoCloseable {
        public NativeImage image() { return pixels; }
        @Override public void close() {
            readers--;
            if (readers == 0 && !OWNED.contains(MaterialTexture.this)) releasePixels();
        }
    }
    public Pixels retainPixels() {
        if (!requestPixels()) return null;
        readers++;
        return new Pixels();
    }

    long pixelBytes() { return PreparedTexture.bytes(pixels); }
    boolean pixelsIdle() { return readers == 0 && !pending && pixelsUsedFrame < ModelUploads.frame() - 1; }

    void discardPixels() {
        pixels.close();
        pixels = null;
    }

    private void releasePixels() {
        if (pixels == null) return;
        pixelCache.released(this);
        discardPixels();
    }

    private void installPixels(NativeImage image) {
        pixels = image;
        if (source != null) pixelCache.loaded(this, pixelBytes());
    }

    private void usePixels() {
        if (source == null) return;
        if (pixelsUsedFrame != ModelUploads.frame()) {
            pixelsUsedFrame = ModelUploads.frame();
            pixelCache.used(this);
        }
    }

    private boolean requestPixels() {
        if (pixels != null) {
            usePixels();
            return true;
        }
        if (decode == null) {
            decode = ModelPreparation.texture(() -> decode(source),
                    value -> PreparedTexture.bytes(value.image()), value -> value.image().close());
            if (decode != null) decode.whenReady(this::publishPixels);
        }
        return false;
    }

    private static NativeImage readPixels(PreparedTexture.Source source) {
        try { return source.read(); }
        catch (IOException exception) { throw new UncheckedIOException(exception); }
    }

    private static Decoded decode(PreparedTexture.Source source) {
        long start = System.nanoTime();
        var image = readPixels(source);
        return new Decoded(image, System.nanoTime() - start);
    }

    private void restorePixels(Supplier<Decoded> read) {
        NativeImage image;
        try {
            var result = read.get();
            image = result.image();
            restoreFailed = false;
            pixelCache.restored(PreparedTexture.bytes(image), result.nanos());
        } catch (RuntimeException exception) {
            restoreFailed = true;
            pixelCache.failed();
            LoggerFactory.getLogger(MaterialTexture.class).warn("Cannot restore decoded {} texture; using missing texture", pixelCache.label(), exception);
            image = readPixels(TextureLoader::readMissing);
        }
        installPixels(image);
        usePixels();
    }

    private void publishPixels() {
        var ticket = decode;
        decode = null;
        try { restorePixels(ticket::take); }
        finally { ticket.close(); }
    }

    private void cancelDecode() {
        if (decode == null) return;
        decode.close();
        decode = null;
    }

    @Override public void load(ResourceManager resources) {}

    /** Model dependencies request storage without forcing getId() to upload the complete image. */
    public static boolean ready(ResourceLocation id) { return ready(id, false); }

    public static boolean ready(ResourceLocation id, boolean preview) {
        var texture = Minecraft.getInstance().getTextureManager().getTexture(id);
        return !(texture instanceof MaterialTexture material) || material.requestReady(preview);
    }

    public static boolean failed(ResourceLocation id) {
        var texture = Minecraft.getInstance().getTextureManager().getTexture(id);
        return texture instanceof MaterialTexture material && (material.uploadFailed || material.restoreFailed);
    }

    public boolean requestReady() { return requestReady(false); }

    private boolean requestReady(boolean preview) {
        if (preview) previewFrame = ModelUploads.frame();
        if (previewOnly && !preview) {
            if (previewTask != null) ModelUploads.promote(previewTask);
            previewTask = null;
            previewOnly = false;
            GpuResidency.worldUse(this, false);
        } else GpuResidency.used(this);
        if (material != null) material.used();
        if (uploaded || uploadFailed) return true;
        if (!pending) {
            if (!requestPixels()) return false;
            pending = true;
            int version = generation;
            previewOnly = preview;
            ModelUploads.Task task = () -> {
                if (version != generation || !OWNED.contains(this)) return true;
                if (previewOnly && previewFrame < ModelUploads.frame() - 1) {
                    releaseId();
                    return true;
                }
                int rows = Math.min(pixels.getHeight() - uploadRow,
                        Math.max(1, ModelUploads.SLICE_BYTES / (pixels.getWidth() * 4)));
                try {
                    long allocation = uploadRow == 0 ? pixelBytes() : 0;
                    if (!ModelUploads.run(rows * pixels.getWidth() * 4, allocation, () -> uploadRows(rows))) return false;
                    if (uploadRow < pixels.getHeight()) return false;
                    ModelUploads.commit(() -> {
                        if (version != generation || !OWNED.contains(this)) return;
                        uploaded = true; pending = false;
                        publishStorage();
                    });
                } catch (RuntimeException exception) {
                    releaseId(); uploadFailed = true;
                    org.slf4j.LoggerFactory.getLogger(MaterialTexture.class).warn("Cannot stage model texture; using standard upload", exception);
                }
                return true;
            };
            if (preview) { previewTask = task; ModelUploads.enqueuePreview(task); }
            else ModelUploads.enqueue(task);
        }
        return false;
    }

    private void uploadRows(int rows) {
        try (var state = new TextureUploadState()) {
            int texture = super.getId();
            if (uploadRow == 0) allocate(texture);
            RenderSystem.bindTexture(texture);
            pixels.upload(0, 0, uploadRow, 0, uploadRow, pixels.getWidth(), rows, blur, false, false, false);
            uploadRow += rows;
            super.setFilter(blur, false);
            repeatBoundTexture();
        }
    }

    @Override public int getId() {
        if (!uploaded && !pending && pixels == null) {
            cancelDecode();
            restorePixels(() -> decode(source));
        }
        int texture = super.getId();
        if (!uploaded && !pending) {
            usePixels();
            try (var state = new TextureUploadState()) {
                allocate(texture);
                RenderSystem.bindTexture(texture);
                pixels.upload(0, 0, 0, false);
                uploaded = true;
                super.setFilter(blur, false);
                repeatBoundTexture();
                publishStorage();
            } catch (RuntimeException | Error exception) {
                releaseId();
                throw exception;
            }
        }
        GpuResidency.used(this);
        if (material != null) material.used();
        return texture;
    }

    static void repeatBoundTexture() {
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL11.GL_REPEAT);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL11.GL_REPEAT);
    }

    @Override public void releaseId() {
        if (!RenderSystem.isOnRenderThread()) {
            RenderSystem.recordRenderCall(this::releaseId);
            return;
        }
        IrisPbrBridge.invalidate(id);
        if (reservation != null) { reservation.close(); reservation = null; }
        GpuResidency.released(this);
        uploaded = pending = false;
        previewTask = null; previewOnly = false;
        uploadRow = 0; generation++;
        super.releaseId();
    }

    public MaterialTexture derived(NativeImage pixels, UnaryOperator<NativeImage> transform) {
        var base = source;
        PreparedTexture.Source recipe = base == null ? null : () -> {
            try (var image = base.read()) { return transform.apply(image); }
        };
        return new MaterialTexture(pixels, material, recipe, pixelCache, TextureGroup.DERIVED);
    }

    public AbstractTexture auxiliary(PbrSource.Channel channel, int defaultPixel) {
        return material == null ? null : material.acquire(channel, defaultPixel, blur);
    }

    public static void invalidatePbr() {
        for (var texture : OWNED) IrisPbrBridge.invalidate(texture.id);
    }

    public static void releasePbr() {
        invalidatePbr();
        var materials = Collections.newSetFromMap(new IdentityHashMap<PbrMaterial, Boolean>());
        for (var texture : OWNED) if (texture.material != null) materials.add(texture.material);
        materials.forEach(PbrMaterial::clear);
    }
    public static void cancelPending() {
        for (var texture : OWNED) {
            texture.cancelDecode();
            if (texture.pending) texture.releaseId();
        }
    }

    static void invalidatePbr(PbrMaterial material) {
        for (var texture : OWNED) if (texture.material == material) IrisPbrBridge.invalidate(texture.id);
    }

    @Override public void close() {
        if (!OWNED.remove(this)) return;
        cancelDecode();
        try { releaseId(); }
        finally {
            try { if (material != null) material.release(); }
            finally { if (readers == 0) releasePixels(); }
        }
    }
}
