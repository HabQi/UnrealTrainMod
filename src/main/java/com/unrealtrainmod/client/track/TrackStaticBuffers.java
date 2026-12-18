/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.track;

import com.unrealtrainmod.client.GpuMemory;
import com.unrealtrainmod.client.GpuResidency;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.unrealtrainmod.client.ClientConfig;
import com.unrealtrainmod.client.ClientModelManager;
import com.unrealtrainmod.client.ModelPreparation;
import com.unrealtrainmod.client.ModelUploads;
import com.unrealtrainmod.client.VertexBufferBinding;
import com.mojang.blaze3d.vertex.MeshData;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.lwjgl.system.MemoryUtil;
import com.unrealtrainmod.client.compat.iris.IrisCompat;
import com.unrealtrainmod.client.compat.iris.IrisRenderStats;
import com.unrealtrainmod.client.compat.iris.IrisRenderTypes;
import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.track.geometry.TrackVector;
import com.unrealtrainmod.track.mesh.RailInstanceLayout;
import com.unrealtrainmod.track.mesh.RailMeshAccumulator;
import com.unrealtrainmod.track.mesh.RailTrackMeshBuilder;
import com.unrealtrainmod.track.mesh.RailTrackMeshData;
import com.unrealtrainmod.track.mesh.TrackMeshData;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.world.level.ChunkPos;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/** Region/material pages with source-local visibility and transactional replacement of range views. */
final class TrackStaticBuffers implements AutoCloseable {
    static final TrackStaticBuffers WORLD = new TrackStaticBuffers(false);
    static final int MAX_REFERENCES = 262_143;
    private static final int[] TURNOUT_RETENTION_SECONDS = {10, 15, 30};
    private static final int[] QUAD_INDICES = {0, 1, 2, 2, 3, 0};
    private static final int[] IRIS_CORNERS = {0, 1, 2, 0, 2, 3};

    private record Key(long chunk, RenderType type, int source, int structure, TrackStaticMesh.PageDomain domain, int slot, RailPageSource instances) {}
    record Range(Page page, int first, int count, int storedVertices, long sourceChunk, RailInstanceLayout.Batch batch) {}

    static final class Page implements AutoCloseable {
        final TrackPageBuffer buffer;
        final RailPageSource instances;
        final RailInstanceBuffer poses;
        final TrackLightBuffer light;
        final RenderType type;
        final TrackVector origin;
        private static long sequence;
        final long order = sequence++;
        final long chunk;
        final boolean regional;
        final int source, structure, vertexBytes, indexBytes;
        final int[] turnoutBytes;
        final TrackStaticMesh.PageDomain domain;
        long requested;
        Page(Group group, int vertexBytes, int indexBytes,
             TrackPageBuffer buffer, TrackLightBuffer light, RailInstanceBuffer poses, PreparedPage prepared) {
            this.instances = group.key.instances();
            this.poses = poses;
            regional = group.regional;
            this.buffer = buffer;
            this.light = light;
            type = group.key.type();
            origin = group.origin;
            chunk = group.key.chunk();
            source = group.key.source();
            structure = group.key.structure();
            domain = group.key.domain();
            this.vertexBytes = vertexBytes;
            this.indexBytes = indexBytes;
            turnoutBytes = domain.nativeFixed() ? new int[NativeTurnoutStats.IDS.size()] : null;
            if (turnoutBytes != null) {
                // Stored samples follow vertices on static pages and full modules on instance pages.
                // Keep ownership after the source parts are replaced, including during a page rebuild.
                var last = prepared.fragments.getLast();
                int indexStride = indexBytes / (last.first() + last.count());
                for (var fragment : prepared.fragments) {
                    var mesh = (RailTrackGpuMesh)fragment.part().owner;
                    int bytes = (int)(((long)vertexBytes + light.byteSize()) * fragment.stored() / prepared.samples.length);
                    turnoutBytes[mesh.turnoutIndex] += bytes + fragment.count() * indexStride;
                }
            }
        }
        long byteSize() { return (long)vertexBytes + indexBytes + light.byteSize(); }
        @Override public void close() {
            try {
                if (poses != null) poses.close();
                else buffer.close();
            } finally { light.close(); }
        }
    }

    static final class Part {
        final TrackStaticMesh owner;
        final long sourceChunk;
        final Group group;
        final IndexedMesh rail;
        final RailInstanceLayout.Batch batch;
        private final FloatArrayList placed;
        private int module = -1;
        private RailMeshAccumulator.VertexWriter writer;
        final TrackMeshData nativeData;
        final int[] nativeTriangles;
        List<Range> ranges = List.of();
        // Only world turnout candidates can own a second representation while switching.
        Part alternate;
        RenderType staticType;
        long lastUsed;
        boolean instanced() { return group.key.instances() != null; }
        boolean usable() {
            var source = group.key.instances();
            return !ranges.isEmpty() && (source == null || (source.ready && source.fallback == null));
        }
        long region() { return group.key.chunk(); }
        Part variant(boolean compact) { return instanced() == compact ? this : alternate; }
        private int normalFace = -1;
        private final Vector3f normal = new Vector3f();
        private float nx, ny, nz;
        Part(TrackStaticMesh owner, Group group, IndexedMesh rail, TrackMeshData nativeData, int[] nativeTriangles,
             RailInstanceLayout.Batch batch) {
            this.owner = owner; sourceChunk = chunkOf(owner); this.group = group; this.rail = rail; this.nativeData = nativeData;
            this.nativeTriangles = nativeTriangles;
            this.batch = batch;
            staticType = group.key.type();
            placed = batch == null ? null : new FloatArrayList(8);
        }
        int count() {
            if (batch != null) return Math.multiplyExact(rail.indices().length, batch.layout().placements().size());
            if (rail != null) return rail.indices().length;
            return nativeTriangles == null ? nativeData.vertexCount() / 4 * 6 : nativeTriangles.length;
        }
        int index(int reference, boolean iris) {
            if (batch != null) {
                int[] indices = rail.indices();
                return reference / indices.length * rail.colors().length + indices[reference % indices.length];
            }
            if (rail != null) return rail.indices()[reference];
            if (nativeTriangles != null) return nativeTriangles[reference];
            return reference / 6 * 4 + (iris ? IRIS_CORNERS : QUAD_INDICES)[reference % 6];
        }
        // Only the track worker reads this scratch space. The static fallback uses the same writer.
        private float[] position(int placement, int index) {
            if (module != placement) {
                module = placement;
                writer = RailTrackMeshBuilder.moduleWriter(batch, placement);
            }
            placed.clear();
            writer.write(index, placed);
            return placed.elements();
        }

