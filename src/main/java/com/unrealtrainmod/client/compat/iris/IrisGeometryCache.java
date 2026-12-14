/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.compat.iris;

import com.unrealtrainmod.client.GpuResidency;
import com.unrealtrainmod.client.GpuMemory;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.systems.RenderSystem;
import com.unrealtrainmod.client.StaticModelShader;
import com.unrealtrainmod.client.RenderCategory;
import com.unrealtrainmod.client.renderer.RenderBatch;
import org.lwjgl.opengl.GL11;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.unrealtrainmod.client.ClientModelManager;
import com.unrealtrainmod.client.ModelPreparation;
import com.unrealtrainmod.client.ModelUploads;
import com.unrealtrainmod.client.StagedVertexBuffer;
import com.unrealtrainmod.client.VertexBufferBinding;
import com.unrealtrainmod.model.IndexedMesh;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import net.minecraft.client.renderer.texture.OverlayTexture;
import org.slf4j.LoggerFactory;
import org.joml.Matrix4f;

/** Local geometry only. Light, identity, view matrices and shaders never belong to this cache. */
public final class IrisGeometryCache {
    private record Key(IndexedMesh mesh, int first, int count, boolean opaque, boolean light) {
        Key { mesh = ClientModelManager.INSTANCE.canonicalMesh(mesh); }
    }
    private record SharedKey(IndexedMesh mesh, boolean opaque) {
        SharedKey { mesh = ClientModelManager.INSTANCE.canonicalMesh(mesh); }
    }
    private record Span(IndexedMesh source, int first, int count) {}
    private record Range(IndexedMesh source, int first, Mesh mesh) {}
    private record Layout(List<Range> ranges, List<Span> spans, int[] offsets, int vertices) {}
    private static final Comparator<Range> RANGE_ORDER = Comparator.comparingInt(Range::first)
            .thenComparingInt(range -> range.mesh.vertices);
    /** Prewarmed material peers can share a page only when requested together. */
    static final class Pool {
        SharedPage open;
        long opened = -1;
    }
    private static final class SharedEntry {
        final SharedKey key;
        final Long2ObjectOpenHashMap<Range> ranges = new Long2ObjectOpenHashMap<>();
        Pool pool;
        SharedPage page;
        SharedEntry(SharedKey key) { this.key = key; }

        void attach(boolean preview) {
            if (page != null) return;
            int size = key.mesh.indices().length;
            if (pool == null) page = new SharedPage();
            else {
                if (pool.opened != frame || pool.open == null || pool.open.pending != null || pool.open.previewOnly != preview
                        || (long)pool.open.references + size > 262143) {
                    pool.open = new SharedPage();
                    pool.opened = frame;
                }
                page = pool.open;
            }
            page.references += size;
            page.members.add(this);
            for (var range : ranges.values()) range.mesh.storage = page.storage;
        }
    }
    /** Requests made only by the GUI yield to world uploads and expire after selection changes. */
    private static class UploadOwner {
        ModelUploads.Task previewTask;
        long requestedFrame;
        boolean previewOnly;

        void touch(boolean preview, boolean reduced) {
            requestedFrame = ModelUploads.frame();
            if (preview) GpuResidency.used(this);
            else {
                if (previewTask != null) ModelUploads.promote(previewTask);
                previewTask = null;
                previewOnly = false;
                GpuResidency.worldUse(this, reduced);
            }
        }
        void enqueue(boolean preview, ModelUploads.Task task) {
            previewOnly = preview;
            if (preview) {
                previewTask = task;
                ModelUploads.enqueuePreview(task);
            } else ModelUploads.enqueue(task);
        }
        boolean abandoned() { return previewOnly && requestedFrame < ModelUploads.frame() - 1; }
    }

    private static final class SharedPage extends UploadOwner implements GpuResidency.SharedPage {
        final Storage storage = new Storage();
        final List<SharedEntry> members = new ArrayList<>();
        List<Range> published = List.of();
        List<Span> spans = List.of();
        boolean dirty, failed;
        long firstRequestNanos;
        boolean firstRequestPreview;
        int version, references;
        ModelPreparation.Ticket<Layout> pending;
        ExtendedUpload upload;
        @Override public int recentDrawSeconds() {
            long age = currentSecond - storage.lastDrawSecond;
            return age >= Integer.SIZE ? 0 : Integer.bitCount(storage.drawHistory << age);
        }

