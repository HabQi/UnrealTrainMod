/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.renderer.hiz;

import com.unrealtrainmod.client.GpuTimeSpan;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.BitSet;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GL44;
import org.lwjgl.opengl.GL45;

/** Sample-only GPU copies. The CPU never reads a slot before its fence signals. */
final class VehicleHiZReadback implements AutoCloseable {
    static final int LIMIT = 8192;
    static final int STRIDE = 9 * Integer.BYTES;
    private static final int BOX_BYTES = (1 + 5 * LIMIT) * Float.BYTES;
    private static final int LIGHT_OFFSET = BOX_BYTES + LIMIT * (STRIDE + 20);
    private static final int BYTES = LIGHT_OFFSET + LIMIT * STRIDE;
    private final int buffer = GL45.glCreateBuffers();
    private ByteBuffer mapped;
    final GpuTimeSpan build = new GpuTimeSpan(), test = new GpuTimeSpan();
    final GpuTimeSpan lightTest = new GpuTimeSpan();
    private final byte[] lightPasses = new byte[LIMIT];
    private int lightCount;
    private final ArrayList<GpuTimeSpan> batches = new ArrayList<>();
    private final BitSet drawn = new BitSet();
    private final int[] partIds = new int[LIMIT];
    private int commands, batchCount;
    private int headers;
    private int[] expectedHeaders;
    private long fence;
    int frame;
    VehicleHiZPotential.Sample pending;

    void initialize() {
        int flags = GL30.GL_MAP_READ_BIT | GL44.GL_MAP_PERSISTENT_BIT | GL44.GL_MAP_COHERENT_BIT;
        GL45.glNamedBufferStorage(buffer, BYTES, flags);
        mapped = GL45.glMapNamedBufferRange(buffer, 0, BYTES, flags);
        if (mapped == null) throw new IllegalStateException("Hi-Z mapping unavailable");
        mapped.order(ByteOrder.nativeOrder());
    }

    void begin() {
        drawn.clear();
        commands = batchCount = headers = lightCount = 0;
    }

    GpuTimeSpan nextBatch() {
        if (batchCount == batches.size()) batches.add(new GpuTimeSpan());
        return batches.get(batchCount++);
    }

    int copyCommands(int source, int count, ByteBuffer original) {
        if (commands + count > LIMIT) return -1;
        int base = commands;
        // Iris appends rows for each train. A native view has one upload, with dense headers after the rows.
        int rows = count * STRIDE;
        if (original.limit() > rows) {
            headers = (original.limit() - rows) / 20;
            if (expectedHeaders == null || expectedHeaders.length < headers * 5) expectedHeaders = new int[headers * 5];
            original.asIntBuffer().get(rows / Integer.BYTES, expectedHeaders, 0, headers * 5);
        }
        GL45.glCopyNamedBufferSubData(source, buffer, 0, BOX_BYTES + base * STRIDE, original.limit());
        commands += count;
        return base;
    }

    void drawn(int base, int[] ids, int first, int count) {
        System.arraycopy(ids, first, partIds, base + first, count);
        drawn.set(base + first, base + first + count);
    }

    void submit(int source, VehicleHiZPotential.Sample sample, int frame) {
        GL45.glCopyNamedBufferSubData(source, buffer, 0, 0, sample.data.length * Float.BYTES);
        fence = GL32.glFenceSync(GL32.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        if (fence == 0) throw new IllegalStateException("Hi-Z fence unavailable");
        this.frame = frame;
        pending = sample;
    }

    // Deferred lights run after the opaque sample was fenced. Extend the same slot's fence
    // over the command copy without moving or overwriting the native indexed headers.
    void copyLights(int source, int count) {
        GL45.glCopyNamedBufferSubData(source, buffer, 0, LIGHT_OFFSET, (long)count * STRIDE);
        long next = GL32.glFenceSync(GL32.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        if (next == 0) throw new IllegalStateException("Light command fence unavailable");
        GL32.glDeleteSync(fence);
        fence = next;
        lightCount = count;
        java.util.Arrays.fill(lightPasses, 0, count, (byte)0);
    }

    void drawnLight(int command) { lightPasses[command]++; }

    boolean ready() {
        int state = GL32.glClientWaitSync(fence, 0, 0L);
        if (state == GL32.GL_WAIT_FAILED) throw new IllegalStateException("Hi-Z fence wait failed");
        return state != GL32.GL_TIMEOUT_EXPIRED && test.ready() && (lightCount == 0 || lightTest.ready());
    }

    void read() {
        GL32.glDeleteSync(fence);
        fence = 0;
        var s = pending;
        mapped.asFloatBuffer().get(s.data);
        if (!(s.data[0] >= 0 && s.data[0] <= s.width * s.height))
            throw new IllegalStateException("Invalid Hi-Z coverage result");
        if (headers > 0) validateHeaders();
        s.checkedHeaders = headers;
        for (int i = 0; i < lightCount; i++) {
            int passes = lightPasses[i];
            if (passes == 0) continue;
            int offset = LIGHT_OFFSET + i * STRIDE;
            int triangles = mapped.getInt(offset) / 3;
            s.lightIndirect += passes;
            s.lightIndirectTris += (long)triangles * passes;
            if (mapped.getInt(offset + 4) == 0) {
                s.lightHidden += passes;
                s.lightSaved += (long)triangles * passes;
            }
        }
        // Count only ranges actually consumed by indirect draws. Deferred instances and replays
        // may share the same upload but never contribute to the measured savings.
        for (int i = drawn.nextSetBit(0); i >= 0; i = drawn.nextSetBit(i + 1)) {
            int offset = BOX_BYTES + i * STRIDE;
            int tris = mapped.getInt(offset) / 3;
            s.indirectTris += tris;
            if (mapped.getInt(offset + 4) == 0) {
                s.skipped(partIds[i], tris);
            }
        }
    }

    private void validateHeaders() {
        int row = 0;
        for (int i = 0; i < headers; i++) {
            int p = i * 5;
            int offset = BOX_BYTES + commands * STRIDE + i * 20;
            int visible = 0;
            for (int end = row + expectedHeaders[p + 1]; row < end; row++)
                visible += mapped.getInt(BOX_BYTES + row * STRIDE + 4);
            if (mapped.getInt(offset) != expectedHeaders[p] || mapped.getInt(offset + 4) != visible
                    || mapped.getInt(offset + 8) != expectedHeaders[p + 2] || mapped.getInt(offset + 12) != 0
                    || mapped.getInt(offset + 16) != expectedHeaders[p + 4])
                throw new IllegalStateException("Invalid indexed vehicle command " + i);
        }
    }

    void timestamps() {
        pending.buildGpu = pending.sharedDepth ? 0 : build.nanos();
        pending.testGpu = test.nanos();
        if (lightCount > 0) pending.lightGpu = lightTest.nanos();
        for (int i = 0; i < batchCount; i++) pending.cullGpu += batches.get(i).nanos();
    }

    @Override public void close() {
        if (fence != 0) GL32.glDeleteSync(fence);
        if (mapped != null) GL45.glUnmapNamedBuffer(buffer);
        GL15.glDeleteBuffers(buffer);
        build.release();
        test.release();
        lightTest.release();
        batches.forEach(GpuTimeSpan::release);
    }
}