        void collect(int vertex, boolean iris, TrackVector origin, FloatArrayList output, IntArrayList colors, LongArrayList samples) {
            double x, y, z;
            float u, v;
            int color;
            if (rail != null) {
                float[] vertices = rail.vertices();
                int i = vertex * 8;
                if (batch != null) {
                    int placement = vertex / rail.colors().length;
                    vertex %= rail.colors().length;
                    vertices = position(placement, vertex);
                    i = 0;
                }
                x = vertices[i]; y = vertices[i + 1]; z = vertices[i + 2];
                u = vertices[i + 3]; v = vertices[i + 4];
                nx = vertices[i + 5]; ny = vertices[i + 6]; nz = vertices[i + 7];
                color = rail.colors()[vertex];
            } else {
                x = nativeData.x(vertex); y = nativeData.y(vertex); z = nativeData.z(vertex);
                int face = vertex / 4 * 4;
                if (face != normalFace) {
                    nativeData.quadNormal(face, normal);
                    nx = normal.x; ny = normal.y; nz = normal.z;
                    normalFace = face;
                }
                int corner = vertex % 4;
                u = corner == 1 || corner == 2 ? 1 : 0;
                v = corner >= 2 ? 1 : 0;
                color = iris ? nativeData.baseColor(vertex) : nativeData.color(vertex);
            }
            var sourceOrigin = owner.origin();
            x += sourceOrigin.x(); y += sourceOrigin.y(); z += sourceOrigin.z();
            samples.add(TrackLighting.key(x, y, z, nx, ny, nz));
            float localX = (float)(x - origin.x()), localY = (float)y, localZ = (float)(z - origin.z());
            output.add(localX); output.add(localY); output.add(localZ); output.add(u); output.add(v);
            output.add(nx); output.add(ny); output.add(nz); colors.add(color);
        }
    }

    private static final class Group implements AutoCloseable, GpuResidency.TrackPage {
        final Key key;
        final TrackVector origin;
        final List<Part> parts = new ArrayList<>();
        List<Page> pages = List.of();
        Build pending;
        boolean dirty = true, failed;
        long requested, references;
        final boolean regional;
        Group(Key key, boolean regional) {
            this.regional = regional;
            this.key = key;
            origin = new TrackVector((double)ChunkPos.getX(key.chunk()) * 16, 0,
                    (double)ChunkPos.getZ(key.chunk()) * 16);
        }
        boolean managed() { return regional || key.domain().nativeTurnout(); }

        long turnoutRetentionNanos() {
            return TURNOUT_RETENTION_SECONDS[key.domain().trackTier()] * 1_000_000_000L;
        }

        @Override public long retentionNanos(long defaultNanos) {
            return key.domain().nativeTurnout() ? turnoutRetentionNanos() : defaultNanos;
        }

        void changed() {
            dirty = true; failed = false;
            if (pending != null) { pending.close(); pending = null; }
        }
        void releasePages() {
            GpuResidency.released(this);
            pages.forEach(Page::close);
            pages = List.of();
            for (var part : parts) part.ranges = List.of();
        }
        @Override public void close() {
            changed();
            releasePages();
            parts.clear();
        }
    }