        void cancel() {
            version++;
            previewTask = null;
            if (pending != null) { pending.close(); pending = null; }
            if (upload != null) { upload.close(); upload = null; }
            dirty = failed = false;
        }
    }
    private static final class Entry extends UploadOwner {
        final Key key;
        Mesh gpu;
        boolean failed, closed, pending;
        ExtendedUpload upload;
        Entry(Key key) { this.key = key; }
    }
    static final class Storage implements AutoCloseable {
        final long order = nextStorageOrder++;
        long lastDrawSecond;
        int drawHistory;
        StagedVertexBuffer buffer;
        private int previewArray;
        int lightAttribute, identityAttribute, bytes;
        Storage() {}
        Storage(StagedVertexBuffer buffer, int bytes) {
            this.buffer = buffer;
            this.bytes = bytes;
            var names = buffer.getFormat().getElementAttributeNames();
            lightAttribute = names.indexOf("UV2");
            identityAttribute = names.indexOf("iris_Entity");
            // These arrays are intentionally disabled only on our private VAO.
            GlStateManager._disableVertexAttribArray(lightAttribute);
            GlStateManager._disableVertexAttribArray(identityAttribute);
        }
        void replace(Storage next) {
            close();
            buffer = next.buffer;
            next.buffer = null;
            lightAttribute = next.lightAttribute;
            identityAttribute = next.identityAttribute;
            bytes = next.bytes;
        }

        // The GUI shader reads four attributes of the same extended VBO. Never change the
        // world's VAO (in particular its constant UV2 and Iris identity attributes).
        void bindPreview() {
            BufferUploader.invalidate();
            if (previewArray == 0) {
                previewArray = GlStateManager._glGenVertexArrays();
                GlStateManager._glBindVertexArray(previewArray);
                buffer.bindVertexData();
                var format = buffer.getFormat();
                int slot = 0;
                for (var element : StaticModelShader.FORMAT.getElements()) {
                    GlStateManager._enableVertexAttribArray(slot);
                    element.setupBufferState(slot++, format.getOffset(element), format.getVertexSize());
                }
            } else GlStateManager._glBindVertexArray(previewArray);
        }

        @Override public void close() {
            if (previewArray != 0) { RenderSystem.glDeleteVertexArrays(previewArray); previewArray = 0; }
            if (buffer != null) { buffer.close(); buffer = null; }
        }
    }
    /** Range views do not own buffers. Cache entries release each storage exactly once. */
    public static final class Mesh {
        Storage storage;
        final boolean shared;
        private long lastDrawWindow, lastPreviewFrame = -1;
        int firstVertex;
        public final int vertices;
        private Mesh(Storage storage, int firstVertex, int vertices, boolean shared) {
            this.storage = storage;
            this.firstVertex = firstVertex;
            this.vertices = vertices;
            this.shared = shared;
        }
        void markDraw() {
            if (!shared) return;
            if (recordDraws) lastDrawWindow = coverageWindow;
            // One bit per second of world draws, independent of FPS, instances, passes and logging.
            if (storage.lastDrawSecond == currentSecond && storage.drawHistory != 0) return;
            long gap = currentSecond - storage.lastDrawSecond;
            storage.drawHistory = gap >= Integer.SIZE ? 1 : (storage.drawHistory << gap) | 1;
            storage.lastDrawSecond = currentSecond;
        }
        public int bindPreview() {
            if (recordDraws && shared) lastDrawWindow = coverageWindow;
            storage.bindPreview();
            return firstVertex;
        }
        void drawPreview() { GL11.glDrawArrays(GL11.GL_TRIANGLES, bindPreview(), vertices); }
        public boolean ready() { return firstVertex >= 0 && storage != null && storage.buffer != null; }
    }

    private static final LinkedHashMap<Key, Entry> ENTRIES = new LinkedHashMap<>(64, 0.75f, true);
    private static final LinkedHashMap<SharedKey, SharedEntry> SHARED = new LinkedHashMap<>(64, 0.75f, true);
    private static long frame, bytes, lightBytes, peakBytes, windowBytes, windowBuilds, windowNanos,
            windowMaxBuildNanos, windowBaseEvictions, windowEvictedBytes, windowLightEvictions,
            lastLog = System.nanoTime();
    private static long sharedBytes, sharedBuilds, sharedRebuilds, sharedUploads, sharedAdded, sharedQuickReloadBytes;
    private static int sharedBuffers, sharedRanges;
    // Thumbnail draws may follow endFrame's coverage report in the same render frame.
    private static long nextStorageOrder, currentSecond, coverageWindow = 1;
    private static boolean recordDraws;

    private IrisGeometryCache() {}
    public static long frame() { return frame; }
    public static long bytes() { return bytes; }
    public static long lightBytes() { return lightBytes; }
    public static long peakBytes() { return peakBytes; }
    public static int pending() {
        int count = 0;
        for (var entry : ENTRIES.values()) if (entry.pending) count++;
        for (var entry : SHARED.values()) if (entry.page != null && entry.page.dirty && entry.page.members.getFirst() == entry) count++;
        return count;
    }

    public static void beginFrame() {
        frame++;
        currentSecond = GpuResidency.frameNanos() / 1_000_000_000L;
        recordDraws = IrisCompat.active() && GpuResidency.loggingEnabled();
    }

    private static long limitBytes() {
        return GpuMemory.limit(GpuResidency.Kind.IRIS);
    }

