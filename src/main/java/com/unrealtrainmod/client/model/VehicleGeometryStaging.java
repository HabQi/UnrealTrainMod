/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.model;

import com.unrealtrainmod.client.RenderCategory;
import com.unrealtrainmod.client.renderer.RenderBatch;
import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.model.MaterialRenderMode;
import com.unrealtrainmod.model.ModelLightLayer;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.UUID;
import net.minecraft.resources.ResourceLocation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Reload-local storage for geometry waiting for the global atlas layout. */
final class VehicleGeometryStaging implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(VehicleGeometryStaging.class);
    private static final long RESIDENT_LIMIT = 128L * 1024 * 1024;

    sealed interface Entry permits Resident, Stored {}
    private record Resident(List<ModelPart> parts, long bytes) implements Entry {}
    private record Stored(long offset, long end, List<ArrayLayout> arrays, List<MeshLayout> meshes, List<PartLayout> parts)
            implements Entry {}
    private record ArrayLayout(int length, boolean floatingPoint) {
        static ArrayLayout of(Object array) {
            return array instanceof float[] floats ? new ArrayLayout(floats.length, true)
                    : new ArrayLayout(((int[])array).length, false);
        }
    }
    private record MeshLayout(int vertices, int colors, int indices) {}
    private record PartLayout(int index, String name, boolean visible, List<BatchLayout> batches) {}
    private record BatchLayout(int mesh, int firstIndex, int indexCount, ResourceLocation texture, RenderCategory category,
                               MaterialRenderMode mode, boolean doubleSided, int centers, ModelLightLayer lightLayer,
                               int opaqueLightCount, int materialId) {}

    private final ByteBuffer buffer = ByteBuffer.allocate(256 * 1024).order(ByteOrder.nativeOrder());
    private FileChannel spill;
    private boolean spillFailed;
    private long residentBytes, residentPeak, largestSource, spilledBytes;
    private long spillWriteNanos, spillReadNanos;
    private int spilledSources, rereadSources;

    /** A null entry can be rebuilt through the existing source loader. */
    Entry store(List<ModelPart> parts) {
        var arrayIds = new IdentityHashMap<Object, Integer>();
        var arrays = new ArrayList<Object>();
        long bytes = 0;
        for (var part : parts) for (var batch : part.batches()) {
            indexArray(arrayIds, arrays, batch.mesh().vertices());
            indexArray(arrayIds, arrays, batch.mesh().colors());
            indexArray(arrayIds, arrays, batch.mesh().indices());
            indexArray(arrayIds, arrays, batch.centers());
        }
        for (var array : arrays) bytes += (long)ArrayLayout.of(array).length() * Integer.BYTES;
        largestSource = Math.max(largestSource, bytes);
        if (bytes <= RESIDENT_LIMIT - residentBytes) {
            residentBytes += bytes;
            residentPeak = Math.max(residentPeak, residentBytes);
            return new Resident(parts, bytes);
        }
        if (spillFailed) return null;
        long started = System.nanoTime();
        try {
            if (spill == null) {
                var file = Path.of(System.getProperty("java.io.tmpdir"), "utm-vehicle-geometry-" + UUID.randomUUID() + ".tmp");
                spill = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ,
                        StandardOpenOption.WRITE, StandardOpenOption.DELETE_ON_CLOSE);
            }
            var entry = write(parts, arrayIds, arrays);
            spillWriteNanos += System.nanoTime() - started;
            spilledSources++;
            spilledBytes += bytes;
            return entry;
        } catch (IOException | SecurityException exception) {
            spillFailed = true;
            LOGGER.warn("Cannot stage vehicle geometry on disk; remaining sources will be read again after atlas planning",
                    exception);
            return null;
        }
    }

    private static void indexArray(IdentityHashMap<Object, Integer> ids, List<Object> arrays, Object array) {
        if (ids.putIfAbsent(array, arrays.size()) == null) arrays.add(array);
    }

    private Stored write(List<ModelPart> parts, IdentityHashMap<Object, Integer> arrayIds,
                         List<Object> arrays) throws IOException {
        long offset = spill.position();
        buffer.clear();
        var arrayLayouts = new ArrayList<ArrayLayout>(arrays.size());
        for (var array : arrays) {
            var layout = ArrayLayout.of(array);
            writeArray(array, layout);
            arrayLayouts.add(layout);
        }
        flush();
        long end = spill.position();
        // Preserve both shared mesh objects and arrays shared across material categories.
        var meshIds = new IdentityHashMap<IndexedMesh, Integer>();
        var meshes = new ArrayList<MeshLayout>();
        var partLayouts = new ArrayList<PartLayout>(parts.size());
        for (var part : parts) {
            var batches = new ArrayList<BatchLayout>(part.batches().size());
            for (var batch : part.batches()) {
                int meshId = meshIds.computeIfAbsent(batch.mesh(), mesh -> {
                    int id = meshes.size();
                    meshes.add(new MeshLayout(arrayIds.get(mesh.vertices()), arrayIds.get(mesh.colors()),
                            arrayIds.get(mesh.indices())));
                    return id;
                });
                batches.add(new BatchLayout(meshId, batch.firstIndex(), batch.indexCount(), batch.texture(),
                        batch.category(), batch.mode(), batch.doubleSided(), arrayIds.get(batch.centers()), batch.lightLayer(),
                        batch.opaqueLightCount(), batch.materialId()));
            }
            partLayouts.add(new PartLayout(part.index(), part.name(), part.visible(), batches));
        }
        return new Stored(offset, end, arrayLayouts, meshes, partLayouts);
    }

    List<ModelPart> take(Entry entry) throws IOException {
        if (entry == null) return null;
        if (entry instanceof Resident resident) {
            residentBytes -= resident.bytes();
            return resident.parts();
        }
        var stored = (Stored)entry;
        long started = System.nanoTime();
        spill.position(stored.offset());
        buffer.clear().limit(0);
        var arrays = new Object[stored.arrays().size()];
        for (int i = 0; i < arrays.length; i++) {
            var layout = stored.arrays().get(i);
            Object array = layout.floatingPoint() ? new float[layout.length()] : new int[layout.length()];
            readArray(array, layout, stored.end());
            arrays[i] = array;
        }
        var meshes = new IndexedMesh[stored.meshes().size()];
        for (int i = 0; i < meshes.length; i++) {
            var mesh = stored.meshes().get(i);
            meshes[i] = new IndexedMesh((float[])arrays[mesh.vertices()], (int[])arrays[mesh.colors()],
                    (int[])arrays[mesh.indices()]);
        }
        var parts = new ArrayList<ModelPart>(stored.parts().size());
        for (var part : stored.parts()) {
            var batches = new ArrayList<RenderBatch>(part.batches().size());
            for (var batch : part.batches()) {
                batches.add(new RenderBatch(meshes[batch.mesh()], batch.firstIndex(), batch.indexCount(),
                        batch.texture(), batch.category(), batch.mode(), batch.doubleSided(),
                        (float[])arrays[batch.centers()], batch.lightLayer(), batch.opaqueLightCount(), batch.materialId(), false));
            }
            parts.add(new ModelPart(part.index(), part.name(), part.visible(), batches));
        }
        spillReadNanos += System.nanoTime() - started;
        return parts;
    }

    private void writeArray(Object array, ArrayLayout layout) throws IOException {
        for (int offset = 0; offset < layout.length();) {
            if (!buffer.hasRemaining()) flush();
            int count = Math.min(layout.length() - offset, buffer.remaining() / Integer.BYTES);
            if (layout.floatingPoint()) buffer.asFloatBuffer().put((float[])array, offset, count);
            else buffer.asIntBuffer().put((int[])array, offset, count);
            buffer.position(buffer.position() + count * Integer.BYTES);
            offset += count;
        }
    }

    private void flush() throws IOException {
        buffer.flip();
        while (buffer.hasRemaining()) spill.write(buffer);
        buffer.clear();
    }

    private void readArray(Object array, ArrayLayout layout, long end) throws IOException {
        for (int offset = 0; offset < layout.length();) {
            if (!buffer.hasRemaining()) {
                int bytes = (int)Math.min(buffer.capacity(), end - spill.position());
                if (bytes <= 0) throw new EOFException("Incomplete staged vehicle geometry");
                buffer.clear().limit(bytes);
                while (buffer.hasRemaining()) {
                    if (spill.read(buffer) < 0) throw new EOFException("Incomplete staged vehicle geometry");
                }
                buffer.flip();
            }
            int count = Math.min(layout.length() - offset, buffer.remaining() / Integer.BYTES);
            if (layout.floatingPoint()) buffer.asFloatBuffer().get((float[])array, offset, count);
            else buffer.asIntBuffer().get((int[])array, offset, count);
            buffer.position(buffer.position() + count * Integer.BYTES);
            offset += count;
        }
    }

    void countReread() { rereadSources++; }

    @Override
    public void close() {
        if (spill != null) {
            try {
                spill.close();
            } catch (IOException exception) {
                LOGGER.warn("Cannot close temporary vehicle geometry", exception);
            }
        }
        LOGGER.info("Vehicle geometry staging: residentPeak={}B/{}B largestSource={}B spilledSources={} spilledBytes={}B "
                        + "rereadSources={} spillWriteMs={} spillReadMs={}",
                residentPeak, RESIDENT_LIMIT, largestSource, spilledSources, spilledBytes, rereadSources,
                spillWriteNanos / 1_000_000.0, spillReadNanos / 1_000_000.0);
    }
}