    /** A page's topology, transforms and native packing are produced from a fixed source snapshot. */
    private static final class PreparedPage implements AutoCloseable {
        final float[] vertices;
        final int[] colors;
        final long[] samples;
        final ByteBuffer nativeVertices, indices;
        final ByteBuffer poses;
        final List<Fragment> fragments;
        final int nextPart, nextReference;
        PreparedPage(List<Part> parts, int partIndex, int reference, boolean iris, boolean textured, TrackVector origin) {
            poses = null;
            var data = new FloatArrayList(); var colors = new IntArrayList();
            var samples = new LongArrayList(); var indices = new IntArrayList(); var fragments = new ArrayList<Fragment>();
            var remap = new Int2IntOpenHashMap(); remap.defaultReturnValue(-1);
            int references = 0;
            while (partIndex < parts.size() && references < MAX_REFERENCES) {
                var part = parts.get(partIndex);
                int count = Math.min(part.count() - reference, MAX_REFERENCES - references);
                int first = references, stored = samples.size(); remap.clear();
                for (int end = reference + count; reference < end; reference++) {
                    int original = part.index(reference, iris);
                    if (iris) part.collect(original, true, origin, data, colors, samples);
                    else {
                        int mapped = remap.get(original);
                        if (mapped == -1) {
                            mapped = samples.size(); remap.put(original, mapped);
                            part.collect(original, false, origin, data, colors, samples);
                        }
                        indices.add(mapped);
                    }
                }
                references += count;
                fragments.add(new Fragment(part, first, count, samples.size() - stored));
                if (reference == part.count()) { partIndex++; reference = 0; }
            }
            this.vertices = data.toFloatArray(); this.colors = colors.toIntArray(); this.samples = samples.toLongArray();
            this.fragments = List.copyOf(fragments); nextPart = partIndex; nextReference = reference;
            ByteBuffer packed = null, elements = null;
            try {
                if (!iris) {
                    packed = MemoryUtil.memAlloc(Math.multiplyExact(this.colors.length, textured ? 36 : 20)).order(ByteOrder.nativeOrder());
                    for (int i = 0; i < this.colors.length; i++) {
                        int v = i * 8, color = this.colors[i];
                        packed.putFloat(vertices[v]).putFloat(vertices[v + 1]).putFloat(vertices[v + 2]);
                        packed.put((byte)(color >>> 16)).put((byte)(color >>> 8)).put((byte)color).put((byte)(color >>> 24));
                        if (textured) packed.putFloat(vertices[v + 3]).putFloat(vertices[v + 4])
                                .putInt(OverlayTexture.NO_OVERLAY);
                        packed.putInt(0);
                        if (textured) packed.put(normal(vertices[v + 5])).put(normal(vertices[v + 6])).put(normal(vertices[v + 7])).put((byte)0);
                    }
                    packed.flip();
                    boolean shorts = this.colors.length <= 65_536;
                    elements = MemoryUtil.memAlloc(Math.multiplyExact(indices.size(), shorts ? 2 : 4)).order(ByteOrder.nativeOrder());
                    for (int index : indices) { if (shorts) elements.putShort((short)index); else elements.putInt(index); }
                    elements.flip();
                }
            } catch (RuntimeException | Error exception) { MemoryUtil.memFree(packed); MemoryUtil.memFree(elements); throw exception; }
            nativeVertices = packed; this.indices = elements;
        }
        /** Reference offsets remain comparable with static draws, but a split never cuts a module. */
        PreparedPage(List<Part> parts, int partIndex, int reference, RailPageSource source, TrackVector origin) {
            vertices = null; colors = null; nativeVertices = null; indices = null;
            var fragments = new ArrayList<Fragment>();
            int firstModule = reference / source.references;
            int modules = 0;
            while (partIndex < parts.size() && modules < source.pageModules) {
                var part = parts.get(partIndex);
                int available = (part.count() - reference) / source.references;
                int count = Math.min(available, source.pageModules - modules);
                fragments.add(new Fragment(part, modules * source.references, count * source.references,
                        count * source.lightStride));
                modules += count;
                reference += count * source.references;
                if (reference == part.count()) { partIndex++; reference = 0; }
            }
            nextPart = partIndex; nextReference = reference;
            this.fragments = List.copyOf(fragments);
            samples = new long[modules * source.lightStride];
            int matrixBytes = modules * RailInstanceBuffer.STRIDE;
            int boundsBytes = source.culling ? modules * RailInstanceBuffer.BOUNDS_BYTES : 0;
            poses = MemoryUtil.memAlloc(matrixBytes + boundsBytes).order(ByteOrder.nativeOrder());
            try {
                int sample = 0;
                var boxes = poses.duplicate().order(ByteOrder.nativeOrder()).position(matrixBytes);
                for (var fragment : fragments) {
                    var part = fragment.part();
                    var layout = part.batch.layout();
                    int start = fragment.first() == 0 ? firstModule : 0;
                    int end = start + fragment.count() / source.references;
                    var base = layout.origin();
                    for (int m = start; m < end; m++) {
                        var placement = layout.placements().get(m);
                        if (placement instanceof RailInstanceLayout.Rigid rigid) {
                            var a = rigid.transform();
                            poses.putFloat(a.m00()).putFloat(a.m01()).putFloat(a.m02()).putFloat(0);
                            poses.putFloat(a.m10()).putFloat(a.m11()).putFloat(a.m12()).putFloat(0);
                            poses.putFloat(a.m20()).putFloat(a.m21()).putFloat(a.m22()).putFloat(0);
                            poses.putFloat((float)(base.x() - origin.x() + a.m30())).putFloat((float)(base.y() + a.m31()))
                                    .putFloat((float)(base.z() - origin.z() + a.m32())).putFloat(1);
                        } else {
                            var pose = ((RailInstanceLayout.Chord)placement).pose();
                            double scale = layout.scale();
                            axis(pose.lateral(), scale); axis(pose.normal(), scale); axis(pose.tangent(), scale);
                            var p = pose.position();
                            poses.putFloat((float)(p.x() - origin.x())).putFloat((float)p.y())
                                    .putFloat((float)(p.z() - origin.z())).putFloat(1);
                        }
                        float x0 = Float.POSITIVE_INFINITY, y0 = x0, z0 = x0;
                        float x1 = Float.NEGATIVE_INFINITY, y1 = x1, z1 = x1;
                        for (int v = 0; v < source.lightStride; v++) {
                            int index = source.iris ? source.mesh.indices()[v] : v;
                            var data = part.position(m, index);
                            if (source.culling) {
                                x0 = Math.min(x0, data[0]); y0 = Math.min(y0, data[1]); z0 = Math.min(z0, data[2]);
                                x1 = Math.max(x1, data[0]); y1 = Math.max(y1, data[1]); z1 = Math.max(z1, data[2]);
                            }
                            samples[sample++] = TrackLighting.key(base.x() + data[0], base.y() + data[1],
                                    base.z() + data[2], data[5], data[6], data[7]);
                        }
                        if (source.culling) {
                            // Same region-relative coordinates as the pose above. Two std430 vec4s per module.
                            float dx = (float)(base.x() - origin.x()), dy = (float)base.y(), dz = (float)(base.z() - origin.z());
                            boxes.putFloat(x0 + dx).putFloat(y0 + dy).putFloat(z0 + dz).putFloat(0);
                            boxes.putFloat(x1 + dx).putFloat(y1 + dy).putFloat(z1 + dz).putFloat(0);
                        }
                    }
                }
                poses.position(boxes.position()).flip();
            } catch (RuntimeException | Error failure) {
                MemoryUtil.memFree(poses);
                throw failure;
            }
        }
        private void axis(TrackVector vector, double scale) {
            poses.putFloat((float)(vector.x() * scale)).putFloat((float)(vector.y() * scale))
                    .putFloat((float)(vector.z() * scale)).putFloat(0);
        }