    /** Iris packs transform tangent XYZ with the normal matrix; reflected/sheared scales need CPU tangents. */
    public static boolean supportsPose(Matrix4f m) {
        float x = m.m00() * m.m00() + m.m01() * m.m01() + m.m02() * m.m02();
        float y = m.m10() * m.m10() + m.m11() * m.m11() + m.m12() * m.m12();
        float z = m.m20() * m.m20() + m.m21() * m.m21() + m.m22() * m.m22();
        float tolerance = x * 0.0001f;
        return m.determinant3x3() > 0 && Math.abs(x - y) <= tolerance && Math.abs(x - z) <= tolerance
                && Math.abs(m.m00() * m.m10() + m.m01() * m.m11() + m.m02() * m.m12()) <= tolerance
                && Math.abs(m.m00() * m.m20() + m.m01() * m.m21() + m.m02() * m.m22()) <= tolerance
                && Math.abs(m.m10() * m.m20() + m.m11() * m.m21() + m.m12() * m.m22()) <= tolerance;
    }

    public static Mesh request(IndexedMesh mesh, int first, int count, boolean opaque) {
        return request(mesh, first, count, opaque, false);
    }

    /** First use queues bounded uploads; a pending vehicle never substitutes repeated CPU submissions. */
    public static Mesh requestVehicle(IndexedMesh mesh, int first, int count, boolean opaque) {
        return request(mesh, first, count, opaque, false);
    }

    /** Register all ranges for a prepared source before uploading, including menu-known CUTOUT selections. */
    static void registerVehicleOpaque(IndexedMesh mesh, int first, int count, boolean opaque, Pool pool) {
        var entry = registerOpaque(mesh, first, count, opaque);
        if (entry.pool == null) entry.pool = pool;
    }

    static boolean vehicleOpaqueFailed(IndexedMesh mesh, boolean opaque) {
        var entry = SHARED.get(new SharedKey(mesh, opaque));
        return entry != null && entry.page != null && entry.page.failed;
    }

    /** Reuse a published source range; a distant vehicle alone never starts a full shared upload. */
    static Mesh requestRangeOpaque(IndexedMesh mesh, int first, int count, boolean opaque) {
        var entry = SHARED.get(new SharedKey(mesh, opaque));
        var view = residentOpaque(entry, first, count);
        if (view == null) return requestVehicle(mesh, first, count, opaque);
        entry.page.touch(false, false);
        IrisRenderStats.cache(true);
        return view;
    }

    static boolean rangeOpaqueFailed(IndexedMesh mesh, int first, int count, boolean opaque) {
        var entry = ENTRIES.get(new Key(mesh, first, count, opaque, false));
        return entry != null && entry.failed && residentOpaque(SHARED.get(new SharedKey(mesh, opaque)), first, count) == null;
    }

    private static Mesh residentOpaque(SharedEntry entry, int first, int count) {
        if (entry == null || entry.page == null || entry.page.storage.buffer == null) return null;
        var range = entry.ranges.get(((long)first << 32) | (count & 0xffffffffL));
        return range != null && range.mesh.ready() ? range.mesh : null;
    }

    private static SharedEntry registerOpaque(IndexedMesh mesh, int first, int count, boolean opaque) {
        var key = new SharedKey(mesh, opaque);
        var entry = SHARED.computeIfAbsent(key, SharedEntry::new);
        long rangeKey = ((long) first << 32) | (count & 0xffffffffL);
        if (!entry.ranges.containsKey(rangeKey)) {
            entry.ranges.put(rangeKey, new Range(key.mesh, first, new Mesh(entry.page == null ? null : entry.page.storage, -1, count, true)));
            if (entry.page != null) entry.page.cancel();
            sharedRanges++;
        }
        return entry;
    }

    /** Range views become ready at the frame boundary after the complete shared upload. */
    static Mesh requestVehicleOpaque(IndexedMesh mesh, int first, int count, boolean opaque) {
        return requestVehicleOpaque(mesh, first, count, opaque, false);
    }

    private static Mesh requestVehicleOpaque(IndexedMesh mesh, int first, int count, boolean opaque, boolean preview) {
        long rangeKey = ((long)first << 32) | (count & 0xffffffffL);
        if (preview) {
            var shared = SHARED.get(new SharedKey(mesh, opaque));
            var ready = residentOpaque(shared, first, count);
            if (ready != null) {
                shared.page.touch(true, false);
                GpuResidency.irisPreviewRequest(!shared.page.previewOnly);
                return ready;
            }
            // Never cancel a world upload or replace a live page to add a GUI-only range.
            var exact = ENTRIES.get(new Key(mesh, first, count, opaque, false));
            if (exact != null && (exact.gpu != null || exact.pending)) {
                exact.touch(true, true);
                GpuResidency.irisPreviewRequest(exact.gpu != null && !exact.previewOnly);
                return exact.gpu;
            }
            if (shared != null && shared.page != null) {
                var page = shared.page;
                // A registered range in a pending world layout will be published with the page.
                boolean needsReplacement = page.dirty ? !shared.ranges.containsKey(rangeKey) : page.storage.buffer != null;
                if (needsReplacement) return request(mesh, first, count, opaque, false, true);
            }
        }
        var entry = registerOpaque(mesh, first, count, opaque);
        var view = entry.ranges.get(rangeKey).mesh;
        entry.attach(preview);
        var page = entry.page;
        page.touch(preview, false);
        if (preview) {
            view.lastPreviewFrame = page.requestedFrame;
            GpuResidency.irisPreviewRequest(false);
        } else IrisRenderStats.cache(view.ready());
        if (!view.ready() && !page.dirty && !page.failed) {
            if (page.storage.buffer == null && page.firstRequestNanos == 0) {
                page.firstRequestNanos = GpuResidency.frameNanos();
                page.firstRequestPreview = preview;
            }
            page.dirty = true;
            schedule(page, preview);
        }
        return view;
    }

