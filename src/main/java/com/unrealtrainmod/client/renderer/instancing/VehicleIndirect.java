/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.renderer.instancing;

import com.unrealtrainmod.client.GpuResidency;
import java.nio.IntBuffer;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL40;
import org.lwjgl.opengl.GL43;
import org.slf4j.LoggerFactory;

/** Dense indexed commands for native opaque batches when there is no GPU visibility stream. */
public final class VehicleIndirect implements AutoCloseable {
    public static final boolean ENABLED = Boolean.parseBoolean(System.getProperty("unrealtrainmod.vehicleMdi", "true"));
    public static final String PLAN = !ENABLED ? "off" : switch (System.getProperty("unrealtrainmod.vehicleMdiPlan", "auto")) {
        case "legacy" -> "legacy";
        case "unified" -> "unified";
        default -> "auto";
    };
    public static final boolean ADAPTIVE = PLAN.equals("auto");
    public static final boolean UNIFIED = PLAN.equals("unified");
    public static final boolean OPTIMIZE = ADAPTIVE || UNIFIED;
    public static final boolean SHARED_VAO = ENABLED && Boolean.parseBoolean(
            System.getProperty("unrealtrainmod.vehicleSharedVao", Boolean.toString(ADAPTIVE)));
    private static final int TARGET = GL40.GL_DRAW_INDIRECT_BUFFER;
    private IntBuffer commands;
    private int buffer, previous;
    private boolean bound, failed;

    public boolean available() { return ENABLED && !failed && GL.getCapabilities().OpenGL43; }
    public String unavailableReason() { return !ENABLED ? "off" : failed ? "upload_failed" : "opengl43"; }

    public int append(int firstIndex, int indices, int instances, int baseInstance) {
        if (commands == null) commands = BufferUtils.createIntBuffer(256 * 5);
        if (!commands.hasRemaining()) {
            var larger = BufferUtils.createIntBuffer(commands.capacity() * 2);
            commands = larger.put(commands.flip());
        }
        int header = commands.position() / 5;
        commands.put(indices).put(instances).put(firstIndex).put(0).put(baseInstance);
        return header;
    }

    public int upload() {
        if (commands == null || commands.position() == 0) return 0;
        previous = GL11.glGetInteger(GL40.GL_DRAW_INDIRECT_BUFFER_BINDING);
        try {
            if (buffer == 0) buffer = GL15.glGenBuffers();
            if (buffer == 0) throw new IllegalStateException("No vehicle command buffer");
            GL15.glBindBuffer(TARGET, buffer);
            bound = true;
            int bytes = commands.position() * Integer.BYTES;
            GL15.glBufferData(TARGET, commands.flip(), GL15.GL_STREAM_DRAW);
            if (GL15.glGetBufferParameteri(TARGET, GL15.GL_BUFFER_SIZE) != bytes)
                throw new IllegalStateException("Vehicle command allocation failed");
            GpuResidency.pinned(this, bytes);
            return bytes;
        } catch (RuntimeException | LinkageError failure) {
            failed = true;
            finish();
            LoggerFactory.getLogger(VehicleIndirect.class).warn("Native vehicle MDI unavailable, using original draws", failure);
            return 0;
        }
    }

    public boolean bound() { return bound; }

    public void draw(int header, int count) {
        GL43.glMultiDrawElementsIndirect(GL11.GL_TRIANGLES, GL11.GL_UNSIGNED_INT, header * 20L, count, 20);
    }

    public void finish() {
        if (bound) GL15.glBindBuffer(TARGET, previous);
        bound = false;
        if (commands != null) commands.clear();
    }

    @Override public void close() {
        finish();
        if (buffer != 0) GL15.glDeleteBuffers(buffer);
        GpuResidency.released(this);
        buffer = 0;
        commands = null;
        failed = false;
    }
}