        private static byte normal(float value) { return (byte)(Math.clamp(value, -1f, 1f) * 127f); }
        long bytes() {
            if (poses != null) return poses.capacity() + (long)samples.length * Long.BYTES;
            return (long)vertices.length * 4 + (long)colors.length * 4 + (long)samples.length * 8
                + (nativeVertices == null ? 0 : nativeVertices.capacity() + (long)indices.capacity()); }
        long allocation() {
            if (poses != null) return poses.capacity() + (long)samples.length * Integer.BYTES;
            return (long)colors.length * 4 + (nativeVertices == null
                    ? (long)colors.length * IrisCompat.entityVertexSize()
                    : (long)nativeVertices.capacity() + indices.capacity());
        }
        @Override public void close() { MemoryUtil.memFree(poses); MemoryUtil.memFree(nativeVertices); MemoryUtil.memFree(indices); }
    }

    private static final class PageUpload implements AutoCloseable {
        final PreparedPage prepared;
        final Group group;
        final boolean iris, fullBright;
        TrackPageBuffer buffer;
        RailInstanceBuffer poses;
        TrackLightBuffer light;
        int phase, offset, vertexBytes;
        boolean transferred;
        PageUpload(PreparedPage prepared, Group group, boolean iris, boolean fullBright) {
            this.prepared = prepared; this.group = group; this.iris = iris; this.fullBright = fullBright;
        }
        boolean step(ClientLevel level, TrackRenderStats stats, Build build) {
            if (phase == 3) return false;
            boolean instanced = prepared.poses != null;
            int stride = instanced ? 0 : iris ? IrisCompat.entityVertexSize() : prepared.nativeVertices.capacity() / prepared.colors.length;
            int size;
            if (phase == 2) size = Math.min(8192, prepared.samples.length - offset) * Integer.BYTES;
            else if (phase == 1) size = Math.min(ModelUploads.SLICE_BYTES, prepared.indices.capacity() - offset);
            else if (instanced) size = prepared.poses.capacity();
            else if (iris) size = Math.min(prepared.colors.length - offset / stride, ModelUploads.SLICE_BYTES / stride / 3 * 3) * stride;
            else size = Math.min(ModelUploads.SLICE_BYTES, prepared.nativeVertices.capacity() - offset);
            return ModelUploads.run(size, build.reservation == null ? build.allocation : 0, () -> {
                if (build.reservation == null)
                    build.reservation = new GpuResidency.Reservation(build.allocation, !group.pages.isEmpty());
                try (var binding = new VertexBufferBinding()) {
                    if (instanced && phase == 0) {
                        poses = new RailInstanceBuffer();
                        poses.upload(prepared.poses, group.key.instances().culling);
                        vertexBytes = size;
                        light = new TrackLightBuffer(false);
                        light.samples(prepared.samples);
                        phase = 2;
                        return;
                    }
                    if (!instanced && buffer == null) initialize(stride);
                    if (phase == 0) {
                        if (iris) {
                            int[] identity = IrisCompat.currentIdentity();
                            long start = System.nanoTime();
                            try {
                                var bytes = ModelUploads.workspace();
                                IrisCompat.restoreTrackIdentity(new int[3]);
                                var builder = new BufferBuilder(bytes, VertexFormat.Mode.TRIANGLES, DefaultVertexFormat.NEW_ENTITY);
                                for (int i = offset / stride; i < (offset + size) / stride; i++) emit(builder, i);
                                ModelUploads.packed(System.nanoTime() - start);
                                try (var data = builder.buildOrThrow()) { buffer.write(data.vertexBuffer(), offset); }
                            } finally { IrisCompat.restoreTrackIdentity(identity); }
                        } else buffer.write(prepared.nativeVertices.duplicate().position(offset).limit(offset + size).slice(), offset);
                        offset += size;
                        if (offset == vertexBytes) { phase = iris ? 2 : 1; offset = 0; }
                    } else if (phase == 1) {
                        buffer.writeIndices(prepared.indices.duplicate().position(offset).limit(offset + size).slice(), offset);
                        offset += size;
                        if (offset == prepared.indices.capacity()) { phase = 2; offset = 0; }
                    } else {
                        light.initial(level, offset, size / 4, stats);
                        offset += size / 4;
                        if (offset == prepared.samples.length) {
                            if (instanced) poses.attach(light.handle());
                            phase = 3;
                        }
                    }
                }
            });
        }
        private void initialize(int stride) {
            vertexBytes = Math.multiplyExact(prepared.colors.length, stride);
            buffer = new TrackPageBuffer(iris);
            if (iris) {
                int[] identity = IrisCompat.currentIdentity();
                try (var bytes = new ByteBufferBuilder(stride * 3)) {
                    IrisCompat.restoreTrackIdentity(new int[3]);
                    var builder = new BufferBuilder(bytes, VertexFormat.Mode.TRIANGLES, DefaultVertexFormat.NEW_ENTITY);
                    for (int i = 0; i < 3; i++) emit(builder, i);
                    buffer.allocate(builder.buildOrThrow(), vertexBytes);
                    IrisCompat.requireEntityFormat(buffer);
                } finally { IrisCompat.restoreTrackIdentity(identity); }
            } else {
                var format = group.key.source() == TrackRenderStats.NATIVE ? DefaultVertexFormat.POSITION_COLOR_LIGHTMAP : DefaultVertexFormat.NEW_ENTITY;
                try (var formatScope = fullBright ? IrisCompat.previewVertices() : null;
                     var bytes = new ByteBufferBuilder(stride * 3)) {
                    var slice = MemoryUtil.memByteBuffer(bytes.reserve(stride * 3), stride * 3);
                    slice.put(prepared.nativeVertices.duplicate().limit(stride * 3));
                    @SuppressWarnings("null") // The three reserved vertices guarantee a nonempty buffer.
                    var mesh = new MeshData(bytes.build(), new MeshData.DrawState(format, 3, 3,
                            VertexFormat.Mode.TRIANGLES, VertexFormat.IndexType.INT));
                    buffer.allocate(mesh, vertexBytes);
                }
                buffer.allocateIndices(prepared.indices.capacity(), prepared.colors.length);
            }
            light = new TrackLightBuffer(fullBright); light.samples(prepared.samples); light.attach(buffer);
        }
        private void emit(BufferBuilder builder, int vertex) {
            int i = vertex * 8; var v = prepared.vertices;
            builder.addVertex(v[i], v[i + 1], v[i + 2], prepared.colors[vertex], v[i + 3], v[i + 4],
                    OverlayTexture.NO_OVERLAY, 0, v[i + 5], v[i + 6], v[i + 7]);
        }
        Page finish(TrackRenderStats stats) {
            transferred = true;
            int indexBytes = prepared.indices == null ? 0 : prepared.indices.capacity();
            if (stats != null) { stats.uploaded(vertexBytes, indexBytes, vertexBytes + indexBytes); stats.pageDomainUpload(group.key.domain(), vertexBytes + indexBytes); }
            if (poses != null && stats != null) {
                stats.railPoseUpload(vertexBytes - poses.boundsBytes());
            }
            if (iris) IrisRenderStats.upload(vertexBytes);
            if (stats != null) stats.sharedPageBuilt(!group.pages.isEmpty());
            var page = new Page(group, vertexBytes, indexBytes, buffer, light, poses, prepared);
            if (stats != null) stats.turnoutInstances.uploaded(page);
            return page;
        }
        @Override public void close() {
            if (!transferred) {
                if (poses != null) poses.close();
                if (light != null) light.close();
                if (buffer != null) buffer.close();
            }
        }
    }

