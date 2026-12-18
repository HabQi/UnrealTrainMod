/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.renderer.hiz;

import com.unrealtrainmod.client.renderer.instancing.InstanceBuffer;
import java.nio.ByteBuffer;
import java.util.BitSet;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL40;

/** One Iris train or native world queue. Preserve draw IDs even for fully occluded commands. */
public final class VehicleHiZCommands {
    private final BitSet eligible = new BitSet();
    private ByteBuffer data;
    private int[] partIds;
    private int copyBase, rows, headers;
    private int previous;
    private boolean bound;

    void begin(int count) {
        rows = count;
        headers = 0;
        int bytes = count * (VehicleHiZReadback.STRIDE + 5 * Integer.BYTES);
        if (data == null || data.capacity() < bytes) {
            data = BufferUtils.createByteBuffer(Math.max(4096, Integer.highestOneBit(bytes - 1) << 1));
            partIds = new int[data.capacity() / VehicleHiZReadback.STRIDE];
        }
        data.clear();
        eligible.clear();
    }

    public void add(int first, int vertices, VehicleHiZPotential.Box box) {
        row(first, vertices, box, 0);
    }

    /** A dense indexed header per original call, independent of the number of per-instance test rows. */
    public int indexed(int first, int indices, int instances, int baseInstance) {
        int offset = rows * VehicleHiZReadback.STRIDE + headers * 20;
        data.putInt(offset, indices).putInt(offset + 4, instances).putInt(offset + 8, first)
                .putInt(offset + 12, 0).putInt(offset + 16, baseInstance);
        return headers++;
    }

    public void row(int first, int vertices, VehicleHiZPotential.Box box, int batchLength) {
        int index = data.position() / VehicleHiZReadback.STRIDE;
        if (box != null) eligible.set(index);
        partIds[index] = box == null ? -1 : box.index;
        data.putInt(vertices).putInt(1).putInt(first).putInt(batchLength);
        if (box == null) {
            data.position(data.position() + 4 * Float.BYTES);
            data.putFloat(0);
        } else {
            data.putFloat(box.left).putFloat(box.bottom).putFloat(box.right).putFloat(box.top).putFloat(box.nearest);
        }
    }

    public boolean eligible(int first, int count) {
        int start = eligible.nextSetBit(first);
        return start >= 0 && start < first + count;
    }

    void prepare(HiZDepth depth, VehicleHiZReadback slot, InstanceBuffer instances) {
        if (bound) return;
        if (instances != null) data.position(rows * VehicleHiZReadback.STRIDE + headers * 20);
        copyBase = depth.prepare(data.flip(), rows, slot, instances);
        previous = GL11.glGetInteger(GL40.GL_DRAW_INDIRECT_BUFFER_BINDING);
        GL15.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, depth.commandBuffer());
        bound = true;
    }

    public void finish() {
        if (bound) GL15.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, previous);
        bound = false;
    }

    int vertexOffset() { return data.limit(); }

    void record(VehicleHiZPotential.Sample s, int first, int count, int draws) {
        s.indirectCalls++;
        s.indirectCommands += count;
        if (draws > 1) {
            s.mdiCalls++;
            s.mdiCommands += draws;
        }
        if (copyBase >= 0) s.slot.drawn(copyBase, partIds, first, count);
        else s.uncopied += count;
    }
}