    private static void schedule(SharedPage entry, boolean preview) {
        int version = entry.version;
        entry.enqueue(preview, () -> {
            if (entry.version != version) return true;
            if (entry.abandoned()) { entry.cancel(); return true; }
            try {
                if (entry.pending == null) {
                    var sources = new ArrayList<ArrayList<Range>>();
                    long count = 0;
                    long previousFrame = ModelUploads.frame() - 1;
                    for (var member : entry.members) {
                        // A prewarmed page can contain other poses, lights and unselected parts.
                        var ranges = new ArrayList<Range>(member.ranges.size());
                        for (var range : member.ranges.values()) {
                            if (!entry.previewOnly || range.mesh.lastPreviewFrame >= previousFrame) ranges.add(range);
                        }
                        if (!ranges.isEmpty()) sources.add(ranges);
                        count += ranges.size();
                    }
                    long staging = count * 32;
                    entry.pending = ModelPreparation.geometry(() -> layout(sources), ignored -> staging, ignored -> {});
                    if (entry.pending == null) return false;
                }
                if (!entry.pending.ready()) return false;
                var layout = entry.pending.value();
                if (entry.upload == null) entry.upload = new ExtendedUpload(layout.spans, layout.vertices, entry.members.getFirst().key.opaque, entry.storage.buffer != null);
                if (!entry.upload.step()) return false;
                ModelUploads.commit(() -> {
                    if (entry.version != version) return;
                    entry.previewTask = null;
                    var uploaded = entry.upload.finish(); entry.upload = null;
                    entry.pending.close(); entry.pending = null;
                    int previous = entry.storage.bytes;
                    boolean replacing = entry.storage.buffer != null;
                    entry.storage.replace(uploaded);
                    entry.published = layout.ranges;
                    entry.spans = layout.spans;
                    var eviction = GpuResidency.uploaded(entry, GpuResidency.Kind.IRIS, uploaded.bytes, () -> {
                        windowBaseEvictions++;
                        windowEvictedBytes += entry.storage.bytes;
                        releaseSharedStorage(entry);
                    }, () -> entry.dirty, entry.previewOnly ? 0 : 3);
                    if (eviction != null) {
                        RELOADS.computeIfAbsent(eviction.reason(), ignored -> new ReloadStats())
                                .record(entry, eviction, uploaded.bytes);
                    }
                    for (int i = 0; i < layout.ranges.size(); i++) layout.ranges.get(i).mesh.firstVertex = layout.offsets[i];
                    long added = (long)uploaded.bytes - previous;
                    bytes += added; sharedBytes += added;
                    if (!replacing) sharedBuffers++; else sharedRebuilds++;
                    sharedBuilds++; sharedUploads += uploaded.bytes; sharedAdded += added;
                    windowBytes += uploaded.bytes; peakBytes = Math.max(peakBytes, bytes);
                    IrisRenderStats.upload(uploaded.bytes);
                    entry.dirty = false;
                });
            } catch (RuntimeException exception) {
                entry.previewTask = null;
                entry.failed = true; entry.dirty = false;
                if (entry.pending != null) { entry.pending.close(); entry.pending = null; }
                if (entry.upload != null) { entry.upload.close(); entry.upload = null; }
                LoggerFactory.getLogger(IrisGeometryCache.class).warn("Cannot cache shared Iris geometry; using CPU submission", exception);
            }
            return true;
        });
    }

    /** Pack the union of source-index ranges. Overlapping requests share storage but remain separate draws. */
    private static Layout layout(List<ArrayList<Range>> sources) {
        var ranges = new ArrayList<Range>();
        for (var part : sources) {
            part.sort(RANGE_ORDER);
            ranges.addAll(part);
        }
        var spans = new ArrayList<Span>();
        int[] offsets = new int[ranges.size()];
        int end = -1, vertices = 0;
        for (int i = 0; i < ranges.size(); i++) {
            var range = ranges.get(i);
            if (i != 0 && range.source != ranges.get(i - 1).source) end = -1;
            int nextEnd = range.first + range.mesh.vertices;
            if (range.first > end) {
                offsets[i] = vertices;
                spans.add(new Span(range.source, range.first, range.mesh.vertices));
                vertices += range.mesh.vertices;
                end = nextEnd;
            } else {
                offsets[i] = vertices - (end - range.first);
                if (nextEnd > end) {
                    var previous = spans.getLast();
                    spans.set(spans.size() - 1, new Span(range.source, previous.first, nextEnd - previous.first));
                    vertices += nextEnd - end;
                    end = nextEnd;
                }
            }
        }
        return new Layout(List.copyOf(ranges), List.copyOf(spans), offsets, vertices);
    }