    /** Complete replacements keep their old page ranges until the next frame's atomic commit. */
    private static final class Build implements AutoCloseable {
        final List<Part> parts;
        final List<Page> pages = new ArrayList<>();
        final IdentityHashMap<Part, List<Range>> ranges = new IdentityHashMap<>();
        ModelPreparation.Ticket<List<PreparedPage>> pending;
        PageUpload upload;
        GpuResidency.Reservation reservation;
        long allocation;
        boolean committing;
        Build(Group group) { parts = List.copyOf(group.parts); }
        // All pages publish together. Never wait for another staging ticket or reservation
        // while holding GPU space for an earlier page of the same replacement.
        private List<PreparedPage> prepare(Group group, boolean iris) {
            var result = new ArrayList<PreparedPage>();
            try {
                int part = 0, reference = 0;
                while (part < parts.size()) {
                    var page = group.key.instances() == null
                            ? new PreparedPage(parts, part, reference, iris, group.key.source() != TrackRenderStats.NATIVE, group.origin)
                            : new PreparedPage(parts, part, reference, group.key.instances(), group.origin);
                    result.add(page);
                    part = page.nextPart;
                    reference = page.nextReference;
                }
                return result;
            } catch (RuntimeException | Error error) {
                result.forEach(PreparedPage::close);
                throw error;
            }
        }
        boolean complete() { return !pages.isEmpty() && pending == null; }
        boolean page(Group group, boolean iris, boolean fullBright, ClientLevel level, TrackRenderStats stats) {
            if (pending == null) {
                pending = ModelPreparation.track(() -> prepare(group, iris),
                        list -> list.stream().mapToLong(PreparedPage::bytes).sum(), list -> list.forEach(PreparedPage::close));
            }
            if (pending == null || !pending.ready()) return false;
            var prepared = pending.value();
            var data = prepared.get(pages.size());
            if (upload == null) {
                if (pages.isEmpty()) for (var page : prepared) allocation += page.allocation();
                upload = new PageUpload(data, group, iris, fullBright);
            }
            if (!upload.step(level, stats, this)) return false;
            if (upload.phase == 3) {
                var page = upload.finish(stats); pages.add(page); upload.close(); upload = null;
                for (var fragment : data.fragments) ranges.computeIfAbsent(fragment.part(), ignored -> new ArrayList<>())
                        .add(new Range(page, fragment.first(), fragment.count(), fragment.stored(),
                                fragment.part().sourceChunk, fragment.part().batch));
                if (pages.size() == prepared.size()) { pending.close(); pending = null; }
            }
            return true;
        }
        void commit(Group group) {
            for (var part : parts) part.ranges = List.copyOf(ranges.get(part));
            var old = group.pages; group.pages = List.copyOf(pages); pages.clear(); old.forEach(Page::close);
            reservation.close();
        }
        @Override public void close() {
            if (pending != null) { pending.close(); pending = null; }
            if (upload != null) { upload.close(); upload = null; }
            pages.forEach(Page::close); pages.clear();
            if (reservation != null) reservation.close();
        }
    }
    private record Fragment(Part part, int first, int count, int stored) {}

    private final boolean fullBright;
    private boolean iris;
    private boolean requestedBuilds;
    private long view;
    private long frameNanos, lastIdleLog = System.nanoTime();
    private final long[] evictedPages = new long[3], evictedBytes = new long[3], turnoutEvictedBytes = new long[3];
    private final IdentityHashMap<TrackStaticMesh, List<Part>> sources = new IdentityHashMap<>();
    private final IdentityHashMap<TrackStaticMesh, List<Part>> compact = new IdentityHashMap<>();
    private final IdentityHashMap<TrackStaticMesh, Boolean> viewSelection = new IdentityHashMap<>();
    private final IdentityHashMap<IndexedMesh, RailPageSource> geometries = new IdentityHashMap<>();
    private final LinkedHashMap<Key, Group> groups = new LinkedHashMap<>();
    private final TurnoutBatching turnouts = new TurnoutBatching();

