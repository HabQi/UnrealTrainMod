/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.renderer.instancing;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.unrealtrainmod.client.GpuModel;
import java.util.IdentityHashMap;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL31;
import org.lwjgl.opengl.GL42;
import org.lwjgl.opengl.GL43;
import org.slf4j.LoggerFactory;

/** One queue-owned format. Geometry and instance storage are borrowed only for the opaque pass. */
public final class VehicleInstanceArray implements AutoCloseable {
    private final IdentityHashMap<GpuModel.Mesh, Boolean> perMesh = new IdentityHashMap<>();
    private int vao, source;
    private long offset;
    private int[] layout, attributes;
    private GpuModel.Mesh geometry;
    private boolean shared, baseInstance, failed, collect;
    int binds, layouts, geometryChanges, sourceChanges, releases;
    long bindNanos;

    public void begin(boolean multi, int[] attributes, boolean collect) {
        this.attributes = attributes;
        this.collect = collect;
        shared = multi && VehicleIndirect.SHARED_VAO && !failed;
        baseInstance = multi && (shared || VehicleIndirect.OPTIMIZE);
        binds = layouts = geometryChanges = sourceChanges = releases = 0;
        bindNanos = 0;
    }

    private static void format(int location, int binding, int size, int type, boolean normalized, int offset) {
        GlStateManager._enableVertexAttribArray(location);
        GL43.glVertexAttribBinding(location, binding);
        GL43.glVertexAttribFormat(location, size, type, normalized, offset);
    }

    private void create() {
        if (vao != 0) RenderSystem.glDeleteVertexArrays(vao);
        vao = GlStateManager._glGenVertexArrays();
        if (vao == 0) {
            shared = false;
            failed = true;
            LoggerFactory.getLogger(VehicleInstanceArray.class).warn("Vehicle VAO allocation failed, using per-mesh VAOs");
            return;
        }
        GlStateManager._glBindVertexArray(vao);
        // StaticModelShader.FORMAT, including normalized byte color and signed normal.
        format(0, 0, 3, GL11.GL_FLOAT, false, 0);
        format(1, 0, 4, GL11.GL_UNSIGNED_BYTE, true, 12);
        format(2, 0, 2, GL11.GL_FLOAT, false, 16);
        format(3, 0, 3, GL11.GL_BYTE, true, 24);
        for (int i = 0; i < 4; i++) format(attributes[i], 1, 4, GL11.GL_FLOAT, false, i * 16);
        for (int i = 0; i < 3; i++)
            format(attributes[i + 4], 1, 3, GL11.GL_FLOAT, false, InstanceBuffer.NORMAL_OFFSET + i * 12);
        GlStateManager._enableVertexAttribArray(attributes[7]);
        GL43.glVertexAttribBinding(attributes[7], 1);
        GL43.glVertexAttribIFormat(attributes[7], 2, GL11.GL_UNSIGNED_SHORT, InstanceBuffer.LIGHT_OFFSET);
        GL43.glVertexBindingDivisor(1, 1);
        layout = attributes;
        if (collect) layouts++;
    }

    public void bind(GpuModel.Mesh mesh, int buffer, long start) {
        long time = collect ? System.nanoTime() : 0;
        if (shared) {
            BufferUploader.invalidate();
            if (layout != attributes) create();
            else GlStateManager._glBindVertexArray(vao);
        }
        if (shared) {
            if (geometry != mesh) {
                geometry = mesh;
                mesh.bindStreamGeometry();
                if (collect) geometryChanges++;
            }
            // Hi-Z can change both the VBO and the byte offset within the same pass.
            if (source != buffer || offset != start) {
                GL43.glBindVertexBuffer(1, buffer, start, InstanceBuffer.STRIDE);
                source = buffer;
                offset = start;
                if (collect) sourceChanges++;
            }
        } else {
            perMesh.put(mesh, Boolean.TRUE);
            if (baseInstance) {
                boolean updated = mesh.bindInstanceStream(buffer, start, attributes);
                if (collect && updated) sourceChanges++;
            } else {
                mesh.bindInstances(buffer, start, attributes);
                if (collect) sourceChanges++;
            }
        }
        if (collect) {
            binds++;
            bindNanos += System.nanoTime() - time;
        }
    }

    public void draw(GpuModel.Mesh mesh, int firstIndex, int count, InstanceBuffer instances, int first, int length) {
        bind(mesh, instances.handle(), baseInstance ? 0L : instances.offsetOf(first));
        long indices = (long) firstIndex * Integer.BYTES;
        if (baseInstance)
            GL42.glDrawElementsInstancedBaseInstance(GL11.GL_TRIANGLES, count, GL11.GL_UNSIGNED_INT, indices, length, first);
        else GL31.glDrawElementsInstanced(GL11.GL_TRIANGLES, count, GL11.GL_UNSIGNED_INT, indices, length);
    }

    public void finish() {
        attributes = null;
        if (geometry != null) {
            BufferUploader.invalidate();
            GlStateManager._glBindVertexArray(vao);
            GL43.glBindVertexBuffer(0, 0, 0L, 0);
            GL43.glBindVertexBuffer(1, 0, 0L, 0);
            GlStateManager._glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, 0);
            geometry = null;
            source = 0;
            offset = 0;
            releases = 1;
        } else if (!perMesh.isEmpty()) {
            releases = perMesh.size();
            perMesh.keySet().forEach(GpuModel.Mesh::releaseInstanceBuffer);
            perMesh.clear();
        }
    }

    boolean usedShared() { return shared && releases != 0; }

    @Override public void close() {
        if (vao != 0) RenderSystem.glDeleteVertexArrays(vao);
        vao = 0;
        layout = null;
        failed = false;
    }
}