    /** The GUI uses the original base texture and its own alpha shader. MIXED ranges can
     * share both halves of the world's split while retaining their original UVs and colors. */
    public record Preview(Mesh solid, Mesh clipped) {
        public static final Preview FAILED = new Preview(null, null);

        public void draw(boolean translucent) {
            if (solid != null) solid.drawPreview();
            if (translucent && clipped != null) clipped.drawPreview();
        }
    }

    /** Null means still staging. A failed allocation follows the existing buffered fallback. */
    public static Preview requestPreview(RenderBatch batch, boolean sorted) {
        // Sorted triangles refer to the original batch order, before the MIXED split.
        if (batch.isLightLayer() || sorted && batch.category() == RenderCategory.MIXED) {
            var mesh = request(batch.mesh(), batch.firstIndex(), batch.indexCount(), false, false, true);
            if (mesh == null) return waiting(batch.mesh(), batch.firstIndex(), batch.indexCount(), false) ? null : Preview.FAILED;
            return new Preview(mesh, null);
        }
        if (!IrisBatch.prepare(batch)) return null;
        var material = IrisBatch.get(batch);
        Mesh solid = null, clipped = null;
        boolean pending = false;
        if (material.solidCount != 0) {
            solid = requestVehicleOpaque(material.solidMesh, material.firstSolid, material.solidCount, material.forceOpaque, true);
            if (solid == null) {
                if (!waiting(material.solidMesh, material.firstSolid, material.solidCount, material.forceOpaque)) return Preview.FAILED;
                pending = true;
            } else if (!solid.ready()) {
                if (vehicleOpaqueFailed(material.solidMesh, material.forceOpaque)) return Preview.FAILED;
                pending = true;
            }
        }
        if (material.clippedCount != 0) {
            clipped = request(material.clippedMesh, material.firstClipped, material.clippedCount, false, false, true);
            if (clipped == null) {
                if (!waiting(material.clippedMesh, material.firstClipped, material.clippedCount, false)) return Preview.FAILED;
                pending = true;
            }
        }
        if (pending) return null;
        // Split failure leaves the original range intact. Let the GUI alpha shader do both passes.
        if (batch.category() == RenderCategory.MIXED && material.clippedMesh == batch.mesh()) {
            return new Preview(clipped, null);
        }
        return new Preview(solid, clipped);
    }

    /** Static items share local geometry across hand, entity and shadow views. */
    public static Mesh requestItem(IndexedMesh mesh, int first, int count) {
        return requestStatic(mesh, first, count);
    }

    /** Static baked models and previews share the budgeted, pose-independent cache. */
    public static Mesh requestStatic(IndexedMesh mesh, int first, int count) {
        return request(mesh, first, count, false, false);
    }