    TrackStaticBuffers(boolean fullBright) { this.fullBright = fullBright; }

    void beginFrame() {
        frameNanos = System.nanoTime();
    }

    void beginView() {
        turnouts.clear();
        viewSelection.clear();
        boolean backend = !fullBright && IrisCompat.active();
        if (iris != backend) {
            close();
            iris = backend;
        }
        view++;
        requestedBuilds = false;
    }

    private IdentityHashMap<TrackStaticMesh, List<Part>> partsFor(TrackStaticMesh mesh) {
        if (mesh instanceof RailTrackGpuMesh rail && rail.canInstanceTrack()) {
            if (RailInstanceBuffer.OPTIMIZE) {
                var selected = viewSelection.get(mesh);
                if (selected != null) return selected ? compact : sources;
            }
            // Switch all materials together, independently for the current main or shadow view.
            for (var batch : rail.instances.batches()) {
                var source = geometries.get(batch.source().mesh());
                if (source == null || source.fallback != null) return sources;
            }
            return compact;
        }
        return sources;
    }

    void request(TrackStaticMesh mesh, int structure) { request(mesh, structure, null); }

    void request(TrackStaticMesh mesh, int structure, TrackRenderStats stats) {
        if (mesh instanceof RailTrackGpuMesh rail && rail.canInstanceTrack()) {
            if (RailInstanceBuffer.OPTIMIZE && viewSelection.containsKey(mesh)) return;
            var tier = stats == null ? null : stats.instanceStats(rail);
            boolean enabled = true;
            for (var batch : rail.instances.batches()) {
                var source = geometries.computeIfAbsent(batch.source().mesh(), key -> new RailPageSource(key, iris));
                source.request(view, stats);
                enabled &= source.fallback == null;
                if (tier != null) tier.requested(source);
            }
            if (RailInstanceBuffer.OPTIMIZE) viewSelection.put(mesh, enabled);
        }
        var active = partsFor(mesh);
        if (!active.containsKey(mesh)) mesh.register(this, structure);
        var parts = active.get(mesh);
        if (mesh instanceof RailTrackGpuMesh rail && rail.turnout() && rail.instances != null) {
            if (viewSelection.put(mesh, Boolean.FALSE) != null) return;
            for (int i = 0; i < parts.size(); i++) {
                var part = parts.get(i);
                if (part.batch == null) continue;
                var instance = part.variant(true);
                if (instance == null) continue;
                var source = instance.group.key.instances();
                source.request(view, stats);
                if (stats != null && source.fallback != null)
                    stats.submissions.get(rail.kind).instanceReasons.add(source.fallback);
                if ((!source.ready || source.fallback != null) && part.variant(false) == null) {
                    part.alternate = turnoutPart(rail, part.batch, null);
                }
                var other = part.alternate;
                if (other == null) continue;
                // Both views touch the same descriptors. Drop only an unused variant of a ready pair.
                long retention = part.group.turnoutRetentionNanos();
                if (part.usable() && frameNanos - other.lastUsed > retention && part.lastUsed > other.lastUsed) {
                    part.alternate = null;
                    removePart(other);
                } else if (other.usable() && frameNanos - part.lastUsed > retention && other.lastUsed > part.lastUsed) {
                    parts.set(i, other);
                    part.alternate = null;
                    removePart(part);
                }
            }
        }
        if (NativeTurnoutLoading.owner(mesh) != null) {
            if (ready(mesh)) NativeTurnoutLoading.ready(mesh); else NativeTurnoutLoading.pending(mesh);
        }
        for (var part : parts) {
            requestPart(part);
            if (part.alternate != null) requestPart(part.alternate);
        }
    }

    private void requestPart(Part part) {
        var group = part.group;
        if (group.requested != view) {
            group.requested = view;
            if (group.managed()) GpuResidency.used(group);
        }
        requestedBuilds |= group.dirty;
        for (var range : part.ranges) range.page().requested = view;
    }

    void visibleTurnout(RailTrackGpuMesh rail, TrackRenderStats stats) {
        if (!ready(rail)) {
            NativeTurnoutLoading.pending(rail);
            if (stats != null) stats.pending();
            return;
        }
        NativeTurnoutLoading.ready(rail);
        turnouts.add(sources.get(rail));
    }

    void enqueueTurnouts(TrackDrawQueue queue, TrackRenderStats stats) {
        turnouts.enqueue(this, queue, stats, frameNanos);
    }

    RailPageSource turnoutSource(IndexedMesh mesh) {
        return geometries.computeIfAbsent(mesh, key -> new RailPageSource(key, iris));
    }

    void requestSource(RailPageSource source, TrackRenderStats stats) {
        source.request(view, stats);
    }

    Part turnoutPart(RailTrackGpuMesh owner, RailInstanceLayout.Batch batch, RailPageSource source) {
        var material = batch.source();
        var type = iris ? IrisRenderTypes.get(material.texture(), material.doubleSided(), false, false)
                : TrackRenderTypes.textured(material.texture(), material.doubleSided(), source != null);
        var group = group(owner, TrackRenderStats.STRUCTURE_ASSEMBLY, type, Math.toIntExact(batch.triangles()*3), source);
        var part = new Part(owner, group, material.mesh(), null, null, batch);
        if (source != null && !iris) part.staticType = TrackRenderTypes.textured(material.texture(), material.doubleSided());
        part.lastUsed = frameNanos;
        group.parts.add(part);
        group.references += part.count();
        group.changed();
        return part;
    }

    void addTurnout(RailTrackGpuMesh owner, int structure) {
        add(owner, owner.data, structure);
        var parts = sources.get(owner);
        for (var batch : owner.instances.batches()) parts.add(turnoutPart(owner, batch, null));
    }

    boolean needsPageBuild() { return requestedBuilds; }

    void add(TrackStaticMesh owner, TrackMeshData data, int[] triangles, int structure) {
        var group = group(owner, structure, iris
                ? IrisRenderTypes.get(ClientModelManager.WHITE, false, false, true) : TrackRenderTypes.OPAQUE, 0);
        var part = new Part(owner, group, null, data, triangles, null);
        group.parts.add(part); group.references += part.count(); group.changed();
        sources.put(owner, List.of(part));
    }

    // Register an expanded part only when this view cannot use its instanced program or geometry.
    void addRail(RailTrackGpuMesh owner, int structure) {
        var active = partsFor(owner);
        boolean instanced = active == compact;
        var parts = new ArrayList<Part>(owner.instances.batches().size());
        for (var batch : owner.instances.batches()) {
            var source = batch.source();
            var type = iris ? IrisRenderTypes.get(source.texture(), source.doubleSided(), false, false)
                    : TrackRenderTypes.textured(source.texture(), source.doubleSided(), instanced);
            var group = group(owner, structure, type, Math.toIntExact(batch.triangles() * 3),
                    instanced ? geometries.get(source.mesh()) : null);
            var part = new Part(owner, group, source.mesh(), null, null, batch);
            group.parts.add(part);
            group.references += part.count();
            group.changed();
            parts.add(part);
        }
        active.put(owner, parts);
    }

    void add(TrackStaticMesh owner, RailTrackMeshData data, int structure) {
        var parts = new ArrayList<Part>();
        for (var batch : data.batches()) {
            if (batch.mesh().indices().length == 0) continue;
            var type = iris ? IrisRenderTypes.get(batch.texture(), batch.doubleSided(), false, false)
                    : TrackRenderTypes.textured(batch.texture(), batch.doubleSided());
            var group = group(owner, structure, type, batch.mesh().indices().length);
            var part = new Part(owner, group, batch.mesh(), null, null, null);
            group.parts.add(part); group.references += part.count(); group.changed(); parts.add(part);
        }
        sources.put(owner, parts);
    }

    private static long chunkOf(TrackStaticMesh owner) {
        var origin = owner.origin();
        return ChunkPos.asLong((int)Math.floor(origin.x() / 16), (int)Math.floor(origin.z() / 16));
    }

    boolean regional(TrackStaticMesh owner, int structure) {
        return !fullBright && owner.source() == TrackRenderStats.RAIL_MODEL
                && (structure == TrackRenderStats.STRUCTURE_TRACK
                || (TurnoutParts.REGIONAL && owner.pageDomain().nativeTurnout()));
    }

    private Group group(TrackStaticMesh owner, int structure, RenderType type, int count) {
        return group(owner, structure, type, count, null);
    }

    private Group group(TrackStaticMesh owner, int structure, RenderType type, int count, RailPageSource instances) {
        int limit = instances == null ? MAX_REFERENCES : instances.pageModules * instances.references;
        long chunk = chunkOf(owner);
        boolean regional = regional(owner, structure);
        if (regional) chunk = ChunkPos.asLong(ChunkPos.getX(chunk) & ~3, ChunkPos.getZ(chunk) & ~3);
        // Stable slots bound replacements to one page. Oversize parts own their split pages.
        for (int slot = 0; ; slot++) {
            var key = new Key(chunk, type, owner.source(), structure, owner.pageDomain(), slot, instances);
            var group = groups.get(key);
            if (group == null) {
                group = new Group(key, regional);
                groups.put(key, group);
                return group;
            }
            if (!regional || group.references + count <= limit) return group;
        }
    }

    private void publish(Group group, Build completed) {
        if (group.pending != completed) return;
        boolean replacement = !group.pages.isEmpty();
        completed.commit(group);
        if (turnoutGroup(group)) turnouts.invalidate();
        group.pending = null;
        group.dirty = false;
        long size = 0;
        for (var page : group.pages) {
            size += page.byteSize();
            if (replacement) GpuResidency.rebuilt(page.byteSize());
        }
        if (group.managed()) {
            var domain = group.key.domain();
            int lod = domain.trackTier();
            GpuResidency.uploaded(group, GpuResidency.Kind.TRACK, size, () -> {
                evictedPages[lod] += group.pages.size();
                for (var page : group.pages) {
                    evictedBytes[lod] += page.byteSize();
                    if (domain.nativeTurnout()) turnoutEvictedBytes[lod] += page.byteSize();
                }
                if (turnoutGroup(group)) turnouts.invalidate();
                group.releasePages();
                group.dirty = true;
            }, () -> group.pending != null || group.failed, lod > 0 ? 2 : 3);
        } else GpuResidency.pinned(group, size);
    }

    int prepare(ClientLevel level, TrackWorldRenderer.BuildBudget budget, int uploads, TrackRenderStats stats) {
        for (var group : groups.values()) {
            if (group.requested != view && group.pending == null) continue;
            if (group.dirty && !group.failed) {
                if (group.pending == null) group.pending = new Build(group);
                while (!group.pending.complete() && uploads > 0 && (budget == null || budget.pageAvailable())) {
                    long start = System.nanoTime();
                    boolean progressed;
                    try { progressed = group.pending.page(group, iris, fullBright, level, stats); }
                    catch (RuntimeException exception) {
                        group.pending.close(); group.pending = null; group.failed = true;
                        if (group.key.instances() != null) group.key.instances().rejectPage();
                        org.slf4j.LoggerFactory.getLogger(TrackStaticBuffers.class).warn("Cannot prepare static track page; retaining previous ranges", exception);
                        break;
                    }
                    if (!progressed) break;
                    if (budget != null) budget.pageFinished(start);
                    uploads--;
                }
                if (group.pending != null && group.pending.complete() && !group.pending.committing) {
                    var completed = group.pending; completed.committing = true;
                    ModelUploads.commit(() -> publish(group, completed));
                }
            }
            // Pending replacements keep their initial light stream; refresh only pages needed by this view.
            for (var page : group.pages) {
                if (page.requested != view) continue;
                if (page.light.refresh(level, stats) && uploads > 0) {
                    page.light.upload(stats, false, false);
                    uploads--;
                }
            }
        }
        return uploads;
    }