    public static void releaseMesh(IndexedMesh mesh) {
        var iterator = ENTRIES.values().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            if (entry.key.mesh != mesh) continue;
            entry.closed = true; if (entry.upload != null) entry.upload.close();
            releaseEntry(entry);
            iterator.remove();
        }
        var shared = SHARED.values().iterator();
        while (shared.hasNext()) {
            var entry = shared.next();
            if (entry.key.mesh != mesh) continue;
            releaseShared(entry);
            shared.remove();
        }
    }

    /** Lights have their own soft budget; the active working set must not fall back to CPU for lack of space. */
    public static Mesh requestVehicleLight(IndexedMesh mesh, int first, int count) {
        return request(mesh, first, count, false, true);
    }

    private static Mesh request(IndexedMesh mesh, int first, int count, boolean opaque, boolean light) {
        return request(mesh, first, count, opaque, light, false);
    }

    private static Mesh request(IndexedMesh mesh, int first, int count, boolean opaque, boolean light, boolean preview) {
        var key = new Key(mesh, first, count, opaque, light);
        var entry = ENTRIES.get(key);
        boolean hit = entry != null && entry.gpu != null;
        if (entry == null) {
            entry = new Entry(key);
            ENTRIES.put(key, entry);
        }
        entry.touch(preview, true);
        if (!hit && !entry.pending && !entry.failed) {
            entry.pending = true;
            schedule(entry, preview);
        }
        if (preview) GpuResidency.irisPreviewRequest(hit && !entry.previewOnly);
        else IrisRenderStats.cache(hit, light);
        return entry.gpu;
    }

    private static void schedule(Entry entry, boolean preview) {
        entry.enqueue(preview, () -> {
            if (entry.closed) return true;
            if (entry.abandoned()) {
                if (entry.upload != null) { entry.upload.close(); entry.upload = null; }
                entry.pending = false;
                entry.previewTask = null;
                return true;
            }
            try {
                if (entry.upload == null) entry.upload = new ExtendedUpload(
                        List.of(new Span(entry.key.mesh, entry.key.first, entry.key.count)), entry.key.count, entry.key.opaque, false);
                if (!entry.upload.step()) return false;
                ModelUploads.commit(() -> {
                    if (entry.closed) return;
                    entry.previewTask = null;
                    entry.gpu = new Mesh(entry.upload.finish(), 0, entry.key.count, false); entry.upload = null;
                    entry.pending = false;
                    GpuResidency.uploaded(entry, entry.key.light ? GpuResidency.Kind.LIGHT : GpuResidency.Kind.IRIS,
                            entry.gpu.storage.bytes, () -> {
                                if (entry.key.light) windowLightEvictions++; else windowBaseEvictions++;
                                windowEvictedBytes += entry.gpu.storage.bytes;
                                releaseEntry(entry);
                            }, null, entry.previewOnly ? 0 : 2);
                    bytes += entry.gpu.storage.bytes;
                    if (entry.key.light) lightBytes += entry.gpu.storage.bytes;
                    peakBytes = Math.max(peakBytes, bytes); windowBytes += entry.gpu.storage.bytes;
                    IrisRenderStats.upload(entry.gpu.storage.bytes, entry.key.light);
                });
            } catch (RuntimeException exception) {
                entry.previewTask = null;
                entry.failed = true; entry.pending = false;
                if (entry.upload != null) { entry.upload.close(); entry.upload = null; }
                LoggerFactory.getLogger(IrisGeometryCache.class).warn("Cannot cache Iris geometry; using CPU submission", exception);
            }
            return true;
        });
    }

    public static boolean waiting(IndexedMesh mesh, int first, int count, boolean opaque) {
        var entry = ENTRIES.get(new Key(mesh, first, count, opaque, false));
        return entry != null && entry.gpu == null && !entry.failed;
    }
    static boolean accepted(Mesh mesh, IndexedMesh source, int first, int count, boolean opaque, boolean light) {
        if (mesh != null) return mesh.ready();
        var entry = ENTRIES.get(new Key(source, first, count, opaque, light));
        return entry != null && entry.failed;
    }
    static boolean acceptedOpaque(Mesh mesh, IndexedMesh source, boolean opaque) {
        var entry = SHARED.get(new SharedKey(source, opaque));
        return mesh != null && mesh.ready() || entry != null && entry.page != null && entry.page.failed;
    }

    private static void recordBuild(long begun) {
        long elapsed = System.nanoTime() - begun;
        windowNanos += elapsed;
        windowMaxBuildNanos = Math.max(windowMaxBuildNanos, elapsed);
        windowBuilds++;
    }

    private static final EnumMap<GpuResidency.EvictionReason, ReloadStats> RELOADS =
            new EnumMap<>(GpuResidency.EvictionReason.class);

    private static final class ReloadStats {
        long count, bytes, quickCount, quickBytes, previewRequestBytes;
        long totalDelay, minDelay = Long.MAX_VALUE, maxDelay, requestedWithin5sBytes;

        void record(SharedPage page, GpuResidency.Eviction eviction, long size) {
            count++;
            bytes += size;
            if (page.firstRequestPreview) previewRequestBytes += size;
            long delay = page.firstRequestNanos - eviction.nanos();
            totalDelay += delay;
            minDelay = Math.min(minDelay, delay);
            maxDelay = Math.max(maxDelay, delay);
            if (delay <= 5_000_000_000L) requestedWithin5sBytes += size;
            if (eviction.quickReload()) {
                quickCount++;
                quickBytes += size;
                sharedQuickReloadBytes += size;
            }
        }

        void report(GpuResidency.EvictionReason reason) {
            LoggerFactory.getLogger("UnrealTrainMod/Iris").info(
                    "Iris shared reloads: reason={} reloads={} reloaded={}B quickReloads={} quickReloadBytes={}B "
                    + "previewRequestBytes={}B requestedWithin5sBytes={}B minRequestMs={} avgRequestMs={} maxRequestMs={}",
                    reason, count, bytes, quickCount, quickBytes, previewRequestBytes, requestedWithin5sBytes,
                    minDelay / 1e6, totalDelay / 1e6 / count, maxDelay / 1e6);
        }
    }

    /** Compare published source-index intervals only. Shared spans are already disjoint. */
    private static void reportCoverage(double retentionSeconds) {
        int stride = IrisCompat.entityVertexSize();
        long drawn = 0, exactBytes = 0, overlap = 0, covered = 0;
        long idlePageBytes = 0, partialPageBytes = 0, partialUnusedBytes = 0, idleOverRetentionBytes = 0;
        long retentionNanos = (long)(retentionSeconds * 1e9);
        int idlePages = 0, partialPages = 0, idleOverRetentionPages = 0, coveredRanges = 0;
        var shared = new HashMap<SharedKey, List<Span>>();
        for (var member : SHARED.values()) {
            var page = member.page;
            if (page == null || page.storage.buffer == null || page.members.getFirst() != member) continue;
            for (var span : page.spans) {
                var key = new SharedKey(span.source, member.key.opaque);
                shared.computeIfAbsent(key, ignored -> new ArrayList<>()).add(span);
            }
            // Published views are sorted by packed offset. Count every submitted vertex once,
            // including overlapping ranges and repeated main, shadow and preview draws.
            int end = 0, used = 0;
            for (var range : page.published) {
                var mesh = range.mesh;
                if (mesh.lastDrawWindow != coverageWindow) continue;
                int next = mesh.firstVertex + mesh.vertices;
                used += Math.max(0, next - Math.max(end, mesh.firstVertex));
                end = Math.max(end, next);
            }
            long usedBytes = (long)used * stride;
            if (used == 0) {
                idlePages++;
                idlePageBytes += page.storage.bytes;
                if (GpuResidency.idleNanos(page) >= retentionNanos) {
                    idleOverRetentionPages++;
                    idleOverRetentionBytes += page.storage.bytes;
                }
            } else if (usedBytes < page.storage.bytes) {
                partialPages++;
                partialPageBytes += page.storage.bytes;
                partialUnusedBytes += page.storage.bytes - usedBytes;
            }
            drawn += usedBytes;
        }
        for (var entry : ENTRIES.values()) {
            var key = entry.key;
            if (entry.gpu == null || key.light) continue;
            exactBytes += entry.gpu.storage.bytes;
            var spans = shared.get(new SharedKey(key.mesh, key.opaque));
            if (spans == null) continue;
            int matches = 0;
            for (var span : spans) {
                if (span.first >= key.first + key.count) break;
                matches += Math.max(0, Math.min(span.first + span.count, key.first + key.count)
                        - Math.max(span.first, key.first));
            }
            overlap += (long)matches * stride;
            if (matches == key.count) {
                coveredRanges++;
                covered += entry.gpu.storage.bytes;
            }
        }
        LoggerFactory.getLogger("UnrealTrainMod/Iris").info(
                "Iris geometry coverage: exact={}B sharedOverlap={}B fullyCoveredRanges={} fullyCovered={}B "
                + "shared={}B drawn={}B unused={}B utilizationPercent={} pages={} partialPages={} idlePages={} "
                + "idlePageBytes={}B idleOverRetentionPages={} idleOverRetentionBytes={}B "
                + "partialPageBytes={}B partialUsedBytes={}B partialUnusedBytes={}B sharedQuickReloadBytes={}B",
                exactBytes, overlap, coveredRanges, covered, sharedBytes, drawn, sharedBytes - drawn,
                sharedBytes == 0 ? 0 : 100.0 * drawn / sharedBytes, sharedBuffers, partialPages, idlePages,
                idlePageBytes, idleOverRetentionPages, idleOverRetentionBytes,
                partialPageBytes, partialPageBytes - partialUnusedBytes, partialUnusedBytes, sharedQuickReloadBytes);
    }

    public static void endFrame() {
        if (System.nanoTime() - lastLog >= 5_000_000_000L) {
            if (recordDraws) {
                long limit = limitBytes();
                long lightLimit = GpuMemory.limit(GpuResidency.Kind.LIGHT);
                double retentionSeconds = GpuMemory.retention(true);
                reportCoverage(retentionSeconds);
                RELOADS.forEach((reason, stats) -> stats.report(reason));
                LoggerFactory.getLogger("UnrealTrainMod/Iris").info(
                        "Iris geometry cache: resident={}B lightResident={}B peak={}B softLimit={}B baseOverBudget={}B idleRetention={}s baseEvictions={} evicted={}B lightSoftLimit={}B lightOverBudget={}B lightEvictions={} pending={} builds={} upload={}B buildCpu={}ms maxBuildCpu={}ms "
                                + "| opaqueShared resident={}B buffers={} registeredRanges={} builds={} rebuilds={} upload={}B added={}B",
                        bytes, lightBytes, peakBytes, limit, Math.max(0L, bytes - lightBytes - limit),
                        retentionSeconds, windowBaseEvictions, windowEvictedBytes,
                        lightLimit, Math.max(0L, lightBytes - lightLimit),
                        windowLightEvictions, pending(), windowBuilds, windowBytes, windowNanos / 1_000_000.0,
                        windowMaxBuildNanos / 1_000_000.0,
                        sharedBytes, sharedBuffers, sharedRanges, sharedBuilds, sharedRebuilds, sharedUploads, sharedAdded);
            }
            lastLog = System.nanoTime();
            coverageWindow++;
            windowBytes = windowBuilds = windowNanos = windowLightEvictions = 0;
            windowMaxBuildNanos = windowBaseEvictions = windowEvictedBytes = 0;
            sharedBuilds = sharedRebuilds = sharedUploads = sharedAdded = sharedQuickReloadBytes = 0;
            RELOADS.clear();
        }
    }

    /** Iris extension and tangent generation stay on the render thread, at most 512 KiB per step. */
    private static final class ExtendedUpload implements AutoCloseable {
        final List<Span> spans;
        final boolean replacing;
        GpuResidency.Reservation reservation;
        final int count;
        final boolean opaque;
        long nanos;
        StagedVertexBuffer buffer;
        int span, reference, written;
        ExtendedUpload(List<Span> spans, int count, boolean opaque, boolean replacing) {
            this.replacing = replacing; this.spans = spans; this.count = count; this.opaque = opaque;
        }
        boolean step() {
            if (written == count) return true;
            int stride = IrisCompat.entityVertexSize();
            int amount = Math.min(count - written, ModelUploads.SLICE_BYTES / stride / 3 * 3);
            long allocation = buffer == null ? (long)count * stride : 0;
            return ModelUploads.run(amount * stride, allocation, () -> {
                int[] identity = IrisCompat.currentIdentity();
                long packStart = System.nanoTime();
                try (var binding = new VertexBufferBinding()) {
                    var storage = ModelUploads.workspace();
                    IrisCompat.restoreTrackIdentity(new int[3]);
                    if (buffer == null) {
                        reservation = new GpuResidency.Reservation(allocation, replacing);
                        buffer = new StagedVertexBuffer(count);
                        try (var tiny = new ByteBufferBuilder(3 * stride)) {
                            var builder = new BufferBuilder(tiny, VertexFormat.Mode.TRIANGLES, DefaultVertexFormat.NEW_ENTITY);
                            for (int i = 0; i < 3; i++) emit(builder, spans.getFirst(), i);
                            buffer.allocate(builder.buildOrThrow(), Math.multiplyExact(count, stride));
                            IrisCompat.requireEntityFormat(buffer);
                        }
                    }
                    var builder = new BufferBuilder(storage, VertexFormat.Mode.TRIANGLES, DefaultVertexFormat.NEW_ENTITY);
                    for (int i = 0; i < amount; i++) {
                        var range = spans.get(span);
                        emit(builder, range, reference);
                        if (++reference == range.count) { span++; reference = 0; }
                    }
                    ModelUploads.packed(System.nanoTime() - packStart);
                    try (var data = builder.buildOrThrow()) { buffer.write(data.vertexBuffer(), written * stride); }
                    written += amount;
                } finally { IrisCompat.restoreTrackIdentity(identity); nanos += System.nanoTime() - packStart; }
            }) && written == count;
        }
        private void emit(BufferBuilder builder, Span range, int offset) {
            var mesh = range.source;
            int index = mesh.indices()[range.first + offset];
            var v = mesh.vertices(); int i = index * 8;
            int color = mesh.colors()[index];
            builder.addVertex(v[i], v[i + 1], v[i + 2], opaque ? color | 0xff000000 : color,
                    v[i + 3], v[i + 4], OverlayTexture.NO_OVERLAY, 0, v[i + 5], v[i + 6], v[i + 7]);
        }
        Storage finish() {
            try (var binding = new VertexBufferBinding()) {
                buffer.bind();
                var result = new Storage(buffer, count * IrisCompat.entityVertexSize()); buffer = null;
                reservation.close();
                recordBuild(System.nanoTime() - nanos);
                return result;
            }
        }
        @Override public void close() {
            if (reservation != null) reservation.close();
            if (buffer != null) { buffer.close(); buffer = null; }
        }
    }

    private static void releaseEntry(Entry entry) {
        if (entry.gpu == null) return;
        GpuResidency.released(entry);
        bytes -= entry.gpu.storage.bytes;
        if (entry.key.light) lightBytes -= entry.gpu.storage.bytes;
        entry.gpu.storage.close();
        entry.gpu = null;
    }

    private static void releaseShared(SharedEntry entry) {
        sharedRanges -= entry.ranges.size();
        if (entry.page == null) return;
        var page = entry.page;
        page.cancel();
        releaseSharedStorage(page);
        for (var member : page.members) {
            member.page = null;
            if (member.pool != null && member.pool.open == page) member.pool.open = null;
        }
        page.members.clear();
    }

    private static void releaseSharedStorage(SharedPage entry) {
        GpuResidency.released(entry);
        if (entry.storage.buffer != null) sharedBuffers--;
        bytes -= entry.storage.bytes;
        sharedBytes -= entry.storage.bytes;
        entry.storage.close();
        entry.storage.bytes = 0;
        entry.firstRequestNanos = 0;
        for (var range : entry.published) {
            range.mesh.firstVertex = -1;
            range.mesh.lastDrawWindow = 0;
        }
        entry.published = List.of();
        entry.spans = List.of();
    }

    public static void clear() {
        IrisTranslucentQueue.release();
        ENTRIES.values().forEach(entry -> { entry.closed = true; if (entry.upload != null) entry.upload.close(); releaseEntry(entry); });
        ENTRIES.clear();
        SHARED.values().forEach(IrisGeometryCache::releaseShared);
        SHARED.clear();
        bytes = lightBytes = peakBytes = windowBytes = windowBuilds = windowNanos = windowLightEvictions = 0;
        windowMaxBuildNanos = windowBaseEvictions = windowEvictedBytes = 0;
        sharedBytes = sharedBuilds = sharedRebuilds = sharedUploads = sharedAdded = sharedQuickReloadBytes = 0;
        RELOADS.clear();
        sharedBuffers = sharedRanges = 0;
        lastLog = System.nanoTime();
        coverageWindow++;
        IrisBatch.clear();
        IrisPrewarmer.clear();
    }
}