    boolean ready(TrackStaticMesh mesh) {
        var parts = partsFor(mesh).get(mesh);
        if (parts == null) return false;
        // Keep a source pending until all of its material ranges are ready.
        for (var part : parts) {
            if (!part.usable() && (part.alternate == null || !part.alternate.usable())) return false;
        }
        return true;
    }

    boolean failed(TrackStaticMesh mesh) {
        var parts = partsFor(mesh).get(mesh);
        if (parts == null) return false;
        // A failed instance page retries the same LOD on the static path before considering another tier.
        for (var part : parts) {
            if (part.group.key.instances() == null && part.group.failed && part.ranges.isEmpty()) return true;
        }
        return false;
    }

    boolean enqueueRanges(TrackStaticMesh mesh, TrackDrawQueue queue, Matrix4f modelView, TrackRenderStats stats,
                          TrackLodDiagnostics.Sample lodSample) {
        if (!ready(mesh)) { NativeTurnoutLoading.pending(mesh); return false; }
        NativeTurnoutLoading.ready(mesh);
        var parts = partsFor(mesh).get(mesh);
        var source = mesh.origin();
        for (var part : parts) for (var range : part.ranges) {
            var page = range.page().origin;
            // Derive a single view directly from the camera, avoiding per-chunk rounding differences.
            var view = range.page().regional ? queue.regionView(range.page())
                    : source.x() == page.x() && source.z() == page.z() ? modelView
                    : new Matrix4f(modelView).translate((float)(page.x() - source.x()), 0, (float)(page.z() - source.z()));
            queue.addStaticRange(mesh, range, view, stats, NativeTurnoutLoading.owner(mesh), lodSample);
        }
        return true;
    }

    void remove(TrackStaticMesh mesh) {
        viewSelection.remove(mesh);
        NativeTurnoutLoading.forget(mesh);
        removeParts(sources.remove(mesh));
        removeParts(compact.remove(mesh));
    }

    private void removeParts(List<Part> parts) {
        if (parts == null) return;
        for (var part : parts) {
            removePart(part);
            if (part.alternate != null) removePart(part.alternate);
        }
    }

    private static boolean turnoutGroup(Group group) {
        return group.key.domain().nativeFixed();
    }

    private void removePart(Part part) {
        var group = part.group;
        if (turnoutGroup(group)) turnouts.invalidate();
        group.parts.remove(part);
        group.references -= part.count();
        group.changed();
        if (group.parts.isEmpty()) {
            group.close();
            groups.remove(group.key);
        }
    }

    void endFrame() {
        if (frameNanos - lastIdleLog < 5_000_000_000L) return;
        boolean log = ClientConfig.LOG_TRACK_RENDER_STATS.getAsBoolean();
        if (log && evictedPages[0] + evictedPages[1] + evictedPages[2] != 0) {
            org.slf4j.LoggerFactory.getLogger("UnrealTrainMod/Track").info(
                    "Track idle pages: lod0EvictedPages={} lod0EvictedBytes={}B lod1EvictedPages={} lod1EvictedBytes={}B lod2EvictedPages={} lod2EvictedBytes={}B "
                            + "idleRetention={}s turnoutRetention={}/{}/{}s turnoutEvictedBytes={}/{}/{}",
                    evictedPages[0], evictedBytes[0], evictedPages[1], evictedBytes[1], evictedPages[2], evictedBytes[2], GpuMemory.retention(false),
                    TURNOUT_RETENTION_SECONDS[0], TURNOUT_RETENTION_SECONDS[1], TURNOUT_RETENTION_SECONDS[2],
                    turnoutEvictedBytes[0], turnoutEvictedBytes[1], turnoutEvictedBytes[2]);
        }
        lastIdleLog = frameNanos;
        java.util.Arrays.fill(evictedPages, 0);
        java.util.Arrays.fill(evictedBytes, 0);
        java.util.Arrays.fill(turnoutEvictedBytes, 0);
    }

    void collectStats(TrackRenderStats stats) {
        if (stats == null) return;
        int count = 0;
        long bytes = 0, poseBytes = 0, lightBytes = 0, baseBytes = 0;
        for (var source : geometries.values()) baseBytes += source.residentBytes();
        for (var group : groups.values()) {
            for (var page : group.pages) {
                count++; bytes += page.byteSize();
                stats.residentPage(page);
                if (page.poses != null) {
                    int boundsBytes = page.poses.boundsBytes();
                    stats.culling.boundsBytes += boundsBytes;
                    poseBytes += page.vertexBytes - boundsBytes;
                    lightBytes += page.light.byteSize();
                }
            }
            if (group.pending != null) for (var page : group.pending.pages) {
                count++; bytes += page.byteSize();
                stats.residentPage(page);
                if (page.poses != null) {
                    int boundsBytes = page.poses.boundsBytes();
                    stats.culling.boundsBytes += boundsBytes;
                    poseBytes += page.vertexBytes - boundsBytes;
                    lightBytes += page.light.byteSize();
                }
            }
        }
        stats.sharedPages(count, bytes);
        stats.turnoutInstances.endView();
        stats.railStorage(baseBytes, poseBytes, lightBytes);
    }

    @Override public void close() {
        groups.values().forEach(Group::close);
        groups.clear();
        turnouts.clear();
        turnouts.invalidate();
        sources.clear();
        compact.clear();
        viewSelection.clear();
        geometries.clear();
        requestedBuilds = false;
        java.util.Arrays.fill(evictedPages, 0);
        java.util.Arrays.fill(evictedBytes, 0);
        java.util.Arrays.fill(turnoutEvictedBytes, 0);
    }
}
